# Đo tải trước/sau Pha 2

Harness đo cùng một bộ kịch bản trên commit init (`cc0ac24`) và trên mã hiện tại, với cùng dữ liệu và
cùng ngân sách CPU (tổng 4,0 CPU). Căn cứ: `docs/07-phase2-architecture-proposal.md` mục 7.14.

## Cần có

Docker Desktop (Compose v2), `k6` (`brew install k6`), `jq`, `openssl`, `python3`. Script chạy được bằng
bash 3.2 của macOS. Chỉ một stack BusBooking chạy tại một thời điểm (cổng 8080/8086).

## Bốn đích đo

| Đích | Là gì | Chia CPU |
|---|---|---|
| `init` | commit `cc0ac24`: một backend, PostgreSQL | postgres 2,0 + backend 2,0 |
| `current` | mã đang checkout, đầy đủ: `edge-lb`, hai gateway, hai nhóm backend | postgres 1,0 + edge-lb 0,15 + gateway 2 × 0,5 + backend 2 × 0,4 + backend-read 2 × 0,3 + rabbitmq 0,2 + redis-app 0,1 + worker 0,1 + redis-edge 0,05 |
| `current-nocache` | như `current`, `APP_CACHE_ENABLED=false` | như `current` |
| `current-pooled` | cùng mã, cùng CPU cho mỗi tầng, nhưng một gateway và một nhóm backend cho mọi route (`GATEWAY_2_REPLICAS=0`, `BACKEND_READ_REPLICAS=0`, `BACKEND_READ_URIS=` rỗng) | như `current`, trừ gateway 1 × 1,0 + backend 2 × 0,7 |

`current` và `current-pooled` có cùng tổng CPU ở từng tầng (gateway 1,0; backend 1,4), nên chênh lệch giữa
chúng là giá và lợi ích của việc chia nhỏ, không phải của việc có thêm CPU.

Các service JVM không khởi động kịp health check với giới hạn nhỏ như vậy: chúng khởi động với 1,0 CPU rồi
`stack.sh` hạ xuống giới hạn đo bằng `docker update` ngay khi stack `healthy`. Giới hạn đang có hiệu lực được
ghi vào `manifest.json` của mỗi lần đo (`cpuLimits`); xem bằng `stack.sh cpu-limits <đích>`.

`docs/phase2Results/performance.md` có hai lần đo: lần 1 ở commit `556c161`, khi `current` còn là một gateway và
một nhóm backend (postgres 2,0 + backend 2 × 0,55 + gateway 0,45); lần 2 (13/12/2026) với ba đích `init`, `current`,
`current-pooled` như bảng trên. Cách chia 0,4 / 0,3 giữa hai nhóm backend được chọn sau khi thử ba cách chia
(`load-tests/results/phase2_topology/pilot-split.md`); `PERF_BACKEND_CPUS` và `PERF_BACKEND_READ_CPUS` đổi cách chia
cho thử nghiệm, không dùng cho số liệu báo cáo.

Rate limit được tắt ở mọi đích vì toàn bộ tải đến từ một địa chỉ.

## Cách chạy

```bash
load-tests/perf/dataset/build_snapshot.sh        # một lần: sinh dữ liệu, dump, xuất fixture cho k6
load-tests/perf/stack.sh build current           # build image của mã hiện tại
load-tests/perf/stack.sh up init                 # dựng stack và nạp dữ liệu
load-tests/perf/run.sh init s1 1                 # <đích> <s0|s1|s1b|s2|s3|s4> <lần đo>
load-tests/perf/stack.sh down init
python3 load-tests/perf/report/summarize.py --raw load-tests/perf/results-raw --out <thư mục>
```

Cả đợt đo chính thức (mọi đích × kịch bản × lần đo, từng stack một):
`load-tests/perf/campaign.sh results-topology 3 init current current-pooled -- s1 s2 s3 s4`. Kết quả thô nằm ở
`load-tests/perf/<RESULTS_SET>/` (không commit).

Biến tùy chọn cho `run.sh`: `RATES="50,100"` (đổi các nấc tải), `STEP_SECONDS` (mặc định 60),
`WARMUP_SECONDS` (mặc định 90), `RESULTS_SET` (thư mục nhận kết quả dưới `load-tests/perf`, mặc định
`results-raw`), `BOOKING_RATE` (chỉ s4, mặc định 300).

Fixture của k6 (chuyến đặt được, ngày tìm) chỉ gồm chuyến khởi hành từ 2 ngày sau ngày xuất trở đi, nên
chỉ dùng được trong ngày xuất và ngày kế tiếp. Quá hạn thì bản hiện tại từ chối đặt chuyến đã khởi hành
(400) còn bản init thì không, làm lệch phép so sánh; `run.sh` sẽ từ chối chạy. Xuất lại fixture từ dữ liệu
đang có, không cần sinh lại snapshot: `load-tests/perf/dataset/refresh_fixtures.sh <đích>` (stack đang chạy).
Mọi đích phải được đo với cùng một bộ fixture.

Máy đo phải rảnh: `run.sh` chờ tới khi mọi thứ khác trên máy dùng dưới 3 nhân CPU trong 3 phút liên tục
(`host_noise.sh`), và `summarize.py` loại lần đo nào vượt ngưỡng đó trong lúc đo. "Mọi thứ khác" gồm tiến
trình trên host (trừ k6 và máy ảo Docker) và các container không thuộc stack đo: chúng chạy bên trong máy ảo
Docker nên danh sách tiến trình của host không tách riêng được.

## Kịch bản

| Mã | Tải | Nội dung |
|---|---|---|
| s0 | 20 user, nghỉ 0,2–0,6 s | 75 % tìm theo tuyến + ngày, 25 % chi tiết chuyến |
| s1 | tốc độ cố định 50 → 3.200 req/s | 70 % tìm theo tuyến + ngày, 10 % tìm theo tuyến, 20 % chi tiết chuyến |
| s1b | 1 user, 5 request | `GET /api/trips` không lọc |
| s2 | tốc độ cố định 100 → 2.400 req/s | đặt 1–2 vé, 200 tài khoản, 20.000 chuyến |
| s3 | 500 user × 3 lần đặt | 5 chuyến, tổng số ghế ghi trong `meta.json` |
| s4 | đặt vé cố định 300 req/s, cùng lúc tìm chuyến tăng 400 → 4.000 req/s | đợt tìm kiếm dồn dập ảnh hưởng thế nào tới đặt vé; mỗi nấc có hai scenario với VU riêng: `step_<tốc độ tìm>` và `book_<tốc độ tìm>` |

## Cách đọc kết quả

- Độ trễ chỉ tính trên phản hồi được chấp nhận; tỷ lệ lỗi luôn đứng cạnh.
- Nấc nào k6 bỏ rơi request (`dropped_iterations > 0`) thì không đạt tốc độ đặt ra và không được tính vào năng lực.
- Sau s2 và s3, bộ đếm ghế được kiểm; lần đo có chuyến lệch bị loại.
- `409` hết ghế là câu trả lời đúng, không phải lỗi.

Trước 13/12/2026 03:58 `host_noise.sh` đếm nhầm chính k6 là nhiễu; `report/fix_k6_noise.py <thư mục kết quả thô>`
hiệu chỉnh các lần đo cũ hơn mốc đó (chạy một lần, giữ bản gốc ở `stats.uncorrected.csv`).

Test của script tổng hợp: `python3 -B -m unittest discover -s load-tests/perf/report`.
