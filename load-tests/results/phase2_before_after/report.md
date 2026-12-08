# Kết quả đo tải trước/sau Pha 2

Sinh bởi `load-tests/perf/report/summarize.py`. Độ trễ chỉ tính trên phản hồi được chấp nhận; tỷ lệ lỗi đứng cạnh. Số trong ngoặc là nhỏ nhất–lớn nhất giữa các lần đo.

## S0

| Nấc | Loại request | Đích | Lần đo | req/s thành công | p50 ms | p95 ms | p99 ms | Lỗi | Phản hồi (byte) | Bỏ rơi | Ghi chú |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| closed_20vu | all | init | 3 | 49.0 | 8.7 | 11.8 (11.8–12.0) | 16.9 | 0.00 % | – | 0 |  |
| closed_20vu | all | current | 3 | 49.5 | 3.3 | 8.8 (8.3–9.4) | 12.9 | 0.00 % | – | 0 |  |
| closed_20vu | all | current-nocache | 3 | 49.6 | 3.0 | 8.8 (8.8–9.0) | 11.2 | 0.00 % | – | 0 |  |
| closed_20vu | search_route_date | init | 3 | 36.0 | 9.2 | 12.3 (12.1–12.6) | 17.6 | 0.00 % | 3694 | 0 |  |
| closed_20vu | search_route_date | current | 3 | 37.0 | 3.3 | 8.9 (8.3–9.2) | 12.5 | 0.00 % | 3667 | 0 |  |
| closed_20vu | search_route_date | current-nocache | 3 | 37.0 | 3.1 | 8.8 (8.8–8.9) | 11.4 | 0.00 % | 3718 | 0 |  |
| closed_20vu | trip_detail | init | 3 | 12.8 | 1.0 | 1.6 (1.6–1.7) | 4.2 | 0.00 % | 518 | 0 |  |
| closed_20vu | trip_detail | current | 3 | 12.6 | 3.2 | 8.6 (8.3–9.7) | 15.6 | 0.00 % | 519 | 0 |  |
| closed_20vu | trip_detail | current-nocache | 3 | 12.6 | 2.8 | 8.4 (8.3–9.4) | 10.3 | 0.00 % | 518 | 0 |  |

CPU trung bình (% của một nhân) và RSS đỉnh (MiB) trong cả lần đo, theo service:

| Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker | k6 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| init | 72 % / 224 | 7 % / 447 | – | – | – | – | – | 5 % / 68 |
| current | 2 % / 273 | 16 % / 1013 | 4 % / 478 | 1 % / 16 | 1 % / 17 | 7 % / 208 | 1 % / 374 | 5 % / 70 |
| current-nocache | 2 % / 272 | 15 % / 961 | 5 % / 493 | 1 % / 11 | 1 % / 17 | 8 % / 206 | 1 % / 379 | 5 % / 69 |

## S1

Năng lực (nấc cao nhất đạt p95 < 300 ms, lỗi < 1%, không bỏ rơi request):

- `init`: 100 req/s
- `current`: 1600 req/s
- `current-nocache`: 1600 req/s

