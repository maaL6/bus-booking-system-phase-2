# Các cải tiến so với Pha 1

Vấn đề của bản Pha 1 (commit init `cc0ac24`); cải tiến, lý do tương ứng và số liệu chứng
minh. Số liệu hiệu năng lấy từ [`results/performance.md`](results/performance.md) (cùng ngân sách 4 CPU trên
Docker), số liệu chịu lỗi từ [`results/availability.md`](results/availability.md) (Kaggle CPU, 4 vCPU), số liệu security được từ kết quả CI `aad79a277f9af711b674ab4c43d6742b5c28b27e`

## Tóm tắt

| Nhóm | Vấn đề Pha 1 | Cải tiến chính | Kết quả |
|---|---|---|---|
| Đọc | PostgreSQL quá tải vì nạp cả entity, không phân trang, thiếu index | Projection SQL, phân trang, index V17, cache `redis-app` | Tìm chuyến 100 → 1.600 req/s |
| Đặt vé | Có thể đặt trùng khi client gửi lại; tranh ghế làm cạn pool | `Idempotency-Key`, trừ ghế bằng một câu `UPDATE`, admission theo chuyến, fail-fast 503 | Tranh 210 ghế: bán đúng 210, không lệch; đặt vé khi tìm chuyến dồn dập: p95 22 ms (init sập) |
| Chịu lỗi | Mỗi thành phần một bản; SMTP đồng bộ | Nhiều replica, gateway ×2 sau HAProxy, PostgreSQL standby, RabbitMQ 3 node, outbox | Restart backend: 43,85 % → 100 % thành công |
| Bảo mật | Backend lộ trực tiếp; JWT HS256 dùng chung secret; rate limit trong RAM | API Gateway, RS256, rate limit trên Redis | Request xấu bị chặn ở biên; giới hạn đúng khi có nhiều replica |
| Vận hành | Không health, metrics, backup, CI | Actuator, Prometheus/Grafana, backup/restore, CI/CD, harness đo tải | Lỗi thấy được trước người dùng; mọi thay đổi có test |

Cái giá: đặt vé thuần (S2) giảm từ 2.400 xuống 800 req/s, vì mỗi lượt đặt đi thêm HAProxy, gateway, kiểm JWT hai
lần, idempotency và admission (mục 7).

## 1. Đường đọc

### 1.1. Tìm chuyến bằng projection và phân trang

- **Vấn đề.** `GET /api/trips` nạp entity JPA kèm route, location, vehicle, operator và trả mọi chuyến khớp.
  Không lọc thì một lần gọi trả 276.195 chuyến (143 MB). PostgreSQL bão hòa ở 100 req/s.
- **Thay đổi.** `TripSearchRepositoryImpl` chạy một câu SQL chỉ lấy các cột cần cho kết quả tìm kiếm.
  Bốn API danh sách nhận `page`/`size` (mặc định 20, tối đa 100) với thứ tự cố định
  ([`api-changes.md`](api-changes.md)). Tìm chuyến chỉ trả chuyến còn mở bán.
- **Lý do.** Chi phí nằm ở số dòng và số cột phải đọc rồi map sang Java; giảm cả hai là cách rẻ nhất.
- **Kết quả.** Phản hồi không lọc 143 MB → 10 KB; năng lực tìm chuyến 100 → 1.600 req/s.

### 1.2. Index chọn theo EXPLAIN (V17)

- **Vấn đề.** V16 đã bỏ các index tăng tốc; tìm chuyến và lịch sử booking quét toàn bảng.
- **Thay đổi.** V17 thêm năm index, mỗi index chỉ được giữ khi xuất hiện trong plan của một truy vấn thật và làm
  thời gian chạy giảm ([`database-changes.md`](database-changes.md)).
- **Kết quả.** Ví dụ tìm theo tuyến 6,8 ms → 0,14 ms; lịch sử booking 13 ms → 0,02 ms. CPU PostgreSQL ở
  100 req/s tìm chuyến: 1,23 → 0,03 nhân.

### 1.3. Cache-aside trên `redis-app`

