# 7. Đề xuất cải tiến kiến trúc Pha 2

> **Trạng thái:** đợt 1 đã triển khai (index V17, projection tìm chuyến, giữ ghế nguyên tử, `Idempotency-Key`, validation, timeout DB, health endpoint, siết image Docker). Từ đợt 0 mới có bộ dữ liệu lớn và CI; chưa đo lại tải, chưa có Prometheus/Grafana. Đợt 2 (API Gateway + Gatekeeper) đã triển khai: định tuyến theo danh sách trắng, làm sạch request ở biên, CORS ở biên, cô lập mạng Docker, RS256 với kiểm token ở biên, rate limit trên Redis; profile TLS tùy chọn: xem PR riêng (chưa có trên nhánh này). Chưa làm trong đợt 2: retry và circuit breaker ở gateway; `kid`/JWKS và xoay khóa; refresh token; header HMAC chống đi vòng; giới hạn route admin theo mạng; kiểm hình dạng body ở biên; Gateway Aggregation; tầng L2 (theo tài khoản, cần Redis app) và L3 (throttle toàn cục); giới hạn request đồng thời; danh sách IP chặn; nhiều instance backend; đo tải S0/S6. Đợt 3–5 chưa triển khai. Chưa làm trong đợt 1: `/api/v2` và keyset pagination; phân trang danh sách admin danh mục; các mục Compose của 7.10.2 (bỏ `container_name`, giới hạn CPU/RAM, sửa SMTP profile dev, layered jar); `pg_stat_statements`; retry deadlock/lỗi tuần tự hóa; `CREATE INDEX CONCURRENTLY`; virtual threads; cổng quản trị riêng cho Actuator; job dọn `booking_idempotency`.
> **Căn cứ:** đọc mã nguồn tại commit `fd6b5f3` và số liệu baseline trong `load-tests/`. Chưa chạy ứng dụng và chưa đo lại, nên mọi mức cải thiện nêu ở đây là giả thuyết, cần kiểm chứng theo mục 7.14.
> **Quy ước đường dẫn:** mã Java tính từ `src/main/java/com/example/busbooking/`, migration tính từ `src/main/resources/db/migration/`.
> **Phiên bản:** dự án dùng Spring Boot 4.2.0 (`pom.xml:11`). Tên artifact và thuộc tính cấu hình trong tài liệu theo Spring Cloud 2025.1 / Spring Cloud Gateway 5, cần đối chiếu lại với BOM khi triển khai.

## 7.1. Tóm tắt

Pha 1 là một modular monolith sạch: quy tắc phụ thuộc được giữ đúng, toàn vẹn ghế được bảo vệ bằng transaction, khóa hàng và ràng buộc `CHECK`. Điểm yếu tập trung ở ba chỗ:

1. **Không có lớp biên.** Backend và PostgreSQL publish thẳng ra host, không TLS. CORS, rate limit và JWT đều nằm trong servlet filter của backend, nên không chạy được nhiều instance.
2. **Đường đọc không có giới hạn.** `GET /api/trips` trả toàn bộ bảng. Bảng `trips` và `bookings` không có index phụ nào. Không có cache.
3. **Đường ghi và tích hợp đều đồng bộ.** Một lần đặt vé chạy khoảng 8 câu SQL, trong đó 7 câu chạy khi đang giữ khóa hàng. Email OTP được gửi ngay trên luồng xử lý request.

**Kiến trúc mục tiêu:** giữ modular monolith làm lõi, thêm bốn thứ: API Gateway kiêm Gatekeeper ở biên, Redis cho cache và rate limit, outbox + RabbitMQ + worker cho việc bất đồng bộ, và observability. Pha 2 không tách microservices; mục 7.13 chỉ vạch lộ trình.

**Việc phải làm trước tiên là đo lại.** Baseline hiện tại không phản ánh năng lực hệ thống: 20 user ảo nghỉ 0,2–0,6 giây giữa các request chỉ tạo được tối đa khoảng 49 RPS, đúng bằng con số đã đo (48,0 và 47,2 RPS). Ở mức tải đó, kiến trúc nào cũng cho cùng kết quả, và thêm một hop gateway còn làm độ trễ tăng vài mili giây.

## 7.2. Hiện trạng

### 7.2.1. Điểm mạnh cần giữ

- **Quy tắc phụ thuộc đúng.** `business/` chỉ import `business`, `domain`, JDK và hai annotation Spring (`@Service`, `@Transactional`); `domain/` không import gì ngoài JDK (kiểm bằng grep trên toàn bộ câu lệnh `import`).
- **Toàn vẹn ghế nhiều lớp.** Khóa hàng `PESSIMISTIC_WRITE`, câu `UPDATE` có điều kiện, và `CHECK (available_seats >= 0)` ở database (`V7__create_trips.sql:14`).
- **Bảo mật cẩn thận.** Từ chối mặc định (`security/SecurityConfig.java:82`), JWT kiểm chặt thuật toán và thời hạn, OTP chỉ lưu dạng HMAC, đăng nhập dùng hash giả để chống dò thời gian (`business/service/AuthService.java:66`), lỗi không lộ chi tiết nội bộ.
- **Không có session.** `SessionCreationPolicy.STATELESS` (`security/SecurityConfig.java:60`), thuận lợi cho mở rộng ngang.
- **Có integration test đồng thời** cho đặt vé (`TripBookingIntegrationTest`).

### 7.2.2. Điểm yếu có bằng chứng

| # | Phát hiện | Bằng chứng | Hệ quả |
|---|---|---|---|
| E1 | Backend và database publish thẳng ra host, không TLS, không có điểm vào duy nhất | `compose.yaml:12-13`, `compose.yaml:32-33`; `application.properties:47` | Bề mặt tấn công rộng; không có chỗ đặt load balancer |
| E2 | Rate limiter nằm trong bộ nhớ, khóa toàn cục, chỉ phủ 4 endpoint auth, khóa theo IP kết nối | `security/ratelimit/AuthRequestRateLimiter.java:9,18`; `AuthRateLimitFilter.java:15,34` | N instance thì hạn mức nhân N; sau proxy mọi client chung một IP; `POST /api/bookings` và `GET /api/trips` không bị giới hạn |
| E3 | Khi bảng đếm đầy 10.000 khóa, mọi khóa mới bị từ chối | `AuthRequestRateLimiter.java:33-35` | Kẻ tấn công dùng nhiều IP có thể khóa đăng nhập và đăng ký của người khác đến hết cửa sổ |
| E4 | Mỗi request có token hợp lệ tốn một truy vấn `users` join `roles` | `security/JwtAuthenticationFilter.java:45-46`; `CurrentUserLoader.java:13` | Tải database tăng tuyến tính theo lượng request đã đăng nhập |
| E5 | JWT ký HS256 bằng khóa đối xứng, sống 24 giờ, không refresh, không thu hồi | `security/JwtService.java:27-32,52`; `application.properties:27` | Token lộ dùng được 24 giờ; thành phần nào muốn kiểm chữ ký cũng phải giữ chính khóa ký |
| R1 | `GET /api/trips` không phân trang, không lọc trạng thái hay thời gian | `data/repository/SpringDataTripRepository.java:59-86`; `api/controller/TripController.java:28-43` | Khoảng 485 byte mỗi chuyến (baseline: 2.426 byte cho 5 chuyến). Với 1.005 chuyến sau fixture POST, mỗi lần gọi khoảng 0,5 MB |
| R2 | `trips` không có index phụ; `bookings` chỉ có khóa chính và unique `booking_code` | `V7__create_trips.sql`; `V8__create_bookings.sql`; `V16__defer_optional_catalog_indexes.sql:25-28` | Tìm chuyến, lịch sử booking và `countSeats` đều quét toàn bảng |
| R3 | Bộ lọc tùy chọn viết kiểu `(:skip = true OR col = :p)` | `SpringDataTripRepository.java:67-75`; `SpringDataBookingRepository.java:17-19` | Planner khó dùng index kể cả khi có |
| R4 | Lịch sử booking và danh sách quản trị không phân trang | `business/service/BookingService.java:58-65` | Kích thước phản hồi tăng theo dữ liệu |
| W1 | Đặt vé: khoảng 8 câu SQL trong transaction, 7 câu chạy khi giữ khóa hàng trip | `BookingService.java:31-46`; `data/mapper/TripPersistenceMapper.java:17-24`; `data/entity/TripEntity.java:22-28`; `RouteEntity.java:15-20`; `VehicleEntity.java:17-19` | Khóa giữ lâu hơn cần thiết. Con số suy ra từ mã (liên kết `LAZY` bị mapper truy cập), cần xác nhận bằng SQL log |
| W2 | `POST /api/bookings` không có idempotency | `BookingService.java:27-47` | Client gửi lại do timeout sẽ tạo booking trùng và trừ ghế hai lần |
| W3 | Validation hở: `quantity` không có trần, tên và số điện thoại không giới hạn độ dài | `api/dto/booking/BookingRequest.java`; cột `VARCHAR(100)` và `VARCHAR(20)` trong `V8` | Dữ liệu quá dài nhiều khả năng thành lỗi 500 thay vì 400 (chưa chạy thử) |
| W4 | Không đặt `lock_timeout`, `statement_timeout`; HikariCP để mặc định | `application.properties` (không có cấu hình pool) | Khi nghẽn, request xếp hàng chờ kết nối tới 30 giây |
| A1 | SMTP gọi đồng bộ trên luồng request, sau khi tài khoản đã commit | `business/service/EmailVerificationService.java:38-39,64`; `application.properties:40-42`; `exception/GlobalExceptionHandler.java:103-105` | SMTP chậm thì đăng ký treo nhiều giây; SMTP hỏng thì trả 503 dù tài khoản đã tạo |
| O1 | Không có actuator, metrics, health endpoint, trace | `pom.xml` | Không quan sát được connection pool, thời gian chờ khóa; baseline chỉ đo CPU và RAM của tiến trình Java |
| O2 | Dockerfile chạy bằng root, không cache dependency, không healthcheck; compose không healthcheck backend; không có CI | `Dockerfile:6-9,12,20`; `compose.yaml:24-59,62` | Build chậm, khó tự phục hồi, không có cổng kiểm soát chất lượng |
| M1 | Package chia theo tầng kỹ thuật; Trip và Booking phụ thuộc chéo ở mức repository | `business/service/TripService.java:26`; `BookingService.java:20` | Khó tách module về sau |
| T1 | Ba nguồn thời gian khác nhau | `BookingService.java:45` (`LocalDateTime.now()`) so với `config/TimeConfig.java` (UTC); `application.properties:12` so với `:23`; cột `TIMESTAMP` không múi giờ | Rủi ro lệch giờ khi thêm quy tắc theo thời gian. Cần kiểm chứng và chuẩn hóa |
| L1 | Baseline bị giới hạn bởi máy phát tải, dữ liệu rất nhỏ | `load-tests/scripts/get_trip_locust.py:5`; `post_booking_locust.py:21`; fixture GET chỉ 5 chuyến | Không so sánh được hai kiến trúc ở mức tải này |

