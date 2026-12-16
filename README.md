# Bus Booking System - Nền tảng đặt vé xe khách trực tuyến

## 1. Tổng quan đề tài

Đặt vé xe khách thủ công khiến khách hàng khó tìm chuyến phù hợp, phải đến quầy để mua vé; nhà xe khó quản lý
chính xác số ghế và thông tin hành khách, nhất là khi nhiều người đặt cùng lúc. Hệ thống cung cấp một nền tảng tập
trung để:

* Tìm kiếm, so sánh chuyến xe theo tuyến, ngày, giá và số ghế còn trống;
* Đặt vé, trừ ghế chính xác và theo dõi, hủy booking của mình;
* Quản trị nhà xe, phương tiện, địa điểm, tuyến đường, chuyến xe và booking.

## 2. Chức năng

| Đối tượng | Chức năng chính |
|---|---|
| **Khách** | Tìm kiếm/xem chuyến xe, xem địa điểm, đăng ký và xác minh email bằng OTP |
| **USER** | Đăng nhập, cập nhật hồ sơ, đặt vé, xem lịch sử và hủy booking của mình |
| **ADMIN** | Quản lý nhà xe, phương tiện, địa điểm, tuyến đường, chuyến xe và tra cứu booking |
| **SUPER_ADMIN** | Có quyền của ADMIN và được nâng/hạ vai trò `USER` ↔ `ADMIN` |

## 3. Kiến trúc, techstack

Bên trong backend là **modular monolith** như Phase 1. Phase 2 thay đổi các thành phần xung
quanh. Chi tiết: [Kiến trúc](docs/architecture.md), [Design pattern](docs/design-patterns.md).

**Phase 1:** ba container, mỗi thành phần một bản; backend nhận request trực tiếp từ client.

```mermaid
flowchart LR
    Client([Client]) -->|HTTP :8080| BE["backend ×1<br/>JWT HS256, rate limit trong RAM<br/>gửi OTP đồng bộ"]
    BE -->|JDBC| PG[(PostgreSQL)]
    BE -->|SMTP| MP[Mailpit]
```

**Hiện tại:** load balancer và API Gateway ở biên, backend nhiều replica, cache,...

```mermaid
flowchart LR
    Client([Client]) -->|":8080 / :8443"| LB["edge-lb<br/>HAProxy"]
    LB --> GW["gateway ×2<br/>JWT RS256, rate limit, CORS"]
    GW <--> RE[(redis-edge)]
    GW -->|ghi, auth, admin| BE["backend ×2<br/>idempotency, admission"]
    GW -->|tìm chuyến, địa điểm| BR["backend-read ×2"]
    BE & BR <--> RA[(redis-app<br/>cache)]
    BE & BR --> PG[("PostgreSQL primary")]
    PG -.->|replication| PS[("PostgreSQL standby")]
    BE -->|outbox| MQ[[RabbitMQ]]
    MQ --> WK[worker] -->|SMTP| MP[Mailpit]
```


| Lớp | Techstack |
|---|---|
| Backend | Java 21, Spring Boot, Spring Data JPA, Flyway (V1–V20) |
| Biên | HAProxy + keepalived, Spring Cloud Gateway |
| Dữ liệu | PostgreSQL (primary + standby), Redis |
| Bất đồng bộ | RabbitMQ, transactional outbox, worker |
| Bảo mật | Spring Security, JWT RS256, BCrypt, OTP qua email |
| Vận hành | Docker Compose, Prometheus, Grafana, GitHub Actions |
| Kiểm thử | JUnit, Mockito, k6, Locust, OWASP ZAP, Semgrep |

## 4. Điểm nổi bật Phase 2

> **Tìm chuyến nhanh gấp 16 lần · đặt vé không sập khi quá tải · restart, mất DB hay máy chủ email không làm rớt request**

| Vấn đề Phase 1 | Cách giải quyết | Lý do chọn | Phase 1 | **Hiện tại** |
|---|---|---|---|---|
| Tìm chuyến chậm: nạp cả entity, không phân trang, thiếu index | Projection SQL, phân trang, index V17, cache `redis-app` | Đọc chiếm phần lớn tải; giảm việc cho DB rẻ hơn thêm máy | 100 req/s | **1.600 req/s** |
| Tìm chuyến dồn dập kéo sập cả đặt vé | Hàng đợi đặt vé theo chuyến, timeout DB trả `503` | Từ chối sớm thay vì để mọi request treo chờ DB | Sập | **p95 22 ms, 0 % lỗi** |
| Gửi lại request đặt vé tạo booking trùng | `Idempotency-Key` | Client thử lại an toàn khi mạng lỗi | Booking trùng | **Chỉ một booking** |
| Backend là SPOF: restart là rớt request | 2 replica, chờ trước khi tắt, `GET` failover ở gateway | Deploy không gián đoạn | 43,85 % thành công | **100 %** |
| Điểm vào là SPOF: chết là mất kết nối | HAProxy + 2 gateway (+ keepalived ở stack HA) | Bỏ SPOF ở biên | 66,11 % thành công | **100 %** |
| PostgreSQL là SPOF: DB chết là sập toàn bộ | Standby + tự promote | Bỏ SPOF ở tầng dữ liệu | Sập | **100 %**, promote 1,5 s |
| Gửi email OTP trong request: máy chủ email chết là không đăng ký được | Outbox + RabbitMQ + worker | Tách email khỏi request, không mất thư | `503` | **`201`**, OTP gửi bù |
| Backend lộ trực tiếp, JWT HS256 dùng chung secret, rate limit trong RAM | API Gateway, JWT RS256, rate limit trên Redis, ZAP + Semgrep trong CI | Chặn ở biên; gateway kiểm được nhưng không ký được token; giới hạn đúng khi nhiều replica | Request xấu tới thẳng backend | **Chặn ở biên** |
| Không metrics, không backup | Prometheus + Grafana, backup/restore | Thấy lỗi trước người dùng, khôi phục được dữ liệu | Không có | **Khôi phục 26,9 s**, 0 lệch ghế |

