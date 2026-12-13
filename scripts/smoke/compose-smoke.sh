#!/usr/bin/env bash
# Smoke test of the Compose stack (compose.yaml only, never compose.dev.yaml).
#
# Builds and starts the stack in its own Compose project with throwaway secrets, runs the checks
# below and always tears the project down again (containers, networks and volumes), also on failure.
# Each check prints PASS or FAIL; the script exits non-zero if any check fails.
#
#   COMPOSE_PROJECT  Compose project name (default busbooking-smoke). The project is removed with
#                    "down -v" at the end, so the script refuses to start if a project with this
#                    name already has containers, networks or volumes, unless --force is given.
#
# Usage: scripts/smoke/compose-smoke.sh [--force]
# Needs bash, openssl, curl, Python 3 and docker compose v2. Port 8080 on the host must be free.
set -euo pipefail

PROJECT="${COMPOSE_PROJECT:-busbooking-smoke}"
FORCE=false
if [[ "${1:-}" == --force ]]; then
    FORCE=true
elif [[ $# -gt 0 ]]; then
    echo "usage: $0 [--force]" >&2
    exit 2
fi

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE_YAML="$REPO_DIR/compose.yaml"
GATEWAY_URL="http://localhost:8080"
CURL_IMAGE="curlimages/curl:8.17.0"
APP_SUBNET="172.28.10.0/24"
# The two gateways' fixed addresses on the app network, and the only regex the backend may trust.
GATEWAY_APP_ADDRESSES="172.28.10.10 172.28.10.11"
EXPECTED_TRUSTED_PROXY_REGEX='172\.28\.10\.1[01]'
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
SMOKE_PASSWORD=""
ACCESS_TOKEN=""

compose() {
    docker compose -p "$PROJECT" -f "$COMPOSE_YAML" --env-file "$WORK_DIR/smoke.env" "$@"
}

# Replaces the secrets in use in diagnostic output, in case a log line ever contains one.
redact() {
    local line secret
    while IFS= read -r line || [[ -n "$line" ]]; do
        # JWT_PUBLIC_KEY is not secret; the access token and the test account's password are.
        for secret in "$DB_PASSWORD" "$EMAIL_OTP_SECRET" "$JWT_PRIVATE_KEY" "$ACCESS_TOKEN" "$SMOKE_PASSWORD" \
                "$REDIS_EDGE_PASSWORD" "$REDIS_APP_PASSWORD" "$RABBITMQ_PASSWORD"; do
            [[ -n "$secret" ]] && line="${line//"$secret"/<redacted>}"
        done
        printf '%s\n' "$line"
    done
}

# Runs a command with a time limit in seconds, without GNU timeout (absent on macOS). The watcher
# polls once a second and ends with the command, so it never outlives it by more than a second.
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
    # Any exit before the end (including a shell error) is a failure.
    if [[ $status -eq 0 && ( $FAILURES -ne 0 || $COMPLETED == false ) ]]; then
        status=1
    fi
    exit "$status"
}
# Installed before anything is created, so an early failure cannot leave the temp dir behind.
trap cleanup EXIT
trap 'exit 130' INT TERM

pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1${2:+ ($2)}"; FAILURES=$((FAILURES + 1)); }

# Prints the HTTP status of a request (000 when no response).
http_status() {
    curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$@" || true
}

# Network ID of this project with the given Compose network key (for example "edge").
project_network() {
    docker network ls -q \
        --filter "label=com.docker.compose.project=$PROJECT" \
        --filter "label=com.docker.compose.network=$1" | head -n 1
}

# Address of a service's container on one of this project's networks.
service_address() {
    local network_name container_id
    network_name="$(docker network inspect -f '{{.Name}}' "$(project_network "$2")")"
    container_id="$(compose ps -q "$1" | tr -d '\r' | head -n 1)"
    docker inspect -f "{{(index .NetworkSettings.Networks \"$network_name\").IPAddress}}" "$container_id"
}

# Runs curl in a throwaway container attached to the Docker network $1. The image is pulled once up
# front; --pull never keeps a probe from pulling (or hanging) on its own.
network_curl() {
    local network=$1
    shift
    if [[ -z "$network" ]]; then
        echo "      a network of project $PROJECT was not found" >&2
        return 125
    fi
    docker run --rm --pull never --network "$network" "$CURL_IMAGE" "$@"
}

# curl from this project's edge network: the position of a client outside the stack.
edge_curl() {
    network_curl "${EDGE_NETWORK:-}" "$@"
}

# docker run itself failed (125: docker error, 126/127: command could not run), as opposed to curl.
docker_run_failed() {
    [[ $1 -eq 125 || $1 -eq 126 || $1 -eq 127 ]]
}

# Classifies one curl connection attempt from its exit code ($1) and %{time_connect} ($2):
#   connected     a TCP connection was established (time_connect > 0), whatever happened next. This
#                 includes exit 28: a telnet:// probe to a server that waits for data (Redis) runs
#                 into --max-time after a successful connect.
#   unreachable   no connection: 6 (name not resolved), 7 (refused or no route) or 28 (connect
#                 timed out), each with time_connect 0.
#   probe-failed  anything else, including docker or "compose exec" failing to run curl at all.
classify_connect() {
    local code=$1 connect_time=$2
    if [[ -n "$connect_time" && "$connect_time" != 0 && "$connect_time" != 0.000000 ]]; then
        echo connected
    elif [[ -n "$connect_time" && ( $code -eq 6 || $code -eq 7 || $code -eq 28 ) ]]; then
        echo unreachable
    else
        echo "probe-failed (exit $code, time_connect '${connect_time}')"
    fi
}

# Classifies a TCP connection attempt to the URL $2 (http:// or telnet://) from the Docker network $1.
network_probe() {
    local connect_time code=0
    connect_time="$(network_curl "$1" -s -o /dev/null -w '%{time_connect}' --connect-timeout 3 --max-time 5 "$2" \
        </dev/null)" || code=$?
    classify_connect "$code" "$connect_time"
}

# The same from the edge network.
edge_probe() {
    network_probe "${EDGE_NETWORK:-}" "$1"
}

# True when no TCP connection to the URL could be made from the edge network. Any other outcome,
# including a failure of the probe container itself, is a failure.
edge_cannot_connect() {
    local result
    result="$(edge_probe "$1")"
    [[ "$result" == unreachable ]] && return 0
    echo "      $1 from the edge network: $result"
    return 1
}

ip_to_int() {
    local a b c d
    IFS=. read -r a b c d <<< "$1"
    echo $(( (a << 24) + (b << 16) + (c << 8) + d ))
}

# True when the IPv4 CIDRs $1 and $2 overlap.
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

LOGIN_BODY='{"email":"smoke-nobody@example.com","password":"Wrong-password-1"}'

# ---- Pre-flight: never take over or clash with something this run did not create. ----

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

# ---- Throwaway configuration. ----

WORK_DIR="$(mktemp -d)"
if command -v cygpath >/dev/null 2>&1; then
    WORK_DIR="$(cygpath -m "$WORK_DIR")"
fi
umask 077
DB_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
EMAIL_OTP_SECRET="$(openssl rand -base64 32 | tr -d '\r\n')"
# One RSA pair: the private key (backend only) and its public half (gateway only). PKCS#8 DER on every
# OpenSSL: genpkey -outform DER writes PKCS#1 on OpenSSL 3.x, so convert explicitly.
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null \
    | openssl pkcs8 -topk8 -nocrypt -outform DER -out "$WORK_DIR/jwt-private.der"
JWT_PRIVATE_KEY="$(base64 < "$WORK_DIR/jwt-private.der" | tr -d '\r\n')"
JWT_PUBLIC_KEY="$(openssl pkey -inform DER -in "$WORK_DIR/jwt-private.der" -pubout -outform DER \
    | base64 | tr -d '\r\n')"
rm -f "$WORK_DIR/jwt-private.der"
[[ -n "$JWT_PRIVATE_KEY" && -n "$JWT_PUBLIC_KEY" ]] || { echo "could not generate the JWT key pair" >&2; exit 1; }
SMOKE_PASSWORD="Smoke-$(openssl rand -hex 12 | tr -d '\r\n')"
REDIS_EDGE_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
REDIS_APP_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
RABBITMQ_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
cat > "$WORK_DIR/smoke.env" <<EOF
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
# Compose gives exported shell variables priority over --env-file: export the generated values and
# drop anything else from the caller's environment that compose.yaml or Compose itself would read.
export DB_PASSWORD EMAIL_OTP_SECRET JWT_PRIVATE_KEY JWT_PUBLIC_KEY REDIS_EDGE_PASSWORD REDIS_APP_PASSWORD RABBITMQ_PASSWORD
export JWT_ISSUER=busbooking
export CORS_ALLOWED_ORIGINS=""
unset DB_LOCK_TIMEOUT_MS DB_STATEMENT_TIMEOUT_MS DB_POOL_TIMEOUT_MS GATEWAY_RATE_LIMIT_ENABLED REDIS_EDGE_TIMEOUT_MS \
    APP_CACHE_ENABLED REDIS_APP_CONNECT_TIMEOUT_MS REDIS_APP_TIMEOUT_MS AUTH_VERIFICATION_ASYNC_OUTBOX
unset COMPOSE_FILE COMPOSE_PROFILES COMPOSE_ENV_FILES COMPOSE_PROJECT_NAME

echo "Project $PROJECT"

# The probe image is pulled once, with a bounded wait, so a registry problem fails clearly here.
if ! run_bounded 120 docker pull -q "$CURL_IMAGE" >/dev/null; then
    echo "Could not pull $CURL_IMAGE within 120 s; the network checks need it." >&2
    exit 1
fi

# 1. The stack builds, starts and becomes healthy.
STARTED=true
if compose up -d --build --wait --wait-timeout 300; then
    pass "1 up -d --build --wait"
else
    fail "1 up -d --build --wait"
    exit 1
fi
EDGE_NETWORK="$(project_network edge)"
GW_NETWORK="$(project_network gw)"

# 2. The public API answers through the load balancer and a gateway.
status="$(http_status "$GATEWAY_URL/api/trips")"
[[ "$status" == 200 ]] && pass "2 GET /api/trips via gateway -> 200" || fail "2 GET /api/trips via gateway" "got $status"

# 3. The only published port of the whole project is edge-lb's 8080 (the gateways and redis-edge
#    publish none). Checked on the project's own containers, so
#    something else listening on 8086/5435/8026 on this machine cannot cause a false result.
containers=()
while IFS= read -r container; do
    [[ -n "$container" ]] && containers+=("$container")
done < <(compose ps -q)
published=()
for container in ${containers[@]+"${containers[@]}"}; do
    service="$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$container")"
    while IFS= read -r mapping; do
        [[ -n "$mapping" ]] && published+=("$service ${mapping%% -> *}")
    done < <(docker port "$container")