## 7.3. Kiến trúc mục tiêu

```mermaid
flowchart TB
    C["Client: Web / Mobile / Locust"] -->|HTTPS 443| GW
    subgraph EDGE["Vùng biên: cổng duy nhất publish ra ngoài"]
        GW["API Gateway + Gatekeeper<br/>Spring Cloud Gateway"]
        RE[("Redis edge<br/>bộ đếm rate limit")]
        GW --- RE
    end
    subgraph APP["Vùng ứng dụng: mạng riêng"]
        API["busbooking-api x N<br/>modular monolith, stateless"]
        WK["busbooking-worker x M<br/>outbox relay, email, job định kỳ"]
    end
    subgraph DATA["Vùng dữ liệu: mạng riêng"]
        PG[("PostgreSQL primary")]
        RP[("Read replica, tùy chọn")]
        RA[("Redis app<br/>cache, principal")]
        MQ[["RabbitMQ<br/>sự kiện, hàng email, DLQ"]]
    end
    SMTP["SMTP / Mailpit"]
    OBS["Prometheus + Grafana + Loki / Tempo"]
    GW -->|HTTP nội bộ, cân bằng tải| API
    API --> PG
    API -.->|chỉ đọc| RP
    API --> RA
    WK -->|đọc outbox, SKIP LOCKED| PG
    WK --> MQ
    MQ --> WK
    WK --> SMTP
    WK --> RA
    PG --> RP
    OBS -.-> GW
    OBS -.-> API
    OBS -.-> WK
```

| Thành phần | Vai trò | Giữ bí mật nào |
|---|---|---|
| Gateway (Gatekeeper) | Điểm vào duy nhất: TLS, định tuyến, kiểm tra và làm sạch request, rate limit, cân bằng tải | Chỉ khóa **công khai** JWT và mật khẩu Redis edge |
| `busbooking-api` | Toàn bộ nghiệp vụ và phân quyền; nguồn sự thật | Khóa ký JWT, khóa HMAC OTP, thông tin truy cập DB và Redis app |
| `busbooking-worker` | Cùng codebase, chạy profile `worker`: đẩy outbox, gửi email, job định kỳ | Thông tin truy cập DB, RabbitMQ, SMTP |
| Redis edge / Redis app | Tách riêng để gateway không đọc hay ghi được cache nghiệp vụ | — |
| RabbitMQ | Hàng đợi công việc và sự kiện, có DLQ | — |

### 7.3.1. Bản đồ pattern

| Pattern | Áp dụng vào đâu | Mục | Ưu tiên |
|---|---|---|---|
| Gateway Routing | Một điểm vào, định tuyến theo nhóm route | 7.4 | P0 |
| Gateway Offloading | TLS, CORS, nén, rate limit, request ID chuyển ra biên | 7.4 | P0 |
| Gatekeeper | Kiểm tra và làm sạch ở biên, cô lập bí mật | 7.4 | P0 |
| Rate Limiting, Throttling | Token bucket trên Redis, ba tầng | 7.5 | P0 |
| Index Table, phân trang | Index tìm chuyến và lịch sử booking | 7.6 | P0 |
| Idempotent Receiver | `Idempotency-Key` cho `POST /api/bookings` | 7.7 | P0 |
| Health Endpoint Monitoring | Readiness, liveness | 7.9, 7.11 | P0 |
| Cache-Aside | Redis cho địa điểm, chuyến xe, principal | 7.6 | P1 |
| Transactional Outbox, Publisher/Subscriber, Competing Consumers | Email OTP và sự kiện miền | 7.8 | P1 |
| Retry, Circuit Breaker, Bulkhead, Timeout | Theo từng phụ thuộc | 7.9 | P1 |
| Mở rộng ngang + Load Balancing | N instance sau gateway | 7.10 | P1 |
| Queue-Based Load Leveling, Asynchronous Request-Reply | Đặt vé giờ cao điểm | 7.7 | P2 |
| CQRS, Materialized View | Tách query service, read model | 7.6 | P2 |
| Gateway Aggregation, Backends for Frontends | Gộp nhiều lời gọi cho một màn hình | 7.4 | P2 |
| Strangler Fig | Lộ trình tách dịch vụ qua gateway | 7.13 | P2 |
| Saga, Compensating Transaction | Khi có thanh toán | 7.7 | Tương lai |
| Valet Key, Sharding, Geode, Event Sourcing | Không áp dụng: chưa có lưu trữ tệp, dữ liệu nhỏ, một vùng triển khai, không cần lịch sử sự kiện | — | Không |

## 7.4. Lớp biên: API Gateway và Gatekeeper

### 7.4.1. Chọn công nghệ

| Tiêu chí | Spring Cloud Gateway (đề xuất) | Nginx | Kong / APISIX |
|---|---|---|---|
| Cùng stack Java 21 / Spring Boot 4 | Có | Không | Không |
| Bộ lọc tùy biến cho Gatekeeper | Viết bằng Java, unit test được | njs hoặc Lua | Plugin Lua hoặc cấu hình |
| Rate limit phân tán | Có sẵn `RequestRateLimiter` dùng Redis | Cần OpenResty hoặc bản Plus | Có plugin |
| Kiểm JWT | Spring Security resource server | Cần module ngoài | Có plugin |
| Circuit breaker, retry, cân bằng tải | Có sẵn | Hạn chế | Có |
| Chi phí (ước lượng) | Thêm một JVM, thêm 1–3 ms mỗi hop | Rất nhẹ | Trung bình |
| Chạy trên Kaggle | `java -jar` | `apt-get install nginx` | Cài gói riêng |

Chọn **Spring Cloud Gateway bản Server WebFlux** (`spring-cloud-starter-gateway-server-webflux`). Lý do: nhóm đã quen Spring, các luật Gatekeeper là mã Java có test, và nó chạy được như một tiến trình thường trên Kaggle. Nginx là lựa chọn thay thế nếu ưu tiên overhead thấp nhất và chấp nhận viết luật bằng njs.

Lưu ý phiên bản: từ Spring Cloud 2025.x, thuộc tính nằm dưới `spring.cloud.gateway.server.webflux.*`. Khối `spring.cloud.gateway.routes` chép từ hướng dẫn cũ có thể không được nạp mà không báo lỗi.

### 7.4.2. Bảng định tuyến

Các con số hạn mức là điểm xuất phát, cần chỉnh theo số đo.

