# Design pattern đã áp dụng

Cấu trúc core backend xử lý logic nghiệp vụ giữ nguyên từ Pha 1: **Hexagonal / Ports & Adapters** (`business/port` khai báo cổng,
`data/adapter` hiện thực). Các pattern dưới đây được thêm vào đúng chỗ của kiến trúc cũ nên tầng nghiệp vụ gần như
không phải đổi. Mỗi pattern sửa một điểm yếu cụ thể trong [`improvements.md`](improvements.md).

## 1. Biên và định tuyến

| Pattern | Ở đâu | Vì sao |
|---|---|---|
| **API Gateway** | `gateway/` (Spring Cloud Gateway) | Gom JWT, rate limit, CORS, giới hạn body, chặn path về một chỗ; request xấu bị chặn trước khi tốn CPU backend |
| **Chain of Responsibility** (filter chain) | `RequireJwt`, `PathGuardFilter`, `MaxBodySize`, `RequireJson`, `EdgeRateLimit`… | Mỗi filter một việc, bật/tắt theo route trong `application.yaml`; thêm quy tắc không sửa code cũ |
| **Reverse proxy + load balancer** | HAProxy (`deploy/edge-lb/`), stack HA thêm `edge-lb-2` | Một cổng ra ngoài, chia tải cho 2 gateway; cấu hình keepalived/VIP có sẵn nhưng Compose chưa chạy |
| **Client-side load balancing + health check** | `BackendRegistry`, `BackendLoadBalancerFilter` | Gateway tự biết replica nào sống, không cần service discovery riêng (Eureka, Consul) |

## 2. Đọc dữ liệu

| Pattern | Ở đâu | Vì sao |
|---|---|---|
| **Cache-Aside** + khóa có version | `RedisAppCacheClient` | Ứng dụng tự quyết đọc/ghi cache; tăng version sau commit thay vì xóa từng khóa, tránh ghi đè dữ liệu cũ |
| **Circuit Breaker** (`CLOSED` → `OPEN` → `HALF_OPEN`) | `AppCacheCircuitBreaker`; `BackendRegistry` cho từng instance backend | Phụ trợ chết thì ngắt ngay, không chờ timeout; `HALF_OPEN` chỉ cho một request thử |
| **Null Object** | `NoOpAppCacheClient` | Tắt cache bằng cấu hình mà code gọi không phải kiểm `null` |
| **Read/Write Splitting** (CQRS nhẹ) | `ReadWriteDataSourceConfig`, `@StandbyReadAllowed`, nhóm `backend-read` | Tách tải đọc khỏi đường ghi; chỉ truy vấn công khai đánh dấu mới đọc standby để không đọc phải dữ liệu cũ |
| **Projection (DTO query) + Pagination** | `TripSearchRepositoryImpl`, `PageQuery`, `PageResult` | Chỉ lấy đúng cột và số dòng cần |

## 3. Tính đúng của nghiệp vụ

| Pattern | Ở đâu | Vì sao |
|---|---|---|
| **Atomic conditional update** (compare-and-set trong DB) | `TripRepository.reserveSeats` / `releaseSeats` | Không bán quá ghế mà không cần khóa trong ứng dụng; đúng với nhiều replica |
| **Idempotency Key** | header `Idempotency-Key`, bảng `booking_idempotency` | Gửi lại cùng request chỉ tạo một booking |
| **Transactional Outbox** | `JdbcEmailVerificationOutbox`, `OutboxRelay`, bảng `outbox_events` | Ghi user và sự kiện trong một transaction: không có chuyện lưu DB xong mà mất message |
| **Message queue + Competing Consumers** | RabbitMQ (publisher confirm, quorum queue) → `worker` | Gửi email bất đồng bộ, chạy được nhiều worker; SMTP chết thì message nằm chờ |

## 4. Chịu tải và chịu lỗi

| Pattern | Ở đâu | Vì sao |
|---|---|---|
| **Bulkhead / Admission control** | `@TripAdmission` (`BookingAdmissionConfig`), BCrypt semaphore, executor xóa cache có giới hạn | Một chuyến "nóng" hay một đợt đăng nhập không chiếm hết pool, CPU của cả hệ thống |
| **Load shedding / Fail-fast** | `503 SERVICE_BUSY`, `DatabaseBusy`, `503 UPSTREAM_UNAVAILABLE` | Từ chối sớm thay vì để mọi request cùng timeout |
| **Timeout budget** | timeout DB < timeout route của gateway (`RouteTimeoutBudgetTest`) | Client nhận `503` có ý nghĩa thay vì `504` |
| **Retry có backoff và trần thời gian** | `TransientDatabaseRetryConfig` | Chỉ thử lại lỗi DB tạm thời, có trần để không dồn thêm tải |
| **Rate limiter** (token bucket dùng chung) | `EdgeRateLimitGatewayFilterFactory`, `RedisAuthRateLimiter` | Giới hạn đúng khi có nhiều replica; `429` kèm `Retry-After` |
| **Fail-open** | rate limit của gateway và backend, cache | Phụ trợ không quan trọng chết thì dịch vụ chính vẫn chạy |
| **Primary–standby replication + failover** | `deploy/postgres-ha/`, `pg-failover-watcher` | DB không còn là điểm chết đơn lẻ |
| **Graceful shutdown + pre-stop delay** | `PreStopDelayLifecycle` | Deploy không rớt request |

## 5. Bảo mật và vận hành

| Pattern | Ở đâu | Vì sao |
|---|---|---|
| **Chữ ký bất đối xứng** (RS256) | backend ký bằng khóa bí mật, gateway kiểm bằng khóa công khai | Gateway kiểm được nhưng không tự ký được token |
| **Defense in depth** | gateway kiểm JWT, backend kiểm lại và phân quyền | Ai đi vòng qua gateway thì backend vẫn tự bảo vệ |
| **Health endpoint + metrics** | Actuator, Prometheus, Grafana | Làm căn cứ cho định tuyến, tự khởi động lại và cảnh báo |
| **Externalized configuration** | các lớp `*Properties`, profile `worker`, `migrate`, `tls` | Một image chạy nhiều vai trò chỉ bằng cấu hình |

## 6. Cách chọn

1. Mỗi pattern sửa một điểm yếu đã đo được ở bản Pha 1, chỉ được chấp thuận nếu giá trị mang lại đủ lớn so với đánh đổi (đánh giá bằng số liệu thực tế sau thay đổi).
2. Ưu tiên pattern nhẹ không thêm hạ tầng nặng: client-side load balancing thay service mesh, semaphore theo chuyến
   thay hệ thống hàng đợi riêng, outbox trên chính PostgreSQL thay CDC/Debezium. Cả hệ thống vẫn vừa một bộ Compose.
3. Giữ hay bỏ theo số đo: tách cứng nhóm đọc/ghi đã được đo và thua bố cục gộp có admission khi chạy trên một máy
   ([`improvements.md`](improvements.md) mục 6).
