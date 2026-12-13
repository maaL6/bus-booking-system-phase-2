# 6. Hướng dẫn chạy


## 6.1. Các thành phần cần chạy

- **Spring Boot backend:** REST API, mặc định ở `http://localhost:8085` khi chạy local với cấu hình hiện dùng.
- **PostgreSQL:** lưu tài khoản, danh mục, chuyến xe và booking; **Flyway** thực thi/kiểm tra migration khi ứng dụng khởi động.
- **SMTP:** dùng để gửi mã xác thực email (OTP). Có thể dùng **Mailpit** để kiểm tra email trong môi trường phát triển.
- **Swagger/OpenAPI:** thử các endpoint; trong Pha 1 hệ thống có **32 REST API** theo phạm vi đã chốt.

## 6.2. Yêu cầu môi trường

| Công cụ | Yêu cầu / ghi chú |
|---|---|
| Git | Clone source từ GitHub |
| Docker Desktop + Docker Compose | Cách chạy ưu tiên trên Windows/macOS; bật Linux containers |
| Docker Engine + plugin Docker Compose v2 (Linux) | Trên Linux dùng Docker Engine kèm plugin Compose v2 (lệnh `docker compose`, không phải `docker-compose` v1); chỉ overlay `compose.tls.yaml` cần Compose **2.24.4 trở lên** |
| JDK 21 | Cần khi build/chạy backend trực tiếp trên Windows |
| Maven | **Không cần cài riêng** nếu dùng Maven Wrapper (`mvnw.cmd`) |
| PostgreSQL | Có thể chạy bằng Docker; không cần cài trên Windows nếu Compose đã cung cấp database |

Kiểm tra nhanh (PowerShell):

```powershell
java -version
.\mvnw.cmd -v
docker version
docker compose version
```

Trên Linux/macOS (bash):

```bash
java -version
./mvnw -v
docker version
docker compose version
```

## 6.3. Chuẩn bị cấu hình

1. Clone repository, mở PowerShell (Windows) hoặc terminal bash (Linux/macOS) ở thư mục `busbooking/`.
2. Kiểm tra `compose.yaml`, `.env.docker.example`, `.env.example` và `src/main/resources/application*.properties` trước khi chạy.
3. Repository có **hai** file mẫu biến môi trường, dùng cho hai cách chạy khác nhau:

   | File mẫu | Dùng cho |
   |---|---|
   | `.env.docker.example` | **Docker Compose** (mục 6.4): đủ các biến `compose.yaml` bắt buộc (`DB_PASSWORD`, `JWT_PRIVATE_KEY`, `JWT_PUBLIC_KEY`, `EMAIL_OTP_SECRET`, `REDIS_EDGE_PASSWORD`, `REDIS_APP_PASSWORD`, `RABBITMQ_PASSWORD`) |
   | `.env.example` | Chạy backend **bằng Maven/IDE** (mục 6.5): `DB_URL`, SMTP, test database...; **không** có `REDIS_EDGE_PASSWORD` |

   Với Compose, sao chép `.env.docker.example` thành `.env` rồi **tự điền các giá trị còn thiếu**, không đưa mật khẩu/secret thật lên GitHub:

   ```bash
   [ -f .env ] || cp .env.docker.example .env
   ```

   ```powershell
   if (-not (Test-Path .env)) { Copy-Item .env.docker.example .env }
   ```

   Đừng tạo `.env` từ `.env.example` để chạy Compose: thiếu `REDIS_EDGE_PASSWORD` nên `docker compose` dừng ngay với `REDIS_EDGE_PASSWORD_required` (tương tự với `REDIS_APP_PASSWORD` và `RABBITMQ_PASSWORD`). `.env` là cấu hình cá nhân và đã được `.gitignore` loại trừ.