| Route | Điều kiện | Kiểm JWT ở biên | Rate limit | Body tối đa | Timeout | Retry |
|---|---|---|---|---|---|---|
| `catalog-read` | `GET /api/trips`, `/api/trips/{id}`, `/api/locations` | Không | Theo IP: 20 req/s, burst 40 | — | 3 s | 2 lần |
| `auth-public` | `POST /api/auth/{register,login,verify-email,resend-verification}` | Không | Theo IP, giữ hạn mức hiện có: 5, 10, 20, 5 lần mỗi phút (`application.properties:54-57`) | 4 KB | 10 s, giảm còn 3 s sau mục 7.8 | Không |
| `self` | `GET /api/auth/me`, `GET`/`PUT /api/users/me`, `GET /api/users/me/bookings` | Bắt buộc | Theo user: 10 req/s | 4 KB | 3 s | Chỉ `GET` |
| `booking` | `POST /api/bookings`, `GET`/`DELETE /api/bookings/{id}` | Bắt buộc | Theo user: 5 lần `POST` mỗi 10 s | 4 KB | 5 s | Không retry `POST` |
| `admin` | `/api/admin/**` | Bắt buộc | Theo user: 20 req/s | 16 KB | 5 s | Chỉ `GET` |
| `docs` | `/swagger-ui/**`, `/v3/api-docs/**` | — | — | — | — | Chỉ bật ở dev |
| mặc định | Mọi đường dẫn khác | — | — | — | — | Trả 404 theo JSON chuẩn |

Route `admin` chỉ nên mở cho mạng quản trị (VPN, danh sách IP) hoặc một listener riêng không publish công khai.

### 7.4.3. Gateway Offloading

| Mối quan tâm | Hiện nay | Sau khi chuyển ra gateway | Backend còn giữ |
|---|---|---|---|
| TLS | Không có | Gateway kết thúc TLS, thêm HSTS | — |
| CORS | `CorsFilter` tự dựng (`security/SecurityConfig.java:38-52`) | Gateway xử lý preflight | Tắt CORS ở backend để tránh trùng header `Access-Control-Allow-Origin` |
| Rate limit | Bộ nhớ, 4 endpoint | Token bucket trên Redis, mọi route | Hạn mức theo tài khoản (mục 7.5) |
| JWT: cú pháp, chữ ký, thời hạn | `JwtAuthenticationFilter` | Gateway loại token sai hoặc hết hạn | Vẫn kiểm lại và nạp user để phân quyền |
| Nén | Không | Gzip cho JSON từ 1 KB | — |
| Request ID, trace | Không | Gateway sinh `X-Request-Id` và `traceparent` | Đưa vào MDC của log |
| Kích thước, Content-Type | Mặc định của Tomcat | Trả 413 và 415 tại biên | `@Size`, `@Max` trên DTO |
| Timeout, retry, circuit breaker | Không | Theo từng route | Timeout database |
| Cân bằng tải | Không | Round-robin kèm health check | Endpoint readiness |
| Header bảo mật, access log | Không | Gateway thêm và ghi log JSON | Log nghiệp vụ |

### 7.4.4. Gatekeeper

**Định nghĩa.** Gatekeeper đặt một máy trung gian có đặc quyền tối thiểu giữa client và máy tin cậy. Máy trung gian kiểm tra và làm sạch request, nhưng không giữ khóa hay thông tin truy cập dữ liệu. Nếu nó bị chiếm, kẻ tấn công vẫn chưa chạm được dữ liệu.

| Vai trò trong pattern | Trong BusBooking |
|---|---|
| Gatekeeper | Gateway ở vùng biên, cổng duy nhất publish ra ngoài |
| Trusted host | `busbooking-api` ở vùng ứng dụng |
| Tài nguyên được bảo vệ | PostgreSQL, Redis app, RabbitMQ, thông tin SMTP, khóa ký JWT, khóa HMAC OTP |

**Gatekeeper kiểm tra gì trước khi request tới backend:**

1. **Giao thức.** Chỉ nhận HTTPS; danh sách trắng theo phương thức và đường dẫn, từ chối mặc định giống `anyRequest().denyAll()` của backend; chặn URI và header quá dài.
2. **Kích thước và kiểu nội dung.** Body vượt hạn mức trả 413; route ghi không phải `application/json` trả 415.
3. **Token.** Route bảo vệ phải có đúng một header `Authorization: Bearer`. Gateway kiểm chữ ký, `iss`, `iat`, `exp` theo đúng luật của `JwtService.verify` (`security/JwtService.java:57-82`). Token sai bị trả 401 tại biên và không chiếm luồng xử lý nào của backend.
4. **Hình dạng dữ liệu.** Kiểm thô cho route quan trọng, ví dụ `tripId` là số nguyên dương, `quantity` trong khoảng cho phép. Muốn làm đầy đủ thì kiểm theo `docs/openapi.json` để luật không lệch khỏi hợp đồng API.
5. **Lạm dụng.** Rate limit theo IP và theo user, giới hạn số request đồng thời, danh sách IP chặn.
6. **Làm sạch header vào.** Xóa `X-Forwarded-*`, `Forwarded`, `X-Request-Id` do client gửi, rồi tự ghi giá trị tin cậy.
7. **Làm sạch phản hồi.** Xóa `Server`, thêm header bảo mật, bảo đảm lỗi của gateway không lộ thông tin nội bộ.
8. **Ghi nhận.** Mọi request bị từ chối được ghi log kèm lý do và request ID.

**Ba quyết định thiết kế kéo theo:**

1. **Đổi JWT sang chữ ký bất đối xứng (RS256).** Hiện `JwtService` chỉ chấp nhận HS256 với một khóa đối xứng. Nếu gateway giữ khóa đó để kiểm chữ ký thì nó cũng tự ký được token cho bất kỳ user nào, trái với nguyên tắc Gatekeeper. Với RS256, backend giữ khóa bí mật để ký, gateway chỉ giữ khóa công khai, hoặc lấy qua endpoint JWKS. Thư viện jjwt 0.12.6 đang dùng hỗ trợ sẵn. Token HS256 đã phát còn hạn tới 24 giờ, nên cần giai đoạn chấp nhận cả hai hoặc buộc đăng nhập lại.
2. **Tách Redis.** Gateway cần Redis cho bộ đếm rate limit. Nếu dùng chung với cache nghiệp vụ, gateway bị chiếm có thể đầu độc cache chuyến xe hoặc cache principal. Dùng một Redis edge riêng, hoặc tối thiểu một tài khoản ACL chỉ được chạm khóa rate limit.
3. **Ba vùng mạng.** Chỉ gateway có cổng publish. Gateway nối được tới backend, không nối được tới vùng dữ liệu. Chỉ backend và worker nối được tới PostgreSQL, Redis app và RabbitMQ.

Ngoài ra: container gateway chạy bằng user thường, hệ thống tệp chỉ đọc, không mang bí mật của backend; production chạy ít nhất hai instance để gateway không thành điểm chết duy nhất.

**Gatekeeper không làm gì.** Không phân quyền theo vai trò và không kiểm quyền sở hữu booking. Token chỉ chứa `sub`, `iss`, `iat`, `exp` (`security/JwtService.java:47-52`); backend nạp vai trò từ database ở mỗi request để thay đổi quyền có hiệu lực ngay. Nghiệp vụ và phân quyền ở lại trusted host.

### 7.4.5. Thay đổi bắt buộc ở backend

1. **Bỏ publish cổng.** Backend chỉ `expose` trong mạng nội bộ; PostgreSQL không publish. Cổng cho lập trình viên đặt trong `compose.override.yaml`.
2. **Lấy đúng IP client.** Đây là điểm dễ hỏng nhất. `AuthRateLimitFilter` dùng `request.getRemoteAddr()` và `server.forward-headers-strategy=none`. Đặt sau gateway mà không đổi gì thì mọi client mang IP của gateway, cả hệ thống chia nhau 10 lần đăng nhập mỗi phút. Cách sửa: đặt `server.forward-headers-strategy=native` và giới hạn danh sách proxy tin cậy của Tomcat (`server.tomcat.remoteip.internal-proxies`) đúng địa chỉ gateway. Phía gateway, một `GlobalFilter` ghi đè `X-Forwarded-For` bằng địa chỉ kết nối thật. Cần đọc hành vi `trusted-proxies` của phiên bản Spring Cloud Gateway đang dùng.
3. **CORS.** Chuyển về gateway và thêm `Idempotency-Key`, `X-Request-Id` vào danh sách header cho phép. Hiện chỉ có `Authorization` và `Content-Type` (`security/SecurityConfig.java:46`).
4. **Chống đi vòng.** Cô lập mạng là lớp chính. Lớp phụ: gateway gắn một header ký HMAC, backend từ chối request thiếu header; hoặc mTLS khi lên Kubernetes.
5. **Hợp đồng lỗi.** Gateway trả đúng dạng `ErrorResponse` hiện có (`timestamp`, `status`, `error`, `message`, `path`) với các mã `UNAUTHORIZED`, `RATE_LIMITED` kèm `Retry-After`, và các mã mới cho 413, 503, 504. Client không phải phân biệt lỗi đến từ tầng nào.

### 7.4.6. Gateway Aggregation (tùy chọn)

Hai màn hình cần nhiều lời gọi: màn hình tìm kiếm (địa điểm + chuyến xe) và chi tiết booking (booking + chuyến xe). Có thể thêm endpoint gộp tại gateway, gọi song song và trả một phản hồi. Chỉ nên làm khi đã có frontend thật; với client Postman hiện tại thì chưa đáng.

