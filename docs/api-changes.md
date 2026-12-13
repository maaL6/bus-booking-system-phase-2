# Thay đổi hợp đồng API so với Pha 1

Hợp đồng gốc: [`phase1/04-api-design.md`](phase1/04-api-design.md). Đặc tả hiện tại: [`openapi.json`](openapi.json)
(test `OpenApiContractIntegrationTest` và test của gateway đọc file này). Chi tiết hành vi ở biên (route, rate
limit, CORS, mã lỗi của gateway): [`api-gateway.md`](api-gateway.md).

## 1. Địa chỉ và xác thực

| | Pha 1 | Hiện tại |
|---|---|---|
| Base URL khi chạy Compose | `http://localhost:8086/api` (thẳng backend) | `http://localhost:8080/api` qua `edge-lb` và gateway; `https://localhost:8443/api` với `compose.tls.yaml` |
| Swagger UI | Mở qua cổng backend | Gateway không định tuyến tài liệu API; mở qua `8086` khi chạy kèm `compose.dev.yaml` |
| JWT | HS256, secret dùng chung (`JWT_SECRET`) | RS256: backend ký bằng `JWT_PRIVATE_KEY`, gateway kiểm bằng `JWT_PUBLIC_KEY`. Chỉ chấp nhận `RS256`; token HS256 cũ bị từ chối `401`, người dùng phải đăng nhập lại |
| Kiểm token | Backend | Gateway kiểm trước trên các route cần đăng nhập và trả `401` ngay ở biên; backend vẫn kiểm lại |

## 2. Phân trang

Bốn API danh sách giờ trả một trang thay vì cả mảng: `GET /api/trips`, `GET /api/users/me/bookings`,
`GET /api/admin/trips`, `GET /api/admin/bookings`. Danh sách danh mục quản trị (địa điểm, nhà xe, tuyến, xe) vẫn
trả mảng. `GET /api/locations` trả tối đa 100 kết quả.

| Tham số | Mặc định | Ràng buộc |
|---|---|---|
| `page` | `0` | `>= 0` |
| `size` | `20` | `1`–`100` |

```json
{
  "content": [ ... ],
  "page": 0,
  "size": 20,
  "totalElements": 200325,
  "totalPages": 10017,
  "hasNext": true
}
```

Thứ tự cố định: chuyến theo `departureTime` tăng dần rồi `id`; booking mới nhất trước theo `bookedAt` rồi `id`
giảm dần. Giá trị sai trả `400 VALIDATION_ERROR` (`details.page` / `details.size`); sai kiểu trả
`400 INVALID_REQUEST`. **Thay đổi phá vỡ tương thích:** client Pha 1 đọc mảng phải chuyển sang đọc `content`.

## 3. Tìm chuyến và đặt vé

- `GET /api/trips` chỉ trả chuyến `SCHEDULED` còn mở bán (khởi hành sau `now + booking.cutoff-minutes`, theo giờ
  `booking.time-zone`). `GET /api/trips/{id}` vẫn trả chuyến ở mọi trạng thái.
- `POST /api/bookings`:
  - từ chối chuyến đã khởi hành hoặc trong khoảng cutoff (`400 BUSINESS_ERROR`);
  - `quantity` từ 1 đến 100; `passengerName` tối đa 100 ký tự; `passengerPhone` khớp `^\+?[0-9]{8,15}$`;
  - nhận header tùy chọn `Idempotency-Key` (mục 4);
  - OpenAPI ghi đúng `201 Created`.

## 4. `Idempotency-Key`

```http
POST /api/bookings
Authorization: Bearer <token>
Idempotency-Key: 3f9c1b2e-booking-01
Content-Type: application/json
```

| Tình huống | Kết quả |
|---|---|
| Không có header | Như Pha 1: mỗi request tạo một booking |
| Header không khớp `^[A-Za-z0-9_-]{1,64}$` | `400 VALIDATION_ERROR` |
| Gửi lại cùng khóa, cùng `tripId`, `passengerName`, `passengerPhone`, `quantity` | `201` với booking đã tạo lần đầu, không giữ thêm ghế |
| Cùng khóa, nội dung khác | `422 IDEMPOTENCY_KEY_REUSED` |
| Hai request đồng thời cùng khóa | Request sau chờ request đầu rồi nhận cùng booking; chờ quá `lock_timeout` thì `503 SERVICE_BUSY`, gửi lại cùng khóa |
| Request đầu lỗi nghiệp vụ (ví dụ hết ghế) | Khóa không được giữ; gửi lại được xử lý từ đầu |

Khóa có phạm vi theo người dùng: hai người dùng dùng cùng giá trị là hai khóa khác nhau.

## 5. Đăng ký và OTP

Pha 1: `POST /api/auth/register` gọi SMTP trong request; SMTP lỗi thì `503 EMAIL_DELIVERY_UNAVAILABLE`.
Hiện tại (Compose, `AUTH_VERIFICATION_ASYNC_OUTBOX=true`): luôn trả `201` khi dữ liệu hợp lệ; email OTP được gửi
bất đồng bộ qua outbox và có thể đến chậm vài giây, hoặc muộn hơn nếu SMTP đang lỗi. Chạy backend bằng Maven/IDE
mặc định vẫn gửi đồng bộ như Pha 1 vì không có relay/worker.

## 6. Mã lỗi mới hoặc đổi nghĩa

| HTTP | Mã | Khi nào | Client nên làm gì |
|---:|---|---|---|
| 401 | `UNAUTHORIZED` | Gateway: thiếu token, nhiều header `Authorization`, scheme khác `Bearer`, token không hợp lệ | Đăng nhập lại |
| 403 | `FORBIDDEN` | Gateway: origin không có trong `CORS_ALLOWED_ORIGINS` | Cấu hình CORS |
| 422 | `IDEMPOTENCY_KEY_REUSED` | Mục 4 | Dùng khóa mới cho request mới |
| 429 | `RATE_LIMITED` | Gateway: vượt hạn mức của route, kèm `Retry-After` (1–12 s) | Chờ đúng `Retry-After` |
| 429 | (như Pha 1) | Backend: rate limit auth, giờ dùng chung giữa các replica | Chờ hết cửa sổ |
| 503 | `SERVICE_BUSY` | Chờ khóa quá `lock_timeout`, câu lệnh quá `statement_timeout`, hết connection, hàng đợi admission đầy, BCrypt quá tải. Transaction đã rollback, kèm `Retry-After: 1` | Thử lại sau 1 s; với đặt vé gửi lại cùng `Idempotency-Key` |
| 503 | `UPSTREAM_UNAVAILABLE` | Gateway: không còn instance backend nào khỏe cho route | Thử lại sau `Retry-After` |
| 504 | | Gateway: backend không trả lời trong timeout của route | Không nên xảy ra; timeout gateway luôn lớn hơn timeout DB của backend |

## 7. Hạn mức ở gateway

| Route | Khóa | Hạn mức |
|---|---|---|
| Đọc danh mục (`/api/trips`, `/api/locations`) | địa chỉ client | 20 req/s, burst 40 |
| `register`, `login`, `verify-email`, `resend-verification` | địa chỉ client | 5, 10, 20, 5 lần mỗi phút |
| Hồ sơ, đọc/hủy booking | user | 10 req/s |
| Tạo booking | user | 5 lần mỗi 10 s |
| Quản trị | user | 20 req/s |

Bảng đầy đủ và hành vi khi Redis lỗi: [`api-gateway.md`](api-gateway.md) mục 9.6.
