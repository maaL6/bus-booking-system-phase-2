# Đo tải trước/sau Pha 2

Harness đo cùng một bộ kịch bản trên commit init (`cc0ac24`) và trên mã hiện tại, với cùng dữ liệu và
cùng ngân sách CPU (tổng 4,0 CPU). Căn cứ: `docs/07-phase2-architecture-proposal.md` mục 7.14.

## Cần có

Docker Desktop (Compose v2), `k6` (`brew install k6`), `jq`, `openssl`, `python3`. Script chạy được bằng
bash 3.2 của macOS. Chỉ một stack BusBooking chạy tại một thời điểm (cổng 8080/8086).

## Ba đích đo

| Đích | Là gì | Chia CPU |
|---|---|---|
| `init` | commit `cc0ac24`: một backend, PostgreSQL | postgres 2,0 + backend 2,0 |
| `current` | mã đang checkout, đầy đủ | postgres 2,0 + backend 2 × 0,55 + gateway 0,45 + rabbitmq 0,2 + redis-app 0,1 + worker 0,1 + redis-edge 0,05 |
| `current-nocache` | như `current`, `APP_CACHE_ENABLED=false` | như `current` |

Rate limit được tắt ở mọi đích vì toàn bộ tải đến từ một địa chỉ.

## Cách chạy

```bash
load-tests/perf/dataset/build_snapshot.sh        # một lần: sinh dữ liệu, dump, xuất fixture cho k6
load-tests/perf/stack.sh build current           # build image của mã hiện tại
load-tests/perf/stack.sh up init                 # dựng stack và nạp dữ liệu
load-tests/perf/run.sh init s1 1                 # <đích> <s0|s1|s1b|s2|s3> <lần đo>
load-tests/perf/stack.sh down init
python3 load-tests/perf/report/summarize.py --raw load-tests/perf/results-raw --out <thư mục>
```

Biến tùy chọn cho `run.sh`: `RATES="50,100"` (đổi các nấc tải), `STEP_SECONDS` (mặc định 60),
`WARMUP_SECONDS` (mặc định 90).

Dữ liệu phụ thuộc ngày sinh: đo cả hai bản trong vòng 7 ngày kể từ khi chạy `build_snapshot.sh`.

## Kịch bản

| Mã | Tải | Nội dung |
|---|---|---|
| s0 | 20 user, nghỉ 0,2–0,6 s | 75 % tìm theo tuyến + ngày, 25 % chi tiết chuyến |
| s1 | tốc độ cố định 50 → 3.200 req/s | 70 % tìm theo tuyến + ngày, 10 % tìm theo tuyến, 20 % chi tiết chuyến |
| s1b | 1 user, 5 request | `GET /api/trips` không lọc |
| s2 | tốc độ cố định 100 → 2.400 req/s | đặt 1–2 vé, 200 tài khoản, 20.000 chuyến |
| s3 | 500 user × 3 lần đặt | 5 chuyến, tổng số ghế ghi trong `meta.json` |

## Cách đọc kết quả

- Độ trễ chỉ tính trên phản hồi được chấp nhận; tỷ lệ lỗi luôn đứng cạnh.
- Nấc nào k6 bỏ rơi request (`dropped_iterations > 0`) thì không đạt tốc độ đặt ra và không được tính vào năng lực.
- Sau s2 và s3, bộ đếm ghế được kiểm; lần đo có chuyến lệch bị loại.
- `409` hết ghế là câu trả lời đúng, không phải lỗi.

Test của script tổng hợp: `python3 -B -m unittest discover -s load-tests/perf/report`.