4. Chuẩn bị khóa ký JWT và secret OTP **độc lập** với nhau. `JWT_PRIVATE_KEY` là Base64 một dòng của khóa bí mật RSA dạng PKCS#8 DER, **tối thiểu 2048 bit**; backend ký access token bằng **RS256** và tự suy ra khóa công khai từ khóa này. `EMAIL_OTP_SECRET` là chuỗi Base64 giải mã ra **ít nhất 32 byte** (ví dụ `openssl rand -base64 32`). Cách sinh khóa JWT (chạy ở thư mục **ngoài repository** để không lỡ commit file khóa; trên Windows chạy các lệnh này trong **Git Bash**, vì bản cài mặc định của Git for Windows không đưa `openssl` vào `PATH` của PowerShell):

   ```sh
   openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 | openssl pkcs8 -topk8 -nocrypt -outform DER -out jwt-private.der
   base64 < jwt-private.der | tr -d '\n'                                  # JWT_PRIVATE_KEY (chỉ backend)
   openssl pkey -inform DER -in jwt-private.der -pubout -outform DER | base64 | tr -d '\n'   # JWT_PUBLIC_KEY (chỉ gateway)
   ```

   Khóa bí mật chỉ cấp cho backend; thành phần chỉ cần kiểm chữ ký (gateway) nhận khóa công khai qua `JWT_PUBLIC_KEY`. Hai giá trị phải lấy từ **cùng một** `jwt-private.der`: nếu lệch cặp, cả hai service vẫn khởi động và đăng nhập vẫn thành công, nhưng mọi request tới endpoint cần đăng nhập nhận `401` ngay tại gateway. Bước `openssl pkcs8 -topk8` là bắt buộc: trên OpenSSL 3.x (Linux, Git Bash), `openssl genpkey -outform DER` ghi dạng PKCS#1 truyền thống chứ không phải PKCS#8. Khóa sai định dạng làm backend dừng khi khởi động với thông điệp chỉ nêu tên biến, không in giá trị khóa: `JWT_PRIVATE_KEY must be valid Base64`, `JWT_PRIVATE_KEY must be a PKCS#8 RSA private key` hoặc `JWT_PRIVATE_KEY requires an RSA key of at least 2048 bits`.

   > **Thay đổi phá vỡ tương thích:** biến secret JWT cũ (HS256, khóa đối xứng dùng chung) đã bị bỏ và không còn được đọc. Mọi token HS256 phát trước đây đều bị từ chối (`401`); người dùng phải đăng nhập lại để nhận token RS256. Đổi `JWT_PRIVATE_KEY` cũng làm mọi token đã phát mất hiệu lực.

   Với cấu hình đã được dùng trước đây, các biến quan trọng gồm:

   | Nhóm | Biến tiêu biểu |
   |---|---|
   | Database | `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`; timeout (ms): `DB_LOCK_TIMEOUT_MS` (mặc định `1500`, `lock_timeout`), `DB_STATEMENT_TIMEOUT_MS` (mặc định `2000`, `statement_timeout`), `DB_POOL_TIMEOUT_MS` (mặc định `1000`, thời gian chờ connection từ Hikari); retry deadlock khi đặt/hủy vé: `BOOKING_TRANSIENT_RETRY_MAX_ELAPSED_MS` (mặc định `2000`: không bắt đầu lần thử lại nào sau chừng đó mili giây kể từ lần thử đầu). Vượt các ngưỡng này API trả `503 SERVICE_BUSY`. Timeout phản hồi của gateway được tính theo các giá trị này: tăng chúng thì phải tăng timeout route ở gateway, nếu không client nhận `504` thay vì `503` ([`09-api-gateway.md`](09-api-gateway.md) mục 9.2). Flyway dùng cùng connection nên chịu các giá trị này: V1–V15 chạy với `lock_timeout`/`statement_timeout` mặc định của connection; V16, V17, V18 tự đặt `SET LOCAL lock_timeout = '5s'` (chờ khóa tối đa 5 giây), riêng V17 và V18 còn đặt `SET LOCAL statement_timeout = 0` (không giới hạn thời gian câu lệnh) |
   | JWT | `JWT_PRIVATE_KEY`, `JWT_EXPIRATION_MS`, `JWT_ISSUER`; API gateway: `JWT_PUBLIC_KEY` (chỉ gateway, nửa công khai của cùng cặp khóa) và cùng `JWT_ISSUER` |
   | OTP | `EMAIL_OTP_SECRET` |
   | SMTP | `SMTP_HOST`, `SMTP_PORT`, `SMTP_FROM`, `SMTP_AUTH`, `SMTP_STARTTLS`; profile `dev` cố định host `localhost`, dùng `SPRING_MAIL_HOST` để override host |
   | Docs / môi trường | `SPRING_PROFILES_ACTIVE`, `API_DOCS_ENABLED` |
   | Đặt vé | `BOOKING_TIME_ZONE` (mặc định `Asia/Ho_Chi_Minh`, phải khớp múi giờ của `departure_time` đã lưu), `BOOKING_CUTOFF_MINUTES` (mặc định `0`: bán đến giờ khởi hành) |
   | Sau API gateway | Chỉ đặt khi backend chạy sau gateway; chạy độc lập thì để trống. `CORS_ENABLED` (mặc định `true`; `false`: gateway xử lý CORS, backend không đăng ký `CorsFilter`), `FORWARD_HEADERS_STRATEGY` (mặc định `none`: bỏ qua `X-Forwarded-For`/`Forwarded`; `native`: Tomcat lấy địa chỉ client từ `X-Forwarded-For` khi kết nối tới từ proxy tin cậy), `TRUSTED_PROXY_REGEX` (regex khớp **chỉ** địa chỉ của gateway, ví dụ `172\.28\.10\.10`; mặc định rỗng: không tin proxy nào, kể cả khi đặt `native`) |
   | Rate limit ở gateway | `REDIS_EDGE_PASSWORD` (bắt buộc với Compose, ví dụ `openssl rand -hex 24`; mật khẩu của `redis-edge`), `GATEWAY_RATE_LIMIT_ENABLED` (mặc định `true`; `false`: gateway không giới hạn và không dùng Redis), `REDIS_EDGE_TIMEOUT_MS` (mặc định `50`; thời gian chờ Redis tối đa mỗi request, quá thì cho request đi qua); ngoài Compose thêm `REDIS_EDGE_HOST`, `REDIS_EDGE_PORT`. Chi tiết: [`09-api-gateway.md`](09-api-gateway.md) mục 9.6 |
   | Cache & Outbox / Worker | `REDIS_APP_PASSWORD` (bắt buộc với Compose; mật khẩu của `redis-app`), `APP_CACHE_ENABLED` (mặc định `true`; `false`: tắt cache-aside ở backend và rate limit auth của backend đếm trong bộ nhớ từng replica thay vì dùng chung trong `redis-app`), `RABBITMQ_USER` (mặc định `busbooking`), `RABBITMQ_PASSWORD` (bắt buộc với Compose), `AUTH_VERIFICATION_ASYNC_OUTBOX` (`true`: ghi `outbox_events` thay vì gọi SMTP trực tiếp trong request; Compose mặc định `true` vì có `worker`, còn chạy bằng Maven/IDE mặc định `false` vì không có relay/worker nào gửi email từ outbox), `BACKEND_REPLICAS` (mặc định `2`), `WORKER_REPLICAS` (mặc định `1`), `SHUTDOWN_PRESTOP_DELAY_MS` (Compose mặc định `4000`, chạy bằng Maven/IDE mặc định `0`; khi tắt, backend báo not-ready nhưng vẫn phục vụ thêm chừng đó mili giây để gateway kịp ngừng chuyển request tới, rồi mới graceful shutdown). Chi tiết: [`results/availability.md`](results/availability.md) |

   **Địa chỉ client sau gateway:** limiter auth và mọi chỗ dùng địa chỉ client luôn đọc địa chỉ kết nối do Tomcat cung cấp. Với `FORWARD_HEADERS_STRATEGY=native`, Tomcat chỉ thay địa chỉ này bằng giá trị trong `X-Forwarded-For` khi peer TCP khớp `TRUSTED_PROXY_REGEX`; request tới thẳng backend từ địa chỉ khác bị bỏ qua header này, nên client không tự chọn được khóa giới hạn. Khi header có nhiều giá trị, Tomcat lấy giá trị ngoài cùng bên phải không khớp regex, nên giá trị client tự chèn phía trước bị bỏ qua. Không đặt regex rộng (ví dụ cả dải mạng private): mọi máy trong dải đó sẽ được tin. Với `native`, Tomcat cũng áp dụng `X-Forwarded-Proto`, `X-Forwarded-Host`, `X-Forwarded-Port` từ peer tin cậy: scheme, host, cổng và `isSecure()` đi theo gateway, nên khi gateway báo `https` thì Spring Security bắt đầu gửi `Strict-Transport-Security` trong phản hồi của backend. Hiện không có chỗ nào trong backend ra quyết định dựa trên scheme hoặc host.

   **Timeout database và Compose:** Compose chuyển ba biến `DB_LOCK_TIMEOUT_MS`, `DB_STATEMENT_TIMEOUT_MS`, `DB_POOL_TIMEOUT_MS` vào backend (mặc định `1500`/`2000`/`1000`), nên đặt chúng trong `.env` là có hiệu lực. Các timeout này được gửi tới PostgreSQL qua tham số `options` lúc khởi tạo kết nối của pgJDBC; bộ gom connection như PgBouncer ở chế độ transaction từ chối hoặc bỏ qua tham số này. Khi đi qua pooler, đặt timeout theo role hoặc database (`ALTER ROLE ... SET lock_timeout = '1500ms'`, tương tự `statement_timeout`).

   **Chú ý:** `.env.example` hiện ghi DB ở `5433/busbooking`, khác PostgreSQL của Compose (`busbooking_dev_fresh`, chỉ mở ra máy ở cổng `5435` khi chạy kèm `compose.dev.yaml`, mục 6.4); dùng đúng URL của môi trường thực tế. Spring Boot chạy **trực tiếp bằng Maven không tự đọc `.env`**; Compose chỉ chuyển các biến đã khai báo trong `environment` vào backend, không tự chuyển mọi biến trong `.env`.

