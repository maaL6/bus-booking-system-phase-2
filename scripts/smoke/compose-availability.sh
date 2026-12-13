#!/usr/bin/env bash
# Availability and fault-tolerance test suite for the Compose stack (compose.yaml only).
#
# Builds and starts the stack in its own Compose project with throwaway secrets, runs availability,
# health-probe, graceful-degradation, fail-open, fail-fast (503) and recovery checks, and always
# tears the project down again (containers, networks and volumes), also on failure.
# Each check prints PASS or FAIL; the script exits non-zero if any check fails.
#
#   COMPOSE_PROJECT  Compose project name (default busbooking-availability). The project is removed
#                    with "down -v" at the end, so the script refuses to start if a project with this
#                    name already has containers, networks or volumes, unless --force is given.
#
# Usage: scripts/smoke/compose-availability.sh [--force] [--no-build]
# Needs bash, openssl, curl and docker compose v2. Port 8080 on the host must be free.
set -euo pipefail

PROJECT="${COMPOSE_PROJECT:-busbooking-availability}"
FORCE=false
NO_BUILD=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --force)
            FORCE=true
            ;;
        --no-build)
            NO_BUILD=true
            ;;
        *)
            echo "usage: $0 [--force] [--no-build]" >&2
            exit 2
            ;;
    esac
    shift
done

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE_YAML="$REPO_DIR/compose.yaml"
GATEWAY_URL="http://localhost:8080"
CURL_IMAGE="curlimages/curl:8.17.0"
APP_SUBNET="172.28.10.0/24"
# Fixed container names in compose.yaml; another stack using them makes "up" fail.
FIXED_CONTAINER_NAMES=(busbooking-db busbooking-docker-mailpit)

WORK_DIR=""
STARTED=false
COMPLETED=false
FAILURES=0
DB_PASSWORD=""
EMAIL_OTP_SECRET=""
JWT_PRIVATE_KEY=""
JWT_PUBLIC_KEY=""
REDIS_EDGE_PASSWORD=""
REDIS_APP_PASSWORD=""
RABBITMQ_PASSWORD=""
TEST_PASSWORD=""
ACCESS_TOKEN=""
SEEDED_TRIP_ID=""

compose() {
    docker compose -p "$PROJECT" -f "$COMPOSE_YAML" --env-file "$WORK_DIR/avail.env" "$@"
}

redact() {
    local line secret
    while IFS= read -r line || [[ -n "$line" ]]; do
        for secret in "$DB_PASSWORD" "$EMAIL_OTP_SECRET" "$JWT_PRIVATE_KEY" "$ACCESS_TOKEN" "$TEST_PASSWORD" \
                "$REDIS_EDGE_PASSWORD" "$REDIS_APP_PASSWORD" "$RABBITMQ_PASSWORD"; do
            [[ -n "$secret" ]] && line="${line//"$secret"/<redacted>}"
        done
        printf '%s\n' "$line"
    done
}

run_bounded() {
    local limit=$1 pid watcher status=0
    shift
    "$@" &
    pid=$!
    (
        i=0
        while [[ $i -lt $limit ]]; do
            sleep 1
            kill -0 "$pid" 2>/dev/null || exit 0
            i=$((i + 1))
        done
        echo "      timed out after ${limit}s: $1" >&2
        kill -TERM "$pid" 2>/dev/null
    ) &
    watcher=$!
    wait "$pid" || status=$?
    wait "$watcher" 2>/dev/null || true
    return "$status"
}

