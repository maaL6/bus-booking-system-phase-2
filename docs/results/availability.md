# Báo cáo Kiến trúc, Nâng cấp & Kết quả Đo Availability (Pha 2)

> **Phạm vi:** Tài liệu hợp nhất toàn bộ quá trình nâng cấp Availability từ nền **Baseline (`f75202b`)** → **4 giai đoạn Pha 2 (PR #40–#45)** → **gói hoàn thiện P0 + P1 (nhánh `availability`)**.
> **Notebook đo cố định phần cứng trên Kaggle CPU:** [busbooking-kaggle-availability-eval.ipynb](../../load-tests/availability/busbooking-kaggle-availability-eval.ipynb).
> **Tài liệu hiệu năng liên quan:** [performance.md](performance.md).

---

## 1. Tại sao cần cải tiến? (Root-Cause & Tóm tắt kết quả)

Ở **Pha 1 (`cc0ac24`)**, hệ thống chỉ gồm **3 container đơn lẻ** (`backend` ×1, `postgres` ×1, `mailpit` ×1) chạy đồng bộ từ đầu đến cuối: backend lộ trực tiếp ra ngoài, tự xử lý JWT (HS256), rate limit trong RAM, truy vấn DB và gửi email OTP qua SMTP ngay trong HTTP request. Kiến trúc này gọn khi mới dựng, nhưng **bất kỳ thành phần nào lỗi hoặc restart đều kéo sập hệ thống**.

Ngay cả ở nền **Baseline (`f75202b`: 1 Gateway, 1 Backend, 1 PostgreSQL, `redis-edge`, Mailpit đồng bộ)** trước gói nâng cấp Availability, hệ thống vẫn tồn tại 4 nhóm điểm nghẽn gốc:
- **SPOF ở mọi tầng:** 1 backend, 1 gateway, 1 PostgreSQL — restart hoặc sự cố 1 node là rớt request/kết nối hoặc sập toàn bộ.
- **Phụ thuộc đồng bộ dịch vụ ngoài:** Mất `mailpit`/SMTP làm chết luôn luồng đăng ký (`POST /api/auth/register` trả `503`).
- **Sập dây chuyền (Cascading Failure) khi tải đột biến:** Tranh ghế nóng làm cạn Hikari pool; burst đăng nhập (BCrypt) chiếm CPU kéo `p95` luồng đọc tăng `>3×`; thiếu Circuit Breaker & Timeout Budget.
- **Thiếu vận hành & khôi phục:** Chưa có zero-downtime deploy, chưa tách job Flyway, chưa có metrics/SLO và chưa diễn tập Backup/Restore.

| Vấn đề gốc (Baseline / Bản trước) | Hệ quả đo được | Giải pháp & Design Pattern đã triển khai |
|---|---|---|
| **SPOF tầng Backend (1 node)** | Restart backend làm rớt `26,3%` request (`A1 = 73,68%`, `30` lỗi `5xx`) | Scale `2` replicas × `2` pools (`backend` + `backend-read`), **Active Readiness Probe** (2 s), **Pre-stop Delay** (`PreStopDelayLifecycle`, 4 s), **Safe GET Failover** |
| **SPOF tầng Gateway (1 node)** | Restart gateway làm rớt `~19–20%` kết nối (`A2 = 80,00–81,25%`) | `2` Gateway sau **HAProxy `edge-lb`** (`leastconn`, `option redispatch`, `send-proxy-v2`), thêm **`edge-lb-2` + Keepalived VRRP** cho HA tầng biên |
| **Gateway → Backend thiếu Circuit Breaker thật** | Khi cả pool lỗi/timeout, gateway tiếp tục chờ hết `response-timeout` | **Per-instance Circuit Breaker (`CLOSED`/`OPEN`/`HALF_OPEN`)** trong `BackendRegistry` + **Fail-fast `503 UPSTREAM_UNAVAILABLE`** (`Retry-After: 1`) |
| **Phụ thuộc SMTP đồng bộ trên HTTP** | Mất `mailpit`/SMTP khiến `POST /api/auth/register` trả `503` (`A3`) | **Transactional Outbox** (`outbox_events` + `AES-256-GCM`) + **`SKIP LOCKED` Lease** + **Publisher Confirms** + **RabbitMQ Retry TTL/DLQ** |
| **RabbitMQ 1 node + Classic Queue** | Broker đơn lẻ dừng khiến luồng mail ngưng & queue phụ thuộc 1 disk | **RabbitMQ 3-node Raft Cluster + Quorum Queues** (`x-queue-type=quorum`, `x-dead-letter-strategy=at-least-once`, `compose.ha.yaml`) |
| **SPOF PostgreSQL & Tranh chấp Read/Write** | Mất DB làm sập toàn bộ hệ thống; đọc catalog tranh tài nguyên với ghi | **Primary + Hot Standby Streaming Replication** + **Failover Watcher (`pg_promote`)** + **Read/Write DataSource Split** (chỉ các truy vấn công khai đánh dấu `@StandbyReadAllowed` → `preferSecondary`; mọi truy vấn khác, kể cả `readOnly`, đọc primary) |
| **Tranh ghế nóng (`S3`) làm cạn Hikari Pool** | 500 user tranh 210 ghế làm nghẽn DB (`12–79` lỗi sau 5 lần retry `503`) | **Per-Trip Fair Admission Bulkhead** (`BookingAdmissionConfig`: mỗi chuyến đang có lượt đặt một `Semaphore(1, true)` riêng, tự xoá khi rảnh, giới hạn số chuyến theo dõi; gắn bằng `@TripAdmission`/`@AdmissionTripId` thay vì tên method; hàng đợi giới hạn ngoài `@Transactional`) |
| **BCrypt CPU saturation & DB Deadlock** | Burst login làm `p95` đọc tăng `>3×`; deadlock làm lỗi thay vì tự thử lại | **BCrypt Semaphore Bulkhead** (`max=4`) + **DB Transient Retry** (`40P01`/`40001` ngoài `@Transactional`) + **Fail-fast DB timeouts** |
| **Thiếu Observability, SLO, Backup & Migrate job** | Không đo được SLO/budget; nhiều replica cùng chạy Flyway; chưa có DR drill | **Micrometer + Prometheus + SLO Burn-Rate Alerts + Grafana**, **`migrate` one-shot profile**, **`backup-postgres.sh` / `restore-postgres.sh`** |

---

## 2. Kiến trúc tổng thể & Design Patterns sau hoàn thiện

Hệ thống giữ mô hình **Modular Monolith + Hexagonal Architecture (Ports & Adapters)** với phân tách **4 mạng Docker** (`edge`, `gw`, `app`, `data`), chỉ mở duy nhất cổng `8080` qua tầng load balancer biên:

```mermaid
flowchart LR
    Client["Client"] --> LB1["edge-lb HAProxy (:8080)"] & LB2["edge-lb-2 HAProxy (:8082) + Keepalived VRRP"]
    LB1 & LB2 -->|"PROXY protocol v2 + leastconn"| GW1["gateway-1 (:8080/:8081)"] & GW2["gateway-2 (:8080/:8081)"]
    GW1 & GW2 <-->|"rate-limit fail-open (50ms)"| RE[("redis-edge (64MB)")]

    GW1 & GW2 -->|"pool default (CB + GET failover)"| BE["backend x2 (PreStop + Admission)"]
    GW1 & GW2 -->|"pool read (CB + GET failover)"| BER["backend-read x2"]

    MIG["migrate job (one-shot Flyway)"] -.->|"chạy trước khi mở traffic"| PGP
    BE & BER <-->|"Cache-Aside + CB fail-open (100ms)"| RA[("redis-app (128MB)")]
    BE -->|"Write TX"| PGP[("PostgreSQL Primary")]
    BE & BER -->|"@StandbyReadAllowed (search, trip, location)"| PGS[("PostgreSQL Hot Standby")]
    PGP -.->|"Streaming WAL + pg_promote failover"| PGS

    BE -->|"outbox_events cùng TX"| PGP
    WK["worker x2 (SKIP LOCKED)"] --> PGP
    WK <-->|"Publisher Confirm + Quorum Queues"| MQ[["RabbitMQ 3-node Raft Cluster"]]
    WK --> MP["Mailpit / SMTP"]

    PROM["Prometheus (:9090) + SLO Alerts"] -->|"scrape /actuator/prometheus & /metrics"| GW1 & GW2 & BE & BER & WK & LB1 & LB2 & MQ
    GRAF["Grafana (:3000)"] --> PROM
```

### Design Patterns & Cơ chế chịu lỗi đã áp dụng

| Nhóm | Pattern / Cơ chế | Vị trí triển khai chính |
|---|---|---|
| **Edge & Load Balancing** | Active-passive VRRP + TCP Load Balancer (`leastconn`, `redispatch`, `httpchk`, PROXY v2) | [haproxy.cfg](../../deploy/edge-lb/haproxy.cfg), [keepalived-master.conf](../../deploy/edge-lb/keepalived-master.conf), [keepalived-backup.conf](../../deploy/edge-lb/keepalived-backup.conf), [ProxyProtocolCustomizer.java](../../gateway/src/main/java/com/example/busbooking/gateway/edge/ProxyProtocolCustomizer.java) |
| **Upstream Resilience** | Active Readiness Probe (2 s) + Safe `GET`-only Retry + Per-instance Circuit Breaker (`CLOSED`/`OPEN`/`HALF_OPEN`) | [BackendRegistry.java](../../gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendRegistry.java), [BackendLoadBalancerFilter.java](../../gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendLoadBalancerFilter.java), [BackendPools.java](../../gateway/src/main/java/com/example/busbooking/gateway/upstream/BackendPools.java) |
| **Zero-Downtime Shutdown** | Graceful Shutdown (20 s) + Pre-stop Delay (4 s giữ nhận request sau khi readiness chuyển `OUT_OF_SERVICE`) | [PreStopDelayLifecycle.java](../../src/main/java/com/example/busbooking/config/PreStopDelayLifecycle.java), [application.properties](../../src/main/resources/application.properties) |
| **Bulkhead & Admission Control** | 4 cấp: (1) Pool `backend` vs `backend-read`, (2) BCrypt `Semaphore(4, true)`, (3) Per-trip Fair Seat Admission ngoài `@Transactional` (`@TripAdmission`), (4) Bounded invalidation executor (`AbortPolicy`) | [BCryptPasswordHasher.java](../../src/main/java/com/example/busbooking/security/BCryptPasswordHasher.java), [BookingAdmissionConfig.java](../../src/main/java/com/example/busbooking/config/BookingAdmissionConfig.java), [AppCacheInvalidationExecutor.java](../../src/main/java/com/example/busbooking/cache/AppCacheInvalidationExecutor.java) |
| **Fail-Fast & Timeout Budget** | `pool_timeout=1s`, `lock_timeout=1.5s`, `statement_timeout=2s` → `503 SERVICE_BUSY` + `Retry-After: 1`; Gateway timeout luôn lớn hơn worst-case backend | [GlobalExceptionHandler.java](../../src/main/java/com/example/busbooking/exception/GlobalExceptionHandler.java), [RouteTimeoutBudgetTest.java](../../gateway/src/test/java/com/example/busbooking/gateway/RouteTimeoutBudgetTest.java) |
| **DB Retry & Idempotency** | Retry ngoài `@Transactional` chỉ cho `40P01`/`40001` + `Idempotency-Key` cho client retry `503` an toàn | [TransientDatabaseRetryConfig.java](../../src/main/java/com/example/busbooking/config/TransientDatabaseRetryConfig.java), [BookingService.java](../../src/main/java/com/example/busbooking/business/service/BookingService.java) |
| **Cache Fail-Open** | Cache-Aside + Versioned Keys (`MGET` 1 RTT, `AFTER_COMMIT` Lua) + Circuit Breaker + Auth rate-limit fallback in-memory | [RedisAppCacheClient.java](../../src/main/java/com/example/busbooking/cache/RedisAppCacheClient.java), [AppCacheCircuitBreaker.java](../../src/main/java/com/example/busbooking/cache/AppCacheCircuitBreaker.java), [RedisAuthRateLimiter.java](../../src/main/java/com/example/busbooking/security/ratelimit/RedisAuthRateLimiter.java) |
| **Async Event-Driven** | Transactional Outbox (`AES-256-GCM`) + `SKIP LOCKED` Lease (30 s) + Publisher Confirms + Quorum Queues + Delay Retry Queues + DLQ | [OutboxRelay.java](../../src/main/java/com/example/busbooking/outbox/OutboxRelay.java), [ConfirmedRabbitPublisher.java](../../src/main/java/com/example/busbooking/outbox/ConfirmedRabbitPublisher.java), [RabbitOutboxConfig.java](../../src/main/java/com/example/busbooking/outbox/RabbitOutboxConfig.java), [VerificationEmailWorkerConsumer.java](../../src/main/java/com/example/busbooking/outbox/VerificationEmailWorkerConsumer.java) |
| **Database HA & DR** | Dedicated `migrate` job + Streaming Primary/Hot Standby + Automatic `pg_promote` + Read/Write DataSource Split + Backup/Restore verify drill | [ReadWriteDataSourceConfig.java](../../src/main/java/com/example/busbooking/config/ReadWriteDataSourceConfig.java), [compose.ha.yaml](../../compose.ha.yaml), [backup-postgres.sh](../../scripts/ops/backup-postgres.sh), [restore-postgres.sh](../../scripts/ops/restore-postgres.sh) |
| **Observability & SLO** | Prometheus metrics (RED, Hikari, CB state, Outbox backlog/dead, HAProxy) + Burn-rate SLO alerts (99,9% availability, p95 < 300 ms) + Grafana | [OutboxMetrics.java](../../src/main/java/com/example/busbooking/outbox/OutboxMetrics.java), [alerts.yml](../../deploy/observability/prometheus/alerts.yml), [compose.observability.yaml](../../compose.observability.yaml) |

### Chi tiết giải pháp nâng cấp theo từng tầng

#### 1. Tầng Edge & Gateway (Chống SPOF đầu vào & bảo vệ backend)
- **Active–Passive Load Balancer với VIP:** Triển khai `edge-lb` (HAProxy) làm điểm vào duy nhất, cân bằng tải sang `gateway` và `gateway-2` theo `leastconn`, bật `option redispatch` và health check HTTP. Trong stack HA (`compose.ha.yaml`), bổ sung `edge-lb-2` + **Keepalived VRRP** giữ chung một Virtual IP (VIP) để HAProxy không còn là SPOF. Sử dụng **PROXY protocol v2** để bảo toàn IP thật của client xuống tới Gateway/Backend.
- **Client-side Load Balancing + Active Readiness Probe:** `BackendRegistry` trên Gateway tự mở rộng DNS mỗi `1 s` và chủ động probe `/actuator/health/readiness` của từng replica mỗi `2 s` — loại bỏ nhu cầu dựng thêm service discovery nặng (Eureka/Consul).
- **Safe `GET`-only Failover:** Khi một replica backend gặp lỗi kết nối trước khi gửi response header, Gateway tự động chuyển tiếp (retry) sang replica còn sống — **chỉ áp dụng cho `GET`** để tuyệt đối không gây đặt vé trùng ở `POST`.
- **Per-instance Circuit Breaker (`CLOSED` → `OPEN` → `HALF_OPEN`):** Nếu một instance backend gặp `3` lỗi transport/timeout liên tiếp, Gateway mở mạch `10 s` cho riêng instance đó và **fail-fast** `503 UPSTREAM_UNAVAILABLE` (`Retry-After: 1`) nếu cả pool đều mở mạch; khi sang `HALF_OPEN` chỉ thả duy nhất `1` request thăm dò.

#### 2. Tầng Backend (Zero-downtime deploy, Cô lập lỗi & Fail-fast)
- **Multi-replica + Graceful Shutdown (`20 s`) + Pre-stop Delay (`4 s`):** Chạy `backend` ×2 và `backend-read` ×2. Khi nhận tín hiệu tắt (`SIGTERM`), `PreStopDelayLifecycle` chuyển `/actuator/health/readiness` sang `OUT_OF_SERVICE` nhưng **vẫn giữ cổng mở nhận request thêm `4 s`** (gấp đôi chu kỳ probe `2 s` của Gateway) để Gateway kịp rút node khỏi pool trước khi Spring Boot drain các request đang chạy trong tối đa `20 s`. Nhờ đó rolling restart đạt `100%` thành công, không rớt request nào.
- **Bulkhead & Admission Control (4 lớp cô lập tải):**
  1. **Tách pool theo luồng:** `backend` xử lý ghi/auth/quản trị, `backend-read` xử lý đọc công khai (tìm chuyến, chi tiết chuyến, địa điểm).
  2. **BCrypt Semaphore Bulkhead:** `BCryptPasswordHasher` giới hạn tối đa `4` lượt hash song song (`Semaphore(4, true)`), chờ tối đa `100 ms` rồi trả `503 SERVICE_BUSY`, ngăn đợt đăng nhập dồn dập chiếm hết CPU của luồng đọc/đặt vé.
  3. **Per-Trip Fair Seat Admission (`@TripAdmission`):** `BookingAdmissionConfig` cấp cho mỗi chuyến đang có lượt đặt một `Semaphore(1, true)` riêng (tự xóa khi rảnh, theo dõi tối đa `10.000` chuyến), xếp hàng công bằng tối đa `128` request, chờ tối đa `500 ms` **bên ngoài `@Transactional`**. Request chờ chỉ nằm nhẹ trong RAM mà không chiếm DB connection, bảo vệ HikariCP khi flash sale.
  4. **Bounded Cache Invalidation Executor:** Giới hạn hàng đợi xóa cache (`AbortPolicy`) để lỗi/chậm ở cache không tích tụ thread.
- **Fail-Fast & Timeout Budget:** Giới hạn cứng thời gian chờ ở tầng DB: Hikari lấy connection tối đa `1 s`, `lock_timeout = 1,5 s`, `statement_timeout = 2 s` → vượt ngưỡng trả ngay `503 SERVICE_BUSY` kèm `Retry-After: 1`. Thời gian timeout của từng route ở Gateway luôn được khóa lớn hơn worst-case backend bằng unit test (`RouteTimeoutBudgetTest`) để client nhận `503` có nghĩa thay vì `504`.
- **Transient DB Retry + `Idempotency-Key`:** `TransientDatabaseRetryConfig` tự thử lại tối đa `2` lần ngoài `@Transactional` cho lỗi deadlock (`40P01`) và serialization (`40001`). Kết hợp header `Idempotency-Key` lưu trong `booking_idempotency` (cùng transaction với booking) giúp client nhận `503` có thể retry an toàn mà không bao giờ tạo trùng đơn.

#### 3. Tầng Cache & Rate Limit (Fail-Open để phụ trợ không thành SPOF mới)
- **Cache-Aside + Versioned Keys + Circuit Breaker:** Tách `redis-app` (`128 MB allkeys-lru`, mạng `data`) khỏi `redis-edge` (`64 MB`, mạng `gw`). Đọc dùng `MGET` 1 RTT kèm version key chống ghi đè dữ liệu cũ, tăng version sau commit (`AFTER_COMMIT`). Khi `redis-app` lỗi `2` lần liên tiếp (timeout `100 ms`), `AppCacheCircuitBreaker` mở mạch `10 s` và mọi lượt đọc đi thẳng về PostgreSQL (**Fail-Open**).
- **Rate Limit Fail-Open:** Bộ đếm rate limit biên trên `redis-edge` (timeout `50 ms`) và bộ đếm auth dùng chung trên `redis-app` đều có cơ chế fail-open / fallback in-memory khi Redis gặp sự cố, đảm bảo dịch vụ chính không bị chặn oan.

#### 4. Tầng Bất đồng bộ (Tách SMTP khỏi luồng HTTP)
- **Transactional Outbox:** Khi user đăng ký (`POST /api/auth/register`), backend tạo user và ghi kèm sự kiện gửi email OTP (mã hóa `AES-256-GCM`) vào bảng `outbox_events` trong **cùng một DB transaction**, sau đó trả ngay `201 Created`.
- **Polling Relay (`SKIP LOCKED`) + Publisher Confirms:** `OutboxRelay` định kỳ nhận lô sự kiện bằng `FOR UPDATE SKIP LOCKED` kèm lease `30 s` (an toàn khi chạy nhiều replica) và publish sang RabbitMQ có **Publisher Confirms** (quá 20 lần lỗi mới đánh dấu `DEAD`).
- **RabbitMQ 3-node Raft Cluster + Quorum Queues & Competing Consumers:** Trong stack HA, RabbitMQ chạy cụm 3 node với `x-queue-type=quorum`. Các tiến trình `worker` ×2 tiêu thụ song song và gửi SMTP; lỗi tạm thời được retry non-blocking qua delay queues (`2 s` / `15 s`), lỗi vĩnh viễn đẩy vào **Dead-Letter Queue (DLQ)**. Khi Mailpit chết, đăng ký vẫn `201` và OTP được gửi bù ngay khi Mailpit lên lại.

#### 5. Tầng Database HA, Khôi phục (DR) & Giám sát (Observability)
- **PostgreSQL Primary + Hot Standby & Auto Failover:** Stack HA chạy `postgres` (primary) và `postgres-standby` (streaming replication, khởi tạo bằng `pg_basebackup`). Khi primary mất kết nối, `pg-failover-watcher` tự động gọi `pg_promote(true)` nâng standby lên primary mới; phía ứng dụng cấu hình JDBC `targetServerType=primary` nên tự chuyển kết nối sang primary mới.
- **Read/Write Splitting có chọn lọc:** `ReadWriteDataSourceConfig` định tuyến chỉ các truy vấn công khai gắn `@StandbyReadAllowed` (tìm chuyến, chi tiết chuyến, tra địa điểm) sang `DB_READ_URL` (`targetServerType=preferSecondary`); mọi truy vấn cá nhân/quản trị vẫn đọc từ primary.
- **Dedicated `migrate` Job:** Profile `migrate` chạy Flyway migration + validate schema đúng 1 lần trước khi mở tải; các replica backend chạy với `FLYWAY_ENABLED=false` để tránh xung đột migration khi scale ngang.
- **Backup/Restore & DR Drill:** `backup-postgres.sh` tạo dump custom kèm checksum `.sha256` (tự động xoay vòng giữ N bản, có `compose.backup.yaml` chạy định kỳ). `restore-postgres.sh` kiểm SHA-256 và mặc định chạy `--verify-only` (khôi phục vào DB tạm, kiểm tra số dòng và bất biến số ghế rồi xóa DB tạm).
- **Observability & SLO Alerts:** Expose `/actuator/prometheus` (RED metrics, HikariCP, trạng thái Circuit Breaker, backlog/dead Outbox, HAProxy) cho Prometheus & Grafana; thiết lập cảnh báo burn-rate theo mục tiêu **SLO 99,9% availability** và **p95 < 300 ms**.

---

## 3. Kết quả đo thực nghiệm đã có (Docker Compose Host, trước gói P0+P1)

*(Dữ liệu dưới đây trích từ các lượt đo thực tế trên dữ liệu lớn [generate_large_dataset.sql](../../load-tests/datasets/generate_large_dataset.sql) trước khi thêm gói P0+P1 ở Mục 4; dùng làm mốc tham chiếu lịch sử.)*

| Kịch bản / Chỉ số | Baseline (`f75202b`) | Sau Bước 1–4 (PR #40) | Mức cải thiện |
|---|---:|---:|---|
| **A0 — Bình thường (`30s`, `250ms`)** | `100,00%`, `p95 = 77,72 ms` | **`100,00%`, `avg = 18,01 ms`, `p95 = 22,06 ms`** | Giảm `p95` **~3,5×** |
| **A1 — Restart 1 `backend` (trung vị 3 lượt)** | `73,68%`, **`30` lỗi `5xx`**, `p95 = 125,99 ms` | **`100,00%`, `0` lỗi `5xx`, `p95 = 40,54 ms`** | Xóa sạch `5xx`, giảm `p95` **~3,1×** |
| **A1-Rolling — Restart tuần tự 2 `backend`** | *(Không khả dụng với 1 node)* | **`100,00%` (`96/96`), `0` lỗi `5xx`** | Zero-downtime deploy |
| **Đọc dưới burst `POST /api/auth/login`** | `p95 = 264,90 ms` *(tắt bulkhead)* | **`p95 = 81,25 ms`** *(bật bulkhead `max=4`)* | Giảm `p95` đọc **> 3×** |
| **Mất `redis-app`** | *(Chưa có cache đọc)* | **`100,00%` (`200`), `readiness UP`** | Fail-open + tự phục hồi |
| **A3 — Dừng `mailpit` + `POST /api/auth/register`** | `503 EMAIL_DELIVERY_UNAVAILABLE` (`0,643 s`) | **`201 Created` (`0,580 s`)**, OTP bù sau `2 s` (`verify -> 204`) | Cắt SMTP khỏi HTTP |
| **A2 — Restart `gateway` (1 node)** | `80,00%` (`24` lỗi conn) | `81,25%` *(trước PR #43 thêm `gateway-2` + `edge-lb`)* | Đã khắc phục từ PR #43 |
| **Bộ test chịu lỗi (`compose-availability.sh`)** | `9/9 PASS` | **`11/11 PASS`** *(PR #43 mở rộng lên `13` kịch bản)* | Bao phủ lỗi thật |

---

## 4. Đánh giá Trước / Sau trên Phần cứng Cố định (Kaggle CPU)

Để so sánh công bằng trên **cùng một phần cứng cố định**, toàn bộ lượt đo **Baseline (`f75202b`)** và **Bản nâng cấp hoàn chỉnh (`availability` HEAD)** chạy tuần tự trong cùng một phiên **Kaggle CPU Notebook** (native Linux processes, không cần Docker).

- **Notebook & Harness:** [busbooking-kaggle-availability-eval.ipynb](../../load-tests/availability/busbooking-kaggle-availability-eval.ipynb), [kaggle_runner.py](../../load-tests/availability/kaggle_runner.py), [k6_probe.js](../../load-tests/availability/k6_probe.js), [k6_seat_contention.js](../../load-tests/availability/k6_seat_contention.js)

### Bảng tổng hợp kết quả Kaggle CPU *(đo thực nghiệm trên cùng 1 phiên Kaggle)*

- **Phần cứng cố định ([manifest.json](../../load-tests/results/availability_kaggle/manifest.json)):** `Intel(R) Xeon(R) CPU @ 2.20GHz`, **4 CPU logic** (2 cores × 2 threads), RAM `32.098 MiB` (~31,3 GiB), Linux x86_64.
- **Công cụ & Dữ liệu:** Java `21.0.13.1`, `k6 v0.54.0`, `HAProxy 2.8.30`, `PostgreSQL 16.16`, `Redis 7.0.15`, `RabbitMQ 3.12.1`; nạp [generate_large_dataset.sql](../../load-tests/datasets/generate_large_dataset.sql) (`276.195` chuyến, `~1,018 triệu` booking, `20.005` users).
- **Dữ liệu thô & Artifact đối chứng:** [results_before_after.json](../../load-tests/results/availability_kaggle/results_before_after.json), [comparison_table.csv](../../load-tests/results/availability_kaggle/comparison_table.csv) và các file `base_*.json` / `upg_*.json` trong [load-tests/results/availability_kaggle/](../../load-tests/results/availability_kaggle/).

| Kịch bản / Chỉ số (Kaggle CPU cố định) | Baseline (`f75202b`) | Upgraded (`availability` HEAD) | Mức cải thiện & Giải thích |
|---|---:|---:|---|
| **A0 — Steady Read (`30s`, `10 req/s`)** | `100,00%` (`301/301`), `p50=15,07 ms`, `p95=68,19 ms`, `p99=79,47 ms`, `max=86,70 ms` | **`100,00%` (`301/301`), `p50=12,21 ms`, `p95=22,73 ms`, `p99=55,17 ms`, `max=68,08 ms`** | Giảm `p95` **3,0×** nhờ `redis-app` Cache-Aside + pool `backend-read` tách tải |
| **A1 — Restart 1 `backend` (`30s`, `10 req/s`)** | **`43,85%`** (`132/301`, **`169` lỗi `5xx`**), `p50=19,91 ms`, `p95=484,99 ms`, `p99=1.006,57 ms`, `max=1.121,88 ms` | **`100,00%` (`301/301`, `0` lỗi `5xx`)**, `p50=16,68 ms`, `p95=78,26 ms`, `p99=149,42 ms`, `max=227,08 ms` | Tăng **+56,15%**, xóa sạch `5xx`, giảm `p95` **6,2×** nhờ multi-replica + Pre-stop Delay 4 s + `GET` failover |
| **A1-Rolling — Restart tuần tự 2 `backend-read` (`45s`)** | *(N/A — chỉ có 1 node)* | **`100,00%` (`451/451`, `0` lỗi)**, `p50=16,39 ms`, `p95=54,67 ms`, `p99=768,00 ms`, `max=1.211,30 ms` | Zero-downtime rolling deploy hoàn toàn |
| **A2 — Restart `gateway` (`30s`, `10 req/s`)** | **`66,11%`** (`199/301`, **`102` lỗi `conn_err`**), `p50=17,15 ms`, `p95=301,05 ms`, `p99=982,99 ms`, `max=1.213,79 ms` | **`100,00%` (`300/300`, `0` lỗi)**, `p50=14,57 ms`, `p95=41,35 ms`, `p99=633,40 ms`, `max=1.128,82 ms` | Tăng **+33,89%**, xóa sạch lỗi kết nối, giảm `p95` **7,3×** nhờ HAProxy `edge-lb` + `gateway-2` |
| **A3 — Dừng `mailpit` + `POST /api/auth/register`** | **`503`** (`434,6 ms`) | **`201`** (`1.699,6 ms`), **OTP gửi bù thành công** | Cắt hoàn toàn phụ thuộc SMTP khỏi HTTP qua Transactional Outbox + RabbitMQ + Worker |
| **A4 — Dừng `redis-app` giữa traffic (`25s`)** | *(N/A — chưa có `redis-app`)* | **`100,00%` (`251/251`, `0` lỗi)**, `p50=13,90 ms`, `p95=62,94 ms`, `p99=156,29 ms`, `max=282,55 ms`, CB metric `true` | Fail-open hoàn toàn về PostgreSQL; `busbooking_cache_circuit_state` ghi nhận trên `/actuator/prometheus` |
| **A5 — Kill PG Primary `:5432` → Promote Standby `:5433`** | *(N/A — 1 node PG)* | **`100,00%` (`301/301`, `0` lỗi)**, `p50=8,91 ms`, `p95=28,00 ms`, `p99=45,51 ms`, `pg_promote=1.513,6 ms`, ghi mới **`201`** | JDBC `targetServerType=primary` tự chuyển sang standby vừa promote, không mất khả năng đọc/ghi |
| **A6 — Backup & Restore Verify DR Drill (`--verify-only`)** | *(N/A)* | **RTO verify = `26,87 s`**, `seat_invariant_mismatches=0` | Dump `34,96 MB` restore thử sang scratch DB thành công, `0` lệch ghế trên >1 triệu booking |
| **S3 — Tranh 210 ghế (`200 VUs × 3 iters = 600 req`)** | `210` `201`, `390` `409`, `0` failed sau retry, `p95=4.175,79 ms` | **`210` `201`, `390` `409`**, `546` `503` retry, **`0` failed sau retry**, `p95=3.367,04 ms` | Giữ đúng bất biến `210` ghế, `0` request rớt sau retry; `BookingAdmissionConfig` + fail-fast bảo vệ Hikari pool và giảm `p95` ~19% |

### Biểu đồ đối chứng trên Kaggle CPU

![Availability Before vs After (Kaggle CPU)](../../load-tests/results/availability_kaggle/availability_comparison.png)

![S3 Seat Contention Before vs After (Kaggle CPU)](../../load-tests/results/availability_kaggle/s3_contention_comparison.png)

![Comparison Summary Table (Kaggle CPU)](../../load-tests/results/availability_kaggle/comparison_table.png)

---

## 5. Đánh đổi kiến trúc (Trade-offs) & Quyết định thiết kế

### Đánh đổi chính (Trade-offs)

| Khía cạnh | Cái giá phải trả | Giá trị đổi lại |
|---|---|---|
| **Throughput đặt vé thuần (`S2`)** | Giảm từ `2.400 → 800 req/s` (một số lượt `1.600 req/s`) do request đi qua thêm HAProxy, Gateway, kiểm JWT 2 lớp, ghi `Idempotency-Key` và qua lớp Admission | Không đặt trùng khi retry, không bán quá ghế, không sập dây chuyền khi flash sale, deploy zero-downtime |
| **Tính nhất quán (Eventual Consistency có kiểm soát)** | Cache đọc có TTL `15 s` (số ghế hiển thị khi tìm kiếm có thể trễ vài giây); email OTP trễ thêm `1–2 s` do qua Outbox + RabbitMQ; standby có thể có replication lag nhẹ | Đặt vé thật luôn trừ nguyên tử trên Primary nên không bao giờ bán lố; đăng ký không chết khi SMTP sập; dữ liệu cá nhân/admin vẫn đọc Primary để đảm bảo *read-your-own-writes* |
| **Tách cứng pool `backend` / `backend-read` trên 1 máy** | Trên **1 máy đơn**, chia cứng CPU giữa 2 pool kém hiệu quả hơn gộp chung 1 pool (`current-pooled`: tìm chuyến `1.600 req/s`, đặt vé `p95 = 22 ms` so với `533 ms` khi tách cứng) | Bố cục tách pool vẫn giữ mặc định trong `compose.yaml` để minh họa Bulkhead và sẵn sàng khi tách 2 nhóm sang máy chủ riêng; khi chạy 1 máy khuyến nghị dùng cấu hình gộp (xem [architecture.md](../architecture.md) mục 6) |
| **Độ phức tạp vận hành & tài nguyên** | Từ `3` container lên hơn `10` container (HAProxy, 2 Gateway, 4 Backend, 2 Redis, PG Primary/Standby, RabbitMQ 3 node, Worker, Prometheus/Grafana), tốn RAM/CPU hơn | Xóa SPOF từng tầng, có cảnh báo SLO burn-rate và khả năng khoanh vùng lỗi nhanh |
| **Redis vẫn là 1 node (`redis-edge`, `redis-app`)** | Nếu Redis dừng, hệ thống tạm mất cache đọc và rate limit dùng chung giữa các replica | Nhờ cơ chế **Fail-Open** + Circuit Breaker (và fallback in-memory cho auth rate limit), API chính vẫn phục vụ `100%`, không biến Redis thành SPOF mới |

### Lý do đằng sau các quyết định thiết kế quan trọng

1. **Tại sao dùng Transactional Outbox trên PostgreSQL thay vì gọi thẳng RabbitMQ hoặc dựng Debezium/CDC?**
   - Nếu lưu User vào DB rồi mới publish RabbitMQ (*dual-write*), app crash hoặc RabbitMQ chết ở giữa sẽ khiến User đã tạo nhưng **mất vĩnh viễn email OTP**. Outbox ghi cả User và `outbox_events` trong cùng một local DB transaction nên đảm bảo nguyên tử, không cần 2PC và không phải thêm hạ tầng nặng như Debezium.
2. **Tại sao `BookingAdmission` (Semaphore) phải đặt bên ngoài `@Transactional`?**
   - Nếu đặt bên trong `@Transactional`, Spring sẽ mượn sẵn 1 connection từ HikariCP rồi mới đứng chờ Semaphore → hàng trăm request chờ sẽ làm cạn sạch connection pool và kéo chết các API khác. Đặt ngoài transaction giúp request chỉ xếp hàng nhẹ trong RAM, có slot mới mở kết nối DB.
3. **Tại sao Gateway chỉ retry `GET` mà không retry `POST`?**
   - `GET` là idempotent nên retry sang replica khác an toàn. Với `POST /api/bookings`, nếu backend đã ghi DB xong nhưng rớt mạng trước khi trả response, gateway tự retry sẽ tạo 2 booking. Thay vào đó, client chủ động retry `POST` khi gặp `503` kèm header `Idempotency-Key`.
4. **Tại sao cần `PreStopDelayLifecycle` (`4 s`) khi đã có Graceful Shutdown (`20 s`)?**
   - Graceful shutdown chỉ giữ các request *đã vào* chạy cho xong nhưng đóng cổng ngay với request mới. Trong khoảng `0–2 s` trước khi Gateway kịp probe thấy backend đã tắt, Gateway vẫn gửi request mới tới → sinh `5xx`. Pre-stop delay chuyển `readiness` thành `OUT_OF_SERVICE` nhưng giữ cổng mở thêm `4 s` (gấp đôi chu kỳ probe `2 s`) để Gateway rút node khỏi pool an toàn trước khi drain.
5. **Tại sao không cho toàn bộ `@Transactional(readOnly = true)` đọc từ PostgreSQL Standby?**
   - Do streaming replication bất đồng bộ luôn có độ trễ nhỏ, nếu các API cá nhân/quản trị (xem lịch sử booking vừa đặt, thông tin tài khoản) đọc từ Standby thì user có thể không thấy ngay dữ liệu mình vừa ghi. Vì vậy hệ thống dùng annotation `@StandbyReadAllowed` để chỉ định tuyến các API đọc công khai (tìm chuyến, chi tiết chuyến, tra địa điểm) sang Standby.

---

## 6. Tham số cấu hình chính & Định hướng Production đa vùng

| Nhóm | Biến môi trường chính | Giá trị mặc định |
|---|---|---|
| **Gateway Upstream & CB** | `BACKEND_REPLICAS`, `BACKEND_READ_REPLICAS`, `BACKEND_CIRCUIT_FAILURE_THRESHOLD`, `BACKEND_CIRCUIT_OPEN_DURATION` | `2`, `2`, `3`, `10s` |
| **Graceful & Pre-stop** | `server.shutdown`, `spring.lifecycle.timeout-per-shutdown-phase`, `SHUTDOWN_PRESTOP_DELAY_MS` | `graceful`, `20s`, `4000` |
| **DB Budgets & Admission** | `DB_POOL_TIMEOUT_MS`, `DB_LOCK_TIMEOUT_MS`, `DB_STATEMENT_TIMEOUT_MS`, `BOOKING_ADMISSION_ACQUIRE_TIMEOUT_MS`, `BOOKING_ADMISSION_MAX_QUEUED` | `1000`, `1500`, `2000`, `500`, `128` |
| **DB HA & Read/Write Split** | `DB_URL` (`targetServerType=primary`), `DB_READ_URL` (`targetServerType=preferSecondary`), `FLYWAY_ENABLED` | `true` local / `false` trên replica |
| **Redis App & Outbox HA** | `APP_CACHE_ENABLED`, `APP_CACHE_TIMEOUT_MS`, `AUTH_VERIFICATION_ASYNC_OUTBOX`, `APP_RABBITMQ_QUORUM_QUEUES` | `true`, `100`, `true`, `false` (`true` ở `compose.ha.yaml`) |
| **Observability** | `MANAGEMENT_EXPOSURE`, `GATEWAY_MANAGEMENT_EXPOSURE` | `health` default / `health,prometheus` trong Compose |

**Giới hạn phạm vi 1 host & hướng lên Production đa máy chủ (P2):**
1. **Điều phối container & đa vùng:** Chuyển từ Docker Compose sang **Kubernetes** (Multi-AZ `Deployment`, `HPA`, `PodDisruptionBudget`, `CloudNativePG` operator thay cho `pg-failover-watcher` tự viết).
2. **Distributed Tracing & Continuous Chaos:** Bổ sung OpenTelemetry tracing và chạy soak test + fault injection tự động (Toxiproxy / Chaos Mesh) gate theo SLO burn-rate.