> **Dữ liệu tạo trước bản sửa múi giờ:** trước đây cấu hình `hibernate.jdbc.time_zone=UTC` làm backend chạy ở múi giờ `Asia/Ho_Chi_Minh` (như Compose) lưu giờ chuyến/booking lệch −7 giờ so với giờ Việt Nam. Database dev tạo bằng API trước bản sửa nên được tạo lại: `docker compose down -v` rồi khởi động lại.

## 6.4. Cách 1: Chạy bằng Docker Compose (khuyến nghị)

**Bước 1.** Kiểm tra Compose hợp lệ và xem tên service thực tế: `compose.yaml` có `edge-lb` (load balancer TCP), `gateway` và `gateway-2`, `redis-edge`, `redis-app`, `backend` và `backend-read` (hai nhóm backend, mỗi nhóm mặc định `2` replicas; đổi bằng `BACKEND_REPLICAS`, `BACKEND_READ_REPLICAS`), `postgres`, `rabbitmq`, `worker` và `mailpit`. **Chỉ `edge-lb` publish cổng** (`8080:8080`); hai gateway, `redis-edge`, `redis-app`, hai nhóm backend, PostgreSQL, RabbitMQ, `worker` và Mailpit nằm trên mạng nội bộ và không truy cập được từ máy host (chi tiết mạng: [`09-api-gateway.md`](09-api-gateway.md), mục 9.10 và 9.14). Backend sau gateway chạy với `CORS_ENABLED=false`, `FORWARD_HEADERS_STRATEGY=native`, `TRUSTED_PROXY_REGEX=172\.28\.10\.1[01]` (hai địa chỉ cố định của hai gateway); CORS cho trình duyệt cấu hình ở gateway bằng `CORS_ALLOWED_ORIGINS` trong `.env` (Compose tự đọc `.env` ở thư mục gốc repository; các lệnh trong mục này không dùng `--env-file`). Compose cần `JWT_PRIVATE_KEY` (chỉ cấp cho backend và `worker`) và `JWT_PUBLIC_KEY` (chỉ cấp cho gateway, sinh từ cùng khóa theo mục 6.3); thiếu một trong hai thì `docker compose` dừng ngay với thông báo `..._required`. Compose cũng cần `REDIS_EDGE_PASSWORD` (cho `redis-edge`), `REDIS_APP_PASSWORD` (cho `redis-app`, cache đọc & principal JWT, chỉ trên mạng `data`), `RABBITMQ_PASSWORD` (cho `rabbitmq`, hàng đợi email xác minh), `DB_PASSWORD` (mật khẩu PostgreSQL của Compose) và `EMAIL_OTP_SECRET` (mục 6.3); sinh các mật khẩu ngẫu nhiên bằng `openssl rand -hex 24`. Danh sách biến Compose cần có nằm trong `.env.docker.example`; `.env` phải được tạo từ file này (mục 6.3, bước 3), không phải từ `.env.example`.

