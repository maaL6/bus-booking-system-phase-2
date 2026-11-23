# Security objectives của Bus Booking

Mỗi mục tiêu mô tả hành vi cần đạt cho một tiêu chí trong [phạm vi đánh giá bảo mật](security-assessment-scope.md). Dùng cùng mã SEC khi liên kết mục tiêu với kết quả đánh giá. Các phát biểu dưới đây là yêu cầu đánh giá.

Đối chiếu cách kiểm tra trong [runbook](security-runbook.md) và assertion theo mã SEC trong [manifest kiểm thử](../tests/security/scope.json).

## A01:2025 — Broken Access Control

- **`SEC-A01-01` · `CWE-862` — Thực thi phân quyền trên API được bảo vệ.** Backend phải xác thực và kiểm tra vai trò trước khi xử lý yêu cầu. Chỉ ADMIN hoặc SUPER_ADMIN được thực hiện chức năng quản trị theo hợp đồng API. Chức năng đổi vai trò chỉ dành cho SUPER_ADMIN.
- **`SEC-A01-02` · `CWE-639` — Giới hạn truy cập booking theo chủ sở hữu.** Chỉ chủ booking hoặc vai trò quản trị được cấp quyền mới có thể đọc hoặc hủy booking theo ID. Yêu cầu bị từ chối phải giữ nguyên booking và số ghế.
- **`SEC-A01-07` · `CWE-276` — Áp dụng quyền mặc định tối thiểu.** Tài khoản tự đăng ký phải nhận vai trò USER. Backend phải từ chối mặc định các tuyến API không có quy tắc cấp quyền rõ ràng.

## A02:2025 — Security Misconfiguration

- **`SEC-A02-04` · `CWE-260` — Bảo vệ mật khẩu trong cấu hình.** Mật khẩu thật của cơ sở dữ liệu, SMTP và tài khoản bootstrap phải được cấp qua cấu hình bí mật có kiểm soát quyền đọc. Tệp cấu hình trong repo chỉ được chứa tham chiếu hoặc giá trị fixture dành riêng cho kiểm thử.
- **`SEC-A02-05` · `CWE-547` — Kiểm soát hằng số và tham số bảo mật.** Khóa JWT và OTP phải được cấp từ cấu hình bí mật. TTL, cooldown, BCrypt cost và hạn mức xác thực phải có giá trị xác định được. Mỗi giá trị cố định phải có căn cứ chấp nhận, còn tham số cần thay đổi theo môi trường phải có cấu hình tương ứng.

## A03:2025 — Software Supply Chain Failures

- **`SEC-A03-01` · `CWE-1329` — Cho phép cập nhật thành phần phần mềm.** Dự án phải cho phép cập nhật hoặc thay thế dependency Maven và image sử dụng bằng khai báo phiên bản tương ứng, rồi build lại hoặc triển khai lại theo quy trình của dự án.

## A04:2025 — Cryptographic Failures

- **`SEC-A04-05` · `CWE-759` — Dùng salt ngẫu nhiên cho mỗi lần băm mật khẩu.** Mỗi lần tạo hash mật khẩu phải dùng salt ngẫu nhiên riêng. Hai tài khoản đăng ký cùng mật khẩu phải có salt và hash lưu trữ khác nhau.
- **`SEC-A04-06` · `CWE-916` — Dùng chi phí băm mật khẩu theo ngưỡng đã chọn.** Hash mật khẩu được tạo khi đăng ký phải đáp ứng ngưỡng của quy tắc đánh giá trong manifest. Với BCrypt, ngưỡng hiện tại của dự án là cost tối thiểu 10. Đối chiếu cost trong cấu hình encoder với cost mã hóa trong hash lưu thực tế.

## A05:2025 — Injection

- **`SEC-A05-01` · `CWE-89` — Tách dữ liệu đầu vào khỏi cấu trúc truy vấn.** Truy vấn JPA và JDBC phải bind giá trị lấy từ yêu cầu qua tham số. Nếu có cấu trúc truy vấn được chọn động, lựa chọn đó phải giới hạn trong các giá trị do server định nghĩa.
- **`SEC-A05-04` · `CWE-93` — Bảo vệ trường người nhận của email OTP.** Trên luồng đăng ký và gửi lại OTP, backend phải xác thực địa chỉ người nhận trước khi chuyển tới SMTP. Ký tự CR và LF từ đầu vào phải bị loại bỏ hoặc từ chối trước khi ghi trường người nhận.

## A06:2025 — Insecure Design

- **`SEC-A06-01` · `CWE-598` — Giữ thông tin xác thực ngoài query string.** Mật khẩu và OTP phải được gửi trong body của yêu cầu xác thực. Access JWT dùng để gọi API phải được gửi trong header Authorization. Query string không được chứa các giá trị này.
- **`SEC-A06-03` · `CWE-525` — Ngăn trình duyệt lưu phản hồi nhạy cảm.** Phản hồi xác thực, hồ sơ và booking chứa token hoặc thông tin cá nhân phải có chỉ thị Cache-Control: no-store.
- **`SEC-A06-05` · `CWE-602` — Thực thi quy tắc bảo mật và nghiệp vụ ở backend.** Backend phải tự xác thực, phân quyền, kiểm tra trạng thái chuyến và số ghế, đồng thời tính giá đặt vé từ dữ liệu phía server khi xử lý yêu cầu booking.

## A07:2025 — Authentication Failures

