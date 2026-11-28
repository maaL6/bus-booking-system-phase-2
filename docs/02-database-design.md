# 2. Thiết kế Database

## 2.1. Tổng quan

BusBooking sử dụng **PostgreSQL** để quản lý tài khoản, phân quyền, xác thực email, nhà xe, địa điểm, phương tiện, tuyến đường, chuyến xe và đặt vé. **Flyway** quản lý thay đổi schema thông qua các migration SQL trong source code.

Thiết kế tách các thực thể theo trách nhiệm để hạn chế trùng lặp dữ liệu; sử dụng khóa chính (PK), khóa ngoại (FK), ràng buộc duy nhất (UNIQUE) và các điều kiện kiểm tra (CHECK). Cấu trúc chính có **10 bảng**:

| Bảng | Vai trò |
|---|---|
| `roles` | Các vai trò hệ thống: `USER`, `ADMIN`, `SUPER_ADMIN` |
| `users` | Tài khoản, quyền và trạng thái xác minh email |
| `email_verifications` | Challenge OTP đang có hiệu lực; chỉ lưu mã băm/HMAC, không lưu OTP gốc |
| `bus_operators` | Thông tin nhà xe |
| `locations` | Địa điểm đi/đến |
| `vehicles` | Phương tiện thuộc nhà xe |
| `routes` | Tuyến đường giữa hai địa điểm |
| `trips` | Lịch khởi hành cụ thể của một tuyến |
| `bookings` | Đơn đặt vé của người dùng |
| `booking_idempotency` | `Idempotency-Key` đã dùng khi tạo booking, theo từng người dùng |

> **Nguồn chính xác của schema:** Các file Flyway migration trong `src/main/resources/db/migration/`, được cấu hình bằng `spring.flyway.locations`. Source hiện có 18 migration liên tục V1–V18; V16 bỏ bốn index tăng tốc của V14/V15 và giữ các ràng buộc toàn vẹn; V17 thêm lại các index truy vấn được chọn theo `EXPLAIN`; V18 tạo bảng `booking_idempotency`. Trạng thái database đang chạy chưa được truy vấn để xác minh.

## 2.2. Sơ đồ quan hệ (ERD)

```mermaid
erDiagram
    ROLES ||--o{ USERS : grants
    USERS ||--o| EMAIL_VERIFICATIONS : verifies
    BUS_OPERATORS ||--o{ VEHICLES : owns
    LOCATIONS ||--o{ ROUTES : origin
    LOCATIONS ||--o{ ROUTES : destination
    ROUTES ||--o{ TRIPS : contains
    VEHICLES ||--o{ TRIPS : serves
    USERS ||--o{ BOOKINGS : makes
    TRIPS ||--o{ BOOKINGS : receives
    USERS ||--o{ BOOKING_IDEMPOTENCY : sends
    BOOKINGS ||--o{ BOOKING_IDEMPOTENCY : "created by"

    ROLES {
        bigint id PK
        varchar name UK
    }
    USERS {
        bigint id PK
        varchar full_name
        varchar email UK
        varchar password
        varchar phone
        bigint role_id FK
        varchar status
        boolean email_verified
        timestamptz created_at
        timestamptz updated_at
    }
    EMAIL_VERIFICATIONS {
        bigint user_id PK,FK
        varchar code_hash
        timestamptz expires_at
        timestamptz sent_at
        int failed_attempts
    }
    BUS_OPERATORS {
        bigint id PK
        varchar name
        varchar address
        varchar phone
        varchar email
        varchar status
        timestamp created_at
    }
    LOCATIONS {
        bigint id PK
        varchar name
        varchar province
        varchar address
    }
    VEHICLES {
        bigint id PK
        bigint operator_id FK
        varchar license_plate UK
        varchar vehicle_type
        int seat_capacity
        varchar status
        timestamp created_at
    }
    ROUTES {
        bigint id PK
        bigint origin_id FK
        bigint destination_id FK
        int estimated_duration_minutes
        varchar status
    }
    TRIPS {
        bigint id PK
        bigint route_id FK
        bigint vehicle_id FK
        timestamp departure_time
        timestamp arrival_time
        decimal price
        int available_seats
        varchar status
        timestamp created_at
    }
    BOOKINGS {
        bigint id PK
        bigint user_id FK
        bigint trip_id FK
        varchar booking_code UK
        varchar passenger_name
        varchar passenger_phone
        int quantity
        decimal unit_price
        decimal total_amount
        varchar status
        timestamp booked_at
    }
    BOOKING_IDEMPOTENCY {
        bigint user_id PK,FK
        varchar idem_key PK
        char request_hash
        bigint booking_id FK
        timestamptz created_at
    }
```

