# Bus Booking System - Nền tảng đặt vé xe khách trực tuyến

## 1. Tổng quan đề tài

### 1.1. Bối cảnh

Hiện nay, nhu cầu di chuyển bằng xe khách rất phổ biến. Tuy nhiên, việc quản lý thông tin chuyến xe, lịch trình, số ghế còn trống và đặt vé vẫn có thể gặp nhiều bất tiện nếu được thực hiện thông qua các phương thức thủ công (phương thức truyền thống).

Về phía khách hàng, khó khăn trong việc tìm kiếm chuyến xe phù hợp và kiểm tra tình trạng ghế có thể mất nhiều thời gian, mất thời gian đi lại đến quầy để đặt vé.

Về phía nhà xe, việc quản lý chuyến xe, số lượng vé và thông tin hành khách cần đảm bảo tính chính xác, đặc biệt khi có nhiều yêu cầu đặt vé cùng lúc.

Vì vậy, hệ thống quản lý đặt vé xe khách trực tuyến được xây dựng nhằm cung cấp một nền tảng tập trung để người dùng tìm kiếm chuyến xe và thực hiện đặt vé, đồng thời hỗ trợ quản trị viên quản lý các dữ liệu cơ bản của hệ thống.

### 1.2. Vấn đề

Hệ thống tập trung giải quyết các vấn đề chính sau:

* Người dùng khó tìm kiếm và so sánh các chuyến xe phù hợp với nhu cầu di chuyển.
* Thông tin về tuyến đường, thời gian khởi hành, giá vé và số ghế còn trống cần được quản lý tập trung.
* Việc đặt vé thủ công gây khó khăn trong việc quản lý thông tin hành khách và số lượng vé.
* Số lượng ghế còn trống cần được cập nhật sau khi có booking.
* Người dùng cần có khả năng theo dõi các booking đã thực hiện.
* Quản trị viên cần có khả năng quản lý dữ liệu của hệ thống.

## 2. Chức năng và phạm vi pha 1

| Đối tượng | Chức năng chính |
|---|---|
| **Khách** | Tìm kiếm/xem chuyến xe, xem địa điểm, đăng ký và xác minh email bằng OTP |
| **USER** | Đăng nhập, cập nhật hồ sơ, đặt vé, xem lịch sử và hủy booking của mình |
| **ADMIN** | Quản lý nhà xe, phương tiện, địa điểm, tuyến đường, chuyến xe và tra cứu booking |
| **SUPER_ADMIN** | Có quyền của ADMIN và được nâng/hạ vai trò `USER` ↔ `ADMIN` |


## 3. Kiến trúc, công nghệ và tổ chức mã nguồn

BusBooking là **modular monolith**, kết hợp **Layered Architecture** với **Ports và Adapters**. Controller tiếp nhận HTTP; Business xử lý nghiệp vụ qua các interface (*ports*); adapter hiện thực truy cập dữ liệu, bảo mật và gửi email.

```mermaid
flowchart LR
    Client[Client / Postman] --> Security[Spring Security]
    Security --> API[Controller / DTO]
    API --> Business[Business Services]
    Business --> Domain[Domain]
    Business --> Ports[Outbound Ports]
    Adapter[Infrastructure Adapters] -.->|implements| Ports
    Adapter --> DB[(PostgreSQL)]
    Adapter --> SMTP[SMTP / Mailpit]
```

```text
src/main/java/com/example/busbooking/
├── api/           # Controllers, DTOs, mappers, validation
├── business/      # Services, commands, ports, results
├── domain/        # Models, enums, business exceptions
├── data/          # JPA entities, repositories, adapters, mappers
├── security/      # JWT, BCrypt, HMAC OTP, rate limiting
├── notification/  # SMTP email adapter
├── config/        # Cấu hình ứng dụng
└── exception/     # Chuẩn hóa lỗi HTTP
```

Cấu trúc repository:

```text
├── compose*.yaml     # stack chính và các overlay: ha, observability, backup, tls, dev
├── src/              # backend Spring Boot
├── gateway/          # API gateway (Spring Cloud Gateway)
├── deploy/           # cấu hình hạ tầng: edge-lb (HAProxy, keepalived), postgres-ha,
│                     # rabbitmq-ha, observability (Prometheus, Grafana)
├── scripts/
│   ├── ops/          # backup/restore PostgreSQL, sinh chứng chỉ TLS dev
│   ├── smoke/        # smoke test và kiểm thử chịu lỗi trên Compose (CI dùng compose-smoke.sh)
│   └── security/     # công cụ ZAP dùng trong workflow bảo mật
├── security/         # bộ kiểm thử bảo mật: ZAP, Semgrep, kiểm tra độc lập, báo cáo
├── load-tests/       # kiểm thử tải Pha 1 (Locust), availability (Kaggle), hiệu năng (k6) và số liệu
├── requests/         # request mẫu (.http)
└── docs/             # phase1/ tài liệu Pha 1; api-gateway.md và results/ là tài liệu Pha 2; openapi.json
```

