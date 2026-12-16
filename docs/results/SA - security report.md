## **0\. Cấu trúc test suite**

- JUnit kiểm tra hành vi của backend và gateway.   
- Bộ probe chạy các luồng nghiệp vụ qua gateway thật và đối chiếu dữ liệu.   
- ZAP passive quan sát HTTP của bộ probe; ZAP active chạy một job riêng theo OpenAPI.   
- Semgrep kiểm tra mã nguồn và cấu hình theo bốn rule của dự án. Job Semgrep gate chạy các nhóm kiểm tra staging mang mã `Pxx`.

## **1\. Integration**

* **Đăng ký → xác minh email → đăng nhập.** Kiểm tra dữ liệu đăng ký, tài khoản chờ xác minh, OTP sai hoặc hết hạn, giới hạn số lần thử, thời gian chờ gửi lại, mã chỉ dùng một lần và mã gắn đúng tài khoản. Có ca mô phỏng SMTP lỗi rồi xác nhận tài khoản vẫn có thể hoàn tất xác minh bằng cách gửi lại.  
* **JWT → danh tính → trạng thái tài khoản.** Kiểm tra chữ ký, issuer và thời điểm hết hạn. JWT đã cấp bị từ chối khi tài khoản bị vô hiệu hóa, bị xóa hoặc mất trạng thái xác minh email.  
* **Hồ sơ → cập nhật → đổi role.** Người dùng đọc và sửa hồ sơ của mình. Chỉ trường được phép mới ghi xuống DB. Cập nhật hồ sơ đồng thời giữ nguyên thay đổi role. Chỉ `SUPER_ADMIN` được cấp hoặc thu hồi `ADMIN`, và JWT đã cấp phản ánh quyền hiện tại.  
* **Tìm chuyến → đặt vé → đọc/hủy vé.** Kiểm tra bộ lọc, phân trang và chi tiết chuyến. Khi đặt vé, test đối chiếu chủ vé, giá, trạng thái và số ghế. Các ca biên gồm tranh ghế cuối, rollback khi lưu booking lỗi, đặt sát giờ khởi hành, đặt đồng thời với hủy chuyến và hủy vé lặp. Chuyến đã khởi hành vẫn có thể xem, còn yêu cầu đặt vé bị từ chối.  
* **Gửi lại yêu cầu đặt vé.** Hai request đồng thời cùng khóa và cùng nội dung chỉ tạo một booking. Cùng khóa nhưng đổi nội dung trả `422`. Hai khách có thể dùng cùng chuỗi khóa độc lập. Gửi lại sau khi hủy trả booking đã hủy và giữ nguyên số ghế.  
* **Danh mục và quản trị.** Kiểm tra quản lý địa điểm, nhà xe, tuyến, xe và chuyến, cùng bộ lọc danh sách quản trị và lịch sử theo từng khách. Với thao tác bị từ chối, các ca ghi kiểm tra hàng dữ liệu liên quan giữ nguyên.  
* **Gateway và phụ thuộc.** Gateway chạy trên cổng thử nghiệm, dùng backend giả lập cho các ca định tuyến và lỗi upstream. Test kiểm tra chính sách JWT theo route, CORS, forwarded IP, request ID, security headers, giới hạn body, timeout, quota Redis và phản hồi khi phụ thuộc lỗi. Các ca khác đối chiếu OpenAPI với controller, kiểm tra cổng Actuator, cấu hình TLS/HSTS và giới hạn thời gian chờ PostgreSQL.

Job `security-regression` chạy **9 ca `TripBookingIntegrationTest`**. Các job component backend, gateway và Semgrep `candidate` chạy những tập ca chọn lọc riêng. 

## **2\. Probe ZAP**

Dùng tài khoản và dữ liệu giả lập trên stack có gateway, backend, PostgreSQL, Redis và Mailpit. 

**Tài khoản và hồ sơ**

