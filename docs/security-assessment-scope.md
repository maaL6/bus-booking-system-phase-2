# Phạm vi đánh giá bảo mật Bus Booking

Phạm vi cơ sở gồm **28 tiêu chí** cho đánh giá tĩnh mã nguồn, cấu hình và kiểm thử hiện có. Mốc đối chiếu là commit `cc0ac2451227971367de9c7f9153f908c0c8d315`.

Nguồn tiêu chí là catalog `OWASP-2025-CWE-MITRE-4.20` phiên bản `2026-09-26` (`OWASP-2025-SECURITY-CATALOG.json`). Mỗi mục giữ nguyên mã, CWE và nội dung kiểm tra tiếng Việt từ catalog. Dòng **Áp dụng tại** xác định phần tương ứng trong Bus Booking.

Dùng mã `SEC-…` để ghi kết quả và tham chiếu bằng chứng theo từng tiêu chí. Số 28 là mẫu số của phạm vi tiêu chí. Độ phủ kiểm thử HTTP dùng mẫu số theo operation trong [OpenAPI](openapi.json).

Xem [28 mục tiêu bảo mật tương ứng](security-objectives.md) để xác định hành vi cần đạt cho từng mã SEC.

## A01:2025 — Broken Access Control

- **`SEC-A01-01` · `CWE-862`** — Missing Authorization
  - Kiểm tra middleware/guard phân quyền ở các endpoint được bảo vệ.
  - **Áp dụng tại** Guard phía server cho API cần xác thực, API quản trị và API đổi vai trò.
- **`SEC-A01-02` · `CWE-639`** — Authorization Bypass Through User-Controlled Key
  - Kiểm tra quyền sở hữu bản ghi ở truy vấn dùng ID do người dùng gửi.
  - **Áp dụng tại** Quyền đọc và hủy booking theo ID, chủ sở hữu và vai trò.
- **`SEC-A01-07` · `CWE-276`** — Incorrect Default Permissions
  - Đọc quyền mặc định khi tạo tài nguyên và cấu hình quyền truy cập.
  - **Áp dụng tại** Vai trò mặc định khi đăng ký và quyền mặc định của tuyến API.

## A02:2025 — Security Misconfiguration

- **`SEC-A02-04` · `CWE-260`** — Password in Configuration File
  - Đối chiếu chỗ lưu mật khẩu, quyền tệp cấu hình và cách bảo vệ giá trị.
  - **Áp dụng tại** Nguồn nạp mật khẩu cơ sở dữ liệu, SMTP và tài khoản bootstrap trong các profile.
- **`SEC-A02-05` · `CWE-547`** — Use of Hard-coded, Security-relevant Constants
  - Tìm hằng số liên quan bảo mật và đối chiếu cơ chế lấy từ cấu hình.
  - **Áp dụng tại** Giá trị mặc định và nguồn cấu hình cho JWT, OTP, BCrypt và hạn mức xác thực.

## A03:2025 — Software Supply Chain Failures

- **`SEC-A03-01` · `CWE-1329`** — Reliance on Component That is Not Updateable
  - Chỉ xét thành phần phần mềm: mã/cấu hình cho phép cập nhật hoặc thay phiên bản phụ thuộc. Loại hardware-fuse và quy trình nhà cung cấp khỏi phạm vi chấm.
  - **Áp dụng tại** Phiên bản dependency Maven và image trong Dockerfile và Compose.

## A04:2025 — Cryptographic Failures

- **`SEC-A04-05` · `CWE-759`** — Use of a One-Way Hash without a Salt
  - Đối chiếu salting của thư viện hash hoặc salt ngẫu nhiên riêng cho từng mật khẩu.
  - **Áp dụng tại** BCrypt khi tạo mật khẩu và kiểm thử salt ngẫu nhiên.
- **`SEC-A04-06` · `CWE-916`** — Use of Password Hash With Insufficient Computational Effort
  - Đọc thuật toán hash mật khẩu và tham số workload; cần chuẩn tham số áp dụng đã công bố để kết luận độ mạnh.
  - **Áp dụng tại** Thuật toán và cost BCrypt. Dùng chuẩn tham chiếu đã công bố khi chấm mức chi phí.

## A05:2025 — Injection

- **`SEC-A05-01` · `CWE-89`** — Improper Neutralization of Special Elements used in an SQL Command ('SQL Injection')
  - Theo luồng dữ liệu tới truy vấn, kiểm tra binding tham số; tập trung biện pháp Parameterization.
  - **Áp dụng tại** Binding tham số trong truy vấn JPA và JDBC của API.
- **`SEC-A05-04` · `CWE-93`** — Improper Neutralization of CRLF Sequences ('CRLF Injection')
  - Đọc xử lý ký tự CR/LF trước khi dùng trong định dạng có phân cách CRLF.
  - **Áp dụng tại** Địa chỉ email từ yêu cầu đăng ký hoặc gửi lại OTP đến trường người nhận SMTP.

## A06:2025 — Insecure Design

- **`SEC-A06-01` · `CWE-598`** — Use of HTTP Request With Sensitive Query String
  - Đọc nơi truyền dữ liệu nhạy cảm: query string, body hay header.
  - **Áp dụng tại** Vị trí truyền mật khẩu, OTP và JWT trong các yêu cầu xác thực.
- **`SEC-A06-03` · `CWE-525`** — Use of Web Browser Cache Containing Sensitive Information
  - Đọc chính sách cache của trang/form chứa dữ liệu nhạy cảm.
  - **Áp dụng tại** Chỉ thị cache của phản hồi xác thực, hồ sơ và booking có dữ liệu nhạy cảm.
