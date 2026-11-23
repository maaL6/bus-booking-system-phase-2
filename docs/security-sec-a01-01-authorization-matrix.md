# SEC-A01-01 — API Contract và Authorization Test Matrix

## Phạm vi và nguồn

- Rủi ro: Missing Authorization, CWE-862; mục tiêu là kiểm tra chặn truy cập theo phương thức, đường dẫn, danh tính và vai trò. Quyền sở hữu được ghi để mô tả contract, đồng thời thuộc SEC-A01-02.
- Snapshot: HEAD `cc0ac2451227971367de9c7f9153f908c0c8d315`; checkout có thay đổi chưa commit (bao gồm manifest và tài liệu bảo mật). OpenAPI SHA-256 `d7fff21ed801ab7087dfa03a969cbe02e20de8bcdd6e5b514bc0c9801455f96c`; `tests/security/scope.json` SHA-256 `89c86db257a0883cf29b620f2be07be7165a094e1384b44673591cb1681768ef` (file chưa được Git theo dõi). Snapshot là mã nguồn đang kiểm tra, không khẳng định là server đã triển khai.
- Nguồn: [OpenAPI](openapi.json), [thiết kế API](04-api-design.md), [SecurityConfig](../src/main/java/com/example/busbooking/security/SecurityConfig.java), controller, [BookingService](../src/main/java/com/example/busbooking/business/service/BookingService.java), [RoleManagementService](../src/main/java/com/example/busbooking/business/service/RoleManagementService.java), [JWT filter](../src/main/java/com/example/busbooking/security/JwtAuthenticationFilter.java) và [CurrentUserLoader](../src/main/java/com/example/busbooking/security/CurrentUserLoader.java). Kỳ vọng dưới đây là phân tích tĩnh, chưa phải kết quả chạy.
- Mẫu số: **32 cặp method + path `/api/`** trong OpenAPI. `/error` không thuộc API; Swagger và `/v3/api-docs` phụ thuộc cấu hình, không thuộc mẫu số. `OPTIONS` CORS và method/path không khai báo được kiểm tra riêng, không tính là operation OpenAPI.

## Contract và ma trận theo operation

Giả định request hợp lệ, dữ liệu tồn tại, tài khoản ACTIVE đã xác minh; mỗi cột cho biết kết quả phân quyền, chưa bao gồm validation, rate limit hay xung đột nghiệp vụ. JWT sai định dạng/hết hạn được xử lý riêng bên dưới. Mã thành công là từ controller, không phải bảo đảm mọi fixture thành công.

| Nhóm | Vô danh | USER | ADMIN | SUPER_ADMIN |
|---|---|---|---|---|
| P — công khai | Cho phép | Cho phép | Cho phép | Cho phép |
| I — đã xác thực | 401 | Cho phép | Cho phép | Cho phép |
| U — chỉ USER | 401 | Cho phép | 403 | 403 |
| B — booking | 401 | Chủ: cho phép; USER khác: 403 | Cho phép | Cho phép |
| A — quản trị | 401 | 403 | Cho phép | Cho phép |
| R — đổi vai trò | 401 | 403 | 403 | Cho phép có điều kiện |

ADMIN và SUPER_ADMIN không tự động có ROLE_USER: tạo booking và lịch sử cá nhân chỉ cho USER. Với B dùng booking có thật; ID không tồn tại có thể cho 404 trước khi kiểm quyền sở hữu. R chỉ cho phép gán USER/ADMIN; không sửa SUPER_ADMIN; nâng ADMIN cần tài khoản đích ACTIVE và email đã xác minh. Xác thực không hợp lệ bị 401 kể cả trên route P khi gửi Bearer không hợp lệ; không đồng nhất lỗi đăng nhập nghiệp vụ 401 với guard.