### 7.4.7. Rủi ro

| Rủi ro | Cách giảm |
|---|---|
| Gateway là điểm chết duy nhất | Chạy từ hai instance; healthcheck; trong bài demo một instance thì ghi rõ giới hạn |
| Thêm độ trễ mỗi hop | Đo riêng (kịch bản S0, mục 7.14); giữ keep-alive tới backend |
| Luật kiểm tra lặp ở hai nơi rồi lệch nhau | Gateway chỉ kiểm thô; luật chi tiết sinh từ OpenAPI |
| Lỗi cấu hình làm lộ route quản trị | Test tự động cho bảng định tuyến; từ chối mặc định |

## 7.5. Rate Limiting và Throttling phân tán

| Tầng | Đặt ở đâu | Khóa | Bảo vệ khỏi |
|---|---|---|---|
| L1 | Gateway + Redis edge | IP cho request ẩn danh, `sub` của JWT cho request đã đăng nhập | Quét, flood, lạm dụng nói chung |
| L2 | Backend + Redis app, qua một port `RateLimiter` trong `business/port` | Email (đăng nhập sai), user ID (tạo booking) | Dò mật khẩu từ nhiều IP, spam đặt vé |
| L3 | Gateway và backend | Toàn cục theo nhóm route | Quá tải: trả 503 kèm `Retry-After` thay vì xếp hàng vô hạn |

- **Thuật toán:** token bucket viết bằng Lua trên Redis, là cơ chế của `RequestRateLimiter`. Nó thay cửa sổ cố định hiện tại, vốn cho phép gấp đôi hạn mức ở ranh giới hai cửa sổ.
- **Khi Redis hỏng:** route đọc công khai cho qua để giữ tính sẵn sàng; đây cũng là hành vi mặc định của `RedisRateLimiter`. Route auth dựa vào limiter trong bộ nhớ của backend làm lưới cuối.
- **Sửa limiter hiện có trước khi giữ làm lưới cuối:** khi đầy thì loại khóa cũ nhất thay vì từ chối mọi khóa mới (E3); thay `HashMap` + `synchronized` bằng cấu trúc đồng thời có hết hạn.
- **Giữ nguyên** các giới hạn OTP ở database (5 lần sai, chờ 60 giây giữa hai lần gửi, `business/service/EmailVerificationService.java:16-18`). Chúng đã đúng với nhiều instance.

## 7.6. Đường đọc

### 7.6.1. Phân trang và bộ lọc mặc định

- Thêm `GET /api/v2/trips?originId&destinationId&departureDate&page&size`, trả `{items, page, size, hasNext}`. Mặc định chỉ lấy chuyến `SCHEDULED` chưa khởi hành; `size` tối đa 100. Trang sâu dùng keyset (`after=<departureTime,id>`) thay cho `OFFSET`.
- Giữ `GET /api/trips` dạng mảng để không phá client và script Locust cũ, nhưng đặt trần số phần tử và thêm header `Deprecation`.
- Làm tương tự cho `/api/users/me/bookings` và các danh sách `/api/admin/*`.

### 7.6.2. Index

`V16` đã chủ động hoãn bốn index tăng tốc. Nên thêm lại theo kết quả `EXPLAIN (ANALYZE, BUFFERS)` trên dữ liệu đại diện, đúng như gợi ý trong `README.md:113`.

```sql
-- V17: index phục vụ truy vấn (kiểm bằng EXPLAIN trước khi chốt)
CREATE INDEX idx_trips_route_departure ON trips (route_id, departure_time) WHERE status = 'SCHEDULED';
CREATE INDEX idx_trips_departure_id    ON trips (departure_time, id)       WHERE status = 'SCHEDULED';
CREATE INDEX idx_trips_vehicle_id      ON trips (vehicle_id);
CREATE INDEX idx_routes_destination_id ON routes (destination_id);
CREATE INDEX idx_bookings_user_booked  ON bookings (user_id, booked_at DESC, id DESC);
CREATE INDEX idx_bookings_trip_confirmed ON bookings (trip_id) INCLUDE (quantity) WHERE status = 'CONFIRMED';
```

Hai lưu ý. Index bộ phận chỉ được dùng khi điều kiện `status = 'SCHEDULED'` xuất hiện dưới dạng hằng trong câu SQL. Trên database đang có dữ liệu, dùng `CREATE INDEX CONCURRENTLY` và tắt transaction cho migration đó.

### 7.6.3. Truy vấn

- Thay `JOIN FETCH` thực thể + mapper bằng **projection** chỉ chọn khoảng 12 cột mà `TripResponse` cần. Không dựng thực thể, không cần persistence context.
- Thay mẫu `(:skip = true OR ...)` bằng truy vấn động, chỉ thêm điều kiện khi tham số có giá trị.
- Bật `pg_stat_statements` để biết truy vấn nào tốn nhất.

### 7.6.4. Cache-Aside với Redis

`TripResponse` trộn dữ liệu gần như tĩnh (tuyến, xe, nhà xe, giá) với `availableSeats` thay đổi liên tục. Vì vậy mỗi nhóm khóa có thời hạn riêng:

| Khóa | Nội dung | TTL | Vô hiệu hóa khi |
|---|---|---|---|
| `bb:v1:loc:{q}` | Danh sách địa điểm theo từ khóa | 30 phút | `LocationService.create/update` |
| `bb:v1:trip:{id}` | Một `TripResponse` | 30 giây | Tạo hoặc hủy booking của chuyến đó; `TripService.update/cancel` |
| `bb:v1:trips:{ver}:{origin}:{dest}:{date}:{page}:{size}` | Một trang kết quả tìm kiếm | 10 giây, lệch ngẫu nhiên 20% | Hết hạn tự nhiên; thay đổi danh mục thì tăng `bb:ver:catalog` |
| `bb:v1:principal:{userId}` | ID, email, vai trò, trạng thái | 60 giây | `RoleManagementService` đổi vai trò |
| `bb:v1:null:trip:{id}` | Dấu "không tồn tại" | 30 giây | — |

Nguyên tắc:

- **Số ghế trong cache chỉ để hiển thị.** Có thể trễ tối đa bằng TTL. Khi đặt vé, database luôn kiểm tra lại trong transaction, đúng như `README.md:115` đã yêu cầu.
- **Xóa cache sau khi commit**, qua `@TransactionalEventListener(AFTER_COMMIT)`. Xóa trước commit thì request đọc đồng thời có thể nạp lại giá trị cũ. Trường hợp đua còn sót được TTL ngắn chặn lại.
- **Phiên bản danh mục.** Đổi tên nhà xe hay địa điểm ảnh hưởng nhiều khóa tìm kiếm. Thay vì dò xóa, tăng `bb:ver:catalog`; khóa cũ tự hết hạn.
- **Chống dồn truy vấn.** TTL lệch ngẫu nhiên; `@Cacheable(sync = true)` để mỗi JVM chỉ nạp một lần cho mỗi khóa. Muốn mạnh hơn thì thêm lớp Caffeine 1–3 giây trước Redis.
- **Redis hỏng thì đi thẳng database.** Timeout lệnh khoảng 100 ms và có circuit breaker, để Redis chết không cộng timeout vào mọi request.
- **Cache DTO, không cache thực thể.** `TripResponse` là record nên serialize JSON thuận lợi. Tiền tố `v1` để lần triển khai đổi hình dạng DTO không đọc nhầm bản cũ.
- **Cache principal** bỏ được một truy vấn ở mỗi request đã đăng nhập (E4). Mọi thay đổi vai trò đi qua ứng dụng nên xóa chủ động được; TTL 60 giây là lưới an toàn.

### 7.6.5. HTTP caching và nén

- `Cache-Control: public, max-age=5` cho tìm chuyến và chi tiết chuyến; `max-age=300` cho địa điểm; kèm `ETag` để client nhận 304.
- Gzip tại gateway. Với danh sách chuyến dạng JSON lặp nhiều, đây là khoản lợi gần như miễn phí.
- Gateway có thể giữ bản sao phản hồi `GET` công khai trong vài giây. Tìm kiếm trùng lặp khi đó không chạm tới backend.

### 7.6.6. CQRS, Materialized View, read replica

- **CQRS ở mức mã nguồn (nên làm):** tách `TripQueryService` (projection + cache, không dùng thực thể) khỏi `TripCommandService` (khóa, quy tắc nghiệp vụ). Làm tương tự cho booking. Chi phí thấp và là tiền đề để mở rộng riêng phía đọc.
- **Materialized View (chỉ khi cần):** bảng phẳng `trip_search_view` cập nhật bằng sự kiện từ outbox. Với lượng dữ liệu hiện tại, phép join trên các bảng danh mục nhỏ đã rẻ; cache Redis cho lợi ích lớn hơn với công sức ít hơn.
- **Read replica (tùy chọn):** định tuyến `@Transactional(readOnly = true)` sang replica. Phải xử lý độ trễ sao chép: lịch sử booking ngay sau khi đặt nên đọc từ primary. Trên một máy Kaggle 4 CPU, replica không mang lại gì; chỉ nên trình diễn trên môi trường nhiều máy.