| Nấc | Loại request | Đích | Lần đo | req/s thành công | p50 ms | p95 ms | p99 ms | Lỗi | Phản hồi (byte) | Bỏ rơi | Ghi chú |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| step_50 | all | init | 3 | 50.0 | 8.0 | 13.9 (13.8–14.1) | 17.6 | 0.00 % | – | 0 |  |
| step_50 | all | current | 3 | 50.0 | 3.4 | 7.5 (7.3–8.3) | 10.6 | 0.00 % | – | 0 |  |
| step_50 | all | current-nocache | 3 | 50.0 | 3.2 | 7.6 (7.6–8.0) | 10.3 | 0.00 % | – | 0 |  |
| step_50 | search_route | init | 3 | 4.9 | 13.9 | 18.6 (18.2–18.6) | 19.9 | 0.00 % | 455891 | 0 |  |
| step_50 | search_route | current | 3 | 5.0 | 4.9 | 10.3 (9.1–10.5) | 13.1 | 0.00 % | 10421 | 0 |  |
| step_50 | search_route | current-nocache | 3 | 5.4 | 4.9 | 10.1 (9.8–10.1) | 12.5 | 0.00 % | 10426 | 0 |  |
| step_50 | search_route_date | init | 3 | 35.1 | 8.1 | 9.7 (9.6–9.8) | 10.9 | 0.00 % | 3710 | 0 |  |
| step_50 | search_route_date | current | 3 | 35.2 | 3.3 | 7.1 (7.0–7.6) | 9.5 | 0.00 % | 3676 | 0 |  |
| step_50 | search_route_date | current-nocache | 3 | 35.5 | 3.0 | 7.2 (7.2–7.7) | 9.0 | 0.00 % | 3673 | 0 |  |
| step_50 | trip_detail | init | 3 | 10.1 | 1.0 | 1.4 (1.3–1.5) | 1.9 | 0.00 % | 518 | 0 |  |
| step_50 | trip_detail | current | 3 | 9.9 | 3.2 | 6.8 (6.6–7.6) | 9.4 | 0.00 % | 518 | 0 |  |
| step_50 | trip_detail | current-nocache | 3 | 9.8 | 2.9 | 7.2 (7.0–7.7) | 9.6 | 0.00 % | 518 | 0 |  |
| step_100 | all | init | 3 | 100.0 | 6.5 | 11.7 (11.6–12.1) | 14.9 | 0.00 % | – | 0 |  |
| step_100 | all | current | 3 | 100.0 | 2.4 | 4.8 (4.7–5.0) | 10.6 | 0.00 % | – | 0 |  |
| step_100 | all | current-nocache | 3 | 100.0 | 2.2 | 5.2 (5.1–5.4) | 7.5 | 0.00 % | – | 0 |  |
| step_100 | search_route | init | 3 | 10.3 | 11.7 | 15.7 (15.3–16.1) | 17.6 | 0.00 % | 437556 | 0 |  |
| step_100 | search_route | current | 3 | 9.8 | 3.3 | 6.7 (6.5–6.8) | 10.4 | 0.00 % | 10422 | 0 |  |
| step_100 | search_route | current-nocache | 3 | 10.2 | 3.7 | 7.2 (6.9–7.4) | 9.4 | 0.00 % | 10414 | 0 |  |
| step_100 | search_route_date | init | 3 | 70.0 | 6.6 | 8.1 (8.0–8.1) | 9.0 | 0.00 % | 3693 | 0 |  |
| step_100 | search_route_date | current | 3 | 70.4 | 2.4 | 4.4 (4.4–4.5) | 10.3 | 0.00 % | 3714 | 0 |  |
| step_100 | search_route_date | current-nocache | 3 | 69.3 | 2.1 | 4.4 (4.3–4.8) | 6.8 | 0.00 % | 3690 | 0 |  |
| step_100 | trip_detail | init | 3 | 20.1 | 0.8 | 1.4 (1.1–1.4) | 2.1 | 0.00 % | 518 | 0 |  |
| step_100 | trip_detail | current | 3 | 20.1 | 2.3 | 4.3 (4.2–4.3) | 8.3 | 0.00 % | 518 | 0 |  |
| step_100 | trip_detail | current-nocache | 3 | 20.5 | 2.0 | 4.4 (3.9–4.6) | 6.8 | 0.00 % | 519 | 0 |  |
| step_200 | all | init | 3 | 109.0 | 5207.3 | 9584.0 (9526.6–9596.9) | 9899.1 | 20.68 % | – | 1970 |  |
| step_200 | all | current | 3 | 200.0 | 1.8 | 3.4 (3.4–3.5) | 10.7 | 0.00 % | – | 0 |  |
| step_200 | all | current-nocache | 3 | 200.0 | 1.7 | 3.6 (3.5–3.7) | 5.6 | 0.00 % | – | 0 |  |
| step_200 | search_route | init | 3 | 11.1 | 5355.8 | 9596.3 (9362.4–9621.6) | 9898.6 | 21.34 % | 444688 | 1970 |  |
| step_200 | search_route | current | 3 | 20.6 | 2.3 | 4.9 (4.7–5.0) | 10.6 | 0.00 % | 10422 | 0 |  |
| step_200 | search_route | current-nocache | 3 | 20.3 | 3.2 | 5.3 (5.2–5.4) | 7.9 | 0.00 % | 10427 | 0 |  |
| step_200 | search_route_date | init | 3 | 76.4 | 5238.9 | 9579.2 (9545.1–9584.3) | 9899.0 | 20.61 % | 3751 | 1970 |  |
| step_200 | search_route_date | current | 3 | 138.8 | 1.8 | 3.0 (3.0–3.1) | 11.2 | 0.00 % | 3688 | 0 |  |
| step_200 | search_route_date | current-nocache | 3 | 139.0 | 1.6 | 2.7 (2.6–2.7) | 4.5 | 0.00 % | 3658 | 0 |  |
| step_200 | trip_detail | init | 3 | 21.5 | 5271.1 | 9583.3 (9458.8–9666.4) | 9909.3 | 20.59 % | 518 | 1970 |  |
| step_200 | trip_detail | current | 3 | 40.6 | 1.9 | 3.0 (3.0–3.1) | 15.5 | 0.00 % | 518 | 0 |  |
| step_200 | trip_detail | current-nocache | 3 | 40.7 | 1.6 | 2.6 (2.6–2.6) | 4.2 | 0.00 % | 518 | 0 |  |
| step_400 | all | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | – | 3561 |  |
| step_400 | all | current | 3 | 400.0 | 1.3 | 2.5 (2.3–2.6) | 8.5 | 0.00 % | – | 0 |  |
| step_400 | all | current-nocache | 3 | 400.0 | 1.1 | 2.7 (2.6–2.7) | 4.1 | 0.00 % | – | 0 |  |
| step_400 | search_route | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 3561 |  |
| step_400 | search_route | current | 3 | 40.9 | 1.4 | 3.5 (3.4–3.7) | 16.7 | 0.00 % | 10423 | 0 |  |
| step_400 | search_route | current-nocache | 3 | 39.5 | 2.4 | 3.8 (3.8–4.0) | 5.3 | 0.00 % | 10425 | 0 |  |
| step_400 | search_route_date | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 3561 |  |
| step_400 | search_route_date | current | 3 | 278.8 | 1.2 | 2.1 (2.0–2.2) | 8.5 | 0.00 % | 3683 | 0 |  |
| step_400 | search_route_date | current-nocache | 3 | 279.3 | 1.1 | 1.9 (1.8–1.9) | 3.3 | 0.00 % | 3677 | 0 |  |
| step_400 | trip_detail | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 3561 |  |
| step_400 | trip_detail | current | 3 | 80.8 | 1.3 | 2.1 (2.0–2.2) | 12.0 | 0.00 % | 518 | 0 |  |
| step_400 | trip_detail | current-nocache | 3 | 79.8 | 1.1 | 1.8 (1.8–1.9) | 3.2 | 0.00 % | 518 | 0 |  |
| step_800 | all | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | – | 24001 |  |
| step_800 | all | current | 3 | 800.0 | 0.9 | 1.7 (1.7–1.7) | 12.9 | 0.00 % | – | 0 |  |
| step_800 | all | current-nocache | 3 | 800.0 | 0.8 | 2.0 (2.0–2.1) | 2.9 | 0.00 % | – | 0 |  |
| step_800 | search_route | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 24001 |  |
| step_800 | search_route | current | 3 | 79.5 | 0.9 | 2.5 (2.4–2.5) | 16.4 | 0.00 % | 10424 | 0 |  |
| step_800 | search_route | current-nocache | 3 | 80.3 | 1.9 | 2.8 (2.7–2.8) | 4.4 | 0.00 % | 10422 | 0 |  |
| step_800 | search_route_date | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 24001 |  |
| step_800 | search_route_date | current | 3 | 560.2 | 0.9 | 1.5 (1.4–1.5) | 12.3 | 0.00 % | 3685 | 0 |  |
| step_800 | search_route_date | current-nocache | 3 | 561.0 | 0.8 | 1.2 (1.2–1.3) | 2.4 | 0.00 % | 3688 | 0 |  |
| step_800 | trip_detail | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 24001 |  |
| step_800 | trip_detail | current | 3 | 160.6 | 0.9 | 1.5 (1.4–1.5) | 12.5 | 0.00 % | 518 | 0 |  |
| step_800 | trip_detail | current-nocache | 3 | 158.9 | 0.7 | 1.1 (1.1–1.2) | 2.3 | 0.00 % | 518 | 0 |  |
| step_1600 | all | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | – | 72001 |  |
| step_1600 | all | current | 3 | 1600.0 | 0.9 | 14.2 (9.0–355.2) | 58.1 | 0.00 % | – | 0 |  |
| step_1600 | all | current-nocache | 3 | 1600.0 | 0.8 | 3.9 (3.1–19.5) | 44.9 | 0.00 % | – | 0 |  |
| step_1600 | search_route | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 72001 |  |
| step_1600 | search_route | current | 3 | 159.4 | 0.9 | 15.6 (9.8–354.4) | 60.9 | 0.00 % | 10425 | 0 |  |
| step_1600 | search_route | current-nocache | 3 | 159.7 | 2.1 | 5.7 (4.2–25.8) | 48.8 | 0.00 % | 10422 | 0 |  |
| step_1600 | search_route_date | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 72001 |  |
| step_1600 | search_route_date | current | 3 | 1122.3 | 0.8 | 13.8 (9.0–356.9) | 57.9 | 0.00 % | 3686 | 0 |  |
| step_1600 | search_route_date | current-nocache | 3 | 1119.3 | 0.8 | 3.7 (2.8–18.5) | 44.9 | 0.00 % | 3689 | 0 |  |
| step_1600 | trip_detail | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 72001 |  |
| step_1600 | trip_detail | current | 3 | 319.4 | 1.0 | 15.0 (8.3–348.2) | 57.8 | 0.00 % | 518 | 0 |  |
| step_1600 | trip_detail | current-nocache | 3 | 321.1 | 0.7 | 3.4 (2.8–20.6) | 43.0 | 0.00 % | 518 | 0 |  |
| step_2400 | all | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | – | 120001 |  |
| step_2400 | all | current | 3 | 1267.9 | 1237.2 | 5615.1 (5112.0–5787.5) | 7028.6 | 3.77 % | – | 76571 |  |
| step_2400 | all | current-nocache | 3 | 894.8 | 3351.8 | 6201.3 (6175.1–6403.2) | 7926.7 | 6.99 % | – | 83672 |  |
| step_2400 | search_route | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 120001 |  |
| step_2400 | search_route | current | 3 | 126.0 | 1255.4 | 6608.0 (5589.8–6608.3) | 7754.3 | 3.92 % | 10421 | 76571 |  |
| step_2400 | search_route | current-nocache | 3 | 87.5 | 3757.5 | 6945.2 (6892.6–7254.7) | 8508.7 | 7.00 % | 10426 | 83672 |  |
| step_2400 | search_route_date | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 120001 |  |
| step_2400 | search_route_date | current | 3 | 887.6 | 1257.4 | 5526.3 (5067.4–5700.0) | 6842.4 | 3.74 % | 3682 | 76571 |  |
| step_2400 | search_route_date | current-nocache | 3 | 628.0 | 3290.7 | 6132.6 (6091.2–6336.3) | 7890.7 | 7.03 % | 3689 | 83672 |  |
| step_2400 | trip_detail | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 120001 |  |
| step_2400 | trip_detail | current | 3 | 254.3 | 1161.8 | 5362.3 (4960.6–5597.0) | 6723.7 | 3.84 % | 518 | 76571 |  |
| step_2400 | trip_detail | current-nocache | 3 | 179.3 | 3261.3 | 5987.6 (5951.6–6091.9) | 7558.1 | 6.87 % | 518 | 83672 |  |
| step_3200 | all | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | – | 168001 |  |
| step_3200 | all | current | 3 | 1266.6 | 982.2 | 2495.4 (2445.1–2779.3) | 5597.7 | 12.25 % | – | 101392 |  |
| step_3200 | all | current-nocache | 3 | 1443.0 | 670.8 | 1660.5 (1398.4–2231.0) | 4412.4 | 12.32 % | – | 92169 |  |
| step_3200 | search_route | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 168001 |  |
| step_3200 | search_route | current | 3 | 127.2 | 1088.5 | 2682.8 (2564.4–2976.6) | 5347.3 | 12.85 % | 10422 | 101392 |  |
| step_3200 | search_route | current-nocache | 3 | 144.6 | 771.6 | 1872.2 (1548.1–2497.0) | 4342.3 | 12.34 % | 10424 | 92169 |  |
| step_3200 | search_route_date | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 168001 |  |
| step_3200 | search_route_date | current | 3 | 890.1 | 969.8 | 2487.9 (2399.4–2724.7) | 5557.8 | 12.24 % | 3696 | 101392 |  |
| step_3200 | search_route_date | current-nocache | 3 | 1012.4 | 664.9 | 1623.8 (1383.4–2185.8) | 4377.6 | 12.44 % | 3700 | 92169 |  |
| step_3200 | trip_detail | init | 3 | 0.0 | 0.0 | 0.0 (0.0–0.0) | 0.0 | 100.00 % | 0 | 168001 |  |
| step_3200 | trip_detail | current | 3 | 249.2 | 990.1 | 2465.7 (2453.2–2777.0) | 5774.4 | 12.40 % | 518 | 101392 |  |
| step_3200 | trip_detail | current-nocache | 3 | 286.0 | 654.1 | 1592.9 (1370.6–2172.4) | 4565.0 | 12.30 % | 518 | 92169 |  |

