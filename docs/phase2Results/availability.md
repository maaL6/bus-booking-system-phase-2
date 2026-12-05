# Báo cáo Nâng cấp & Kết quả Đo Availability (Pha 2)

> **Phạm vi & Trạng thái:** Đã hoàn tất **đo Baseline (Trước nâng cấp)** và triển khai, đo kiểm, CI/CD toàn bộ **4 giai đoạn nâng cấp Availability** trên nhánh `availability` (đã hợp nhất vào `main` qua Pull Request `#40`, merge commit `afbc250`, nền gốc `f75202b`).
> **Thư mục tài liệu:** `docs/phase2Results/availability.md` (thay thế và hoàn thiện từ bản kế hoạch `docs/10-availability.md`).

---

## 1. Tóm tắt điều hành (Executive Summary)

Trước khi nâng cấp, kiến trúc Docker Compose mặc định tồn tại hai điểm nghẽn Availability nghiêm trọng:
1. **Single Point of Failure ở tầng Backend (`A1 = 73.68%`):** Chỉ có `1` container `backend` và Gateway chưa có cơ chế phát hiện instance lỗi hay failover `GET`, nên mỗi lần restart backend gây mất ~26% request (`30` lỗi `5xx` trong 30 giây).
2. **Phụ thuộc SMTP đồng bộ trên luồng HTTP (`A3 = 503`):** `POST /api/auth/register` và `resend-verification` gọi SMTP trực tiếp trong request nên khi `mailpit`/SMTP ngừng hoạt động, đăng ký trả ngay `503 EMAIL_DELIVERY_UNAVAILABLE` và người dùng không tự nhận lại được mã sau đó.

Sau **4 giai đoạn nâng cấp**, hệ thống đạt các chỉ số thực nghiệm sau trên tập dữ liệu lớn ([generate_large_dataset.sql](../../load-tests/datasets/generate_large_dataset.sql)):

| Chỉ số / Kịch bản | Baseline (Trước nâng cấp) | Sau hoàn thiện (Bước 1 → 4) | Mức cải thiện |
|---|---|---|---|
| **Availability bình thường (`A0`)** | `100.00%`, `p95 = 77.72 ms` | **`100.00%`, `avg = 18.01 ms`, `p95 = 22.06 ms`** | Giảm `p95` **~3.5×** |
| **Restart 1 `backend` (`A1`, trung vị 3 lượt)** | `73.68%`, **`30` lỗi `5xx`**, `p95 = 125.99 ms` | **`100.00%`, `0` lỗi `5xx`, `p95 = 40.54 ms`** | Xóa sạch `5xx`, giảm `p95` **~3.1×** |
| **Rolling restart cả 2 `backend` (`A1-Rolling`)** | *(Không khả dụng với 1 node)* | **`100.00%` (`96/96`), `0` lỗi `5xx`** | Zero-downtime rolling deploy |
| **Đọc dưới burst `POST /api/auth/login` (A/B Bước 2)** | `p95 = 264.90 ms` *(tắt bulkhead)* | **`p95 = 81.25 ms`** *(bật bulkhead `max=4`)* | Giảm `p95` đường đọc **> 3×** |
| **Mất `redis-app` (Bước 3–4)** | *(Chưa có cache đọc)* | **`100.00%` (`200`, `<= 2s`), `readiness UP`** | Fail-open hoàn toàn + tự phục hồi |
| **Mất SMTP `mailpit` + Đăng ký (`A3`)** | `503 EMAIL_DELIVERY_UNAVAILABLE` (`0.643 s`) | **`201 Created` (`0.580 s`)**, OTP tự gửi bù sau **`2 s` (`verify -> 204`)** | Cắt hoàn toàn lỗi SMTP khỏi HTTP |
| **Bộ test chịu lỗi ([compose-availability.sh](../../scripts/compose-availability.sh))** | `9/9 PASS` | **`11/11 PASS`** *(gồm `6a` tắt 1/2 backend, `10` tắt `redis-app`)* | Bao phủ đủ kịch bản lỗi thật |
| **Bộ test tự động** | Baseline | Backend **`403/403` PASS**, Gateway **`271/271` PASS**, Smoke **`16/16` PASS** | Đều xanh trên local & CI `#86` |

---

## 2. Kiến trúc Availability sau khi hoàn thiện

Hệ thống giữ nguyên kiến trúc **Modular Monolith** cùng cơ chế cô lập **3 mạng Docker** trong [compose.yaml](../../compose.yaml), chỉ mở duy nhất cổng `8080` tại `gateway`:

```mermaid
flowchart LR
    Client["Client (HTTPS/HTTP :8080)"] -->|edge network| GW["API Gateway (:8080 / :8081)"]
    GW <-->|"rate-limit fail-open (50ms)"| RE[("redis-edge (64MB volatile-ttl)")]

    GW -->|"app network 172.28.10.10 - RR + GET failover"| B1["backend-1 (:8085)"]
    GW -->|"app network 172.28.10.10 - readiness probe 2s"| B2["backend-2 (:8085)"]

    subgraph DATA["data network (internal)"]
        direction LR
        B1 --> PG[("PostgreSQL 16 (Source of Truth)")]
        B2 --> PG
        B1 <-->|"cache fail-open (100ms + CB)"| RA[("redis-app (128MB allkeys-lru)")]
        B2 <-->|"cache fail-open (100ms + CB)"| RA
        WK["worker (profile: dev,worker)"] -->|"SKIP LOCKED relay"| PG
        WK <-->|"AMQP exchange / retry TTL / DLQ"| MQ[["RabbitMQ 3.13"]]
        WK -->|"SMTP (retry non-blocking)"| MP["Mailpit / SMTP"]
    end
```