- **`SEC-A06-05` · `CWE-602`** — Client-Side Enforcement of Server-Side Security
  - Đối chiếu kiểm tra phía client với kiểm tra tương ứng phía server.
  - **Áp dụng tại** Xác thực và phân quyền phía server, kiểm tra trạng thái chuyến và số ghế, tính giá khi đặt vé.

## A07:2025 — Authentication Failures

- **`SEC-A07-01` · `CWE-613`** — Insufficient Session Expiration
  - Đọc thời hạn session/token và đường kiểm tra hết hạn phía server.
  - **Áp dụng tại** Thời hạn JWT lúc phát hành và kiểm tra hết hạn trong luồng xác thực.
- **`SEC-A07-03` · `CWE-307`** — Improper Restriction of Excessive Authentication Attempts
  - Đọc cơ chế giới hạn lần đăng nhập sai, timeout/lockout hoặc kiểm soát tương đương.
  - **Áp dụng tại** Hạn mức đăng nhập và phản hồi khi vượt ngưỡng.
- **`SEC-A07-05` · `CWE-259`** — Use of Hard-coded Password
  - Tìm mật khẩu hard-coded ở đường xác thực và cơ chế nạp bí mật thay thế.
  - **Áp dụng tại** Nguồn mật khẩu tài khoản bootstrap và các đường xác thực bằng mật khẩu.

## A08:2025 — Software or Data Integrity Failures

- **`SEC-A08-02` · `CWE-427`** — Uncontrolled Search Path Element
  - Đọc đường dẫn gọi chương trình/thư viện và kiểm soát search path.
  - **Áp dụng tại** Cách container phân giải chương trình java khi khởi động.
- **`SEC-A08-03` · `CWE-502`** — Deserialization of Untrusted Data
  - Đọc nguồn dữ liệu deserialize và kiểm soát loại đối tượng/đầu vào; không kết luận an toàn chỉ vì có chữ ký nếu khóa hoặc ranh giới tin cậy chưa rõ.
  - **Áp dụng tại** Binding JSON vào DTO và kiểm tra JWT đầu vào.
- **`SEC-A08-05` · `CWE-915`** — Improperly Controlled Modification of Dynamically-Determined Object Attributes
  - Đọc allowlist thuộc tính được mass-assign và ràng buộc phía server.
  - **Áp dụng tại** Các trường được phép cập nhật hồ sơ và vai trò.

## A09:2025 — Security Logging and Alerting Failures

- **`SEC-A09-01` · `CWE-117`** — Improper Output Neutralization for Logs
  - Đọc xử lý dữ liệu không tin cậy trước log sink, encoding và cấu trúc bản ghi.
  - **Áp dụng tại** Dữ liệu đầu vào có thể đi vào bản ghi log của ứng dụng.
- **`SEC-A09-02` · `CWE-532`** — Insertion of Sensitive Information into Log File
  - Đọc đối số log và cơ chế loại/redact bí mật; không chấm thao tác dọn log hoặc vận hành production.
  - **Áp dụng tại** Mật khẩu, JWT, OTP và thông tin cá nhân trong đối số log hoặc thông báo lỗi được ghi log.
- **`SEC-A09-03` · `CWE-778`** — Insufficient Logging
  - Đọc logging ở các sự kiện bảo mật đã liệt kê trong phạm vi, cùng cấu hình log được cung cấp; không suy ra chất lượng vận hành từ code.
  - **Áp dụng tại** Bản ghi cho các sự kiện đăng nhập, từ chối truy cập, vượt hạn mức và đổi vai trò.

## A10:2025 — Mishandling of Exceptional Conditions

- **`SEC-A10-01` · `CWE-252`** — Unchecked Return Value
  - Đọc kiểm tra return value và nhánh xử lý lỗi của các lời gọi trong phạm vi.
  - **Áp dụng tại** Giá trị trả về từ cập nhật quyền, xác minh email và cập nhật số ghế.
- **`SEC-A10-02` · `CWE-478`** — Missing Default Case in Multiple Condition Expression
  - Đọc switch/dispatch và xử lý giá trị không hợp lệ hoặc trường hợp chưa được bao phủ.
  - **Áp dụng tại** Nhánh mặc định trong ánh xạ lỗi và tra hạn mức theo endpoint.
- **`SEC-A10-03` · `CWE-484`** — Omitted Break Statement in Switch
  - Đọc break/return và fall-through có chủ ý trong switch.
  - **Áp dụng tại** Khả năng fall-through trong switch xử lý lỗi, xác thực trường và hạn mức.
- **`SEC-A10-04` · `CWE-460`** — Improper Cleanup on Thrown Exception
  - Đọc finally/defer/context manager/RAII và cleanup trên đường ném ngoại lệ.
  - **Áp dụng tại** Dọn security context và kết thúc giao dịch trên đường ngoại lệ.
- **`SEC-A10-05` · `CWE-215`** — Insertion of Sensitive Information Into Debugging Code
  - Đọc debug statements và build configuration có thể làm lộ thông tin nhạy cảm.
  - **Áp dụng tại** Cấu hình debug và biểu diễn các đối tượng chứa mật khẩu, JWT hoặc OTP.
- **`SEC-A10-06` · `CWE-550`** — Server-generated Error Message Containing Sensitive Information
  - Đọc cấu hình và error handler chặn lỗi server chi tiết trả về người dùng.
  - **Áp dụng tại** Nội dung phản hồi từ bộ xử lý lỗi, gồm lỗi tổng quát và lỗi nghiệp vụ.