CPU trung bình (% của một nhân) và RSS đỉnh (MiB) trong cả lần đo, theo service:

| Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker | k6 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| init | 174 % / 242 | 16 % / 1137 | – | – | – | – | – | 21 % / 3008 |
| current | 6 % / 275 | 37 % / 1545 | 23 % / 512 | 2 % / 40 | 0 % / 18 | 7 % / 208 | 0 % / 375 | 28 % / 2851 |
| current-nocache | 17 % / 282 | 30 % / 1501 | 23 % / 513 | 0 % / 17 | 0 % / 17 | 7 % / 207 | 0 % / 379 | 26 % / 2853 |

CPU trung bình theo nấc tải (% của một nhân, trung vị giữa các lần đo):

| Nấc | Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| step_50 | init | 75 % | 8 % | – | – | – | – | – |
| step_50 | current | 2 % | 18 % | 4 % | 1 % | 1 % | 7 % | 0 % |
| step_50 | current-nocache | 3 % | 14 % | 5 % | 1 % | 1 % | 8 % | 1 % |
| step_100 | init | 123 % | 8 % | – | – | – | – | – |
| step_100 | current | 3 % | 23 % | 6 % | 1 % | 0 % | 7 % | 0 % |
| step_100 | current-nocache | 4 % | 19 % | 6 % | 1 % | 1 % | 8 % | 1 % |
| step_200 | init | 196 % | 22 % | – | – | – | – | – |
| step_200 | current | 4 % | 23 % | 9 % | 2 % | 0 % | 7 % | 1 % |
| step_200 | current-nocache | 8 % | 18 % | 10 % | 1 % | 1 % | 8 % | 0 % |
| step_400 | init | 199 % | 20 % | – | – | – | – | – |
| step_400 | current | 5 % | 24 % | 14 % | 2 % | 0 % | 7 % | 0 % |
| step_400 | current-nocache | 11 % | 19 % | 14 % | 0 % | 0 % | 7 % | 0 % |
| step_800 | init | 199 % | 18 % | – | – | – | – | – |
| step_800 | current | 6 % | 26 % | 21 % | 3 % | 0 % | 6 % | 0 % |
| step_800 | current-nocache | 16 % | 22 % | 20 % | 0 % | 0 % | 6 % | 0 % |
| step_1600 | init | 199 % | 18 % | – | – | – | – | – |
| step_1600 | current | 9 % | 54 % | 40 % | 5 % | 0 % | 7 % | 0 % |
| step_1600 | current-nocache | 32 % | 43 % | 39 % | 0 % | 0 % | 7 % | 0 % |
| step_2400 | init | 199 % | 18 % | – | – | – | – | – |
| step_2400 | current | 9 % | 56 % | 44 % | 2 % | 0 % | 7 % | 0 % |
| step_2400 | current-nocache | 25 % | 40 % | 45 % | 0 % | 0 % | 7 % | 0 % |
| step_3200 | init | 199 % | 17 % | – | – | – | – | – |
| step_3200 | current | 11 % | 64 % | 44 % | 2 % | 0 % | 7 % | 0 % |
| step_3200 | current-nocache | 38 % | 59 % | 45 % | 0 % | 0 % | 7 % | 0 % |