Quan hệ `USERS` – `EMAIL_VERIFICATIONS` là **1 – 0..1**: mỗi người dùng có nhiều nhất một challenge OTP đang được lưu. Các quan hệ một–nhiều khác được thể hiện bằng khóa ngoại ở bảng phía nhiều.

## 2.3. Các bảng và trường chính

### 2.3.1. Tài khoản và xác thực

**`roles`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `name` | VARCHAR(30) | Vai trò duy nhất |

**`users`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `full_name` | VARCHAR(100) | Họ tên |
| `email` | VARCHAR(100) | Email đăng nhập, duy nhất |
| `password` | VARCHAR(255) | Hash mật khẩu |
| `phone` | VARCHAR(20) | Số điện thoại |
| `role_id` | BIGINT | FK → `roles.id` |
| `status` | VARCHAR(20) | Trạng thái tài khoản |
| `email_verified` | BOOLEAN | `NOT NULL DEFAULT FALSE`, độc lập với `status` |
| `created_at`, `updated_at` | TIMESTAMPTZ | Mốc thời gian tạo/cập nhật |

**`email_verifications`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `user_id` | BIGINT | PK, FK → `users.id`, `ON DELETE CASCADE` |
| `code_hash` | VARCHAR(64) | HMAC-SHA256 digest, không lưu OTP thô |
| `expires_at` | TIMESTAMPTZ | Hạn OTP |
| `sent_at` | TIMESTAMPTZ | Thời gian gửi |
| `failed_attempts` | INT | Số lần xác thực sai |

Khi xác minh thành công, challenge được xóa và `users.email_verified` được chuyển thành `TRUE` trong cùng giao dịch. Khi gửi lại OTP, challenge được thay mới.

### 2.3.2. Nhà xe, địa điểm và phương tiện

**`bus_operators`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `name` | VARCHAR(150) | Tên nhà xe |
| `address` | VARCHAR(255) | Địa chỉ |
| `phone` | VARCHAR(20) | Điện thoại |
| `email` | VARCHAR(100) | Email liên hệ |
| `status` | VARCHAR(20) | Trạng thái |
| `created_at` | TIMESTAMP | Thời điểm tạo |

**`locations`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `name` | VARCHAR(100) | Tên địa điểm |
| `province` | VARCHAR(100) | Tỉnh/thành phố |
| `address` | VARCHAR(255) | Địa chỉ |

**`vehicles`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `operator_id` | BIGINT | FK → `bus_operators.id` |
| `license_plate` | VARCHAR(20) | Biển số duy nhất |
| `vehicle_type` | VARCHAR(50) | Loại phương tiện |
| `seat_capacity` | INT | Sức chứa |
| `status` | VARCHAR(20) | Trạng thái |
| `created_at` | TIMESTAMP | Thời điểm tạo |

### 2.3.3. Tuyến, chuyến và đặt vé

**`routes`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `origin_id` | BIGINT | FK → `locations.id` |
| `destination_id` | BIGINT | FK → `locations.id` |
| `estimated_duration_minutes` | INT | Thời gian di chuyển dự kiến |
| `status` | VARCHAR(20) | Trạng thái tuyến |

**`trips`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `route_id` | BIGINT | FK → `routes.id` |
| `vehicle_id` | BIGINT | FK → `vehicles.id` |
| `departure_time`, `arrival_time` | TIMESTAMP | Thời gian đi/đến |
| `price` | DECIMAL(12,2) | Giá vé hiện tại |
| `available_seats` | INT | Số ghế còn trống |
| `status` | VARCHAR(20) | Trạng thái chuyến |
| `created_at` | TIMESTAMP | Thời điểm tạo |

`routes` thể hiện hành trình; `trips` thể hiện **một chuyến khởi hành cụ thể** trên hành trình đó.

**Quy ước thời gian:** các cột `TIMESTAMP` không múi giờ (`trips.departure_time`, `trips.arrival_time`, `bookings.booked_at`, các cột `created_at` của danh mục) lưu **giờ địa phương Việt Nam** (`booking.time-zone`, mặc định `Asia/Ho_Chi_Minh`) và được ánh xạ sang `LocalDateTime` mà không đổi giá trị, bất kể múi giờ của JVM. Các cột `TIMESTAMPTZ` (`users`, `email_verifications`) lưu thời điểm tuyệt đối và ánh xạ sang `Instant`. Không cấu hình `hibernate.jdbc.time_zone`: giá trị này làm Hibernate dịch giờ của `LocalDateTime` khi JVM chạy ở múi giờ khác.