cleanup() {
    local status=$?
    set +e
    if $STARTED; then
        if [[ $status -ne 0 || $FAILURES -ne 0 ]]; then
            echo "---- last edge-lb, gateway, backend, worker, postgres, rabbitmq, redis-app and redis-edge log lines ----"
            run_bounded 30 compose logs --no-color --tail 60 edge-lb gateway gateway-2 backend backend-read worker postgres rabbitmq redis-app redis-edge \
                >"$WORK_DIR/logs.txt" 2>&1
            redact <"$WORK_DIR/logs.txt"
        fi
        echo "Tearing down project $PROJECT"
        compose down -v --remove-orphans --timeout 10 >/dev/null 2>&1
    fi
    [[ -n "$WORK_DIR" ]] && rm -rf "$WORK_DIR"
    if [[ $status -eq 0 && ( $FAILURES -ne 0 || $COMPLETED == false ) ]]; then
        status=1
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1${2:+ ($2)}"; FAILURES=$((FAILURES + 1)); }

http_status() {
    curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$@" || true
}

project_network() {
    docker network ls -q \
        --filter "label=com.docker.compose.project=$PROJECT" \
        --filter "label=com.docker.compose.network=$1" | head -n 1
}

edge_curl() {
    if [[ -z "${EDGE_NETWORK:-}" ]]; then
        echo "      edge network of project $PROJECT not found" >&2
        return 125
    fi
    docker run --rm --pull never --network "$EDGE_NETWORK" "$CURL_IMAGE" "$@"
}

ip_to_int() {
    local a b c d
    IFS=. read -r a b c d <<< "$1"
    echo $(( (a << 24) + (b << 16) + (c << 8) + d ))
}

cidrs_overlap() {
    local ip1="${1%/*}" len1="${1#*/}" ip2="${2%/*}" len2="${2#*/}"
    [[ "$ip1" == *:* || "$ip2" == *:* ]] && return 1
    local start1 start2 end1 end2
    start1=$(( $(ip_to_int "$ip1") & (0xFFFFFFFF << (32 - len1)) & 0xFFFFFFFF ))
    start2=$(( $(ip_to_int "$ip2") & (0xFFFFFFFF << (32 - len2)) & 0xFFFFFFFF ))
    end1=$(( start1 + (1 << (32 - len1)) - 1 ))
    end2=$(( start2 + (1 << (32 - len2)) - 1 ))
    (( start1 <= end2 && start2 <= end1 ))
}

# Queries an actuator endpoint inside the first container of a service ("gateway", "backend", ...).
# Outputs "<http_code> <body>".
service_actuator() {
    local service=$1 port=$2 path=$3 max_time=${4:-5}
    local raw
    raw="$(compose exec -T "$service" curl -s -w '\n%{http_code}' --max-time "$max_time" \
        "http://localhost:${port}${path}" 2>/dev/null | tr -d '\r' || true)"
    if [[ -z "$raw" ]]; then
        echo "000 "
        return 0
    fi
    local code body
    code="$(printf '%s\n' "$raw" | tail -n 1)"
    body="$(printf '%s\n' "$raw" | sed '$d')"
    printf '%s %s\n' "$code" "$body"
}

assert_actuator_up() {
    local service=$1 port=$2 path=$3
    local result code body
    result="$(service_actuator "$service" "$port" "$path" 5)"
    code="${result%% *}"
    body="${result#* }"
    if [[ "$code" != 200 ]]; then
        echo "      $service $path: got HTTP $code, expected 200 (body: $body)"
        return 1
    fi
    if [[ "$body" != *'"status":"UP"'* ]]; then
        echo "      $service $path: expected status UP, got: $body"
        return 1
    fi
    if [[ "$body" == *'"components"'* || "$body" == *'"details"'* ]]; then
        echo "      $service $path: leaked component details: $body"
        return 1
    fi
    return 0
}

# Counts the log lines of one or more services ($1, space-separated) that contain $2.
service_log_count() {
    local services=$1 pattern=$2 logs count
    # shellcheck disable=SC2086
    logs="$(run_bounded 30 compose logs --no-color $services 2>/dev/null)" || return 1
    count="$(printf '%s\n' "$logs" | grep -c -- "$pattern" || true)"
    echo "${count:-0}"
}

gateway_log_count() {
    service_log_count "gateway gateway-2" "$1"
}

# Both gateways answer UP on the actuator path $1.
assert_gateways_up() {
    local ok=true
    assert_actuator_up gateway 8081 "$1" || ok=false
    assert_actuator_up gateway-2 8081 "$1" || ok=false
    $ok
}

# Both backend pools answer UP on the actuator path $1.
assert_backends_up() {
    local ok=true
    assert_actuator_up backend 8085 "$1" || ok=false
    assert_actuator_up backend-read 8085 "$1" || ok=false
    $ok
}

# Sends $1 GET /api/locations in a row and prints how many were answered 200.
count_ok_reads() {
    local n=$1 ok=0 i
    for i in $(seq 1 "$n"); do
        [[ "$(http_status "$GATEWAY_URL/api/locations")" == 200 ]] && ok=$((ok + 1))
    done
    echo "$ok"
}

# Waits until edge-lb's log has more than $2 lines saying that server $1 is UP.
wait_for_lb_server_up() {
    local server=$1 before=$2 i now
    for i in $(seq 1 60); do
        now="$(service_log_count edge-lb "Server http/$server is UP")" || now=""
        [[ -n "$now" && "$now" -gt "$before" ]] && return 0
        sleep 1
    done
    return 1
}

catalog_burst() {
    local dir=$1 count=$2
    rm -rf "$dir"
    mkdir -p "$dir"
    seq 1 "$count" | awk -v url="$GATEWAY_URL/api/trips" '{print url}' \
        | xargs -P 10 -n 10 curl -s --max-time 10 -o /dev/null -w '%{http_code}\n' || true
}

# Waits until the first container of the backend service $2 (default "backend") reports ready.
wait_for_backend_readiness() {
    local timeout_s=${1:-90} service=${2:-backend} i result code body
    for i in $(seq 1 "$timeout_s"); do
        result="$(service_actuator "$service" 8085 /actuator/health/readiness 5)"
        code="${result%% *}"
        body="${result#* }"
        if [[ "$code" == 200 && "$body" == *'"status":"UP"'* ]]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_gateway_up() {
    local timeout_s=${1:-60} i status
    for i in $(seq 1 "$timeout_s"); do
        status="$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$GATEWAY_URL/api/trips" || true)"
        if [[ "$status" == 200 ]]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

# ---- Pre-flight checks ----

if [[ -n "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")$(docker network ls -q \
        --filter "label=com.docker.compose.project=$PROJECT")$(docker volume ls -q \
        --filter "label=com.docker.compose.project=$PROJECT")" ]] && ! $FORCE; then
    echo "Compose project $PROJECT already has containers, networks or volumes; this run would remove" \
        "them with 'down -v'. Choose another COMPOSE_PROJECT or pass --force." >&2
    exit 2
fi

for name in "${FIXED_CONTAINER_NAMES[@]}"; do
    owner="$(docker ps -a --filter "name=^/${name}$" --format '{{.Label "com.docker.compose.project"}}')"
    if [[ -n "$(docker ps -aq --filter "name=^/${name}$")" && "$owner" != "$PROJECT" ]]; then
        echo "Container name $name is already used outside project $PROJECT (project: ${owner:-none}); stop it first." >&2
        exit 2
    fi
done

for network in $(docker network ls -q); do
    [[ "$(docker network inspect -f '{{index .Labels "com.docker.compose.project"}}' "$network")" == "$PROJECT" ]] \
        && continue
    for subnet in $(docker network inspect -f '{{range .IPAM.Config}}{{.Subnet}} {{end}}' "$network"); do
        if cidrs_overlap "$subnet" "$APP_SUBNET"; then
            echo "Docker network $(docker network inspect -f '{{.Name}}' "$network") uses $subnet, which overlaps" \
                "the app subnet $APP_SUBNET of compose.yaml; remove or stop that stack first." >&2
            exit 2
        fi
    done
done

# ---- Throwaway configuration ----

WORK_DIR="$(mktemp -d)"
if command -v cygpath >/dev/null 2>&1; then
    WORK_DIR="$(cygpath -m "$WORK_DIR")"
fi
umask 077
DB_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
EMAIL_OTP_SECRET="$(openssl rand -base64 32 | tr -d '\r\n')"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null \
    | openssl pkcs8 -topk8 -nocrypt -outform DER -out "$WORK_DIR/jwt-private.der"
JWT_PRIVATE_KEY="$(base64 < "$WORK_DIR/jwt-private.der" | tr -d '\r\n')"
JWT_PUBLIC_KEY="$(openssl pkey -inform DER -in "$WORK_DIR/jwt-private.der" -pubout -outform DER \
    | base64 | tr -d '\r\n')"
rm -f "$WORK_DIR/jwt-private.der"
[[ -n "$JWT_PRIVATE_KEY" && -n "$JWT_PUBLIC_KEY" ]] || { echo "could not generate JWT key pair" >&2; exit 1; }
TEST_PASSWORD="Avail-$(openssl rand -hex 12 | tr -d '\r\n')"
REDIS_EDGE_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
REDIS_APP_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
RABBITMQ_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"

cat > "$WORK_DIR/avail.env" <<EOF
DB_PASSWORD=$DB_PASSWORD
EMAIL_OTP_SECRET=$EMAIL_OTP_SECRET
JWT_PRIVATE_KEY=$JWT_PRIVATE_KEY
JWT_PUBLIC_KEY=$JWT_PUBLIC_KEY
JWT_ISSUER=busbooking
CORS_ALLOWED_ORIGINS=
REDIS_EDGE_PASSWORD=$REDIS_EDGE_PASSWORD
REDIS_APP_PASSWORD=$REDIS_APP_PASSWORD
RABBITMQ_PASSWORD=$RABBITMQ_PASSWORD
EOF
export DB_PASSWORD EMAIL_OTP_SECRET JWT_PRIVATE_KEY JWT_PUBLIC_KEY REDIS_EDGE_PASSWORD REDIS_APP_PASSWORD RABBITMQ_PASSWORD
export JWT_ISSUER=busbooking
export CORS_ALLOWED_ORIGINS=""
unset DB_LOCK_TIMEOUT_MS DB_STATEMENT_TIMEOUT_MS DB_POOL_TIMEOUT_MS GATEWAY_RATE_LIMIT_ENABLED REDIS_EDGE_TIMEOUT_MS \
    APP_CACHE_ENABLED REDIS_APP_CONNECT_TIMEOUT_MS REDIS_APP_TIMEOUT_MS AUTH_VERIFICATION_ASYNC_OUTBOX
unset COMPOSE_FILE COMPOSE_PROFILES COMPOSE_ENV_FILES COMPOSE_PROJECT_NAME

echo "Project $PROJECT"

if ! run_bounded 120 docker pull -q "$CURL_IMAGE" >/dev/null; then
    echo "Could not pull $CURL_IMAGE within 120 s; the network checks need it." >&2
    exit 1
fi

# 1. Start stack and wait for all healthchecks.
STARTED=true
up_args=(up -d --wait --wait-timeout 300)
if ! $NO_BUILD; then
    up_args=(up -d --build --wait --wait-timeout 300)
fi
if compose "${up_args[@]}"; then
    pass "1 stack starts and all services report healthy"
else
    fail "1 stack startup and health wait"
    exit 1
fi
EDGE_NETWORK="$(project_network edge)"

# 2. Actuator liveness/readiness probes and edge exposure.
probes_ok=true
for path in /actuator/health /actuator/health/liveness /actuator/health/readiness; do
    assert_gateways_up "$path" || probes_ok=false
    assert_backends_up "$path" || probes_ok=false
    edge_status="$(http_status "$GATEWAY_URL$path")"
    if [[ "$edge_status" != 404 ]]; then
        echo "      edge $GATEWAY_URL$path returned $edge_status, expected 404"
        probes_ok=false
    fi
done
for hidden in /actuator /actuator/env /actuator/metrics; do
    result="$(service_actuator backend 8085 "$hidden" 5)"
    code="${result%% *}"
    if [[ "$code" != 401 && "$code" != 403 ]]; then
        echo "      backend $hidden returned $code, expected 401 or 403"
        probes_ok=false
    fi
done
$probes_ok && pass "2 liveness/readiness probes UP without details; hidden from edge" \
    || fail "2 health probe contract"

# 3. Baseline availability under steady reads + fixture setup (verified user + future trip).
TEST_EMAIL="avail-$(openssl rand -hex 6 | tr -d '\r\n')@example.com"
setup_ok=true
status="$(edge_curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H 'Content-Type: application/json' \
    --data "{\"fullName\":\"Availability Test\",\"email\":\"$TEST_EMAIL\",\"password\":\"$TEST_PASSWORD\",\"phone\":\"0912345678\"}" \
    "http://edge-lb:8080/api/auth/register")" || status="000"
[[ "$status" == 201 ]] || { echo "      fixture register: got $status, expected 201"; setup_ok=false; }

otp=""
message_id=""
if $setup_ok; then
    for i in $(seq 1 10); do
        message_id="$(compose exec -T mailpit wget -qO- \
            "http://localhost:8025/api/v1/search?query=to:$TEST_EMAIL" 2>/dev/null \
            | grep -oE '"ID":"[^"]+"' | head -n 1 | cut -d'"' -f4 || true)"
        if [[ -n "$message_id" ]]; then
            otp="$(compose exec -T mailpit wget -qO- "http://localhost:8025/api/v1/message/$message_id" \
                2>/dev/null | grep -oE ': [0-9]{6}[^0-9]' | head -n 1 | tr -cd '0-9' || true)"
            [[ -n "$otp" ]] && break
        fi
        sleep 1
    done
    [[ ${#otp} -eq 6 ]] || { echo "      no OTP found in Mailpit for $TEST_EMAIL"; setup_ok=false; }
fi
if $setup_ok; then
    status="$(edge_curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H 'Content-Type: application/json' \
        --data "{\"email\":\"$TEST_EMAIL\",\"code\":\"$otp\"}" \
        "http://edge-lb:8080/api/auth/verify-email")" || status="000"
    [[ "$status" == 204 ]] || { echo "      fixture verify-email: got $status, expected 204"; setup_ok=false; }
fi
if $setup_ok; then
    login="$(edge_curl -s --max-time 10 -H 'Content-Type: application/json' \
        --data "{\"email\":\"$TEST_EMAIL\",\"password\":\"$TEST_PASSWORD\"}" \
        "http://edge-lb:8080/api/auth/login" || true)"
    ACCESS_TOKEN="$(printf '%s' "$login" | grep -oE '"token":"[^"]+"' | head -n 1 | cut -d'"' -f4 || true)"
    [[ -n "$ACCESS_TOKEN" ]] || { echo "      fixture login: missing access token"; setup_ok=false; }
fi
if $setup_ok; then
    SEEDED_TRIP_ID="$(compose exec -T postgres psql -Atq -v ON_ERROR_STOP=1 -U busbooking_user -d busbooking_dev_fresh <<'SQL' 2>/dev/null | head -n 1 | tr -d '\r' || true
WITH op AS (
    INSERT INTO bus_operators (name, address, phone, email, status)
    VALUES ('Avail Express', '123 Le Loi', '0901234567', 'avail-op@example.com', 'ACTIVE')
    RETURNING id
), loc_a AS (
    INSERT INTO locations (name, province, address)
    VALUES ('Ben xe Avail A', 'Ha Noi', 'Avail Origin')
    RETURNING id
), loc_b AS (
    INSERT INTO locations (name, province, address)
    VALUES ('Ben xe Avail B', 'Hai Phong', 'Avail Dest')
    RETURNING id
), rt AS (
    INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
    SELECT loc_a.id, loc_b.id, 120, 'ACTIVE' FROM loc_a, loc_b
    RETURNING id
), vh AS (
    INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
    SELECT op.id, 'AVAIL01', 'BUS', 4, 'ACTIVE' FROM op
    RETURNING id
)
INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
SELECT rt.id, vh.id, now() + interval '7 days', now() + interval '7 days 2 hours', 150000.00, 4, 'SCHEDULED'
FROM rt, vh
RETURNING id;
SQL
)"
    [[ "$SEEDED_TRIP_ID" =~ ^[0-9]+$ ]] || { echo "      could not seed test trip in postgres"; setup_ok=false; }
fi

steady_ok=true
if $setup_ok; then
    for i in $(seq 1 10); do
        st="$(http_status "$GATEWAY_URL/api/trips/$SEEDED_TRIP_ID")"
        [[ "$st" == 200 ]] || { echo "      steady trip probe $i: got $st"; steady_ok=false; }
        st="$(http_status "$GATEWAY_URL/api/locations")"
        [[ "$st" == 200 ]] || { echo "      steady locations probe $i: got $st"; steady_ok=false; }
    done
    sleep 2
else
    steady_ok=false
fi
$steady_ok && pass "3 baseline steady availability probes (20/20 -> 200) and fixture seeded (tripId=$SEEDED_TRIP_ID)" \
    || fail "3 baseline steady availability and fixture setup"

# 4. Mailpit (SMTP) outage: health, reads AND POST /api/auth/register stay UP (201 via outbox);
#    once Mailpit recovers, the RabbitMQ worker automatically retries and delivers the OTP email.
mail_ok=true
mail_recovered_otp=""
if run_bounded 60 compose stop mailpit >/dev/null 2>&1; then
    for path in /actuator/health /actuator/health/liveness /actuator/health/readiness; do
        assert_actuator_up backend 8085 "$path" || mail_ok=false
    done
    assert_gateways_up /actuator/health || mail_ok=false
    [[ "$(http_status "$GATEWAY_URL/api/trips")" == 200 ]] || { echo "      GET /api/trips failed during mailpit outage"; mail_ok=false; }
    [[ "$(http_status "$GATEWAY_URL/api/locations")" == 200 ]] || { echo "      GET /api/locations failed during mailpit outage"; mail_ok=false; }

    MAIL_DOWN_EMAIL="maildown-$(openssl rand -hex 6 | tr -d '\r\n')@example.com"
    started=$(date +%s)
    reg_resp="$(edge_curl -s -i --max-time 10 -H 'Content-Type: application/json' \
        --data "{\"fullName\":\"Mail Down\",\"email\":\"$MAIL_DOWN_EMAIL\",\"password\":\"$TEST_PASSWORD\",\"phone\":\"0912345678\"}" \
        "http://edge-lb:8080/api/auth/register" | tr -d '\r' || true)"
    elapsed=$(( $(date +%s) - started ))
    reg_status="${reg_resp%%$'\n'*}"
    if [[ "$reg_status" != *" 201"* || $elapsed -gt 2 ]]; then
        echo "      register while mailpit down: status='$reg_status' elapsed=${elapsed}s (expected 201 <=2s) body=$reg_resp"
        mail_ok=false
    fi
    sleep 2
else
    echo "      could not stop mailpit"
    mail_ok=false
fi
if run_bounded 60 compose start mailpit >/dev/null 2>&1 && $mail_ok; then
    for i in $(seq 1 30); do
        msg_id="$(compose exec -T mailpit wget -qO- \
            "http://localhost:8025/api/v1/search?query=to:$MAIL_DOWN_EMAIL" 2>/dev/null \
            | grep -oE '"ID":"[^"]+"' | head -n 1 | cut -d'"' -f4 || true)"
        if [[ -n "$msg_id" ]]; then
            mail_recovered_otp="$(compose exec -T mailpit wget -qO- "http://localhost:8025/api/v1/message/$msg_id" \
                2>/dev/null | grep -oE ': [0-9]{6}[^0-9]' | head -n 1 | tr -cd '0-9' || true)"
            [[ ${#mail_recovered_otp} -eq 6 ]] && break
        fi
        sleep 1
    done
    if [[ ${#mail_recovered_otp} -ne 6 ]]; then
        echo "      worker did not deliver queued OTP after mailpit restarted"
        mail_ok=false
    else
        verify_st="$(edge_curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H 'Content-Type: application/json' \
            --data "{\"email\":\"$MAIL_DOWN_EMAIL\",\"code\":\"$mail_recovered_otp\"}" \
            "http://edge-lb:8080/api/auth/verify-email")" || verify_st="000"
        [[ "$verify_st" == 204 ]] || { echo "      verify delayed OTP: got HTTP $verify_st, expected 204"; mail_ok=false; }
    fi
else
    run_bounded 60 compose start mailpit >/dev/null 2>&1 || true
    mail_ok=false
fi
$mail_ok && pass "4 mailpit outage: register succeeds fast (201 <=2s via outbox); worker delivers OTP when SMTP recovers (verified 204)" \
    || fail "4 mailpit outage async outbox delivery and recovery"

# 5. Redis edge outage & recovery: gateway stays UP, rate limiter fails open, recovers on restart.
redis_ok=true
recent_warnings="$(run_bounded 30 compose logs --no-color --since 15s gateway gateway-2 2>/dev/null | grep -c 'fail-open' || true)"
if [[ "${recent_warnings:-0}" -gt 0 ]]; then
    sleep 11
fi
warnings_before="$(gateway_log_count 'fail-open')" || warnings_before=""
recoveries_before="$(gateway_log_count 'Rate limiter Redis recovered')" || recoveries_before=""
if [[ -z "$warnings_before" || -z "$recoveries_before" ]]; then
    echo "      could not read gateway logs before stopping redis-edge"
    redis_ok=false
elif run_bounded 60 compose stop redis-edge >/dev/null 2>&1; then
    for i in 1 2 3 4 5; do
        started=$(date +%s)
        st="$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$GATEWAY_URL/api/trips" || true)"
        elapsed=$(( $(date +%s) - started ))
        if [[ "$st" != 200 || $elapsed -gt 2 ]]; then
            echo "      redis-edge stopped, request $i: status=$st elapsed=${elapsed}s"
            redis_ok=false
        fi
    done
    for path in /actuator/health /actuator/health/liveness /actuator/health/readiness; do
        assert_gateways_up "$path" || redis_ok=false
    done
    new_warning=false
    for i in 1 2 3 4 5; do
        warnings_now="$(gateway_log_count 'fail-open')" || warnings_now=""
        if [[ -n "$warnings_now" && "$warnings_now" -gt "$warnings_before" ]]; then
            new_warning=true
            break
        fi
        sleep 1
    done
    $new_warning || { echo "      no new fail-open warning logged"; redis_ok=false; }
    if run_bounded 30 compose logs --no-color --tail 80 gateway gateway-2 2>/dev/null | grep -qF "$REDIS_EDGE_PASSWORD"; then
        echo "      REDIS_EDGE_PASSWORD leaked in gateway logs"
        redis_ok=false
    fi
else
    echo "      could not stop redis-edge"
    redis_ok=false
fi

redis_recovered=false
if run_bounded 120 compose start redis-edge >/dev/null 2>&1 \
        && run_bounded 120 compose up -d --wait --wait-timeout 60 redis-edge >/dev/null 2>&1; then
    for i in $(seq 1 60); do
        curl -s -o /dev/null --max-time 3 "$GATEWAY_URL/api/trips" || true
        recoveries_now="$(gateway_log_count 'Rate limiter Redis recovered')" || recoveries_now=""
        if [[ -n "$recoveries_now" && "$recoveries_now" -gt "$recoveries_before" ]]; then
            codes="$(catalog_burst "$WORK_DIR/burst_redis" 100)"
            if [[ "$(printf '%s\n' "$codes" | grep -c '^429$' || true)" -ge 1 ]]; then
                redis_recovered=true
                break
            fi
        fi
        sleep 1
    done
fi
sleep 2
$redis_ok && $redis_recovered \
    && pass "5 redis-edge outage: fail-open 200 <=2s, gateway probes UP; recovered -> rate limit active again" \
    || fail "5 redis-edge fail-open and recovery"

# Prints "<status line>|<Retry-After>|<Cache-Control>|<seconds>" and, on the next lines, the body of one
# request sent with the given curl arguments.
timed_response() {
    local started resp elapsed
    started=$(date +%s)
    resp="$(curl -s -i --max-time 5 "$@" | tr -d '\r' || true)"
    elapsed=$(( $(date +%s) - started ))
    printf '%s|%s|%s|%s\n' "${resp%%$'\n'*}" \
        "$(printf '%s\n' "$resp" | grep -i '^retry-after:' | head -n 1 | cut -d' ' -f2 || true)" \
        "$(printf '%s\n' "$resp" | grep -i '^cache-control:' | head -n 1 | cut -d' ' -f2 || true)" \
        "$elapsed"
    printf '%s\n' "$resp" | sed '1,/^$/d'
}

# True when $1 (output of timed_response for the path $2) is the gateway's fast 503 for a pool that is
# down: UPSTREAM_UNAVAILABLE, Retry-After: 1, no-store, within 4 s, and no internal detail in the body.
assert_pool_down_response() {
    local out=$1 path=$2 head body lower leak ok=true
    head="${out%%$'\n'*}"
    body="${out#*$'\n'}"
    local status_line retry_after cache_ctrl elapsed
    IFS='|' read -r status_line retry_after cache_ctrl elapsed <<< "$head"
    if [[ "$status_line" != *" 503"* || "$retry_after" != "1" || "$cache_ctrl" != "no-store" || $elapsed -gt 4 ]]; then
        echo "      $path with its pool down: status='$status_line' retry='$retry_after' cache='$cache_ctrl' elapsed=${elapsed}s"
        ok=false
    fi
    if [[ "$body" != *'"error":"UPSTREAM_UNAVAILABLE"'* \
            || "$body" != *'"message":"Service is temporarily unavailable"'* \
            || "$body" != *"\"path\":\"$path\""* ]]; then
        echo "      unexpected 503 body for $path: $body"
        ok=false
    fi
    lower="$(printf '%s' "$body" | tr '[:upper:]' '[:lower:]')"
    for leak in backend 8085 connectexception localhost 127.0.0.1; do
        if [[ "$lower" == *"$leak"* ]]; then
            echo "      503 body leaked internal detail '$leak': $body"
            ok=false
        fi
    done
    $ok
}

# 6a. Single-replica outage in each pool: with 2 replicas, stopping 1 replica causes 0 failed reads.
#     Catalog reads exercise the read pool, GET /api/auth/me the default pool.
single_failover_ok=true
for pool_service in backend-read backend; do
    # Not mapfile: macOS ships bash 3.2, which does not have it.
    backend_ids=()
    while IFS= read -r backend_id; do
        [[ -n "$backend_id" ]] && backend_ids+=("$backend_id")
    done < <(compose ps -q "$pool_service" | tr -d '\r')
    if [[ "${#backend_ids[@]}" -lt 2 ]]; then
        echo "      expected at least 2 $pool_service replicas, found ${#backend_ids[@]}"
        single_failover_ok=false
        continue
    fi
    if run_bounded 40 docker stop -t 10 "${backend_ids[0]}" >/dev/null 2>&1; then
        for i in $(seq 1 10); do
            if [[ "$pool_service" == backend-read ]]; then
                st="$(http_status "$GATEWAY_URL/api/trips")"
            else
                st="$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")"
            fi
            if [[ "$st" != 200 ]]; then
                echo "      1/2 $pool_service stopped, request $i: got HTTP $st, expected 200"
                single_failover_ok=false
                break
            fi
        done
    else
        echo "      could not stop $pool_service replica ${backend_ids[0]}"
        single_failover_ok=false
    fi
    if ! (run_bounded 60 docker start "${backend_ids[0]}" >/dev/null 2>&1 \
            && run_bounded 120 compose up -d --wait --wait-timeout 90 "$pool_service" >/dev/null 2>&1); then
        echo "      stopped $pool_service replica did not recover"
        single_failover_ok=false
    fi
    # Let the gateways' refresh tick pick up the recovered replica again.
    sleep 3
done
$single_failover_ok \
    && pass "6a single replica outage in each pool: 10/10 GET -> 200 via failover to the healthy replica" \
    || fail "6a single backend replica failover"

# 6b. Read pool down: catalog reads fail fast with 503 UPSTREAM_UNAVAILABLE + Retry-After: 1 and no
#     leak, while the default pool keeps serving (GET /api/auth/me -> 200) and both gateways stay UP.
read_down_ok=true
read_recovered=false
if run_bounded 60 compose stop backend-read >/dev/null 2>&1; then
    assert_pool_down_response "$(timed_response "$GATEWAY_URL/api/trips")" /api/trips || read_down_ok=false
    for i in 1 2 3 4 5; do
        st="$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")"
        [[ "$st" == 200 ]] || { echo "      read pool down, GET /api/auth/me $i: got $st, expected 200"; read_down_ok=false; }
    done
    assert_gateways_up /actuator/health/liveness || read_down_ok=false
    assert_gateways_up /actuator/health/readiness || read_down_ok=false
else
    echo "      could not stop backend-read"
    read_down_ok=false
fi
if run_bounded 120 compose start backend-read >/dev/null 2>&1 \
        && wait_for_backend_readiness 120 backend-read \
        && sleep 3 \
        && [[ "$(count_ok_reads 4)" == 4 ]]; then
    read_recovered=true
else
    echo "      backend-read did not recover within 120 s"
fi
$read_down_ok && $read_recovered \
    && pass "6b read pool down: catalog 503 UPSTREAM_UNAVAILABLE + Retry-After: 1 <=4s, no leak; default pool still 200; recovered -> 200" \
    || fail "6b read pool outage, isolation and recovery"

# 6c. Default pool down: its routes fail fast with the same 503, while the read pool keeps serving the
#     catalog (10/10 -> 200).
core_down_ok=true
core_recovered=false
if run_bounded 60 compose stop backend >/dev/null 2>&1; then
    assert_pool_down_response \
        "$(timed_response -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")" /api/auth/me \
        || core_down_ok=false
    reads_ok="$(count_ok_reads 10)"
    [[ "$reads_ok" == 10 ]] || { echo "      default pool down: only $reads_ok/10 catalog reads -> 200"; core_down_ok=false; }
    assert_gateways_up /actuator/health/readiness || core_down_ok=false
else
    echo "      could not stop backend"
    core_down_ok=false
fi
if run_bounded 120 compose start backend >/dev/null 2>&1 \
        && wait_for_backend_readiness 120 backend \
        && sleep 3 \
        && [[ "$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")" == 200 ]]; then
    core_recovered=true
else
    echo "      backend did not recover within 120 s"
fi
$core_down_ok && $core_recovered \
    && pass "6c default pool down: its routes 503 UPSTREAM_UNAVAILABLE <=4s; catalog 10/10 -> 200 from the read pool; recovered -> 200" \
    || fail "6c default pool outage, isolation and recovery"

# 7. PostgreSQL outage & recovery: liveness stays UP, readiness becomes 503 DOWN, uncached DB fails fast, warm cache stays UP, auto-recovers.
pg_down_ok=true
pg_recovered=false
# Warm the trip-list cache just before stopping PostgreSQL so we verify both warm read survival and uncached DB fast-fail.
[[ "$(http_status "$GATEWAY_URL/api/trips")" == 200 ]] || pg_down_ok=false
if run_bounded 60 compose stop postgres >/dev/null 2>&1; then
    assert_actuator_up backend 8085 /actuator/health/liveness || pg_down_ok=false

    readiness_res="$(service_actuator backend 8085 /actuator/health/readiness 10)"
    readiness_code="${readiness_res%% *}"
    readiness_body="${readiness_res#* }"
    if [[ "$readiness_code" != 503 || "$readiness_body" != *'"status":"DOWN"'* ]]; then
        echo "      backend readiness while postgres down: HTTP $readiness_code body=$readiness_body"
        pg_down_ok=false
    fi
    if [[ "$readiness_body" == *'"components"'* || "$readiness_body" == *'"details"'* ]]; then
        echo "      readiness leaked details while DOWN: $readiness_body"
        pg_down_ok=false
    fi

    warm_status="$(http_status "$GATEWAY_URL/api/trips")"
    if [[ "$warm_status" != 200 ]]; then
        echo "      cached GET /api/trips while postgres down: status=$warm_status (expected 200)"
        pg_down_ok=false
    fi

    # The backend's own fast failure (Hikari connection-timeout, 1 s by default) must reach the client:
    # the catalog-read gateway timeout is sized above the backend's worst case, so never a gateway 504.
    started=$(date +%s)
    api_resp="$(curl -s -i --max-time 10 "$GATEWAY_URL/api/trips/999999" | tr -d '\r' || true)"
    elapsed=$(( $(date +%s) - started ))
    api_status="$(printf '%s\n' "$api_resp" | head -n 1)"
    api_retry="$(printf '%s\n' "$api_resp" | grep -i '^retry-after:' | head -n 1 | cut -d' ' -f2 || true)"
    if [[ "$api_status" != *" 503"* || "$api_resp" != *'"error":"SERVICE_BUSY"'* || "$api_retry" != "1" \
            || $elapsed -gt 4 ]]; then
        echo "      uncached GET /api/trips/999999 while postgres down: status='$api_status' retry='$api_retry' elapsed=${elapsed}s (expected 503 SERVICE_BUSY <=4s)"
        pg_down_ok=false
    fi
else
    echo "      could not stop postgres"
    pg_down_ok=false
fi

if run_bounded 120 compose start postgres >/dev/null 2>&1 \
        && run_bounded 120 compose up -d --wait --wait-timeout 60 postgres >/dev/null 2>&1 \
        && wait_for_backend_readiness 30 \
        && wait_for_backend_readiness 30 backend-read \
        && [[ "$(http_status "$GATEWAY_URL/api/trips")" == 200 ]]; then
    pg_recovered=true
else
    echo "      backend readiness / API did not auto-recover after postgres start"
fi
$pg_down_ok && $pg_recovered \
    && pass "7 postgres outage: liveness UP, readiness 503 DOWN, fast-fail 503 SERVICE_BUSY <=4s; auto-recovered -> 200" \
    || fail "7 postgres outage liveness/readiness separation and recovery"

# 8. Database row-lock contention: fail-fast 503 SERVICE_BUSY + Retry-After: 1, safe idempotent retry.
lock_ok=true
if $setup_ok; then
    compose exec -T postgres psql -v ON_ERROR_STOP=1 -U busbooking_user -d busbooking_dev_fresh >/dev/null 2>&1 <<SQL &
BEGIN;
SELECT pg_sleep(6) FROM (SELECT id FROM trips WHERE id = $SEEDED_TRIP_ID FOR UPDATE) AS locked_trip;
ROLLBACK;
SQL
    lock_pid=$!

    lock_held=false
    for i in $(seq 1 25); do
        locked_cnt="$(compose exec -T postgres psql -At -U busbooking_user -d busbooking_dev_fresh \
            -c "SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON l.pid = a.pid WHERE l.relation = 'trips'::regclass AND l.mode = 'RowShareLock' AND l.granted AND a.query LIKE '%FOR UPDATE%';" \
            2>/dev/null | tr -d '\r' || echo 0)"
        if [[ "${locked_cnt:-0}" -ge 1 ]]; then
            lock_held=true
            break
        fi
        sleep 0.2
    done

    if ! $lock_held; then
        echo "      could not confirm row lock on trip $SEEDED_TRIP_ID"
        lock_ok=false
    else
        started=$(date +%s)
        book_resp="$(curl -s -i --max-time 10 \
            -H 'Content-Type: application/json' \
            -H "Authorization: Bearer $ACCESS_TOKEN" \
            -H 'Idempotency-Key: avail-lock-test-1' \
            --data "{\"tripId\":$SEEDED_TRIP_ID,\"passengerName\":\"Avail Tester\",\"passengerPhone\":\"0901234567\",\"quantity\":1}" \
            "$GATEWAY_URL/api/bookings" | tr -d '\r' || true)"
        elapsed=$(( $(date +%s) - started ))
        book_status="${book_resp%%$'\n'*}"
        book_retry="$(printf '%s\n' "$book_resp" | grep -i '^retry-after:' | head -n 1 | cut -d' ' -f2 || true)"
        if [[ "$book_status" != *" 503"* || "$book_retry" != "1" || $elapsed -gt 4 ]]; then
            echo "      locked booking: status='$book_status' retry='$book_retry' elapsed=${elapsed}s"
            lock_ok=false
        fi
        if [[ "$book_resp" != *'"error":"SERVICE_BUSY"'* || "$book_resp" != *'"message":"Service is busy; retry shortly"'* ]]; then
            echo "      locked booking body unexpected: $book_resp"
            lock_ok=false
        fi
    fi

    wait "$lock_pid" 2>/dev/null || true

    seats_after_fail="$(compose exec -T postgres psql -At -U busbooking_user -d busbooking_dev_fresh \
        -c "SELECT available_seats FROM trips WHERE id = $SEEDED_TRIP_ID;" 2>/dev/null | tr -d '\r' || echo -1)"
    [[ "$seats_after_fail" == "4" ]] || { echo "      seats changed after 503: $seats_after_fail"; lock_ok=false; }

    retry_status="$(http_status \
        -H 'Content-Type: application/json' \
        -H "Authorization: Bearer $ACCESS_TOKEN" \
        -H 'Idempotency-Key: avail-lock-test-1' \
        --data "{\"tripId\":$SEEDED_TRIP_ID,\"passengerName\":\"Avail Tester\",\"passengerPhone\":\"0901234567\",\"quantity\":1}" \
        "$GATEWAY_URL/api/bookings")"
    seats_after_retry="$(compose exec -T postgres psql -At -U busbooking_user -d busbooking_dev_fresh \
        -c "SELECT available_seats FROM trips WHERE id = $SEEDED_TRIP_ID;" 2>/dev/null | tr -d '\r' || echo -1)"
    if [[ "$retry_status" != 201 || "$seats_after_retry" != "3" ]]; then
        echo "      idempotent retry after lock release: status=$retry_status seats=$seats_after_retry"
        lock_ok=false
    fi
else
    lock_ok=false
fi
$lock_ok && pass "8 DB lock contention: fast 503 SERVICE_BUSY + Retry-After: 1; same Idempotency-Key succeeds (201) once released" \
    || fail "8 DB row-lock contention and idempotent retry"

# 9. One gateway down at a time: edge-lb keeps serving through the other one with 0 failed requests,
#    and a restarted gateway returns to rotation. Stopping gateway-2 second proves that the restarted
#    first gateway really serves again.
gw_failover_ok=true
for pair in "gateway gateway-1" "gateway-2 gateway-2"; do
    gw_service="${pair%% *}"
    lb_server="${pair##* }"
    ups_before="$(service_log_count edge-lb "Server http/$lb_server is UP")" || ups_before=""
    if [[ -z "$ups_before" ]]; then
        echo "      could not read the edge-lb log"
        gw_failover_ok=false
        continue
    fi
    if run_bounded 60 compose stop "$gw_service" >/dev/null 2>&1; then
        reads_ok="$(count_ok_reads 15)"
        [[ "$reads_ok" == 15 ]] || { echo "      $gw_service stopped: only $reads_ok/15 requests -> 200"; gw_failover_ok=false; }
        st="$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")"
        [[ "$st" == 200 ]] || { echo "      $gw_service stopped: GET /api/auth/me got $st"; gw_failover_ok=false; }
    else
        echo "      could not stop $gw_service"
        gw_failover_ok=false
    fi
    restart_started=$(date +%s)
    if run_bounded 120 compose start "$gw_service" >/dev/null 2>&1 \
            && wait_for_lb_server_up "$lb_server" "$ups_before" \
            && assert_actuator_up "$gw_service" 8081 /actuator/health/readiness; then
        echo "      $gw_service back in rotation $(( $(date +%s) - restart_started ))s after start"
    else
        echo "      $gw_service did not return to rotation"
        gw_failover_ok=false
    fi
done
$gw_failover_ok && pass "9 one gateway down at a time: 15/15 + authenticated request -> 200 via the other; restarted gateway back in rotation" \
    || fail "9 gateway failover behind edge-lb and recovery"

# 9b. Both gateways down: edge-lb has nowhere to send the connection and closes it; when the gateways
#     are back the API answers again without restarting edge-lb.
all_gw_ok=true
if run_bounded 90 compose stop gateway gateway-2 >/dev/null 2>&1; then
    sleep 3
    st="$(http_status "$GATEWAY_URL/api/locations")"
    [[ "$st" == 000 ]] || { echo "      both gateways stopped: got HTTP $st, expected no response"; all_gw_ok=false; }
else
    echo "      could not stop the gateways"
    all_gw_ok=false
fi
if ! (run_bounded 120 compose start gateway gateway-2 >/dev/null 2>&1 && wait_for_gateway_up 90); then
    echo "      API did not answer again after the gateways restarted"
    all_gw_ok=false
fi
$all_gw_ok && pass "9b both gateways down: connection refused by edge-lb; gateways back -> 200 without touching edge-lb" \
    || fail "9b total gateway outage and recovery"

# 10. Redis app cache outage & recovery: reads + /api/auth/me stay 200 fail-open, readiness UP, recovers.
app_redis_ok=true
app_redis_recovered=false
if $setup_ok; then
    # Populate trip, location and principal caches, then confirm keys exist in redis-app.
    [[ "$(http_status "$GATEWAY_URL/api/trips")" == 200 ]] || app_redis_ok=false
    [[ "$(http_status "$GATEWAY_URL/api/trips/$SEEDED_TRIP_ID")" == 200 ]] || app_redis_ok=false
    [[ "$(http_status "$GATEWAY_URL/api/locations")" == 200 ]] || app_redis_ok=false
    [[ "$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")" == 200 ]] || app_redis_ok=false
    app_keys="$(compose exec -T redis-app redis-cli --scan --pattern 'app:*' 2>/dev/null | head -n 5 || true)"
    if [[ -z "$app_keys" ]]; then
        echo "      expected cached app:* keys in redis-app before outage test"
        app_redis_ok=false
    fi

    app_warn_before="$(service_log_count "backend backend-read" 'App cache unavailable')" || app_warn_before=""
    app_rec_before="$(service_log_count "backend backend-read" 'App cache Redis recovered')" || app_rec_before=""
    if [[ -z "$app_warn_before" || -z "$app_rec_before" ]]; then
        echo "      could not read backend logs before stopping redis-app"
        app_redis_ok=false
    elif run_bounded 60 compose stop redis-app >/dev/null 2>&1; then
        for path in /actuator/health /actuator/health/liveness /actuator/health/readiness; do
            assert_backends_up "$path" || app_redis_ok=false
        done
        for pass in 1 2; do
            for req_url in "$GATEWAY_URL/api/trips" "$GATEWAY_URL/api/trips/$SEEDED_TRIP_ID" "$GATEWAY_URL/api/locations"; do
                started=$(date +%s)
                st="$(http_status "$req_url")"
                elapsed=$(( $(date +%s) - started ))
                if [[ "$st" != 200 || $elapsed -gt 2 ]]; then
                    echo "      redis-app down GET $req_url (pass $pass): status=$st elapsed=${elapsed}s"
                    app_redis_ok=false
                fi
            done
        done
        me_st="$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/auth/me")"
        [[ "$me_st" == 200 ]] || { echo "      redis-app down GET /api/auth/me: status=$me_st"; app_redis_ok=false; }

        new_app_warn=false
        for i in 1 2 3 4 5; do
            app_warn_now="$(service_log_count "backend backend-read" 'App cache unavailable')" || app_warn_now=""
            if [[ -n "$app_warn_now" && "$app_warn_now" -gt "$app_warn_before" ]]; then
                new_app_warn=true
                break
            fi
            sleep 1
        done
        $new_app_warn || { echo "      no fail-open warning logged by backend for redis-app outage"; app_redis_ok=false; }
        if run_bounded 30 compose logs --no-color --tail 80 backend backend-read 2>/dev/null | grep -qF "$REDIS_APP_PASSWORD"; then
            echo "      REDIS_APP_PASSWORD leaked in backend logs"
            app_redis_ok=false
        fi
    else
        echo "      could not stop redis-app"
        app_redis_ok=false
    fi

    if run_bounded 120 compose start redis-app >/dev/null 2>&1 \
            && run_bounded 120 compose up -d --wait --wait-timeout 60 redis-app >/dev/null 2>&1; then
        # Wait past the 10s circuit-open window so the next request probes and closes the breaker.
        sleep 11
        for i in $(seq 1 15); do
            [[ "$(http_status "$GATEWAY_URL/api/trips/$SEEDED_TRIP_ID")" == 200 ]] || true
            [[ "$(http_status "$GATEWAY_URL/api/locations")" == 200 ]] || true
            app_rec_now="$(service_log_count "backend backend-read" 'App cache Redis recovered')" || app_rec_now=""
            if [[ -n "$app_rec_now" && "$app_rec_now" -gt "$app_rec_before" ]]; then
                app_redis_recovered=true
                break
            fi
            sleep 1
        done
    fi
else
    app_redis_ok=false
fi
$app_redis_ok && $app_redis_recovered \
    && pass "10 redis-app outage: fail-open 200 <=2s, readiness UP; recovered -> cache active again" \
    || fail "10 redis-app cache fail-open and recovery"

COMPLETED=true
if [[ $FAILURES -eq 0 ]]; then
    echo "All availability checks passed"
else
    echo "$FAILURES availability check(s) failed"
fi