Request không được chấp nhận, theo mã HTTP (0 = không có phản hồi: timeout hoặc đứt kết nối):

- `current` lần 1: 0: 17546, 502: 3, 503: 300
- `current` lần 2: 0: 12652, 502: 37, 503: 714, 504: 194
- `current` lần 3: 0: 13689, 502: 21, 503: 1036, 504: 15
- `current-nocache` lần 1: 0: 17027, 502: 13, 503: 895, 504: 19
- `current-nocache` lần 2: 0: 14932, 502: 2, 503: 874, 504: 32
- `current-nocache` lần 3: 0: 16072, 502: 5, 503: 1005, 504: 760
- `init` lần 1: 0: 98745
- `init` lần 2: 0: 98201
- `init` lần 3: 0: 97941

## S1B

| Nấc | Loại request | Đích | Lần đo | req/s thành công | p50 ms | p95 ms | p99 ms | Lỗi | Phản hồi (byte) | Bỏ rơi | Ghi chú |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| unbounded | all | init | 1 | 0.1 | 2285.2 | 2703.8 (2703.8–2703.8) | 2783.4 | 0.00 % | – | 0 |  |
| unbounded | all | current | 1 | 0.1 | 187.1 | 908.7 (908.7–908.7) | 1030.8 | 0.00 % | – | 0 |  |
| unbounded | list_all | init | 1 | 0.1 | 2285.2 | 2703.8 (2703.8–2703.8) | 2783.4 | 0.00 % | 143110341 | 0 |  |
| unbounded | list_all | current | 1 | 0.1 | 187.1 | 908.7 (908.7–908.7) | 1030.8 | 0.00 % | 10470 | 0 |  |