### Vai trò chịu lỗi của từng thành phần

| Thành phần | Mạng Docker | Replica / Port | Cơ chế Availability & Fail-behavior |
|---|---|---|---|
| **gateway** | `edge`, `app` (`172.28.10.10`) | `1` container (`:8080`, nội bộ `:8081`) | Graceful shutdown `20s`, mở rộng DNS `1s`, probe `/actuator/health/readiness` của `backend` mỗi `2s`, failover `GET` khi lỗi transport trước header |
| **redis-edge** | `edge` | `1` container (không publish port) | Bucket rate limit L1; khi dừng/treo `gateway` **fail-open** sau `50ms`, ghi log throttled `10s`, tự phục hồi |
| **backend** | `app`, `data` | `2` replicas (`BACKEND_REPLICAS=2`, `:8085`) | Graceful shutdown `20s`, retry deadlock/serialization `40P01`/`40001` ngoài `@Transactional`, Bulkhead BCrypt `503`, Redis Cache-Aside fail-open, ghi `outbox_events` cùng TX DB |
| **redis-app** | `data` | `1` container (`--maxmemory 128mb allkeys-lru`) | Cache DTO đọc & principal JWT; tách khỏi `/actuator/health/readiness` (`management.health.redis.enabled=false`); timeout `100ms` + Circuit Breaker fail-open |
| **postgres** | `data` | `1` container (`busbooking-db`) | `lock_timeout=2s`, `statement_timeout=3s`, `pool_timeout=3s` → fail-fast `503 SERVICE_BUSY`; trừ/nhả ghế nguyên tử và `outbox_events` ACID |
| **rabbitmq** | `data` | `1` container (`rabbitmq:3.13`) | Broker trung gian bền vững (exchange `busbooking.verification.exchange`, main queue, retry TTL loopback queue, DLQ); mất RabbitMQ được `outbox_events` đệm lại ở Postgres và không làm `backend` down |
| **worker** | `data` | `1` container (`SPRING_PROFILES_ACTIVE=dev,worker`) | Cùng image backend (`spring.flyway.enabled=false`); `OutboxRelay` chiếm row bằng `SKIP LOCKED` + lease `30s`; consumer giải niêm OTP `AES-256-GCM` gửi SMTP, retry qua delay queue rồi đẩy DLQ nếu quá ngưỡng |
| **mailpit** | `data` | `1` container (`busbooking-docker-mailpit`) | Máy chủ SMTP thử nghiệm; tách khỏi `health/readiness` (`management.health.mail.enabled=false`) |

---

## 3. Phương pháp kiểm thử & Kịch bản đo

Để đảm bảo không chỉ "chạy được" mà thực sự giữ Availability khi có sự cố, hệ thống được kiểm chứng qua **4 lớp** sau mỗi giai đoạn:

1. **Lớp 1 — Unit & Integration Test (Maven `verify`):**
   - Backend chạy với PostgreSQL 16 (cổng `55433`), cả 2 múi giờ `UTC` và `Asia/Ho_Chi_Minh`.
   - Gateway chạy với `gateway/pom.xml verify`, dùng Testcontainers Redis thật (`redis:7.4`) và `StubBackend` / `RawBackend`.
2. **Lớp 2 — Smoke & Cô lập mạng ([compose-smoke.sh](../../scripts/compose-smoke.sh)):**
   - Dựng stack Compose đầy đủ (`>= 9` container) với secret sinh mới; kiểm tra chỉ `gateway:8080` mở port ra host, mạng `edge` không chạm được `backend`/`postgres`/`redis-app`/`rabbitmq`, đăng ký → OTP Mailpit → verify → login → JWT → rate limit `429` → mất `redis-edge` fail-open & phục hồi (**16 bài PASS**).
3. **Lớp 3 — Fault-Injection tự động ([compose-availability.sh](../../scripts/compose-availability.sh)):**
   - Gồm **11 kịch bản** (`1`, `2`, `3`, `4`, `5`, `6a`, `6b`, `7`, `8`, `9`, `10`) kiểm tra chủ động rút nguồn / khóa dòng DB / khởi động lại từng dịch vụ.
4. **Lớp 4 — Đo định lượng trên dữ liệu lớn ([availability-probe.sh](../../scripts/availability-probe.sh) + [generate_large_dataset.sql](../../load-tests/datasets/generate_large_dataset.sql)):**
   - Nạp dữ liệu lớn vào `postgres`, warm-up JVM/Hikari/cache, sau đó probe xoay vòng `GET /api/trips`, `GET /api/locations`, `GET /api/trips/{tripId}` với chu kỳ `250 ms` (`~4 req/s`, tránh chạm ngưỡng rate limit `20 req/s` của `catalog-read`) trong `30 s` (hoặc `45 s` cho `A1-Rolling`):
     - **`A0`:** Trạng thái bình thường (Steady State).
     - **`A1`:** `docker restart` container `backend-1` giữa chừng (đo `3` lượt độc lập, lấy trung vị).
     - **`A1-Rolling`:** Restart tuần tự `backend-1` → chờ healthy → restart `backend-2` trong `45 s`.
     - **`A2`:** `docker compose restart gateway` giữa chừng.
     - **`A3`:** `docker compose stop mailpit` + `POST /api/auth/register`, sau đó `start mailpit` xác minh OTP gửi bù.

---

## 4. Kết quả Baseline (Trước khi nâng cấp)

Baseline được đo trên nền `f75202b` với `1` `gateway`, `1` `redis-edge`, `1` `backend`, `1` `postgres`, `1` `mailpit`:

