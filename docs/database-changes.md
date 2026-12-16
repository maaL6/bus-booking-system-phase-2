# Thay đổi database so với Pha 1

Schema gốc ở Pha 1 gồm 9 bảng qua các migration V1–V16 (xem [`phase1/02-database-design.md`](phase1/02-database-design.md)). Ở Pha 2, toàn bộ migration cũ được giữ nguyên. Hệ thống bổ sung 4 migration mới (V17–V20) cùng một số thay đổi về cách truy vấn, quản lý transaction, chạy dự phòng và backup.

## 1. Migration mới và cách chạy Flyway

| Migration | Mục đích |
|---|---|
| V17 `add_query_indexes` | Thêm 5 index truy vấn đã kiểm chứng bằng `EXPLAIN` |
| V18 `create_booking_idempotency` | Tạo bảng `booking_idempotency` để hỗ trợ header `Idempotency-Key` |
| V19 `create_outbox_events` | Tạo bảng `outbox_events` phục vụ gửi email OTP bất đồng bộ |
| V20 `index_dead_outbox_events` | Thêm partial index cho các dòng `DEAD` để đếm lỗi không phải quét toàn bảng |

**Cách vận hành migration:**
- Flyway không còn chạy tự động trong từng replica backend (`FLYWAY_ENABLED=false`) để tránh nhiều instance cùng chạy migration đụng nhau khi khởi động. Thay vào đó, một job riêng (`migrate`) sẽ chạy Flyway một lần trước khi hệ thống mở tải.
- Cả 4 migration V17–V20 đều đặt `SET LOCAL lock_timeout = '5s'` và `statement_timeout = 0` để tránh việc chờ khóa quá lâu làm treo các truy vấn khác.
- Vì Flyway chạy mỗi migration trong một transaction, V17 dùng `CREATE INDEX` thường (không dùng `CONCURRENTLY`). Trong lúc tạo index, thao tác ghi vào `trips` và `bookings` sẽ bị chặn khoảng 0,5 giây (trên tập ~276 nghìn chuyến), nên cần chạy vào thời điểm ít tải.

## 2. Index truy vấn (V17)

Ở cuối Pha 1 (V16), các index tăng tốc từng bị gỡ bỏ khiến truy vấn tìm chuyến và xem lịch sử booking phải quét toàn bảng. Với V17, mỗi index chỉ được giữ lại khi `EXPLAIN (ANALYZE, BUFFERS)` trên bộ dữ liệu lớn (~276 nghìn chuyến, ~1 triệu booking) chứng minh truy vấn thật sự dùng index đó và chạy nhanh hơn. Chi tiết kết quả nằm ở `load-tests/results/phase2_indexes/explain-v17.md`.

| Index | Truy vấn phục vụ | Trước → sau |
|---|---|---|
| `idx_trips_route_departure (route_id, departure_time) WHERE status = 'SCHEDULED'` | Tìm chuyến theo tuyến (và ngày) | ~6,8 ms → ~0,14 ms |
| `idx_trips_departure_id (departure_time, id) WHERE status = 'SCHEDULED'` | Tìm chuyến không lọc, sắp theo giờ khởi hành | ~58 ms → ~0,2 ms |
| `idx_trips_vehicle_id (vehicle_id)` | Kiểm tra xe còn chuyến nào trước khi xóa/ngưng hoạt động | 9–15 ms → ~0,03 ms |
| `idx_bookings_user_booked (user_id, booked_at DESC, id DESC)` | Xem lịch sử booking của người dùng | ~13 ms → ~0,02 ms |
| `idx_bookings_trip_confirmed (trip_id) INCLUDE (quantity) WHERE status = 'CONFIRMED'` | Tính tổng số ghế đã bán của một chuyến (index-only scan) | ~19 ms → ~0,04 ms |

Riêng `idx_routes_destination_id` đã được thử nhưng loại bỏ vì bảng `routes` chỉ có khoảng 600 dòng, PostgreSQL không dùng đến index này.

## 3. Hai bảng mới

### 3.1. `booking_idempotency` (V18) — chống đặt trùng khi retry

Khi client gặp lỗi mạng hoặc `503` và gửi lại yêu cầu đặt vé kèm header `Idempotency-Key`, bảng này giúp đảm bảo cùng một yêu cầu không tạo ra hai booking.