## 7.7. Đường ghi: đặt vé

### 7.7.1. Giữ ghế bằng một câu lệnh nguyên tử

Hiện tại: `SELECT ... FOR UPDATE`, năm lần nạp `LAZY` do mapper truy cập tuyến, điểm đi, điểm đến, xe và nhà xe, rồi `UPDATE`, rồi `INSERT`. Đề xuất:

```sql
UPDATE trips
   SET available_seats = available_seats - :qty
 WHERE id = :tripId
   AND status = 'SCHEDULED'
   AND available_seats >= :qty
   AND departure_time > :now          -- :now lấy từ Clock của ứng dụng
RETURNING price;
```

- Một dòng trả về: ghế đã giữ, dùng `price` để tạo booking. Không dòng nào: đọc lại trạng thái để phân biệt 404, 400 và 409 `INSUFFICIENT_SEATS`.
- Ở mức `READ COMMITTED`, các `UPDATE` trên cùng một hàng xếp hàng và đánh giá lại điều kiện, nên không bán vượt ghế. `CHECK (available_seats >= 0)` vẫn là lớp chặn cuối.
- `TripService.update/cancel` giữ nguyên `findByIdForUpdate`, nên thao tác quản trị vẫn tuần tự với đặt vé qua cùng khóa hàng.
- Thêm port `TripRepository.reserveSeats(tripId, qty)` cài bằng native query. Đường hủy vé làm tương tự với điều kiện không vượt sức chứa.
- Điều kiện `departure_time > :now` vá luôn lỗ hổng BR-09 (chuyến quá giờ vẫn đặt được). Đây là thay đổi nghiệp vụ, cần nhóm thống nhất. Truyền `:now` từ ứng dụng thay vì dùng `now()` của SQL để không dính vấn đề múi giờ T1.

Kỳ vọng: số câu SQL trong transaction giảm từ 8 xuống 2, thời gian giữ khóa hàng giảm tương ứng.

### 7.7.2. Idempotency-Key

```sql
-- V18
CREATE TABLE booking_idempotency (
    user_id      BIGINT      NOT NULL REFERENCES users(id),
    idem_key     VARCHAR(64) NOT NULL,
    request_hash CHAR(64)    NOT NULL,
    booking_id   BIGINT      REFERENCES bookings(id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idem_key)
);
```

Luồng trong **cùng một transaction** với booking:

1. `INSERT ... ON CONFLICT DO NOTHING`. Hai request trùng khóa chạy đồng thời thì request sau chờ request trước kết thúc ngay tại bước này, trước khi chạm vào ghế.
2. Chèn được: giữ ghế, tạo booking, ghi `booking_id`, commit, trả 201.
3. Không chèn được: nếu `request_hash` khác thì trả 422; nếu giống thì trả lại booking đã tạo.
4. Lỗi nghiệp vụ (ví dụ hết ghế) làm cả transaction rollback, kể cả dòng idempotency, nên gửi lại sẽ được xử lý lại từ đầu.

Dùng bảng PostgreSQL thay vì Redis vì bản ghi idempotency phải commit cùng booking. Worker dọn các dòng quá 24–48 giờ. Trong giai đoạn chuyển tiếp header là tùy chọn, để script Locust cũ vẫn chạy; với `/api/v2` thì bắt buộc và gateway kiểm định dạng.

### 7.7.3. Timeout và connection pool

- Đặt `lock_timeout` khoảng 2 giây và `statement_timeout` khoảng 3 giây. Khi một chuyến bị tranh chấp nặng, request thất bại nhanh kèm `Retry-After` thay vì chồng chất.
- HikariCP: `connection-timeout` 2–3 giây thay cho mặc định 30 giây. Chưa tăng kích thước pool khi chưa đo: PostgreSQL chạy chung 4 CPU, pool lớn hơn chỉ tăng tranh chấp.
- Tổng kết nối = pool × số instance + worker phải nhỏ hơn `max_connections`. Khi số instance tăng, đặt PgBouncer ở chế độ transaction.
- Virtual threads (`spring.threads.virtual.enabled=true`) là lựa chọn rẻ, nên thử A/B. Lợi ích rõ nhất khi có phụ thuộc chậm giữ luồng; với request ngắn thiên về CPU thì ít khác biệt.

### 7.7.4. Sửa nhỏ đi kèm

- `BookingRequest`: thêm `@Max` cho `quantity`, `@Size(max = 100)` cho tên, `@Pattern` cho số điện thoại.
- Dùng bean `Clock` thay cho `LocalDateTime.now()` (`business/service/BookingService.java:45`).

### 7.7.5. Giờ cao điểm: ba mức xử lý

| Mức | Cách làm | Đổi hợp đồng API | Khi nào dùng |
|---|---|---|---|
| 1 | Câu lệnh nguyên tử + `lock_timeout` + rate limit theo user + bulkhead cho đặt vé | Không | Luôn làm. Đủ cho phần lớn trường hợp |
| 2 | **Cổng chặn bằng Redis:** bộ đếm `seats:{tripId}` giảm bằng Lua trước khi vào database. Hết ghế thì trả 409 ngay, không tốn kết nối database | Không | Vài chuyến rất nóng, phần lớn request sẽ thất bại |
| 3 | **Queue-Based Load Leveling + Asynchronous Request-Reply:** nhận request, đưa vào hàng đợi, trả 202; worker xử lý tuần tự theo chuyến; client hỏi trạng thái | Có: 201 thành 202 kèm endpoint trạng thái | Cần san phẳng đỉnh tải và bảo vệ database bằng độ sâu hàng đợi |

Chi tiết mức 2: database vẫn là nguồn sự thật, vì câu `UPDATE` có điều kiện vẫn chạy. Nếu transaction thất bại thì cộng trả bộ đếm. Bộ đếm có thể lệch khi tiến trình chết giữa chừng; lệch theo hướng bán thiếu tạm thời, không bao giờ bán vượt. Một job đối soát định kỳ nạp lại từ database.

Chi tiết mức 3:

1. `POST /api/v2/bookings` kiểm tra đầu vào và idempotency, ghi `booking_requests` ở trạng thái `PENDING`, đưa thông điệp vào RabbitMQ, trả `202 Accepted` kèm `Location: /api/v2/bookings/requests/{id}` và `Retry-After`.
2. Thông điệp được chia theo `tripId` (consistent-hash exchange hoặc N hàng đợi). Mỗi chuyến chỉ có một consumer xử lý tại một thời điểm, nên không còn tranh chấp khóa hàng.
3. Worker chạy đúng transaction ở mục 7.7.1 rồi cập nhật `CONFIRMED` hoặc `REJECTED`.
4. Client gọi endpoint trạng thái cho tới khi có kết quả.
5. Hàng đợi sâu quá ngưỡng thì từ chối sớm bằng 503 hoặc 429.

Nên làm mức 3 dưới dạng endpoint `v2` có cờ bật tắt, để đo đối chứng đồng bộ với bất đồng bộ trên cùng kịch bản đỉnh tải.

### 7.7.6. Khi có thanh toán

Thanh toán nằm ngoài phạm vi Pha 1. Khi thêm, booking cần trạng thái `PENDING_PAYMENT` có hạn giữ ghế, một job nhả ghế quá hạn, và một Saga điều phối: giữ ghế, yêu cầu thanh toán, xác nhận hoặc bù trừ bằng cách nhả ghế.

## 7.8. Bất đồng bộ: Outbox, Pub/Sub, Competing Consumers

### 7.8.1. Vấn đề

`EmailVerificationService.register` commit tài khoản rồi gọi SMTP ngay trên luồng request. Ba hệ quả: đăng ký chậm theo SMTP; SMTP hỏng thì trả 503 dù tài khoản đã tạo; nếu tiến trình chết giữa commit và gửi thì không còn dấu vết nào cho biết cần gửi email.

### 7.8.2. Thiết kế

```mermaid
sequenceDiagram
    actor C as Client
    participant A as busbooking-api
    participant D as PostgreSQL
    participant W as busbooking-worker
    participant Q as RabbitMQ
    participant S as SMTP
    C->>A: POST /api/auth/register
    A->>D: Một transaction gồm INSERT users và INSERT outbox_events
    A-->>C: 201, không chờ SMTP
    loop Relay chạy mỗi vài trăm mili giây
        W->>D: SELECT outbox chưa gửi FOR UPDATE SKIP LOCKED
        W->>Q: publish, chờ publisher confirm
        W->>D: ghi published_at
    end
    Q->>W: hàng notification.email
    W->>D: sinh OTP, lưu HMAC digest
    W->>S: gửi email
    alt SMTP lỗi
        W->>Q: nack, vào hàng retry có backoff, quá N lần thì sang DLQ
    else Thành công
        W->>Q: ack
    end
```