- **Bộ test chịu lỗi (`compose-availability.sh`):** **`9/9 PASS`** (chưa có bài `6a` multi-backend và bài `10` `redis-app`).
- **Kết quả định lượng (`A0`–`A3`):**

| Mã | Kịch bản | Lượt | Tổng req | 2xx | 5xx | Conn/Timeout | Availability | Latency (`min / avg / p95 / max` ms) |
|---|---|---:|---:|---:|---:|---:|---|---|
| **A0** | Bình thường (`30s`, `250ms`) | 1 | 120 | 120 | 0 | 0 | **100.00%** | `20.44 / 46.77 / 77.72 / 107.88` |
| **A1** | Restart `backend` (Lượt 1) | 1 | 114 | 83 | 31 | 0 | **72.81%** | `15.05 / 57.46 / 127.91 / 1046.08` |
| **A1** | Restart `backend` (Lượt 2) | 1 | 114 | 84 | 30 | 0 | **73.68%** | `14.48 / 57.73 / 125.99 / 1022.93` |
| **A1** | Restart `backend` (Lượt 3) | 1 | 116 | 86 | 30 | 0 | **74.14%** | `14.55 / 55.68 / 108.56 / 1016.56` |
| **A1** | **Trung vị A1 (Baseline)** | **3** | **114** | **84** | **30** | **0** | **73.68%** | **`p95 = 125.99 ms`, `max = 1022.93 ms`** |
| **A2** | Restart `gateway` (`30s`, `250ms`) | 1 | 120 | 96 | 0 | 24 | **80.00%** | `4.14 / 44.66 / 86.82 / 769.18` |
| **A3** | `stop mailpit` + `POST /api/auth/register` | 1 | 1 | — | 1 (`503`) | 0 | **`503 EMAIL_DELIVERY_UNAVAILABLE`** | **`0.643 s`** |

---

## 5. Chi tiết thực thi theo từng bước

### Giai đoạn 1 — Loại bỏ SPOF Backend (Multi-instance + Graceful Shutdown + Gateway `GET` Failover)

