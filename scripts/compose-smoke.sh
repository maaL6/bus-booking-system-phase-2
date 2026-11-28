#!/usr/bin/env bash
# Smoke test of the Compose stack (compose.yaml only, never compose.dev.yaml).
#
# Builds and starts the stack in its own Compose project with throwaway secrets, runs the checks
# below and always tears the project down again (containers, networks and volumes), also on failure.
# Each check prints PASS or FAIL; the script exits non-zero if any check fails.
#
#   COMPOSE_PROJECT  Compose project name (default busbooking-smoke). Use a name of your own: the
#                    project is removed with "down -v" at the end.
#
# Needs bash, openssl, curl and docker compose v2. Port 8080 on the host must be free.
set -euo pipefail

PROJECT="${COMPOSE_PROJECT:-busbooking-smoke}"
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$REPO_DIR/compose.yaml"
GATEWAY_URL="http://localhost:8080"
CURL_IMAGE="curlimages/curl:8.17.0"
# Fixed container names in compose.yaml; another stack using them makes "up" fail.
FIXED_CONTAINER_NAMES=(busbooking-db busbooking-backend busbooking-docker-mailpit)

WORK_DIR="$(mktemp -d)"
ENV_FILE="$WORK_DIR/smoke.env"
FAILURES=0

DB_PASSWORD="$(openssl rand -hex 24)"
EMAIL_OTP_SECRET="$(openssl rand -base64 32 | tr -d '\n')"
JWT_PRIVATE_KEY="$(openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -outform DER 2>/dev/null \
    | base64 | tr -d '\n')"
umask 077
cat > "$ENV_FILE" <<EOF
DB_PASSWORD=$DB_PASSWORD
EMAIL_OTP_SECRET=$EMAIL_OTP_SECRET
JWT_PRIVATE_KEY=$JWT_PRIVATE_KEY
EOF

compose() {
    docker compose -p "$PROJECT" -f "$COMPOSE_FILE" --env-file "$ENV_FILE" "$@"
}

# Replaces the generated secrets in diagnostic output, in case a log line ever contains one.
redact() {
    local line
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line//"$DB_PASSWORD"/<redacted>}"
        line="${line//"$EMAIL_OTP_SECRET"/<redacted>}"
        line="${line//"$JWT_PRIVATE_KEY"/<redacted>}"
        printf '%s\n' "$line"
    done
}

cleanup() {
    local status=$?
    set +e
    if [[ $status -ne 0 || $FAILURES -ne 0 ]]; then
        echo "---- last gateway and backend log lines ----"
        compose logs --no-color --tail 60 gateway backend 2>&1 | redact
    fi
    echo "Tearing down project $PROJECT"
    compose down -v --remove-orphans >/dev/null 2>&1
    rm -rf "$WORK_DIR"
    if [[ $status -eq 0 && $FAILURES -ne 0 ]]; then
        status=1
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1${2:+ ($2)}"; FAILURES=$((FAILURES + 1)); }

# Prints the HTTP status of a request (000 when no response).
http_status() {
    curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$@" || true
}

# Network of this project with the given Compose network key (for example "edge").
project_network() {
    docker network ls -q \
        --filter "label=com.docker.compose.project=$PROJECT" \
        --filter "label=com.docker.compose.network=$1" | head -n 1
}

# Runs curl in a throwaway container attached to this project's edge network.
edge_curl() {
    docker run --rm --network "$EDGE_NETWORK" "$CURL_IMAGE" "$@"
}

LOGIN_BODY='{"email":"smoke-nobody@example.com","password":"Wrong-password-1"}'

for name in "${FIXED_CONTAINER_NAMES[@]}"; do
    owner="$(docker ps -a --filter "name=^/${name}$" --format '{{.Label "com.docker.compose.project"}}')"
    if [[ -n "$(docker ps -aq --filter "name=^/${name}$")" && "$owner" != "$PROJECT" ]]; then
        echo "Container name $name is already used outside project $PROJECT (project: ${owner:-none}); stop it first." >&2
        exit 2
    fi
done

echo "Project $PROJECT"

# 1. The stack builds, starts and becomes healthy.
if compose up -d --build --wait --wait-timeout 300; then
    pass "1 up -d --build --wait"
else
    fail "1 up -d --build --wait"
    exit 1
fi
EDGE_NETWORK="$(project_network edge)"
echo "      backend TRUSTED_PROXY_REGEX=$(compose exec -T backend printenv TRUSTED_PROXY_REGEX 2>/dev/null || true)"

# 2. The public API answers through the gateway.
status="$(http_status "$GATEWAY_URL/api/trips")"
[[ "$status" == 200 ]] && pass "2 GET /api/trips via gateway -> 200" || fail "2 GET /api/trips via gateway" "got $status"

# 3. Only the gateway publishes a port. Checked on the project's own containers, so a process of
#    something else listening on 8086/5435/8026 on this machine cannot cause a false result.
published_ok=true
for container in $(compose ps -q); do
    service="$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$container")"
    while IFS= read -r mapping; do
        [[ -z "$mapping" ]] && continue
        if [[ "$service" != gateway || "$mapping" != "8080/tcp -> "* ]]; then
            echo "      unexpected published port: $service $mapping"
            published_ok=false
        fi
    done < <(docker port "$container")