Đánh đổi: năng lực đặt vé thuần giảm 2.400 → 800 req/s vì thêm gateway và kiểm tra ở mỗi request. Cách đo ở mục 5.

## 5. Kết quả

### 5.1. Hiệu năng

Đo bằng k6 ngày 13/12/2026, Phase 1 so với bản hiện tại (bố cục gộp: một gateway, một nhóm backend cho mọi route),
cùng tổng 4 CPU, cùng dữ liệu, mỗi kịch bản đo 3 lần (lấy trung vị).

| Kịch bản | Phase 1 | **Hiện tại** |
|---|---:|---:|
| S1 tìm chuyến, năng lực (p95 < 300 ms) | 100 req/s | **1.600 req/s** |
| S2 đặt vé, năng lực (p95 < 500 ms) | **2.400 req/s** | 800 req/s |
| S3 500 user tranh 210 ghế: số ghế bán / lệch ghế | 210 / 0 | **210 / 0** |
| S3 request vẫn lỗi sau 5 lần thử lại | 0 % | 8 % |
| S4 đặt vé 300 req/s khi tìm chuyến 1.600 req/s: p95 đặt vé / lỗi tìm | sập từ nấc tìm 400 | **22 ms / 0 %** |

**S1 – Tìm chuyến: số request thành công mỗi giây theo tải gửi vào** (xám: Phase 1, xanh: hiện tại)

```mermaid
%%{init: {"themeVariables": {"xyChart": {"plotColorPalette": "#9ca3af, #2563eb"}}}}%%
xychart-beta
    x-axis "Tải gửi vào (req/s)" ["50", "100", "200", "400", "800", "1600", "2400", "3200"]
    y-axis "Thành công (req/s)" 0 --> 2500
    line [50, 100, 113, 0, 0, 0, 0, 0]
    line [50, 100, 200, 400, 800, 1600, 2396, 1136]
```

Phase 1 bão hòa ở 200 req/s và từ 400 req/s thì không trả lời được request nào; bản hiện tại theo kịp tải tới
2.400 req/s.

**S4 – Đặt vé 300 req/s trong lúc tìm chuyến tăng dần: số lượt đặt vé thành công mỗi giây** (xám: Phase 1, xanh:
hiện tại)

```mermaid
%%{init: {"themeVariables": {"xyChart": {"plotColorPalette": "#9ca3af, #2563eb"}}}}%%
xychart-beta
    x-axis "Tải tìm chuyến chạy song song (req/s)" ["400", "800", "1600", "2400", "3200", "4000"]
    y-axis "Đặt vé thành công (req/s)" 0 --> 320
    line [33, 0, 0, 0, 0, 0]
    line [300, 300, 300, 299, 42, 30]
```

Ở Phase 1, tìm chuyến làm PostgreSQL quá tải nên đặt vé chết theo ngay từ nấc 400; bản hiện tại giữ đủ 300 lượt
đặt/s (p95 22 ms ở nấc 1.600) cho tới khi tìm chuyến vượt năng lực của hệ thống.

- Tìm chuyến tăng 16 lần nhờ projection SQL, phân trang, index V17 và cache `redis-app`; PostgreSQL không còn là
  nút thắt (tối đa 0,53/1,0 CPU, Phase 1 chạm trần 2 CPU từ nấc 200 req/s).
- Đặt vé thuần thấp hơn Phase 1 vì phần CPU dành cho backend nhỏ hơn và mỗi request đi thêm qua gateway; đổi lại,
  đặt vé không bị đường đọc kéo sập (S4) và không lần đo nào lệch bộ đếm ghế.

Chi tiết, cách đo và nút thắt từng tầng: [Kết quả hiệu năng](docs/results/performance.md).

### 5.2. Khả năng chịu lỗi

Đo trên cùng một phiên Kaggle CPU (4 CPU logic, 32 GB RAM), dữ liệu ~276 nghìn chuyến và ~1 triệu booking, tải
đọc 10 req/s. Mốc so sánh là bản `f75202b` (một gateway, một backend, một PostgreSQL, gửi email đồng bộ).