- **Vấn đề.** Danh sách địa điểm, chi tiết chuyến và kết quả tìm cùng tuyến được hỏi lặp lại, lần nào cũng vào DB.
- **Thay đổi.** `RedisAppCacheClient` cache địa điểm (60 s), chi tiết chuyến và kết quả tìm (15 s), principal JWT
  (60 s). Ghi dữ liệu thì tăng version của khóa sau commit, đọc dùng `MGET` một vòng. Redis lỗi hai lần liên tiếp
  thì circuit breaker mở 10 s và mọi lượt đọc đi thẳng DB.
- **Lý do.** Dữ liệu đọc nhiều, ít đổi; TTL ngắn giữ độ trễ dữ liệu ở mức chấp nhận được với số ghế còn trống.
  Circuit breaker để Redis không thành điểm chết mới.
- **Kết quả.** CPU PostgreSQL ở 1.600 req/s: 0,32 → 0,09 nhân. Năng lực không tăng thêm vì nút thắt đã chuyển sang
  tầng ứng dụng (HTTP, JSON, bảo mật). Dừng `redis-app` giữa tải: 100 % request vẫn thành công.

## 2. Đặt vé

### 2.1. Trừ ghế bằng một câu `UPDATE`

- **Vấn đề.** Pha 1 khóa hàng Trip (`PESSIMISTIC_WRITE`), nạp entity rồi mới trừ ghế: năm câu nạp dữ liệu liên
  quan trước khi ghi, khóa giữ lâu.
- **Thay đổi.** `TripRepository.reserveSeats` chạy
  `UPDATE trips ... WHERE id = ? AND status = 'SCHEDULED' AND available_seats >= ? AND departure_time > ? RETURNING price`.
  Chỉ khi không hàng nào được cập nhật mới đọc Trip để phân loại lỗi (404, 400, 409). Hủy vé hoàn ghế bằng một câu
  `UPDATE` không vượt sức chứa của xe.
- **Lý do.** Để PostgreSQL bảo đảm tính nguyên tử; đúng khi có nhiều replica, không cần khóa trong ứng dụng.
- **Kết quả.** Một lượt đặt thành công còn hai câu SQL nghiệp vụ. CPU PostgreSQL mỗi lượt đặt 0,28 → 0,18 ms.

### 2.2. `Idempotency-Key`

- **Vấn đề.** Client mất phản hồi rồi gửi lại thì có hai booking. Khi đã có gateway và lời khuyên "503 thì thử
  lại", việc gửi lại xảy ra thường xuyên.
- **Thay đổi.** Header `Idempotency-Key` tùy chọn, lưu trong bảng `booking_idempotency` (V18) cùng transaction với
  booking. Gửi lại cùng khóa, cùng nội dung: trả booking cũ. Cùng khóa, nội dung khác: `422`.
- **Lý do.** Điều kiện để retry an toàn.

### 2.3. Giờ đóng bán

- **Vấn đề.** Chuyến đã khởi hành nhưng còn `SCHEDULED` vẫn đặt được.
- **Thay đổi.** `BookingWindow`: chỉ bán khi giờ khởi hành sau `now + booking.cutoff-minutes`, tính theo
  `booking.time-zone` (mặc định `Asia/Ho_Chi_Minh`). Sửa luôn lỗi lệch múi giờ JDBC.

### 2.4. Admission theo chuyến và fail-fast

- **Vấn đề.** Hàng trăm người cùng tranh một chuyến thì cùng chờ khóa một hàng, chiếm hết connection pool, và
  request của chuyến khác chờ theo. Hệ thống sập dây chuyền thay vì từ chối bớt.
- **Thay đổi.**
  - `@TripAdmission`: mỗi chuyến đang có lượt đặt một semaphore công bằng riêng, chờ tối đa 500 ms, tối đa 128
    request xếp hàng; semaphore tự xóa khi rảnh, theo dõi tối đa 10.000 chuyến. Nằm ngoài transaction nên request
    chờ không giữ connection.
  - Timeout DB: chờ connection 1 s, `lock_timeout` 1,5 s, `statement_timeout` 2 s. Vượt thì trả
    `503 SERVICE_BUSY` kèm `Retry-After: 1`.
  - Deadlock / lỗi serialization (`40P01`, `40001`) được thử lại tối đa 2 lần, ngoài transaction, trong 2 s.
  - BCrypt giới hạn 4 lượt chạy đồng thời, chờ quá 100 ms thì `503`, để đợt đăng nhập dồn dập không chiếm hết CPU.
