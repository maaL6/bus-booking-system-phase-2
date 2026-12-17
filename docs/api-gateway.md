# 9. API Gateway

> Các tham chiếu "mục 6.x" chỉ tới [hướng dẫn chạy Phase 1](phase1/06-running-guide.md).


## 9.1. Vai trò

Gateway là một project Maven riêng trong thư mục `gateway/`, dựng trên **Spring Cloud Gateway Server WebFlux 5.1** (Spring Boot 4.2, Spring Cloud 2026.0.0, Java 21). Nó đứng trước backend. Trong Compose có **hai** instance gateway chạy sau một load balancer TCP (`edge-lb`), và cổng của load balancer là cổng duy nhất publish ra ngoài (mục 9.14).

Gateway làm các việc ở biên:

- **Danh sách trắng route:** chỉ chuyển tiếp các cặp phương thức + đường dẫn có trong bảng ở mục 9.2; mọi request khác trả `404` và không chạm backend.
- **Làm sạch request:** chặn đường dẫn đáng ngờ, xóa header chuyển tiếp do client gửi rồi tự ghi giá trị tin cậy, gắn `X-Request-Id`.
- **Giới hạn:** kích thước body (`413`), kiểu nội dung JSON cho request ghi (`415`), timeout kết nối và timeout phản hồi theo từng route.
- **Kiểm JWT ở biên:** route bảo vệ cần access token RS256 hợp lệ; token không thể xác thực bị trả `401` ngay tại gateway (mục 9.5).
- **CORS:** trả lời preflight và kiểm `Origin` cho `/api/**` ngay ở biên (mục 9.4).
- **Rate limit phân tán:** token bucket theo route và theo IP hoặc user, lưu trên Redis; vượt hạn mức trả `429` ngay tại gateway (mục 9.6).
- **Phản hồi:** thêm header bảo mật, nén gzip JSON lớn, trả lỗi theo đúng dạng JSON của backend.
- **Ghi nhận:** một dòng access log cho mỗi request.

Gateway **không** giữ bí mật nào của backend (khóa bí mật JWT, mật khẩu database, SMTP; nó chỉ có khóa **công khai** để kiểm chữ ký, và mật khẩu của Redis riêng cho rate limit) và **không** quyết định phân quyền: backend vẫn kiểm token và kiểm tra quyền như cũ. Gateway không retry request ghi và không kiểm hình dạng dữ liệu của request. Nó chia request cho các replica backend còn sẵn sàng theo vòng tròn, theo **nhóm backend** của từng route (mục 9.14), chỉ thử lại `GET` sang replica khác khi kết nối hỏng trước khi có phản hồi, và có **circuit breaker** cho từng replica (mục 9.14).

## 9.2. Bảng định tuyến

ID route là hợp đồng: các bước sau (kiểm JWT, rate limit) gắn filter theo ID.

| ID | Phương thức và đường dẫn | Body tối đa | Bắt buộc JSON | Cần JWT | Timeout phản hồi |
|---|---|---|---|---|---|
| `catalog-read` | `GET /api/trips`, `/api/trips/{id}`, `/api/locations` | 0 | — | — | 6 s |
| `auth-register` | `POST /api/auth/register` | 4 KB | có | — | 10 s |
| `auth-login` | `POST /api/auth/login` | 4 KB | có | — | 10 s |
| `auth-verify-email` | `POST /api/auth/verify-email` | 4 KB | có | — | 10 s |
| `auth-resend-verification` | `POST /api/auth/resend-verification` | 4 KB | có | — | 10 s |
| `self-read` | `GET /api/auth/me`, `/api/users/me`, `/api/users/me/bookings` | 0 | — | có | 6 s |
| `self-update` | `PUT /api/users/me` | 4 KB | có | có | 7 s |
| `booking-create` | `POST /api/bookings` | 4 KB | có | có | 9 s |
| `booking-read-cancel` | `GET`, `DELETE /api/bookings/{id}` | 0 | — | có | 8 s |
| `admin` | `GET`, `POST`, `PUT`, `DELETE /api/admin/**` | 16 KB | có, với `POST`/`PUT` | có | 8 s |
| `docs` (tùy chọn) | `GET /swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs`, `/v3/api-docs/**` | 0 | — | — | 5 s |

- Route `docs` là route thứ 11, **chỉ tồn tại** khi `GATEWAY_DOCS_ENABLED=true` (khai báo trong `GatewayApplication`, không nằm trong `application.yaml`). Mặc định nó không có, nên các đường dẫn tài liệu trả `404`. Khi bật, nó có cùng filter với `catalog-read`, dựng bằng chính các filter factory đó: `MaxBodySize=0` và `EdgeRateLimit=ip, 20, 40, 1` (mục 9.6).
- Mười route còn lại khai báo trong `gateway/src/main/resources/application.yaml` dưới `spring.cloud.gateway.server.webflux.routes`. Khóa cũ `spring.cloud.gateway.routes` bị bỏ qua mà không báo lỗi, vì vậy test `everyOpenApiOperationIsRouted` kiểm cả hai chiều: tập ID route nạp được đúng bằng bảng trên, và mọi operation trong `docs/openapi.json` đều tới được backend. Thêm endpoint vào OpenAPI mà quên thêm route thì build hỏng. Với operation có `security` trong OpenAPI, test còn kiểm rằng thiếu token thì gateway trả `401` mà không gọi backend.
- Body tối đa `0`: request trên các route này không được mang body. Có `Content-Length` lớn hơn 0 hoặc body chunked thì trả `413`; không có `Content-Length` hoặc `Content-Length: 0` thì đi qua bình thường. Trên route cần JWT, body chunked mà không có token hợp lệ nhận `401` (mục 9.5).
- Route `admin` chỉ nhận đúng các phương thức mà API quản trị dùng trong `docs/openapi.json` (`GET`, `POST`, `PUT`, `DELETE`). Mọi route đều có điều kiện phương thức, nên `HEAD`, `OPTIONS`, `TRACE`, `CONNECT` (và `PATCH`) trả `404` ở biên trên mọi đường dẫn.
- Đường dẫn khớp chính xác: không khớp dấu `/` thừa ở cuối (`/api/trips/` trả `404`).
- `/actuator/**` của backend không được định tuyến.
- Route `catalog-read` mang `metadata.backend-pool: read`: khi có nhóm đọc (`BACKEND_READ_URIS`), nó được phục vụ bởi nhóm đó; mọi route khác dùng nhóm mặc định (mục 9.14).

**Timeout và kết nối:**

| Giới hạn | Giá trị | Thuộc tính |
|---|---|---|
| Kết nối tới backend | 1 s | `spring.cloud.gateway.server.webflux.httpclient.connect-timeout` |
| Chờ header phản hồi của backend | theo bảng trên; 10 s cho route không khai báo | `metadata.response-timeout` của route, dự phòng `...httpclient.response-timeout` |
| Khoảng lặng tối đa khi đọc phản hồi backend (header hoặc body) | 30 s | `gateway.upstream-read-idle-timeout` |
| Kết nối tới backend để rảnh trong pool | 15 s (thấp hơn thời gian giữ kết nối keep-alive rảnh của Tomcat ở backend) | `...httpclient.pool.max-idle-time` |
| Tuổi tối đa của một kết nối trong pool | 5 phút | `...httpclient.pool.max-life-time` |
| Khoảng lặng tối đa trên kết nối client (không đọc, không ghi byte nào) | 30 s | `server.netty.idle-timeout` |

Nếu backend đã gửi header rồi ngừng gửi body quá 30 s, phản hồi đã bắt đầu nên không thể trả lỗi JSON: gateway đóng cả kết nối tới backend lẫn kết nối tới client. Client thấy status và header của backend (thường là `200`), sau đó kết nối bị đóng trước khi nhận đủ số byte của `Content-Length` (hoặc trước chunk kết thúc), tức là phải coi phản hồi là hỏng. Gateway ghi một dòng access log WARN với `reason=UPSTREAM_TIMEOUT`.

**Ngân sách timeout.** Khi quá tải, backend tự trả `503 SERVICE_BUSY` kèm `Retry-After: 1`; timeout phản hồi của mỗi route phải lớn hơn thời gian xấu nhất backend cần để trả lời route đó cộng 1 s, nếu không gateway cắt ngang và client nhận `504` thay vì `503`. Thời gian xấu nhất được tính theo mặc định của backend (`src/main/resources/application.properties`): mỗi lần lấy connection chờ tối đa `DB_POOL_TIMEOUT_MS` (1 s); một câu lệnh mỗi request chạy tối đa `DB_STATEMENT_TIMEOUT_MS` (2 s, chờ khóa dừng sớm hơn ở `DB_LOCK_TIMEOUT_MS` 1,5 s); các lệnh Redis cache (đọc/ghi principal và dữ liệu, invalidate sau commit) tối đa 0,9 s; đăng nhập và đăng ký thêm chờ bulkhead BCrypt 0,1 s và 1 s băm (ước lượng); đặt/hủy vé thêm cửa sổ retry deadlock `BOOKING_TRANSIENT_RETRY_MAX_ELAPSED_MS` (2 s); đặt vé thêm chờ hàng đợi theo chuyến `BOOKING_ADMISSION_ACQUIRE_TIMEOUT_MS` (0,5 s). Số lần lấy connection tính cả lần JWT filter đọc user, xảy ra mỗi khi có Bearer token (kể cả trên route công khai).

| Route | Lần lấy connection | Thêm | Xấu nhất ở backend | Timeout |
|---|---|---|---|---|
| `catalog-read`, `self-read`, `auth-verify-email`, `auth-resend-verification` | 2 | — | 4,9 s | 6 s (`auth-*`: 10 s) |
| `self-update` | 3 | — | 5,9 s | 7 s |
| `auth-login` | 2 | BCrypt | 6,0 s | 10 s |
| `auth-register` | 4 | BCrypt | 8,0 s | 10 s |
| `booking-create` | 2 | cửa sổ retry, hàng đợi theo chuyến | 7,4 s | 9 s |
| `booking-read-cancel` | 2 | cửa sổ retry | 6,9 s | 8 s |
| `admin` (đổi vai trò: 4 lần) | 4 | — | 6,9 s | 8 s |
| `docs` | 1 | — | 3,9 s | 5 s |