CPU trung bình (% của một nhân) và RSS đỉnh (MiB) trong cả lần đo, theo service:

| Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker | k6 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| init | 15 % / 395 | 73 % / 1222 | – | – | – | – | – | 33 % / 2323 |
| current | 4 % / 250 | 39 % / 852 | 3 % / 254 | 1 % / 19 | 0 % / 33 | 0 % / 163 | 0 % / 376 | – |

## S2

Năng lực (nấc cao nhất đạt p95 < 500 ms, lỗi < 1%, không bỏ rơi request):

- `init`: 2400 req/s
- `current`: 800 req/s

| Nấc | Loại request | Đích | Lần đo | req/s thành công | p50 ms | p95 ms | p99 ms | Lỗi | Phản hồi (byte) | Bỏ rơi | Ghi chú |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| step_100 | all | init | 3 | 100.0 | 2.4 | 6.5 (6.5–6.6) | 8.1 | 0.00 % | – | 0 |  |
| step_100 | all | current | 3 | 100.0 | 3.2 | 5.1 (5.0–5.1) | 17.0 | 0.00 % | – | 0 |  |
| step_100 | booking | init | 3 | 100.0 | 2.4 | 6.5 (6.5–6.6) | 8.1 | 0.00 % | 251 | 0 |  |
| step_100 | booking | current | 3 | 100.0 | 3.2 | 5.1 (5.0–5.1) | 17.0 | 0.00 % | 251 | 0 |  |
| step_200 | all | init | 3 | 200.0 | 2.0 | 4.5 (4.2–4.5) | 6.3 | 0.00 % | – | 0 |  |
| step_200 | all | current | 3 | 200.0 | 2.1 | 3.4 (3.4–3.5) | 8.8 | 0.00 % | – | 0 |  |
| step_200 | booking | init | 3 | 200.0 | 2.0 | 4.5 (4.2–4.5) | 6.3 | 0.00 % | 251 | 0 |  |
| step_200 | booking | current | 3 | 200.0 | 2.1 | 3.4 (3.4–3.5) | 8.8 | 0.00 % | 251 | 0 |  |
| step_400 | all | init | 3 | 400.0 | 1.6 | 2.3 (2.3–2.3) | 4.8 | 0.00 % | – | 0 |  |
| step_400 | all | current | 3 | 400.0 | 1.5 | 2.4 (2.4–2.4) | 8.8 | 0.00 % | – | 0 |  |
| step_400 | booking | init | 3 | 400.0 | 1.6 | 2.3 (2.3–2.3) | 4.8 | 0.00 % | 251 | 0 |  |
| step_400 | booking | current | 3 | 400.0 | 1.5 | 2.4 (2.4–2.4) | 8.8 | 0.00 % | 251 | 0 |  |
| step_800 | all | init | 3 | 800.0 | 1.0 | 1.5 (1.4–1.5) | 2.6 | 0.00 % | – | 0 |  |
| step_800 | all | current | 3 | 800.0 | 1.2 | 2.0 (1.9–2.1) | 33.0 | 0.00 % | – | 0 |  |
| step_800 | booking | init | 3 | 800.0 | 1.0 | 1.5 (1.4–1.5) | 2.6 | 0.00 % | 251 | 0 |  |
| step_800 | booking | current | 3 | 800.0 | 1.2 | 2.0 (1.9–2.1) | 33.0 | 0.00 % | 251 | 0 |  |
| step_1600 | all | init | 3 | 1600.0 | 1.0 | 1.7 (1.6–1.7) | 5.9 | 0.00 % | – | 0 |  |
| step_1600 | all | current | 3 | 1290.1 | 1407.4 | 3223.0 (3046.7–3630.7) | 4496.6 | 1.62 % | – | 8703 |  |
| step_1600 | booking | init | 3 | 1600.0 | 1.0 | 1.7 (1.6–1.7) | 5.9 | 0.00 % | 251 | 0 |  |
| step_1600 | booking | current | 3 | 1290.1 | 1407.4 | 3223.0 (3046.7–3630.7) | 4496.6 | 1.62 % | 251 | 8703 |  |
| step_2400 | all | init | 3 | 2399.9 | 0.9 | 1.9 (1.8–1.9) | 6.2 | 0.00 % | – | 0 |  |
| step_2400 | all | current | 3 | 1043.4 | 2393.4 | 3944.2 (3849.9–5066.4) | 5791.8 | 2.20 % | – | 39279 |  |
| step_2400 | booking | init | 3 | 2399.9 | 0.9 | 1.9 (1.8–1.9) | 6.2 | 0.00 % | 250 | 0 |  |
| step_2400 | booking | current | 3 | 1043.4 | 2393.4 | 3944.2 (3849.9–5066.4) | 5791.8 | 2.20 % | 251 | 39279 |  |
| step_3600 | all | init | 3 | 2556.7 | 1161.5 | 1281.0 (1269.4–1290.3) | 1357.3 | 0.00 % | – | 29808 |  |
| step_3600 | all | current | 3 | 1325.2 | 1003.5 | 2087.9 (1682.9–2188.0) | 3804.6 | 7.26 % | – | 64202 |  |
| step_3600 | booking | init | 3 | 2556.7 | 1161.5 | 1281.0 (1269.4–1290.3) | 1357.3 | 0.00 % | 244 | 29808 |  |
| step_3600 | booking | current | 3 | 1325.2 | 1003.5 | 2087.9 (1682.9–2188.0) | 3804.6 | 7.26 % | 250 | 64202 |  |