Các lệnh `docker compose` và `docker` trong mục này giống hệt nhau trên PowerShell và bash.

**Chạy không cần Redis:** đặt `GATEWAY_RATE_LIMIT_ENABLED=false` (trong `.env` với Compose, hoặc trong môi trường khi chạy gateway từ mã nguồn hay bằng `docker run`). Gateway khi đó không giới hạn tần suất và không mở kết nối Redis nào; limiter của backend vẫn giữ 4 endpoint auth (bộ đếm dùng chung trong `redis-app`, hoặc trong bộ nhớ từng replica khi `APP_CACHE_ENABLED=false` hay `redis-app` lỗi). Compose vẫn khởi động `redis-edge`, gateway vẫn chờ nó `healthy` (`depends_on` của `compose.yaml` không đổi theo biến này) và vẫn cần `REDIS_EDGE_PASSWORD`; `compose.yaml` như hiện tại không hỗ trợ chạy thiếu service `redis-edge` (xem [`09-api-gateway.md`](09-api-gateway.md) mục 9.6).

```powershell
docker compose config --quiet
docker compose config --services
```

Nếu repository chưa có `compose.yaml` hoặc lệnh kiểm tra báo lỗi, **không tiếp tục với lệnh khởi chạy**; kiểm tra lại bản bàn giao và cấu hình cần thiết.

**Bước 2.** Build và khởi động các service được định nghĩa trong Compose. Backend bật profile `dev`, vốn cố định `spring.mail.host=localhost`; `compose.yaml` đặt thêm `SPRING_MAIL_HOST=mailpit` cho backend (biến môi trường ghi đè giá trị của profile), nên email OTP được gửi tới Mailpit trong mạng `data`. Luồng đăng ký → OTP → xác minh → đăng nhập → gọi endpoint cần token qua gateway được `scripts/smoke/compose-smoke.sh` kiểm (xem cuối mục này). Khởi động:

```powershell
docker compose up -d --build
docker compose ps
```

**Truy cập trực tiếp cho phát triển local (`compose.dev.yaml`).** Khi cần mở PostgreSQL, Mailpit UI hoặc gọi thẳng backend từ máy, chạy kèm file overlay `compose.dev.yaml`. File này **không** được Compose tự nạp; phải chỉ định cả hai file bằng `-f` trong **mọi** lệnh của phiên đó:

```powershell
docker compose -f compose.yaml -f compose.dev.yaml up -d --build
docker compose -f compose.yaml -f compose.dev.yaml ps
```

Overlay thêm mạng bridge thường `devaccess` cho `postgres`, `mailpit`, `backend` và publish lại PostgreSQL `127.0.0.1:5435`, Mailpit UI `127.0.0.1:8026`, backend `127.0.0.1:8086` (chỉ trên giao diện loopback, máy khác trong mạng không truy cập được). **Dùng overlay là bỏ sự cô lập mạng:** request tới thẳng `8086` đi vòng qua gateway (không kiểm CORS, không danh sách trắng route), database và Mailpit mở ra máy host (loopback). Chỉ dùng cho phát triển local, không dùng ở môi trường dùng chung hoặc triển khai.

**Chạy gateway qua HTTPS cục bộ (`compose.tls.yaml`).** Overlay tùy chọn, cũng **không** được Compose tự nạp; phải chỉ định `-f compose.yaml -f compose.tls.yaml` trong **mọi** lệnh của phiên đó (kể cả `ps`, `logs`, `down`). Các biến dùng chung quy ước `.env` ở thư mục gốc như các biến khác (xem `.env.docker.example`):

```bash
read -rs GATEWAY_TLS_KEYSTORE_PASSWORD; export GATEWAY_TLS_KEYSTORE_PASSWORD   # bắt buộc, ít nhất 6 ký tự; mọi lệnh dưới, kể cả down, cần biến này trong shell hoặc trong .env
scripts/ops/generate-dev-cert.sh --container-readable                              # ghi .certs/gateway.p12; .certs/ đã nằm trong .gitignore
docker compose -f compose.yaml -f compose.tls.yaml up -d --build
curl -k https://localhost:8443/api/trips                                       # -k vì chứng chỉ tự ký
docker compose -f compose.yaml -f compose.tls.yaml down                        # dùng đúng hai file đó
```