Mô hình giả định mỗi request có tối đa một câu lệnh chạy gần tới `statement_timeout` (câu lệnh đầu tiên quá hạn kết thúc request bằng `503`), và chỉ đúng khi đăng ký dùng outbox bất đồng bộ (`AUTH_VERIFICATION_ASYNC_OUTBOX=true`, như trong Compose); gửi SMTP đồng bộ không nằm trong ngân sách. Mỗi lần failover `GET` sang replica khác có trọn một timeout riêng, nên tổng thời gian client chờ một `GET` có thể tới số lần thử nhân timeout. `RouteTimeoutBudgetTest` (gateway) đọc `application.yaml`, `application.properties` của backend và `compose.yaml`, tính lại bảng trên và báo lỗi khi một giá trị bị đổi làm vỡ bất đẳng thức. Test chỉ thấy giá trị mặc định: tăng `DB_*_TIMEOUT_MS` hoặc `BOOKING_TRANSIENT_RETRY_MAX_ELAPSED_MS` qua biến môi trường lúc triển khai thì phải tăng timeout route tương ứng.

**Giới hạn đã biết.** `server.netty.idle-timeout` chỉ chặn khoảng lặng từ 30 s trở lên. Bộ đếm được đặt lại sau mỗi lần đọc, nên một client gửi một byte mỗi 29 s không bao giờ bị cắt. Hiện chưa có giới hạn tổng thời gian cho việc client gửi header nhỏ giọt hoặc gửi body chậm. Việc này cần một giới hạn ở tầng kết nối đặt trước gateway (load balancer, reverse proxy), hoặc được bổ sung ở một pha sau.

## 9.3. Quy tắc header

**Request đi vào backend:**

| Header | Xử lý |
|---|---|
| `Forwarded`, `X-Forwarded`, mọi `X-Forwarded-*`, mọi `X-Original-*`, `X-Real-IP`, `X-Client-IP`, `True-Client-IP`, `X-Cluster-Client-IP`, `Via`, `X-Request-Id` do client gửi | Xóa |
| `X-HTTP-Method-Override`, `X-HTTP-Method`, `X-Method-Override` | Xóa: backend phải xử lý đúng phương thức mà gateway đã định tuyến |
| `X-Forwarded-For` | Ghi lại đúng một giá trị: địa chỉ TCP thật của kết nối client (không đọc từ header nào) |
| `X-Forwarded-Proto` | Ghi lại scheme thật của kết nối (`http` hoặc `https`) |
| `X-Request-Id` | UUID mới cho mỗi request |
| `Authorization`, `Idempotency-Key`, `Origin` | Đi qua nguyên vẹn (`Origin` chỉ tới backend khi đã qua kiểm CORS ở mục 9.4) |

Hai filter forwarded có sẵn của Spring Cloud Gateway bị tắt (`forwarded.enabled=false`, `x-forwarded.enabled=false`). Khi không cấu hình `trusted-proxies`, Spring Cloud Gateway 5.1 tự xóa `Forwarded`/`X-Forwarded-*` ngay trước khi gọi backend, vì vậy `X-Forwarded-For` và `X-Forwarded-Proto` được ghi bởi `ForwardedHeadersWriter` (một `HttpHeadersFilter` chạy sau bước xóa đó). Đây là nơi duy nhất ghi hai header này. `server.forward-headers-strategy=none` được đặt tường minh để Spring Boot không tự tin header chuyển tiếp khi phát hiện chạy trên nền tảng cloud.

**Phản hồi ra client:**

- Thêm `X-Request-Id` (cùng giá trị đã gửi backend).
- Đặt đúng một giá trị cho `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, kể cả khi backend đã gửi các header này.
- Xóa `Server`.
- `Strict-Transport-Security: max-age=<giây>; includeSubDomains` (mặc định `max-age=31536000`, chỉnh bằng `GATEWAY_HSTS_MAX_AGE_SECONDS`): **đặt** (không nối thêm) đúng một giá trị khi kết nối của client là TLS, kể cả khi backend đã gửi giá trị khác (khi gateway báo `https`, Spring Security của backend cũng bắt đầu gửi HSTS). Đặt `0` thì gateway không gửi HSTS nhưng vẫn xóa HSTS do backend gửi. Qua HTTP thường gateway **không** thêm HSTS và còn xóa HSTS do backend gửi (HSTS qua HTTP vô nghĩa, và không phải backend quyết định). Xem mục 9.12.
- Xóa mọi header `Access-Control-*` trong phản hồi của backend; header CORS chỉ do gateway đặt (mục 9.4).
- **Không** đụng `Cache-Control` của backend. Gateway chỉ đặt `Cache-Control: no-store` trên lỗi do chính nó sinh ra.
- Nén gzip phản hồi `application/json` từ 1 KB trở lên khi client gửi `Accept-Encoding: gzip`.

Các header trên áp cho **mọi** phản hồi rời gateway, kể cả `404`, `400` và các lỗi khác do gateway sinh.

**Chặn đường dẫn đáng ngờ.** `PathGuardFilter` chạy trước định tuyến, xét đường dẫn thô (chưa giải mã, không gồm query string) và trả `400` nếu chứa `..`, một đoạn chỉ gồm `.` (`/api/trips/.`, `/./`), `//`, `;`, `\`, hoặc `%2e`, `%2f`, `%5c`, `%00`, `%3b`, `%25` (không phân biệt hoa thường). `%25` (dấu `%` đã mã hóa) bị chặn để một lần giải mã thứ hai ở phía sau không thể sinh ra các dạng trên.

