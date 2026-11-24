# Runbook kiểm thử bảo mật Bus Booking

Suite dùng [28 tiêu chí SEC đã duyệt](security-assessment-scope.md) và [ma trận bằng chứng](../tests/security/scope.json). File ma trận chỉ ra ca, danh tính, đối chứng, assertion và điều kiện kết luận cho từng mã. Chạy lệnh từ thư mục gốc của repository.

## 1. Chuẩn bị lượt chạy

- Người chạy chọn revision backend, chế độ, thư mục kết quả mới và người phụ trách alert. Giữ nguyên checkout trong lượt chạy. Ghi revision frontend và lệnh khởi động nếu có repo sản phẩm đã xác định. Với checkout hiện tại, frontend và lệnh khởi động được ghi `MISSING` trong manifest.
- Cần Python 3.10+, JDK 21, Maven Wrapper và Docker daemon. Cấp quyền tải Maven dependency và image cho lần chạy lạnh. Kiểm đủ dung lượng cho image và thư mục tạm. Trên macOS, chọn JDK 21 nếu máy có nhiều bản Java.
- Runner sao chép mã vào thư mục tạm, build JAR riêng, tạo PostgreSQL, Mailpit và backend mới cho từng lượt. PostgreSQL có hai database cho Maven và HTTP. Backend chạy profile `dev` ở cổng loopback động. Flyway dựng schema. Harness tạo khóa JWT/OTP, mật khẩu và tài khoản tổng hợp, rồi xác minh mailbox đúng người nhận. PostgreSQL, Mailpit và backend phải sẵn sàng trước khi đo API.
- `manifest.json` được tạo khi bắt đầu. Khi kết thúc, file có SHA backend, trạng thái checkout, digest scope, OpenAPI snapshot, OpenAPI đang chạy, JAR, suite và kế hoạch ZAP, cùng phiên bản công cụ, image ID, người chạy và thời điểm bắt đầu/kết thúc. Digest OpenAPI runtime dùng JSON canonical và bỏ trường `servers` chứa cổng động. Trước readiness, digest runtime để trống.

```sh
# macOS
export JAVA_HOME=$(/usr/libexec/java_home -v 21)

python3 tests/security/run.py --validate
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tests/security -p test_report.py
```

## 2. Chọn chế độ và theo dõi

Workflow [Security regression](../.github/workflows/security-regression.yml) chạy `full` trên PR vào `main`. Job dùng kết quả thực thi và đính kèm ba báo cáo đã lọc vào artifact `security-regression-full`. Kết quả nghiệm thu xem trong phần tóm tắt của job.

[Baseline đã duyệt từ lượt ARM64](../tests/security/baselines/full-arm64.json) lưu digest và các quyết định phân loại. Lượt thử trên GitHub Actions dùng runner x64 để thu bằng chứng cho phiên bản backend hiện tại. Trước khi dùng `--baseline` trong workflow, đối chiếu digest OpenAPI, scope, manifest, plan, image ZAP và phiên bản add-on của lượt CI, rồi duyệt baseline tương thích.

- **Nhanh, khoảng 1–3 phút với cache.** Dùng trước khi bàn giao thay đổi. Chạy các lớp Maven trọng tâm trong `scope.json`, xác thực OTP/JWT, bốn vai trò, quyền sở hữu, cập nhật hồ sơ và hồi quy trực tiếp trên backend thật.
- **Đầy đủ, khoảng 2–5 phút với cache.** Dùng trên runner, sau bản sửa và trước khi chốt một đợt thay đổi. Chạy toàn bộ Maven mặc định, các ca HTTP, đối soát ZAP thụ động, và báo bằng chứng E2E qua proxy/ZAP Client Spider theo tình trạng frontend. Phạm vi hiện có chạy Maven, HTTP và ZAP thụ động.
- **Dài, khoảng 12–20 phút với cache.** Dùng ban đêm hoặc trước nghiệm thu. Nối toàn bộ lượt đầy đủ với cửa sổ hồi phục login, JWT TTL 120 giây, OTP TTL 10 phút và 12 vòng tranh chấp ghế. Mỗi vòng tạo chuyến riêng. Hai USER đặt đồng thời, kỳ vọng một `201`, một `409`, ghế còn 0, tổng booking bằng 1 và booking CONFIRMED bằng 1 trong PostgreSQL. Lượt lạnh nên dự trù tối thiểu 30 phút, thêm thời gian nếu runner cần tải image hoặc dependency chậm.