Yêu cầu Docker Compose **2.24.4 trở lên** (overlay dùng thẻ `!override` để thay danh sách `ports`; bản đã kiểm chứng 5.7.0); bản cũ hơn từ chối file. Compose nội suy `GATEWAY_TLS_KEYSTORE_PASSWORD` ở mọi lệnh con, nên cả `ps`, `logs`, `down` cũng cần biến này (trong shell hoặc `.env`). Mật khẩu được truyền cho container qua biến môi trường của Compose nên xem được bằng `docker inspect`; chấp nhận được với overlay chỉ dành cho dev này.

Ở chế độ này hai gateway chạy profile `tls` và `edge-lb` publish `8443:8443` **thay cho** `8080:8080` (nó chuyển nguyên kết nối TLS, gateway vẫn là nơi kết thúc TLS): `curl http://localhost:8080/...` không kết nối được. `--container-readable` cần vì container gateway chạy UID `10001` và chỉ đọc file keystore được mount (trên Linux, keystore `0600` của người dùng host làm gateway thoát với `AccessDeniedException: /etc/gateway/tls/gateway.p12`); keystore chỉ dùng cho dev. Overlay đặt `GATEWAY_HSTS_MAX_AGE_SECONDS=0` (không gửi HSTS) vì trình duyệt sẽ ghi nhớ HSTS theo tên máy `localhost` và ép HTTPS cho mọi cổng localhost khác; chỉ đặt giá trị dương cho tên miền thật. Có thể dùng thêm `compose.dev.yaml` làm file `-f` thứ ba. Chi tiết và cách xử lý lỗi khởi động: [`09-api-gateway.md`](09-api-gateway.md), mục 9.12.

**Bước 3.** Xem log khởi động để kiểm tra kết nối database và Flyway:

```powershell
docker compose logs --tail=100
docker compose logs -f
```

Thoát chế độ xem log bằng `Ctrl+C` (không dừng container).

**Bước 4.** Gọi API qua gateway tại `http://localhost:8080/api` (ví dụ `curl http://localhost:8080/api/trips`); khi chạy kèm `compose.tls.yaml` thì URL là `https://localhost:8443/api` (ví dụ `curl -k https://localhost:8443/api/trips`) và cổng `8080` không mở. Swagger UI và Mailpit UI không mở trong cấu hình mặc định: gateway không định tuyến tài liệu API (route `docs` tắt) và Mailpit không publish cổng. Khi chạy kèm `compose.dev.yaml`: Swagger tại `http://localhost:8086/swagger-ui/index.html`, Mailpit UI tại `http://localhost:8026`. Đối chiếu **cổng host trong `docker compose ps`** nếu môi trường đã đổi cổng. Không có Mailpit UI thì đọc mã OTP qua API của Mailpit từ bên trong container: `docker compose exec mailpit wget -qO- "http://localhost:8025/api/v1/search?query=to:<email>"` để lấy `ID`, rồi `docker compose exec mailpit wget -qO- http://localhost:8025/api/v1/message/<ID>` (mã nằm trong trường `Text`).

**Bước 5.** Kiểm tra sức khỏe ứng dụng. Ba endpoint công khai (không cần token, không hiện chi tiết thành phần); mọi đường dẫn `/actuator/**` khác bị từ chối:

| Endpoint | Ý nghĩa |
|---|---|
| `GET /actuator/health` | Trạng thái tổng hợp. |
| `GET /actuator/health/liveness` | Tiến trình còn sống; không phụ thuộc database. |
| `GET /actuator/health/readiness` | Sẵn sàng nhận request: gồm `readinessState` và kết nối database (`db`). Database lỗi hoặc cạn connection thì trả `503 {"status":"DOWN"}`. SMTP không nằm trong health, nên mail lỗi không làm ứng dụng bị loại khỏi vòng phục vụ. |

Actuator của backend không đi qua gateway (`http://localhost:8080/actuator/health`, hoặc `https://localhost:8443/actuator/health` khi chạy kèm `compose.tls.yaml`, trả `404`); trạng thái health xem qua Docker, hoặc gọi thẳng cổng `8086` khi chạy kèm `compose.dev.yaml`:

```powershell
docker compose ps
docker compose exec backend curl -fsS http://localhost:8085/actuator/health/readiness
curl http://localhost:8086/actuator/health/readiness   # chỉ khi chạy kèm compose.dev.yaml (1 replica)
```

Gateway có `HEALTHCHECK` riêng (cổng quản trị `8081` trong container, không publish) và chỉ khởi động sau khi backend và `redis-edge` `healthy`: lúc khởi động gateway chờ Redis, nên `redis-edge` không lên được thì API cũng không lên. Health của gateway không phụ thuộc Redis: `redis-edge` dừng thì gateway vẫn `healthy` và cho request đi qua không giới hạn.

Image backend chạy bằng user không phải root (UID `10001`) và có `HEALTHCHECK` gọi readiness mỗi 10 giây (chờ khởi động 40 giây); `docker compose ps` hiển thị `healthy` khi readiness `UP`. Khi database lỗi hoặc cạn pool connection, probe của Docker (timeout 3 giây) thường hết giờ chờ chứ không kịp nhận `503`; kết quả vẫn như nhau: container chuyển `unhealthy` sau 5 lần thất bại liên tiếp.