```sql
-- V19
CREATE TABLE outbox_events (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id       UUID         NOT NULL UNIQUE,
    aggregate_type VARCHAR(50)  NOT NULL,
    aggregate_id   VARCHAR(64)  NOT NULL,
    event_type     VARCHAR(100) NOT NULL,
    payload        JSONB        NOT NULL,
    trace_context  VARCHAR(255),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ,
    attempts       INT          NOT NULL DEFAULT 0
);
CREATE INDEX idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;
```

- **Transactional Outbox.** Sự kiện được ghi cùng transaction với thay đổi nghiệp vụ, nên không còn tình trạng ghi được một nơi mà mất nơi kia.
- **OTP không rời worker.** Sự kiện `UserRegistered` chỉ mang `userId` và email. Worker tự sinh mã, lưu digest bằng `replace()` hiện có rồi gửi. Hàm này đã xử lý được trường hợp chưa có dòng challenge (`data/adapter/EmailVerificationRepositoryAdapter.java:96-98`), nên không phải đổi schema `email_verifications`. Mã OTP dạng rõ không bao giờ nằm trong outbox hay broker, giữ đúng nguyên tắc hiện tại (`application.properties:30`).
- **Competing Consumers.** Nhiều relay và nhiều consumer chạy song song an toàn nhờ `SKIP LOCKED` và cơ chế ack của RabbitMQ. Giao hàng ít nhất một lần, nên consumer phải idempotent, khử trùng theo `event_id`.
- **Thứ tự.** Nhiều relay dùng `SKIP LOCKED` không bảo toàn thứ tự sự kiện. Các consumer hiện có (gửi email, xóa cache, ghi kiểm toán) không phụ thuộc thứ tự; consumer nào cần thứ tự thì chỉ chạy một relay hoặc chia theo `aggregate_id`.
- **Pub/Sub.** Topic exchange `busbooking.events` với các hàng: `notification.email` (email OTP, xác nhận đặt vé), `cache.invalidation` (thay đổi chuyến, danh mục, booking), `audit.log` (mọi sự kiện). Mỗi hàng có DLQ riêng.
- **Sự kiện phát ra:** `UserRegistered`, `VerificationRequested`, `BookingConfirmed`, `BookingCancelled`, `TripChanged`, `TripCancelled`, `RoleChanged`.
- **Worker** là cùng một JAR chạy profile `worker`. Ngoài relay và email, nó nhận các job định kỳ: dọn idempotency, chuyển trạng thái chuyến đã khởi hành, đối soát bộ đếm ghế.

### 7.8.3. Lựa chọn broker

| Phương án | Ưu | Nhược |
|---|---|---|
| **RabbitMQ** (đề xuất) | Hàng đợi công việc đúng nghĩa: ack từng thông điệp, DLQ, định tuyến; cài bằng `apt` trên Kaggle | Thêm một thành phần phải vận hành |
| Redis Streams | Không thêm thành phần mới | Công cụ DLQ và retry yếu hơn |
| Chỉ PostgreSQL (outbox + worker `SKIP LOCKED`, không broker) | Ít thành phần nhất, vẫn trình diễn được Outbox và Competing Consumers | Không có Pub/Sub thật; database gánh thêm tải |
| Kafka | Lưu log, phát lại, thông lượng rất lớn | Thừa so với nhu cầu, nặng trên máy 4 CPU |

**Spring Modulith 2.x** (tương thích Boot 4) có sẵn sổ đăng ký sự kiện đóng vai trò outbox và cơ chế đẩy sự kiện ra broker. Nếu nhóm theo hướng mô-đun hóa ở mục 7.13, dùng nó sẽ bớt mã tự viết.

### 7.8.4. Thay đổi hợp đồng

- `POST /api/auth/register` luôn trả 201 và không còn trả 503 vì SMTP. Cần cập nhật `docs/04-api-design.md` và OpenAPI.
- `POST /api/auth/resend-verification` vẫn kiểm thời gian chờ ngay ở API (chỉ đọc) để giữ mã 429 hiện có; worker kiểm lại khi phát mã.
- Test đang nhận email đồng bộ qua Mailpit phải chuyển sang chờ có điều kiện.

## 7.9. Khả năng chịu lỗi

| Phụ thuộc | Timeout | Retry | Circuit breaker | Khi hỏng |
|---|---|---|---|---|
| PostgreSQL | Lấy kết nối 2–3 s; câu lệnh 3 s; khóa 2 s | Chỉ với deadlock và lỗi tuần tự hóa, tối đa 2 lần | Không, thất bại nhanh | Đường đọc trả bản cache nếu có |
| Redis app (cache) | 100 ms | Không | Có; mở thì bỏ qua cache 30 s | Đi thẳng database |
| Redis edge (rate limit) | 50 ms | Không | Có | Đọc công khai cho qua; auth dùng limiter trong bộ nhớ |
| SMTP | 5 s như hiện có | Tại worker, backoff tăng dần, quá N lần sang DLQ | Có | Thông điệp nằm trong hàng đợi; người dùng bấm gửi lại |
| RabbitMQ | Chờ publisher confirm | Relay thử lại | Không | Outbox tích lũy trong database |
| Backend (nhìn từ gateway) | Kết nối 1 s; phản hồi 3–5 s | Chỉ `GET`, sang instance khác | Theo route | Trả bản cache hoặc 503 theo JSON chuẩn |

- **Bulkhead cho BCrypt.** BCrypt độ mạnh 10 (`security/PasswordEncoderConfig.java`) tốn hàng chục mili giây CPU mỗi lần. Một đợt đăng nhập dồn dập có thể chiếm hết CPU của đặt vé và tìm kiếm. Giới hạn số phép băm đồng thời trên mỗi instance; vượt thì trả 429 hoặc 503.
- **Bulkhead cho database.** Chia ngân sách kết nối giữa đặt vé, đọc và quản trị, bằng pool riêng hoặc semaphore, để một nhóm bị nghẽn không kéo sập nhóm khác.
- **Công cụ.** Spring Framework 7 có sẵn `@Retryable` và `@ConcurrencyLimit`, đủ cho retry và bulkhead. Circuit breaker dùng Resilience4j qua Spring Cloud CircuitBreaker ở gateway, và dùng thư viện lõi ở backend. Chưa xác nhận được có starter Resilience4j riêng cho Boot 4, cần kiểm tra trên Maven Central.
- **Giữ kiến trúc lục giác.** Cài chịu lỗi dưới dạng decorator của outbound port, ví dụ `ResilientEmailVerificationSender` bọc `SmtpEmailVerificationSender`. Các bean này đang được nối tay trong `config/`, nên bọc thêm một lớp không ảnh hưởng tầng nghiệp vụ.
- **Health Endpoint Monitoring.** Liveness chỉ kiểm tiến trình. Readiness chỉ gồm phụ thuộc bắt buộc là database. Không đưa Redis cache vào readiness: Redis chết sẽ làm mọi instance bị rút khỏi cân bằng tải, biến sự cố suy giảm thành ngừng hẳn. Readiness có kiểm tra database và dùng chung pool với ứng dụng: lúc cao điểm, khi pool cạn, mọi instance có thể báo not-ready cùng lúc, nên health check của gateway cần ngưỡng thất bại dài hơn một đỉnh tải, hoặc dùng một health check riêng cho cổng.
- **Tắt êm.** `server.shutdown=graceful`; gateway ngừng định tuyến tới instance đang rút.

## 7.10. Mở rộng ngang và triển khai

### 7.10.1. Điều gì đang chặn việc chạy nhiều instance

| Trạng thái | Ở đâu | Xử lý |
|---|---|---|
| Bộ đếm rate limit | `AuthRequestRateLimiter` (bộ nhớ) | Chuyển sang Redis (mục 7.5) |
| Flyway chạy lúc khởi động | `application.properties:17` | An toàn nhờ khóa của Flyway, nhưng nên tách thành job chạy trước khi triển khai và viết migration theo kiểu mở rộng rồi thu hẹp |
| Bootstrap SUPER_ADMIN | `BootstrapSuperAdminService` | Đã có unique index chặn trùng (`V11`); chỉ bật ở dev và test |
| Job định kỳ (sẽ có) | Worker | `SKIP LOCKED` hoặc ShedLock |
| Session | Không có | Không cần làm gì |

### 7.10.2. Docker và Compose

- **Dockerfile:** cache dependency (copy `pom.xml`, tải dependency, rồi mới copy `src`); chạy bằng user thường; thêm `HEALTHCHECK`; đặt `-XX:MaxRAMPercentage`; dùng layered jar. Khởi động hiện mất 14,1 giây (`load-tests/results/busbooking_baseline/backend.log`); CDS có thể rút ngắn, giúp mở rộng và phục hồi nhanh hơn.
- **Compose:** ba mạng `edge`, `app`, `data`; bỏ `container_name` của backend (`compose.yaml:29`) để chạy được nhiều bản; healthcheck backend qua actuator; ghim phiên bản image thay cho `mailpit:latest`; giới hạn CPU và RAM từng service để kết quả đo lặp lại được. Tiện thể sửa hạn chế SMTP của profile `dev` đã ghi trong `docs/06-running-guide.md:64`.
- **Cờ tính năng** cho từng cải tiến (`app.cache.enabled`, `app.booking.mode=sync|async`, `app.outbox.enabled`), để đo riêng tác động của từng pattern.

