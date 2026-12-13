# Thay đổi database so với Pha 1

Thiết kế gốc (V1–V16, 9 bảng): [`phase1/02-database-design.md`](phase1/02-database-design.md). Pha 2 thêm bốn
migration (V17–V20), hai bảng, cách truy cập dữ liệu mới và một bản sao dự phòng. Không migration cũ nào bị sửa.

## 1. Migration mới

| Migration | Nội dung |
|---|---|
| V17 `add_query_indexes` | Năm index truy vấn chọn theo `EXPLAIN` (mục 2) |
| V18 `create_booking_idempotency` | Bảng `booking_idempotency` cho header `Idempotency-Key` |
| V19 `create_outbox_events` | Bảng `outbox_events` cho email OTP bất đồng bộ |
| V20 `index_dead_outbox_events` | Index bộ phận cho dòng `DEAD`, để metric đếm dòng chết không quét toàn bảng |

V17–V20 tự đặt `SET LOCAL lock_timeout = '5s'` và `statement_timeout = 0`. V17 dùng `CREATE INDEX` thường nên
chặn ghi vào `trips` và `bookings` trong lúc xây (khoảng 0,5 s trên ~276 nghìn chuyến); áp dụng lúc ít tải.
Migration do job `migrate` chạy một lần trước khi backend nhận tải; các replica backend chạy với
`FLYWAY_ENABLED=false`.

## 2. Index (V17)

Mỗi ứng viên chỉ được giữ khi xuất hiện trong plan của một truy vấn ứng dụng và làm thời gian chạy giảm trên bộ
dữ liệu lớn (~276 nghìn chuyến, ~1 triệu booking). Bằng chứng: `load-tests/results/phase2_indexes/explain-v17.md`.

| Index | Phục vụ | Trước → sau |
|---|---|---|
| `idx_trips_route_departure (route_id, departure_time) WHERE status = 'SCHEDULED'` | Tìm chuyến theo tuyến (+ ngày) | ~6,8 ms → ~0,14 ms |
| `idx_trips_departure_id (departure_time, id) WHERE status = 'SCHEDULED'` | Tìm chuyến không lọc, sắp theo giờ | ~58 ms → ~0,2 ms |
| `idx_trips_vehicle_id (vehicle_id)` | Kiểm tra xe còn chuyến | 9–15 ms → ~0,03 ms |
| `idx_bookings_user_booked (user_id, booked_at DESC, id DESC)` | Lịch sử booking của user | ~13 ms → ~0,02 ms |
| `idx_bookings_trip_confirmed (trip_id) INCLUDE (quantity) WHERE status = 'CONFIRMED'` | Tổng ghế đã bán của chuyến | ~19 ms → ~0,04 ms |

`idx_routes_destination_id` không được thêm lại: bảng `routes` chỉ ~600 dòng, không plan nào dùng.

## 3. Bảng mới

### `booking_idempotency` (V18)

| Cột | Kiểu | Ý nghĩa |
|---|---|---|
| `user_id` | BIGINT | PK (cùng `idem_key`), FK → `users.id` |
| `idem_key` | VARCHAR(64) | Giá trị header `Idempotency-Key` |
| `request_hash` | CHAR(64) | SHA-256 của `tripId`, `passengerName`, `passengerPhone`, `quantity` |
| `booking_id` | BIGINT | FK → `bookings.id`, gắn sau khi tạo booking |
| `created_at` | TIMESTAMPTZ | `DEFAULT now()` |

Dòng được chèn bằng `INSERT ... ON CONFLICT (user_id, idem_key) DO NOTHING` trong cùng transaction với booking,
trước khi trừ ghế. Request thứ hai cùng khóa chờ dòng chưa commit của request đầu: request đầu commit thì trả lại
booking cũ, rollback thì dòng biến mất và request sau xử lý từ đầu. Chưa có job dọn dòng cũ.

### `outbox_events` (V19)

