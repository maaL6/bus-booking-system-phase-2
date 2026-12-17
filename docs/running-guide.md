# Hướng dẫn chạy hệ thống hiện tại

Hướng dẫn của Pha 1 (một backend, PostgreSQL, Mailpit; chạy backend bằng Maven trên Windows) vẫn ở
[`phase1/06-running-guide.md`](phase1/06-running-guide.md) và dùng được cho cách chạy backend trực tiếp. Tài liệu
này mô tả cách chạy cả hệ thống bằng Docker Compose.

## 1. Yêu cầu

- Docker Desktop (Windows/macOS) hoặc Docker Engine + plugin Compose v2 (Linux). Overlay `compose.tls.yaml` cần
  Compose 2.24.4 trở lên.
- `openssl` để sinh khóa (trên Windows dùng Git Bash).
- Smoke test cần thêm `bash`, `curl`, `python3`.

## 2. Biến môi trường

Tạo `.env` từ **`.env.docker.example`** (không dùng `.env.example`, file đó dành cho chạy backend bằng Maven):

```bash
[ -f .env ] || cp .env.docker.example .env
```

Các biến bắt buộc, thiếu là `docker compose` dừng với thông báo `..._required`:

| Biến | Cách sinh / ý nghĩa |
|---|---|
| `JWT_PRIVATE_KEY` | Khóa bí mật RSA ≥ 2048 bit, PKCS#8 DER, Base64 một dòng. Chỉ backend và `worker` nhận |
| `JWT_PUBLIC_KEY` | Nửa công khai của **cùng** khóa trên. Chỉ gateway nhận |
| `EMAIL_OTP_SECRET` | `openssl rand -base64 32` |
| `DB_PASSWORD`, `REDIS_EDGE_PASSWORD`, `REDIS_APP_PASSWORD`, `RABBITMQ_PASSWORD` | `openssl rand -hex 24` |

Sinh cặp khóa JWT (chạy ngoài thư mục repo để không lỡ commit file khóa):

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 | openssl pkcs8 -topk8 -nocrypt -outform DER -out jwt-private.der
base64 < jwt-private.der | tr -d '\n'                                                    # JWT_PRIVATE_KEY
openssl pkey -inform DER -in jwt-private.der -pubout -outform DER | base64 | tr -d '\n'   # JWT_PUBLIC_KEY
```

Lệch cặp khóa thì cả hai service vẫn khởi động, đăng nhập vẫn thành công, nhưng mọi request cần đăng nhập nhận
`401` ngay tại gateway.

Biến tùy chọn hay dùng:

| Biến | Mặc định | Ý nghĩa |
|---|---|---|
| `CORS_ALLOWED_ORIGINS` | | Origin trình duyệt được phép (gateway xử lý CORS) |
| `BACKEND_REPLICAS`, `BACKEND_READ_REPLICAS`, `WORKER_REPLICAS` | 2, 2, 1 | Số replica |
| `GATEWAY_2_REPLICAS`, `BACKEND_READ_URIS` | 1, `http://backend-read:8085` | Đặt `0` và rỗng (cùng `BACKEND_READ_REPLICAS=0`) để chạy bố cục gộp ([`architecture.md`](architecture.md) mục 6) |
| `GATEWAY_RATE_LIMIT_ENABLED` | `true` | `false` để tắt rate limit ở gateway khi phát triển (mọi client từ máy host chung một địa chỉ) |
| `APP_CACHE_ENABLED` | `true` | Tắt cache `redis-app` |
| `DB_LOCK_TIMEOUT_MS`, `DB_STATEMENT_TIMEOUT_MS`, `DB_POOL_TIMEOUT_MS` | 1500, 2000, 1000 | Timeout DB; tăng thì phải tăng timeout route của gateway, nếu không client nhận `504` thay vì `503` |
| `BOOKING_TIME_ZONE`, `BOOKING_CUTOFF_MINUTES` | `Asia/Ho_Chi_Minh`, 0 | Múi giờ nghiệp vụ và giờ đóng bán |
| `BOOKING_ADMISSION_ACQUIRE_TIMEOUT_MS`, `BOOKING_ADMISSION_MAX_QUEUED` | 500, 128 | Admission theo chuyến |
| `SHUTDOWN_PRESTOP_DELAY_MS` | 4000 (Compose) | Thời gian còn phục vụ sau khi báo not-ready |

## 3. Chạy stack chính

```bash
docker compose config --quiet          # kiểm tra cấu hình
docker compose up -d --build
docker compose ps                      # đợi các service "healthy"
curl http://localhost:8080/api/trips
```

Thứ tự khởi động do Compose lo: PostgreSQL → `migrate` (Flyway, chạy xong thì thoát) → backend → gateway →
`edge-lb`. Chỉ cổng `8080` mở ra máy.

Dừng giữ dữ liệu: `docker compose down`. Thêm `-v` là xóa cả volume database.

## 4. Overlay

Overlay không tự nạp; phải ghi đủ các file `-f` trong **mọi** lệnh của phiên đó, kể cả `ps`, `logs`, `down`.