### 7.10.3. CI/CD

Repository chưa có pipeline. Đề xuất GitHub Actions: build, unit test, integration test với PostgreSQL dạng service container (hiện test cần database dựng tay qua `TEST_DB_URL`), kiểm tra ranh giới kiến trúc (mục 7.13), quét dependency, build image, smoke test bằng Compose. Load test chạy theo lịch với ngưỡng chặn hồi quy.

### 7.10.4. Kubernetes (mở rộng)

Ba Deployment (gateway, api, worker), HPA theo CPU hoặc RPS, probe dùng endpoint ở mục 7.9, Secret tách theo thành phần. Chỉ đáng làm khi đề bài yêu cầu tự động co giãn.

## 7.11. Observability

- **Metrics.** Thêm `spring-boot-starter-actuator` và `micrometer-registry-prometheus`, phơi trên cổng quản trị riêng, không định tuyến qua gateway. Vì `anyRequest().denyAll()`, cần một `SecurityFilterChain` riêng cho endpoint actuator. Bảng theo dõi: tần suất, lỗi, phân vị độ trễ theo endpoint; JVM và GC; HikariCP (đang dùng, đang chờ, thời gian lấy kết nối); tỷ lệ trúng cache; số request bị rate limit; độ trễ outbox và độ sâu hàng đợi; số booking thành công và số bị từ chối vì hết ghế. Nhóm HikariCP trả lời trực tiếp câu hỏi "thời gian chờ khóa và connection pool" trong `README.md:114,116`.
- **Database.** `postgres_exporter` và `pg_stat_statements` để thấy truy vấn tốn nhất và thời gian chờ khóa.
- **Log.** JSON có cấu trúc (`logging.structured.format.console`), mang `requestId`, `traceId`, `userId`, route, mã trạng thái, độ trễ. Không ghi email, số điện thoại, token.
- **Trace.** OpenTelemetry qua gateway, backend, JDBC, Redis, RabbitMQ; ngữ cảnh trace đi qua cột `trace_context` của outbox. Khi chạy benchmark trên máy 4 CPU nên giảm tỷ lệ lấy mẫu hoặc tắt, vì chính việc quan sát cũng tốn CPU.
- **Profiling.** Bật JFR trong lượt đo để giải thích vì sao `POST` dùng 83% CPU ở 47 RPS trong khi `GET` chỉ 19% ở 48 RPS. Giả thuyết: đường `POST` chạy lần đầu trên JVM chưa nóng nên gánh cả chi phí JIT, cộng với 8 câu SQL mỗi request.
- **Cảnh báo.** Tỷ lệ lỗi; phân vị 95 vượt ngưỡng; có request chờ kết nối; sự kiện outbox cũ nhất quá 60 giây; DLQ có thông điệp.
- **SLO đề xuất** để có ngưỡng đạt hay không đạt khi đo: tìm chuyến p95 dưới 100 ms, đặt vé p95 dưới 300 ms, tỷ lệ lỗi dưới 0,1% (không tính 409 nghiệp vụ).

## 7.12. Bảo mật bổ sung

| Hạng mục | Hiện trạng | Đề xuất |
|---|---|---|
| Vòng đời token | Access token 24 giờ, không refresh, không đăng xuất | Access token 10–15 phút; refresh token ngẫu nhiên, lưu dạng băm, xoay vòng mỗi lần dùng, phát hiện dùng lại; endpoint đăng xuất |
| Khóa ký | HS256, một khóa dùng chung | RS256 kèm `kid` và JWKS; có quy trình xoay khóa |
| Bí mật | Biến môi trường từ `.env` | Docker secrets hoặc kho bí mật; mỗi thành phần chỉ nhận bí mật của mình |
| Quyền database | Ứng dụng kết nối bằng chính `POSTGRES_USER` của container, tức tài khoản superuser (`compose.yaml:9,39`) | Tách tài khoản migration (DDL) và tài khoản ứng dụng (DML); thêm tài khoản chỉ đọc cho replica |
| Dò mật khẩu | Chỉ giới hạn theo IP | Thêm giới hạn theo tài khoản (tầng L2, mục 7.5) |
| Chuỗi cung ứng | Chưa quét | Quét dependency và image trong CI; ghim phiên bản image |
| Kiểm toán | Không có | Ghi thao tác quản trị (đổi vai trò, hủy chuyến) qua consumer `audit.log` |

## 7.13. Mô-đun hóa và lộ trình tiến hóa

**Hiện trạng.** Package chia theo tầng kỹ thuật. Quy tắc phụ thuộc giữa các tầng đúng, nhưng giữa các nghiệp vụ thì chưa có ranh giới: `TripService` dùng `BookingRepository`, `BookingService` dùng `TripRepository`.

**Bước 1: chia lại theo ngữ cảnh nghiệp vụ.** Mỗi module giữ cấu trúc lục giác bên trong.

| Module | Nội dung | Giao tiếp ra ngoài |
|---|---|---|
| `identity` | Đăng ký, OTP, đăng nhập, hồ sơ, vai trò | Phát `UserRegistered`, `RoleChanged` |
| `catalog` | Địa điểm, nhà xe, phương tiện, tuyến đường | Phát `CatalogChanged` |
| `trip` | Chuyến xe và tồn ghế | Facade `TripInventory.reserve/release`; phát `TripChanged` |
| `booking` | Đặt và hủy vé, idempotency | Gọi `TripInventory`; phát `BookingConfirmed/Cancelled` |
| `notification` | Email | Chỉ nghe sự kiện |

Module khác không được chạm vào repository của nhau. `booking` gọi `TripInventory.reserve(...)` thay vì dùng `TripRepository`.

**Bước 2: cưỡng chế bằng test.** Spring Modulith (`ApplicationModules.verify()`) hoặc ArchUnit, chạy trong CI. Thêm luật ArchUnit cho quy tắc tầng hiện có, để điều đang đúng không bị phá về sau.

**Bước 3: Strangler Fig qua gateway.** Khi các module đã nói chuyện bằng facade và sự kiện, tách theo thứ tự rủi ro tăng dần. Gateway đổi đích định tuyến, client không thấy khác biệt.

1. `notification`: đã bất đồng bộ qua broker, tách gần như miễn phí.
2. `identity`: ranh giới rõ; tải CPU của BCrypt cần mở rộng riêng; đã có JWKS.
3. Phía đọc của `trip`: thành dịch vụ tìm kiếm dựa trên read model và cache.
4. `booking` và tồn ghế của `trip` **ở lại cùng nhau**: chúng cần nhất quán mạnh trong một transaction.

**Khuyến nghị thẳng.** Với một nhóm sinh viên, một database và bài đo trên một máy, tách microservices đầy đủ chỉ thêm giao dịch phân tán, triển khai phức tạp và khó gỡ lỗi, mà không cho lợi ích đo được. Đích của Pha 2 nên là modular monolith + gateway + worker. Microservices là lộ trình được ghi lại, kèm điều kiện kích hoạt: nhóm lớn hơn, cần mở rộng riêng từng phần, hoặc cần triển khai độc lập.

## 7.14. Kế hoạch đo để chứng minh cải tiến

### 7.14.1. Vì sao baseline hiện tại chưa đủ

- **Máy phát tải là giới hạn.** Số request tối đa mỗi giây = số user ÷ (thời gian nghỉ + độ trễ). Với `GET`: 20 ÷ (0,4 + 0,005) ≈ 49,4, đo được 48,0. Với `POST`: 20 ÷ (0,4 + 0,016) ≈ 48,1, đo được 47,2. Hệ thống chưa hề bị ép.
- **Dữ liệu quá nhỏ.** Lượt `GET` chạy trên 5 chuyến, phản hồi 2,4 KB. Phân trang, index và cache không có gì để thể hiện.
- **Một tài khoản, không tranh chấp.** Lượt `POST` trải đều 1.000 chuyến, mỗi chuyến đúng 4 lượt đặt.
- **Chưa tách khởi động nóng, mỗi mức đo một lần, chỉ đo tiến trình Java.**

Hệ quả: chạy lại đúng kịch bản cũ trên kiến trúc mới sẽ cho cùng RPS và độ trễ cao hơn vài mili giây vì thêm gateway. Cần chạy kịch bản cũ để giữ tính liên tục, nhưng không dùng nó để kết luận.

### 7.14.2. Kịch bản