CPU trung bình (% của một nhân) và RSS đỉnh (MiB) trong cả lần đo, theo service:

| Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker | k6 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| init | 46 % / 214 | 68 % / 746 | – | – | – | – | – | 33 % / 2004 |
| current | 18 % / 285 | 59 % / 1645 | 25 % / 512 | 3 % / 19 | 0 % / 17 | 6 % / 207 | 0 % / 374 | 24 % / 2483 |

CPU trung bình theo nấc tải (% của một nhân, trung vị giữa các lần đo):

| Nấc | Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| step_100 | init | 7 % | 28 % | – | – | – | – | – |
| step_100 | current | 4 % | 37 % | 6 % | 1 % | 0 % | 7 % | 0 % |
| step_200 | init | 13 % | 22 % | – | – | – | – | – |
| step_200 | current | 6 % | 27 % | 10 % | 2 % | 0 % | 7 % | 0 % |
| step_400 | init | 19 % | 25 % | – | – | – | – | – |
| step_400 | current | 9 % | 26 % | 15 % | 2 % | 0 % | 5 % | 0 % |
| step_800 | init | 22 % | 30 % | – | – | – | – | – |
| step_800 | current | 14 % | 38 % | 23 % | 4 % | 0 % | 6 % | 0 % |
| step_1600 | init | 49 % | 66 % | – | – | – | – | – |
| step_1600 | current | 35 % | 99 % | 44 % | 4 % | 0 % | 7 % | 0 % |
| step_2400 | init | 71 % | 90 % | – | – | – | – | – |
| step_2400 | current | 32 % | 78 % | 45 % | 4 % | 0 % | 6 % | 0 % |
| step_3600 | init | 149 % | 195 % | – | – | – | – | – |
| step_3600 | current | 38 % | 95 % | 45 % | 5 % | 1 % | 7 % | 0 % |