- **`SEC-A07-01` · `CWE-613` — Từ chối JWT hết hạn.** Access JWT phải được phát hành với exp theo thời hạn cấu hình. Backend phải kiểm tra exp trên mỗi lần xác thực và từ chối token thiếu exp hoặc đã tới thời điểm hết hạn.
- **`SEC-A07-03` · `CWE-307` — Giới hạn số lần thử đăng nhập.** Backend phải áp dụng hạn mức đăng nhập theo cấu hình. Yêu cầu vượt ngưỡng phải bị chặn với HTTP 429 và Retry-After phù hợp với thời gian chờ.
- **`SEC-A07-05` · `CWE-259` — Loại bỏ mật khẩu xác thực cố định trong mã.** Các đường xác thực bằng mật khẩu chỉ được dùng mật khẩu do người dùng cung cấp hoặc bí mật được cấp có kiểm soát cho tài khoản bootstrap. Mã nguồn không được chứa mật khẩu cố định có thể dùng để xác thực tài khoản.

## A08:2025 — Software or Data Integrity Failures

- **`SEC-A08-02` · `CWE-427` — Kiểm soát chương trình Java được container khởi chạy.** Entrypoint phải phân giải java tới binary được cung cấp bởi image tin cậy. Nếu dùng PATH, các thư mục được tìm trước binary đó phải nằm ngoài quyền ghi của các chủ thể không được phép thay đổi chương trình khởi chạy.
- **`SEC-A08-03` · `CWE-502` — Giới hạn đối tượng được giải tuần tự từ đầu vào.** Backend phải bind JSON vào các kiểu DTO đã xác định, với kiểu đối tượng do server kiểm soát. JWT đầu vào phải được xác thực bằng thuật toán và khóa đã cấu hình, đồng thời kiểm tra claim bắt buộc trước khi dùng cho quyết định bảo mật.
- **`SEC-A08-05` · `CWE-915` — Chỉ cập nhật các thuộc tính được phép.** API hồ sơ chỉ được cập nhật tên và số điện thoại. Thay đổi vai trò phải đi qua chức năng dành cho SUPER_ADMIN và chỉ sử dụng tập vai trò mà server cho phép gán.

## A09:2025 — Security Logging and Alerting Failures

- **`SEC-A09-01` · `CWE-117` — Giữ nguyên cấu trúc bản ghi log.** Dữ liệu không tin cậy phải được mã hóa hoặc chuẩn hóa theo định dạng log để CR, LF và ký tự phân cách không tạo được bản ghi mới hoặc làm sai ranh giới trường.
- **`SEC-A09-02` · `CWE-532` — Giữ dữ liệu nhạy cảm ngoài log.** Các đường ghi log, gồm cả log lỗi, phải loại bỏ mật khẩu, bí mật, JWT và OTP. Thông tin cá nhân phải được che hoặc giới hạn ở dữ liệu cần thiết cho sự kiện.
- **`SEC-A09-03` · `CWE-778` — Ghi nhận các sự kiện bảo mật trong phạm vi.** Ứng dụng phải ghi nhận kết quả đăng nhập, truy cập bị từ chối, yêu cầu vượt hạn mức và thao tác đổi vai trò. Bản ghi phải nhận diện được loại sự kiện và kết quả từ cấu hình log đang đánh giá.

## A10:2025 — Mishandling of Exceptional Conditions

- **`SEC-A10-01` · `CWE-252` — Kiểm tra kết quả thao tác thay đổi trạng thái.** Luồng đổi vai trò, xác minh email và cập nhật số ghế phải kiểm tra kết quả thao tác dữ liệu. Số dòng cập nhật ngoài dự kiến hoặc kết quả thất bại phải đi theo nhánh lỗi phù hợp và không trả thành công sai.
- **`SEC-A10-02` · `CWE-478` — Xử lý giá trị chưa được ánh xạ.** Dispatch mã lỗi và bảng hạn mức phải xử lý rõ giá trị ngoài tập đã định nghĩa. Mã lỗi chưa ánh xạ phải có phản hồi dự phòng phù hợp. Tuyến xác thực thuộc diện giới hạn phải có hạn mức hợp lệ.
- **`SEC-A10-03` · `CWE-484` — Bảo đảm mỗi nhánh switch kết thúc đúng.** Switch xử lý lỗi, xác thực trường và chọn hạn mức phải thực thi đúng nhánh cho giá trị đầu vào. Mọi fall-through có chủ ý phải được ghi rõ và cho kết quả xác định.
- **`SEC-A10-04` · `CWE-460` — Dọn trạng thái khi xảy ra ngoại lệ.** Trên đường ngoại lệ, filter phải dọn security context do nó thiết lập. Thao tác có giao dịch phải giải phóng tài nguyên và rollback các thay đổi cần tính nguyên tử khi giao dịch thất bại.
- **`SEC-A10-05` · `CWE-215` — Ngăn lộ bí mật qua cơ chế debug.** Cấu hình debug, câu lệnh chẩn đoán và biểu diễn đối tượng chứa mật khẩu, JWT hoặc OTP phải che hoặc loại bỏ các giá trị nhạy cảm.
- **`SEC-A10-06` · `CWE-550` — Giới hạn thông tin trong phản hồi lỗi.** Phản hồi lỗi phải dùng mã và thông báo phù hợp cho client, đồng thời loại bỏ stack trace, chi tiết SQL hoặc SMTP và bí mật. Lỗi nghiệp vụ chỉ được trả chi tiết cần thiết để xử lý yêu cầu.
