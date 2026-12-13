# Kiểm thử tải

Thư mục gồm ba bộ đo độc lập, dữ liệu dùng chung và số liệu đã đo. Báo cáo kết quả nằm ở `docs/results/`.

| Thư mục | Là gì | Báo cáo |
|---|---|---|
| [`phase1-locust/`](phase1-locust/) | Baseline Pha 1: Locust GET chuyến / POST booking trên Kaggle CPU, notebook và hướng dẫn chạy ([`load_testing.md`](phase1-locust/load_testing.md)) | [`docs/results/phase1-load-test.md`](../docs/results/phase1-load-test.md) |
| [`availability/`](availability/) | Kịch bản chịu lỗi A0–A6 và tranh ghế S3 bằng k6, chạy trên Kaggle CPU (`kaggle_runner.py`, notebook) | [`docs/results/availability.md`](../docs/results/availability.md) |
| [`perf/`](perf/) | Harness k6 so sánh commit init với mã hiện tại trên Docker cùng ngân sách 4 CPU (xem [`perf/README.md`](perf/README.md)) | [`docs/results/performance.md`](../docs/results/performance.md) |
| [`datasets/`](datasets/) | Fixture nhỏ của Pha 1 và script sinh bộ dữ liệu lớn | |

Số liệu trong [`results/`](results/):

| Thư mục | Sinh bởi |
|---|---|
| `phase1_baseline/` | `phase1-locust/` (CSV, log, biểu đồ; `notebook-figures/` là ảnh xuất từ notebook) |
| `availability_kaggle/` | `availability/` |
| `phase2_before_after/` | `perf/`, lần đo 1 (init so với bản hiện tại) |
| `phase2_topology/` | `perf/`, lần đo 2 (13/12/2026: tách nhóm backend hay gộp) |
| `phase2_indexes/` | `EXPLAIN` minh chứng cho migration V17 |