| Đích | Lần | Đặt thành công | Hết ghế (409) | Bận, thử lại | Lỗi | Lệch bộ đếm ghế |
|---|---:|---:|---:|---:|---:|---:|
| current | 1 | 149421 | 625 | – | 4710 | 0 |
| current | 2 | 156673 | 896 | – | 3289 | 0 |
| current | 3 | 152805 | 682 | – | 4326 | 0 |
| init | 1 | 234187 | 6003 | – | 0 | 0 |
| init | 2 | 236438 | 6295 | – | 0 | 0 |
| init | 3 | 235412 | 6285 | – | 0 | 0 |

Request không được chấp nhận, theo mã HTTP (0 = không có phản hồi: timeout hoặc đứt kết nối):

- `current` lần 1: 0: 3446, 502: 3, 503: 1261
- `current` lần 2: 0: 2632, 502: 27, 503: 630
- `current` lần 3: 0: 3446, 503: 880

## S3

| Nấc | Loại request | Đích | Lần đo | req/s thành công | p50 ms | p95 ms | p99 ms | Lỗi | Phản hồi (byte) | Bỏ rơi | Ghi chú |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| contention | all | init | 3 | 25.0 | 1081.8 | 1944.6 (1799.0–2036.7) | 2438.7 | 0.00 % | – | 0 |  |
| contention | all | current | 3 | 24.6 | 988.4 | 2495.0 (2454.3–2528.7) | 3270.2 | 1.73 % | – | 0 |  |
| contention | booking | init | 3 | 25.0 | 1081.8 | 1944.6 (1799.0–2036.7) | 2438.7 | 0.00 % | 164 | 0 |  |
| contention | booking | current | 3 | 24.6 | 988.4 | 2495.0 (2454.3–2528.7) | 3270.2 | 1.73 % | 164 | 0 |  |

