# Kết quả kiểm thử bảo mật staging

Báo cáo ghi nhận kết quả trên commit `aad79a277f9af711b674ab4c43d6742b5c28b27e`.

## Các vấn đề bảo mật quan sát được

### 1. Giới hạn yêu cầu ngừng hoạt động khi Redis gặp sự cố

Khi Redis bị ngắt, cơ chế giới hạn yêu cầu dựa trên Redis cho phép lưu lượng tiếp tục đi qua (**fail-open**). Điều này có thể tạo điều kiện gửi vượt hạn mức trong thời gian Redis không hoạt động.

Trong thử nghiệm, các kiểm tra xác thực và phân quyền vẫn hoạt động: yêu cầu ẩn danh và hành khách bị từ chối khi truy cập chức năng quản trị; quản trị viên hợp lệ vẫn có thể truy cập.

- **CWE:** Chưa xác định.
- **Bằng chứng:** [Kiểm tra DEP-01–04](round10-github-evidence/zap-evidence-clean-1/checks.json) · [Quan sát gateway](round10-github-evidence/zap-evidence-gateway-clean-1/component-results.json).

### 2. Một tài khoản có thể đặt toàn bộ ghế của chuyến xe thử nghiệm

Một tài khoản đã giữ cả 10 ghế của chuyến xe thử nghiệm thông qua hai đặt chỗ hợp lệ. Bản được kiểm tra không quy định hạn mức tích lũy theo tài khoản.

Đây là rủi ro lạm dụng cần đối chiếu với chính sách kinh doanh; bằng chứng hiện có chưa đủ để khẳng định đây là lỗ hổng.

- **CWE:** Chưa xác định.
- **Bằng chứng:** [Kết quả kiểm thử backend](round10-github-evidence/zap-evidence-backend-clean-1/component-results.json).

### 3. Môi trường thử nghiệm sử dụng HTTP

Gateway trong môi trường thử nghiệm sử dụng HTTP trên mạng cô lập và không mở cổng ra máy chủ. Nếu cấu hình HTTP tương tự được sử dụng để truyền thông tin xác thực qua mạng không tin cậy, dữ liệu có thể bị đọc trên đường truyền.

- **CWE liên quan:** CWE-319, nếu dữ liệu nhạy cảm thực sự được truyền không mã hóa qua mạng không tin cậy.
- **Giới hạn:** Chưa kiểm tra cấu hình TLS của môi trường production.
- **Bằng chứng:** [Cấu hình cô lập](round10-github-evidence/zap-evidence-clean-1/isolation.txt).

## Cảnh báo do ZAP ghi nhận

Hai lần chạy sạch ghi nhận cùng bốn cảnh báo trên `POST /api/auth/login`. Tất cả có mức rủi ro **Informational** và liên quan đến tín hiệu của luồng xác thực; các cảnh báo này không tự chứng minh có lỗ hổng.

| Quy tắc ZAP | Mức rủi ro | Độ tin cậy | Đường dẫn | Message ID | Kiểm thử | CWE |
|---|---|---|---|---|---|---|
| `10111` | Thông tin | Cao | `/api/auth/login` | `17` | `AUTH-07` | Không có |
| `10112` | Thông tin | Trung bình | `/api/auth/login` | `25` | `AUTH-05` | Không có |
| `10111` | Thông tin | Cao | `/api/auth/login` | `41` | `OBJ-05` | Không có |
| `10111` | Thông tin | Cao | `/api/auth/login` | `62` | `ROOT-03` | Không có |

- **Phiên bản ZAP:** 2.17.0.
- **Chế độ:** Safe; Passive scan.
- **Số quy tắc thụ động:** 62.
- **Báo cáo gốc:** [Clean-1](round10-github-evidence/zap-evidence-clean-1/zap-report.json) · [Clean-2](round10-github-evidence/zap-evidence-clean-2/zap-report.json).