| Cột | Ý nghĩa |
|---|---|
| `event_type`, `aggregate_type`, `aggregate_id` | Loại sự kiện và đối tượng liên quan |
| `payload` | Nội dung đã mã hóa AES-256-GCM với `EMAIL_OTP_SECRET`; OTP thô không bao giờ được ghi |
| `status` | `PENDING`, `PUBLISHED`, `DEAD` |
| `attempts`, `next_attempt_at`, `last_error` | Thử lại có giãn cách; quá số lần thì `DEAD` |
| `created_at`, `published_at` | Thời điểm tạo và publish |

Index `idx_outbox_events_pending (next_attempt_at, id) WHERE status = 'PENDING'` cho relay; V20 thêm
`idx_outbox_events_dead`. Relay lấy theo lô bằng `FOR UPDATE SKIP LOCKED` nên nhiều relay chạy song song không lấy
trùng dòng.

## 4. Cách ghi và đọc

- **Trừ ghế:** `UPDATE trips ... WHERE id = ? AND status = 'SCHEDULED' AND available_seats >= ? AND departure_time > ? RETURNING price`;
  không khóa và không nạp Trip trước. **Hoàn ghế:** `UPDATE` chỉ cộng khi không vượt `seat_capacity` của xe. Chỉ
  thao tác quản trị cập nhật/hủy chuyến còn khóa hàng Trip.
- **Timeout:** pgJDBC gửi `lock_timeout` (1,5 s) và `statement_timeout` (2 s) lúc mở kết nối; Hikari chờ connection
  tối đa 1 s. Vượt thì API trả `503 SERVICE_BUSY`. Đi qua PgBouncer ở chế độ transaction thì đặt các timeout này
  theo role hoặc database.
- **Múi giờ:** cột `TIMESTAMP` không múi giờ lưu giờ Việt Nam (`booking.time-zone`) và ánh xạ sang `LocalDateTime`
  không đổi giá trị; đã bỏ `hibernate.jdbc.time_zone=UTC` (từng làm giờ chuyến lệch −7 giờ).

## 5. Bản sao dự phòng và tách đọc/ghi (stack HA)

`compose.ha.yaml` chạy `postgres` (primary) và `postgres-standby` (hot standby, streaming replication,
khởi tạo bằng `pg_basebackup`). `pg-failover-watcher` gọi `pg_promote` khi primary mất.

| Kết nối | URL | Dùng cho |
|---|---|---|
| `DB_URL` | `postgres,postgres-standby` với `targetServerType=primary` | Mọi giao dịch ghi, `migrate`, `worker`, mọi truy vấn đọc thường |
| `DB_READ_URL` | `postgres-standby,postgres` với `targetServerType=preferSecondary` | Chỉ truy vấn đánh dấu `@StandbyReadAllowed`: tìm chuyến, chi tiết chuyến, tra địa điểm |

Truy vấn `readOnly` khác (lịch sử booking, tài khoản, danh sách quản trị) vẫn đọc primary để người dùng thấy ngay
dữ liệu mình vừa ghi. Không đặt `DB_READ_URL` thì mọi truy vấn dùng một datasource như Pha 1.

## 6. Backup và khôi phục

- `scripts/ops/backup-postgres.sh [--native] [--out-dir DIR] [--keep N]`: `pg_dump` dạng custom kèm file `.sha256`,
  giữ N bản mới nhất (mặc định 7).
- `scripts/ops/restore-postgres.sh [--native] [--verify-only|--force] <dump>`: kiểm SHA-256; mặc định
  `--verify-only` khôi phục vào một DB tạm, kiểm số dòng và bất biến số ghế rồi xóa DB tạm. `--force` mới ghi đè DB
  thật.
- `compose.backup.yaml`: sidecar backup định kỳ (`BACKUP_INTERVAL_SECONDS`, mặc định 3600 s; giữ
  `BACKUP_KEEP_COUNT`, mặc định 24 bản).