| Thành phần | Công nghệ và cách sử dụng |
|---|---|
| Backend | **Java 21, Spring Boot**, build/chạy bằng Maven Wrapper |
| Database | **PostgreSQL + Spring Data JPA**; **Flyway V1–V19** quản lý phiên bản schema |
| Cache & Hàng đợi | **Redis** (`redis-edge` rate limit ở gateway, `redis-app` cache-aside fail-open ở backend), **RabbitMQ + Worker** (transactional outbox gửi OTP bất đồng bộ) |
| Bảo mật | **Spring Security, JWT (RS256), BCrypt** (có bulkhead), email OTP (niêm phong `AES-256-GCM` trong outbox); phân quyền theo vai trò |
| Tích hợp | **SMTP** gửi OTP; **Mailpit** hỗ trợ kiểm tra email khi phát triển |
| API và kiểm thử | REST/JSON, Springdoc OpenAPI/Swagger, JUnit, Mockito, Locust |
| Môi trường | Có thể dùng Docker cho PostgreSQL/Mailpit; cách chạy container phụ thuộc cấu hình repository |

## 4. Cấu hình và chạy nhanh (chạy cả hệ thống bằng Docker Compose: [Hướng dẫn chạy](docs/running-guide.md); chạy backend bằng Maven: [Running Guide Pha 1](docs/phase1/06-running-guide.md))

**Cần có:** JDK 21, PostgreSQL, SMTP (có thể dùng Mailpit) và source code chứa `pom.xml`, `mvnw.cmd`.