```sh
python3 tests/security/run.py --mode quick --owner operator
python3 tests/security/run.py --mode full --owner operator --triage-owner security-team
python3 tests/security/run.py --mode long --owner operator --triage-owner security-team
```

Lệnh mặc định tương đương `--mode full`. Có thể dùng `--long` cho lượt dài. Mỗi lượt ghi vào `target/security/<run-id>/`; `--output` nhận thư mục mới hoặc rỗng. Dòng đầu console cho biết ID lượt và thư mục. Console hiển thị giai đoạn, mã ca đang chạy và mốc đang chờ. `results.json` giữ thứ tự, thời điểm tương đối và kết quả từng ca. Với race, mỗi response có thời điểm bắt đầu/kết thúc riêng và ca invariant lưu cả cặp status cùng trạng thái DB.

Giới hạn giai đoạn được ghi trong `results.json`. Lệnh HTTP riêng lẻ có timeout socket 15 giây. Ngân sách ngoài của runner gồm 610 giây cho mỗi bước Maven, 640 giây cho mỗi image khi cần kéo, 125 giây PostgreSQL, 90 giây Mailpit, 100 giây backend, 20 giây OpenAPI runtime, 160 giây hành trình HTTP, 680 giây kiểm mốc thời gian và 730 giây cho ZAP. Lượt bình thường hoàn thành sớm hơn các giới hạn này.

### Giao ca chạy đêm

Ghi lệnh đầy đủ, run ID, revision FE/BE, người phụ trách, baseline được chọn và đường dẫn artifact vào ghi chú giao ca. Trên runner có cache, dành một cửa sổ đủ cho 20 phút chạy và cleanup. Khi cần so sánh, thêm `--baseline đường-dẫn-bản-đã-duyệt.json` vào lệnh đầy đủ hoặc dài.

```sh
run_dir="target/security/night-$(date +%Y%m%d-%H%M%S)"
python3 tests/security/run.py --long --owner operator --triage-owner security-team --output "$run_dir"
```

Khi process thoát, kiểm dòng gate cuối và `finished_at` trong manifest. Mở `results.json` để đọc `interrupted`, `cleanup_checks` và các giai đoạn còn thiếu. Mã `0` là gate thực thi đạt, `1` là assertion hoặc rule chặn đã duyệt thất bại, `2` là lượt gián đoạn, thiếu bằng chứng thực thi, lỗi công cụ/fixture hoặc cleanup chưa xong.

### Cổng nghiệm thu bảo mật

```sh
python3 tests/security/run.py --mode full --require-acceptance --owner operator
```

Chính sách `bus-booking-security-acceptance-v1` áp dụng cho lượt đầy đủ hoặc dài. Cổng đòi gate thực thi đạt, đủ 28 verdict đạt, baseline ZAP thụ động đã đối chiếu, các alert và lệch hợp đồng đã được xử lý, cùng bằng chứng authenticated active DAST đã xác minh. Bằng chứng frontend vẫn được tính theo các tiêu chí có yêu cầu browser. `security_acceptance.checks` giữ từng kết quả và `blockers` liệt kê điều kiện chưa đạt. Ưu tiên verdict là `FAIL`, `MISSING`, `REVIEW`, rồi `PASS`. Phiên bản này chưa có cơ chế miễn trừ hoặc ghi đè verdict gốc. Một baseline đã duyệt giữ nguyên các alert đang chờ phân loại.

`gate` giữ nghĩa và mã thoát thực thi cũ. `acceptance` là verdict nghiệm thu. Cờ `--require-acceptance` trả `3` nếu thực thi đạt nhưng nghiệm thu chưa đạt, kể cả khi bỏ cờ thì cùng kết quả thực thi trả `0`. Artifact được ghi trước khi trả mã thoát. Khi thực thi không đạt, mã `1` và `2` được giữ nguyên.

Runner hiện xuất `capabilities.authenticated_active_dast.status: MISSING`. JWT trong các ca HTTP, trạng thái phiên do harness kiểm tra và ZAP xử lý HAR thụ động là ba loại bằng chứng riêng. Báo cáo chưa có yêu cầu active do ZAP gửi hoặc xác minh phiên của scanner.

Ca kiểm hồi quy oracle dùng HTTP server tạm trên loopback. Hai phản hồi có cùng status và nội dung, chỉ thay đổi chỉ thị `Cache-Control: no-store`. Chạy `test_quality_gate_detects_missing_no_store_over_loopback` trong `test_report.py` để đối chiếu verdict của ca và hai cổng. Fixture này kiểm tra cơ chế phát hiện, độc lập với JAR sản phẩm.

### Dừng có kiểm soát

