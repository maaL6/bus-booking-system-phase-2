# 8. Sơ đồ kiến trúc mục tiêu Pha 2

> **Trạng thái:** đã triển khai và nghiệm thu qua các đợt Pha 2:
> - **Đợt 1 (lõi DB & API):** index V17, projection tìm chuyến, giữ ghế nguyên tử, `Idempotency-Key` (V18), validation, timeout DB, health endpoint, siết image Docker.
> - **Đợt 2 (API Gateway):** định tuyến theo danh sách trắng, làm sạch request ở biên, CORS ở biên, cô lập mạng Docker, profile TLS tùy chọn (`tls`, HSTS), RS256 với kiểm token ở biên, rate limit phân tán trên `redis-edge`.
> - **Đợt 3–4 (Availability & Async Outbox, PR `#40`):** nhiều replica `backend` (`BACKEND_REPLICAS=2`), graceful shutdown, gateway readiness probe + failover `GET`, retry deadlock/serialization (`40P01`/`40001`) ngoài `@Transactional`, BCrypt bulkhead `503`, `redis-app` cache-aside fail-open có circuit breaker (đọc danh mục + JWT principal + invalidate `AFTER_COMMIT`), và transactional outbox (V19, OTP niêm phong `AES-256-GCM`) + `SKIP LOCKED` relay + RabbitMQ + `worker` (xem chi tiết đo kiểm tại [phase2Results/availability.md](phase2Results/availability.md)).
> - **Chưa triển khai:** Prometheus/Grafana/Loki/Tempo; `/api/v2` và keyset pagination; phân trang danh sách admin danh mục; `pg_stat_statements`; `CREATE INDEX CONCURRENTLY`; virtual threads; cổng quản trị riêng cho Actuator ở backend; job dọn `booking_idempotency` / `outbox_events` cũ; gateway nhiều instance + `kid`/JWKS/refresh token/HMAC chống đi vòng/L2-L3 rate limit/chặn IP; tách job Flyway riêng trước khi mở traffic.
> **Căn cứ:** [07-phase2-architecture-proposal.md](07-phase2-architecture-proposal.md). Tài liệu này chỉ minh họa bằng sơ đồ; lý do, rủi ro và cách đo xem tại tài liệu 07, kết quả đo Availability xem tại [phase2Results/availability.md](phase2Results/availability.md).

Mỗi phần dưới đây gồm một sơ đồ nhỏ về **một vấn đề**, kèm so sánh ngắn **Pha 1 → Pha 2**.

## 8.1. Bức tranh tổng thể

```mermaid
flowchart LR
    C[Client] --> GW[API Gateway]
    GW --> API[busbooking-api]
    API --> PG[(PostgreSQL)]
    API --> R[(Redis)]
    WK[Worker] -->|đọc outbox| PG
    WK <--> MQ[[RabbitMQ]]
    WK --> SMTP[SMTP]
```

| Thành phần | Làm gì |
|---|---|
| **API Gateway** | Cửa vào duy nhất, chặn request xấu |
| **busbooking-api** | Toàn bộ nghiệp vụ (modular monolith, giữ nguyên lõi Pha 1) |
| **PostgreSQL** | Nguồn sự thật |
| **Redis** | Cache và bộ đếm rate limit |
| **Worker** | Làm việc chạy nền: gửi email, job định kỳ |
| **RabbitMQ** | Hàng đợi giữa API và worker |

Pha 2 **không tách microservices**.

## 8.2. Lớp biên: API Gateway

**Pha 1:** client gọi thẳng backend, database cũng mở cổng ra ngoài.

```mermaid
flowchart LR
    C[Client] -->|HTTP| API[Backend :8086]
    C -.->|mở cổng| PG[(PostgreSQL :5435)]
```

**Pha 2:** chỉ gateway lộ ra ngoài, phần còn lại nằm trong mạng riêng.

```mermaid
flowchart LR
    C[Client] -->|HTTPS| GW[API Gateway]
    subgraph PRIVATE[Mạng riêng]
        API[busbooking-api]
        PG[(PostgreSQL)]
    end
    GW --> API
    API --> PG
```

Gateway đảm nhận: TLS, CORS, kiểm JWT, giới hạn kích thước request, rate limit, định tuyến.
Gateway **không** quyết định phân quyền nghiệp vụ và **không** giữ khóa ký JWT hay mật khẩu database.

## 8.3. Rate limit phân tán

**Pha 1:** mỗi instance tự đếm trong RAM, chỉ áp cho auth.
**Pha 2:** mọi gateway đếm chung trên Redis, nên chạy nhiều instance vẫn đúng.

```mermaid
flowchart LR
    C[Client] --> GW1[Gateway 1]
    C --> GW2[Gateway 2]
    GW1 --> RE[(Redis<br/>bộ đếm chung)]
    GW2 --> RE
```

## 8.4. Xác thực JWT

**Pha 1:** JWT HS256; mỗi request đều query `users` join `roles`.
**Pha 2:** JWT RS256; gateway kiểm chữ ký bằng khóa công khai, API lấy thông tin user từ cache.