| Overlay | Lệnh | Thêm gì |
|---|---|---|
| Phát triển | `docker compose -f compose.yaml -f compose.dev.yaml up -d --build` | Mở PostgreSQL `127.0.0.1:5435`, Mailpit UI `127.0.0.1:8026`, backend `127.0.0.1:8086` (Swagger tại `/swagger-ui/index.html`). Bỏ sự cô lập mạng, chỉ dùng trên máy cá nhân |
| HTTPS | `export GATEWAY_TLS_KEYSTORE_PASSWORD=...`, `scripts/ops/generate-dev-cert.sh --container-readable`, rồi `docker compose -f compose.yaml -f compose.tls.yaml up -d --build` | `edge-lb` mở `8443` thay cho `8080`, gateway kết thúc TLS (`curl -k https://localhost:8443/api/trips`) |
| HA | `docker compose -f compose.yaml -f compose.ha.yaml up -d --build` | PostgreSQL standby + tự failover, tách đọc/ghi, RabbitMQ 3 node với quorum queue, `edge-lb-2` (cổng `8082`) |
| Observability | `docker compose -f compose.yaml -f compose.observability.yaml up -d` | Prometheus `:9090`, Grafana `:3000` (`GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD`, mặc định `admin`), exporter cho PostgreSQL và Redis, cảnh báo SLO |
| Backup | `docker compose -f compose.yaml -f compose.backup.yaml up -d` | Sidecar backup mỗi `BACKUP_INTERVAL_SECONDS` |

## 5. Kiểm tra

- **Health:** `docker compose ps`; từ trong container: `docker compose exec backend curl -fsS http://localhost:8085/actuator/health/readiness`.
  Actuator không đi qua gateway.
- **OTP khi không mở Mailpit UI:**
  `docker compose exec mailpit wget -qO- "http://localhost:8025/api/v1/search?query=to:<email>"` lấy `ID`, rồi
  `docker compose exec mailpit wget -qO- http://localhost:8025/api/v1/message/<ID>` (mã trong trường `Text`).
- **Smoke test** (dựng project Compose riêng với secret ngẫu nhiên, luôn gỡ khi xong; không chạy song song với
  stack đang chạy):

  | Script | Kiểm gì |
  |---|---|
  | `scripts/smoke/compose-smoke.sh` | Cô lập mạng, đăng ký → OTP → đăng nhập qua gateway, `401` ở biên, rate limit và fail-open. CI chạy script này |
  | `scripts/smoke/compose-availability.sh` | 13 kịch bản lỗi: mất replica, mất Redis, mất Mailpit, khóa dòng DB trả `503` |
  | `scripts/smoke/compose-ha.sh` | Failover PostgreSQL và định tuyến đọc sang standby |

- **Backup/khôi phục thử:** `scripts/ops/backup-postgres.sh`, rồi
  `scripts/ops/restore-postgres.sh --verify-only backups/postgres/<file>.dump`.

## 6. Đo tải

Harness so sánh với bản Pha 1 trên cùng 4 CPU: [`../load-tests/perf/README.md`](../load-tests/perf/README.md).
Kịch bản chịu lỗi trên Kaggle: `load-tests/availability/`.

## 7. Lỗi thường gặp

| Hiện tượng | Nguyên nhân / xử lý |
|---|---|
| `docker compose` dừng với `REDIS_EDGE_PASSWORD_required` (hoặc biến khác) | `.env` tạo từ `.env.example`; tạo lại từ `.env.docker.example` |
| Backend không khởi động: `JWT_PRIVATE_KEY must be a PKCS#8 RSA private key` | Khóa dạng PKCS#1 (OpenSSL 3 `genpkey -outform DER`); chuyển bằng `openssl pkcs8 -topk8 -nocrypt` như mục 2 |
| Mọi request cần đăng nhập đều `401` dù vừa đăng nhập | `JWT_PUBLIC_KEY` không cùng cặp với `JWT_PRIVATE_KEY`, hoặc `JWT_ISSUER` khác nhau |
| `401` với token cũ | Token HS256 từ Pha 1 hoặc ký bằng khóa đã thay; đăng nhập lại |
| `403 Cross-origin request is not allowed` | Origin chưa có trong `CORS_ALLOWED_ORIGINS` |
| `429` liên tục khi thử từ máy | Mọi client từ host chung một địa chỉ ở gateway; đặt `GATEWAY_RATE_LIMIT_ENABLED=false` khi phát triển |
| `503 SERVICE_BUSY` | DB bận hoặc chuyến đang bị tranh; thử lại sau `Retry-After` |
| Swagger `404` ở `8080` | Gateway không định tuyến tài liệu; dùng `8086` với `compose.dev.yaml` |
| Flyway báo checksum mismatch | Không sửa migration đã áp dụng, không `flyway repair`; tạo migration mới |
| Giờ chuyến lệch 7 giờ trên DB cũ | Dữ liệu tạo trước bản sửa múi giờ; `docker compose down -v` rồi chạy lại |
