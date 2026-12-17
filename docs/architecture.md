# Kiến trúc hệ thống (Pha 2)

Tài liệu này mô tả kiến trúc hệ thống sau khi cải tiến và so sánh với bản Pha 1 (commit `cc0ac24`, xem thêm ở [`phase1/03-system-architecture.md`](phase1/03-system-architecture.md)). Lý do chọn từng giải pháp nằm ở [`improvements.md`](improvements.md), còn chi tiết các pattern ở [`design-patterns.md`](design-patterns.md).

## 1. Kiến trúc Pha 1 (trước cải tiến)

```mermaid
flowchart LR
    Client -->|"HTTP :8080"| Backend["backend (1 bản, Spring Boot)"]
    Backend -->|JDBC| PG[("postgres")]
    Backend -->|SMTP| Mailpit["mailpit"]
```

Ở Pha 1, hệ thống chỉ có 3 container (`backend`, `postgres`, `mailpit`), mỗi thành phần chạy đúng một bản. Backend nhận request trực tiếp từ client và tự xử lý mọi việc: xác thực JWT (HS256), rate limit lưu trong RAM, CORS, truy vấn DB và gửi email OTP đồng bộ qua SMTP.

Cách này gọn khi mới dựng, nhưng không có lớp dự phòng: restart backend là rớt request, Mailpit lỗi là không đăng ký được, còn rate limit trong RAM sẽ sai lệch ngay khi chạy nhiều replica.

## 2. Kiến trúc hiện tại

```mermaid
flowchart TB
    Client["Client"] -->|":8080 (hoặc HTTPS :8443)"| Edge["edge-lb (HAProxy TCP)"]

    subgraph GW["Tầng Gateway"]
        direction LR
        GW1["gateway"]
        GW2["gateway-2"]
        RedisEdge[("redis-edge (rate limit)")]
        GW1 <--> RedisEdge
        GW2 <--> RedisEdge
    end

    Edge -->|"PROXY v2, leastconn"| GW1
    Edge -->|"PROXY v2, leastconn"| GW2

    subgraph APP["Tầng ứng dụng"]
        direction LR
        BE["backend ×2 (ghi, auth, quản trị)"]
        BERead["backend-read ×2 (đọc công khai)"]
        RedisApp[("redis-app (cache & rate limit auth)")]
        BE <--> RedisApp
        BERead <--> RedisApp
    end

    GW1 -->|"JWT RS256, rate limit, CORS"| BE
    GW1 --> BERead
    GW2 --> BE
    GW2 --> BERead

    subgraph DATA["Dữ liệu & Xử lý bất đồng bộ"]
        direction TB
        PG[("postgres primary + outbox_events")]
        PGStandby[("postgres-standby (HA)")]
        PG -.->|"streaming replication"| PGStandby

        RMQ["rabbitmq (HA: 3 node)"]
        Worker["worker (gửi email OTP)"]
        Mailpit["mailpit (SMTP)"]

        PG -->|"outbox relay (trong backend)"| RMQ
        RMQ --> Worker
        Worker -->|SMTP| Mailpit
    end

    BE -->|JDBC| PG
    BERead -->|JDBC| PG
    BERead -.->|"DB_READ_URL (HA)"| PGStandby
```

Ngoài bộ mặc định trong `compose.yaml`, các tính năng vận hành được tách thành từng file overlay để bật khi cần (xem cách chạy ở [`running-guide.md`](running-guide.md)):

| Overlay | Chức năng |
|---|---|
| `compose.ha.yaml` | Bật dự phòng: thêm `edge-lb-2` (cổng dự phòng, chưa có VIP), `postgres-standby` + `pg-failover-watcher`, và RabbitMQ 3 node |
| `compose.tls.yaml` | Bật HTTPS (`:8443`) ở tầng gateway |
| `compose.observability.yaml` | Bật Prometheus và Grafana để theo dõi metrics và cảnh báo SLO |
| `compose.backup.yaml` | Chạy sidecar backup PostgreSQL định kỳ |
| `compose.dev.yaml` | Mở cổng PostgreSQL, Mailpit và backend ra `localhost` để tiện debug khi phát triển |

## 3. Vai trò từng thành phần

### Tầng biên và Gateway
- **`edge-lb`** (`deploy/edge-lb/haproxy.cfg`): Load balancer TCP chạy HAProxy, là **service duy nhất mở cổng ra ngoài**. Nó cân bằng tải sang 2 gateway theo thuật toán `leastconn` và giữ IP gốc của client bằng PROXY protocol v2.
- **`gateway`, `gateway-2`** (`gateway/`, chi tiết ở [`api-gateway.md`](api-gateway.md)): Spring Cloud Gateway. Đứng chặn trước backend để kiểm tra JWT (RS256), áp rate limit, xử lý CORS, giới hạn kích thước request body, định tuyến sang đúng nhóm backend và ngắt mạch (circuit breaker) cho từng instance backend nếu gặp lỗi liên tiếp.
- **`redis-edge`** (`compose.yaml`): Lưu bộ đếm rate limit dùng chung cho cả 2 gateway. Tách riêng khỏi `redis-app` để tải ở biên không ảnh hưởng đến cache nghiệp vụ.

### Tầng ứng dụng và Cache
- **`backend`** (`src/`): Chạy 2 replica, xử lý toàn bộ các route ghi, xác thực (auth), quản trị, và chạy tiến trình relay để đọc bảng outbox đẩy sang RabbitMQ.
- **`backend-read`** (`compose.yaml`): Dùng cùng Docker image với `backend`, chạy 2 replica, nhưng chỉ nhận các route đọc công khai (tìm chuyến, xem chi tiết chuyến, tra địa điểm). Tách riêng để lưu lượng tìm chuyến lớn không làm nghẽn luồng đặt vé.
- **`redis-app`** (`src/main/java/.../cache/`): Cache dữ liệu đọc nhiều (địa điểm, kết quả tìm chuyến, chi tiết chuyến), cache thông tin JWT principal và lưu bộ đếm rate limit cho phần auth dùng chung giữa các replica.

