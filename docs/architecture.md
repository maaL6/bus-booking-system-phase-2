# Kiến trúc sau cải tiến

Tài liệu này so sánh kiến trúc lúc bàn giao Pha 1 (commit init `cc0ac24`, mô tả ở
[`phase1/03-system-architecture.md`](phase1/03-system-architecture.md)) với kiến trúc hiện tại. Lý do cho từng
thay đổi nằm ở [`improvements.md`](improvements.md), các pattern ở [`design-patterns.md`](design-patterns.md).

## 1. Kiến trúc Pha 1

```text
            Client
              │ HTTP :8080
              ▼
   ┌──────────────────────────┐
   │ backend (1 replica)      │  JWT HS256, rate limit trong RAM,
   │ Spring Boot              │  tìm chuyến nạp cả entity, không phân trang,
   │                          │  đặt vé: khóa Trip rồi trừ ghế, gửi OTP qua SMTP đồng bộ
   └──────┬───────────┬───────┘
          │ JDBC      │ SMTP
          ▼           ▼
     ┌──────────┐ ┌─────────┐
     │ postgres │ │ mailpit │
     └──────────┘ └─────────┘
```

Ba container, mỗi thành phần một bản. Backend nhận request trực tiếp từ client và tự lo xác thực, giới hạn tần
suất, CORS.

## 2. Kiến trúc hiện tại

```text
                          Client
                            │ :8080 (HTTPS :8443 với compose.tls.yaml)
                            ▼
              ┌───────────────────────────┐
              │ edge-lb (HAProxy, TCP)    │  stack HA: thêm edge-lb-2 + keepalived (VIP)
              └─────────────┬─────────────┘
                   PROXY protocol v2, leastconn
                 ┌──────────┴──────────┐
                 ▼                     ▼
          ┌─────────────┐       ┌─────────────┐        ┌────────────┐
          │ gateway     │       │ gateway-2   │◄──────►│ redis-edge │ rate limit
          └──────┬──────┘       └──────┬──────┘        └────────────┘
                 │ JWT RS256, rate limit, CORS, chặn path, chọn nhóm backend
        ghi, auth, quản trị            │        tìm chuyến, chi tiết chuyến, địa điểm
                 ▼                     ▼
       ┌──────────────────┐   ┌──────────────────┐     ┌───────────┐
       │ backend ×2       │   │ backend-read ×2  │◄───►│ redis-app │ cache, rate limit auth
       │ idempotency,     │   │                  │     └───────────┘
       │ admission, outbox│   └────────┬─────────┘           ▲
       └──┬────────────┬──┘            │                     │
          │            └───────────────┼─────────────────────┘
          ▼ JDBC                       ▼ JDBC
   ┌──────────────────────────────────────────────────┐
   │ postgres (primary)  ── streaming replication ──► │ postgres-standby (stack HA)
   │ migrate: Flyway chạy một lần trước khi mở tải    │ pg-failover-watcher: promote standby
   └──────────────────────────────────────────────────┘
          ▲ outbox_events
   ┌──────┴──────┐     ┌──────────────┐     ┌────────┐
   │ relay trong │────►│ rabbitmq     │────►│ worker │──SMTP──► mailpit
   │ backend     │     │ (HA: 3 node) │     └────────┘
   └─────────────┘     └──────────────┘
```

Tùy chọn bật thêm bằng overlay: Prometheus + Grafana (`compose.observability.yaml`), backup định kỳ
(`compose.backup.yaml`), HTTPS ở gateway (`compose.tls.yaml`), PostgreSQL/RabbitMQ/edge-lb dự phòng
(`compose.ha.yaml`). Cách chạy: [`running-guide.md`](running-guide.md).

## 3. Thành phần