Readiness gồm kiểm tra database và dùng chung pool với ứng dụng: lúc cao điểm, khi pool cạn, mọi instance có thể báo not-ready cùng lúc. Thành phần dùng readiness ở đợt 2 (health check của gateway) cần ngưỡng thất bại dài hơn một đỉnh tải, hoặc một health check riêng.

> **Migration V17 trên database đang chạy:** V17 dùng `CREATE INDEX` thường, chặn ghi vào `trips` và `bookings` trong lúc xây index (khoảng 0.5 giây trên bộ ~276k chuyến). Áp dụng vào lúc ít tải khi database đang phục vụ.

**Dừng hệ thống** (không xóa database volume):

```powershell
docker compose down
```

Nếu đã khởi động kèm `compose.dev.yaml`, dừng bằng cùng hai file (`docker compose -f compose.yaml -f compose.dev.yaml down`) để mạng `devaccess` cũng được gỡ.

**Smoke test & kiểm thử chịu lỗi toàn hệ thống:** `scripts/smoke/compose-smoke.sh` (bash, cần `openssl`, `curl`, Docker Compose v2 và cổng `8080` trống) dựng stack trong project Compose riêng `busbooking-smoke` với secret sinh ngẫu nhiên, kiểm cô lập mạng, địa chỉ client qua gateway và hành trình có xác thực (đăng ký, OTP từ Mailpit, đăng nhập, token hợp lệ `200`, token sửa chữ ký và thiếu token `401` ngay tại gateway), rate limit ở gateway (`429 RATE_LIMITED` trên `/api/trips`, fail-open khi dừng `redis-edge`, `redis-edge` cô lập khỏi backend), rồi luôn gỡ project đó (`down -v`). Để kiểm tra các kịch bản chịu lỗi (failover 2 replica backend, mất `redis-edge`/`redis-app`, mất `mailpit` với outbox/worker, khóa dòng DB `503`), chạy thêm `scripts/smoke/compose-availability.sh`. Không chạy song song với stack Compose mặc định vì trùng `container_name` và subnet; trên Windows chạy trong Git Bash hoặc WSL.

> **Không dùng `docker compose down -v`** khi muốn giữ dữ liệu. Compose hiện có backend service; khi dùng cách 2 để chạy Java local, dừng backend Compose nếu đang chạy (`docker compose stop backend`), chỉ khởi động `postgres` **kèm `compose.dev.yaml`** (PostgreSQL chỉ mở cổng `5435` ra máy khi có overlay) và dùng SMTP truy cập được từ host theo mục 6.5.

## 6.5. Cách 2: Chạy Spring Boot trực tiếp trên Windows

Dùng cách này khi cần debug backend bằng VS Code/IntelliJ hoặc khi Compose chỉ chạy các dịch vụ phụ trợ.

**Bước 1.** Khởi động PostgreSQL (có thể dùng `docker compose -f compose.yaml -f compose.dev.yaml up -d postgres`; không có `compose.dev.yaml` thì PostgreSQL của Compose không publish cổng ra máy) và SMTP thử nghiệm trước; kiểm tra host/port đang publish:

```powershell
docker ps
```

Mailpit trong Compose không publish SMTP 1025 ra host, nên backend local không dùng được cổng đó của service này. Có thể chạy **một container Mailpit riêng** cho backend local, miễn là cổng 1025/8025 chưa bị chiếm:

```powershell
docker run -d --name busbooking-auth-mailpit `
  -p 127.0.0.1:1025:1025 `
  -p 127.0.0.1:8025:8025 `
  axllent/mailpit:v1.27.8
```

Mailpit UI: `http://localhost:8025`. Nếu container đã tồn tại, dùng `docker start busbooking-auth-mailpit` thay vì `docker run` lần nữa.

**Bước 2.** Khai báo biến môi trường cho tiến trình PowerShell. Ví dụ dưới dùng PostgreSQL của Compose tại `5435/busbooking_dev_fresh` (khởi động kèm `compose.dev.yaml` như bước 1); nếu tự tạo database khác, thay cả cổng và tên DB theo môi trường thực tế. Cung cấp mật khẩu/secret **của môi trường phát triển**, không đưa chúng vào source code:

```powershell
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:DB_URL = "jdbc:postgresql://localhost:5435/busbooking_dev_fresh"
$env:DB_USERNAME = "busbooking_user"
$env:DB_PASSWORD = Read-Host "Mật khẩu PostgreSQL dev"

# Khóa ký JWT (RSA 2048, PKCS#8 DER) và secret OTP độc lập dùng trong phiên demo.
# Giữ giá trị ổn định nếu muốn JWT/OTP còn hiệu lực sau restart. File khóa nằm ngoài repository.
$jwtKeyFile = Join-Path $HOME "busbooking-jwt-private.der"
# openssl.exe của Git for Windows (bản cài mặc định không đưa thư mục này vào PATH).
$openssl = "C:\Program Files\Git\usr\bin\openssl.exe"
if (-not (Test-Path $jwtKeyFile)) {
  # genpkey ghi PEM tạm, pkcs8 chuyển sang PKCS#8 DER (genpkey -outform DER của OpenSSL 3 ghi PKCS#1).
  $jwtPemFile = "$jwtKeyFile.pem"
  & $openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out $jwtPemFile
  & $openssl pkcs8 -topk8 -nocrypt -in $jwtPemFile -outform DER -out $jwtKeyFile
  Remove-Item $jwtPemFile
}
$env:JWT_PRIVATE_KEY = [Convert]::ToBase64String([IO.File]::ReadAllBytes($jwtKeyFile))
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
$otpBytes = New-Object byte[] 32
$rng.GetBytes($otpBytes)
$env:EMAIL_OTP_SECRET = [Convert]::ToBase64String($otpBytes)
$rng.Dispose()
$env:JWT_ISSUER = "busbooking"
$env:JWT_EXPIRATION_MS = "86400000"

$env:SPRING_MAIL_HOST = "127.0.0.1" # Override host cố định của profile dev
$env:SMTP_PORT = "1025"
$env:SMTP_AUTH = "false"
$env:SMTP_STARTTLS = "false"
$env:SMTP_FROM = "noreply@example.com"
$env:API_DOCS_ENABLED = "true"
$env:BOOTSTRAP_SUPER_ADMIN_ENABLED = "false"
```