Dùng Ctrl-C hoặc SIGTERM gửi tới PID của Python runner để runner lưu báo cáo đã lọc và dọn fixture. Khi tự kiểm cơ chế này, chạy lượt dài và gửi SIGTERM sau khi thấy ca `otp-cooldown` đạt hoặc ở dòng chờ `otp-live-after-expiry`. Kỳ vọng mã thoát 2, `interrupted: true`, giữ ca đã chạy, các mốc chưa tới ở `MISSING` và mọi `cleanup_checks` bằng `true`. Kiểm độc lập danh sách container chính xác theo ID lượt từ manifest. Nếu dừng khi Maven đang ghi Surefire, runner giữ các ca từ XML hoàn chỉnh và bỏ tệp đang ghi dở trước khi dọn thư mục tạm.

```sh
docker ps -a --filter "name=<run-id>" --format '{{.Names}}'
```

Nếu host tắt hoặc runner nhận SIGKILL, thực hiện kiểm kê bằng ID lượt. Sau khi đối chiếu chính xác tên container và xác minh process của lượt đã thoát, dọn các container và volume ẩn của chính lượt đó, rồi kiểm lại. Thư mục tạm có tiền tố `bus-booking-security-`; đối chiếu thư mục đúng lượt với tài nguyên đã ghi trên runner trước khi dọn. Ghi kết quả còn thiếu và lý do vào bàn giao. Mỗi lượt có PostgreSQL và Mailpit riêng, kể cả khi chạy đồng thời.

## 3. Phân loại và đối chiếu