| Cột | Kiểu | Ý nghĩa |
|---|---|---|
| `user_id` | `BIGINT` | Khóa chính (cùng `idem_key`), FK → `users.id` |
| `idem_key` | `VARCHAR(64)` | Giá trị từ header `Idempotency-Key` |
| `request_hash` | `CHAR(64)` | Mã băm SHA-256 của `tripId`, `passengerName`, `passengerPhone`, `quantity` |
| `booking_id` | `BIGINT` | FK → `bookings.id`, được cập nhật sau khi tạo booking |
| `created_at` | `TIMESTAMPTZ` | Thời điểm tạo (`DEFAULT now()`) |

**Cách hoạt động:**
1. Ngay đầu transaction đặt vé (trước khi trừ ghế), backend chèn một dòng bằng `INSERT ... ON CONFLICT (user_id, idem_key) DO NOTHING`.
2. Nếu có hai request giống hệt nhau gửi đến cùng lúc, request thứ hai sẽ phải chờ transaction của request đầu hoàn tất:
   - Nếu request đầu **commit**: request sau thấy khóa đã tồn tại và trả về đúng booking cũ (nếu `request_hash` khác thì báo lỗi `422`).
   - Nếu request đầu **rollback**: dòng khóa bị hủy theo, request sau tiếp tục xử lý bình thường từ đầu.

> Giới hạn hiện tại: chưa có job định kỳ để dọn các dòng idempotency cũ.

### 3.2. `outbox_events` (V19, V20) — gửi email OTP bất đồng bộ

Thay vì gọi SMTP trực tiếp trong request đăng ký, backend lưu sự kiện vào bảng này trong cùng transaction tạo user để tách phụ thuộc khỏi SMTP.

| Cột | Ý nghĩa |
|---|---|
| `event_type`, `aggregate_type`, `aggregate_id` | Loại sự kiện và đối tượng nghiệp vụ liên quan |
| `payload` | Dữ liệu đã mã hóa AES-256-GCM bằng `EMAIL_OTP_SECRET`; OTP thô không bao giờ lưu trực tiếp xuống DB |
| `status` | Trạng thái xử lý: `PENDING`, `PUBLISHED`, hoặc `DEAD` |
| `attempts`, `next_attempt_at`, `last_error` | Theo dõi số lần thử lại, lịch thử tiếp theo (backoff) và lỗi gần nhất; quá số lần cho phép thì chuyển sang `DEAD` |
| `created_at`, `published_at` | Thời điểm tạo sự kiện và thời điểm publish thành công sang RabbitMQ |

**Index và cơ chế đọc song song:**
- Bảng có partial index `idx_outbox_events_pending (next_attempt_at, id) WHERE status = 'PENDING'` cho relay truy vấn nhanh các dòng cần gửi.
- Relay đọc dữ liệu theo từng lô bằng `FOR UPDATE SKIP LOCKED`, nên nhiều replica backend chạy song song sẽ không lấy trùng cùng một dòng.
- Vì các dòng `PUBLISHED` tích lũy theo thời gian, V20 bổ sung thêm partial index `idx_outbox_events_dead (id) WHERE status = 'DEAD'` để metric đếm số dòng lỗi không phải quét toàn bộ bảng mỗi lần Prometheus scrape.

## 4. Thay đổi cách truy vấn và transaction

### Trừ ghế và hoàn ghế không khóa trước
Ở Pha 1, mỗi lần đặt vé hệ thống khóa hàng `Trip` bằng `PESSIMISTIC_WRITE`, nạp toàn bộ entity liên quan rồi mới trừ ghế — cách này giữ khóa lâu và dễ nghẽn khi nhiều người cùng đặt một chuyến.

Ở Pha 2, việc trừ ghế được gộp thành một câu SQL nguyên tử:

```sql
UPDATE trips
SET available_seats = available_seats - ?
WHERE id = ?
  AND status = 'SCHEDULED'
  AND available_seats >= ?
  AND departure_time > ?
RETURNING price
```