* `REGISTER-01–04` kiểm tra đăng ký có trường `role` hoặc `emailVerified` bị từ chối, không tạo tài khoản, bản ghi OTP hay thư.  
* `AUTH-01–10` kiểm tra truy cập ẩn danh nhận `401` và Bearer challenge, đăng ký và xác minh hợp lệ, từ chối đăng nhập khi chưa xác minh hoặc sai mật khẩu, rồi đăng nhập đúng và đọc đúng danh tính.  
* `OTP-01–09` kiểm tra nhập sai tăng đúng số lần thử, gửi lại quá sớm bị `429`, gửi lại sau thời gian chờ tạo mã mới và đặt lại bộ đếm. Dùng lại mã đã xác minh hoặc xin gửi lại cho tài khoản đã xác minh giữ nguyên DB và số thư.  
* `PROFILE-WRITE-00–03` kiểm tra sửa hồ sơ ẩn danh hoặc gửi trường do máy chủ quản lý bị từ chối và giữ nguyên DB. Bản cập nhật hợp lệ chỉ đổi trường cho phép. `PROP-01–08` kiểm tra tập trường trả về của tài khoản, hồ sơ và chuyến, cùng dữ liệu hồ sơ sau khi cập nhật.

**Booking và phân quyền**

* `FLOW-01–05` kiểm tra đặt vé rồi gửi lại cùng yêu cầu trả cùng booking và chỉ giảm một ghế. `REPLAY-01–08` kiểm tra xung đột khi đổi nội dung, khóa riêng theo người dùng và gửi lại sau khi hủy.  
* `OBJ-01–08` kiểm tra chủ vé đọc được booking, còn một khách khác đã xác minh nhận `403` với nội dung lỗi đúng mẫu và không lộ dữ liệu hành khách. `HISTORY-01–06` kiểm tra lịch sử tách theo từng khách và từ chối hai role quản trị trên API lịch sử dành cho `USER`.  
* `CANCEL-OWNER-01–05` kiểm tra người ngoài hủy bị từ chối và DB giữ nguyên, chủ vé hủy thành công, lần hủy lặp giữ nguyên số ghế. `PRIV-READ-*`, `CANCEL-ADMIN-*` và `CANCEL-ROOT-*` kiểm tra `ADMIN` và `SUPER_ADMIN` đọc, hủy được booking của khách và chỉ hoàn ghế một lần.  
* `ROLE-01–07` và `ROOT-01–04` thiết lập và xác nhận danh tính dùng trong các ca phân quyền, đồng thời kiểm tra quyền đọc danh sách chuyến quản trị. `ROLE-WRITE-01–05` xác nhận `USER` và `ADMIN` bị từ chối khi đổi role, còn `SUPER_ADMIN` cấp và thu hồi được `ADMIN`, với role trong DB khớp sau mỗi thao tác.  
* `TRIP-WRITE-01–09` đối chiếu thao tác tạo, sửa và hủy chuyến giữa khách và admin. `BOOK-WRITE-01–04` kiểm tra cả hai role quản trị bị từ chối trên API đặt vé dành cho khách, số booking và số ghế giữ nguyên.

**Danh mục, giới hạn và phụ thuộc**

* `CATALOG-01–02` kiểm tra phân trang trả đúng chuyến và đúng tổng số bản ghi. `LIMIT-01–09` kiểm tra danh mục từ chối body, kích thước trang vượt giới hạn, body ghi quá lớn trả `413`, sai media type trả `415`, và dữ liệu giữ nguyên sau khi bị chặn.  
* `CFG-01–03` kiểm tra security headers trên response danh mục và việc từ chối origin ngoài allowlist. `INV-01–02`kiểm tra OpenAPI và Actuator trả `404` qua cổng gateway công khai của stack kiểm thử.  
* `QUOTA-01–05` kiểm tra `429` và `Retry-After` khi hết quota theo IP hoặc người dùng, rồi kiểm tra truy cập danh mục khi quota được đặt lại. `DEP-01–04` kiểm tra khi Redis dừng, truy cập ẩn danh vẫn bị `401`, khách vẫn bị `403`, còn admin vẫn đọc được đúng chuyến.

## **3\. Semgrep gates**

Tám nhóm sau có verdict riêng trong `staging_checks` của Semgrep `candidate`:

* **`P01` — Quyền trên từng booking.** Chủ vé và admin đọc đúng vé, khách khác bị từ chối, lịch sử tách theo khách và hủy hợp lệ hoàn ghế. Đối chiếu booking và tồn ghế trong DB.  
* **`P02` — Xác thực.** Token hợp lệ cho đúng danh tính. Request ẩn danh, token hết hạn hoặc sai issuer bị từ chối và giữ nguyên booking, số ghế. Token cũ bị từ chối sau khi tài khoản bị vô hiệu hóa.  
* **`P03` — OTP và email.** Đăng ký tạo bản ghi chờ xác minh, mã từ Mailpit xác minh được tài khoản, gửi lại trong thời gian chờ giữ nguyên bản ghi và số thư.  
* **`P04` — Quyền ở cấp trường.** Sửa hồ sơ chỉ đổi cột được phép, request đăng ký hoặc đổi role sai bị từ chối, response chỉ có trường công khai.  
* **`P05` — Quyền thực hiện chức năng quản trị.** Kiểm tra ai được đổi role và hủy chuyến, xác nhận trạng thái trong DB và quyền hiện tại khi dùng lại JWT sau cấp hoặc thu hồi role.  
* **`P08` — Tính nhất quán của booking và tồn ghế.** Kiểm tra retry, hai yêu cầu cùng khóa chạy đồng thời, xung đột nội dung, khóa tách theo khách, role bị từ chối và hoàn ghế khi hủy.  
* **`P09` — Cấu hình triển khai.** Đối chiếu cổng public của profile HTTP/TLS, việc cô lập backend và phụ thuộc, khóa TLS chỉ đọc và cấu hình backend chỉ tin gateway đã khai báo.  
* **`P11` — Redis gián đoạn và phục hồi.** Kiểm tra log khi Redis lỗi và hồi phục, quyền admin vẫn được phân biệt với khách, và backend vẫn giới hạn đăng nhập trong lúc gián đoạn.

Ba mã còn lại có bằng chứng ở phần khác của gate. **`P06`** nằm ở các ca component về quota và giới hạn tài nguyên. **`P07`**nằm ở rule giới hạn kết quả truy vấn địa điểm. **`P10`** nằm ở các ca đối chiếu OpenAPI, route gateway và việc bật/tắt API docs.

## **4\. Bốn rule Semgrep riêng**

1. **`busbooking-location-search-without-native-result-cap`** tìm truy vấn native của `SpringDataLocationRepository.search` thiếu `LIMIT` cố định từ **1 đến 100** theo mẫu SQL mà rule nhận diện. Mục tiêu là chặn việc truy vấn công khai trả số dòng không giới hạn. Đây là rule có finding trên commit đầu.   
2. **`busbooking-spring-public-fallback`** bắt `anyRequest().permitAll()`. Chính sách mong đợi là khai báo rõ route công khai và từ chối mặc định với route còn lại.   
3. **`busbooking-spring-public-admin-tree`** bắt cấu hình công khai cả `/api/admin/**`. Route quản trị phải qua kiểm tra role.  
4. **`busbooking-gateway-management-wildcard`** bắt cấu hình gateway mở toàn bộ management endpoint bằng `exposure.include: "*"`. Chính sách mong đợi là liệt kê các endpoint quản trị cần công bố. 

## **5\. ZAP**

* **Passive ZAP quan sát traffic do bộ probe tạo qua gateway thật.** Đó là các giao dịch HTTP ở mục 2, từ đăng ký, OTP và đăng nhập đến hồ sơ, danh mục, booking và thao tác admin. ZAP chạy ở safe mode. Harness ghép giao dịch với lịch sử ZAP theo request ID, method, route và status.  
* **Active DAST quét trực tiếp backend test theo OpenAPI.** Job xác minh truy cập ẩn danh, import API contract rồi quét trong ngữ cảnh `USER` và `ADMIN`. Điều kiện pass là có traffic trên ít nhất **90% operation** và không có alert High. Ba lượt độc lập trên commit đầu đều có traffic trên **39/39 operation** và có alert High.

### **1\. Vấn đề**

Hệ thống ban đầu mắc hai nhóm rủi ro lớn:

* **Truyền dữ liệu nhạy cảm không mã hóa (**[CWE-319](https://cwe.mitre.org/data/definitions/319.html)) **:** Khi người dùng đăng nhập hoặc gửi mã xác thực (bearer token), dữ liệu đi qua giao thức HTTP thông thường do chưa cấu hình TLS termination (lớp giải mã HTTPS). Nếu tin tặc nghe lén đường truyền mạng, họ có thể đọc trộm mật khẩu hoặc token này.  
* **Bề mặt tấn công rộng:** Máy chủ cho phép truy cập trực tiếp từ bên ngoài vào cả 3 dịch vụ nội bộ:  
  * **Backend (8086):** Máy chủ xử lý logic chính.  
  * **PostgreSQL (5435):** Cơ sở dữ liệu (lẽ ra phải giấu kín tuyệt đối).  
  * **Mailpit (8026):** Công cụ giả lập gửi email dùng để test.  
  * Ngoài ra, hệ thống đang bật chế độ phát triển (dev profile), vô tình công khai luôn tài liệu hướng dẫn gọi API (như Swagger), giúp kẻ tấn công dễ dàng dò ra toàn bộ cấu trúc hệ thống.

### **2\. Nguyên nhân**

* **Kiến trúc:** File cấu hình triển khai ban đầu (docker-compose) mở cổng trực tiếp cho từng dịch vụ riêng lẻ mà không có lớp bảo vệ trung gian. Việc người ngoài có truy cập được hay không hoàn toàn phó mặc cho tường lửa (firewall) bên ngoài chứ bản thân ứng dụng không tự bảo vệ.  
* **Cách phát hiện:** Ở phiên bản code đầu tiên, hệ thống kiểm thử tự động (CI) chạy một bước kiểm tra cấu hình và xuất ra file topology.json. File này chỉ ra các cổng đang mở công khai, chế độ dev đang bật và việc thiếu cấu hình mã hóa TLS.

### **3\. Giải pháp**

Để thu hẹp bề mặt tấn công, nhóm phát triển đã áp dụng các design patterns:

* **Gatekeeper:** Đặt một **API Gateway** làm điểm tiếp xúc duy nhất với bên ngoài. Toàn bộ Backend, Database và Mailpit được giấu vào mạng nội bộ phía sau; người dùng bên ngoài không thể chạm trực tiếp tới chúng nữa.  
* **Gateway Routing:** Cấu hình trong application.yaml để Gateway chỉ cho phép đi qua đúng các đường dẫn (URL) và phương thức (GET, POST...) đã khai báo. Tài liệu API (docsRoute) được khóa lại bằng cờ cấu hình để không bị lộ trên môi trường thật.  
* **Gateway Offloading:** Đẩy các bước kiểm tra an toàn lên Gateway xử lý trước khi chuyển vào Backend:  
  * MaxBodySize...: Giới hạn dung lượng dữ liệu gửi lên (chống tấn công làm tràn bộ nhớ).  
  * RequireJson...: Bắt buộc dữ liệu gửi lên phải đúng định dạng JSON.  
  * EdgeCorsWebFilter: Kiểm soát CORS (chỉ cho phép các trang web nằm trong danh sách trắng được gọi API).  
* **Bật mã hóa TLS (**compose.tls.yaml**):** Bổ sung cấu hình mã hóa HTTPS tại lớp ngoài cùng để bảo vệ dữ liệu trên đường truyền.

### **4\. Kết quả**

Sau khi sửa, hệ thống được kiểm tra lại qua nhiều lớp để chứng minh giải pháp hoạt động thực tế:

* **Kiểm tra cấu hình (**P09**):** Xác nhận chỉ còn duy nhất cổng của Gateway được mở ra ngoài.  
* **Kiểm thử tích hợp TLS:** Xác nhận kết nối HTTPS hoạt động tốt, đồng thời bật cơ chế HSTS (ép trình duyệt luôn dùng HTTPS, cấm hạ cấp xuống HTTP).  
* **Passive DAST:** Hệ thống chạy thật qua ZAP proxy, gửi các gói tin mẫu đi xuyên qua Gateway và dùng công cụ ZAP để rà soát lỗ hổng:  
  * Truy cập vào tài liệu API hoặc trang kiểm tra sức khỏe hệ thống đều bị chặn và trả về lỗi 404 Not Found (giấu thành công).  
  * Truy cập từ tên miền lạ (sai CORS) bị chặn với lỗi 403 Forbidden.  
  * Việc đối chiếu request ID, đường dẫn và mã trạng thái chứng minh mọi luồng truy cập đều đã đi đúng qua lớp bảo vệ của Gateway mới.

### **1\. Vấn đề**

* **Cấp phát tài nguyên thiếu giới hạn (**[CWE-770](https://cwe.mitre.org/data/definitions/770.html)**) :** API công khai GET /api/locations cho phép người dùng lấy toàn bộ danh sách địa điểm khớp điều kiện tìm kiếm mà không có mức trần giới hạn số lượng.  
* **Rủi ro quá tải hệ thống:** Nếu danh mục địa điểm trong thực tế rất lớn, mỗi lần gọi API sẽ làm tăng vọt chi phí xử lý của máy chủ (ánh xạ dữ liệu sang object, tạo chuỗi JSON khổng lồ và tốn băng thông truyền tải), gây rủi ro bị tấn công DoS (tấn công từ chối dịch vụ)

### **2\. Nguyên nhân:**

* **Mã nguồn:** Hàm LocationController.list() gọi xuống tầng dữ liệu qua SpringDataLocationRepository.search(). Hàm này dùng câu lệnh SQL thuần (native SQL) để lọc và sắp xếp dữ liệu trên bảng locations, nhưng lại thiếu từ khóa LIMIT để giới hạn số dòng trả về từ PostgreSQL.  
* **Cách phát hiện:**  
  * **Quét mã nguồn tĩnh (SAST):** Semgrep (với luật tùy chỉnh busbooking-location-search-without-native-result-cap) phát hiện 1 lỗi tại hàm search() do thiếu LIMIT hằng số từ 1 đến 100 (hằng số `PageQuery.MAX_SIZE` quy định kích thước trang tối đa cho các API phân trang`)`.  
  * **Kiểm thử tích hợp:** Bài probe locationResultsAreBoundedAt100() tự động chèn 101 bản ghi vào PostgreSQL, gọi thử API qua MockMvc và phát hiện mảng JSON trả về có hơn 100 phần tử.

### **3\. Giải pháp**

Để khắc phục triệt để, nhóm phát triển chặn cả **lượng dữ liệu đi ra từ DB** lẫn **tần suất gọi đi vào từ người dùng**:

* **Giới hạn tại tầng dữ liệu (**LIMIT 100**):** Bổ sung trực tiếp LIMIT 100 vào câu truy vấn SpringDataLocationRepository.search() để PostgreSQL chỉ trả về tối đa 100 dòng mỗi lần tìm kiếm.  
* **Gateway Offloading \- Rate Limiting:** Khai báo chính sách giới hạn lượt truy cập (quota) theo địa chỉ IP trong file application.yaml:  
  * EdgeRateLimitGatewayFilterFactory định danh người gửi dựa trên tuyến đường (route) \+ địa chỉ IP.  
  * Hàm isAllowed() kiểm tra lượt gọi còn lại thông qua thuật toán Token Bucket lưu trên Redis.  
  * Nếu người dùng gửi yêu cầu dồn dập làm cạn quota, Gateway chặn ngay lập tức với mã lỗi 429 Too Many Requests trước khi request chạm tới Backend.

### **4\. Kết quả**

* **Quét mã nguồn (SAST):** Chạy lại Semgrep trên phiên bản code mới cho kết quả 0 lỗi (đã tuân thủ quy tắc giới hạn dòng).  
* **Kiểm thử giới hạn tần suất (Passive DAST):** Giả lập trạng thái Redis gần hết token, sau đó gửi các yêu cầu GET /api/trips (và API danh sách chuyến của quản trị viên) đi qua Gateway. Hệ thống trả về đúng mã lỗi 429, hai kịch bản kiểm thử QUOTA-01 và QUOTA-03 đều đạt.

### **1\. Vấn đề**

* **Xác minh chữ ký mật mã sai (**[CWE-347](https://cwe.mitre.org/data/definitions/347.html)**):** Hệ thống dùng thuật toán HS256 để ký và xác minh chữ ký của token do chỉ có một mình backend.  
* **Rủi ro dùng chung khóa bí mật:** Thuật toán HS256 sử dụng một khóa bí mật duy nhất cho cả hai việc: tạo chữ ký và xác minh chữ ký. Nếu đưa khóa này cho Gateway để kiểm tra token, Gateway cũng nghiễm nhiên có khả năng tự tạo ra token giả mạo. Nếu tin tặc chiếm được quyền điều khiển Gateway, chúng có thể tự cấp quyền quản trị viên cho bất kỳ tài khoản nào.  
* **Mục tiêu bảo vệ:** Chỉ cấp cho Gateway quyền xác minh bằng khóa công khai → không thể tạo token, đồng thời chặn đứng các token hết hạn hoặc sai nguồn phát hành (issuer) ngay tại cửa ngõ trước khi người dùng thực hiện các thao tác quan trọng như đặt vé.

### **2\. Nguyên nhân**

* **Về kiến trúc xác thực:** Ban đầu, hệ thống chỉ có một mình Backend xử lý mọi thứ nên JwtService dùng thuật toán đối xứng HS256 cho cả hàm ký (signWith()) và hàm kiểm tra (verifyWith()). Khi bổ sung thêm API Gateway chạy ở một tiến trình độc lập, nhu cầu kiểm tra token ngay tại Gateway phát sinh mâu thuẫn về việc chia sẻ khóa.  
* **Cách phát hiện**: Bài test probe jwtAlgorithmIsRs256ForLaterSecurityPolicy() đọc header của JWT do Backend phát hành và kiểm tra xem có đúng chuẩn RS256 không. Bài test này báo fail vì hệ thống cũ đang dùng HS256.

### **3\. Giải pháp**

Dùng mẫu thiết kế **Gateway Offloading** để đẩy việc xác minh danh tính lên tuyến biên, kết hợp tách cặp khóa bảo mật:

* **Asymmetric Key Split:** Chuyển sang thuật toán RS256 dùng 2 khóa riêng biệt:  
  * **Backend** giữ **k**hóa riêng tư để độc quyền phát hành và ký token mới qua JwtService.issue().  
  * **Gateway** chỉ được cấp khóa công khai qua cấu hình Docker Compose — chỉ đủ quyền đọc và kiểm tra chữ ký, hoàn toàn bất lực trong việc tạo token mới.  
* **Kiểm tra tại Gateway:** Bộ lọc RequireJwtGatewayFilterFactory trích xuất bearer token và gọi EdgeJwtVerifier.verify() để kiểm duyệt toàn diện trước khi cho đi tiếp:  
  * Bắt buộc thuật toán phải là RS256 (chống tấn công đánh tráo thuật toán).  
  * Kiểm tra chữ ký hợp lệ, đúng nguồn phát hành (issuer), mã người dùng (subject) phải là số ID dương, cùng thời điểm phát hành (iat) và thời hạn sử dụng (exp).  
* **Phòng thủ nhiều lớp tại Backend:** SecurityConfig ở Backend vẫn giữ quyền quyết định cuối cùng dựa trên vai trò (role), trạng thái tài khoản hiện tại và quy tắc nghiệp vụ.

### **4\. Kết quả**

* **Kiểm tra cấu hình (**P09**):** Xác nhận file cấu hình đã tách bạch khóa công khai cho Gateway và khóa riêng tư cho Backend.  
* **Kiểm thử chặn token lỗi (**P02**):** Gửi các token đã hết hạn hoặc sai issuer qua Gateway và xác nhận dữ liệu đặt vé (booking) cùng trạng thái ghế trong hệ thống hoàn toàn không bị thay đổi.  
* **Kiểm thử cập nhật quyền (**P05**):** Xác nhận rằng với một token còn hạn nhưng quyền hạn của người dùng đã bị thay đổi trên hệ thống, yêu cầu vẫn bị kiểm tra lại chính xác ở lớp nghiệp vụ phía sau.

### **1\. Vấn đề**

* **Lỗ hổng thực thi sai quy trình nghiệp vụ (**[CWE-841](https://cwe.mitre.org/data/definitions/841.html)**):** `POST /api/bookings` thiếu cơ chế nhận diện các yêu cầu bị lặp lại.  
* **Hai kịch bản lỗi thực tế:**  
  * **Mất kết nối khi đang đặt vé:** Người dùng bấm đặt vé, server đã tạo vé và trừ ghế xong, nhưng mạng chập chờn khiến phản hồi không về tới máy người dùng. App/trình duyệt tự động gửi lại yêu cầu cũ $\rightarrow$ hệ thống tưởng là giao dịch mới nên tạo thêm vé nữa và trừ thêm ghế.  
  * **Thất bại trước, thành công sau:** Lần 1 đặt lỗi, lần 2 đặt thành công. Nếu sau lần 2 hệ thống/người dùng vô tình gửi lại đúng yêu cầu của lần thành công đó, server vẫn tiếp tục sinh ra một mã đặt vé (booking ID) mới thay vì trả lại vé vừa tạo ở lần 2\.

### **2\. Nguyên nhân**

* **Nguyên nhân:**  
  * Ở tầng API: Endpoint POST /api/bookings không yêu cầu client gửi kèm Idempotency-Key.  
  * Ở tầng Database: Không có bảng hay ràng buộc nào lưu vết rằng "Người dùng A với ý định đặt vé X đã được cấp mã vé Y rồi".  
* **Cách phát hiện:** Bài test probe chạy giả lập trường hợp trên bằng MockMvc kết hợp database PostgreSQL để giả lập việc gửi lại request. Kết quả test báo fail vì hệ thống trả về 2 mã vé khác nhau cho cùng 1 thao tác.

### **3\. Giải pháp**

Hệ thống kết hợp kiểm soát ở tầng API và ràng buộc transaction ở PostgreSQL:

1. **Định danh ý định đặt vé:** Client gửi kèm header Idempotency-Key.  
2. **Atomic Transaction:** Trong hàm BookingService.create(), việc lưu khóa idempotency và việc tạo vé được gộp chung vào một giao dịch PostgreSQL duy nhất thông qua khóa chính kết hợp (user\_id, idem\_key) kèm theo mã hash của nội dung yêu cầu.  
3. **Xử lý khi có yêu cầu gửi lại (**replay()**):**  
   * **Trùng key \+ hash khớp:** Hệ thống hiểu đây là thao tác gửi lại do rớt mạng $\rightarrow$ không trừ thêm ghế, lấy ngay vé cũ đã tạo để trả về.  
   * **Trùng key \+ hash lệch:** Hệ thống từ chối xử lý (báo lỗi xung đột) vì cùng một mã giao dịch không thể dùng cho hai nội dung đặt vé khác nhau.  
4. **Cơ chế Rollback khi lỗi:** Nếu quá trình tạo vé thất bại (ví dụ hết ghế, lỗi thanh toán), toàn bộ giao dịch sẽ bị hủy bỏ, bao gồm cả bản ghi idem\_key. Nhờ vậy, khóa này không bị "chết", người dùng có thể dùng lại chính khóa đó để thử lại sau.

### **4\. Kết quả**

* **failedBookingDoesNotConsumeKey:** Kiểm tra lại quy tắc rollback — đảm bảo nếu đặt vé lỗi thì key vẫn còn nguyên giá trị sử dụng cho lần sau.  
* **Test đồng thời (**P08**):** Bắn nhiều request giống nhau vào cùng một thời điểm để chứng minh hệ thống chỉ tạo đúng 1 vé và trừ đúng 1 lần ghế.  
* **FLOW/REPLAY \+ ZAP \+ PostgreSQL:** Chạy kịch bản tổng hợp qua API Gateway (tạo mới, gửi lại y nguyên, gửi lại nhưng cố tình sửa nội dung, đổi sang user khác). Sau đó đối chiếu chéo lịch sử bắt gói tin qua proxy ZAP với dữ liệu thực tế nằm trong PostgreSQL để khẳng định hệ thống vận hành chính xác tuyệt đối.

### **1\. Vấn đề**

* **Lỗi thực thi sai quy trình nghiệp vụ (**[CWE-841](https://cwe.mitre.org/data/definitions/841.html)**):** Khi có yêu cầu đặt một chuyến đã khởi hành, hệ thống không chặn lại như thiết kế mà vẫn cho đi tiếp qua bước kiểm tra.  
* **Kịch bản lỗi thực tế:** Yêu cầu đặt chuyến đã lăn bánh vượt qua được bước từ chối dự kiến, dẫn đến việc hệ thống vẫn ghi nhận tạo vé và trừ ghế ngay cả khi chuyến đi đã đóng.

### **2\. Nguyên nhân**

* **Nghiệp vụ và dữ liệu:** Hàm BookingService.create() đã thực hiện khóa dòng dữ liệu (row locking) và kiểm tra số lượng ghế trống, nhưng lại bỏ sót điều kiện kiểm tra mốc thời gian khởi hành của chuyến.  
* **Cách phát hiện:** Bài test departedTripMustNotBeBookable() đã mock một chuyến đi đã khởi hành và thử gửi lệnh đặt vé. Kết quả assertion kỳ vọng hệ thống phải từ chối nhưng lệnh đặt vẫn được chấp nhận.

### **3\. Giải pháp**

Để ngăn chặn việc đặt vé quá hạn ngay cả khi có nhiều người truy cập cùng lúc, nhóm phát triển đã đưa toàn bộ điều kiện kiểm tra xuống thẳng thao tác ghi ở tầng cơ sở dữ liệu:

* **Tính toán ngưỡng thời gian hợp lệ:** Sử dụng BookingWindow.earliestBookableDeparture() để xác định mốc thời điểm khởi hành sớm nhất còn được phép đặt vé.  
* **Cập nhật có điều kiện:** Thay vì kiểm tra rời rạc ở tầng code ứng dụng, luồng xử lý mới (BookingService.book() gọi TripRepositoryAdapter.reserveSeats()) gộp tất cả các điều kiện bắt buộc vào cùng một câu lệnh UPDATE trong database:  
  * Trạng thái chuyến đi phải đang mở.  
  * Số ghế trống còn đủ đáp ứng yêu cầu.  
  * Thời gian khởi hành (departure\_time) phải nằm sau ngưỡng cho phép.

### **4\. Kết quả**

* **Integration test (**TripBookingIntegrationTest**):** Đạt kết quả 9/9 bài test thành công.  
* **Chặn đặt vé đúng thời điểm (**departedTripStaysReadableButCannotBeBooked**):**  
  * **Chuyến vừa chạm mốc giờ khởi hành hoặc đã khởi hành:** Hệ thống vẫn cho phép xem thông tin chuyến nhưng từ chối đặt vé với mã lỗi HTTP 400 (Bad Request), đồng thời giữ nguyên số ghế và không phát sinh bản ghi booking mới.  
  * **Chuyến vẫn còn trong thời hạn mở bán:** Hệ thống xử lý bình thường và trả về mã 201 Created.  
* **Chống bán vượt số ghế (**concurrentRequestsCannotOversellSeats**):** Xác nhận khi có nhiều yêu cầu đặt vé gửi đến đồng thời, số lượng ghế tồn kho vẫn được bảo toàn chính xác, không xảy ra tình trạng bán lố (oversell).

### **1\. Vấn đề**

* **Cấp phát tài nguyên không giới hạn (**[CWE-770](https://cwe.mitre.org/data/definitions/770.html)**):** Cấu hình kết nối tới PostgreSQL thiếu ngưỡng thời gian chờ tối đa.  
* **Treo kết nối khi tranh chấp dữ liệu:** Mặc định, PostgreSQL đặt tham số lock\_timeout \= 0 (chờ vô thời hạn). Khi nhiều giao dịch cùng thao tác trên một dữ liệu (lock contention), giao dịch đến sau phải đứng chờ giao dịch trước mở khóa mà không tự hủy. Nếu sự cố kéo dài, hàng loạt kết nối trong nhóm kết nối dùng chung (*connection pool*) sẽ bị giữ chặt, khiến các yêu cầu khác của người dùng bị nghẽn hoặc làm gián đoạn dịch vụ, tiềm ẩn nguy cơ cạn kiệt tài nguyên.

### **2\. Nguyên nhân**

* **Thiếu thiết lập ở cấu hình nguồn dữ liệu:** Ở phiên bản đầu tiên, cấu hình kết nối database của dự án không khai báo giới hạn thời gian chờ khóa.  
* **Cách phát hiện:** Bài probe databaseLockAndStatementTimeoutsAreBounded() dùng kết nối của ứng dụng để đọc trực tiếp thông số cấu hình từ PostgreSQL. Kết quả ghi nhận lock\_timeout vẫn bằng 0 nên bài test báo fail.

### **3\. Giải pháp**

* **Áp đặt ngưỡng thời gian mặc định trên Datasource:** Cài đặt mức trần cố định cho mỗi kết nối với hai tham số:  
  * lock\_timeout \= 2 giây: Thời gian tối đa một truy vấn được phép đứng chờ mở khóa dữ liệu. Nếu quá 2 giây vẫn chưa mở khóa, PostgreSQL sẽ chủ động hủy truy vấn này.  
  * statement\_timeout \= 3 giây: Tổng thời gian tối đa cho phép một câu lệnh SQL thực thi từ lúc bắt đầu đến khi hoàn tất.

### **4\. Kết quả**

* **Xác nhận tham số cấu hình (connectionsCarryConfiguredTimeouts):** Chạy lại truy vấn kiểm tra cấu hình tương đương với bài probe ban đầu và xác nhận cả hai tham số đã được áp dụng chính xác (lock\_timeout đạt 2 giây và statement\_timeout đạt 3 giây).