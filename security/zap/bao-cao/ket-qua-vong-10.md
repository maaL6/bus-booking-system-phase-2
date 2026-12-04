# Báo cáo kiểm thử bảo mật staging — vòng 10

Kết quả dưới đây thuộc lần chạy trên commit nguồn [`aad79a277f9af711b674ab4c43d6742b5c28b27e`](https://github.com/maaL6/bus-booking-system-phase-2/commit/aad79a277f9af711b674ab4c43d6742b5c28b27e), với phiên bản bài tập `f75202b930712d6ddacaf841846a44b4c4d201c0`. Đây là bằng chứng lịch sử, không phải kết quả chạy trên commit sau khi hợp nhất vào `security`.

[Cổng bảo mật staging](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/47268211798/job/144826042388) **đã đạt**. Hai lần chạy sạch khớp nhau ở 134 kiểm tra, mỗi lần có 84 giao dịch liên kết với ZAP; mỗi lần kiểm tra thành phần có 104 kiểm thử backend và 34 kiểm thử gateway. ZAP 2.17.0 chạy ở chế độ an toàn, chỉ quét thụ động, và hàng đợi thụ động trống sau lưu lượng cuối cùng. Môi trường gồm gateway và backend dựng từ mã nguồn, PostgreSQL, Redis và Mailpit cô lập với dữ liệu giả lập. [Lần chạy GitHub Actions](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/47268211798) · [So sánh hai lần chạy](round10-github-evidence/clean-run-comparison.json).

Ba trường hợp đối chứng cố ý gây lỗi khiến tổng trạng thái workflow lịch sử báo thất bại, dù cổng staging đạt: vi phạm header chặn `CFG-01`, thiếu liên kết giao dịch `CATALOG-01` cho kết quả không hợp lệ, và thiếu image gateway cũng cho kết quả không hợp lệ. [Đối chứng assertion](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/47268211798/job/144824052821) · [Thiếu bằng chứng](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/47268211798/job/144824052752) · [Thiếu điều kiện chạy](https://github.com/maaL6/bus-booking-system-phase-2/actions/runs/47268211798/job/144824052805).

## Các hành vi đã quan sát

- Người không sở hữu đặt chỗ nhận 403 khi hủy; đặt chỗ vẫn xác nhận và còn chín ghế. Chủ sở hữu, ADMIN và SUPER_ADMIN hủy thành công các đặt chỗ riêng; PostgreSQL ghi nhận trạng thái đã hủy và mười ghế trống. Hủy lại trả 400 và số ghế không đổi. [Bằng chứng gateway và cơ sở dữ liệu](round10-github-evidence/zap-evidence-clean-1/checks.json).
- Cập nhật hồ sơ ẩn danh hoặc chứa trường không được hỗ trợ bị từ chối; cập nhật hợp lệ được chấp nhận. USER và ADMIN không thể thay đổi vai trò mục tiêu; SUPER_ADMIN có thể cấp và thu hồi ADMIN. Hành khách không thể tạo, sửa hoặc hủy chuyến xe quản trị; ADMIN có thể thực hiện cả ba thao tác. [Kiểm tra hồ sơ, vai trò và chuyến xe](round10-github-evidence/zap-evidence-clean-2/checks.json).
- Mã xác minh sai làm tăng một lần thử thất bại mà không kích hoạt tài khoản. Gửi lại trong thời gian chờ không tạo thêm email; gửi lại đủ điều kiện tạo thêm một email và đặt lại thử thách. Xác minh thành công tiêu thụ thử thách; yêu cầu lặp lại và gửi lại không đủ điều kiện giữ nguyên trạng thái.
- Redis hoạt động bình thường trả 429 cho các nhóm giới hạn theo IP và người dùng. Gateway từ chối các yêu cầu vượt giới hạn hoặc sai kiểu dữ liệu được chọn mà không làm thay đổi hồ sơ hay chuyến xe.
- Chỉ hành khách được tạo đặt chỗ; cả hai vai trò quản trị bị từ chối và số đặt chỗ, số ghế không đổi. [Kết quả backend](round10-github-evidence/zap-evidence-backend-clean-1/component-results.json).

## Giới hạn được ghi nhận

- Một tài khoản thử nghiệm giữ cả 10 ghế của chuyến xe qua hai đặt chỗ hợp lệ. Bản được kiểm tra không quy định hạn mức tích lũy theo tài khoản; chưa xác định CWE cho chính sách này. [Quan sát phân bổ](round10-github-evidence/zap-evidence-backend-clean-1/component-results.json).
- Khi Redis bị ngắt trong môi trường cô lập, yêu cầu ẩn danh và hành khách vẫn chịu kiểm tra phân quyền, còn quản trị viên hợp lệ vẫn đọc được dữ liệu. Giới hạn dựa trên Redis vận hành theo chính sách cho phép khi lỗi (fail-open); chưa xác định CWE cho chính sách này. [DEP-01–04](round10-github-evidence/zap-evidence-clean-1/checks.json) · [Quan sát gateway](round10-github-evidence/zap-evidence-gateway-clean-1/component-results.json).
- Môi trường thử nghiệm không mở cổng ra máy chủ và dùng HTTP trên mạng cô lập. Truyền dữ liệu không mã hóa là vấn đề triển khai, có thể thuộc CWE-319 nếu thông tin xác thực đi qua mạng không tin cậy. Cấu hình TLS production và khả năng chịu tải kéo dài nằm ngoài phạm vi. [Cấu hình cô lập](round10-github-evidence/zap-evidence-clean-1/isolation.txt).

## Cảnh báo ZAP

Các cảnh báo chỉ mang tính thông tin về luồng xác thực; không có mã CWE dương trong báo cáo đã loại dữ liệu nhạy cảm. Hai lần chạy sạch và hai đối chứng có báo cáo ZAP đều ghi cùng bốn bản ghi trên `/api/auth/login`: quy tắc `10111`, độ tin cậy cao, message `17` (`AUTH-07`), `41` (`OBJ-05`), `62` (`ROOT-03`); và quy tắc `10112`, độ tin cậy trung bình, message `25` (`AUTH-05`). Xem báo cáo gốc: [chạy sạch 1](round10-github-evidence/zap-evidence-clean-1/zap-report.json), [chạy sạch 2](round10-github-evidence/zap-evidence-clean-2/zap-report.json), [đối chứng assertion](round10-github-evidence/zap-evidence-synthetic-failure/zap-report.json), [đối chứng thiếu bằng chứng](round10-github-evidence/zap-evidence-missing-evidence/zap-report.json). Đối chứng thiếu điều kiện dừng trước khi ZAP khởi động: [chẩn đoán](round10-github-evidence/zap-evidence-missing-prerequisite/services.txt).

## Đánh giá độc lập

Báo cáo đánh giá độc lập vòng 10 chấm **120/120**: hiểu ứng dụng và phạm vi 20/20, thiết kế kiểm tra 35/35, thực thi và sử dụng ZAP 15/15, GitHub Actions và khả năng tái lập 20/20, bằng chứng và giải thích 10/10, cộng điểm rà soát 20/20. Kết luận là đạt trong phạm vi staging đã đóng băng; đánh giá này cũng chỉ áp dụng cho commit nguồn nêu trên. Khuyến nghị giữ việc đối chiếu quan sát gateway với trạng thái đã lưu, và có thể bổ sung danh sách quy tắc thụ động được bật để so sánh các image ZAP về sau.