Một số request bị từ chối trước khi tới các filter của gateway: Reactor Netty từ chối dấu `\` trong đường dẫn, `Host` sai cú pháp, dòng request hoặc header quá dài; Spring từ chối đường dẫn mà `java.net.URI` không chấp nhận (ví dụ `|`, `{`, `^`, mã `%` sai). Hai tầng này vốn trả lỗi không có body; `LowLevelErrorResponder` thay các phản hồi đó bằng body JSON chuẩn, giữ nguyên status (`400`, hoặc `414`/`431` khi quá dài) và thêm các header ở trên.

## 9.4. CORS

Gateway xử lý CORS cho `/api/**`; backend sau gateway chạy với `CORS_ENABLED=false` và không trả header CORS nào.

| Thông số | Giá trị |
|---|---|
| Origin cho phép | Danh sách origin chính xác trong `CORS_ALLOWED_ORIGINS` (`gateway.cors.allowed-origins`, phân tách bằng dấu phẩy); mặc định rỗng: mọi request cross-origin bị từ chối |
| Phương thức | `GET, POST, PUT, DELETE, OPTIONS` |
| Header cho phép | `Authorization, Content-Type, Idempotency-Key, X-Request-Id` |
| Header lộ ra | `Retry-After, X-Request-Id` |
| Credentials | Không (`allowCredentials=false`) |
| `Access-Control-Max-Age` | `600` |

- Preflight (`OPTIONS` kèm `Origin` và `Access-Control-Request-Method`) từ origin được phép được trả lời ngay tại gateway, không tới backend, kể cả trên đường dẫn mà `OPTIONS` thường trả `404` (mọi route đều có điều kiện phương thức). `OPTIONS` không phải preflight vẫn là `404`.
- Preflight xin một phương thức không có trong danh sách (ví dụ `PATCH`), hoặc xin **bất kỳ** header nào ngoài danh sách cho phép, bị từ chối `403` như origin không được phép (chặt hơn mặc định của Spring, vốn trả lời bằng tập con header được phép).
- Origin không được phép (preflight hoặc request thật): `403`, `error` `FORBIDDEN`, `message` `Cross-origin request is not allowed`; request không được chuyển tới backend.
- Request không có `Origin` (hoặc cùng origin) đi qua như thường, không có header CORS. Ngoài `/api/**` không có quyết định CORS: một `Origin` lạ nhận đúng phản hồi như request không có `Origin` (ví dụ `404` cho đường dẫn không có route).
- Lỗi do gateway sinh cho request từ origin được phép (`404`, `413`, `415`, `502`/`503`/`504`...) vẫn mang đúng một `Access-Control-Allow-Origin`, `Vary: Origin` và `Access-Control-Expose-Headers`, để mã trình duyệt đọc được body lỗi; riêng phản hồi `403` từ chối CORS không có `Access-Control-Allow-Origin`.
- Client luôn thấy đúng một `Access-Control-Allow-Origin`, của gateway, kể cả khi backend cũng trả header này.
- Origin chứa `*` làm gateway dừng khi khởi động với thông điệp `CORS origins must use explicit origins without wildcards`.

Kiểm CORS là một `CorsWebFilter` chạy sau `EdgeHeadersFilter` và `PathGuardFilter`, trước định tuyến; vì vậy phản hồi bị từ chối vẫn có `X-Request-Id`, các header bảo mật và một dòng access log mức WARN (`reason=FORBIDDEN`). Lỗi `400` của `PathGuardFilter` sinh ra trước bước kiểm CORS nên không có `Access-Control-Allow-Origin`, kể cả với origin được phép.

## 9.5. Kiểm JWT ở biên

Filter `RequireJwt` gắn vào 5 route bảo vệ: `self-read`, `self-update`, `booking-create`, `booking-read-cancel`, `admin`. Trên mỗi route nó chạy **sau** `MaxBodySize` và `RequireJson`, nên request sai `Content-Type` hoặc khai báo `Content-Length` vượt hạn mức vẫn nhận `415`/`413` dù không có token. Body chunked thì khác: gateway chỉ đếm byte khi chuyển tiếp, tức là sau bước kiểm token, nên body chunked vượt hạn mức mà không có token hợp lệ nhận `401` (backend không nhận được request nào).

**Header.** Request phải có **đúng một** dòng header `Authorization` dạng `Bearer <token>`: chữ `Bearer` không phân biệt hoa thường, đúng một dấu cách, token không chứa khoảng trắng (giống cách `JwtAuthenticationFilter` của backend đọc header). Thiếu header, hai dòng `Authorization` (Reactor Netty giữ chúng thành hai giá trị riêng), hai giá trị gộp bằng dấu phẩy trên một dòng, scheme khác (`Basic ...`), hay sai khoảng trắng đều bị từ chối.

**Token.** Luật kiểm trùng với `JwtService.verify` của backend:

- token không rỗng, dài tối đa 8192 ký tự;
- chỉ chấp nhận `RS256`: `HS256` (kể cả ký bằng byte của khóa công khai), `alg=none`, `RS384`, `RS512`, `PS256`... đều bị từ chối, dù ký bằng đúng khóa;
- chữ ký đúng với khóa công khai cấu hình sẵn; các tham số header `jwk`, `jku`, `x5c`, `kid` không bao giờ được dùng để chọn khóa;
- `iss` đúng `JWT_ISSUER`; `sub` khớp `[1-9][0-9]*` (ID user dương);
- có `iat` và `exp`; `iat` không ở tương lai; `exp` sau `iat`; thời điểm hiện tại phải trước `exp` (đúng bằng `exp` là đã hết hạn); không cho phép lệch đồng hồ.

Cả gateway lẫn backend đều kiểm `iat`/`exp` với độ lệch đồng hồ bằng 0, nên đồng hồ của hai máy phải được đồng bộ (NTP); nếu đồng hồ gateway chậm hơn backend, một token dùng ngay trong giây nó được phát có thể bị gateway từ chối vì `iat` "ở tương lai".

**Kết quả.**

- Hợp lệ: gateway lưu `sub` vào thuộc tính exchange `edge.jwt.subject` (dùng cho rate limit theo user ở bước sau) và chuyển tiếp request **nguyên vẹn**: header `Authorization` giữ đúng từng byte, gateway không thêm header danh tính nào cho backend.
- Không hợp lệ: gateway trả `401` với cùng hợp đồng như `JsonAuthenticationEntryPoint` của backend (`error` `UNAUTHORIZED`, `message` `Authentication is required`, header `WWW-Authenticate: Bearer`, kèm `Cache-Control: no-store`) và không gọi backend. Body không nói lý do (hết hạn, sai chữ ký...).
- Route công khai không kiểm và không sửa `Authorization`, kể cả khi giá trị là rác.

Gateway chỉ loại các request **không bao giờ** xác thực được. Backend vẫn tự kiểm token (và nạp user theo `sub`), rồi quyết định phân quyền (vai trò, quyền sở hữu booking) như trước.

**Khóa.** Gateway chỉ nhận khóa công khai qua `JWT_PUBLIC_KEY`: Base64 một dòng của khóa công khai RSA dạng X.509 DER, tối thiểu 2048 bit, là nửa công khai của `JWT_PRIVATE_KEY` mà backend dùng để ký. Hai khóa phải lấy từ **cùng một cặp**. Sinh cặp khóa (chạy ngoài repository; xem thêm mục 6.3):

```sh
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 | openssl pkcs8 -topk8 -nocrypt -outform DER -out jwt-private.der
base64 < jwt-private.der | tr -d '\n'                                                     # JWT_PRIVATE_KEY (chỉ backend)
openssl pkey -inform DER -in jwt-private.der -pubout -outform DER | base64 | tr -d '\n'   # JWT_PUBLIC_KEY (chỉ gateway)
```

Bước `openssl pkcs8 -topk8` là bắt buộc cho khóa bí mật (trên OpenSSL 3.x, `genpkey -outform DER` ghi PKCS#1 mà backend từ chối); lệnh `openssl pkey ... -pubout -outform DER` luôn ghi khóa công khai dạng X.509 (`SubjectPublicKeyInfo`) mà gateway nhận, đã thử với OpenSSL 3.5 (Linux) và OpenSSL 4.1 (macOS). Khóa công khai không phải bí mật, nhưng khóa bí mật không bao giờ được cấp cho gateway.

**Khóa không cùng cặp** không làm service nào dừng: cả hai đều khởi động bình thường, đăng nhập vẫn thành công, nhưng **mọi** request tới route bảo vệ đều nhận `401 UNAUTHORIZED` ngay ở gateway (access log gateway ghi `status=401 ... reason=UNAUTHORIZED`, backend không thấy request nào). Gặp triệu chứng này thì sinh lại `JWT_PUBLIC_KEY` từ đúng `jwt-private.der` của backend. Đổi cặp khóa làm mọi token đã phát mất hiệu lực.

Khóa sai thì gateway **không khởi động**, với thông điệp cố định (không bao giờ in giá trị khóa):

| Tình huống | Thông điệp |
|---|---|
| Không đặt `JWT_PUBLIC_KEY` (hoặc rỗng) | `JWT_PUBLIC_KEY is required` |
| Không phải Base64 | `JWT_PUBLIC_KEY must be valid Base64` |
| Không phải khóa công khai RSA X.509 (ví dụ khóa EC, khóa bí mật) | `JWT_PUBLIC_KEY must be an X.509 RSA public key` |
| Khóa RSA dưới 2048 bit | `JWT_PUBLIC_KEY requires an RSA key of at least 2048 bits` |
| `JWT_ISSUER` rỗng hoặc có khoảng trắng đầu/cuối | `JWT_ISSUER must be nonblank without surrounding whitespace` |

## 9.6. Rate limit

Filter `EdgeRateLimit` gắn vào **cả 10 route** trong `application.yaml` và vào route tùy chọn `docs` khi route này được bật (mục 9.2), luôn là filter **cuối cùng** của route: sau `MaxBodySize`, `RequireJson` và (trên route bảo vệ) `RequireJwt`. Vì vậy request bị `415`/`401`, và request bị `413` vì `Content-Length` khai báo vượt hạn mức, không bị đếm và không tốn một lệnh Redis; chỉ request sắp tới backend mới bị đếm. Riêng body chunked (không khai báo độ dài) vượt hạn mức thì **có** bị đếm: `MaxBodySize` chỉ đếm byte khi body được chuyển tiếp, tức là sau `EdgeRateLimit`, nên request đó đã lấy token rồi mới nhận `413`.

Cú pháp: `EdgeRateLimit=<key>, <replenishRate>, <burstCapacity>, <requestedTokens>`. Mỗi request lấy `requestedTokens` token từ một bucket chứa tối đa `burstCapacity` token, bucket được nạp lại `replenishRate` token mỗi giây.

**Hạn mức:**

| Route | Khóa | `replenishRate` / `burstCapacity` / `requestedTokens` | Tương đương | `Retry-After` |
|---|---|---|---|---|
| `catalog-read`, `docs` (khi bật) | IP | 20 / 40 / 1 | 20 req/s, burst 40 | 1 |
| `auth-register` | IP | 1 / 60 / 12 | 5 lần/phút | 12 |
| `auth-login` | IP | 1 / 60 / 6 | 10 lần/phút | 6 |
| `auth-verify-email` | IP | 1 / 60 / 3 | 20 lần/phút | 3 |
| `auth-resend-verification` | IP | 1 / 60 / 12 | 5 lần/phút | 12 |
| `self-read`, `self-update`, `booking-read-cancel` | user | 10 / 20 / 1 | 10 req/s | 1 |
| `booking-create` | user | 1 / 10 / 2 | 5 lần mỗi 10 s | 2 |
| `admin` | user | 20 / 40 / 1 | 20 req/s | 1 |

Bucket tính **theo route và theo khóa**: hết lượt đăng nhập không ảnh hưởng lượt xem chuyến; `self-read`, `self-update` và `booking-read-cancel` có cùng hạn mức nhưng mỗi route một bucket riêng.

**Khóa.**

- `ip`: địa chỉ TCP thật của kết nối client, **không đọc header nào** (`X-Forwarded-For`, `Forwarded`, `X-Real-IP`... đều bị bỏ qua). Không gồm cổng nguồn.
  - IPv4: cả địa chỉ, dạng chấm (`203.0.113.7`). Địa chỉ IPv4-mapped (`::ffff:192.0.2.1`) dùng chung khóa với địa chỉ IPv4 tương ứng (`192.0.2.1`).
  - IPv6: **tiền tố /64** của địa chỉ (64 bit thấp đặt về 0), dạng rút gọn chuẩn RFC 5952, không có zone, thêm `/64`: mọi địa chỉ từ `2001:db8:1:2::1` tới `2001:db8:1:2:ffff:ffff:ffff:ffff` có chung khóa `2001:db8:1:2::/64`. Một /64 là phần cấp thông thường cho một khách hàng (nhà riêng, VPS); nếu khóa theo cả 128 bit, client đó có 2^64 địa chỉ nguồn, tức một bucket đăng nhập mới cho mỗi request và vô số khóa Redis.
- **Giả định triển khai của khóa `ip`:** client phải kết nối **thẳng** tới gateway. Nếu phía trước gateway có thứ gì đổi địa chỉ nguồn (Docker Desktop, Docker rootless, userland proxy của Docker, load balancer L4/L7, bộ kết thúc TLS), mọi client mang cùng một địa chỉ: hạn mức theo client trở thành **một** hạn mức chung, và một client có thể dùng hết nó cho tất cả mọi người.
- `user`: `sub` mà `RequireJwt` đã kiểm (thuộc tính exchange `edge.jwt.subject`, một ID user dương). Hai user sau cùng một địa chỉ IP có hai bucket riêng.
- Không xác định được khóa thì từ chối (fail closed) thay vì dồn vào một bucket chung hay bỏ qua giới hạn: route khóa `user` mà thiếu `sub` hợp lệ trả `401 UNAUTHORIZED` (thực tế không xảy ra vì `RequireJwt` chạy trước); route khóa `ip` mà không có địa chỉ kết nối trả `400 INVALID_REQUEST`.

**Bị từ chối:** `429` với `error` `RATE_LIMITED`, `message` `Too many requests; please try again later`, header `Retry-After` = `ceil(requestedTokens / replenishRate)` giây (cột cuối của bảng), body JSON chuẩn (mục 9.7). Backend **không** nhận request. Gateway **không** gửi header `X-RateLimit-*` nào ra client, kể cả trên phản hồi được phép. Access log ghi dòng WARN với `reason=RATE_LIMITED`.

**Cài đặt.** Thuật toán là token bucket của Spring Cloud Gateway: script Lua `request_rate_limiter.lua` của nó (bean `redisRequestRateLimiterScript`), chạy nguyên tử trong Redis, dùng đồng hồ `TIME` của Redis nên mọi instance gateway chia chung một bucket. `EdgeRateLimit` gọi script này trực tiếp với đúng khóa và tham số mà `RedisRateLimiter` dùng, thay vì đi qua `RedisRateLimiter.isAllowed`, vì hàm đó tự nuốt lỗi Redis (ghi ERROR kèm stack trace cho từng request) và không giới hạn được thời gian chờ.

- Tên khóa Redis: `request_rate_limiter.{<route>.<khóa>}.tokens` và `request_rate_limiter.{<route>.<khóa>}.timestamp`, ví dụ `request_rate_limiter.{auth-login.203.0.113.7}.tokens`, `request_rate_limiter.{booking-create.42}.timestamp`. Phần `{...}` là hash tag để hai khóa của một bucket nằm cùng slot nếu sau này dùng Redis Cluster.
- Tên khóa chỉ ghép từ ID route (chữ thường, số, `-`) và khóa đã chuẩn hóa (chỉ gồm `[0-9a-f.:/]` hoặc chữ số; `:` và `/` nằm trong hash tag và không có ý nghĩa đặc biệt với Redis), nên client không thể chèn ký tự phân tách hay tự sinh khóa tùy ý: mỗi địa chỉ IPv4, mỗi /64 IPv6 hoặc mỗi user có đúng một cặp khóa trên mỗi route. Ví dụ: `request_rate_limiter.{auth-login.192.0.2.1}.tokens`, `request_rate_limiter.{auth-login.2001:db8:1:2::/64}.tokens`.
- Script đặt TTL `floor(2 × burstCapacity / replenishRate)` giây cho cả hai khóa ở mỗi lần gọi: 4 s cho `catalog-read`, `admin` và ba route `user` 10/20, 120 s cho bốn route auth, 20 s cho `booking-create`. Bucket không dùng nữa tự biến mất, nên bộ nhớ Redis tỉ lệ với số client đang hoạt động.
- Redis của Compose (`redis-edge`, bên dưới) dùng `maxmemory-policy volatile-ttl`. Với chính sách mặc định `noeviction`, khi chạm `maxmemory` mọi lời gọi script trả lỗi `-OOM` và gateway fail-open cho tất cả, tức là làm đầy bộ nhớ Redis sẽ tắt luôn limiter; với `volatile-ttl`, Redis bỏ các bucket sắp hết hạn để nhận bucket mới.

**Khi Redis lỗi hoặc quá timeout** (Redis tắt, từ chối kết nối, treo không trả lời, lỗi xác thực...): request **được đi qua** (fail-open), vì một sự cố của limiter là suy giảm chứ không phải lý do chặn người dùng. Limiter của backend vẫn là lớp thứ hai cho 4 endpoint auth, đếm theo từng client trên bộ đếm dùng chung cho mọi replica trong `redis-app` (Redis riêng, không phải `redis-edge`; khi `redis-app` cũng lỗi thì mỗi replica đếm trong bộ nhớ): sau gateway, backend chạy với `FORWARD_HEADERS_STRATEGY=native` và `TRUSTED_PROXY_REGEX` khớp địa chỉ gateway, nên Tomcat lấy địa chỉ client từ `X-Forwarded-For` mà gateway ghi (mục 9.3), không phải địa chỉ của gateway.

- Thời gian chờ Redis tối đa cho mỗi request là `REDIS_EDGE_TIMEOUT_MS` (mặc định `50` ms), tính cả việc mở kết nối khi chưa có; timeout kết nối TCP tới Redis là 1 s. Spring Data Redis mở kết nối dùng chung một cách đồng bộ, nên lời gọi Redis chạy trên `boundedElastic` chứ không chạy trên event loop của Netty: Redis treo không làm các request khác phải xếp hàng. `REDIS_EDGE_TIMEOUT_MS` phải dương: giá trị `0` hoặc âm làm mọi lời gọi Redis thất bại (limiter tắt mà không ai biết), nên gateway không khởi động, với thông điệp `REDIS_EDGE_TIMEOUT_MS (spring.data.redis.timeout) must be a positive duration`.
- Mỗi lần lỗi, gateway ghi một dòng WARN, nhưng **tối đa một dòng mỗi 10 s** (`gateway.rate-limit.failure-log-interval`), kèm số lần lỗi đã bỏ qua kể từ dòng trước, để Redis sập dưới tải không làm ngập log:

  ```text
  WARN ... EdgeRateLimitGatewayFilterFactory : Rate limiter unavailable, request allowed without limit (fail-open): route=auth-login cause=RedisConnectionFailureException/ConnectException suppressed=27
  ```

  Dòng này chỉ có ID route và tên lớp exception: không có địa chỉ client, ID user, tên khóa Redis, host Redis hay mật khẩu.
- Lời gọi Redis thành công đầu tiên sau một đợt lỗi đã được báo WARN ghi **một** dòng INFO, kèm số request đã cho qua không giới hạn từ khi đợt lỗi bắt đầu, để biết sự cố đã kết thúc:

  ```text
  INFO ... EdgeRateLimitGatewayFilterFactory : Rate limiter Redis recovered: failOpenDecisions=1342
  ```

  Redis chập chờn nhanh hơn khoảng 10 s chỉ sinh tối đa một dòng WARN và một dòng INFO mỗi khoảng.
- Health (`/actuator/health`, `liveness`, `readiness`) **không** kiểm Redis (`management.health.redis.enabled=false`) và vẫn `UP` khi Redis không tới được, dù rate limit đang bật hay tắt: một gateway mất Redis vẫn phục vụ được và không được bị rút khỏi vòng phục vụ. Theo dõi dòng WARN ở trên để biết limiter đang không hoạt động.

**Cờ tắt.** `GATEWAY_RATE_LIMIT_ENABLED=false` (`gateway.rate-limit.enabled`): `EdgeRateLimit` cho mọi request đi qua, gateway không mở kết nối Redis nào (lúc khởi động cũng như khi nhận request) và khởi động bình thường khi không có Redis. Mặc định là `true`.

**Trong Docker Compose.** Service `redis-edge` (`redis:7.4`) chỉ nằm trên mạng `edge` (mục 9.10), nên backend, PostgreSQL và Mailpit không phân giải được tên và không kết nối được tới nó; nó không publish cổng.

- Bắt buộc mật khẩu: `REDIS_EDGE_PASSWORD` trong `.env` (thiếu thì `docker compose` dừng ngay với `REDIS_EDGE_PASSWORD_required`). Compose cấp cùng giá trị cho `redis-edge` và cho gateway. Redis nhận mật khẩu qua shell của container (`--requirepass "$REDIS_EDGE_PASSWORD"`), healthcheck `redis-cli ping` đọc nó từ biến `REDISCLI_AUTH`, nên mật khẩu không xuất hiện trong dòng lệnh của `docker compose config`, `docker ps` hay healthcheck (vẫn thấy trong `docker inspect` như mọi biến môi trường).
- Không lưu đĩa (`--save ''`, `--appendonly no`): restart là mất mọi bucket, tức là mọi client bắt đầu lại với bucket đầy; không có gì cần giữ.
- `--maxmemory 64mb`, `--maxmemory-policy volatile-ttl`.
- Gateway nhận `REDIS_EDGE_HOST=redis-edge`, `REDIS_EDGE_PASSWORD`, `GATEWAY_RATE_LIMIT_ENABLED` (mặc định `true`), `REDIS_EDGE_TIMEOUT_MS` (mặc định `50`), và chỉ khởi động khi `redis-edge` đã `healthy` (`depends_on: condition: service_healthy`): lúc khởi động gateway **chờ** Redis, nên một `redis-edge` không bao giờ `healthy` giữ cả API ngừng (hỏng triển khai thì lộ ra ngay). Khi đã chạy, Redis dừng chỉ làm suy giảm: gateway vẫn phục vụ (fail-open) và vẫn `healthy`; Redis lên lại thì gateway tự kết nối lại, và nếu đợt lỗi đó đã được báo bằng dòng WARN thì ghi thêm dòng `Rate limiter Redis recovered` (đợt lỗi bắt đầu trong vòng 10 s sau một dòng WARN trước đó không có dòng WARN riêng, nên cũng không có dòng recovered riêng). Trong lúc Redis không tới được, thư viện Redis (Lettuce) tự ghi các dòng WARN khi thử kết nối lại, kèm tên host nội bộ và cổng (`redis-edge:6379`), không kèm mật khẩu; tần suất giảm dần theo backoff của nó.
- `GATEWAY_RATE_LIMIT_ENABLED=false` tắt rate limit nhưng **không** bỏ `depends_on` của `compose.yaml`: Compose vẫn khởi động `redis-edge`, vẫn chờ nó `healthy` và vẫn cần `REDIS_EDGE_PASSWORD`. File Compose như hiện tại không hỗ trợ chạy thiếu service `redis-edge`; muốn vậy phải tự bỏ `redis-edge` khỏi `depends_on` của gateway (ví dụ bằng một overlay riêng với `depends_on: !override`) và đặt `GATEWAY_RATE_LIMIT_ENABLED=false`.
- Trên Compose, mọi client gọi từ máy host qua cổng publish `8080` đến gateway với **cùng một** địa chỉ nguồn (địa chỉ bridge/proxy của Docker), nên chúng chia chung các bucket `ip` (giả định triển khai ở trên). Client là container trên mạng `edge` có địa chỉ riêng.

## 9.7. Mã lỗi

Lỗi do gateway sinh có cùng dạng với `ErrorResponse` của backend, nên client không cần biết lỗi đến từ tầng nào:

```json
{"timestamp":"2026-11-28T04:12:54.321Z","status":404,"error":"NOT_FOUND","message":"Request cannot be processed","path":"/api/unknown"}
```

Kèm `Content-Type: application/json` và `Cache-Control: no-store`.

| Tình huống | Status | `error` | `message` | Header thêm |
|---|---|---|---|---|
| Không khớp route | 404 | `NOT_FOUND` | `Request cannot be processed` | |
| Đường dẫn bị chặn | 400 | `INVALID_REQUEST` | `Request cannot be processed` | |
| Route bảo vệ thiếu token hoặc token không hợp lệ | 401 | `UNAUTHORIZED` | `Authentication is required` | `WWW-Authenticate: Bearer` |
| Body vượt hạn mức | 413 | `PAYLOAD_TOO_LARGE` | `Request body is too large` | |
| Origin không được phép (CORS) | 403 | `FORBIDDEN` | `Cross-origin request is not allowed` | |
| Sai `Content-Type` | 415 | `UNSUPPORTED_MEDIA_TYPE` | `Request cannot be processed` | |
| Vượt hạn mức rate limit | 429 | `RATE_LIMITED` | `Too many requests; please try again later` | `Retry-After: <giây>` (mục 9.6) |
| Backend không kết nối được | 503 | `UPSTREAM_UNAVAILABLE` | `Service is temporarily unavailable` | `Retry-After: 1` |
| Backend đóng kết nối, reset, hoặc trả phản hồi không đúng HTTP (status line sai, header quá dài) sau khi đã kết nối | 502 | `UPSTREAM_ERROR` | `Service returned an invalid response` | |
| Backend quá timeout | 504 | `UPSTREAM_TIMEOUT` | `Service did not respond in time` | |
| Lỗi khác trong gateway | 500 | `INTERNAL_ERROR` | `An internal error occurred` | |

- Body vượt hạn mức: nếu `Content-Length` khai báo lớn hơn hạn mức, gateway từ chối trước khi đọc body và không gọi backend. Nếu body không khai báo độ dài (chunked), gateway đếm byte khi chuyển tiếp và cắt ngay khi vượt; backend có thể đã thấy kết nối nhưng không bao giờ nhận trọn một request.
- `Content-Type` phải là `application/json` (cho phép tham số như `charset`) với `POST`, `PUT`, `PATCH`; `GET` và `DELETE` không cần.
- `502` khác `500`: `502 UPSTREAM_ERROR` nghĩa là gateway mất backend giữa chừng (backend đóng kết nối trước hoặc trong khi trả header, ví dụ khi backend khởi động lại). Không kèm `Retry-After`, vì request có thể đã được backend xử lý. Lỗi này ghi một dòng WARN gồm request ID và tên lớp exception, không có stack trace. `500 INTERNAL_ERROR` chỉ dành cho lỗi thật bên trong gateway và được ghi ERROR kèm stack trace.
- Nếu backend đã gửi header (kể cả `Set-Cookie`, `Content-Encoding`, `ETag`, `Location`) rồi mới hỏng trước byte body đầu tiên, lỗi gateway bỏ toàn bộ header đó. Client chỉ nhận body JSON chuẩn cùng các header của gateway. Riêng `Vary` và mọi header `Access-Control-*` đang có trên phản hồi lúc ghi lỗi thì được giữ: đó là header CORS do gateway đặt trước khi định tuyến, để trình duyệt vẫn đọc được status, `Retry-After` và `X-Request-Id` của lỗi.
- Cách phân biệt lỗi phía backend và phía client:
  - Lỗi xảy ra ngay trong lời gọi backend (gửi request, nhận header phản hồi) được `UpstreamFailureMarker`, một global filter đứng ngay trước `NettyRoutingFilter`, đánh dấu. Khoảng nó theo dõi cũng gồm các `HttpHeadersFilter` mà `NettyRoutingFilter` chạy trên header request và header phản hồi (`RemoveHopByHopHeadersFilter`, `ForwardedHeadersWriter`, `UpstreamCorsHeadersFilter`), nên một lỗi lập trình trong các filter đó cũng bị báo là `502` chứ không phải `500`. Lỗi đó, `PrematureCloseException` của Reactor Netty client, hoặc lỗi I/O sau khi đã định tuyến trong lúc client vẫn còn kết nối, cho ra `502`.
  - Nếu kết nối client đã đóng (ví dụ client reset khi gateway đang gửi phản hồi), gateway không trả gì và ghi access log `status=499 reason=CLIENT_ABORT`. Ghi thất bại xuống client luôn làm kênh client đóng, nên cách kiểm này là chắc chắn.
  - Mọi lỗi khác là lỗi của gateway (`500`).
- `message` cố định theo mã lỗi; body lỗi không bao giờ chứa địa chỉ backend, tên exception hay stack trace.
- Phản hồi của backend, kể cả lỗi như `503 SERVICE_BUSY` kèm `Retry-After`, đi qua nguyên vẹn và không bao giờ được retry; chỉ `GET` gặp lỗi kết nối trước khi có phản hồi mới được thử sang replica khác (mục 9.1).

## 9.8. Access log

Mỗi request một dòng, dạng `key=value`:

```text
INFO  ... AccessLogFilter : requestId=9f0c... method=GET path=/api/trips route=catalog-read status=200 durationMs=12
WARN  ... AccessLogFilter : requestId=1b7e... method=GET path=/api/unknown route=- status=404 durationMs=1 reason=NOT_FOUND
WARN  ... AccessLogFilter : requestId=4c2a... method=POST path=/api/auth/login route=auth-login status=429 durationMs=2 reason=RATE_LIMITED
```

- `path` không gồm query string; không ghi header hay body (token, `Idempotency-Key` không xuất hiện trong log). Mọi ký tự ngoài ASCII nhìn thấy được (0x21–0x7E) được ghi dạng `%XX` và `path` bị cắt ở 200 ký tự (thêm `...`), nên client không thể chèn dòng log giả.
- Request bị gateway từ chối hoặc gặp lỗi do gateway sinh ghi ở mức WARN, kèm `reason` là mã `error`. Phản hồi đã bắt đầu rồi mới hỏng (ví dụ body backend bị treo) cũng ghi WARN, với status đã gửi và `reason` tương ứng.
- Client ngắt kết nối trước khi nhận xong phản hồi: ghi INFO với `status=499 reason=CLIENT_ABORT`.
- Để giảm nhiễu, `application.yaml` hạ logger `reactor.netty.http.client.HttpClientConnect` (WARN kèm stack trace cho mỗi request upstream bị hủy, ví dụ body chunked vượt hạn mức) và `org.hibernate.validator.internal.metadata.aggregated.CascadingMetaDataBuilder` (cảnh báo `HV000271` lúc khởi động) xuống ERROR, và tắt `io.netty.resolver.dns.DnsServerAddressStreamProviders` (chỉ trên macOS: client Redis báo ERROR vì thiếu thư viện DNS native rồi tự dùng resolver của hệ thống).
- `requestId` trùng với `X-Request-Id` gửi backend và trả cho client, dùng để nối log hai tầng.

## 9.9. Biến môi trường

| Biến | Thuộc tính | Mặc định | Ý nghĩa |
|---|---|---|---|
| `BACKEND_URI` | `gateway.backend-uri` | `http://localhost:8085` | Địa chỉ nhóm backend mặc định; tên máy được phân giải thành một instance cho mỗi địa chỉ |
| `BACKEND_READ_URIS` | `gateway.backend.read-uris` | rỗng | Nhóm backend đọc, phân tách bằng dấu phẩy, phục vụ route có `backend-pool: read`. Rỗng: một nhóm phục vụ mọi route (mục 9.14) |
| `GATEWAY_PROXY_PROTOCOL` | `gateway.proxy-protocol` | `false` | `true`: cổng biên chỉ nhận kết nối mở đầu bằng header PROXY protocol (v1 hoặc v2) và lấy địa chỉ client từ đó. Chỉ bật khi gateway đứng sau load balancer TCP và không ai khác tới được cổng biên (mục 9.14) |
| `BACKEND_REFRESH_INTERVAL` | `gateway.backend.refresh-interval` | `2s` | Chu kỳ phân giải DNS và kiểm readiness các replica (mục 9.14) |
| `BACKEND_HEALTH_CHECK_ENABLED` / `_TIMEOUT` | `gateway.backend.health-check-*` | `true` / `1s` | Bật kiểm readiness; timeout mỗi lần kiểm |
| `BACKEND_UNHEALTHY_COOLDOWN` | `gateway.backend.unhealthy-cooldown` | `5s` | Thời gian nghỉ của replica vừa lỗi kết nối |
| `BACKEND_MAX_GET_ATTEMPTS` | `gateway.backend.max-get-attempts` | `3` | Số replica tối đa thử cho một `GET` |
| `BACKEND_CIRCUIT_BREAKER_ENABLED` | `gateway.backend.circuit-breaker-enabled` | `true` | Bật circuit breaker theo replica |
| `BACKEND_CIRCUIT_FAILURE_THRESHOLD` / `_OPEN_DURATION` | `gateway.backend.circuit-*` | `3` / `10s` | Số lỗi liên tiếp để mở breaker; thời gian mở |
| `CORS_ALLOWED_ORIGINS` | `gateway.cors.allowed-origins` | rỗng | Origin chính xác được gọi `/api/**` từ trình duyệt, phân tách bằng dấu phẩy, không wildcard |
| `GATEWAY_DOCS_ENABLED` | `gateway.docs-enabled` | `false` | Bật route `docs` (chỉ dùng ở dev) |
| `JWT_PUBLIC_KEY` | `gateway.jwt.public-key` | **bắt buộc** | Khóa công khai RSA (Base64 một dòng, X.509 DER) để kiểm chữ ký access token (mục 9.5) |
| `JWT_ISSUER` | `gateway.jwt.issuer` | `busbooking` | `iss` mong đợi; phải trùng `JWT_ISSUER` của backend |
| `GATEWAY_RATE_LIMIT_ENABLED` | `gateway.rate-limit.enabled` | `true` | Bật rate limit trên Redis (mục 9.6); `false` thì không dùng Redis |
| `REDIS_EDGE_HOST` | `spring.data.redis.host` | `localhost` | Redis của rate limit |
| `REDIS_EDGE_PORT` | `spring.data.redis.port` | `6379` | |
| `REDIS_EDGE_PASSWORD` | `spring.data.redis.password` | rỗng (không `AUTH`) | Mật khẩu Redis; không bao giờ xuất hiện trong log hay body lỗi |
| `REDIS_EDGE_TIMEOUT_MS` | `spring.data.redis.timeout` | `50` | Thời gian chờ Redis tối đa cho mỗi request (ms), quá thì fail-open |
| `GATEWAY_PORT` | `server.port` | `8080` | Cổng biên. Trong Compose nó không publish; `edge-lb` publish thay |
| `GATEWAY_MANAGEMENT_PORT` | `management.server.port` | `8081` | Cổng actuator, chỉ mở `health` (`/actuator/health`, `/liveness`, `/readiness`); không publish |
| `GATEWAY_TLS_PORT` | `server.port` | `8443` | Chỉ khi bật profile `tls` (mục 9.12): cổng biên HTTPS, thay cho `GATEWAY_PORT` |
| `GATEWAY_TLS_KEYSTORE` | `server.ssl.key-store` | không có | Chỉ khi bật profile `tls`, bắt buộc: đường dẫn file keystore PKCS12 |
| `GATEWAY_TLS_KEYSTORE_PASSWORD` | `server.ssl.key-store-password` | không có | Chỉ khi bật profile `tls`, bắt buộc: mật khẩu keystore |
| `GATEWAY_TLS_KEYSTORE_FILE` | (chỉ Compose) | `./.certs/gateway.p12` | Chỉ `compose.tls.yaml`: đường dẫn keystore trên máy host, mount chỉ đọc vào container |
| `GATEWAY_HSTS_MAX_AGE_SECONDS` | `gateway.tls.hsts-max-age-seconds` | `31536000` (1 năm; `0` trong `compose.tls.yaml`) | `max-age` của HSTS, chỉ có tác dụng với kết nối TLS (mục 9.12). `0` = không gửi HSTS. Số âm hoặc không phải số thì gateway không khởi động |

Timeout kết nối TCP tới Redis cố định 1 s (`spring.data.redis.connect-timeout`).

Trên cổng biên, `/actuator/**` trả `404` như mọi đường dẫn không có route.

## 9.10. Mạng trong Docker Compose

`compose.yaml` chạy hai gateway sau `edge-lb` và trước hai nhóm backend. `edge-lb` là service **duy nhất** publish cổng ra máy (`8080:8080`; khi chạy kèm `compose.tls.yaml` là `8443:8443`, xem mục 9.12):

| Mạng | Loại | Thành viên | Vai trò |
|---|---|---|---|
| `edge` | bridge thường | `edge-lb` | Phía công khai; cổng `8080` publish qua mạng này |
| `gw` | `internal` | `edge-lb`, `gateway`, `gateway-2`, `redis-edge` | `edge-lb` chuyển kết nối tới hai gateway; gateway gọi Redis của rate limit (`redis-edge:6379`, có mật khẩu, không publish) |
| `app` | `internal`, subnet `172.28.10.0/24` | `gateway` (địa chỉ cố định `172.28.10.10`), `gateway-2` (`172.28.10.11`), `backend`, `backend-read` | Gateway gọi hai nhóm backend (`BACKEND_URI=http://backend:8085`, `BACKEND_READ_URIS=http://backend-read:8085`) |
| `data` | `internal` | `backend`, `backend-read`, `migrate`, `worker`, `postgres`, `redis-app`, `rabbitmq`, `mailpit` | Backend gọi PostgreSQL, cache, hàng đợi và SMTP |

- Gateway, backend, PostgreSQL và Mailpit không publish cổng nào; từ máy host và từ mạng `edge` đều không tới được chúng. Mạng `internal` cũng không có đường ra Internet.
- `redis-edge` cũng không publish cổng, và vì chỉ ở mạng `gw` nên client ở mạng `edge`, backend, PostgreSQL, Mailpit đều không tới được nó (mục 9.6). Gateway vẫn không ở mạng `data`.
- Backend chạy với `FORWARD_HEADERS_STRATEGY=native` và `TRUSTED_PROXY_REGEX=172\.28\.10\.1[01]`: Tomcat chỉ lấy địa chỉ client từ `X-Forwarded-For` khi kết nối tới từ đúng địa chỉ của một trong hai gateway. Mạng `app` chỉ tự cấp địa chỉ trong `172.28.10.128/25` (`ip_range`), nên không container nào khác nhận được địa chỉ của gateway. Vì gateway luôn ghi `X-Forwarded-For` bằng địa chỉ client mà `edge-lb` báo qua PROXY protocol, rate limit đăng nhập của backend đếm theo từng client chứ không gộp mọi request vào địa chỉ của gateway hay của load balancer, và client không đổi được khóa đếm bằng cách tự gửi `X-Forwarded-For`.
- Khóa JWT: Compose cấp `JWT_PUBLIC_KEY` (bắt buộc, `docker compose` dừng ngay nếu thiếu) **chỉ** cho `gateway` và `JWT_PRIVATE_KEY` **chỉ** cho `backend`; cả hai nhận cùng `JWT_ISSUER` (mặc định `busbooking`). Hai khóa phải từ cùng một cặp (mục 9.5).
- Backend nhận `SPRING_MAIL_HOST=mailpit` (profile `dev` cố định `spring.mail.host=localhost`, biến môi trường này ghi đè), nên email OTP tới Mailpit trong mạng `data`. Compose bật `AUTH_VERIFICATION_ASYNC_OUTBOX=true`: backend chỉ ghi outbox, `worker` (cũng nhận `SPRING_MAIL_HOST=mailpit`) mới gửi email.
- Container gateway chạy UID `10001`, `read_only: true` với `tmpfs` tại `/tmp` (`size=64m,mode=1777,noexec,nosuid`; JVM và Netty chỉ ghi file tạm ở đó). Healthcheck lấy từ `HEALTHCHECK` của image (cổng quản trị `8081`, không publish); gateway khởi động sau khi backend và `redis-edge` `healthy`.
- `compose.dev.yaml` (chỉ dùng khi chỉ định rõ bằng `-f`) mở lại `5435`, `8026`, `8086` trên `127.0.0.1` cho phát triển local và bỏ sự cô lập này; xem mục 6.4.

`scripts/smoke/compose-smoke.sh` dựng toàn bộ stack trong một project Compose riêng với secret sinh ngẫu nhiên rồi kiểm: API qua `edge-lb` và gateway trả `200`; chỉ `edge-lb` publish cổng; `/actuator/health` qua cổng biên trả `404`; từ mạng `edge` chỉ tới được `edge-lb`, không tới được hai gateway, hai nhóm backend và `postgres:5432`; gateway từ chối HTTP thường không có header PROXY (mục 9.14); 10 lần đăng nhập sai từ host trả `401`, lần thứ 11 trả `429` dù mỗi lần gửi một `X-Forwarded-For` khác; ngay sau đó một client khác trên mạng `edge` vẫn đăng nhập được (không `429`); cả hai gateway chạy UID `10001` với hệ thống tệp gốc chỉ đọc. Phần rate limit (thêm một mật khẩu Redis ngẫu nhiên, nằm trong danh sách che khi in log): 200 `GET /api/trips` gửi **đồng thời** từ host (để kết quả không phụ thuộc tốc độ máy chạy: catalog nạp lại 20 request mỗi giây) có ít nhất 40 lần `200` và ít nhất một `429` `RATE_LIMITED` kèm `Retry-After`; dừng `redis-edge` thì `GET /api/trips` vẫn `200` trong vòng 2 s, gateway vẫn `UP` và log gateway có thêm một dòng WARN fail-open **mới** (so với số dòng đếm ngay trước khi dừng, nên dòng cũ, ví dụ của kết nối nguội lúc khởi động, không tính; nếu 15 s trước đó đã có WARN thì script chờ hết khoảng chặn 10 s); khởi động lại thì phải có thêm một dòng `Rate limiter Redis recovered` mới **và** 100 request đồng thời phải nhận ít nhất một `429`, tức là limiter thật sự hoạt động lại; `redis-edge` chỉ ở mạng `gw`, không publish cổng, từ chối lệnh khi thiếu mật khẩu, và backend không phân giải được tên cũng không kết nối được tới địa chỉ của nó. Lần đăng nhập thứ 11 từ host bây giờ thường bị **gateway** trả `429` (`Retry-After: 6`, request không tới backend), vì hai tầng cùng cho 10 lần mỗi phút và gateway thấy trước; script ghi rõ tầng nào trả lời (đọc access log của gateway). Script sinh một cặp khóa RSA (khóa bí mật chỉ cho backend, khóa công khai chỉ cho gateway) và kiểm cả hành trình có xác thực qua gateway, chạy trước các bước đăng nhập sai để không bị quota đăng nhập chặn: đăng ký tài khoản mới, đọc OTP từ API của Mailpit bằng `docker compose exec` (Mailpit chỉ ở mạng `data`; image có `wget` của busybox), xác minh email, đăng nhập, `GET /api/users/me` với token trả `200`; cùng token sửa một ký tự ở giữa chữ ký trả `401`; không token trả `401`. Với hai `401` này, script kiểm body là lỗi chuẩn của gateway và access log gateway có dòng `reason=UNAUTHORIZED` của đúng `X-Request-Id`, tức là request bị chặn ở biên. Script luôn gỡ project của nó (`down -v`) khi kết thúc. CI chạy script này trong job `compose-smoke`.

```bash
./scripts/smoke/compose-smoke.sh                                   # project mặc định busbooking-smoke
COMPOSE_PROJECT=my-smoke ./scripts/smoke/compose-smoke.sh          # project khác
```

Script cần cổng `8080` trống, và không chạy song song với stack Compose mặc định (trùng `container_name` và subnet `172.28.10.0/24`).

## 9.11. Chạy local

Chạy backend như hướng dẫn ở mục 6 (mặc định cổng `8085`), rồi chạy gateway từ thư mục gốc repository. Test của gateway không cần PostgreSQL nhưng cần Docker: các test rate limit dựng Redis thật (`redis:7.4`) bằng Testcontainers. Các lớp test khác chạy với `gateway.rate-limit.enabled=false` (`gateway/src/test/resources/config/application.yaml`).

```bash
./mvnw -B -ntp -f gateway/pom.xml verify          # build và chạy test của gateway (cần Docker, không cần PostgreSQL)
docker run --rm -d --name redis-edge -p 127.0.0.1:6379:6379 redis:7.4   # Redis cho rate limit, hoặc đặt GATEWAY_RATE_LIMIT_ENABLED=false
export JWT_PUBLIC_KEY=...                           # nửa công khai của JWT_PRIVATE_KEY của backend (mục 9.5)
BACKEND_URI=http://localhost:8085 java -jar gateway/target/busbooking-gateway-0.0.1-SNAPSHOT.jar
curl -i http://localhost:8080/api/trips
curl -i http://localhost:8081/actuator/health
```

Trên Windows PowerShell:

```powershell
.\mvnw.cmd -B -ntp -f gateway/pom.xml verify
$env:JWT_PUBLIC_KEY = "..."   # nửa công khai của JWT_PRIVATE_KEY của backend (mục 9.5)
$env:BACKEND_URI = "http://localhost:8085"; java -jar gateway\target\busbooking-gateway-0.0.1-SNAPSHOT.jar
```

Trong `compose.yaml` gateway đã chạy sẵn ở cổng `8080`. Muốn chạy gateway từ mã nguồn trên máy với backend của Compose, khởi động Compose kèm `compose.dev.yaml` (backend ở cổng `8086`, mục 6.4), dừng service `gateway` của Compose để giải phóng cổng `8080`, rồi đặt `BACKEND_URI=http://localhost:8086` và `JWT_PUBLIC_KEY` là nửa công khai của `JWT_PRIVATE_KEY` trong `.env`. Muốn mở Swagger UI qua gateway thì đặt thêm `GATEWAY_DOCS_ENABLED=true` (backend cũng phải bật `API_DOCS_ENABLED`).

Image Docker:

```bash
docker build -t busbooking-gateway gateway
docker run --rm -p 8080:8080 -e BACKEND_URI=http://host.docker.internal:8085 -e JWT_PUBLIC_KEY -e GATEWAY_RATE_LIMIT_ENABLED=false busbooking-gateway
```

Lệnh trên tắt rate limit vì container không có Redis: nếu để mặc định (`true`), gateway vẫn chạy nhưng mọi request fail-open và log báo Redis không tới được. Muốn thử rate limit thì bỏ `GATEWAY_RATE_LIMIT_ENABLED=false` và trỏ `REDIS_EDGE_HOST` (và `REDIS_EDGE_PASSWORD` nếu có) tới một Redis mà container tới được. Lưu ý: qua Docker Desktop, mọi client đều mang cùng một địa chỉ nguồn (xem giả định triển khai ở mục 9.6).

Image chạy bằng user `10001`, healthcheck gọi `http://localhost:8081/actuator/health/liveness`. CI có job `gateway` chạy test của gateway, job `compose-smoke` chạy `scripts/smoke/compose-smoke.sh` và job `docker` build thêm image `<IMAGE_NAME>-gateway`.

## 9.12. TLS (profile `tls`)

Mặc định gateway nghe HTTP ở cổng `8080` và không gửi HSTS. Bật profile `tls` (`SPRING_PROFILES_ACTIVE=tls`, file `gateway/src/main/resources/application-tls.yaml`) để gateway kết thúc TLS ở cổng biên:

| Thuộc tính | Giá trị |
|---|---|
| `server.port` | `${GATEWAY_TLS_PORT:8443}` |
| `server.ssl.key-store` | `${GATEWAY_TLS_KEYSTORE}` (không có mặc định) |
| `server.ssl.key-store-password` | `${GATEWAY_TLS_KEYSTORE_PASSWORD}` (không có mặc định) |
| `server.ssl.key-store-type` | `PKCS12` |
| `server.ssl.enabled-protocols` | `TLSv1.3`, `TLSv1.2` (TLS 1.1 trở xuống bị từ chối) |
| `management.server.ssl.enabled` | `false`: cổng quản trị (health) **vẫn là HTTP thường**; nếu không đặt, Spring Boot cho cổng quản trị kế thừa `server.ssl` và healthcheck qua HTTP sẽ hỏng |

Không có keystore, chứng chỉ, khóa hay mật khẩu nào nằm trong repository. Không có profile `tls` thì các biến này không được đọc. Khi bật profile mà cấu hình sai, gateway không khởi động và log có các dòng sau để nhận ra nguyên nhân:

| Tình huống | Dòng cuối chuỗi `Caused by` |
|---|---|
| Thiếu `GATEWAY_TLS_KEYSTORE` | `java.io.FileNotFoundException: ${GATEWAY_TLS_KEYSTORE}` (kèm `Unable to create key store: Could not load store from '${GATEWAY_TLS_KEYSTORE}'`; chuỗi `${...}` chưa được thay chính là dấu hiệu thiếu biến) |
| Sai mật khẩu keystore | `java.io.IOException: keystore password was incorrect` (kèm `Could not load store from '<đường dẫn>'`); mật khẩu không bao giờ xuất hiện trong log |
| `GATEWAY_HSTS_MAX_AGE_SECONDS` âm | `gateway.tls.hsts-max-age-seconds must be 0 or a positive number of seconds (0 turns HSTS off), but was -5` |
| `GATEWAY_HSTS_MAX_AGE_SECONDS` không phải số | `Failed to bind properties under 'gateway.tls.hsts-max-age-seconds' to long ... NumberFormatException: For input string: "abc"` |

**Với request tới qua HTTPS:**

- Backend nhận `X-Forwarded-Proto: https`; qua HTTP thường là `http`. Giá trị lấy từ chính kết nối (Reactor Netty có SSL handler trên kênh, tức `ServerHttpRequest.getSslInfo() != null`), không bao giờ từ header của client: client gửi `X-Forwarded-Proto: http` qua HTTPS vẫn thấy backend nhận `https`.
- Phản hồi có đúng một `Strict-Transport-Security: max-age=<giây>; includeSubDomains` (mặc định `max-age=31536000`; xem `GATEWAY_HSTS_MAX_AGE_SECONDS` bên dưới), kể cả `404` và các lỗi mức thấp do `LowLevelErrorResponder` thay thế. Header này được đặt đè, không nối: backend nhận `https` nên Spring Security của nó cũng gửi HSTS, và client chỉ được thấy giá trị của gateway.

**HSTS và những gì nó kéo theo.** HSTS gắn với **tên máy**, không gắn với cổng, và gateway luôn gửi kèm `includeSubDomains`; `preload` được cố ý **không** gửi. Hệ quả:

- Trên môi trường thật: sau khi trình duyệt thấy header này một lần, nó ép HTTPS cho cả tên miền và **mọi tên miền con** trong suốt `max-age` (mặc định 1 năm), và rất khó gỡ (phải chờ hết hạn hoặc từng người dùng tự xóa mục HSTS). Khi triển khai lần đầu hãy bắt đầu bằng giá trị nhỏ (ví dụ `GATEWAY_HSTS_MAX_AGE_SECONDS=300`), kiểm tra mọi tên miền con đều phục vụ được HTTPS rồi mới tăng dần.
- Trên máy dev (`localhost`, chứng chỉ tự ký): sau khi trình duyệt vào `https://localhost:8443` một lần, nó sẽ ép HTTPS cho `http://localhost:8080`, các cổng dev của backend và mọi `*.localhost` trong một năm. Vì vậy khi chạy local hãy đặt `GATEWAY_HSTS_MAX_AGE_SECONDS=0`: gateway không gửi HSTS (không gửi `max-age=0`) và vẫn xóa HSTS do backend gửi. Overlay Compose TLS (`compose.tls.yaml`) đã đặt sẵn giá trị này (mặc định `0`, mục 9.12).
- Đằng sau một load balancer kết thúc TLS thì gateway chỉ thấy HTTP thường (và `X-Forwarded-Proto` do client gửi luôn bị bỏ), nên gateway **không** gửi HSTS; khi đó phải đặt HSTS ở load balancer.

**Sinh chứng chỉ tự ký cho máy dev:**

```bash
read -rs GATEWAY_TLS_KEYSTORE_PASSWORD; export GATEWAY_TLS_KEYSTORE_PASSWORD   # nhập mật khẩu, ít nhất 6 ký tự; không lưu vào lịch sử shell
scripts/ops/generate-dev-cert.sh            # ghi .certs/gateway.p12 (quyền 0600); --force để ghi đè
scripts/ops/generate-dev-cert.sh --force --container-readable   # quyền 0644, chỉ cho dev: khi mount file vào container
```

Script không in mật khẩu. `--container-readable` cần khi `.certs/gateway.p12` được bind-mount vào container gateway: container chạy bằng UID `10001`, không phải chủ file trên máy host, nên với quyền `0600` nó không đọc được keystore. Không có cờ này quyền file luôn là `0600`.

Script chạy được từ thư mục nào cũng được, ghi vào `.certs/` ở thư mục gốc repository (đã nằm trong `.gitignore`): RSA 2048, hạn 30 ngày, `CN=localhost`, SAN `dns:localhost,ip:127.0.0.1`. Mật khẩu được `keytool` đọc từ biến môi trường (`-storepass:env`), không nằm trên dòng lệnh. Script từ chối ghi đè keystore đã có nếu không có `--force`. Chỉ dùng cho phát triển.

Chạy gateway qua HTTPS (lệnh dưới dùng `GATEWAY_TLS_KEYSTORE_PASSWORD` đã `export` ở trên, nên phải chạy trong cùng shell đó):

```bash
SPRING_PROFILES_ACTIVE=tls GATEWAY_TLS_KEYSTORE="$PWD/.certs/gateway.p12" GATEWAY_HSTS_MAX_AGE_SECONDS=0 \
  BACKEND_URI=http://localhost:8085 java -jar gateway/target/busbooking-gateway-0.0.1-SNAPSHOT.jar
curl -ik https://localhost:8443/api/trips        # -k vì chứng chỉ tự ký; bỏ GATEWAY_HSTS_MAX_AGE_SECONDS=0 thì phản hồi có Strict-Transport-Security
curl -i http://localhost:8081/actuator/health    # cổng quản trị vẫn là HTTP
```

**Chạy bằng Docker Compose (`compose.tls.yaml`).** Overlay này chỉ dùng khi chỉ định rõ bằng `-f` (Compose không tự nạp). Gateway chạy với profile `tls`, mount keystore chỉ đọc vào `/etc/gateway/tls/gateway.p12`, và publish `8443:8443` **thay cho** `8080:8080` (overlay dùng thẻ `!override` để thay chứ không nối thêm vào danh sách `ports` của `compose.yaml`), nên cổng `8080` không được publish ở chế độ này:

```bash
read -rs GATEWAY_TLS_KEYSTORE_PASSWORD; export GATEWAY_TLS_KEYSTORE_PASSWORD   # mọi lệnh dưới, kể cả down, cần biến này trong shell (hoặc trong .env)
scripts/ops/generate-dev-cert.sh --container-readable                              # ghi .certs/gateway.p12 (0644)
docker compose -f compose.yaml -f compose.tls.yaml up -d --build
curl -ik https://localhost:8443/api/trips                                      # -k vì chứng chỉ tự ký
docker compose -f compose.yaml -f compose.tls.yaml down                        # dùng đúng hai file đó; thêm -v để xóa cả volume dữ liệu
```

- Yêu cầu Docker Compose từ **2.24.4 trở lên**: thẻ `!override` trong `compose.tls.yaml` không được các bản cũ hơn chấp nhận (bản đã kiểm chứng: 5.7.0).
- `GATEWAY_TLS_KEYSTORE_PASSWORD` bắt buộc: Compose nội suy biến này ở **mọi** lệnh con (`ps`, `logs`, `down` cũng vậy), nên tất cả lệnh sau khi bật overlay, kể cả `down`, phải có biến trong shell hoặc trong `.env`. Thiếu thì `docker compose ... config` báo `required variable GATEWAY_TLS_KEYSTORE_PASSWORD is missing a value`. Compose đọc được biến này từ `.env` ở thư mục gốc (cùng quy ước với các biến khác, xem `.env.docker.example`), nhưng `scripts/ops/generate-dev-cert.sh` chỉ đọc biến môi trường của shell: dùng cùng một giá trị cho cả hai và `export` trước khi chạy script.
- `GATEWAY_TLS_KEYSTORE_FILE` (mặc định `./.certs/gateway.p12`) là đường dẫn trên máy host của keystore. Thiếu file thì `up` báo lỗi mount (overlay đặt `create_host_path: false`, không tự tạo một thư mục giả).
- Container gateway chạy UID `10001` với hệ thống tệp gốc chỉ đọc nên file mount phải đọc được bởi UID đó: sinh keystore dev bằng `scripts/ops/generate-dev-cert.sh --container-readable` (quyền `0644`; chỉ dùng cho dev). Với quyền mặc định `0600`, trên Linux (bind mount giữ nguyên chủ file của máy host) UID `10001` không đọc được keystore: gateway thoát ngay khi khởi động với mã 1 và log `Caused by: java.nio.file.AccessDeniedException: /etc/gateway/tls/gateway.p12` (dưới `Unable to create key store: Could not load store from ...`); do `restart: unless-stopped` container sẽ khởi động lại liên tục. Docker Desktop trên macOS ánh xạ chủ file nên `0600` vẫn đọc được ở đó, nhưng hãy luôn dùng `--container-readable` để cùng một lệnh chạy được ở mọi nơi.
- `GATEWAY_HSTS_MAX_AGE_SECONDS` mặc định là `0` trong overlay (không gửi HSTS): chứng chỉ tự ký trên `localhost`, và HSTS gắn với tên máy chứ không gắn với cổng, nên trình duyệt thấy một lần sẽ ép HTTPS cho mọi cổng `localhost` khác trong cả `max-age`. Muốn bật, đặt một giá trị dương trong `.env` (ví dụ `GATEWAY_HSTS_MAX_AGE_SECONDS=300`) và chỉ dùng với tên miền thật, chứng chỉ thật.
- `HEALTHCHECK` của image gọi `http://localhost:8081/actuator/health/liveness` bằng HTTP thường; cổng quản trị không bị profile `tls` đổi (`management.server.ssl.enabled=false`), nên overlay không ảnh hưởng healthcheck.
- Có thể thêm `compose.dev.yaml` làm file `-f` thứ ba (`-f compose.yaml -f compose.tls.yaml -f compose.dev.yaml`): hai overlay không đụng nhau, và cũng áp dụng cùng danh sách ba file cho `ps`, `logs`, `down`.

**Client gửi HTTP thường vào cổng TLS** thì không bao giờ nhận được `2xx`: gateway đọc các byte đầu như một TLS record, thấy không phải TLS và đóng kết nối mà không gửi byte nào, request không tới backend. Client thấy kết nối bị đóng trống: `curl http://localhost:8443/api/trips` thoát với mã 52 (`Empty reply from server`), client Java báo `IOException` (`HTTP/1.1 header parser received no bytes`). Gateway không chuyển hướng `http` sang `https` và cũng không mở cổng HTTP thứ hai.

**Kiểm TLS 1.1 bị từ chối.** JDK hiện đại đã đưa TLSv1.1 vào `jdk.tls.disabledAlgorithms`, nên client Java không thể chào TLSv1.1 nếu không nới thuộc tính bảo mật cho cả JVM. Test `tls11IsRefused` vì vậy không đổi cấu hình JVM mà kiểm: giao thức bật trên server (thuộc tính đã bind và `SSLEngine` của server Netty đang chạy) đúng là `TLSv1.3`, `TLSv1.2` (đây mới là phần bảo vệ cấu hình); một `ClientHello` TLSv1.1 dựng tay bị trả lời bằng TLS alert, còn đúng các byte đó với phiên bản TLSv1.2 được trả lời bằng `ServerHello`; và test `tls12AndTls13ClientsBothConnect` xác nhận client chỉ TLSv1.2 và client chỉ TLSv1.3 đều kết nối được.

Test `TlsProfileIntegrationTest` sinh keystore tạm bằng `keytool` của JDK đang chạy test, với mật khẩu ngẫu nhiên; client trong test chỉ tin đúng chứng chỉ đó và chỉ trong lớp test này.

## 9.13. Những gì chưa có

Mọi hạng mục của đợt 2 đã có (danh sách trắng route, làm sạch request, CORS, kiểm JWT ở biên, cô lập mạng, rate limit trên Redis, profile TLS tùy chọn). Ngoài phạm vi đợt 2 (chưa làm): `kid`/JWKS và xoay khóa; refresh token; header HMAC chống đi vòng; giới hạn route `admin` theo mạng; kiểm hình dạng body ở biên; Gateway Aggregation; rate limit tầng L2 (theo tài khoản, cần Redis của ứng dụng) và L3 (throttle toàn cục); giới hạn số request đồng thời; danh sách IP chặn.

**Giới hạn đã biết** (hành vi hiện tại, kèm hướng xử lý dự kiến):

- **`Connection: close` kèm body bị từ chối trước khi đọc.** Client gửi `Connection: close` cùng một body mà gateway từ chối trước khi đọc hết (`413`, `415`, `401`, `429`, `403`, `404`) có thể nhận TCP reset thay vì body lỗi JSON: gateway đóng kết nối ngay sau phản hồi, các byte body chưa đọc còn trong bộ đệm làm kernel gửi reset, và reset có thể hủy phản hồi trước khi client đọc được. Client giữ kết nối (trình duyệt, đa số thư viện HTTP) không bị ảnh hưởng. Bị ảnh hưởng: proxy HTTP/1.0 hoặc proxy gửi `Connection: close` đặt trước gateway (ví dụ nginx với cấu hình upstream mặc định). Dự kiến: đóng kết nối có chờ (lingering close) trong thời gian giới hạn.
- **Không có hạn chót tổng cho việc nhận request.** Body gửi nhỏ giọt hoặc header gửi từng chút không bị cắt miễn là không im lặng quá 30 s (`server.netty.idle-timeout` chỉ đo khoảng im lặng). Dự kiến: timeout đọc request/tổng thời gian request ở server Netty.
- **Body phản hồi sai định dạng từ backend.** Backend gửi header hợp lệ rồi body sai khung (ví dụ chunk sai) bị báo `500 INTERNAL_ERROR` thay vì `502 UPSTREAM_ERROR`. Dự kiến: đánh dấu cả lỗi đọc body phản hồi là lỗi upstream.
- **Client reset giữa body.** Trong một khoảng race hẹp, client reset khi đang gửi body có thể được ghi access log là `UPSTREAM_ERROR` thay vì `CLIENT_ABORT`. Dự kiến: phân loại theo trạng thái kênh client tại thời điểm lỗi.
- **Khóa `ip` cần địa chỉ client thật** (mục 9.6). Sau một load balancer TCP nói PROXY protocol (như `edge-lb`, mục 9.14) gateway lấy được địa chỉ đó. Sau một proxy HTTP chỉ gửi `X-Forwarded-For` thì chưa: mọi client chung một bucket. Dự kiến: đọc địa chỉ client từ header của proxy tin cậy.
- **`edge-lb` chưa có địa chỉ ảo.** Stack HA (`compose.ha.yaml`) thêm `edge-lb-2` ở cổng riêng `127.0.0.1:8082`, nhưng chưa có VIP chung: file `deploy/edge-lb/keepalived-*.conf` có sẵn nhưng Compose chưa chạy keepalived, nên client phải tự đổi sang cổng dự phòng. Trên hạ tầng thật vai trò này thuộc về load balancer của nền tảng (hoặc hai HAProxy với keepalived/VIP).
- **Khóa IPv6 khác nhau giữa hai lớp limiter.** Khi Redis lỗi (fail-open), chỉ còn limiter của backend cho 4 endpoint auth; limiter này khóa IPv6 theo **cả địa chỉ**, trong khi gateway khóa theo **/64**, nên trong lúc Redis lỗi một client IPv6 đổi địa chỉ trong /64 của mình sẽ né được lớp backend. Dự kiến: thống nhất khóa /64 ở backend.

## 9.14. Load balancer biên và hai nhóm backend

Hai thay đổi này nhằm vào hai điểm yếu mà phép đo hiệu năng Pha 2 chỉ ra ([`results/performance.md`](results/performance.md)): gateway là điểm duy nhất mọi request đi qua, và tìm chuyến dùng chung replica với đặt vé.

### Load balancer biên (`edge-lb`)

`edge-lb` là HAProxy 3.0 chạy ở chế độ TCP (`deploy/edge-lb/haproxy.cfg`). Nó chỉ chuyển kết nối: không giải mã TLS, không đọc HTTP, không định tuyến. Mọi quy tắc ở biên (route, JWT, rate limit, CORS, giới hạn body, dạng lỗi) vẫn nằm ở gateway và giống hệt nhau trên cả hai instance.

- **Chọn gateway:** kết nối mới tới gateway đang có ít kết nối nhất (`leastconn`).
- **Kiểm tra sức khỏe:** mỗi giây gọi `GET /actuator/health/readiness` trên cổng quản trị `8081` của từng gateway; hai lần hỏng liên tiếp thì loại khỏi vòng, hai lần đạt thì đưa lại.
- **Gateway vừa chết:** kết nối không mở được tới gateway đã chọn được mở lại tới gateway kia sau tối đa 1 s (`timeout connect 1s`, `option redispatch 1`). Request đang chạy dở trên gateway chết thì mất; client phải gửi lại.
- **Địa chỉ client:** `edge-lb` gửi địa chỉ client trong header PROXY protocol v2 (`send-proxy-v2`). Gateway chạy với `GATEWAY_PROXY_PROTOCOL=true`: cổng biên **chỉ** nhận kết nối có header này và đóng mọi kết nối khác, nên địa chỉ client mà gateway dùng (khóa `ip` của rate limit, access log, `X-Forwarded-For` gửi backend) luôn là địa chỉ `edge-lb` báo. Cổng quản trị `8081` không dùng PROXY protocol.
- **Rate limit không nhân đôi:** hai gateway đếm trên cùng `redis-edge`, nên hạn mức của một client vẫn như khi có một gateway.
- **TLS:** với `compose.tls.yaml`, `edge-lb` publish `8443` và chuyển nguyên kết nối TLS; gateway vẫn là nơi kết thúc TLS (mục 9.12).
- **Sức khỏe của chính nó:** container `edge-lb` báo `healthy` khi còn ít nhất một gateway trong vòng.

Chạy một gateway: `GATEWAY_2_REPLICAS=0` (khi đó `edge-lb` coi `gateway-2` là hỏng).

### Hai nhóm backend

`backend` và `backend-read` chạy cùng một image với cùng cấu hình, mỗi nhóm mặc định hai replica (`BACKEND_REPLICAS`, `BACKEND_READ_REPLICAS`).

| Nhóm | Service | Route |
|---|---|---|
| đọc (`read`) | `backend-read` | `catalog-read`: `GET /api/trips`, `/api/trips/{id}`, `/api/locations` |
| mặc định | `backend` | mọi route còn lại: đăng ký, đăng nhập, tài khoản, đặt và hủy vé, quản trị |

- Mỗi nhóm có danh sách instance, trạng thái sức khỏe và vòng tròn riêng (`BackendPools`, `BackendRegistry`). Failover `GET` chỉ diễn ra **trong** một nhóm.
- **Health check và circuit breaker** (mỗi replica một trạng thái riêng):
  - Mỗi 2 s gateway phân giải lại DNS và gọi `/actuator/health/readiness` của từng replica (timeout 1 s); replica chưa sẵn sàng bị bỏ qua.
  - Lỗi kết nối: replica bị nghỉ 5 s; nếu là `GET` thì thử replica khác, tối đa 3 lần.
  - Lỗi kết nối hoặc timeout 3 lần liên tiếp: breaker **mở** 10 s, replica không nhận request. Hết 10 s cho đúng 1 request thử (**nửa mở**); thành công thì **đóng** lại.
  - Mọi replica của nhóm đều đang mở breaker: trả `503 UPSTREAM_UNAVAILABLE` ngay, không chờ timeout.
- **Không mượn nhóm kia.** Khi cả nhóm đọc hỏng, route catalog trả `503 UPSTREAM_UNAVAILABLE` còn đặt vé vẫn chạy; khi nhóm mặc định hỏng thì ngược lại. Đây là chủ ý: nếu cho mượn, một đợt tìm kiếm làm sập nhóm đọc sẽ tràn sang và kéo theo đặt vé.
- Hai nhóm tách CPU, thread và pool kết nối database của nhau. Chúng **vẫn dùng chung** PostgreSQL, `redis-app` và hai gateway.
- Chạy một nhóm cho mọi route: `BACKEND_READ_URIS=` (rỗng) cùng `BACKEND_READ_REPLICAS=0`.
- Migration Flyway do job `migrate` chạy; `backend` và `backend-read` khởi động song song sau khi job này xong.

`scripts/smoke/compose-availability.sh` kiểm các hành vi này trên stack thật: dừng một replica của từng nhóm (10/10 request vẫn `200`), dừng cả nhóm đọc (catalog `503` trong 4 s, `/api/auth/me` vẫn `200`), dừng cả nhóm mặc định (ngược lại), dừng lần lượt từng gateway (15/15 request vẫn `200`, gateway khởi động lại quay về vòng), và dừng cả hai gateway.