**Bước 3.** Build và chạy. Với DB mới chưa có quản trị viên, trước khi chạy hãy đặt `$env:BOOTSTRAP_SUPER_ADMIN_ENABLED = "true"` thay giá trị `false` ở trên và khai báo `BOOTSTRAP_SUPER_ADMIN_EMAIL`, `BOOTSTRAP_SUPER_ADMIN_PASSWORD`, `BOOTSTRAP_SUPER_ADMIN_FULL_NAME`, `BOOTSTRAP_SUPER_ADMIN_PHONE` trong cùng phiên PowerShell. Bootstrap chỉ cho profile `dev`/`test`, tạo tài khoản mới chưa xác minh, không nâng quyền/reset tài khoản cũ hoặc thay SUPER_ADMIN khác. Xác minh OTP qua Mailpit trước khi login; sau khởi tạo đặt lại flag `false`. Compose hiện cố định flag `false` và chưa chuyển bốn biến tài khoản, nên quy trình này áp dụng cho backend local:

```powershell
.\mvnw.cmd -DskipTests clean package
.\mvnw.cmd spring-boot:run
```

Ứng dụng sử dụng cấu hình `dev` trong phiên PowerShell trên. Khi chạy bằng IDE, cần khai báo **cùng các biến môi trường** trong Run Configuration. Nếu PostgreSQL/SMTP chạy **trong container** và backend cũng chạy **trong container**, không dùng `localhost` để kết nối container khác; thay bằng hostname/service tương ứng của Docker network.

## 6.6. Kiểm tra sau khi khởi chạy

Backend local nghe cổng 8085. Trong Compose, API chỉ đi qua gateway ở cổng 8080; các cổng 8086 (backend trực tiếp) và 8026 (Mailpit) chỉ có khi chạy kèm `compose.dev.yaml`. Khi tài liệu API được bật:

| Thành phần | URL |
|---|---|
| Swagger UI | http://localhost:8085/swagger-ui/index.html (local); http://localhost:8086/swagger-ui/index.html (Compose + `compose.dev.yaml`) |
| OpenAPI JSON | http://localhost:8085/v3/api-docs (local); http://localhost:8086/v3/api-docs (Compose + `compose.dev.yaml`) |
| Base API | http://localhost:8085/api (local); http://localhost:8080/api (Compose, qua gateway); https://localhost:8443/api khi chạy kèm `compose.tls.yaml` (`curl -k`) |
| Mailpit (nếu có) | http://localhost:8025 (container riêng cho local); http://localhost:8026 (Compose + `compose.dev.yaml`) |

Kiểm tra HTTP và xuất đặc tả API từ **ứng dụng đang chạy**:

```powershell
Invoke-WebRequest http://localhost:8085/v3/api-docs `
  -OutFile docs/openapi.json
```

Swagger có thể bị tắt ngoài profile `dev`/`test` nếu chưa bật `API_DOCS_ENABLED`; **404 từ Swagger không đồng nghĩa backend bị lỗi**.

**Luồng kiểm tra chức năng tối thiểu:**

1. `POST /api/auth/register` — đăng ký một email thử nghiệm; chưa nhận JWT.
2. Mở Mailpit hoặc hộp thư đã cấu hình để lấy OTP; gọi `POST /api/auth/verify-email`.
3. `POST /api/auth/login` — nhận JWT, dùng Swagger **Authorize** với Bearer token.
4. `GET /api/auth/me`, `GET /api/locations`, `GET /api/trips` — kiểm tra xác thực và dữ liệu công khai.
5. `POST /api/bookings` — tạo booking cho chuyến còn ghế; kiểm tra xem/hủy booking theo quyền.
6. Dùng tài khoản có quyền phù hợp để thử API quản trị; `USER` không được truy cập endpoint chỉ dành cho `ADMIN`/`SUPER_ADMIN`.

Chi tiết request/response, quyền và 32 endpoint: [`04-api-design.md`](04-api-design.md). `docs/openapi.json` hiện còn lỗi response/validation và chứa `/error` nội bộ; chỉ xuất lại JSON không bảo đảm các lỗi đặc tả đã được sửa.

## 6.7. Kiểm thử và benchmark

```powershell
# Chạy các bài kiểm thử Maven; cần môi trường test và database test độc lập
.\mvnw.cmd test