**`bookings`**

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | BIGINT | PK |
| `user_id` | BIGINT | FK → `users.id` |
| `trip_id` | BIGINT | FK → `trips.id` |
| `booking_code` | VARCHAR(30) | Mã đặt vé duy nhất |
| `passenger_name` | VARCHAR(100) | Tên hành khách |
| `passenger_phone` | VARCHAR(20) | Số điện thoại hành khách |
| `quantity` | INT | Số vé |
| `unit_price` | DECIMAL(12,2) | Đơn giá tại thời điểm đặt |
| `total_amount` | DECIMAL(12,2) | Tổng tiền tại thời điểm đặt |
| `status` | VARCHAR(30) | Trạng thái đặt vé |
| `booked_at` | TIMESTAMP | Thời điểm đặt |

Giữ `unit_price` và `total_amount` trong booking để không làm thay đổi lịch sử thanh toán khi giá của chuyến thay đổi.

**`booking_idempotency`** (V18)

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `user_id` | BIGINT | PK (cùng `idem_key`), FK → `users.id` |
| `idem_key` | VARCHAR(64) | Giá trị header `Idempotency-Key` (`^[A-Za-z0-9_-]{1,64}$`) |
| `request_hash` | CHAR(64) | SHA-256 (hex thường) của `tripId`, `passengerName`, `passengerPhone`, `quantity` nối bằng `\n` |
| `booking_id` | BIGINT | FK → `bookings.id`; ghi sau khi tạo booking, trong cùng transaction |
| `created_at` | TIMESTAMPTZ | `DEFAULT now()` |

Dòng được chèn bằng `INSERT ... ON CONFLICT (user_id, idem_key) DO NOTHING` **trong cùng transaction** với booking, trước khi giữ ghế. Request thứ hai cùng khóa chờ dòng chưa commit của request đầu, tối đa `lock_timeout` (mặc định 2 giây; quá ngưỡng thì request thứ hai nhận `503 SERVICE_BUSY` và nên thử lại với cùng khóa): request đầu commit thì request sau đọc dòng đó và trả lại booking cũ (hoặc 422 nếu `request_hash` khác); request đầu rollback (lỗi nghiệp vụ, ví dụ hết ghế) thì dòng biến mất và request sau được xử lý từ đầu. Khóa có phạm vi theo người dùng nên hai người dùng có thể dùng cùng một giá trị. Chưa có job dọn dòng cũ.

## 2.4. Ràng buộc toàn vẹn

| Nhóm | Quy tắc đáng chú ý |
|---|---|
| Khóa chính/ngoại | Liên kết đúng các bảng như ERD; `email_verifications.user_id` đồng thời là PK và FK |
| Duy nhất | `roles.name`, `users.email`, `vehicles.license_plate`, `bookings.booking_code`, `booking_idempotency (user_id, idem_key)` |
| Một SUPER_ADMIN | Theo tài liệu migration V11, `uk_users_single_super_admin` giới hạn tối đa một tài khoản thuộc vai trò này, kể cả tài khoản `INACTIVE` |
| Nhà xe (V13) | Tên/email được kiểm soát trùng sau chuẩn hóa |
| Địa điểm (V12) | Bộ ba `(name, province, address)` duy nhất theo so sánh không phân biệt hoa/thường |
| Tuyến (V14) | Cặp có hướng `(origin_id, destination_id)` không được trùng; tuyến ngược chiều là bản ghi khác |
| Phương tiện (V15) | Biển số chuẩn hóa thành uppercase, bỏ khoảng trắng và phải duy nhất |
| CHECK cơ bản | `seat_capacity > 0`, `price >= 0`, `available_seats >= 0`, `quantity > 0`, `unit_price >= 0`, `total_amount >= 0`, `origin_id <> destination_id` |

Các quy tắc vượt phạm vi CHECK/FK do **tầng nghiệp vụ và transaction** xử lý, gồm: không bán vượt số ghế trống; không đặt vé cho chuyến không hợp lệ; hoàn ghế khi hủy booking hợp lệ; giới hạn thời gian và số lần nhập sai OTP; chỉ chủ sở hữu hoặc người có thẩm quyền được thao tác với booking.

## 2.5. Index và tra cứu

Các khóa `PRIMARY KEY`/`UNIQUE` tạo hoặc dựa trên index tương ứng trong PostgreSQL. Nhóm truy vấn đáng quan tâm khi đánh giá hiệu năng gồm:

| Truy vấn | Trường truy vấn liên quan |
|---|---|
| Đăng nhập | `users.email` |
| Tra cứu challenge | `email_verifications.user_id` |
| Tìm tuyến | `routes.origin_id`, `routes.destination_id` |
| Tìm chuyến | `trips.route_id`, `trips.departure_time` |
| Lịch sử đặt vé | `bookings.user_id` |
| Danh sách booking của chuyến | `bookings.trip_id` |

**Index truy vấn (V17).** V16 đã bỏ `idx_routes_destination_id`, `idx_trips_route_id`, `idx_vehicles_operator_id`, `idx_trips_vehicle_id`. V17 thêm lại index theo kết quả `EXPLAIN (ANALYZE, BUFFERS)` trên bộ dữ liệu lớn (~276k chuyến, ~1M booking); một ứng viên chỉ được giữ khi xuất hiện trong plan của một truy vấn ứng dụng và làm `Execution Time` giảm. Bằng chứng: `load-tests/results/phase2_indexes/explain-v17.md`.

| Index | Truy vấn phục vụ | Lý do |
|---|---|---|
| `idx_trips_route_departure` `(route_id, departure_time) WHERE status = 'SCHEDULED'` | Tìm chuyến theo điểm đi + điểm đến (+ ngày): trang và `count` | Thay Parallel Seq Scan trên `trips` bằng Index Scan theo tuyến: ~6,8 ms → ~0,14 ms |
| `idx_trips_departure_id` `(departure_time, id) WHERE status = 'SCHEDULED'` | Tìm chuyến không lọc: `ORDER BY departure_time, id LIMIT n` | Đọc thẳng theo thứ tự index, bỏ sort trên ~194k chuyến: ~58 ms → ~0,2 ms |
| `idx_trips_vehicle_id` `(vehicle_id)` | Kiểm tra xe còn chuyến (`hasAnyTrips`, `hasOperationalTrips`) | Với xe không có chuyến, Seq Scan toàn bảng (9–15 ms) → Index Scan (~0,03 ms) |
| `idx_bookings_user_booked` `(user_id, booked_at DESC, id DESC)` | Lịch sử booking của user: trang và `count` | Bỏ Seq Scan + sort trên ~1M booking: ~13 ms → ~0,02 ms (trang), ~0,11 ms (`count`) |
| `idx_bookings_trip_confirmed` `(trip_id) INCLUDE (quantity) WHERE status = 'CONFIRMED'` | `countSeats` (tổng ghế đã xác nhận của một chuyến) | Index Only Scan thay Seq Scan: ~19 ms → ~0,04 ms |

`idx_routes_destination_id` bị loại: bảng `routes` chỉ ~600 dòng, không plan nào dùng index này. Hai index bộ phận trên `trips` chỉ dùng được khi câu SQL chứa `status = 'SCHEDULED'` dạng hằng (truy vấn tìm chuyến hiện đã như vậy). `count` của tìm chuyến không lọc vẫn Seq Scan vì phải đếm gần hết chuyến sắp chạy.

## 2.6. Migration và vận hành schema

Schema được quản lý bởi **Flyway** khi ứng dụng khởi động, với 18 file V1–V18 trong source. Các mốc thay đổi đáng chú ý đã đối chiếu migration là:

| Migration | Nội dung đối chiếu từ migration SQL |
|---|---|
| V9, V10 | V9 tạo `email_verifications`; V10 chỉ thêm `users.email_verified BOOLEAN NOT NULL DEFAULT FALSE` |
| V11 | Thêm vai trò `SUPER_ADMIN` và giới hạn tối đa một tài khoản giữ vai trò này |
| V12 | Chuẩn hóa và ràng buộc duy nhất dữ liệu địa điểm |
| V13 | Chuẩn hóa và kiểm soát trùng nhà xe |
| V14 | Ràng buộc duy nhất tuyến theo cặp điểm đi/đến có hướng |
| V15, V16 | V15 chuẩn hóa/kiểm soát biển số và thêm hai index tăng tốc; V16 bỏ bốn index tăng tốc của V14/V15, giữ toàn bộ ràng buộc toàn vẹn |
| V17 | Thêm năm index truy vấn chọn theo `EXPLAIN` trên dữ liệu lớn (xem mục 2.5); không thêm lại `idx_routes_destination_id` |
| V18 | Tạo `booking_idempotency` cho header `Idempotency-Key` của `POST /api/bookings` (xem mục 2.3.3) |

Không sửa nội dung migration đã áp dụng trên database đang sử dụng. Nếu cần thay đổi schema, tạo migration mới và kiểm tra tương thích với dữ liệu cũ.