### Tầng dữ liệu và Hàng đợi
- **`postgres`** (`src/main/resources/db/migration/`): Lưu dữ liệu nghiệp vụ và bảng `outbox_events`.
- **`migrate`** (profile `migrate`): Container chạy Flyway migration một lần rồi tự thoát trước khi mở tải cho backend.
- **`rabbitmq` và `worker`** (`src/main/java/.../outbox/`, profile `worker`): Hàng đợi và tiến trình nền chuyên gửi email OTP qua SMTP, tách việc gửi mail ra khỏi luồng request đăng ký.

### Dự phòng và Giám sát (tùy chọn)
- **`postgres-standby`, `pg-failover-watcher`** (`deploy/postgres-ha/`): Bản sao nóng của PostgreSQL và tiến trình theo dõi, tự động promote standby lên làm primary nếu primary gặp sự cố (dùng trong stack HA).
- **Prometheus, Grafana** (`deploy/observability/`): Thu thập metrics, hiển thị dashboard và cảnh báo SLO.

## 4. Phân tách mạng Docker

`compose.yaml` chia hệ thống thành 4 mạng riêng để cô lập traffic theo từng lớp:

1. **`edge`**: Từ client vào `edge-lb`.
2. **`gw`**: Từ `edge-lb` vào `gateway` / `gateway-2`.
3. **`app`**: Từ gateway vào `backend` / `backend-read`.
4. **`data`**: Từ backend vào PostgreSQL, Redis và RabbitMQ.

Chỉ `edge-lb` publish cổng ra máy host; các dịch vụ bên trong không thể truy cập trực tiếp từ ngoài.

Hai gateway được gán IP nội bộ cố định (`172.28.10.10` và `172.28.10.11`). Backend cấu hình `TRUSTED_PROXY_REGEX` để **chỉ tin header `X-Forwarded-For` gửi từ 2 địa chỉ này**. Nhờ đó, rate limit vẫn tính đúng theo IP thật của từng client mà không bị giả mạo header.

> Khi dùng `compose.dev.yaml` để phát triển, cổng của PostgreSQL, Mailpit và backend sẽ được mở lại trên loopback (`localhost`) để tiện thao tác, đổi lại sẽ không còn sự cô lập mạng như trên.

## 5. Đường đi của một số request chính

### Tìm chuyến (`GET /api/trips?originId=..&destinationId=..&departureDate=..`)
1. Client gửi request qua `edge-lb` đến `gateway`.
2. Gateway áp rate limit theo IP rồi chuyển sang `backend-read`.
3. `backend-read` kiểm tra `redis-app`; nếu có sẵn cache thì trả về ngay.
4. Nếu chưa có cache, truy vấn PostgreSQL bằng projection SQL (chỉ lấy các cột cần thiết, có index và phân trang 20 dòng/trang), lưu cache rồi trả về client.

### Đặt vé (`POST /api/bookings`)
1. Client gửi request qua `edge-lb` đến `gateway`.
2. Gateway kiểm tra JWT và áp rate limit (5 lần / 10 giây mỗi user), sau đó chuyển sang `backend`.
3. Request đi qua lớp admission (xếp hàng theo từng chuyến để tránh hàng trăm request cùng tranh một hàng trong DB làm cạn connection pool).
4. Trong một transaction duy nhất:
   - Ghi khóa idempotency vào `booking_idempotency` (nếu có header `Idempotency-Key`).
   - Trừ ghế bằng một câu `UPDATE trips ... RETURNING price`.
   - Chèn bản ghi mới vào `bookings`.
5. Sau khi commit thành công, xóa/vô hiệu hóa cache của chuyến xe tương ứng trên `redis-app`.

### Đăng ký tài khoản (`POST /api/auth/register`)
1. Backend tạo user mới và ghi kèm một dòng sự kiện (chứa OTP đã mã hóa) vào bảng `outbox_events` trong **cùng một transaction**, sau đó trả ngay `201 Created` cho client.
2. Tiến trình relay trong `backend` định kỳ đọc các dòng đang chờ ở `outbox_events` và publish sang RabbitMQ (có publisher confirm).
3. `worker` nhận message từ RabbitMQ và gửi email OTP qua SMTP. Nếu SMTP đang chết, request đăng ký vẫn thành công và email sẽ được gửi bù khi SMTP hoạt động lại.

## 6. Cấu hình khuyến nghị khi chạy trên một máy

Kết quả đo hiệu năng ngày 13/12/2026 ([`results/performance.md`](results/performance.md), mục 0) cho thấy: khi chạy toàn bộ hệ thống trên **một máy duy nhất**, gộp về **1 gateway và 1 nhóm backend chung** (`current-pooled`) cho hiệu năng tốt hơn so với tách 2 gateway và 2 nhóm backend. Lý do là khi tách cứng, CPU cấp cho nhóm này lúc rảnh không thể nhường sang cho nhóm kia đang tải cao.

Lệnh chạy theo cấu hình gộp trên một máy:

```bash
GATEWAY_2_REPLICAS=0 BACKEND_READ_REPLICAS=0 BACKEND_READ_URIS= docker compose up -d --build
```

Bố cục mặc định trong `compose.yaml` (2 gateway, 2 nhóm backend) vẫn được giữ lại để minh họa khả năng chịu lỗi từng tầng và làm nền sẵn cho trường hợp triển khai mỗi nhóm trên máy riêng.