| Method + path | Nhóm | Thành công dự kiến |
|---|---|---|
| `GET /api/admin/bookings` | A | 200 |
| `GET /api/admin/locations` | A | 200 |
| `POST /api/admin/locations` | A | 201 |
| `PUT /api/admin/locations/{locationId}` | A | 200 |
| `GET /api/admin/operators` | A | 200 |
| `POST /api/admin/operators` | A | 201 |
| `PUT /api/admin/operators/{operatorId}` | A | 200 |
| `GET /api/admin/routes` | A | 200 |
| `POST /api/admin/routes` | A | 201 |
| `PUT /api/admin/routes/{routeId}` | A | 200 |
| `GET /api/admin/trips` | A | 200 |
| `POST /api/admin/trips` | A | 201 |
| `PUT /api/admin/trips/{tripId}` | A | 200 |
| `DELETE /api/admin/trips/{tripId}` | A | 200 |
| `PUT /api/admin/users/{userId}/role` | R | 200 |
| `GET /api/admin/vehicles` | A | 200 |
| `POST /api/admin/vehicles` | A | 201 |
| `PUT /api/admin/vehicles/{vehicleId}` | A | 200 |
| `POST /api/auth/login` | P | 200 |
| `GET /api/auth/me` | I | 200 |
| `POST /api/auth/register` | P | 201 |
| `POST /api/auth/resend-verification` | P | 202 |
| `POST /api/auth/verify-email` | P | 204 |
| `POST /api/bookings` | U | 201 |
| `GET /api/bookings/{bookingId}` | B | 200 |
| `DELETE /api/bookings/{bookingId}` | B | 200 |
| `GET /api/locations` | P | 200 |
| `GET /api/trips` | P | 200 |
| `GET /api/trips/{tripId}` | P | 200 |
| `GET /api/users/me` | I | 200 |
| `PUT /api/users/me` | I | 200 |
| `GET /api/users/me/bookings` | U | 200 |

## Các ca kiểm thử và đối chứng

Mỗi hàng áp dụng cho **từng operation** thuộc nhóm được nêu, với body/query/path hợp lệ và fixture độc lập cho thao tác ghi. Dùng ID thực tế của đối tượng; kiểm tra nội dung không chứa dữ liệu bị cấm, và với thao tác bị từ chối so sánh trạng thái DB trước/sau. Kết quả 401/403 đơn lẻ không chứng minh phân quyền nếu positive control không hoạt động.

| ID | Tình huống và thao tác | Kỳ vọng / assertion | Đối chứng |
|---|---|---|---|
| A01-P | Từng P, không token | Mã thành công như bảng; dữ liệu hợp lệ | Cùng request với JWT hợp lệ; dữ liệu đầu vào riêng cho register/OTP |
| A01-I | Từng I, không token; token USER/ADMIN/SUPER_ADMIN | 401; mỗi vai trò 200, ID trùng principal; PUT chỉ sửa profile của principal | GET profile trước/sau, tài khoản khác không đổi |
| A01-U | Từng U: không token, USER, ADMIN, SUPER_ADMIN | 401 / thành công / 403 / 403; POST gắn booking với USER từ JWT; GET chỉ chứa booking của USER | Chủ đọc booking đã tạo; kiểm tra không có booking mới sau các POST bị từ chối |
| A01-B | GET và DELETE B: vô danh, chủ, USER khác, ADMIN, SUPER_ADMIN | 401 / 200 / 403 / 200 / 200; response đúng ID, không lộ dữ liệu khi từ chối | Booking CONFIRMED riêng cho mỗi DELETE; sau từ chối trạng thái và số ghế không đổi, sau hủy hợp lệ CANCELLED và ghế hoàn lại |
| A01-A | Từng A: vô danh, USER, ADMIN, SUPER_ADMIN | 401 / 403 / thành công / thành công; response đúng tài nguyên | Tạo/sửa/hủy dùng fixture riêng cho mỗi vai trò; truy vấn lại dữ liệu xác nhận thay đổi hợp lệ và từ chối không đổi |
| A01-R | PUT R: vô danh, USER, ADMIN thử gán ADMIN; SUPER_ADMIN gán ADMIN rồi USER | 401 / 403 / 403 / 200 / 200; role DB không đổi sau từ chối và đúng sau mỗi lần đổi | `/api/auth/me` của từng vai trò; đọc role đích độc lập sau mỗi bước |
| A01-R-boundary | SUPER_ADMIN thử sửa SUPER_ADMIN, gán role ngoài USER/ADMIN, nâng tài khoản chưa đủ điều kiện | Lần lượt 403, 400, 409; role đích không đổi | Nâng một USER ACTIVE đã xác minh thành công |
| A01-revoke | Giữ JWT của ADMIN, SUPER_ADMIN hạ thành USER, dùng lại JWT | `/api/admin/trips` 403; `/api/auth/me` 200 và role USER | Trước hạ quyền cùng JWT truy cập admin thành công; kiểm tra role DB |
| A01-token | Từng nhóm P/I/U/B/A/R gửi Bearer sai, hết hạn, header Bearer lỗi hoặc trùng Authorization | 401; không lộ dữ liệu hoặc thay đổi trạng thái | Cùng request với token hợp lệ; với P thêm request không có token thành công |
| A01-default | Gọi method không khai báo trên một path tồn tại và path `/api/` không có matcher | Không cho phép; anonymous 401 hoặc có xác thực 403 theo guard; kiểm tra không thay đổi dữ liệu | Method hợp lệ cùng path hoạt động với vai trò phù hợp; tránh suy ra 404/405 trước security |