1. Chuẩn bị database PostgreSQL và SMTP; xác nhận địa chỉ/cổng đang sử dụng.
2. Cấu hình biến môi trường `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_PRIVATE_KEY`, `EMAIL_OTP_SECRET` và `SMTP_*` theo [Running Guide](docs/phase1/06-running-guide.md). `JWT_PRIVATE_KEY` là khóa bí mật RSA (PKCS#8, tối thiểu 2048 bit, Base64 một dòng) dùng ký access token RS256, độc lập với secret OTP; biến secret HS256 cũ đã bị bỏ, người dùng có token cũ phải đăng nhập lại. API gateway (Docker Compose) chỉ nhận nửa công khai của cùng cặp khóa qua `JWT_PUBLIC_KEY` để kiểm token ở biên; hai khóa lệch cặp làm mọi request tới endpoint cần đăng nhập nhận `401` tại gateway; **Spring Boot chạy trực tiếp không tự đọc `.env`**.
3. Từ thư mục gốc repository, chạy:

   ```powershell
   $env:SPRING_PROFILES_ACTIVE = "dev"
   .\mvnw.cmd spring-boot:run
   ```

Khi kết nối database thành công, **Flyway kiểm tra/áp dụng các migration** khi ứng dụng khởi động. Với cấu hình local cổng `8085`, mở [Swagger UI](http://localhost:8085/swagger-ui/index.html) để thử API. Repository có `compose.yaml` với các service `edge-lb` (load balancer TCP trước hai gateway), `gateway` và `gateway-2` (API gateway), `redis-edge` (Redis của rate limit ở gateway, chỉ gateway kết nối được), `redis-app` (Redis cache-aside fail-open cho đường đọc và principal JWT), `backend` và `backend-read` (hai nhóm backend cùng image: `backend-read` phục vụ tra cứu công khai, `backend` phục vụ phần còn lại; mỗi nhóm mặc định `2` replicas, failover `GET` qua gateway), `postgres`, `rabbitmq`, `worker` (relay outbox + gửi OTP bất đồng bộ) và `mailpit`; biến môi trường cho Compose lấy từ `.env.docker.example` (`.env.example` dành cho chạy bằng Maven). Chỉ `edge-lb` publish cổng `8080` (API tại `http://localhost:8080/api`); hai gateway, `redis-edge`, `redis-app`, hai nhóm backend, `postgres`, `rabbitmq`, `worker` và `mailpit` không truy cập được từ máy host. Khi cần truy cập trực tiếp cho phát triển local, chạy kèm `compose.dev.yaml` (`docker compose -f compose.yaml -f compose.dev.yaml up -d`) để mở lại backend `8086` (`replicas: 1`), PostgreSQL `5435` và Mailpit UI `8026`; overlay này bỏ sự cô lập mạng, chỉ dùng ở máy phát triển. Overlay `compose.ha.yaml` (`docker compose -f compose.yaml -f compose.ha.yaml up -d`) thêm PostgreSQL standby với failover tự động, RabbitMQ 3 node và `edge-lb-2`; khi bật, chỉ tìm chuyến, chi tiết chuyến và tra địa điểm công khai đọc từ standby (có thể trễ vài mili giây), còn booking, tài khoản và danh sách admin luôn đọc primary; `scripts/smoke/compose-ha.sh` kiểm tra cách định tuyến này và failover trên một stack dùng một lần. Xem cổng, bootstrap và hạn chế SMTP của profile `dev` tại [Running Guide](docs/phase1/06-running-guide.md), gateway và mạng Compose tại [API Gateway](docs/api-gateway.md), báo cáo nâng cấp Availability tại [Kết quả đo Availability Pha 2](docs/results/availability.md), và kết quả đo tải so với commit init tại [Kết quả đo hiệu năng Pha 2](docs/results/performance.md).

## 5. API và kiểm thử

- Tài liệu api đầy đủ: [thiết kế API Pha 1](docs/phase1/04-api-design.md) và [thay đổi API sau Pha 1](docs/api-changes.md); Swagger cung cấp đặc tả tại `http://localhost:8085/v3/api-docs` khi backend chạy và docs được bật.
- **File api json:** [api json file](docs/openapi.json)

- **Kiểm thử tự động:** JUnit/Mockito và integration test; chạy `.\mvnw.cmd test` sau khi cấu hình **database test riêng** như Running Guide.
- **Load test Pha 1 (Kaggle CPU, Locust):** tại 20 người dùng ảo, snapshot CSV ghi GET **2.834 request / 48,01 RPS**, POST **2.789 / 47,21 RPS**; console cuối lượt ghi tương ứng **2.864 / 48,05 RPS** và **2.816 / 47,16 RPS**. Cả hai nguồn ghi 0 lỗi; nguyên nhân chênh lệch và mốc thống kê chuẩn **chưa xác minh**. Đây là *baseline thử nghiệm*, không phải giới hạn hiệu năng của hệ thống. Xem [kết quả kiểm thử tải](docs/phase1/load-test-results.md).

## 6. Tài liệu

Mục lục đầy đủ: [`docs/README.md`](docs/README.md).

**Cải tiến Pha 2 và hệ thống hiện tại**

| Tài liệu | Nội dung |
|---|---|
| [Các cải tiến](docs/improvements.md) | Vấn đề của Pha 1, cải tiến đã làm, lý do và số liệu chứng minh |
| [Kiến trúc](docs/architecture.md) | Kiến trúc Pha 1 so với hiện tại, thành phần, mạng, đường đi request |
| [Design pattern](docs/design-patterns.md) | Pattern đã áp dụng và lý do |
| [Thay đổi API](docs/api-changes.md) | RS256, phân trang, `Idempotency-Key`, mã lỗi mới, hạn mức gateway |
| [Thay đổi database](docs/database-changes.md) | V17–V20, bảng mới, tách đọc/ghi, backup |
| [API Gateway](docs/api-gateway.md) | Thiết kế biên mạng, JWT RS256, rate limit và TLS |
| [Hướng dẫn chạy](docs/running-guide.md) | Docker Compose, overlay, smoke test, lỗi thường gặp |
| [Kết quả hiệu năng](docs/results/performance.md) | Đo tải so với commit init, cùng ngân sách 4 CPU |
| [Kết quả availability](docs/results/availability.md) | Kịch bản chịu lỗi A0–A6 trước/sau |

**Pha 1** (bản bàn giao, commit init): [`docs/phase1/`](docs/phase1/README.md) gồm tổng quan và yêu cầu, thiết kế
database, kiến trúc, API, tổ chức mã nguồn, hướng dẫn chạy và kết quả kiểm thử tải Locust
([hướng dẫn chạy Locust](load-tests/phase1-locust/load_testing.md)).

> **Lưu ý:** Không commit `.env`, mật khẩu, JWT/OTP secret hay dữ liệu cá nhân thật. Khi thay đổi database, tạo migration Flyway mới thay vì sửa migration đã áp dụng.

### Gợi ý cải tiến cho Pha 2

Các gợi ý lúc bàn giao Pha 1 (tối ưu PostgreSQL và tìm chuyến, đặt vé đồng thời, cache Redis, monitoring, Docker và
CI/CD, kiểm thử tải và bảo mật) đã được triển khai; chi tiết và số liệu ở [`docs/improvements.md`](docs/improvements.md).
