# Tài liệu Pha 1

Bản tài liệu đúng như lúc bàn giao Pha 1 (commit init `cc0ac24`), giữ lại để đối chiếu. Hệ thống khi đó gồm một
backend Spring Boot, PostgreSQL và Mailpit.

Tài liệu cho các cải tiến sau Pha 1 nằm ở `docs/` (ngoài thư mục này). `docs/openapi.json` là đặc tả API hiện tại,
được test hợp đồng API và gateway đọc trực tiếp.

| File | Nội dung |
|---|---|
| [`01-overview-and-requirements.md`](01-overview-and-requirements.md) | Tổng quan và yêu cầu hệ thống |
| [`02-database-design.md`](02-database-design.md) | Thiết kế database (Flyway V1–V16) |
| [`03-system-architecture.md`](03-system-architecture.md) | Kiến trúc hệ thống Pha 1 |
| [`04-api-design.md`](04-api-design.md) | Thiết kế API |
| [`05-source-code-design.md`](05-source-code-design.md) | Tổ chức mã nguồn |
| [`06-running-guide.md`](06-running-guide.md) | Hướng dẫn chạy |
| [`openapi.json`](openapi.json) | Đặc tả OpenAPI lúc init |
| [`load-test-results.md`](load-test-results.md) | Kết quả kiểm thử tải Pha 1 (Locust, Kaggle CPU) |

Đường dẫn nhắc trong các file `01`–`06` là đường dẫn lúc init. Một số đường dẫn đã đổi sau khi sắp xếp lại repo,
ví dụ `load-tests/scripts/` nay là `load-tests/phase1-locust/`.
