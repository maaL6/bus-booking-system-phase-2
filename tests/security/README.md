# Bộ kiểm thử bảo mật Bus Booking

Bộ kiểm thử đánh giá [28 tiêu chí SEC đã chốt](../../docs/security-assessment-scope.md). [Manifest phạm vi và ma trận bằng chứng](scope.json) ghi danh tính hoặc quan hệ sở hữu, assertion, đối chứng, nguồn và điều kiện nghiệm thu của từng tiêu chí. Hướng dẫn chuẩn bị, bàn giao ca đêm và đối chiếu baseline nằm trong [runbook vận hành](../../docs/security-runbook.md).

Chạy từ thư mục gốc với Python 3.10+, JDK 21 và Docker. Trên macOS, dùng `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` nếu Java mặc định khác phiên bản.

```sh
python3 tests/security/run.py --validate
python3 tests/security/run.py --mode quick --owner operator
python3 tests/security/run.py --mode full --owner operator --triage-owner security-team
python3 tests/security/run.py --long --owner operator --triage-owner security-team
python3 tests/security/run.py --case race-invariant-3 --owner operator
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tests/security -p test_report.py
```

Lệnh không có `--mode` chạy chế độ đầy đủ. `--long` là cách gọi tương thích của `--mode long`. Mỗi lượt tạo thư mục riêng dưới `target/security/` hoặc nhận thư mục mới qua `--output`. Lưu `manifest.json`, `results.json` và `summary.md`. Cổng ứng dụng và dữ liệu fixture dùng riêng cho mỗi lượt.

Chế độ mặc định trả mã theo kết quả thực thi. Thêm `--require-acceptance` khi dùng cổng nghiệm thu bảo mật. Nếu thực thi đạt nhưng nghiệm thu còn điều kiện chưa đạt, lệnh vẫn ghi đủ artifact và trả mã `3`. Danh sách điều kiện và blocker nằm ở `security_acceptance` trong `results.json`.

Checkout hiện tại có backend và Swagger UI. Manifest ghi Client Spider và E2E của frontend sản phẩm là `MISSING`, đồng thời báo kết quả độc lập của bốn vai trò qua HTTP. Active Scan thuộc năng lực chưa đo của lượt này.

### Ma trận phân quyền SEC-A01-01

Chạy riêng 32 operation × bốn danh tính (128 ca), cộng hai ca USER khác đọc/hủy booking của chủ:

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 21) # macOS; trên Linux đặt JAVA_HOME tới JDK 21
export PATH="$JAVA_HOME/bin:$PATH"
python3 tests/security/authorization_matrix.py --output target/security/authorization-matrix.json
```

Lệnh build ứng dụng, tạo PostgreSQL và Mailpit tạm qua Docker rồi xóa fixture. Dùng JWT thật, OTP từ Mailpit, request HTTP tới backend trên loopback và dữ liệu tổng hợp; tăng quota auth trong fixture để ma trận không phụ thuộc rate limit. File output phải chưa tồn tại. Kết quả JSON chỉ ghi operation, actor, status và assertion, không ghi token/body. Mỗi request bị từối có body mutation được so hash các bảng nghiệp vụ trước/sau; response thành công được kiểm tra nội dung. Kiểm tra tập operation từ OpenAPI đảm bảo không bỏ sót hoặc lặp tổ hợp. Ca đối chứng và phạm vi được mô tả trong [ma trận](../../docs/security-sec-a01-01-authorization-matrix.md). Runner này không thay thế suite đánh giá hay quét ZAP thụ động; các ca JWT sai, thu hồi quyền và boundary role vẫn nằm ở suite/hành trình liên quan.
