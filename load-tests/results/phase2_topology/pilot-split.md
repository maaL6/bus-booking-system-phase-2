# Thử cách chia CPU giữa hai nhóm backend (13/12/2026)

Mục đích: chọn cách chia 1,4 CPU của tầng backend giữa nhóm ghi (`backend`: đặt vé, tài khoản, admin) và
nhóm đọc (`backend-read`: tìm chuyến, chi tiết chuyến, tra địa điểm) cho đích `current` trước lần đo chính
thức. Các tầng khác giữ nguyên (tổng 4,0 CPU, xem `load-tests/perf/compose.current.yaml`).

Cách đo: một lần đo mỗi cấu hình, nấc tải 30 s, cùng stack, cùng fixture, `run.sh` reset dữ liệu và làm nóng
trước mỗi lần; mã của nhánh `perf/ha-correctness`. Đây là phép thử để chọn cấu hình, không phải số liệu báo
cáo: một lần đo, nấc ngắn hơn lần đo chính thức (S1 dùng 60 s).

| Mỗi replica: ghi / đọc | Tổng: ghi / đọc | S1 tìm chuyến (p95 < 300 ms) | S2 đặt vé (p95 < 500 ms) |
|---|---|---:|---:|
| 0,4 / 0,3 | 0,8 / 0,6 | 800 req/s | 800 req/s |
| 0,45 / 0,25 | 0,9 / 0,5 | 400 req/s | 800 req/s |
| 0,5 / 0,2 | 1,0 / 0,4 | 200 req/s | 1.200 req/s |

Năng lực là nấc cao nhất mà nó và mọi nấc thấp hơn đạt ngưỡng p95, lỗi dưới 1 %, không bỏ request; các nấc
là 50, 100, 200, 400, 800, 1.600… (S1) và 100, 200, 400, 800, 1.200, 1.600… (S2).

Kết luận:

- CPU dồn cho nhóm ghi thì đặt vé tăng (800 → 1.200 req/s ở 1,0 CPU) nhưng tìm chuyến giảm mạnh hơn nhiều
  (800 → 200 req/s ở 0,4 CPU). Cache `redis-app` không cứu được nhóm đọc: phần lớn chi phí mỗi request là công
  việc của chính JVM (HTTP, JSON, bảo mật), không phải truy vấn PostgreSQL.
- 0,4 / 0,3 là cách chia duy nhất không kém hơn ở cả hai đường, nên được giữ làm mặc định của harness.
- Với hai nhóm tách rời, CPU của nhóm này không cho nhóm kia mượn được: đó là cái giá của việc tách nhóm, và
  là điều đích `current-pooled` (một nhóm 2 × 0,7 cho mọi route) đo trong lần đo chính thức.

Số liệu từng nấc: `pilot-split-*.csv` (sinh bởi `load-tests/perf/report/summarize.py`). Máy bận thêm 0,4–1,5
nhân trong các lần đo, dưới ngưỡng loại 3 nhân.