| Thành phần | Vai trò | Ở đâu |
|---|---|---|
| `edge-lb` | Load balancer TCP, service duy nhất mở cổng ra máy | `deploy/edge-lb/haproxy.cfg` |
| `gateway`, `gateway-2` | Spring Cloud Gateway: kiểm JWT, rate limit, CORS, giới hạn body, chọn nhóm backend, circuit breaker cho từng instance backend | `gateway/`, [`api-gateway.md`](api-gateway.md) |
| `redis-edge` | Bộ đếm rate limit của gateway | `compose.yaml` |
| `backend` | Mọi route ghi, xác thực, quản trị; chạy relay outbox | `src/` |
| `backend-read` | Cùng image với `backend`, chỉ nhận route đọc công khai | `compose.yaml` |
| `redis-app` | Cache đọc, cache principal JWT, bộ đếm rate limit auth dùng chung | `src/main/java/.../cache/` |
| `postgres` | Dữ liệu nghiệp vụ, bảng outbox | `src/main/resources/db/migration/` |
| `migrate` | Job chạy Flyway một lần rồi thoát | profile `migrate` |
| `rabbitmq`, `worker` | Hàng đợi và tiến trình gửi email OTP | `src/main/java/.../outbox/`, profile `worker` |
| `postgres-standby`, `pg-failover-watcher` | Bản sao nóng và tự promote khi primary chết (stack HA) | `deploy/postgres-ha/` |
| Prometheus, Grafana | Metrics, cảnh báo SLO, dashboard | `deploy/observability/` |

## 4. Mạng Docker

Compose chia bốn mạng: `edge` (client tới `edge-lb`), `gw` (`edge-lb` tới gateway), `app` (gateway tới backend),
`data` (backend tới PostgreSQL, Redis, RabbitMQ). Chỉ `edge-lb` publish cổng. Hai gateway có địa chỉ cố định
`172.28.10.10` và `172.28.10.11`; backend chỉ tin `X-Forwarded-For` khi kết nối tới từ hai địa chỉ này
(`TRUSTED_PROXY_REGEX`), nên rate limit vẫn tính theo từng client. Overlay `compose.dev.yaml` mở lại PostgreSQL,
Mailpit và backend trên loopback để phát triển, đổi lại mất sự cô lập.

## 5. Đường đi của một request

**Tìm chuyến** (`GET /api/trips?originId=..&destinationId=..&departureDate=..`):
client → `edge-lb` → gateway (rate limit theo IP) → `backend-read` → `redis-app` (trúng cache thì trả luôn) →
PostgreSQL (projection SQL, có index, một trang 20 dòng).

**Đặt vé** (`POST /api/bookings`):
client → `edge-lb` → gateway (kiểm JWT, rate limit 5 lần/10 s mỗi user) → `backend` → xếp hàng theo chuyến
(admission) → một transaction: ghi khóa idempotency, `UPDATE trips ... RETURNING price` trừ ghế, `INSERT` booking
→ commit → xóa cache của chuyến sau commit.

**Đăng ký** (`POST /api/auth/register`):
backend ghi user và một dòng `outbox_events` (OTP đã mã hóa) trong cùng transaction rồi trả `201`. Relay đọc
outbox, publish sang RabbitMQ có xác nhận; `worker` nhận và gửi SMTP. SMTP chết không làm request lỗi.

## 6. Cấu hình khuyến nghị khi chạy trên một máy

Lần đo ngày 13/12/2026 ([`results/performance.md`](results/performance.md) mục 0) cho thấy trên một máy, gộp
thành một gateway và một nhóm backend cho mọi route (`current-pooled`) tốt hơn tách hai gateway và hai nhóm
backend: CPU của nhóm này không cho nhóm kia mượn được khi tách cứng.

```bash
GATEWAY_2_REPLICAS=0 BACKEND_READ_REPLICAS=0 BACKEND_READ_URIS= docker compose up -d --build
```

Bố cục mặc định của `compose.yaml` (hai gateway, hai nhóm) vẫn giữ để thể hiện khả năng chịu lỗi từng tầng và
phù hợp khi mỗi nhóm chạy trên máy riêng.