- **Fixture.** PostgreSQL/Mailpit/backend mất readiness, thiếu OTP đúng mailbox hoặc thiếu bản ghi để tiếp tục. Xem giai đoạn `category: fixture`, mã ca cuối và kết quả ca chuẩn bị.
- **Công cụ.** Phiên bản Java/Docker, Maven, ZAP hoặc dữ liệu báo cáo không hoàn chỉnh. Với ZAP, kiểm exit code, self-check và đối soát số trao đổi. Maven ghi lỗi assertion trong Surefire riêng với lỗi công cụ.
- **Assertion.** Ca `FAIL` đã có quan sát trái kỳ vọng. Đọc `actual_http`, phần assertion nội dung, ca đối chứng và trạng thái PostgreSQL nếu có. `MISSING` là thiếu quan sát. `REVIEW` cần quyết định của người phụ trách theo mã nguồn, hợp đồng hoặc alert. Chỉ chấm `PASS` khi đủ các nguồn bằng chứng bắt buộc của tiêu chí.
- **Lệch hợp đồng.** Mục `contract_drift` ghi expectation của hợp đồng, annotation/snapshot OpenAPI và status ghi được trên backend. Ví dụ tài nguyên tạo thành công trả `201` trong hợp đồng và quan sát thực tế dù snapshot liệt kê `200`. Rà thêm `scope.manifest_added` và `scope.manifest_removed` nếu tập operation thay đổi.
- **Cảnh báo.** Số mức độ và độ tin cậy giữ theo mã ZAP. Cảnh báo thụ động chờ phân loại xuất hiện dưới `zap.alerts`. Một cảnh báo chặn gate theo danh sách rule đã duyệt và điều kiện alert mới. Ghi lại chênh lệch instance kể cả khi khóa alert đã tồn tại. [Mã risk và confidence của ZAP](https://www.zaproxy.org/docs/constants/)

Độ phủ API có mẫu số là số cặp method + path dưới `/api/` của OpenAPI trên backend đã sẵn sàng; revision hiện tại có 32. Báo riêng operation HTTP có assertion đạt và operation có trao đổi được ZAP xử lý. `/error` nằm trong danh sách loại trừ. Readiness, Mailpit, Swagger UI và tín hiệu self-check nằm ngoài coverage sản phẩm. Tình huống HTTP đếm operation, persona và nhóm status đã khai, với điều kiện assertion ca đạt. Đối chứng sở hữu báo riêng số ca đạt và quan hệ ở từng ca.

ZAP nhập trao đổi HAR với `sendRequests: false` trong container `--network none`, đợi hàng đợi thụ động rồi xuất history để đối soát. Self-check rule 10021 được tách khỏi alert sản phẩm. HAR, log backend/Maven, XML Surefire và báo cáo thô chỉ sống trong thư mục tạm. Bàn giao ba file đã lọc `manifest.json`, `results.json` và `summary.md`. [ZAP Import/Export Automation](https://www.zaproxy.org/docs/desktop/addons/import-export/automation/)

### Rà các tiêu chí đang REVIEW

Xem [ma trận nghiệm thu P0/P1](security-acceptance-p0-p1.md) để đối chiếu 28 tiêu chí, baseline, phân loại cảnh báo và sai lệch hợp đồng.

- `SEC-A02-05` · Đối chiếu khóa lấy từ môi trường, TTL/cooldown OTP khai trong service, BCrypt encoder và quota có cấu hình. Chốt danh sách hằng số cố định được chấp nhận.
- `SEC-A05-01` · Truy vấn Spring Data dùng named parameter và các điểm `JdbcTemplate` đã kiểm kê dùng bind placeholder. Đọc theo từng đầu vào tới adapter/repository trước khi đóng tiêu chí; ca tìm theo tên có dấu nháy là đối chứng cho một luồng.
- `SEC-A08-02` · Dockerfile gọi `java` qua PATH. Xác nhận binary được phân giải và quyền ghi của từng thư mục PATH bên trong image thực thi.
- `SEC-A08-03` · `JwtService` giới hạn HS256, kiểm khóa, issuer, subject và mốc thời gian. Đối chiếu cùng cấu hình Jackson/DTO và vòng đời khóa của profile áp dụng.
- `SEC-A09-01` và `SEC-A09-02` · Đọc đối số log và cách tạo bản ghi. Log bootstrap hiện ghi chuỗi tĩnh hoặc kết quả enum; report runtime chỉ ghi số marker trùng. Kiểm tiếp các sink và thông báo lỗi từ thư viện trên đường dữ liệu thuộc phạm vi.
- `SEC-A09-03` · Report đối chiếu bốn sự kiện login, access denied, rate limited, role changed. Kiểm xem có audit sink khác ghi được các sự kiện trong cấu hình đang xét hay cần mở hạng mục bổ sung.
- `SEC-A10-01` · Một số lệnh JDBC đổi role/xác minh OTP bỏ qua row count. Đối chiếu khóa bản ghi, ràng buộc và đường rollback để quyết định nơi cần kiểm giá trị trả về. Dùng kết quả booking và ca verify đồng thời làm đối chứng.

Xem rule BCrypt trong manifest khi rà `SEC-A04-06`. Đối chiếu cấu hình đã giao và cách cấp secrets dựa trên quyền của profile áp dụng khi xác nhận `SEC-A02-04`. [OWASP Password Storage, BCrypt](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html#bcrypt)

### Baseline và quyết định alert

Người phân loại alert lưu mỗi quyết định theo **rule ID + method + path mẫu**. Ghi riêng instance mới/cũ, mức độ, độ tin cậy, trạng thái phân loại, căn cứ theo hành vi và cấu hình đã quan sát, người phụ trách và bước kiểm lại. Kết quả mới bắt đầu ở `REVIEW`; `triage.owner` đến từ `--triage-owner` hoặc người chạy. Người nghiệm thu kiểm đã có người nhận và căn cứ cụ thể trước khi duyệt. Với operation `UNMAPPED`, xác định path mẫu an toàn trước khi đưa vào baseline.

Dùng cùng chế độ, digest OpenAPI runtime/scope/manifest/ZAP plan, image ID, phiên bản ZAP và add-on. Bộ lọc so khóa cảnh báo độc lập với thay đổi số instance. `UNCLASSIFIED` là lượt chưa có baseline duyệt tương thích; khi so thành công, `NEW` và `EXISTING` chỉ trạng thái so sánh. Phần `baseline.instance_comparison` giữ cả các nhóm biến mất. Baseline thiếu hoặc không tương thích cần được xử lý trước nghiệm thu. Lượt hiệu chỉnh ban đầu có thể hoàn thành gate thực thi trong khi baseline vẫn ở `REVIEW`.

Sau rà soát, giữ nguyên report gốc, sao `results.json` thành file baseline mới và bổ sung `baseline_review`. Runner đọc `approved` và `blocking_rules`; lưu thêm người duyệt, thời điểm, lý do và hồ sơ phân loại trên bản sao để người nhận ca truy lại.

```json
{
  "baseline_review": {
    "approved": true,
    "blocking_rules": [],
    "reviewed_by": "<người duyệt>",
    "reviewed_at": "<ngày giờ ISO-8601>",
    "reason": "<lý do, quyết định alert và liên kết hồ sơ>"
  }
}
```

Chỉ đặt `approved: true` sau khi người nghiệm thu duyệt. Mảng `blocking_rules` là danh sách rule ID được đồng ý chặn khi phát sinh thêm khóa cảnh báo. Lưu các phiên bản baseline và artifact theo run ID để so sánh lại.

## 4. Chạy lại ca và bổ sung bằng chứng

```sh
python3 tests/security/run.py --case booking-cancel-other --owner operator
python3 tests/security/run.py --case race-invariant-3 --owner operator
python3 tests/security/run.py --case jwt-live-after-expiry --owner operator
python3 tests/security/run.py --case otp-live-after-expiry --owner operator
python3 tests/security/run.py --case login-after-window --owner operator
```

Chọn case ID từ `results.json` hoặc `scope.json`. Harness dựng fixture mới rồi chạy nhóm phụ thuộc tương ứng. Case race chạy lại một vòng. Case JWT chờ khoảng hai phút; case OTP chờ khoảng mười phút; case phục hồi rate limit đi qua cửa sổ 60 giây. Gate chạy lại chỉ xác nhận ca và các tiền đề đã thực thi. Với test Maven, dùng selector `-Dtest='TênLớp#tênPhươngThức'` trên PostgreSQL test riêng, lấy selector từ mục `maven` trong report. Các lệnh PostgreSQL test được mô tả trong [hướng dẫn chạy](06-running-guide.md).

Sau bản sửa, chạy ca liên quan, kiểm lại hành vi và trạng thái lưu, rồi chạy chế độ đầy đủ. Với thay đổi cơ chế hết hạn hoặc giao dịch booking, chạy thêm ca dài thích hợp. Giữ cả lượt trước và sau bản sửa. Chỉ cập nhật baseline sau rà soát và ghi lý do.

### Bằng chứng frontend

Các nhánh tham chiếu và `compose.yaml` của dự án hiện cung cấp backend. Tài liệu yêu cầu ghi frontend hoàn chỉnh nằm ngoài phạm vi backend. Lượt này có `MISSING` cho revision/lệnh FE, màn hình Client Spider và luồng E2E theo vai trò. `http_sessions` xác nhận độc lập khách, USER, ADMIN, SUPER_ADMIN; kết quả này là bằng chứng API. Active Scan được ghi trong danh mục năng lực chưa đo. [Phạm vi yêu cầu](01-overview-and-requirements.md)

Khi bàn giao frontend sản phẩm, người chạy ghi repo/revision/lệnh khởi động và danh mục màn hình ngay trong manifest, dùng origin fixture riêng, readiness rõ ràng và session trình duyệt độc lập theo vai trò. Ghi hai tập bằng chứng riêng gồm màn hình sản phẩm Client Spider tìm được và luồng E2E có assertion qua ZAP proxy. Mỗi luồng cần chỉ rõ màn hình, vai trò, đối chứng và trạng thái. Dùng hai USER có booking riêng để kiểm lịch sử và trạng thái sau từ chối; ghi lý do `MISSING` cho màn hình sản phẩm chưa triển khai.

## 5. Lịch và checklist nghiệm thu

- Người chạy chạy **nhanh** trước khi bàn giao thay đổi, **đầy đủ** khi chốt đợt sửa hoặc kiểm trên runner, **dài** vào đêm trước nghiệm thu và khi thay đổi JWT/OTP, rate limit hoặc giao dịch booking.
- Người phân loại alert rà baseline **hằng tháng** và mỗi lần thay phạm vi, image hoặc bộ rule ZAP. Người nghiệm thu ghi quyết định cho lượt đang xét và phê duyệt riêng mọi thay đổi baseline.

- [ ] Mở `summary.md` và `results.json`. Xác nhận mốc kết thúc, mã thoát, gate thực thi, trạng thái nghiệm thu, SHA/digest và người phụ trách trong `manifest.json`.
- [ ] Đối chiếu readiness, 32 operation hiện tại, số tình huống, đối chứng sở hữu và các kết quả `FAIL/MISSING/REVIEW` theo ca và theo tiêu chí.
- [ ] Xem bằng chứng phiên HTTP của khách, USER, ADMIN, SUPER_ADMIN. Xem Client Spider và E2E riêng; ghi các mục frontend thiếu vào quyết định bàn giao.
- [ ] Xác minh cleanup của process, container và thư mục tạm. Đối chiếu prefix Docker nếu lượt bị ngắt.
- [ ] Đối chiếu baseline tương thích. Kiểm từng rule mới, chênh lệch instance, thông tin phân loại, người phụ trách và bước chạy lại.
- [ ] Chọn mã ca cần điều tra. Ghi người nhận, cách chạy lại và quyết định nghiệm thu. Lưu ba file đã lọc theo run ID.