done
for port in 8086 5435 8026; do
    # time_connect stays 0 unless some process accepted the TCP connection.
    connect_time="$(curl -s -o /dev/null -w '%{time_connect}' --connect-timeout 2 --max-time 3 \
        "http://127.0.0.1:$port/" || true)"
    if [[ -n "$connect_time" && "$connect_time" != 0.000000 && "$connect_time" != 0 ]]; then
        echo "      note: something listens on localhost:$port, but it is not a port of project $PROJECT"
    fi
done
$published_ok && pass "3 host cannot reach 8086/5435/8026 (only gateway 8080 is published)" \
    || fail "3 host cannot reach 8086/5435/8026"

# 4. Actuator is not exposed on the edge port.
status="$(http_status "$GATEWAY_URL/actuator/health")"
[[ "$status" == 404 ]] && pass "4 GET /actuator/health via gateway -> 404" || fail "4 /actuator/health via gateway" "got $status"

# 5. From the edge network, the backend and PostgreSQL are unreachable (6: no name, 7: refused).
edge_ok=true
for target in "http://backend:8085/actuator/health" "telnet://postgres:5432"; do
    code=0
    edge_curl -s -o /dev/null --connect-timeout 3 --max-time 5 "$target" </dev/null || code=$?
    if [[ $code -ne 6 && $code -ne 7 ]]; then
        echo "      $target from the edge network: curl exit $code"
        edge_ok=false
    fi
done
$edge_ok && pass "5 edge network cannot reach backend:8085 or postgres:5432" \
    || fail "5 edge network cannot reach backend:8085 or postgres:5432"

# 6. The login limit (10 per minute per client) applies to the host's address; X-Forwarded-For sent
#    by the client cannot change the key. Checks 6 and 7 run back to back inside one 60 s window.
limit_ok=true
for i in $(seq 1 10); do
    status="$(http_status -H 'Content-Type: application/json' -H "X-Forwarded-For: 198.51.100.$i" \
        --data "$LOGIN_BODY" "$GATEWAY_URL/api/auth/login")"
    if [[ "$status" != 401 ]]; then
        echo "      login $i: got $status, expected 401"
        limit_ok=false
    fi
done
status="$(http_status -H 'Content-Type: application/json' -H "X-Forwarded-For: 198.51.100.11" \
    --data "$LOGIN_BODY" "$GATEWAY_URL/api/auth/login")"
if [[ "$status" != 429 ]]; then
    echo "      login 11: got $status, expected 429"
    limit_ok=false
fi
$limit_ok && pass "6 10 logins -> 401, the 11th -> 429 despite a new X-Forwarded-For" \
    || fail "6 login limit keyed on the host's address"

# 7. Another client (a container on the edge network) is not limited by the host's quota: the
#    backend sees each client's own address, forwarded by the gateway.
status="$(edge_curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H 'Content-Type: application/json' \
    --data "$LOGIN_BODY" "http://gateway:8080/api/auth/login" || true)"
[[ "$status" == 401 ]] && pass "7 login from another client right after -> 401 (not 429)" \
    || fail "7 login from another client" "got $status"

# 8. The gateway runs as UID 10001 on a read-only root filesystem.
gateway_container="$(compose ps -q gateway)"
uid="$(compose exec -T gateway id -u 2>/dev/null | tr -d '\r' || true)"
read_only="$(docker inspect -f '{{.HostConfig.ReadonlyRootfs}}' "$gateway_container")"
if compose exec -T gateway sh -c 'touch /app/.write-probe' >/dev/null 2>&1; then
    writable=yes
else
    writable=no
fi
[[ "$uid" == 10001 && "$read_only" == true && "$writable" == no ]] \
    && pass "8 gateway runs as UID 10001 with a read-only root filesystem" \
    || fail "8 gateway user and filesystem" "uid=$uid readonly=$read_only writable=$writable"

if [[ $FAILURES -eq 0 ]]; then
    echo "All checks passed"
else
    echo "$FAILURES check(s) failed"
fi