| Mã | Kịch bản | Chứng minh điều gì |
|---|---|---|
| S0 | Hai script cũ, giữ nguyên tham số, chạy trên stack mới | Chi phí của hop gateway; không hồi quy chức năng |
| S1 | Đọc tới bão hòa: 50.000–100.000 chuyến, tìm theo tuyến và ngày với độ phổ biến lệch, tăng tải từng nấc tới khi p95 vượt SLO | Phân trang, index, cache: so năng lực tối đa trước và sau |
| S2 | Đặt vé tới bão hòa: nhiều tài khoản, nhiều chuyến | Câu lệnh nguyên tử: thông lượng, CPU mỗi booking, thời gian chờ khóa |
| S3 | Tranh ghế: 500 user giành 1–5 chuyến, mỗi chuyến 40 ghế | Không bán vượt; so đồng bộ, cổng Redis và hàng đợi |
| S4 | Hỗn hợp 90% đọc, 8% đặt vé, 2% auth, có đỉnh gấp 5 trong 60 giây | Rate limit, bulkhead, san tải |
| S5 | Gây lỗi: tắt SMTP, tắt Redis, giết một instance, làm chậm database | Outbox, cache fail-open, retry và health check, timeout |
| S6 | Lạm dụng: dò mật khẩu, bơm JWT sai | Gatekeeper: số request tới backend và CPU của backend gần như không đổi khi bị tấn công |
| S7 | Gửi trùng `POST` cùng `Idempotency-Key` | Đúng một booking |
| S8 | 1, 2, 3 instance backend | Mở rộng ngang (cần máy nhiều nhân, máy phát tải tách riêng) |

Với mỗi kịch bản, chạy mã Pha 1 trước để có số "trước", rồi bật từng cải tiến bằng cờ tính năng.

### 7.14.3. Phương pháp

- Khởi động nóng 60–120 giây, không tính vào kết quả. Mỗi cấu hình chạy 3–5 lần, báo trung vị và khoảng dao động.
- Ghi commit, hash của JAR, dataset và script. Baseline cũ thiếu những thứ này.
- Đo CPU của mọi tiến trình: Java, PostgreSQL, Redis, gateway và cả Locust. Locust mà chạm trần CPU thì chính nó là nút nghẽn; khi đó dùng `--processes` hoặc k6.
- Dùng mô hình tải mở (tốc độ đến cố định) cho bài tìm năng lực tối đa, để độ trễ không bị che bởi thời gian nghỉ.
- Báo cáo đường cong thông lượng theo độ trễ thay vì một điểm.
- Sau mọi lượt ghi, chạy lại truy vấn kiểm cân bằng ghế đã có trong notebook.

### 7.14.4. Kaggle

Notebook hiện có quyền root, có mạng, cài PostgreSQL bằng `apt-get`, tải JDK và Mailpit dạng tệp nhị phân, chạy JAR với `-Xms256m -Xmx1024m`. Nó không dùng Docker. Vì vậy Redis và RabbitMQ cài bằng `apt`, gateway là một JAR thứ hai. Cả stack chia nhau 4 CPU logic, nên mọi thành phần thêm vào đều lấy CPU của thành phần khác; kết quả S8 trên Kaggle sẽ không có ý nghĩa. Có thể dùng `taskset` ghim CPU cho từng tiến trình để giảm nhiễu. Bài mở rộng ngang nên chạy bằng Docker Compose trên máy nhiều nhân, và đo lại baseline Pha 1 trên chính máy đó.

## 7.15. Lộ trình

| Đợt | Nội dung | Phụ thuộc | Công sức | Chứng minh bằng |
|---|---|---|---|---|
| 0 | Actuator, Prometheus, Grafana, log có cấu trúc; dataset lớn; kịch bản S1–S3; đo lại Pha 1 tới bão hòa | — | Vừa | Có số "trước" đáng tin |
| 1 | Phân trang, bộ lọc mặc định, index, projection; câu lệnh giữ ghế nguyên tử; idempotency; timeout; sửa validation; Dockerfile và Compose | Đợt 0 | Vừa | S1, S2, S7 |
| 2 | **API Gateway + Gatekeeper**: định tuyến, TLS, kích thước, JWT RS256 kiểm ở biên, rate limit Redis, ba vùng mạng; sửa cách lấy IP ở backend | Đợt 0 | Lớn | S0, S6 |
| 3 | Cache-Aside trên Redis; nhiều instance sau gateway; tách job Flyway; tắt êm | Đợt 1, 2 | Vừa | S1, S5, S8 |
| 4 | Outbox, RabbitMQ, worker; email bất đồng bộ; circuit breaker, bulkhead; xóa cache theo sự kiện | Đợt 3 | Lớn | S5 |
| 5 | Chọn một hoặc hai: đặt vé qua hàng đợi, cổng chặn Redis, read model, Spring Modulith, refresh token, CI/CD, trace, Kubernetes | Đợt 4 | Lớn | S3, S4 |

Thứ tự này có chủ ý: đợt 0 và 1 không cần hạ tầng mới và nhiều khả năng cho mức cải thiện đo được lớn nhất. Đợt 2 là phần đề bài nêu tên; nó tăng bảo mật và khả năng vận hành chứ không tăng tốc. Nếu thời gian hạn chế, làm đợt 0, 1, 2 và phần cache của đợt 3.

## 7.16. Những việc không nên làm

- **Không coi số ghế trong cache là nguồn sự thật.** Quyết định bán vé luôn nằm ở database.
- **Không tách booking và tồn ghế thành hai dịch vụ.** Hai thứ này cần một transaction.
- **Không đưa phân quyền nghiệp vụ vào gateway.** Gateway kiểm thô, backend quyết định.
- **Không để gateway giữ thông tin truy cập database hay khóa ký JWT.**
- **Không đưa Redis cache vào readiness.**
- **Không tự động retry `POST` khi chưa có idempotency.**
- **Không thêm Kafka, Kubernetes và microservices chỉ để có tên trong báo cáo.** Mỗi thành phần phải gắn với một điểm yếu ở mục 7.2 và một kịch bản đo ở mục 7.14.
- **Không so sánh hai kiến trúc ở mức tải mà máy phát tải là giới hạn.**

## Phụ lục A. Khung Compose minh họa

```yaml
services:
  gateway:
    build: ./gateway
    ports: ["443:8443"]          # cổng duy nhất publish ra ngoài
    networks: [edge, app]
    read_only: true
    user: "10001"
    secrets: [jwt_public_key]    # không có bí mật nào của backend
  redis-edge:
    image: redis:7.4
    networks: [edge]
  backend:
    build: .
    deploy: { replicas: 2 }      # cần bỏ container_name
    expose: ["8085"]
    networks: [app, data]
    secrets: [jwt_private_key, otp_secret, db_password]
  worker:
    build: .
    environment: { SPRING_PROFILES_ACTIVE: worker }
    networks: [data]
  postgres:  { image: "postgres:16", networks: [data] }   # không publish cổng
  redis-app: { image: "redis:7.4",   networks: [data] }
  rabbitmq:  { image: "rabbitmq:4-management", networks: [data] }
  mailpit:   { image: "axllent/mailpit:v1.32.0", networks: [data] }
networks:
  edge: {}
  app:  { internal: true }
  data: { internal: true }
```

## Phụ lục B. Cấu hình route minh họa (Spring Cloud Gateway 5)

```yaml
spring:
  cloud:
    gateway:
      server:
        webflux:
          default-filters:
            - RemoveRequestHeader=Forwarded
            - DedupeResponseHeader=Access-Control-Allow-Origin Access-Control-Allow-Credentials
          routes:
            - id: catalog-read
              uri: lb://busbooking-api
              predicates:
                - Method=GET
                - Path=/api/trips,/api/trips/{id},/api/locations
              filters:
                - name: RequestRateLimiter
                  args:
                    key-resolver: "#{@clientIpKeyResolver}"
                    redis-rate-limiter.replenishRate: 20
                    redis-rate-limiter.burstCapacity: 40
                - name: Retry
                  args: { retries: 2, methods: GET, statuses: "BAD_GATEWAY,SERVICE_UNAVAILABLE" }
                - name: CircuitBreaker
                  args: { name: catalog, fallbackUri: "forward:/fallback/catalog" }
            - id: booking-create
              uri: lb://busbooking-api
              predicates:
                - Method=POST
                - Path=/api/bookings
              filters:
                - name: RequestSize
                  args: { maxSize: 4KB }
                - name: RequestRateLimiter
                  args:
                    key-resolver: "#{@userIdKeyResolver}"
                    redis-rate-limiter.replenishRate: 1
                    redis-rate-limiter.burstCapacity: 5
                # Bộ lọc tự viết: kiểm định dạng Idempotency-Key, trả 400 theo JSON chuẩn
```

Kiểm chữ ký JWT đặt ở Spring Security của gateway (resource server với khóa công khai), không nằm trong danh sách filter trên.

## Tài liệu tham khảo

- Danh mục cloud design patterns: <https://learn.microsoft.com/en-us/azure/architecture/patterns/>
- Thuộc tính cấu hình Spring Cloud Gateway: <https://docs.spring.io/spring-cloud-gateway/reference/configprops.html>
- Spring Modulith 2.0: <https://spring.io/blog/2025/11/21/spring-modulith-2-0-ga-1-4-5-and-1-3-11-released/>
- Trạng thái hỗ trợ Boot 4 của Resilience4j: <https://github.com/resilience4j/resilience4j/issues/2371>