| Kịch bản | Trước | **Sau** |
|---|---|---|
| A0 Bình thường | 100 %, p95 68 ms | **100 %, p95 23 ms** |
| A1 Restart một backend | 43,85 %, 169 lỗi `5xx`, p95 485 ms | **100 %, 0 lỗi, p95 78 ms** |
| A1 Restart lần lượt 2 backend (rolling deploy) | Không làm được (1 node) | **100 %, 0 lỗi** |
| A2 Restart gateway | 66,11 %, 102 lỗi kết nối | **100 %, 0 lỗi** |
| A3 Dừng máy chủ email (SMTP) khi đăng ký | `503` | **`201`, OTP gửi bù thành công** |
| A4 Dừng `redis-app` giữa lúc có tải | Chưa có cache | **100 %, tự chuyển về PostgreSQL** |
| A5 Kill PostgreSQL primary | Không có dự phòng | **100 %, promote standby 1,5 s, ghi mới vẫn `201`** |
| A6 Backup và khôi phục thử | Không có | **Khôi phục 26,9 s, 0 lệch ghế trên >1 triệu booking** |
| S3 Tranh 210 ghế (600 request) | 210 ghế, p95 4,2 s | **210 ghế, p95 3,4 s, 0 request rớt sau thử lại** |

![Tỉ lệ request thành công khi restart backend và gateway, trước và sau](load-tests/results/availability_kaggle/availability_comparison.png)

Chi tiết, biểu đồ và dữ liệu thô: [Kết quả availability](docs/results/availability.md).

## 6. Chạy nhanh

Cần Docker Compose v2 và `openssl`. Hướng dẫn đầy đủ: [Hướng dẫn chạy](docs/running-guide.md).

```bash
[ -f .env ] || cp .env.docker.example .env   # điền mật khẩu, EMAIL_OTP_SECRET
# sinh cặp khóa JWT_PRIVATE_KEY / JWT_PUBLIC_KEY: xem docs/running-guide.md mục 2
docker compose up -d --build
curl http://localhost:8080/api/trips
```

Bố cục khuyến nghị khi chạy trên một máy:
`GATEWAY_2_REPLICAS=0 BACKEND_READ_REPLICAS=0 BACKEND_READ_URIS= docker compose up -d --build`.

| Overlay | Thêm |
|---|---|
| `compose.dev.yaml` | Mở PostgreSQL `5435`, Mailpit UI `8026`, backend + Swagger `8086` |
| `compose.ha.yaml` | PostgreSQL standby + failover, RabbitMQ 3 node, `edge-lb-2` |
| `compose.tls.yaml` | HTTPS `8443` |
| `compose.observability.yaml` | Prometheus `9090`, Grafana `3000` |
| `compose.backup.yaml` | Backup PostgreSQL định kỳ |

Chạy backend trực tiếp bằng Maven: [Running Guide Phase 1](docs/phase1/06-running-guide.md).

## 7. API và kiểm thử

- **API:** base URL `http://localhost:8080/api`; đặc tả [`openapi.json`](docs/openapi.json); Swagger UI ở cổng
  `8086` khi chạy kèm `compose.dev.yaml`. Thiết kế gốc: [API Phase 1](docs/phase1/04-api-design.md); thay đổi sau
  đó: [Thay đổi API](docs/api-changes.md).
- **Unit/integration test:** `./mvnw test` (backend), `./mvnw -f gateway/pom.xml test` (gateway).
- **Smoke test trên Compose:** `scripts/smoke/` (CI chạy `compose-smoke.sh`).
- **Hiệu năng:** k6 so với commit init, [`load-tests/perf/`](load-tests/perf/README.md); Locust Phase 1 ở
  [`load-tests/phase1-locust/`](load-tests/phase1-locust/load_testing.md).
- **Chịu lỗi:** notebook trong [`load-tests/availability/`](load-tests/availability/).
- **Bảo mật:** ZAP, Semgrep và kiểm tra độc lập trong [`security/`](security/).

## 8. Cấu trúc repository

```text
├── compose*.yaml     # stack chính và các overlay: ha, observability, backup, tls, dev
├── src/              # backend Spring Boot
├── gateway/          # API gateway (Spring Cloud Gateway)
├── deploy/           # edge-lb (HAProxy, keepalived), postgres-ha, rabbitmq-ha, observability
├── scripts/
│   ├── ops/          # backup/restore PostgreSQL, sinh chứng chỉ TLS dev
│   ├── smoke/        # smoke test và kiểm thử chịu lỗi trên Compose
│   └── security/     # công cụ ZAP dùng trong workflow bảo mật
├── security/         # ZAP, Semgrep, kiểm tra độc lập, báo cáo
├── load-tests/       # Locust Phase 1, availability, hiệu năng (k6) và số liệu
├── requests/         # request mẫu (.http)
└── docs/             # tài liệu Phase 2; phase1/ là tài liệu lúc bàn giao Phase 1
```
