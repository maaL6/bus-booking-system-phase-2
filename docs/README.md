# Tài liệu

Tài liệu Pha 1 (lúc bàn giao, commit init `cc0ac24`) nằm trong [`phase1/`](phase1/README.md). Các file dưới đây mô
tả những gì đã cải tiến sau đó và hệ thống đang chạy.

| Tài liệu | Nội dung |
|---|---|
| [`improvements.md`](improvements.md) | Vấn đề của Pha 1, cải tiến đã làm, lý do và số liệu chứng minh; đánh đổi và giới hạn còn lại |
| [`architecture.md`](architecture.md) | Kiến trúc Pha 1 và hiện tại, thành phần, mạng Docker, đường đi của request, cấu hình khuyến nghị |
| [`design-patterns.md`](design-patterns.md) | Các pattern đã áp dụng, ở đâu trong code và vì sao |
| [`api-changes.md`](api-changes.md) | Thay đổi hợp đồng API: RS256, phân trang, `Idempotency-Key`, mã lỗi mới, hạn mức ở gateway |
| [`database-changes.md`](database-changes.md) | Migration V17–V20, bảng mới, cách trừ ghế, tách đọc/ghi, backup và khôi phục |
| [`api-gateway.md`](api-gateway.md) | Thiết kế chi tiết API Gateway và load balancer biên |
| [`running-guide.md`](running-guide.md) | Chạy hệ thống bằng Docker Compose, các overlay, smoke test, lỗi thường gặp |
| [`results/performance.md`](results/performance.md) | Kết quả đo hiệu năng trước/sau (cùng 4 CPU) |
| [`results/availability.md`](results/availability.md) | Kết quả đo khả năng chịu lỗi trước/sau |
| [`openapi.json`](openapi.json) | Đặc tả OpenAPI hiện tại |

Đọc theo thứ tự gợi ý: `improvements.md` → `architecture.md` → `design-patterns.md`, rồi tra cứu các file còn lại
khi cần.
