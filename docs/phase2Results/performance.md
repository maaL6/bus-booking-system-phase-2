# Kết quả đo hiệu năng trước/sau Pha 2

> **Phạm vi:** so sánh commit init (`cc0ac24`) với `main` tại `556c161` (sau PR #42) bằng cùng bộ kịch bản, cùng dữ liệu, cùng tổng ngân sách 4,0 CPU. Đo đêm 07–08/12/2026.
> **Căn cứ:** `docs/07-phase2-architecture-proposal.md` mục 7.14. Harness: `load-tests/perf/` (xem `README.md` ở đó để tái lập). Số liệu đầy đủ từng nấc, từng loại request: `load-tests/results/phase2_before_after/report.md` và `summary.csv`.
> **Không thuộc phạm vi:** độ sẵn sàng khi có sự cố (xem `availability.md`), rate limit (bị tắt khi đo), đăng nhập và đăng ký.

## 1. Tóm tắt

| Kịch bản | Init | Hiện tại | Kết luận |
|---|---|---|---|
| Tìm chuyến tới bão hòa (S1), năng lực với p95 < 300 ms | 100 req/s | 1.600 req/s | Tốt hơn 16 lần |
| Liệt kê `GET /api/trips` không lọc (S1b) | 143 MB mỗi lần gọi, p50 2,3 s | 10 KB mỗi lần gọi, p50 0,19 s | Hết phản hồi không giới hạn |
| Tải thấp 20 người dùng (S0), p95 | 11,8 ms | 8,8 ms | Nhanh hơn 25 %; riêng chi tiết chuyến chậm đi (1,6 → 8,6 ms) |
| Đặt vé tới bão hòa (S2), năng lực với p95 < 500 ms | 2.400 req/s | 800 req/s | **Kém hơn 3 lần** |
| Tranh 210 ghế, 500 người dùng (S3) | bán đúng 210, 0 lỗi | bán đúng 210, 12–79 request lỗi sau 5 lần thử lại | Đúng như nhau; bản hiện tại để lọt lỗi ra client |
| Lệch bộ đếm ghế sau 12 lần đo có ghi | 0 | 0 | Toàn vẹn ghế giữ nguyên |

Ba điều rút ra:

1. **Đường đọc là nơi Pha 2 thắng rõ.** Phân trang và index đưa nút thắt ra khỏi PostgreSQL: ở init, PostgreSQL dùng hết 2 CPU tại 200 req/s; ở bản hiện tại nó chỉ dùng 0,09 CPU tại 1.600 req/s.
2. **Đường ghi trả giá cho lớp biên và hai replica.** Mỗi lượt đặt vé tốn CPU tầng ứng dụng gấp khoảng 2,1 lần init, và 2 CPU của tầng ứng dụng bị chia cho bảy service thay vì dồn cho một backend. Đây là đánh đổi của kiến trúc dưới ngân sách bằng nhau, không phải lỗi của mã đặt vé.
3. **Cache không làm tăng năng lực trong phép đo này.** Bật hay tắt `redis-app` đều cho 1.600 req/s, vì nút thắt là CPU của gateway. Cache chỉ giảm tải PostgreSQL (0,32 → 0,09 CPU tại 1.600 req/s).

Phép đo còn tìm ra một lỗi thật: trước PR #42, mỗi lượt đặt vé mở một kết nối Redis mới để xóa cache. Sửa lỗi đó nâng năng lực đặt vé của bản hiện tại từ 400 lên 800 req/s (mục 5.3).

## 2. Thiết lập

### 2.1. Máy và công cụ

| Thành phần | Giá trị |
|---|---|
| Máy | MacBook, Apple M4 Pro (10 nhân hiệu năng + 4 nhân tiết kiệm), 48 GB RAM, macOS 27.2.1, cắm sạc |
| Docker | Docker Desktop, engine 29.9.3; máy ảo 14 CPU, 15,6 GiB |
| Máy phát tải | k6 v2.4.0 chạy trên host (không nằm trong ngân sách 4 CPU) |
| Dữ liệu | 276.195 chuyến, 1.033.527 booking, 20.005 user, 600 tuyến; mỗi lần đo bắt đầu từ cùng một template database |

Máy phát tải và hệ thống được đo dùng chung một máy. Để hạn chế nhiễu, `run.sh` chỉ bắt đầu đo khi các tiến trình khác trên host dùng dưới 3 nhân CPU trong 3 phút liên tục, và lần đo nào vượt ngưỡng đó trong lúc đo sẽ bị loại. Trong 32 lần đo chính thức, các tiến trình khác dùng từ 0,3 đến 1,7 nhân; không lần nào bị loại.

### 2.2. Ba cấu hình và ngân sách CPU

| Service | `init` | `current`, `current-nocache` |
|---|---|---|
| postgres | 2,0 CPU | 2,0 CPU |
| backend | 1 × 2,0 CPU, `-Xmx1g` | 2 × 0,55 CPU, `-Xmx512m` mỗi replica |
| gateway | – | 0,45 CPU |
| rabbitmq | – | 0,2 CPU |
| redis-app | – | 0,1 CPU |
| worker | – | 0,1 CPU |
| redis-edge | – | 0,05 CPU |
| **Tổng** | **4,0** | **4,0** |

`current-nocache` là bản hiện tại với `APP_CACHE_ENABLED=false`, dùng để tách phần đóng góp của cache. Rate limit bị tắt ở mọi cấu hình vì toàn bộ tải đến từ một địa chỉ IP.

Cách chia 2 CPU của tầng ứng dụng là một lựa chọn của phép đo. Kết quả ở mục 4 và 5 cho thấy gateway (0,45 CPU) là service chạm trần đầu tiên, nên một cách chia khác sẽ cho con số năng lực khác.

### 2.3. Kịch bản và cách tính

| Mã | Tải | Nội dung | Số lần đo mỗi cấu hình |
|---|---|---|---|
| S0 | 20 user, nghỉ 0,2–0,6 s | 75 % tìm theo tuyến + ngày, 25 % chi tiết chuyến | 3 |
| S1 | tốc độ cố định 50 → 3.200 req/s, mỗi nấc 60 s | 70 % tìm theo tuyến + ngày, 10 % tìm theo tuyến, 20 % chi tiết chuyến | 3 |
| S1b | 1 user, 5 request | `GET /api/trips` không lọc | 1 (không đo `current-nocache`) |
| S2 | tốc độ cố định 100 → 3.600 req/s, mỗi nấc 30 s | đặt 1–2 vé, 200 tài khoản, 20.000 chuyến | 3 (không đo `current-nocache`) |
| S3 | 500 user × 3 lần đặt | 5 chuyến, tổng 210 ghế; 503 được thử lại sau 1 s, tối đa 5 lần | 3 (không đo `current-nocache`) |

- S1 và S2 dùng mô hình mở (`constant-arrival-rate`): request đến theo tốc độ đặt ra, không chờ hệ thống trả lời. Nấc nào k6 phải bỏ request thì không được tính vào năng lực.
- Độ trễ chỉ tính trên phản hồi được chấp nhận; tỷ lệ lỗi luôn đứng cạnh. `409` hết ghế là câu trả lời đúng.
- **Năng lực** là nấc cao nhất mà nó và mọi nấc thấp hơn đạt p95 dưới ngưỡng (S1: 300 ms, S2: 500 ms), lỗi dưới 1 %, không bỏ request. Các nấc cách nhau gấp đôi, nên năng lực thật nằm giữa nấc đạt và nấc trượt kế tiếp.
- Mỗi con số là trung vị của ba lần đo; trong ngoặc là nhỏ nhất–lớn nhất.
- Nấc của S2 dài 30 s thay vì 60 s: với nấc 60 s, 20.000 chuyến hết ghế giữa chừng và các phản hồi `409` rẻ tiền làm đẹp số.

## 3. Tải thấp (S0)

| Loại request | Init p50 / p95 (ms) | Hiện tại p50 / p95 (ms) | Không cache p50 / p95 (ms) |
|---|---|---|---|
| Tất cả | 8,7 / 11,8 | 3,3 / 8,8 | 3,0 / 8,8 |
| Tìm theo tuyến + ngày | 9,2 / 12,3 | 3,3 / 8,9 | 3,1 / 8,8 |
| Chi tiết chuyến | 1,0 / 1,6 | 3,2 / 8,6 | 2,8 / 8,4 |

Ở khoảng 49 req/s, PostgreSQL của init dùng 0,72 CPU; của bản hiện tại dùng 0,02 CPU.

Tìm chuyến nhanh hơn nhờ index. Chi tiết chuyến chậm đi vì nó vốn chỉ là một lần tra khóa chính ở init, còn bản hiện tại thêm một hop gateway và các replica nhỏ hơn; mục 7.1 của `docs/07` đã dự đoán chi phí này. Ở tải thấp, mức chậm thêm là khoảng 2 ms ở p50 và 7 ms ở p95.

## 4. Tìm chuyến tới bão hòa (S1)

### 4.1. Thông lượng và độ trễ

| Nấc (req/s) | Init: đạt / p95 / lỗi | Hiện tại: đạt / p95 / lỗi | Không cache: đạt / p95 / lỗi |
|---:|---|---|---|
| 50 | 50 / 13,9 ms / 0 % | 50 / 7,5 ms / 0 % | 50 / 7,6 ms / 0 % |
| 100 | 100 / 11,7 ms / 0 % | 100 / 4,8 ms / 0 % | 100 / 5,2 ms / 0 % |
| 200 | 109 / 9,6 s / 20,7 % | 200 / 3,4 ms / 0 % | 200 / 3,6 ms / 0 % |
| 400 | 0 / – / 100 % | 400 / 2,5 ms / 0 % | 400 / 2,7 ms / 0 % |
| 800 | 0 / – / 100 % | 800 / 1,7 ms / 0 % | 800 / 2,0 ms / 0 % |
| 1.600 | 0 / – / 100 % | 1.600 / 14,2 ms (9,0–355,2) / 0 % | 1.600 / 3,9 ms (3,1–19,5) / 0 % |
| 2.400 | 0 / – / 100 % | 1.268 / 5,6 s / 3,8 % | 895 / 6,2 s / 7,0 % |
| 3.200 | 0 / – / 100 % | 1.267 / 2,5 s / 12,3 % | 1.443 / 1,7 s / 12,3 % |

**Năng lực: init 100 req/s; hiện tại 1.600 req/s; không cache 1.600 req/s.**

Bản hiện tại nằm sát giới hạn ở nấc 1.600: một trong ba lần đo có p95 355 ms, vượt ngưỡng 300 ms. Trung vị vẫn đạt, nhưng năng lực thật gần 1.600 hơn là 2.400.

Init không suy giảm dần mà sụp: từ nấc 400 trở lên không request nào được trả lời trong 10 giây.

### 4.2. Nút thắt

CPU trung bình theo nấc, tính bằng phần trăm của một nhân:

| Nấc | Init: postgres / backend | Hiện tại: postgres / backend / gateway / redis-app | Không cache: postgres / backend / gateway |
|---:|---|---|---|
| 100 | 123 % / 8 % | 3 % / 23 % / 6 % / 1 % | 4 % / 19 % / 6 % |
| 200 | 196 % / 22 % | 4 % / 23 % / 9 % / 2 % | 8 % / 18 % / 10 % |
| 800 | 199 % / 18 % | 6 % / 26 % / 21 % / 3 % | 16 % / 22 % / 20 % |
| 1.600 | 199 % / 18 % | 9 % / 54 % / 40 % / 5 % | 32 % / 43 % / 39 % |
| 2.400 | 199 % / 18 % | 9 % / 56 % / 44 % / 2 % | 25 % / 40 % / 45 % |

- **Init: PostgreSQL.** Nó chạm trần 2 CPU ở nấc 200 trong khi backend mới dùng 0,22 CPU. Bảng `trips` không có index phụ nên mỗi lượt tìm quét toàn bảng.
- **Hiện tại: gateway.** Nó chạm trần 0,45 CPU ở nấc 2.400, khi hai replica mới dùng 0,56 trên 1,1 CPU và PostgreSQL dùng 0,09 trên 2 CPU. Tăng CPU cho gateway là cách rẻ nhất để nâng năng lực đọc.

### 4.3. Phân trang

| Loại request | Kích thước phản hồi trung bình ở init | Ở bản hiện tại |
|---|---:|---:|
| Tìm theo tuyến (không ngày) | 437.556 byte | 10.422 byte |
| Tìm theo tuyến + ngày | 3.693 byte | 3.714 byte |
| Chi tiết chuyến | 518 byte | 518 byte |

Tìm theo tuyến ở init trả toàn bộ chuyến của tuyến; bản hiện tại trả một trang. Hai bản không trả cùng một lượng dữ liệu cho cùng URL, và đó chính là thay đổi được đề xuất ở mục 7.6.1 của `docs/07`.

### 4.4. Cache

Bật cache không đổi năng lực (1.600 req/s ở cả hai) và không cải thiện p95. Tác dụng đo được:

- PostgreSQL nhẹ hơn: tại 1.600 req/s dùng 0,09 CPU thay vì 0,32 CPU.
- Backend nặng hơn: 0,54 CPU thay vì 0,43 CPU, cộng 0,05 CPU cho `redis-app`.
- Tìm theo tuyến nhanh hơn ở trung vị (0,9 ms so với 2,1 ms tại 1.600 req/s).

Vì PostgreSQL còn dư hơn 1,6 CPU ở cả hai cấu hình, phần tải mà cache gánh hộ chưa có giá trị trong phép đo này. Nó sẽ có giá trị khi PostgreSQL là nút thắt, ví dụ khi đọc và ghi nặng cùng lúc; kịch bản đó chưa được đo.

## 5. Đặt vé tới bão hòa (S2)

### 5.1. Thông lượng và độ trễ

| Nấc (req/s) | Init: đạt / p95 / lỗi | Hiện tại: đạt / p95 / lỗi |
|---:|---|---|
| 100 | 100 / 6,5 ms / 0 % | 100 / 5,1 ms / 0 % |
| 200 | 200 / 4,5 ms / 0 % | 200 / 3,4 ms / 0 % |
| 400 | 400 / 2,3 ms / 0 % | 400 / 2,4 ms / 0 % |
| 800 | 800 / 1,5 ms / 0 % | 800 / 2,0 ms / 0 % |
| 1.600 | 1.600 / 1,7 ms / 0 % | 1.290 / 3,2 s / 1,6 % |
| 2.400 | 2.400 / 1,9 ms / 0 % | 1.043 / 3,9 s / 2,2 % |
| 3.600 | 2.557 / 1,3 s / 0 % | 1.325 / 2,1 s / 7,3 % |

**Năng lực: init 2.400 req/s; hiện tại 800 req/s.**

Tới 800 req/s hai bản gần như ngang nhau về độ trễ. Bản hiện tại gãy ở đâu đó giữa 800 và 1.600; phép đo không có nấc ở giữa nên chưa xác định chính xác hơn. Ước lượng từ CPU của gateway ở mục 5.2 cho khoảng 1.500 req/s.

Hai bản quá tải theo hai cách khác nhau. Init xếp hàng: ở nấc 3.600 không request nào lỗi nhưng p95 lên 1,3 giây. Bản hiện tại từ chối: nó trả `503 SERVICE_BUSY` (630–1.261 request mỗi lần đo) và có 2.632–3.446 request không nhận được phản hồi.

Số booking được xác nhận trong một lần đo: init khoảng 235.000, hiện tại khoảng 153.000. Bộ đếm ghế không lệch ở lần đo nào.

### 5.2. Vì sao bản hiện tại kém hơn

CPU theo nấc, tính bằng phần trăm của một nhân:

| Nấc | Init: postgres / backend | Hiện tại: postgres / backend / gateway / redis-app |
|---:|---|---|
| 400 | 19 % / 25 % | 9 % / 26 % / 15 % / 2 % |
| 800 | 22 % / 30 % | 14 % / 38 % / 23 % / 4 % |
| 1.600 | 49 % / 66 % | 35 % / 99 % / 44 % / 4 % |
| 2.400 | 71 % / 90 % | 32 % / 78 % / 45 % / 4 % |
| 3.600 | 149 % / 195 % | 38 % / 95 % / 45 % / 5 % |

Chi phí CPU cho một lượt đặt vé tại nấc 800:

| Thành phần | Init | Hiện tại |
|---|---:|---:|
| backend | 0,38 ms | 0,48 ms |
| gateway | – | 0,29 ms |
| redis-app | – | 0,05 ms |
| **Tầng ứng dụng** | **0,38 ms** | **0,81 ms** |
| postgres | 0,28 ms | 0,18 ms |

Hai nguyên nhân cộng lại:

1. **Mỗi lượt đặt tốn CPU tầng ứng dụng gấp 2,1 lần.** Gateway kiểm JWT và chuyển tiếp (0,29 ms); backend thêm xóa cache và ghi outbox. Bù lại, PostgreSQL làm ít việc hơn mỗi lượt (0,18 so với 0,28 ms), khớp với việc đường ghi đã được rút gọn thành một câu `UPDATE ... RETURNING`.
2. **Ngân sách tầng ứng dụng bị chia nhỏ.** Init dồn 2 CPU cho một backend và dùng hết ở nấc 3.600. Bản hiện tại chia 2 CPU đó cho bảy service; gateway chạm trần 0,45 CPU và hai replica chạm 0,99 trên 1,1 CPU ngay ở nấc 1.600. Với 0,29 ms mỗi request, 0,45 CPU của gateway chỉ đủ cho khoảng 1.500 req/s.

PostgreSQL không phải nút thắt ở bản nào: bản hiện tại không dùng quá 0,38 trên 2 CPU.

Đây là chi phí của các quyết định kiến trúc Pha 2 (lớp biên, hai replica, outbox), và nó hiện ra vì phép đo giữ tổng CPU bằng nhau. Bản hiện tại có thể mở rộng ngang bằng cách thêm replica và tăng CPU cho gateway, điều mà init không làm được; khả năng đó chưa được đo ở đây.

### 5.3. Lỗi tìm được nhờ phép đo

Lượt đo thử cho thấy bản hiện tại gãy quanh 400–800 req/s. Điều tra bằng profiler (JFR) tìm ra `RedisAppCacheClient` mở một kết nối Redis mới cho mỗi lần xóa cache, tức mỗi lượt đặt vé tốn thêm một lần bắt tay TCP, xác thực và một thread. Bản sửa (commit `e2e8c8e`, trong PR #42) dùng một script Lua trên kết nối dùng chung.

Đo đối chứng cùng điều kiện, backend không có bản sửa (2 lần đo, lưu ở `load-tests/perf/.work/control-without-cache-fix/`, không nằm trong repo):

| Nấc | Không có bản sửa: p95 / lỗi / CPU backend | Có bản sửa: p95 / lỗi / CPU backend |
|---:|---|---|
| 400 | 3,0–3,6 ms / 0 % / 41 % | 2,4 ms / 0 % / 26 % |
| 800 | 1,8–2,8 s / 3,4–5,0 % / 88–90 % | 2,0 ms / 0 % / 38 % |

Bản sửa giảm hơn một nửa CPU backend cho mỗi lượt đặt và nâng năng lực đặt vé từ 400 lên 800 req/s.

## 6. Tranh ghế (S3)

| | Init | Hiện tại |
|---|---|---|
| Đặt thành công (kỳ vọng 210) | 210, 210, 210 | 210, 210, 210 |
| Hết ghế (`409`) | 1.290 mỗi lần | 1.211–1.278 |
| Lượt phải thử lại vì `503` | 0 | 1.433–1.965 |
| Request vẫn lỗi sau 5 lần thử lại | 0 | 12, 26, 79 |
| p95 của request được chấp nhận | 1,9 s | 2,5 s |
| Lệch bộ đếm ghế | 0 | 0 |

Cả hai bản bán đúng 210 ghế và không bán quá. Init xử lý 1.500 request đồng thời bằng cách xếp hàng trên khóa hàng; bản hiện tại giới hạn thời gian chờ (pool 1 s, khóa 1,5 s) nên trả `503` kèm `Retry-After`, và một phần nhỏ client (0,8–5,3 %) vẫn thất bại sau năm lần thử. Với kiểu tải dồn vào vài chuyến, bản hiện tại đòi client phải thử lại, đổi lấy việc không request nào bị treo vô hạn.

## 7. Liệt kê không giới hạn (S1b)

| | Init | Hiện tại |
|---|---|---|
| Kích thước một phản hồi | 143.110.341 byte | 10.470 byte |
| p50 / p95 | 2,29 s / 2,70 s | 0,19 s / 0,91 s |
| RSS đỉnh của backend | 1.222 MiB | 852 MiB |

Một lần gọi `GET /api/trips` ở init trả toàn bộ 276.195 chuyến. Phép đo này chỉ có 5 request và một lần đo cho mỗi bản; p95 của bản hiện tại là request đầu tiên sau khi khởi động.

## 8. Đối chiếu với đề xuất ở `docs/07`

| Cải tiến | Số liệu | Trạng thái |
|---|---|---|
| Phân trang và bộ lọc mặc định (7.6.1) | Phản hồi 143 MB → 10 KB; tìm theo tuyến 438 KB → 10 KB | Đã chứng minh |
| Index cho tìm chuyến (7.6.2) | Năng lực tìm 100 → 1.600 req/s; CPU PostgreSQL tại 100 req/s: 1,23 → 0,03 | Đã chứng minh (đo chung với phân trang, không tách riêng) |
| Cache đọc trên `redis-app` | Năng lực không đổi; CPU PostgreSQL tại 1.600 req/s: 0,32 → 0,09 | Giảm tải database đã chứng minh; tăng năng lực chưa chứng minh |
| Rút gọn đường ghi | CPU PostgreSQL mỗi lượt đặt: 0,28 → 0,18 ms | Đã chứng minh ở database; bị chi phí tầng ứng dụng lấn át |
| API Gateway ở biên | Thêm 0,29 ms CPU mỗi request; chi tiết chuyến chậm thêm khoảng 2 ms (p50) ở tải thấp; là nút thắt của cả đọc lẫn ghi với 0,45 CPU | Chi phí đã đo; lợi ích (bảo mật, điểm vào duy nhất) nằm ngoài phép đo này |
| Hai replica backend | Mỗi replica 0,55 CPU thay vì một backend 2 CPU | Chi phí đã đo; lợi ích xem `availability.md` |
| Fail-fast (`503 SERVICE_BUSY`) | Quá tải: init xếp hàng tới 1,3 s, bản hiện tại từ chối 1,6–7,3 % | Hành vi đã quan sát; chưa đo tác dụng với client thật |
| Rate limit, outbox + worker, `Idempotency-Key` | Không được kịch bản nào tác động | Chưa đo |

## 9. Giới hạn của phép đo

- **Một máy.** k6 và hệ thống được đo chạy chung một laptop, trong máy ảo của Docker Desktop. Con số tuyệt đối không chuyển sang máy khác được; chỉ nên dùng tỷ lệ giữa các cấu hình.
- **Cách chia ngân sách quyết định kết quả.** Gateway được 0,45 CPU và là service chạm trần đầu tiên ở cả S1 lẫn S2. Chưa đo cách chia khác, cũng chưa đo bản hiện tại với nhiều CPU hơn.
- **Các nấc tải cách nhau gấp đôi.** Năng lực thật của bản hiện tại nằm giữa 1.600 và 2.400 req/s cho tìm chuyến, giữa 800 và 1.600 req/s cho đặt vé.
- **Ba lần lặp.** Dưới điểm bão hòa, p95 của ba lần đo lệch nhau không quá 14 %; ở nấc sát giới hạn (S1, 1.600 req/s) thì dao động mạnh, từ 9 tới 355 ms. Ba lần chưa đủ cho khoảng tin cậy.
- **Nấc của S2 chỉ dài 30 giây**, và khoảng 2,6 % lượt đặt trên init nhận `409` do chuyến hết ghế ở các nấc cuối.
- **Hai lượt đo.** S1b và S3 được đo ở lượt đầu (fixture xuất ngày 05/12); S0, S1 và S2 được đo lại ngay sau đó với fixture xuất ngày 08/12, vì ở lượt đầu khoảng 1 % chuyến trong fixture đã khởi hành và bản hiện tại từ chối đặt chúng (`400`). S1b và S3 không phụ thuộc ngày nên được giữ. Lượt đầu cho cùng năng lực ở S1 (100 và 1.600 req/s) và cùng điểm gãy ở S2; p95 ở các nấc dưới điểm bão hòa lệch tối đa 14 % (dưới 1 ms) giữa hai lượt.
- **`current-nocache` chỉ được đo cho S0 và S1.** Tác dụng của cache lên đặt vé và tranh ghế chưa được tách riêng.
- **Không đo đường xác thực.** Đăng nhập xảy ra trong bước chuẩn bị, ngoài khoảng đo; rate limit bị tắt.
- **Máy không hoàn toàn rảnh.** Các ứng dụng desktop thông thường vẫn mở trong lúc đo (0,3–1,7 nhân). Một lượt đo trước đó chạy song song với một tác vụ dùng 9 nhân đã bị loại toàn bộ.
