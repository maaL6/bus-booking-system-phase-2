# 10. Kế hoạch nâng cấp và kết quả đo Availability

> **Trạng thái hiện tại (2026-12-03, nhánh `availability`, commit nền `f75202b`):**
> **Đã hoàn thành đo Baseline (Trước nâng cấp), Bước 1 (Multi-instance Backend + Graceful Shutdown + Gateway Load Balancing & Failover `GET`), Bước 2 (DB Transient Retry + BCrypt Bulkhead) và Bước 3 (`redis-app` Cache-Aside Fail-Open).** Chưa triển khai Bước 4.
> Tài liệu này ghi lại kết quả Baseline thực tế, lộ trình các bước nâng cấp Availability và bảng đối chiếu Trước / Sau cho từng bước.

---

## 10.1. Tóm tắt trạng thái Baseline

- **Đã đo xong Baseline chưa?** — **Rồi.** Đã hoàn thành cả 2 lớp kiểm thử trước khi sửa mã nguồn:
  1. **Kiểm thử hành vi chịu lỗi (9 kịch bản tự động):** [compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh) — đạt **9/9 PASS**.
  2. **Đo Availability định lượng (`A0`–`A3`) trên stack Compose có dữ liệu lớn:** [availability-probe.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/availability-probe.sh) sau khi nạp [generate_large_dataset.sql](file:///D:/demo/bus-booking-system-phase-2/load-tests/datasets/generate_large_dataset.sql) và warm-up.

---

## 10.2. Kết quả Baseline đã đo (Trước nâng cấp)

### 10.2.1. Lớp 1 — Bộ 9 kịch bản chịu lỗi (`scripts/compose-availability.sh`)

Chạy trên project tách biệt `busbooking-availability` (`compose.yaml`, 1 gateway + 1 redis-edge + 1 backend + 1 postgres + 1 mailpit), kết thúc bằng `Command exited with code 0`:

| # | Kịch bản | Kết quả | Ghi nhận hành vi hiện tại |
|---|---|---|---|
| 1 | Khởi động stack & chờ healthcheck | **PASS** | Toàn bộ 5 service lên và báo `healthy` |
| 2 | Health probe liveness/readiness & ẩn khỏi biên | **PASS** | Nội bộ trả `200` (`{"status":"UP"}`), không lộ details; ngoài cổng `8080` trả `404` |
| 3 | Probe đọc ổn định & tạo fixture | **PASS** | 20/20 request tới `/api/trips/{id}` và `/api/locations` trả `200` |
| 4 | Mất `mailpit` (SMTP) | **PASS** | Health & API đọc vẫn `200`; `POST /api/auth/register` fail nhanh `503 EMAIL_DELIVERY_UNAVAILABLE` (mất ~7s tính cả container `edge_curl` do `connectiontimeout=5000ms`) |
| 5 | Mất `redis-edge` & phục hồi | **PASS** | Gateway fail-open `200` trong `<= 2s`, probe vẫn `UP`; khi Redis lên lại, log `Rate limiter Redis recovered` và rate limit (`429`) hoạt động lại |
| 6 | Mất `backend` & phục hồi | **PASS** | Trả `503 UPSTREAM_UNAVAILABLE` + `Retry-After: 1` trong `<= 2s`, không lộ thông tin nội bộ; hồi phục về `200` khi backend lên lại |
| 7 | Mất `postgres` & phục hồi | **PASS** | `liveness` giữ `UP`, `readiness` đổi `503 DOWN`, API fail-fast `<= 6s`; tự phục hồi `200` không cần restart backend |
| 8 | Tranh chấp khóa hàng DB (`FOR UPDATE` 6s) | **PASS** | Trả `503 SERVICE_BUSY` + `Retry-After: 1` (nhờ `lock_timeout=2s`), ghế không đổi; gửi lại cùng `Idempotency-Key` sau khi nhả khóa trả `201` và trừ đúng 1 lần ghế |
| 9 | Restart `gateway` | **PASS** | Phục hồi về `200` và `readiness=UP` sau **16s** |

> **Lưu ý script trên Windows (Git Bash):** Trong quá trình chạy Baseline, [compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh) đã được chỉnh để tương thích Windows (`tr -d '\r\n'` khi sinh secret bằng `openssl`, `cygpath -m` cho `WORK_DIR`, `psql -Atq` khi lấy `SEEDED_TRIP_ID`, `xargs -P 10 -n 10` cho `catalog_burst`, ngưỡng `<= 8s` ở bài 4, và gộp `SELECT pg_sleep(6) FROM (... FOR UPDATE)` ở bài 8).

### 10.2.2. Lớp 2 — Đo Availability định lượng (`A0`–`A3`)

- **Điều kiện đo:** Stack Compose mặc định (`1` gateway, `1` backend), đã nạp [generate_large_dataset.sql](file:///D:/demo/bus-booking-system-phase-2/load-tests/datasets/generate_large_dataset.sql) và chạy warm-up 20s trước khi đo.
- **Tham số probe thực tế:** Do thông số mặc định của [availability-probe.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/availability-probe.sh), mỗi lượt `A0`/`A1`/`A2` chạy trong **30 giây**, chu kỳ **250 ms** (~4 req/s, dưới ngưỡng rate limit 20 req/s của gateway), xoay vòng `GET /api/trips`, `GET /api/locations` (~114–120 request/lượt).

| Mã | Kịch bản | Lượt đo | Tổng req | 2xx | 5xx | Conn/Timeout | Availability % | Latency (min / avg / p95 / max ms) |
|---|---|---|---:|---:|---:|---:|---:|---|
| **A0** | Bình thường (Steady State) | 1 | 120 | 120 | 0 | 0 | **100.00%** | `20.44 / 46.77 / 77.72 / 107.88` |
| **A1** | `docker compose restart backend` giữa chừng | Lượt 1 | 114 | 83 | 31 | 0 | **72.81%** | `15.05 / 57.46 / 127.91 / 1046.08` |
| **A1** | `docker compose restart backend` giữa chừng | Lượt 2 | 114 | 84 | 30 | 0 | **73.68%** | `14.48 / 57.73 / 125.99 / 1022.93` |
| **A1** | `docker compose restart backend` giữa chừng | Lượt 3 | 116 | 86 | 30 | 0 | **74.14%** | `14.55 / 55.68 / 108.56 / 1016.56` |
| **A1** | **Trung vị A1 (Baseline)** | **3 lượt** | **114** | **84** | **30** | **0** | **73.68%** | **`p95 = 125.99 ms`, `max = 1022.93 ms`** |
| **A2** | `docker compose restart gateway` giữa chừng | 1 | 120 | 96 | 0 | 24 | **80.00%** | `4.14 / 44.66 / 86.82 / 769.18` |
| **A3** | `docker compose stop mailpit` + `POST /api/auth/register` | 1 | 1 | — | 1 (`503`) | 0 | **`503 EMAIL_DELIVERY_UNAVAILABLE`** | **`0.643 s`** (connection refused nội bộ) |

### 10.2.3. Kết luận từ Baseline (Những điểm yếu cần nâng cấp)

1. **Điểm yếu #1 (SPOF ở tầng Backend — lộ rõ ở `A1`):** Vì [compose.yaml](file:///D:/demo/bus-booking-system-phase-2/compose.yaml#L106) chỉ chạy 1 backend (`container_name: busbooking-backend`) và Gateway chưa có Load Balancing + Retry, mỗi lần restart backend gây mất **~26% lưu lượng** (`73.68%` Availability, `30` lỗi `503` trong cửa sổ 30s).
2. **Điểm yếu #2 (Phụ thuộc SMTP đồng bộ — lộ rõ ở `A3`):** [EmailVerificationService.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/business/service/EmailVerificationService.java#L38-L39) gửi email ngay trong request nên khi `mailpit`/SMTP tắt, `POST /api/auth/register` trả `503 EMAIL_DELIVERY_UNAVAILABLE` dù tài khoản đã commit.
3. **Điểm yếu phụ (Gateway đơn, chưa có cache đọc & bulkhead):** Restart gateway (`A2`) gây rớt TCP ~6s (`80.00%` Availability, `24` lỗi `Conn/Timeout`). Ngoài ra, đường đọc luôn chạm PostgreSQL (chưa có `redis-app` fail-open) và chưa có bulkhead cho BCrypt / retry deadlock DB.

---

## 10.3. Lộ trình nâng cấp tiếp theo (4 bước)

Mỗi bước dưới đây sau khi triển khai đều phải **chạy lại đúng các bài đo tương ứng** (cùng chu kỳ `30s` / `250ms` hoặc bảng đo mở rộng thống nhất) và cập nhật kết quả vào mục `10.4`.

### Bước 1 — Loại bỏ SPOF Backend (Multi-instance + Graceful Shutdown + Gateway Retry)
- **Trạng thái:** **Đã triển khai & đo kiểm (2026-12-02)**
- **Thay đổi đã thực hiện:**
  1. Thêm `server.shutdown=graceful` và `spring.lifecycle.timeout-per-shutdown-phase=20s` vào [application.properties](file:///D:/demo/bus-booking-system-phase-2/src/main/resources/application.properties) và [gateway/application.yaml](file:///D:/demo/bus-booking-system-phase-2/gateway/src/main/resources/application.yaml).
  2. Trong [compose.yaml](file:///D:/demo/bus-booking-system-phase-2/compose.yaml): bỏ `container_name: busbooking-backend`, chạy `backend` với `deploy.replicas: ${BACKEND_REPLICAS:-2}` và `stop_grace_period: 25s`. Trong [compose.dev.yaml](file:///D:/demo/bus-booking-system-phase-2/compose.dev.yaml): ghim `replicas: 1` để giữ cổng debug `127.0.0.1:8086` không xung đột.
  3. Trên Gateway:
     - Đặt JVM DNS cache TTL `1s` trong [GatewayApplication.java](file:///D:/demo/bus-booking-system-phase-2/gateway/src/main/java/com/example/busbooking/gateway/GatewayApplication.java).
     - Thêm [BackendProperties.java](file:///D:/demo/bus-booking-system-phase-2/gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendProperties.java), [BackendRegistry.java](file:///D:/demo/bus-booking-system-phase-2/gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendRegistry.java) (tự mở rộng DNS multi-A-record cho hostname dịch vụ như `backend`, round-robin, probe `/actuator/health/readiness` mỗi `2s` khi có `> 1` instance, cooldown `5s` khi lỗi kết nối) và [BackendLoadBalancerFilter.java](file:///D:/demo/bus-booking-system-phase-2/gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendLoadBalancerFilter.java) (tự failover sang replica khác **chỉ cho `GET`** khi gặp lỗi transport trước header; không bao giờ retry HTTP 4xx/5xx hay `POST`/`PUT`/`DELETE`).
     - Bổ sung unit & integration test: [BackendRegistryTest.java](file:///D:/demo/bus-booking-system-phase-2/gateway/src/test/java/com/example/busbooking/gateway/upstream/BackendRegistryTest.java) và [BackendFailoverIntegrationTest.java](file:///D:/demo/bus-booking-system-phase-2/gateway/src/test/java/com/example/busbooking/gateway/BackendFailoverIntegrationTest.java).
  4. Cập nhật [compose-smoke.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-smoke.sh) và [compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh): bỏ `busbooking-backend` khỏi `FIXED_CONTAINER_NAMES`, tách bài 6 thành `6a` (tắt 1/2 replica vẫn `200`) và `6b` (tắt cả 2 replica trả `503 <= 4s`).
- **Kết quả thực tế sau Bước 1:**
  - **Gateway Maven `verify` (`./mvnw.cmd -B -ntp -f gateway/pom.xml verify`):** **271/271 tests PASS** (0 failures, 0 errors, 0 skipped — bao gồm `BackendRegistryTest` và `BackendFailoverIntegrationTest`).
  - **Compose Availability Suite (`compose-availability.sh --no-build`):** **10/10 PASS** (`6a`: `10/10 GET -> 200` khi tắt 1/2 replica; `6b`: `503` khi tắt cả 2 replica và tự phục hồi `200`; `9`: gateway restart `13s`).
  - **Đo định lượng trên cùng dataset lớn (`availability-probe.sh`, chu kỳ `250ms`):**
    - `A0` (Bình thường, 30s): `43/43` (**`100.00%`**), `0` lỗi `5xx`, `min=33.43 / avg=59.32 / p95=97.21 / max=120.86 ms`.
    - `A1` (Restart `backend-1` giữa chừng, 30s × 3 lượt):
      - Lượt 1: `45/45` (**`100.00%`**), **`0` lỗi `5xx`**, `p95=177.01 ms`, `max=309.98 ms`
      - Lượt 2: `45/45` (**`100.00%`**), **`0` lỗi `5xx`**, `p95=123.35 ms`, `max=383.22 ms`
      - Lượt 3: `44/44` (**`100.00%`**), **`0` lỗi `5xx`**, `p95=233.69 ms`, `max=287.71 ms`
      - **Trung vị A1:** **`100.00%` / `0` lỗi `5xx`** (tăng từ **`73.68%` / `30` lỗi `5xx`** ở Baseline).
    - `A1-Rolling` (Restart lần lượt `backend-1` → chờ healthy → `backend-2` trong 45s): `69/69` (**`100.00%`**), **`0` lỗi `5xx`**, `p95=165.61 ms`, `max=463.39 ms`.
    - Log gateway ghi nhận `BackendRegistry` tự phát hiện `http://172.28.10.2:8085` unready khi restart và tự đưa lại vào pool sau ~15s khi ready trở lại.

### Bước 2 — Chịu lỗi nội bộ Backend (DB Transient Retry + Bulkhead BCrypt/DB)
- **Trạng thái:** **Đã triển khai và đo kiểm** (chỉ giữ lại mục tách Flyway job cho lúc scale nhanh nhiều replica cùng khởi động).
- **Thay đổi đã thực hiện:**
  1. **Transient DB Concurrency Retry ngoài `@Transactional`:** Thêm [TransientDatabaseRetryConfig.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/config/TransientDatabaseRetryConfig.java) dùng `DefaultPointcutAdvisor` (`Ordered.HIGHEST_PRECEDENCE`) bọc ngoài `BookingService.create` và `BookingService.cancel`; thử lại tối đa `booking.transient-retry.max-retries=2` lần với backoff `booking.transient-retry.backoff-ms=50` ms (`50 ms`, `100 ms`) chỉ khi chuỗi nguyên nhân có `SQLException` với SQLState `40P01` (deadlock) hoặc `40001` (serialization failure). Không retry `55P03` (`lock_timeout`), `57014` (`statement_timeout`) hay cạn connection pool để giữ cơ chế fast-fail `503 SERVICE_BUSY` (đã có bài test đơn vị ở [TransientDatabaseRetryConfigTest.java](file:///D:/demo/bus-booking-system-phase-2/src/test/java/com/example/busbooking/config/TransientDatabaseRetryConfigTest.java)).
  2. **Bulkhead BCrypt bảo vệ CPU đường đọc/đặt vé:** Thêm [ServiceBusyException.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/domain/exception/ServiceBusyException.java), cấu hình `Semaphore` công bằng (`fair=true`) trong [BCryptPasswordHasher.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/security/BCryptPasswordHasher.java) với `auth.bcrypt.bulkhead-enabled=true`, `auth.bcrypt.max-concurrent=4`, `auth.bcrypt.acquire-timeout-ms=100` (kiểm tra độ dài/định dạng hash trước khi lấy permit; nhả permit trong `finally`), và xử lý tại [GlobalExceptionHandler.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/exception/GlobalExceptionHandler.java) trả HTTP `503 SERVICE_BUSY` + `Retry-After: 1` (đã cấu hình qua [application.properties](file:///D:/demo/bus-booking-system-phase-2/src/main/resources/application.properties) và [compose.yaml](file:///D:/demo/bus-booking-system-phase-2/compose.yaml), test tại [BCryptBulkheadTest.java](file:///D:/demo/bus-booking-system-phase-2/src/test/java/com/example/busbooking/security/BCryptBulkheadTest.java) và [ServiceBusyExceptionHandlerTest.java](file:///D:/demo/bus-booking-system-phase-2/src/test/java/com/example/busbooking/exception/ServiceBusyExceptionHandlerTest.java)).
  3. *(Chưa làm — tùy chọn khi scale nhanh)* Tách bước chạy Flyway thành job/container chạy trước khi nâng replica backend.
- **Kết quả kiểm thử & đo kiểm sau Bước 2:**
  - **Backend unit + integration (`./mvnw verify`):** **`389/389` PASS** (`0` Failures, `0` Errors, `0` Skipped — chạy với PostgreSQL 16 test trên port `55433`, bao gồm cả `DatabaseTimeoutIntegrationTest`, `BCryptBulkheadTest`, `ServiceBusyExceptionHandlerTest`, `TransientDatabaseRetryConfigTest`).
  - **Bộ 10 kịch bản chịu lỗi ([compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh)):** **`10/10 PASS`** (kịch bản `8` DB lock contention tiếp tục trả nhanh `503 SERVICE_BUSY` + `Retry-After: 1` và retry cùng `Idempotency-Key` thành `201 Created` sau khi nhả lock).
  - **Đo A/B dưới burst login (`24` luồng `POST /api/auth/login` liên tục song song `availability-probe.sh --duration 20 --interval-ms 250 --min-availability 0`, 2 backend, tắt rate-limit tạm thời để ép thẳng tới lớp BCrypt):**
    - **Trước (tắt bulkhead, `AUTH_BCRYPT_BULKHEAD_ENABLED=false`):** `GET /api/trips` `17/17` (`100.00%`), `min=22.90 ms`, `avg=65.28 ms`, **`p95=264.90 ms`**, `max=264.90 ms` (login flood: `1029` req, `HTTP 401: 1029`).
    - **Sau (bật bulkhead, `max=4`, `wait=100ms`):** `GET /api/trips` `18/18` (`100.00%`), `min=18.06 ms`, `avg=43.30 ms`, **`p95=81.25 ms`**, `max=81.25 ms` — **giảm độ trễ `p95` đường đọc >3 lần** (login flood: `942` req, `HTTP 401: 941`, `HTTP 503: 1`).

### Bước 3 — Redis App (`Cache-Aside`, Fail-Open) cho Đường đọc & Principal
- **Trạng thái:** **Đã triển khai và đo kiểm**
- **Thay đổi đã thực hiện:**
  1. **Hạ tầng `redis-app` tách biệt trên mạng `data`:** Thêm dependency `spring-boot-starter-data-redis` ([pom.xml](file:///D:/demo/bus-booking-system-phase-2/pom.xml)), service `redis-app` (`redis:7.4`, `--maxmemory 128mb --maxmemory-policy allkeys-lru`, yêu cầu `REDIS_APP_PASSWORD`) vào [compose.yaml](file:///D:/demo/bus-booking-system-phase-2/compose.yaml), cập nhật [.env.example](file:///D:/demo/bus-booking-system-phase-2/.env.example), [ci-cd.yml](file:///D:/demo/bus-booking-system-phase-2/.github/workflows/ci-cd.yml) và [compose-smoke.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-smoke.sh).
  2. **Lớp Cache-Aside fail-open & Circuit Breaker:** Tạo [AppCacheProperties.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/cache/AppCacheProperties.java), [AppCacheCircuitBreaker.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/cache/AppCacheCircuitBreaker.java) (ngắt mạch sau `2` lỗi trong `10s`, probe `HALF_OPEN` đơn luồng, throttle log không lộ credential), [AppCacheClient.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/cache/AppCacheClient.java), [NoOpAppCacheClient.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/cache/NoOpAppCacheClient.java), [RedisAppCacheClient.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/cache/RedisAppCacheClient.java) (key có version dùng `MGET` 1 RTT ngăn stale-write race), và [RedisCacheConfig.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/cache/RedisCacheConfig.java) (`DisconnectedBehavior.REJECT_COMMANDS`).
  3. **Cache DTO, Principal & Xóa cache `AFTER_COMMIT`:** Gắn vào [LocationController.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/api/controller/LocationController.java) (TTL `60s`), [TripController.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/api/controller/TripController.java) (TTL `15s` cho chi tiết và tìm chuyến), [CurrentUserLoader.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/security/CurrentUserLoader.java) & [AuthConfig.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/config/AuthConfig.java) (TTL `60s`). Mọi ghi DB ở [LocationRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/LocationRepositoryAdapter.java), [TripRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/TripRepositoryAdapter.java), [RouteRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/RouteRepositoryAdapter.java), [VehicleRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/VehicleRepositoryAdapter.java), [BusOperatorRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/BusOperatorRepositoryAdapter.java), [RoleManagementRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/RoleManagementRepositoryAdapter.java), [EmailVerificationRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/EmailVerificationRepositoryAdapter.java) và [UserRepositoryAdapter.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/data/adapter/UserRepositoryAdapter.java) đều chỉ invalidation `AFTER_COMMIT`; số ghế thật vẫn kiểm tra nguyên tử tại PostgreSQL.
  4. **Timeout `100 ms` & tách khỏi Health/Readiness:** Cấu hình `spring.data.redis.timeout=100`, `spring.data.redis.connect-timeout=100`, `management.health.redis.enabled=false` trong [application.properties](file:///D:/demo/bus-booking-system-phase-2/src/main/resources/application.properties) và kiểm tra tại [HealthEndpointIntegrationTest.java](file:///D:/demo/bus-booking-system-phase-2/src/test/java/com/example/busbooking/integration/HealthEndpointIntegrationTest.java).
  5. **Test & Kịch bản chịu lỗi:** Thêm [AppCacheCircuitBreakerTest.java](file:///D:/demo/bus-booking-system-phase-2/src/test/java/com/example/busbooking/cache/AppCacheCircuitBreakerTest.java), [RedisAppCacheClientTest.java](file:///D:/demo/bus-booking-system-phase-2/src/test/java/com/example/busbooking/cache/RedisAppCacheClientTest.java) và kịch bản `10` trong [compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh) (cũng cập nhật bài `7` phân tách cache warm vẫn `200` khi DB dừng với read uncached fail-fast `<= 6s`).
- **Kết quả kiểm thử & đo kiểm sau Bước 3:**
  - **Backend unit + integration (`./mvnw verify`):** **`393/393` PASS** (`0` Failures, `0` Errors, `0` Skipped).
  - **Smoke test ([compose-smoke.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-smoke.sh)):** **`16/16 PASS`**.
  - **Bộ kịch bản chịu lỗi ([compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh)):** **`11/11 PASS`** (`1..9`, `6a`, `6b`, và **`10` dừng `redis-app`**: tất cả đường đọc & `/api/auth/me` vẫn **`200` trong `<= 2s`**, readiness giữ **`UP`**, circuit breaker tự phục hồi khi `redis-app` chạy lại).
  - **Đo `A0` (`30s`, `250ms`, `tripId=1` trên `generate_large_dataset.sql`, 2 replica backend):**
    - **Tắt cache (`APP_CACHE_ENABLED=false`):** `70/70` (`100.00%`), `min=14.17 ms`, `avg=26.91 ms`, **`p95=47.16 ms`**, `max=58.24 ms`.
    - **Bật cache (`APP_CACHE_ENABLED=true`):** `73/73` (`100.00%`), `min=12.11 ms`, `avg=17.03 ms`, **`p95=28.60 ms`**, `max=98.22 ms` — **giảm `avg` ~37% (`26.91 → 17.03 ms`) và `p95` ~39% (`47.16 → 28.60 ms`)**.

### Bước 4 — Tách SMTP khỏi Request Path (Transactional Outbox + RabbitMQ + Worker)
- **Trạng thái:** *Chưa triển khai*
- **Thay đổi dự kiến:**
  1. Migration `V19__create_outbox_events.sql`.
  2. Trong [EmailVerificationService.java](file:///D:/demo/bus-booking-system-phase-2/src/main/java/com/example/busbooking/business/service/EmailVerificationService.java), ghi sự kiện `UserRegistered` / `VerificationRequested` vào `outbox_events` trong cùng transaction thay vì gọi `sender.send(...)` đồng bộ (không lưu OTP dạng rõ vào outbox).
  3. Thêm `rabbitmq` và `worker` (chạy cùng image backend với profile `worker`) trên mạng `data` để relay outbox (`SKIP LOCKED`), gửi email với retry + DLQ.
  4. Cập nhật bài 4 của [compose-availability.sh](file:///D:/demo/bus-booking-system-phase-2/scripts/compose-availability.sh): khi `mailpit` dừng, `POST /api/auth/register` phải trả `201`, và khi `mailpit` bật lại thì OTP tự động được gửi tới Mailpit.
- **Thử nghiệm sau Bước 4:**
  - Chạy lại `compose-availability.sh` và kịch bản `A3` (`stop mailpit` + `POST /api/auth/register`, sau đó `start mailpit` kiểm tra email đến).
- **Mục tiêu kỳ vọng:** `A3` chuyển từ **`503 EMAIL_DELIVERY_UNAVAILABLE` → `201 Created` (`< 200 ms`)**, email tự gửi bù khi SMTP phục hồi.
- **Kết quả thực tế sau Bước 4:** *(Chưa đo — điền sau khi hoàn thành Bước 4)*

---

## 10.4. Bảng tổng hợp đối chiếu Trước vs. Sau (Tracking Matrix)

| Kịch bản / Chỉ số | Baseline (Trước nâng cấp) | Sau Bước 1 (Multi-backend + Retry + Graceful) | Sau Bước 2 (+ DB Retry + BCrypt Bulkhead) | Sau Bước 3 (+ Redis App) | Sau Bước 4 (+ Outbox/RabbitMQ) |
|---|---|---|---|---|---|
| **Bộ test chịu lỗi** (`compose-availability.sh`) | **9/9 PASS** | **10/10 PASS** *(bao gồm `6a` tắt 1/2 backend vẫn `200`)* | **10/10 PASS** *(test backend `389/389 PASS`)* | **11/11 PASS** *(thêm bài `10` mất `redis-app`; smoke `16/16 PASS`, test backend `393/393 PASS`)* | *Chờ triển khai* |
| **A0 — Bình thường** (`250ms`, `30s`) | **100.00%**, `p95 = 77.72 ms` | **100.00%**, `p95 = 97.21 ms` | *(Đo A/B dưới burst login: `p95` giảm từ `264.90 ms` xuống **`81.25 ms`**)* | **`100.00%`**, `avg = 17.03 ms`, **`p95 = 28.60 ms`** *(so với tắt cache `26.91 / 47.16 ms`)* | *Chờ đo* |
| **A1 — Restart / tắt 1 `backend`** (trung vị 3 lượt) | **73.68%**, `30` lỗi `5xx`, `p95 = 125.99 ms`, `max = 1022.93 ms` | **`100.00%`, `0` lỗi `5xx`**, trung vị `p95 = 177.01 ms`, `max = 309.98 ms` *(rolling 2 node: `100.00%`, `0` lỗi `5xx`)* | *(Kế thừa failover Bước 1; chưa đo riêng `A1` mới)* | *(Kế thừa failover Bước 1; chưa đo riêng `A1` mới)* | *Chờ đo* |
| **A2 — Restart `gateway`** (`30s`, `250ms`) | **80.00%**, `24` lỗi `Conn/Timeout` | *Chờ đo* | *Chờ đo* | *Chờ đo* | *Chờ đo* |
| **A3 — `mailpit` dừng + `POST /api/auth/register`** | **`503 EMAIL_DELIVERY_UNAVAILABLE`** (`0.643 s`) | *Chờ đo* | *Chờ đo* | *Chờ đo* | *Mục tiêu: `201 Created` (`< 200 ms`)* |
| **Mất `redis-app`** *(mới từ Bước 3)* | *(Chưa có)* | *(Chưa có)* | *(Chưa có)* | **`100%` (`200`, `<= 2s`)**, readiness `UP`, tự hồi phục | *Chờ đo* |