CPU trung bình (% của một nhân) và RSS đỉnh (MiB) trong cả lần đo, theo service:

| Đích | postgres | backend | gateway | redis-app | redis-edge | rabbitmq | worker | k6 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| init | 6 % / 403 | 121 % / 624 | – | – | – | – | – | 7 % / 299 |
| current | 3 % / 271 | 85 % / 1394 | 7 % / 483 | 1 % / 22 | 0 % / 35 | 6 % / 246 | 0 % / 372 | 4 % / 316 |

| Đích | Lần | Đặt thành công | Hết ghế (409) | Bận, thử lại | Lỗi | Lệch bộ đếm ghế |
|---|---:|---:|---:|---:|---:|---:|
| current | 1 | 210 | 1278 | 1905 | 12 | 0 |
| current | 2 | 210 | 1264 | 1965 | 26 | 0 |
| current | 3 | 210 | 1211 | 1433 | 79 | 0 |
| init | 1 | 210 | 1290 | 0 | 0 | 0 |
| init | 2 | 210 | 1290 | 0 | 0 | 0 |
| init | 3 | 210 | 1290 | 0 | 0 | 0 |

Request không được chấp nhận, theo mã HTTP (0 = không có phản hồi: timeout hoặc đứt kết nối):

- `current` lần 1: 503: 12
- `current` lần 2: 0: 17, 503: 9
- `current` lần 3: 0: 78, 503: 1