- **Lý do.** Từ chối sớm và rõ ràng tốt hơn để mọi request cùng timeout.
- **Kết quả.** Tranh 210 ghế (S3): bán đúng 210 ghế ở mọi lần đo, không lệch số. Đặt vé 300 req/s trong lúc tìm
  chuyến dồn dập (S4): p95 22 ms ở `current-pooled`, bản init sập.

## 3. Chịu lỗi

### 3.1. Nhiều replica và tắt máy êm

- **Vấn đề.** Restart backend làm rớt 56 % request (A1: chỉ 43,85 % thành công).
- **Thay đổi.** `backend` ×2, `backend-read` ×2. Gateway kiểm readiness mỗi 2 s, thử lại `GET` ở replica khác,
  circuit breaker cho từng instance (3 lỗi liên tiếp thì ngắt 10 s, trả ngay `503 UPSTREAM_UNAVAILABLE`). Khi tắt,
  backend báo not-ready nhưng vẫn phục vụ thêm 4 s (`PreStopDelayLifecycle`) rồi mới graceful shutdown.
- **Kết quả.** A1: 100 %, 0 lỗi 5xx; restart lần lượt hai replica: 100 %.

### 3.2. Gateway và load balancer biên

- **Vấn đề.** Một gateway: restart là rớt 34 % kết nối (A2: 66,11 %).
- **Thay đổi.** Hai gateway sau HAProxy (`leastconn`, `redispatch`, health check). Stack HA thêm `edge-lb-2` ở cổng
  dự phòng `8082` (cấu hình keepalived/VIP có sẵn nhưng Compose chưa chạy).
- **Kết quả.** A2: 100 %, 0 lỗi kết nối.

### 3.3. Outbox cho email OTP

- **Vấn đề.** Đăng ký gọi SMTP ngay trong request: Mailpit chết thì đăng ký trả `503`.
- **Thay đổi.** Ghi OTP (mã hóa AES-256-GCM) vào `outbox_events` cùng transaction với user. Relay lấy theo lô bằng
  `FOR UPDATE SKIP LOCKED` (lease 30 s), publish sang RabbitMQ có publisher confirm (publish lỗi quá 20 lần thì dòng chuyển `DEAD`);
  `worker` gửi SMTP, lỗi tạm thời thì thử lại qua hàng đợi trễ 2 s / 15 s, lỗi vĩnh viễn thì vào DLQ. Stack HA dùng RabbitMQ 3 node với quorum queue.
- **Lý do.** Tách phụ thuộc bên ngoài khỏi request; không mất OTP khi broker hoặc SMTP chết.
- **Kết quả.** A3: tắt Mailpit, đăng ký vẫn `201`, OTP được gửi bù khi Mailpit lên lại.

### 3.4. PostgreSQL dự phòng

- **Vấn đề.** Một PostgreSQL: DB chết là cả hệ thống chết.
- **Thay đổi.** Stack HA: primary + hot standby (streaming replication), `pg-failover-watcher` gọi `pg_promote` khi
  primary mất. JDBC dùng `targetServerType=primary` nên tự trỏ sang bản vừa promote. Các truy vấn công khai đánh
  dấu `@StandbyReadAllowed` (tìm chuyến, chi tiết chuyến, địa điểm) đọc từ standby trước; mọi truy vấn khác, kể cả
  `readOnly`, đọc primary để người dùng thấy ngay dữ liệu mình vừa ghi.
- **Kết quả.** A5: kill primary, promote mất 1,5 s, 100 % request thành công, ghi mới vẫn `201`.

### 3.5. Migration và backup