# Build JAR để đóng gói/bàn giao
.\mvnw.cmd -DskipTests clean package
```

**Không trỏ integration test vào database development có dữ liệu cần giữ.** Kiểm tra `application-test.properties`, `TEST_DB_URL` và các biến liên quan trước khi chạy test. Lệnh `test` mặc định chưa bao gồm các class `*SmokeIT`; có thể chạy riêng bằng `.\mvnw.cmd "-Dtest=AuthLiveHttpSmokeIT,SuperAdminLiveHttpSmokeIT,SmtpMailpitSmokeIT" test` khi database test và Mailpit sẵn sàng. Kết quả build/test mới nhất chưa được xác minh trong lần đối chiếu tài liệu.

Baseline hiệu năng GET Trip / POST Booking Pha 1 trên Kaggle CPU, script Locust, dữ liệu giả lập và kết quả nằm ở [`../load-tests/`](../load-tests/). Bài benchmark Kaggle chạy Java + PostgreSQL + Locust trong notebook, **không yêu cầu Docker bên trong Kaggle**.

## 6.8. Xử lý lỗi thường gặp

| Hiện tượng | Kiểm tra / xử lý |
|---|---|
| `Connection refused` PostgreSQL | `docker compose ps` hoặc `docker ps`; kiểm tra đúng **cổng host**, database, user, password và network. PostgreSQL của Compose chỉ mở `5435` ra máy khi chạy kèm `compose.dev.yaml` |
| Flyway checksum mismatch / missing table | Đối chiếu migration **V1–V19** với lịch sử DB; **không tự ý sửa migration cũ, tắt validation hoặc chạy `flyway repair`** để che lỗi |
| Backend không lên vì khóa JWT/OTP secret | Log báo `JWT_PRIVATE_KEY is required` nghĩa là biến chưa được đặt (hoặc rỗng) trong môi trường của backend. `JWT_PRIVATE_KEY` phải là Base64 một dòng (không xuống dòng) của khóa RSA PKCS#8 DER tối thiểu 2048 bit, sinh như mục 6.3. Lỗi `JWT_PRIVATE_KEY must be a PKCS#8 RSA private key` thường nghĩa là khóa ở dạng PKCS#1 truyền thống (dạng mà `openssl genpkey -outform DER` ghi ra trên OpenSSL 3.x, cũng như `openssl rsa -traditional` hoặc file PEM `BEGIN RSA PRIVATE KEY`); chuyển khóa sẵn có bằng `openssl pkcs8 -topk8 -nocrypt -inform DER -in jwt-private.der -outform DER -out jwt-private-pkcs8.der` (khóa PEM thì bỏ `-inform DER`) rồi Base64 lại file mới; `EMAIL_OTP_SECRET` là Base64 tối thiểu 32 byte sau giải mã. Biến secret HS256 cũ không còn được dùng |
| `401` với token cũ sau khi nâng cấp | Token HS256 phát trước khi chuyển sang RS256, hoặc token ký bằng khóa đã thay: đăng nhập lại để nhận token mới |
| Không nhận OTP | Kiểm tra SMTP và Mailpit; profile `dev` cố định host `localhost`, cần `SPRING_MAIL_HOST` để override. Compose đã đặt `SPRING_MAIL_HOST=mailpit` cho backend; backend chạy local cần SMTP publish ra host (ví dụ `compose.dev.yaml`) |
| Mọi request cần đăng nhập qua gateway đều `401`, dù vừa đăng nhập xong | `JWT_PUBLIC_KEY` của gateway không phải nửa công khai của `JWT_PRIVATE_KEY` của backend (hoặc `JWT_ISSUER` khác nhau). Log gateway có dòng `status=401 ... reason=UNAUTHORIZED`, backend không nhận request. Sinh lại khóa công khai từ đúng `jwt-private.der` bằng lệnh ở mục 6.3 rồi khởi động lại gateway |
| Swagger trả 404 | Kiểm tra profile `dev`, `API_DOCS_ENABLED` và cổng publish backend; qua gateway (`8080`) tài liệu API mặc định trả `404` (route `docs` tắt), dùng `8086` với `compose.dev.yaml` |
| HTTP `401` / `403` | Kiểm tra JWT, trạng thái xác minh email, role và ownership; đây có thể là phản hồi phân quyền đúng. `403` `Cross-origin request is not allowed` từ gateway: origin của trình duyệt chưa có trong `CORS_ALLOWED_ORIGINS` của gateway |
| HTTP `429` khi thử auth | Rate limit đăng ký/đăng nhập/OTP, tính theo địa chỉ client (sau gateway là địa chỉ gateway chuyển tiếp); chờ hết cửa sổ giới hạn thay vì gọi liên tục. Qua gateway, `429` cũng có thể do gateway trả trên mọi route (hạn mức ở [`09-api-gateway.md`](09-api-gateway.md) mục 9.6), luôn kèm `Retry-After` (số giây cần chờ). Mọi client gọi từ máy host qua Docker Desktop chia chung một địa chỉ ở gateway, nên chung hạn mức; khi phát triển local có thể đặt `GATEWAY_RATE_LIMIT_ENABLED=false` |
| Port 8080/8085/8086/5435/1025/8025/8026 bị chiếm | Dùng `docker ps`, `Get-NetTCPConnection -State Listen`; điều chỉnh cổng phù hợp trong cấu hình |
| Chạy Java trong container không kết nối được DB | JDBC URL không được dùng `localhost` để chỉ container PostgreSQL khác; dùng tên service/network thực tế |