#### Những gì đã thực hiện
1. **Graceful Shutdown trên cả Backend & Gateway:**
   - Cấu hình `server.shutdown=graceful` và `spring.lifecycle.timeout-per-shutdown-phase=20s` tại [application.properties](../../src/main/resources/application.properties#L4-L5) và [application.yaml](../../gateway/src/main/resources/application.yaml#L3-L20). Khi nhận `SIGTERM`, Spring lật readiness sang `OUT_OF_SERVICE` và chờ hoàn tất request đang bay tối đa `20s`.
2. **Scale `backend` lên 2 replicas trong Compose:**
   - Trong [compose.yaml](../../compose.yaml): bỏ `container_name: busbooking-backend` cố định, chạy `deploy.replicas: ${BACKEND_REPLICAS:-2}` và `stop_grace_period: 25s`.
   - Trong [compose.dev.yaml](../../compose.dev.yaml#L24-L30): ghim `replicas: 1` để giữ port local debug `127.0.0.1:8086` không xung đột.
3. **Gateway Discovery, Readiness Probing & Failover `GET`:**
   - [GatewayApplication.java](../../gateway/src/main/java/com/example/busbooking/gateway/GatewayApplication.java#L28-L32): đặt `networkaddress.cache.ttl=1` và `networkaddress.cache.negative.ttl=1` để JVM nhận IP replica mới trong Docker DNS ngay.
   - [BackendProperties.java](../../gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendProperties.java) & [BackendRegistry.java](../../gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendRegistry.java): mở rộng DNS multi-A-record cho `backend`, điều phối round-robin, định kỳ `2s` probe `/actuator/health/readiness` (timeout `1s`) khi có `> 1` instance, và đánh dấu cooldown `5s` cho node gặp lỗi transport.
   - [BackendLoadBalancerFilter.java](../../gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendLoadBalancerFilter.java): chọn tối đa `3` ứng viên cho `GET` (`max-get-attempts=3`), chỉ failover sang replica kế tiếp khi gặp `ConnectException` / `UnknownHostException` / `PrematureCloseException` **trước khi nhận response header**. **Không bao giờ** retry `POST`/`PUT`/`DELETE` hay phản hồi `4xx`/`5xx`.
4. **Kiểm thử:**
   - Thêm [BackendRegistryTest.java](../../gateway/src/test/java/com/example/busbooking/gateway/upstream/BackendRegistryTest.java) và [BackendFailoverIntegrationTest.java](../../gateway/src/test/java/com/example/busbooking/gateway/BackendFailoverIntegrationTest.java).
   - Cập nhật [compose-availability.sh](../../scripts/compose-availability.sh): tách bài `6` thành `6a` (tắt `1/2` replica backend → `10/10 GET -> 200`) và `6b` (tắt cả `2` replica → `503 UPSTREAM_UNAVAILABLE <= 4s`).

#### Kết quả đo sau Bước 1
- Gateway `verify`: **`271/271` PASS**; `compose-availability.sh`: **`10/10` PASS** (`9`: gateway restart `13s`).
- `A0`: `43/43` (**`100.00%`**), `p95 = 97.21 ms`.
- `A1` (`3` lượt): lượt 1 `45/45` (`p95 = 177.01 ms`), lượt 2 `45/45` (`p95 = 123.35 ms`), lượt 3 `44/44` (`p95 = 233.69 ms`) → **trung vị `100.00%`, `0` lỗi `5xx`**.
- `A1-Rolling` (`45s`): `69/69` (**`100.00%`**, `0` lỗi `5xx`, `p95 = 165.61 ms`, `max = 463.39 ms`).

---

### Giai đoạn 2 — Chịu lỗi nội bộ Backend (DB Transient Retry + BCrypt Semaphore Bulkhead)

#### Những gì đã thực hiện
1. **Retry xung đột DB thoáng qua ngoài `@Transactional`:**
   - Thêm [TransientDatabaseRetryConfig.java](../../src/main/java/com/example/busbooking/config/TransientDatabaseRetryConfig.java): dùng `DefaultPointcutAdvisor` với `Ordered.HIGHEST_PRECEDENCE` (bọc **bên ngoài** `TransactionInterceptor` để mỗi lần thử lại mở một transaction mới) cho `BookingService.create` và `BookingService.cancel`.
   - Cấu hình `booking.transient-retry.max-retries=2`, `booking.transient-retry.backoff-ms=50` (`50 ms`, `100 ms`).
   - **Ràng buộc an toàn:** Chỉ đi theo chuỗi `Throwable.getCause()` tìm `SQLException.getSQLState()` là **`40P01`** (deadlock) hoặc **`40001`** (serialization failure) — **không** dùng `DatabaseBusy.matches(...)` vì `DeadlockLoserDataAccessException` cũng kế thừa `PessimisticLockingFailureException`. Nhờ vậy `55P03` (`lock_timeout`), `57014` (`statement_timeout`) và cạn Hikari pool không bao giờ bị retry, giữ nguyên fast-fail `503 SERVICE_BUSY`.
2. **Bulkhead bảo vệ CPU cho BCrypt:**
   - Thêm [ServiceBusyException.java](../../src/main/java/com/example/busbooking/domain/exception/ServiceBusyException.java).
   - Cập nhật [BCryptPasswordHasher.java](../../src/main/java/com/example/busbooking/security/BCryptPasswordHasher.java): giới hạn đồng thời bằng `Semaphore(maxConcurrent, true)` (công bằng FIFO) với `auth.bcrypt.bulkhead-enabled=true`, `auth.bcrypt.max-concurrent=4`, `auth.bcrypt.acquire-timeout-ms=100`; kiểm tra độ dài mật khẩu (`1..72` bytes UTF-8) và pattern BCrypt trước khi lấy permit, luôn `release()` trong `finally`.
   - Cập nhật [GlobalExceptionHandler.java](../../src/main/java/com/example/busbooking/exception/GlobalExceptionHandler.java#L160-L168): trả `503 SERVICE_BUSY` + `Retry-After: 1` + `Cache-Control: no-store` với 1 dòng log WARN không chứa dữ liệu nhạy cảm.
   - Bổ sung kiểm thử: [TransientDatabaseRetryConfigTest.java](../../src/test/java/com/example/busbooking/config/TransientDatabaseRetryConfigTest.java), [BCryptBulkheadTest.java](../../src/test/java/com/example/busbooking/security/BCryptBulkheadTest.java), [ServiceBusyExceptionHandlerTest.java](../../src/test/java/com/example/busbooking/exception/ServiceBusyExceptionHandlerTest.java).
3. **Hạng mục tùy chọn không kích hoạt:** *Tách Flyway thành init container/job riêng* được giữ lại làm khuyến nghị nếu sau này auto-scale nhiều replica cùng boot đồng loạt; với `2` replica hiện tại chạy ổn định bình thường.

#### Kết quả đo sau Bước 2
- Backend `verify`: **`389/389` PASS**; `compose-availability.sh`: **`10/10` PASS** (bài `8` lock contention giữ nguyên fast-fail `503 SERVICE_BUSY` + retry idempotency `201`).
- **Đo A/B dưới burst login** (`24` luồng `POST /api/auth/login` liên tục song song `availability-probe.sh --duration 20 --interval-ms 250`, 2 replicas, tạm tắt rate limit):
  - **Trước (tắt bulkhead):** `GET /api/trips` `17/17` (`100.00%`), `avg = 65.28 ms`, **`p95 = 264.90 ms`**, `max = 264.90 ms` (login flood: `1029` req, `401: 1029`).
  - **Sau (bật bulkhead `max=4`, `wait=100ms`):** `GET /api/trips` `18/18` (`100.00%`), `avg = 43.30 ms`, **`p95 = 81.25 ms`**, `max = 81.25 ms` (login flood: `942` req, `401: 941`, `503: 1`) — **giảm `p95` đường đọc > 3×**.

---

### Giai đoạn 3 — `redis-app` (`Cache-Aside`, Fail-Open) cho Đường đọc & Principal JWT

#### Những gì đã thực hiện
1. **Dịch vụ `redis-app` tách biệt hoàn toàn khỏi `redis-edge`:**
   - Thêm `spring-boot-starter-data-redis` ([pom.xml](../../pom.xml)), đặt service `redis-app` (`redis:7.4`, `--save '' --appendonly no --maxmemory 128mb --maxmemory-policy allkeys-lru`, yêu cầu `REDIS_APP_PASSWORD`) chỉ trên mạng `data` trong [compose.yaml](../../compose.yaml).
   - Cấu hình `spring.data.redis.timeout=100`, `spring.data.redis.connect-timeout=100`, tắt Spring Data Redis repository scanning (`spring.data.redis.repositories.enabled=false`) và loại Redis khỏi Health/Readiness (`management.health.redis.enabled=false`) trong [application.properties](../../src/main/resources/application.properties); xác nhận trong [HealthEndpointIntegrationTest.java](../../src/test/java/com/example/busbooking/integration/HealthEndpointIntegrationTest.java).
2. **Thiết kế Fail-Open + Circuit Breaker + Chống Stale-Write Race:**
   - [RedisCacheConfig.java](../../src/main/java/com/example/busbooking/cache/RedisCacheConfig.java): dùng `LettuceClientOptionsBuilderCustomizer` bật `DisconnectedBehavior.REJECT_COMMANDS` và `autoReconnect(true)` để không xếp hàng lệnh khi mất kết nối Redis.
   - [AppCacheCircuitBreaker.java](../../src/main/java/com/example/busbooking/cache/AppCacheCircuitBreaker.java): chuyển trạng thái `CLOSED → OPEN` (sau `failureThreshold = 2` lỗi, giữ mở `10s`) → `HALF_OPEN` (chỉ cho **1 luồng** thử thăm dò; các luồng đồng thời đi thẳng về DB) → `CLOSED`, kèm throttle log WARN/INFO `10s` không lộ key hay password.
   - [RedisAppCacheClient.java](../../src/main/java/com/example/busbooking/cache/RedisAppCacheClient.java): mỗi lần đọc thực hiện **`MGET` 1 RTT** lấy đồng thời khóa version và payload JSON (`[verKey(s), dataKey]`). Version được chụp **trước** khi truy vấn DB; mọi lỗi Redis hoặc JSON hỏng đều **fail-open** về PostgreSQL.

```mermaid
sequenceDiagram
    participant C as "Controller / CurrentUserLoader"
    participant CB as "AppCacheCircuitBreaker"
    participant R as "redis-app"
    participant DB as "PostgreSQL"

    C->>CB: allowCall()?
    alt Circuit OPEN
        CB-->>C: false (skip ngay)
        C->>DB: Đọc trực tiếp DB
    else Circuit CLOSED / HALF_OPEN probe
        C->>R: MGET [verKey(s), dataKey] (1 RTT)
        alt Cache HIT & version khớp
            R-->>C: JSON DTO + version
            C->>CB: recordSuccess()
        else Cache MISS / version lệch
            C->>DB: Tải dữ liệu mới nhất
            DB-->>C: DTO / Principal
            C--)R: SET key + verBeforeLoad + TTL (best-effort)
        else Redis lỗi / timeout 100ms
            R--xC: Exception
            C->>CB: recordFailure() (ngắt mạch nếu đạt ngưỡng)
            C->>DB: Fail-open đọc thẳng DB
        end
    end
```

3. **Phạm vi Cache DTO & Xóa cache `AFTER_COMMIT`:**

| Dữ liệu cache | Khóa dữ liệu & khóa Version | TTL mặc định | Nơi đọc | Nơi invalidate (`AFTER_COMMIT`) |
|---|---|---:|---|---|
| **Danh sách địa điểm** | `app:loc:v1:<sha256(q)>` + `app:ver:locations` | `60 s` | [LocationController.java](../../src/main/java/com/example/busbooking/api/controller/LocationController.java) | [LocationRepositoryAdapter.java](../../src/main/java/com/example/busbooking/data/adapter/LocationRepositoryAdapter.java) |
| **Chi tiết chuyến xe** | `app:trip:v1:{tripId}` + `app:ver:catalog` + `app:ver:trip:{tripId}` | `15 s` | [TripController.java](../../src/main/java/com/example/busbooking/api/controller/TripController.java) | [TripRepositoryAdapter.java](../../src/main/java/com/example/busbooking/data/adapter/TripRepositoryAdapter.java) (`save`, `reserveSeats`, `releaseSeats`) + `Route`/`Vehicle`/`BusOperator`/`Location` adapters |
| **Trang tìm chuyến** | `app:trips:v1:{origin}:{dest}:{date}:{page}:{size}` + `app:ver:trips` | `15 s` | [TripController.java](../../src/main/java/com/example/busbooking/api/controller/TripController.java) | `Trip`, `Route`, `Vehicle`, `BusOperator`, `Location` adapters |
| **Principal JWT** | `app:principal:v1:{userId}` + `app:ver:principal:{userId}` | `60 s` | [CurrentUserLoader.java](../../src/main/java/com/example/busbooking/security/CurrentUserLoader.java) | [RoleManagementRepositoryAdapter.java](../../src/main/java/com/example/busbooking/data/adapter/RoleManagementRepositoryAdapter.java), [EmailVerificationRepositoryAdapter.java](../../src/main/java/com/example/busbooking/data/adapter/EmailVerificationRepositoryAdapter.java), [UserRepositoryAdapter.java](../../src/main/java/com/example/busbooking/data/adapter/UserRepositoryAdapter.java) |

- **Kiểm tra an toàn:** Giữ nguyên kiến trúc sạch tầng `business/`; toàn bộ kiểm tra chỗ trống & đặt/hủy vé tiếp tục thực thi **nguyên tử trên PostgreSQL** (`reserveSeats` / `releaseSeats`). Cập nhật CI smoke parity ([ci-cd.yml](../../.github/workflows/ci-cd.yml), [compose-smoke.sh](../../scripts/compose-smoke.sh)), thêm [AppCacheCircuitBreakerTest.java](../../src/test/java/com/example/busbooking/cache/AppCacheCircuitBreakerTest.java), [RedisAppCacheClientTest.java](../../src/test/java/com/example/busbooking/cache/RedisAppCacheClientTest.java), và kịch bản `10` trong [compose-availability.sh](../../scripts/compose-availability.sh) (đồng thời cập nhật bài `7` kiểm tra cả cache warm sống `200` khi Postgres tắt lẫn read uncached fail-fast `503 <= 6s`).

#### Kết quả đo sau Bước 3
- Backend `verify`: **`393/393` PASS**; `compose-smoke.sh`: **`16/16` PASS**; `compose-availability.sh`: **`11/11` PASS**.
- `A0` (`30s`, `250ms`, `tripId=1`): tắt cache `70/70` (`avg = 26.91 ms`, `p95 = 47.16 ms`) → **bật cache `73/73` (`avg = 17.03 ms`, `p95 = 28.60 ms`)**.

---

### Giai đoạn 4 — Tách SMTP khỏi Request Path (Transactional Outbox + RabbitMQ + Worker)

#### Những gì đã thực hiện
1. **Bảng Outbox & Niêm phong OTP (không lưu OTP dạng rõ):**
   - Migration [V19__create_outbox_events.sql](../../src/main/resources/db/migration/V19__create_outbox_events.sql): tạo bảng `outbox_events` với partial index `idx_outbox_events_pending ON (next_attempt_at, id) WHERE status = 'PENDING'` và ràng buộc `status IN ('PENDING', 'PUBLISHED', 'DEAD')`.
   - [OutboxOtpSealer.java](../../src/main/java/com/example/busbooking/outbox/OutboxOtpSealer.java): dẫn xuất khóa AES-256 bằng HMAC-SHA256 từ `EMAIL_OTP_SECRET`, mã hóa OTP ngắn hạn theo chuẩn `AES/GCM/NoPadding` (12-byte random IV, 128-bit auth tag, AAD gắn chặt `eventType + userId + email + expiresAt`). Tuyệt đối **không lưu OTP dạng rõ** vào database, RabbitMQ hay log.
2. **Ghi Outbox nguyên tử với tài khoản & challenge:**
   - Thêm port thuần Java [EmailVerificationOutbox.java](../../src/main/java/com/example/busbooking/business/port/notification/EmailVerificationOutbox.java) và hiện thực [JdbcEmailVerificationOutbox.java](../../src/main/java/com/example/busbooking/outbox/JdbcEmailVerificationOutbox.java).
   - Cập nhật [EmailVerificationService.java](../../src/main/java/com/example/busbooking/business/service/EmailVerificationService.java) & [EmailVerificationRepositoryAdapter.java](../../src/main/java/com/example/busbooking/data/adapter/EmailVerificationRepositoryAdapter.java): khi `auth.verification.async-outbox=true` (mặc định production/Compose), `register` và `resend` ghi `users`/`email_verifications` và `outbox_events` (`UserRegistered` / `VerificationRequested`) trong **1 transaction PostgreSQL duy nhất** (khi tắt cờ này ở các unit/slice test mock cũ, hành vi gửi đồng bộ trước đây vẫn được bảo toàn nguyên vẹn).
3. **Outbox Relay (`SKIP LOCKED`) + Topology RabbitMQ Retry/DLQ + Profile Worker:**
   - Dependency `spring-boot-starter-rabbitmq` ([pom.xml](../../pom.xml)), cấu hình `management.health.rabbit.enabled=false` và `spring.rabbitmq.listener.simple.auto-startup=false` mặc định cho HTTP `backend`.
   - Profile [application-worker.properties](../../src/main/resources/application-worker.properties): tắt Flyway (`spring.flyway.enabled=false`), bật `app.outbox.relay.enabled=true`, `app.worker.enabled=true` và `spring.rabbitmq.listener.simple.auto-startup=true`.
   - [OutboxRelay.java](../../src/main/java/com/example/busbooking/outbox/OutboxRelay.java): poll mỗi `500 ms` bằng `FOR UPDATE SKIP LOCKED` kèm visibility lease `30 s` (không giữ khóa DB khi publish sang RabbitMQ); sau khi gửi thành công cập nhật `status = 'PUBLISHED', payload = '{}'`; nếu lỗi broker thì backoff lũy tiến tối đa `30 s` và chuyển `DEAD` sau `20` lần thất bại.
   - [RabbitOutboxConfig.java](../../src/main/java/com/example/busbooking/outbox/RabbitOutboxConfig.java) & [VerificationEmailWorkerConsumer.java](../../src/main/java/com/example/busbooking/outbox/VerificationEmailWorkerConsumer.java):
     - Message hợp lệ: unseal OTP → gửi SMTP.
     - OTP đã quá hạn: bỏ qua an toàn và ACK.
     - Lỗi SMTP tạm thời (`EmailDeliveryException` không bị đánh dấu vĩnh viễn: mất kết nối, timeout, phản hồi `4xx`, lỗi xác thực/địa chỉ gửi của chính worker, hoặc lỗi không phân loại được): đẩy sang hàng chờ trễ `busbooking.verification.retry.queue` với `expiration = 2000 ms` + header `x-verification-retry` tăng dần (tối đa `15` lần) rồi DLX tự hoàn vòng lại hàng chờ chính mà **không block consumer thread**.
     - Lỗi SMTP vĩnh viễn (máy chủ SMTP từ chối người nhận hoặc nội dung thư bằng phản hồi `5xx`, hoặc địa chỉ không hợp lệ; sender phân loại ở `SmtpEmailVerificationSender`): không retry, ném `AmqpRejectAndDontRequeueException` ngay → **`busbooking.verification.dlq`**; log chỉ ghi lớp lỗi và mã SMTP, không ghi email hay OTP.
     - Lỗi giải mã/dữ liệu hỏng hoặc hết retry: ném `AmqpRejectAndDontRequeueException` → RabbitMQ chuyển thẳng vào **`busbooking.verification.dlq`**.
4. **Compose & Kiểm thử:**
   - Thêm dịch vụ `rabbitmq` (`rabbitmq:3.13`) và `worker` (trên mạng `data` nội bộ, không gắn vào mạng `app`) trong [compose.yaml](../../compose.yaml).
   - Cập nhật kịch bản `4` trong [compose-availability.sh](../../scripts/compose-availability.sh): tắt `mailpit` → `POST /api/auth/register` phải trả **`201 <= 2s`** → bật lại `mailpit` → `worker` phải tự gửi OTP tới Mailpit và `/api/auth/verify-email` thành **`204`**.
   - Bổ sung test: [OutboxOtpSealerTest.java](../../src/test/java/com/example/busbooking/outbox/OutboxOtpSealerTest.java), [EmailVerificationServiceOutboxTest.java](../../src/test/java/com/example/busbooking/business/EmailVerificationServiceOutboxTest.java), [OutboxRelayTest.java](../../src/test/java/com/example/busbooking/outbox/OutboxRelayTest.java), [VerificationEmailWorkerConsumerTest.java](../../src/test/java/com/example/busbooking/outbox/VerificationEmailWorkerConsumerTest.java), và integration test outbox thật trong [AuthServiceIntegrationTest.java](../../src/test/java/com/example/busbooking/integration/AuthServiceIntegrationTest.java).

#### Kết quả đo cuối cùng (Bước 4 & Toàn stack)
- **Unit + Integration:** Backend `.\mvnw.cmd verify` **`403/403` PASS**, Gateway `verify` **`271/271` PASS**.
- **Compose Smoke & Availability:** [compose-smoke.sh](../../scripts/compose-smoke.sh) **`16/16` PASS**, [compose-availability.sh](../../scripts/compose-availability.sh) **`11/11` PASS**.
- **GitHub Actions CI/CD:** PR `#40` (`#86`) **PASS** toàn bộ (`test UTC`, `test Asia/Ho_Chi_Minh`, `gateway`, `compose-smoke`, `docker`).
- **Đo `A3` (`stop mailpit` + `POST /api/auth/register`):** **`201 Created` trong `0.580 s`** (không block bởi SMTP; thời gian chủ yếu là BCrypt); `outbox_events` có `payload = '{}'` dài `2` ký tự sau `PUBLISHED`; bật lại `mailpit` **`2 s`** sau đã nhận được OTP 6 chữ số và verify thành công **`204`**.
- **Đo tổng hợp `A0`, `A1`, `A1-Rolling`, `A2` trên toàn stack (có `redis-app` + `rabbitmq` + `worker` + 2 `backend` + `gateway`, `generate_large_dataset.sql`):**
  - `A0` (`30s`, `250ms`): `69/69` (**`100.00%`**, `0` lỗi `5xx`), `min = 12.73 ms`, `avg = 18.01 ms`, **`p95 = 22.06 ms`**, `max = 94.93 ms`.
  - `A1` (`30s`, `250ms`, restart `backend-1` × 3 lượt): Lượt 1 `64/64` (`p95 = 49.08 ms`, `max = 1021.69 ms`), Lượt 2 `66/66` (`p95 = 40.54 ms`, `max = 404.09 ms`), Lượt 3 `67/67` (`p95 = 40.04 ms`, `max = 350.02 ms`) → **trung vị `100.00%`, `0` lỗi `5xx`, `p95 = 40.54 ms`, `max = 404.09 ms`**.
  - `A1-Rolling` (`45s`, `250ms`, restart tuần tự cả 2 backend): `96/96` (**`100.00%`**, `0` lỗi `5xx`), `avg = 37.03 ms`, `p95 = 136.60 ms`, `max = 1021.87 ms`.
  - `A2` (`30s`, `250ms`, restart đơn node `gateway`): `52/64` (`81.25%`), `12` lỗi `Conn/Timeout` trong lúc gateway khởi động lại (`0` lỗi `5xx`), `p95 = 87.44 ms`.

---

## 6. Bảng tổng hợp đối chiếu Trước vs. Sau (Tracking Matrix)

| Kịch bản / Chỉ số | Baseline (Trước nâng cấp) | Sau Bước 1 (Multi-backend + Retry + Graceful) | Sau Bước 2 (+ DB Retry + BCrypt Bulkhead) | Sau Bước 3 (+ Redis App) | Sau Bước 4 (+ Outbox / RabbitMQ / Toàn stack) |
|---|---|---|---|---|---|
| **Bộ test chịu lỗi** (`compose-availability.sh`) | **9/9 PASS** | **10/10 PASS** *(gồm `6a` tắt 1/2 backend vẫn `200`)* | **10/10 PASS** *(backend `389/389 PASS`)* | **11/11 PASS** *(thêm bài `10` mất `redis-app`; smoke `16/16`, backend `393/393`)* | **11/11 PASS** *(bài `4` SMTP down → `201` + gửi bù OTP `204`; smoke `16/16`, backend `403/403`)* |
| **A0 — Bình thường** (`30s`, `250ms`) | **100.00%**, `p95 = 77.72 ms` | **100.00%**, `p95 = 97.21 ms` | *(Flood login A/B: `p95` giảm từ `264.90 ms` xuống **`81.25 ms`**)* | **`100.00%`**, `avg = 17.03 ms`, **`p95 = 28.60 ms`** *(so với tắt cache `26.91 / 47.16 ms`)* | **`100.00%`**, `avg = 18.01 ms`, **`p95 = 22.06 ms`** |
| **A1 — Restart 1 `backend`** (trung vị 3 lượt) | **73.68%**, `30` lỗi `5xx`, `p95 = 125.99 ms`, `max = 1022.93 ms` | **`100.00%`, `0` lỗi `5xx`**, `p95 = 177.01 ms`, `max = 309.98 ms` *(rolling 2 node: `100.00%`, `0` lỗi `5xx`)* | *(Kế thừa Bước 1)* | *(Kế thừa Bước 1)* | **`100.00%`, `0` lỗi `5xx`**, **`p95 = 40.54 ms`**, `max = 404.09 ms` *(rolling 2 node: `96/96`, `100.00%`, `0` lỗi `5xx`)* |
| **A2 — Restart `gateway`** (`30s`, `250ms`) | **80.00%**, `24` lỗi `Conn/Timeout` | *Chưa đo riêng* | *Chưa đo riêng* | *Chưa đo riêng* | **`81.25%`**, `12` lỗi `Conn/Timeout` (`0` lỗi `5xx`, đơn node `gateway`) |
| **A3 — `mailpit` dừng + `POST /api/auth/register`** | **`503 EMAIL_DELIVERY_UNAVAILABLE`** (`0.643 s`) | *Chưa đổi* | *Chưa đổi* | *Chưa đổi* | **`201 Created`** (`0.580 s`), tự gửi bù OTP sau `2 s` (`verify -> 204`) |
| **Mất `redis-app`** *(từ Bước 3)* | *(Chưa có)* | *(Chưa có)* | *(Chưa có)* | **`100%` (`200`, `<= 2s`)**, `readiness UP`, tự phục hồi | **`100%` (`200`, `<= 2s`)**, `readiness UP`, tự phục hồi |

---

## 7. Tổng hợp tham số cấu hình & Biến môi trường

| Nhóm | Biến môi trường / Property | Giá trị mặc định (Compose / Runtime) | Vai trò |
|---|---|---|---|
| **Gateway Upstream** | `BACKEND_REPLICAS` / `BACKEND_REFRESH_INTERVAL` / `BACKEND_UNHEALTHY_COOLDOWN` / `BACKEND_MAX_GET_ATTEMPTS` | `2` / `2s` / `5s` / `3` | Số replica backend, chu kỳ quét DNS/readiness, thời gian né node lỗi và số lần thử `GET` |
| **Graceful Shutdown** | `server.shutdown` / `spring.lifecycle.timeout-per-shutdown-phase` / `stop_grace_period` | `graceful` / `20s` / `25s` | Hút sạch request đang xử lý trước khi dừng container |
| **DB Timeouts & Retry** | `DB_LOCK_TIMEOUT_MS` / `DB_STATEMENT_TIMEOUT_MS` / `DB_POOL_TIMEOUT_MS` / `BOOKING_TRANSIENT_RETRY_MAX` / `BOOKING_TRANSIENT_RETRY_BACKOFF_MS` | `2000` / `3000` / `3000` / `2` / `50` | Fast-fail `503 SERVICE_BUSY` khi nghẽn khóa và retry deadlock `40P01` / `40001` |
| **BCrypt Bulkhead** | `AUTH_BCRYPT_BULKHEAD_ENABLED` / `AUTH_BCRYPT_MAX_CONCURRENT` / `AUTH_BCRYPT_ACQUIRE_TIMEOUT_MS` | `true` / `4` / `100` | Giới hạn luồng băm/kiểm tra BCrypt đồng thời, quá tải trả nhanh `503` + `Retry-After: 1` |
| **Redis App Cache** | `APP_CACHE_ENABLED` / `REDIS_APP_PASSWORD` / `REDIS_APP_CONNECT_TIMEOUT_MS` / `REDIS_APP_TIMEOUT_MS` / `APP_CACHE_FAILURE_THRESHOLD` / `APP_CACHE_CIRCUIT_OPEN_DURATION` | `true` / *(bắt buộc)* / `100` / `100` / `2` / `10s` | Cache-aside fail-open, TTL ngắn (`60s` location/principal, `15s` trip/search), ngắt mạch khi Redis lỗi |
| **Outbox & Worker** | `AUTH_VERIFICATION_ASYNC_OUTBOX` / `RABBITMQ_PASSWORD` / `APP_OUTBOX_POLL_INTERVAL_MS` / `APP_OUTBOX_LEASE_SECONDS` / `APP_WORKER_MAX_DELIVERY_RETRIES` / `APP_WORKER_RETRY_DELAY_MS` | `true` / *(bắt buộc)* / `500` / `30` / `15` / `2000` | Ghi outbox nguyên tử, poll `SKIP LOCKED`, retry non-blocking qua RabbitMQ và đẩy DLQ khi quá ngưỡng |

---

## 8. Giới hạn hiện tại & Hướng mở rộng lên Production đa máy chủ

Kiến trúc hiện tại đã loại bỏ hầu hết các điểm nghẽn Availability trong mô hình cụm Docker Compose một host; 3 giới hạn còn lại chủ yếu thuộc phạm vi hạ tầng vật lý đa node:

1. **Tầng biên (`gateway`):** Hiện chạy `1` container nên khi `gateway` tự restart vẫn có khoảng gián đoạn ngắn (`A2 = 81.25%`). Trên môi trường đa host, đặt `>= 2` instance `gateway` phía sau một Load Balancer ngoài (Cloud LB / HAProxy / Keepalived).
2. **Tầng stateful (`postgres` & `rabbitmq`):** Hiện chạy single-node. Lên production cần Managed PostgreSQL (Primary + Standby failover) và RabbitMQ cluster dùng Quorum Queues để chịu lỗi mất cả máy chủ vật lý.
3. **Tách bước Flyway migration:** Hiện tại chỉ có `2` replica `backend` nên Flyway tự đồng bộ lock bình thường; nếu sau này auto-scale nhanh hàng loạt replica cùng lúc, nên tách bước migration thành job/container `migrate` chạy trước khi mở traffic cho `backend`.