```mermaid
flowchart LR
    C[Client] -->|JWT| GW[Gateway<br/>kiểm chữ ký]
    GW --> API[busbooking-api]
    API -->|1. tìm user| R[(Redis)]
    API -.->|2. nếu chưa có| PG[(PostgreSQL)]
```

## 8.5. Đường đọc: tìm chuyến xe

**Pha 1:** `GET /api/trips` trả cả bảng, không có index.
**Pha 2:** có phân trang và index; dữ liệu đọc nhiều được cache (Cache-Aside).

```mermaid
flowchart LR
    C[Client] --> API[busbooking-api]
    API -->|1. đọc cache| R[(Redis)]
    API -.->|2. cache miss| PG[(PostgreSQL<br/>có index)]
    API -.->|3. ghi lại cache| R
```

Số ghế còn trống **luôn lấy từ database** khi đặt vé; cache chỉ dùng để hiển thị.

## 8.6. Đường ghi: đặt vé

**Pha 1:** khóa hàng trip, chạy khoảng 8 câu SQL; không chống gửi trùng.
**Pha 2:** một transaction ngắn, giữ ghế bằng một câu `UPDATE` nguyên tử, có `Idempotency-Key`.

```mermaid
flowchart TB
    A[POST /api/bookings<br/>+ Idempotency-Key] --> B{Key đã dùng?}
    B -->|Có| R1[Trả lại booking cũ]
    B -->|Chưa| C{UPDATE trips<br/>trừ ghế được?}
    C -->|Không| R2[409 hết ghế]
    C -->|Có| D[INSERT booking<br/>INSERT outbox]
    D --> R3[201 Created]
```

Mọi bước trong khung chạy trong **một transaction**. Lỗi thì rollback toàn bộ.

## 8.7. Bất đồng bộ: gửi email

**Pha 1:** API gọi SMTP ngay trong request; SMTP chậm thì người dùng phải chờ.
**Pha 2:** API chỉ ghi sự kiện vào bảng `outbox_events`, worker gửi email sau.

```mermaid
flowchart LR
    API[busbooking-api] -->|cùng transaction| OB[(outbox_events)]
    OB --> WK[Worker]
    WK --> MQ[[RabbitMQ]]
    MQ --> WK2[Worker]
    WK2 --> SMTP[SMTP]
    MQ -.->|lỗi nhiều lần| DLQ[[Dead letter queue]]
```

- API trả kết quả ngay, không chờ email.
- SMTP lỗi thì worker thử lại; quá số lần cho phép thì chuyển sang DLQ.
- Mã OTP dạng rõ không bao giờ nằm trong hàng đợi.

## 8.8. Mở rộng ngang

**Pha 1:** một backend.
**Pha 2:** nhiều instance API và worker. Chạy được vì API không giữ session, còn rate limit và cache nằm trên Redis.

```mermaid
flowchart LR
    GW[API Gateway] --> A1[api 1]
    GW --> A2[api 2]
    GW --> A3[api N]
    A1 --> PG[(PostgreSQL)]
    A2 --> PG
    A3 --> PG
    PG --> W1[worker 1]
    PG --> W2[worker M]
```

## 8.9. Module bên trong busbooking-api

**Pha 1:** package chia theo tầng (`api`, `business`, `data`…), Trip và Booking dùng repository của nhau.
**Pha 2:** chia theo nghiệp vụ; các module chỉ gọi nhau qua facade hoặc sự kiện.

```mermaid
flowchart LR
    ID[identity]
    CAT[catalog]
    TRIP[trip]
    BK[booking]
    NT[notification]

    BK -->|TripInventory.reserve| TRIP
    ID -.->|sự kiện| NT
    BK -.->|sự kiện| NT
```

| Module | Nội dung |
|---|---|
| `identity` | Đăng ký, OTP, đăng nhập, hồ sơ, vai trò |
| `catalog` | Địa điểm, nhà xe, phương tiện, tuyến |
| `trip` | Chuyến xe và tồn ghế |
| `booking` | Đặt và hủy vé |
| `notification` | Gửi email, chỉ nghe sự kiện |

Bên trong mỗi module vẫn giữ Ports & Adapters như Pha 1.

## 8.10. Giám sát (Observability)

**Pha 1:** không có metrics hay health endpoint.
**Pha 2:**

```mermaid
flowchart LR
    GW[Gateway] --> P[Prometheus]
    API[busbooking-api] --> P
    WK[Worker] --> P
    P --> G[Grafana]
```

Thêm Actuator (health, readiness), log có cấu trúc và trace (Loki, Tempo).

## 8.11. Lộ trình

```mermaid
flowchart LR
    D0[0. Đo lại] --> D1[1. Phân trang, index<br/>đặt vé nguyên tử]
    D1 --> D2[2. API Gateway]
    D2 --> D3[3. Redis cache<br/>nhiều instance]
    D3 --> D4[4. Outbox<br/>RabbitMQ, worker]
    D4 --> D5[5. Tùy chọn]
```

Nếu thời gian hạn chế, ưu tiên đợt 0, 1, 2 và phần cache của đợt 3 (mục 7.15).