Nếu không có dòng nào được cập nhật, backend mới đọc lại `Trip` để phân loại lý do lỗi (không tìm thấy, quá giờ đóng bán, hết ghế...). Tương tự, khi hủy vé, câu `UPDATE` hoàn ghế có kèm điều kiện không vượt quá `seat_capacity` của xe. Hiện chỉ còn các thao tác quản trị (cập nhật hoặc hủy chuyến) là giữ khóa hàng `Trip`.

### Giới hạn thời gian chờ (Timeout)
Để tránh tình trạng request treo kéo dài làm cạn connection pool khi DB bận:
- HikariCP chờ lấy connection tối đa **1 giây**.
- pgJDBC thiết lập sẵn `lock_timeout = 1,5 giây` và `statement_timeout = 2 giây` khi mở kết nối.
- Nếu vượt ngưỡng, API trả ngay mã `503 SERVICE_BUSY` để client biết và thử lại sau.

> Lưu ý: nếu sau này đặt PgBouncer ở chế độ `transaction` phía trước PostgreSQL, cần cấu hình `lock_timeout` và `statement_timeout` ở cấp role hoặc database thay vì gửi qua tham số kết nối của client.

### Sửa lỗi lệch múi giờ
Các cột `TIMESTAMP` (không múi giờ) trong DB lưu theo giờ Việt Nam (`booking.time-zone`) và ánh xạ trực tiếp sang `LocalDateTime` của Java mà không chuyển đổi. Pha 2 đã bỏ cấu hình `hibernate.jdbc.time_zone=UTC` vì nó từng làm giờ khởi hành bị lệch −7 tiếng.

## 5. Bản sao dự phòng và tách đọc/ghi (stack HA)

Khi chạy với `compose.ha.yaml`, tầng database có thêm một bản sao nóng:
- **`postgres`** đóng vai trò primary, **`postgres-standby`** là hot standby được khởi tạo bằng `pg_basebackup` và đồng bộ liên tục qua streaming replication.
- **`pg-failover-watcher`** theo dõi primary; nếu primary mất kết nối, tiến trình này tự gọi `pg_promote` để nâng `postgres-standby` lên làm primary mới.

| Biến kết nối | Cấu hình URL | Phạm vi sử dụng |
|---|---|---|
| `DB_URL` | `postgres,postgres-standby` (`targetServerType=primary`) | Mọi giao dịch ghi, job `migrate`, `worker`, và các truy vấn đọc thông thường |
| `DB_READ_URL` | `postgres-standby,postgres` (`targetServerType=preferSecondary`) | Chỉ các truy vấn gắn `@StandbyReadAllowed`: tìm chuyến, chi tiết chuyến, tra địa điểm |

Các truy vấn đọc dữ liệu cá nhân hoặc quản trị (lịch sử booking, thông tin tài khoản, danh sách quản trị) **vẫn đọc từ primary** để người dùng luôn thấy ngay dữ liệu mình vừa tạo hoặc sửa, tránh độ trễ đồng bộ từ standby. Nếu không đặt `DB_READ_URL`, toàn bộ hệ thống dùng chung một datasource như Pha 1.

## 6. Backup và khôi phục

Hệ thống cung cấp sẵn hai script vận hành và một overlay chạy định kỳ:

- **Tạo backup:** `scripts/ops/backup-postgres.sh [--native] [--out-dir DIR] [--keep N]`
  Chạy `pg_dump` định dạng custom kèm file kiểm tra toàn vẹn `.sha256`, tự động giữ `N` bản mới nhất (mặc định 7 bản).
- **Khôi phục & kiểm tra:** `scripts/ops/restore-postgres.sh [--native] [--verify-only|--force] <dump>`
  Kiểm tra checksum SHA-256 trước khi chạy. Mặc định script chạy ở chế độ `--verify-only`: khôi phục bản backup vào một DB tạm, kiểm tra số dòng và tính đúng đắn của số ghế, sau đó xóa DB tạm. Chỉ khi truyền `--force` script mới ghi đè lên DB thật.
- **Backup tự động:** `compose.backup.yaml` chạy thêm container sidecar thực hiện backup định kỳ theo `BACKUP_INTERVAL_SECONDS` (mặc định 3600 giây) và giữ `BACKUP_KEEP_COUNT` bản (mặc định 24 bản).