- Job `migrate` chạy Flyway một lần trước khi backend nhận tải, nên nhiều replica không cùng chạy migration.
- `scripts/ops/backup-postgres.sh` và `restore-postgres.sh`: dump kèm SHA-256, giữ N bản gần nhất; restore mặc
  định vào DB tạm và kiểm bất biến số ghế. Diễn tập (A6): RTO 26,9 s, 0 lệch ghế trên hơn 1 triệu booking.

## 4. Bảo mật

| Vấn đề Pha 1 | Thay đổi | Lý do |
|---|---|---|
| Backend lộ trực tiếp, mọi request rác đều tốn CPU backend | API Gateway: danh sách trắng route, chặn path lạ, giới hạn body, bắt buộc JSON, header bảo mật, CORS ở biên, TLS tùy chọn ([`api-gateway.md`](api-gateway.md)) | Chặn ở cửa và gom chính sách về một chỗ |
| JWT HS256: ai kiểm được token cũng ký được token | RS256: backend giữ khóa bí mật, gateway chỉ có khóa công khai | Quyền tối thiểu |
| Rate limit đếm trong RAM, nhân lên theo số replica | Gateway: token bucket trên `redis-edge` cho mọi route; backend: bộ đếm auth chung trong `redis-app` | Giới hạn đúng khi scale ngang |
| Không có kiểm thử bảo mật | ZAP (DAST), Semgrep (SAST), kiểm tra độc lập trên commit cũ, workflow báo cáo (`security/`) | Phát hiện hồi quy bảo mật trong CI |

Gateway kiểm token trước, backend vẫn kiểm lại (phòng thủ nhiều lớp). Redis của rate limit lỗi thì cho request đi
qua (fail-open) để rate limit không làm sập API.

## 5. Vận hành

- **Health:** `/actuator/health/liveness` và `readiness` (gồm DB, không gồm SMTP), dùng cho Docker healthcheck và
  gateway.
- **Metrics và cảnh báo:** Micrometer/Prometheus (RED, Hikari, trạng thái circuit breaker, backlog outbox, HAProxy),
  cảnh báo burn-rate cho SLO 99,9 % và p95 < 300 ms, dashboard Grafana.
- **CI/CD** (`.github/workflows/ci-cd.yml`): build và test backend (hai múi giờ), test gateway, smoke test Compose
  dựng cả stack, build image. Dependabot cập nhật dependency.
- **Kiểm thử chịu lỗi:** `scripts/smoke/compose-availability.sh` (13 kịch bản trên stack thật),
  `scripts/smoke/compose-ha.sh` (failover và định tuyến đọc).
- **Đo tải lặp lại được:** `load-tests/perf/` dựng `init` và bản hiện tại với cùng dữ liệu, cùng 4 CPU.

## 6. Thử nghiệm không giữ

Tách cứng nhóm đọc (`backend-read`) và nhóm ghi (`backend`) trên một máy: chia 1,4 CPU theo 0,8 / 0,6 thì cả hai
đường đều đạt 800 req/s, dồn thêm CPU cho bên nào thì bên kia giảm mạnh. Gộp một nhóm 2 × 0,7 CPU cho mọi route
(`current-pooled`) đạt 1.600 req/s ở tìm chuyến và p95 đặt vé 22 ms thay vì 533 ms. Khuyến nghị cho triển khai một
máy là bố cục gộp ([`architecture.md`](architecture.md) mục 6); bố cục tách vẫn có ích khi hai nhóm chạy trên máy
riêng.

## 7. Đánh đổi và giới hạn còn lại

- **Đặt vé thuần chậm hơn init** (S2: 2.400 → 800 req/s, một số lần đo 1.600). Mỗi lượt đặt đi qua thêm HAProxy,
  gateway, kiểm JWT hai lần, idempotency và admission. Đổi lại: không đặt trùng, không bán quá ghế, chịu lỗi.
- **`redis-edge` và `redis-app` mỗi cái một bản.** Có fail-open nên API không sập, nhưng tạm mất cache và rate limit
  chung.
- **Mọi thứ chạy trên một máy.** Máy chết thì hệ thống chết; bước tiếp theo là Kubernetes nhiều zone và operator
  PostgreSQL thay cho watcher tự viết.
- **Chưa có tracing phân tán và chaos test tự động.**