done
unexpected="$(printf '%s\n' "${published[@]+"${published[@]}"}" | grep -v '^edge-lb 8080/tcp$' | grep -v '^$' || true)"
for port in 8086 5435 8026; do
    # time_connect stays 0 unless some process accepted the TCP connection.
    connect_time="$(curl -s -o /dev/null -w '%{time_connect}' --connect-timeout 2 --max-time 3 \
        "http://127.0.0.1:$port/" || true)"
    if [[ -n "$connect_time" && "$connect_time" != 0.000000 && "$connect_time" != 0 ]]; then
        echo "      note: something listens on localhost:$port, but it is not a port of project $PROJECT"
    fi
done
# edge-lb, 2 gateways, 2 + 2 backend replicas, worker, postgres, redis-edge, redis-app, rabbitmq, mailpit.
if [[ ${#containers[@]} -ge 13 && ${#published[@]} -gt 0 && -z "$unexpected" ]]; then
    pass "3 only edge-lb publishes a port (8080); host cannot reach 8086/5435/8026"
else
    fail "3 published ports" "containers=${#containers[@]} published=[${published[*]+"${published[*]}"}]"
fi

# 4. Actuator is not exposed on the edge port.
status="$(http_status "$GATEWAY_URL/actuator/health")"
[[ "$status" == 404 ]] && pass "4 GET /actuator/health via gateway -> 404" || fail "4 /actuator/health via gateway" "got $status"

# 5. From the edge network, the gateways, both backend pools and PostgreSQL are unreachable: by their
#    real addresses on the internal networks (L3 isolation) and by name (not resolvable outside their
#    networks). Only edge-lb answers there.
backend_ip="$(service_address backend app)"
backend_read_ip="$(service_address backend-read app)"
postgres_ip="$(service_address postgres data)"
gateway_gw_ip="$(service_address gateway gw)"
edge_ok=true
if [[ -z "$backend_ip" || -z "$backend_read_ip" || -z "$postgres_ip" || -z "$gateway_gw_ip" ]]; then
    echo "      could not read addresses (backend=$backend_ip backend-read=$backend_read_ip" \
        "postgres=$postgres_ip gateway=$gateway_gw_ip)"
    edge_ok=false
fi
# Positive control: the same probe from the same network does reach edge-lb, so "unreachable"
# below is a property of the targets, not of a probe that cannot connect anywhere.
control="$(edge_probe "http://edge-lb:8080/api/trips")"
[[ "$control" == connected ]] || { echo "      control probe edge -> edge-lb:8080: $control"; edge_ok=false; }
for target in "http://$backend_ip:8085/actuator/health" "http://$backend_read_ip:8085/actuator/health" \
        "http://$postgres_ip:5432/" "http://$gateway_gw_ip:8080/api/trips" "http://$gateway_gw_ip:8081/actuator/health" \
        "http://backend:8085/actuator/health" "http://backend-read:8085/actuator/health" "http://postgres:5432/" \
        "http://gateway:8080/api/trips" "http://gateway-2:8080/api/trips"; do
    edge_cannot_connect "$target" || edge_ok=false
done
$edge_ok && pass "5 edge network reaches only edge-lb: not the gateways ($gateway_gw_ip), backend pools ($backend_ip, $backend_read_ip) or postgres ($postgres_ip)" \
    || fail "5 edge network cannot reach the gateways, backend pools or postgres"

# Verify booking ownership and role changes before the login-quota checks (10, 11).
# The script uses the gateway container's loopback, leaving the host login quota intact.
if python3 "$REPO_DIR/scripts/smoke/gateway-authorization-smoke.py" \
    docker compose -p "$PROJECT" -f "$COMPOSE_YAML" --env-file "$WORK_DIR/smoke.env"; then
    pass "gateway booking and role authorization"
else
    fail "gateway booking and role authorization"
fi

# 6-9. Authenticated journey through the gateway. It runs before the login-quota checks (10, 11),
#      which use up the host's login quota for 60 s; the login itself is sent from a container on the
#      edge network, so it does not count against the host's quota either.
#      Rate limits apply twice to these auth calls: at the gateway (Redis, shared by both gateways,
#      keyed on the client address edge-lb passes on in its PROXY header: for every client on the host
#      this is the same Docker bridge/proxy address, for a container on the edge network its own address) and at the backend (in memory, keyed on the X-Forwarded-For the
#      gateway writes, i.e. the same address). Both allow per minute and per client address 5
#      registrations, 20 verifications and 10 logins; this journey uses 1 of each.
SMOKE_EMAIL="smoke-$(openssl rand -hex 6)@example.com"
journey_ok=true
status="$(http_status -H 'Content-Type: application/json' --data \
    "{\"fullName\":\"Smoke Test\",\"email\":\"$SMOKE_EMAIL\",\"password\":\"$SMOKE_PASSWORD\",\"phone\":\"0912345678\"}" \
    "$GATEWAY_URL/api/auth/register")"
[[ "$status" == 201 ]] || { echo "      register: got $status, expected 201"; journey_ok=false; }
# Mailpit is only on the internal data network; its image has busybox wget, so its API is queried
# from inside the container. The code is the six digits after ": " that end the first text line
# (followed by an escaped \r or \n in the JSON "Text" field).
otp=""
message_id=""
if $journey_ok; then
    for i in $(seq 1 10); do
        message_id="$(compose exec -T mailpit wget -qO- \
            "http://localhost:8025/api/v1/search?query=to:$SMOKE_EMAIL" 2>/dev/null \
            | grep -oE '"ID":"[^"]+"' | head -n 1 | cut -d'"' -f4 || true)"
        if [[ -n "$message_id" ]]; then
            otp="$(compose exec -T mailpit wget -qO- "http://localhost:8025/api/v1/message/$message_id" \
                2>/dev/null | grep -oE ': [0-9]{6}[^0-9]' | head -n 1 | tr -cd '0-9' || true)"
            [[ -n "$otp" ]] && break
        fi
        sleep 1
    done
    [[ ${#otp} -eq 6 ]] || {
        echo "      no six-digit code in Mailpit for the new account (message found: ${message_id:-no})"
        journey_ok=false
    }
fi
if $journey_ok; then
    status="$(http_status -H 'Content-Type: application/json' \
        --data "{\"email\":\"$SMOKE_EMAIL\",\"code\":\"$otp\"}" "$GATEWAY_URL/api/auth/verify-email")"
    [[ "$status" == 204 ]] || { echo "      verify-email: got $status, expected 204"; journey_ok=false; }
fi
if $journey_ok; then
    code=0
    login="$(edge_curl -s --max-time 10 -H 'Content-Type: application/json' \
        --data "{\"email\":\"$SMOKE_EMAIL\",\"password\":\"$SMOKE_PASSWORD\"}" \
        "http://edge-lb:8080/api/auth/login")" || code=$?
    ACCESS_TOKEN="$(printf '%s' "$login" | grep -oE '"token":"[^"]+"' | head -n 1 | cut -d'"' -f4 || true)"
    [[ -n "$ACCESS_TOKEN" ]] || { echo "      login: no token in the response (curl exit $code)"; journey_ok=false; }
fi
$journey_ok && pass "6 register -> OTP from Mailpit -> verify-email -> login via gateway" \
    || fail "6 register, verify and login via gateway"

# 7. The token opens a protected route: verified at the edge (RS256, public key) and by the backend.
status="000"
[[ -n "$ACCESS_TOKEN" ]] && status="$(http_status -H "Authorization: Bearer $ACCESS_TOKEN" "$GATEWAY_URL/api/users/me")"
[[ "$status" == 200 ]] && pass "7 GET /api/users/me with the token -> 200" \
    || fail "7 GET /api/users/me with the token" "got $status"

# Prints the status line, headers and body of GET /api/users/me sent with the given extra curl arguments.
users_me() {
    curl -s -i --max-time 10 ${1+"$@"} "$GATEWAY_URL/api/users/me" | tr -d '\r' || true
}

# True when the response is the gateway's own 401 (standard JSON body, WWW-Authenticate: Bearer) and
# the gateway's access log records that request as an edge-generated UNAUTHORIZED. RequireJwt answers
# such a request itself and never forwards it, so the backend did not see it.
edge_unauthorized() {
    local response="$1" status_line challenge request_id logged i
    status_line="${response%%$'\n'*}"
    if [[ "$status_line" != *" 401"* ]]; then
        echo "      status line: $status_line"
        return 1
    fi
    challenge="$(printf '%s\n' "$response" | grep -i '^www-authenticate:' || true)"
    [[ "$challenge" == *": Bearer" ]] || { echo "      no WWW-Authenticate: Bearer"; return 1; }
    [[ "$response" == *'"error":"UNAUTHORIZED"'* && "$response" == *'"message":"Authentication is required"'* ]] \
        || { echo "      not the standard 401 body"; return 1; }
    request_id="$(printf '%s\n' "$response" | grep -i '^x-request-id:' | head -n 1 | cut -d' ' -f2 || true)"
    [[ -n "$request_id" ]] || { echo "      no X-Request-Id"; return 1; }
    for i in 1 2 3 4 5; do
        logged="$(run_bounded 30 compose logs --no-color gateway gateway-2 2>/dev/null | grep "requestId=$request_id " \
            | grep 'status=401 .*reason=UNAUTHORIZED' || true)"
        [[ -n "$logged" ]] && return 0
        sleep 1
    done
    echo "      no gateway access-log line with reason=UNAUTHORIZED for request $request_id"
    return 1
}

# 8. The same token with one character changed in the middle of the signature is refused at the edge.
#    (Not the last character: its low bits are unused, so changing it may not change the signature.)
tampered_ok=false
if [[ -n "$ACCESS_TOKEN" ]]; then
    signature="${ACCESS_TOKEN##*.}"
    middle=$(( ${#signature} / 2 ))
    replacement=A
    [[ "${signature:$middle:1}" == A ]] && replacement=B
    tampered="${ACCESS_TOKEN%.*}.${signature:0:$middle}$replacement${signature:$((middle + 1))}"
    edge_unauthorized "$(users_me -H "Authorization: Bearer $tampered")" && tampered_ok=true
fi
$tampered_ok && pass "8 same token with one signature character changed -> 401 at the gateway" \
    || fail "8 tampered token -> 401 at the gateway"

# 9. No token: 401 at the gateway, which never forwards the request.
edge_unauthorized "$(users_me)" && pass "9 GET /api/users/me without a token -> 401 at the gateway" \
    || fail "9 no token -> 401 at the gateway"

# 10. The login limit (10 per minute per client) applies to the host's address; X-Forwarded-For sent
#     by the client cannot change the key. Checks 10 and 11 run back to back inside one 60 s window.
#     Both layers allow exactly 10 logins per client per minute, so the 11th is refused by whichever
#     layer sees it first: normally the gateway (its bucket refills 1 token/s and a login costs 6, so it
#     answers 429 with Retry-After: 6 and never forwards the request); only if the 10 logins took 6 s or
#     more would the gateway let the 11th through and the backend answer 429 with its own window. The
#     layer is read from the gateway's access log (reason=RATE_LIMITED is a gateway-generated 429).
limit_ok=true
for i in $(seq 1 10); do
    status="$(http_status -H 'Content-Type: application/json' -H "X-Forwarded-For: 198.51.100.$i" \
        --data "$LOGIN_BODY" "$GATEWAY_URL/api/auth/login")"
    if [[ "$status" != 401 ]]; then
        echo "      login $i: got $status, expected 401"
        limit_ok=false
    fi
done
response="$(curl -s -i --max-time 10 -H 'Content-Type: application/json' -H "X-Forwarded-For: 198.51.100.11" \
    --data "$LOGIN_BODY" "$GATEWAY_URL/api/auth/login" | tr -d '\r' || true)"
status_line="${response%%$'\n'*}"
retry_after="$(printf '%s\n' "$response" | grep -i '^retry-after:' | head -n 1 | cut -d' ' -f2 || true)"
request_id="$(printf '%s\n' "$response" | grep -i '^x-request-id:' | head -n 1 | cut -d' ' -f2 || true)"
layer=backend
if [[ "$status_line" != *" 429"* ]]; then
    echo "      login 11: got '$status_line', expected 429"
    limit_ok=false
elif [[ -n "$request_id" ]]; then
    # The access line is written when the exchange completes, possibly after curl has the response.
    for i in 1 2 3 4 5; do
        if run_bounded 30 compose logs --no-color gateway gateway-2 2>/dev/null \
                | grep "requestId=$request_id " | grep 'status=429 .*reason=RATE_LIMITED' >/dev/null; then
            layer=gateway
            break
        fi
        sleep 1
    done
fi
$limit_ok && pass "10 10 logins -> 401, the 11th -> 429 despite a new X-Forwarded-For (answered by the $layer, Retry-After: ${retry_after:-none})" \
    || fail "10 login limit keyed on the host's address"

# 11. Another client (a container on the edge network) is not limited by the host's quota: the gateway
#    keys its bucket on that container's own address, and the backend sees the same address,
#    forwarded by the gateway. This also proves the client address survives edge-lb: without the
#    PROXY header every client would have edge-lb's address and this login would be the 12th -> 429.
code=0
status="$(edge_curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H 'Content-Type: application/json' \
    --data "$LOGIN_BODY" "http://edge-lb:8080/api/auth/login")" || code=$?
[[ "$status" == 401 ]] && pass "11 login from another client right after -> 401 (not 429)" \
    || fail "11 login from another client" "got '$status', exit $code"

# 12. Both gateways run as UID 10001 on a read-only root filesystem.
hardened_ok=true
for gateway_service in gateway gateway-2; do
    gateway_container="$(compose ps -q "$gateway_service")"
    uid="$(compose exec -T "$gateway_service" id -u 2>/dev/null | tr -d '\r' || true)"
    read_only="$(docker inspect -f '{{.HostConfig.ReadonlyRootfs}}' "$gateway_container")"
    if compose exec -T "$gateway_service" sh -c 'touch /app/.write-probe' >/dev/null 2>&1; then
        writable=yes
    else
        writable=no
    fi
    if [[ "$uid" != 10001 || "$read_only" != true || "$writable" != no ]]; then
        echo "      $gateway_service: uid=$uid readonly=$read_only writable=$writable"
        hardened_ok=false
    fi
done
$hardened_ok && pass "12 both gateways run as UID 10001 with a read-only root filesystem" \
    || fail "12 gateway user and filesystem"

# 13. Both backend pools trust X-Forwarded-For only from the gateways: the regex matches exactly the two
#     gateway addresses, the gateways really have those addresses on the app network, and no other
#     container of the app network has an address the regex matches. Checks 10 and 11 cannot catch a
#     regex that is too broad, because the gateway always overwrites the header.
trusted_ok=true
for backend_service in backend backend-read; do
    trusted="$(compose exec -T "$backend_service" printenv TRUSTED_PROXY_REGEX 2>/dev/null | tr -d '\r' || true)"
    [[ "$trusted" == "$EXPECTED_TRUSTED_PROXY_REGEX" ]] \
        || { echo "      $backend_service TRUSTED_PROXY_REGEX=$trusted"; trusted_ok=false; }
done
gateway_ips="$(service_address gateway app || true) $(service_address gateway-2 app || true)"
[[ "$gateway_ips" == "$GATEWAY_APP_ADDRESSES" ]] \
    || { echo "      gateway app addresses: $gateway_ips"; trusted_ok=false; }
app_name="$(docker network inspect -f '{{.Name}}' "$(project_network app)")"
for container in ${containers[@]+"${containers[@]}"}; do
    service="$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$container")"
    [[ "$service" == gateway || "$service" == gateway-2 ]] && continue
    address="$(docker inspect -f "{{with (index .NetworkSettings.Networks \"$app_name\")}}{{.IPAddress}}{{end}}" \
        "$container" 2>/dev/null || true)"
    if [[ -n "$address" ]] && printf '%s\n' "$address" | grep -Eq "^(${EXPECTED_TRUSTED_PROXY_REGEX})\$"; then
        echo "      $service has the trusted address $address on the app network"
        trusted_ok=false
    fi
done
$trusted_ok && pass "13 backend pools trust X-Forwarded-For only from $EXPECTED_TRUSTED_PROXY_REGEX = the two gateways ($gateway_ips on app)" \
    || fail "13 trusted proxy"

# Sends $2 concurrent GET /api/trips from the host, 50 at a time, one curl process each, so the burst
# takes well under a second even on a slow machine (the catalog refills 20 requests per second, so a
# slow sequential burst would never be refused). Each full response (status line, headers, body) is
# kept as $1/<n>; one status code per line is printed, and the duration in whole seconds is written
# to $1.seconds.
catalog_burst() {
    local dir=$1 count=$2 started
    rm -rf "$dir"
    mkdir -p "$dir"
    started=$(date +%s)
    seq 1 "$count" | xargs -P 50 -I{} curl -s -i --max-time 10 -o "$dir/{}" -w '%{http_code}\n' \
        "$GATEWAY_URL/api/trips" || true
    echo $(( $(date +%s) - started )) > "$dir.seconds"
}

# Explains a burst of $2 requests without any 429. The catalog allows 40 plus 20 per Redis second
# boundary crossed; a burst measured as S whole seconds lasted less than S + 1 s, so it crossed at most
# S + 1 boundaries. When 40 + 20 * (S + 1) >= $2 the bucket could legitimately allow every request.
explain_no_429() {
    local seconds
    seconds="$(cat "$1.seconds" 2>/dev/null || echo 0)"
    if [[ $(( 40 + 20 * (seconds + 1) )) -ge $2 ]]; then
        echo "      runner too slow for this check to be meaningful (burst of $2 took about ${seconds}s)"
    else
        echo "      $2 concurrent requests in about ${seconds}s got no 429"
    fi
}

# Counts the lines of the whole gateway log that contain $1. Fails (prints nothing) when the log
# itself cannot be read, so a failed read is never mistaken for a count of 0. grep -c reads all its
# input (grep -q stopping at the first match would kill "compose logs" with SIGPIPE under pipefail).
gateway_log_count() {
    local logs count
    logs="$(run_bounded 30 compose logs --no-color gateway gateway-2 2>/dev/null)" || return 1
    count="$(printf '%s\n' "$logs" | grep -c -- "$1" || true)"
    echo "${count:-0}"
}

# 14. The gateway's rate limit on the catalog (20 req/s, burst 40, per client address): a burst of 200
#     concurrent requests gets at least 40 answers 200 and at least one 429, and a 429 of that burst is
#     the gateway's: JSON error RATE_LIMITED with a Retry-After header.
codes="$(catalog_burst "$WORK_DIR/burst14" 200)"
ok_count="$(printf '%s\n' "$codes" | grep -c '^200$' || true)"
limited_count="$(printf '%s\n' "$codes" | grep -c '^429$' || true)"
limited_ok=false
for response_file in "$WORK_DIR"/burst14/*; do
    if [[ "$(head -n 1 "$response_file" | tr -d '\r')" == *" 429"* ]]; then
        if grep '"error":"RATE_LIMITED"' "$response_file" >/dev/null \
                && tr -d '\r' < "$response_file" | grep -i '^retry-after: [0-9]' >/dev/null; then
            limited_ok=true
        else
            echo "      429 without the RATE_LIMITED body or Retry-After"
        fi
        break
    fi
done
[[ $limited_count -ge 1 ]] || explain_no_429 "$WORK_DIR/burst14" 200
[[ $ok_count -ge 40 && $limited_count -ge 1 ]] && $limited_ok \
    && pass "14 200 concurrent GET /api/trips -> $ok_count x 200, $limited_count x 429 RATE_LIMITED with Retry-After" \
    || fail "14 catalog rate limit at the gateway" "200: $ok_count, 429: $limited_count, 429 shape ok: $limited_ok"

# Prints the health status of both gateways as seen from inside their containers (management port
# 8081), one after the other.
gateway_health() {
    local gateway_service
    for gateway_service in gateway gateway-2; do
        compose exec -T "$gateway_service" curl -s --max-time 5 http://localhost:8081/actuator/health 2>/dev/null \
            | grep -o '"status":"[A-Z_]*"' | tail -n 1 || true
    done | tr -d '\n'
}

# 15. Redis down, then back. Every log assertion compares a line count taken just before stopping
#     redis-edge with one taken afterwards, so lines logged earlier (for example the fail-open and
#     recovery of a cold connection at startup) can never satisfy it.
#     a. Stopped: GET /api/trips answers 200 within 2 s (fail-open, whatever check 14 left in the
#        bucket), the gateway stays UP, and it logs a NEW fail-open warning. The warning is throttled
#        to one per 10 s, so if one was logged in the last 15 s the check first waits that out.
#     b. Started again: the gateway logs a NEW "Rate limiter Redis recovered" line (it does so only
#        for an outage it warned about, which a. guarantees), and the limiter really works again: a
#        burst of 100 concurrent requests against the fresh, empty Redis gets at least one 429.
#        Nothing after this check uses GET /api/trips from the host.
failopen_ok=true
recent_warnings="$(run_bounded 30 compose logs --no-color --since 15s gateway gateway-2 2>/dev/null \
    | grep -c 'fail-open' || true)"
if [[ "${recent_warnings:-0}" -gt 0 ]]; then
    sleep 11
fi
warnings_before=""
recoveries_before=""
warnings_before="$(gateway_log_count 'fail-open')" || true
recoveries_before="$(gateway_log_count 'Rate limiter Redis recovered')" || true
if [[ -z "$warnings_before" || -z "$recoveries_before" ]]; then
    echo "      could not read the gateway log before stopping redis-edge"
    failopen_ok=false
elif run_bounded 60 compose stop redis-edge >/dev/null 2>&1; then
    for i in 1 2 3 4 5; do
        started=$(date +%s)
        status="$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$GATEWAY_URL/api/trips" || true)"
        elapsed=$(( $(date +%s) - started ))
        if [[ "$status" != 200 || $elapsed -gt 2 ]]; then
            echo "      with redis-edge stopped, request $i: got $status after ${elapsed}s"
            failopen_ok=false
        fi
    done
    health="$(gateway_health)"
    [[ "$health" == '"status":"UP""status":"UP"' ]] || { echo "      gateway health with redis-edge stopped: ${health:-none}"; failopen_ok=false; }
    new_warning=false
    for i in 1 2 3 4 5; do
        warnings_now="$(gateway_log_count 'fail-open')" || warnings_now=""
        if [[ -n "$warnings_now" && "$warnings_now" -gt "$warnings_before" ]]; then
            new_warning=true
            break
        fi
        sleep 1
    done
    $new_warning || { echo "      no new fail-open warning in the gateway log for this outage"; failopen_ok=false; }
else
    echo "      could not stop redis-edge"
    failopen_ok=false
fi
recovered=false
limiting_again=false
if $failopen_ok && run_bounded 120 compose start redis-edge >/dev/null 2>&1 \
        && run_bounded 120 compose up -d --wait --wait-timeout 60 redis-edge >/dev/null 2>&1; then
    for i in $(seq 1 60); do
        curl -s -o /dev/null --max-time 3 "$GATEWAY_URL/api/trips" || true
        recoveries_now="$(gateway_log_count 'Rate limiter Redis recovered')" || recoveries_now=""
        if [[ -n "$recoveries_now" && "$recoveries_now" -gt "$recoveries_before" ]]; then
            recovered=true
            break
        fi
        sleep 1
    done
    if $recovered; then
        codes="$(catalog_burst "$WORK_DIR/burst15" 100)"
        refused="$(printf '%s\n' "$codes" | grep -c '^429$' || true)"
        [[ "${refused:-0}" -ge 1 ]] && limiting_again=true || explain_no_429 "$WORK_DIR/burst15" 100
    else
        echo "      no new recovery line within 60 s of the restart of redis-edge"
    fi
elif $failopen_ok; then
    echo "      could not start redis-edge again"
else
    # Restart it anyway so that later checks find it running; this check has already failed.
    run_bounded 120 compose up -d --wait --wait-timeout 60 redis-edge >/dev/null 2>&1 || true
fi
$failopen_ok && $recovered && $limiting_again \
    && pass "15 redis-edge stopped -> GET /api/trips 200 (fail-open, new warning), both gateways UP; restarted -> recovered, 429 again" \
    || fail "15 fail-open without redis-edge and recovery"

# 16. redis-edge belongs to the gateways alone: it is only on the gw network and publishes no port;
#     neither a client on the edge network nor the backend can connect to it, and the backend cannot
#     resolve its name; it refuses commands without the password; and no gateway is on the data network.
redis_container="$(compose ps -q redis-edge)"
isolation_ok=true
redis_networks="$(docker inspect -f '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}} {{end}}' \
    "$redis_container" | xargs)"
gw_name="$(docker network inspect -f '{{.Name}}' "$GW_NETWORK")"
[[ "$redis_networks" == "$gw_name" ]] || { echo "      redis-edge networks: $redis_networks"; isolation_ok=false; }
[[ -z "$(docker port "$redis_container")" ]] || { echo "      redis-edge publishes a port"; isolation_ok=false; }
if compose exec -T backend getent hosts redis-edge >/dev/null 2>&1; then
    echo "      the backend resolves redis-edge"
    isolation_ok=false
fi
redis_ip="$(service_address redis-edge gw)"
if [[ -z "$redis_ip" ]]; then
    echo "      could not read the address of redis-edge"
    isolation_ok=false
else
    # Positive control: the same telnet:// probe from the gw network does connect to redis-edge
    # (and then runs into --max-time, exit 28, with time_connect > 0), so the probe can tell a
    # reachable Redis from an unreachable one.
    control="$(network_probe "$GW_NETWORK" "telnet://$redis_ip:6379")"
    [[ "$control" == connected ]] || { echo "      control probe gw -> $redis_ip:6379: $control"; isolation_ok=false; }
    edge_cannot_connect "telnet://$redis_ip:6379" || isolation_ok=false
    code=0
    connect_time="$(compose exec -T backend curl -s -o /dev/null -w '%{time_connect}' --connect-timeout 3 \
        --max-time 5 "telnet://$redis_ip:6379" </dev/null 2>/dev/null)" || code=$?
    result="$(classify_connect "$code" "$connect_time")"
    [[ "$result" == unreachable ]] || { echo "      backend -> $redis_ip:6379: $result"; isolation_ok=false; }
fi
noauth="$(compose exec -T redis-edge sh -c 'unset REDISCLI_AUTH; redis-cli ping' 2>/dev/null | tr -d '\r' || true)"
[[ "$noauth" == NOAUTH* ]] || { echo "      redis-edge without the password answered: ${noauth:-nothing}"; isolation_ok=false; }
data_name="$(docker network inspect -f '{{.Name}}' "$(project_network data)")"
for gateway_service in gateway gateway-2; do
    gateway_networks="$(docker inspect -f '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}} {{end}}' \
        "$(compose ps -q "$gateway_service")")"
    [[ " $gateway_networks " != *" $data_name "* ]] \
        || { echo "      $gateway_service is on the data network"; isolation_ok=false; }
done
$isolation_ok \
    && pass "16 redis-edge only on gw, no port, password required; edge clients and the backend cannot reach it ($redis_ip:6379)" \
    || fail "16 redis-edge isolation"

# 17. A gateway's edge port only speaks to edge-lb's PROXY protocol: a plain HTTP request sent straight
#     to a gateway from the gw network connects but gets no HTTP response, so the client address a
#     gateway uses can only be the one edge-lb reports. The same request through edge-lb answers 200.
proxy_ok=true
for gateway_service in gateway gateway-2; do
    code=0
    direct="$(network_curl "$GW_NETWORK" -s -o /dev/null -w '%{http_code} %{time_connect}' --connect-timeout 3 \
        --max-time 5 "http://$gateway_service:8080/api/locations" </dev/null)" || code=$?
    if [[ "${direct%% *}" != 000 || "${direct##* }" == 0.000000 ]]; then
        echo "      plain HTTP straight to $gateway_service:8080: status and connect time '$direct' (curl exit $code)"
        proxy_ok=false
    fi
done
code=0
through="$(network_curl "$GW_NETWORK" -s -o /dev/null -w '%{http_code}' --max-time 10 \
    "http://edge-lb:8080/api/locations" </dev/null)" || code=$?
[[ "$through" == 200 ]] || { echo "      through edge-lb from the gw network: got '$through' (curl exit $code)"; proxy_ok=false; }
$proxy_ok && pass "17 gateways refuse plain HTTP without a PROXY header; the same request through edge-lb -> 200" \
    || fail "17 PROXY protocol required on the gateways' edge port"

COMPLETED=true
if [[ $FAILURES -eq 0 ]]; then
    echo "All checks passed"
else
    echo "$FAILURES check(s) failed"
fi