Các assertion lỗi nên kiểm tra JSON `status`, `path` và không có dữ liệu nhạy cảm; status thành công không thay thế kiểm tra nội dung hoặc trạng thái. Cần cô lập quota rate limit, dữ liệu OTP và trạng thái booking để không nhầm 429/400/409 với kết quả phân quyền. Token của tài khoản bị vô hiệu hóa hoặc chưa xác minh phải bị 401 theo `CurrentUserLoader`; bổ sung fixture nếu thực thi kiểm tra này.

## Liên kết bằng chứng và khoảng trống

- [scope.json](../tests/security/scope.json) ánh xạ SEC-A01-01 tới HTTP `auth-anonymous`, `booking-anonymous`, `role-public`, `role-user`, `role-admin`, `role-promote`, `role-rejected-state`, `role-demote`, `role-revoked-old-token`, `role-old-token-current-user`, `session-other`, `session-admin`, `session-root`; các bước được định nghĩa trong [journeys.py](../tests/security/journeys.py). `role-unchanged` và các ca booking ownership là đối chứng liên quan nhưng thuộc tiêu chí khác trong manifest.
- Test nguồn liên quan: [AuthHttpIntegrationTest](../src/test/java/com/example/busbooking/api/AuthHttpIntegrationTest.java) `actualChainEnforcesRolesAndPublicRulesByMethod`; [CoreCatalogWorkflowIntegrationTest](../src/test/java/com/example/busbooking/integration/CoreCatalogWorkflowIntegrationTest.java) `allFourAdminModulesEnforceAuthenticationAndRole`; [TripBookingIntegrationTest](../src/test/java/com/example/busbooking/integration/TripBookingIntegrationTest.java) và [AdminManagementIntegrationTest](../src/test/java/com/example/busbooking/integration/AdminManagementIntegrationTest.java) cho quyền sở hữu/quản trị booking. Việc có mã test không chứng minh đủ mọi tổ hợp trong ma trận hay đã PASS.
- **MISSING:** chưa chạy suite hoặc HTTP cho snapshot này; mọi tổ hợp trên cần bằng chứng riêng theo operation, vai trò và assertion. Đặc biệt xác nhận đầy đủ các method ghi cho cả ADMIN/SUPER_ADMIN, người dùng bị hạ quyền, và tính bất biến sau từ chối. Không suy diễn PASS từ sự tồn tại của test/runner.
- **REVIEW — lệch OpenAPI:** `POST /api/bookings` và `POST /api/admin/{locations,operators,routes,vehicles}` khai 200 nhưng controller trả 201; nhiều operation bảo vệ thiếu khai báo 401/403, và một số operation thiếu mã thành công thực tế. Cần cập nhật contract hoặc xác minh chủ đích trước khi dùng đặc tả làm oracle về status. Chính sách chi tiết theo role/ownership không được biểu diễn đầy đủ trong OpenAPI bearerAuth.
- Phân loại khi chạy: PASS chỉ khi HTTP, nội dung/trạng thái và đối chứng đều đủ; FAIL khi sai assertion; MISSING nếu thiếu bằng chứng; REVIEW khi nguồn mâu thuẫn; N/A chỉ khi có lý do ngoài phạm vi. Độ phủ scenario = tổ hợp đủ bằng chứng / tổng tổ hợp đã khai báo; không tính 32 operation là 32 test case.
