#!/usr/bin/env bash
# Test of the high-availability overlay (compose.yaml + compose.ha.yaml): read routing and failover.
#
# Builds and starts the stack in its own Compose project with throwaway secrets, runs
# scripts/smoke/ha-read-routing-smoke.py and always tears the project down again (containers, networks and
# volumes), also on failure. The checks pause WAL replay on the standby to prove which reads go where,
# then stop the primary and book on the promoted standby. Each check prints PASS or FAIL; the script
# exits non-zero if any check fails.
#
#   COMPOSE_PROJECT  Compose project name (default busbooking-ha). The project is removed with
#                    "down -v" at the end, so the script refuses to start if a project with this
#                    name already has containers, networks or volumes, unless --force is given.
#
# Usage: scripts/smoke/compose-ha.sh [--force]
# Needs bash, openssl, Python 3 and docker compose v2. Ports 8080 and 8082 on the host must be free.
set -euo pipefail

PROJECT="${COMPOSE_PROJECT:-busbooking-ha}"
FORCE=false
if [[ "${1:-}" == --force ]]; then
    FORCE=true
elif [[ $# -gt 0 ]]; then
    echo "usage: $0 [--force]" >&2
    exit 2
fi

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
FIXED_CONTAINER_NAMES=(busbooking-db busbooking-docker-mailpit)
WORK_DIR=""
STARTED=false
COMPLETED=false
SECRETS=()

compose() {
    docker compose -p "$PROJECT" -f "$REPO_DIR/compose.yaml" -f "$REPO_DIR/compose.ha.yaml" \
        --env-file "$WORK_DIR/ha.env" "$@"
}

redact() {
    local line secret
    while IFS= read -r line || [[ -n "$line" ]]; do
        for secret in ${SECRETS[@]+"${SECRETS[@]}"}; do
            [[ -n "$secret" ]] && line="${line//"$secret"/<redacted>}"
        done
        printf '%s\n' "$line"
    done
}

cleanup() {
    local status=$?
    set +e
    if $STARTED; then
        if [[ $status -ne 0 ]]; then
            echo "---- last postgres, standby, watcher, backend and gateway log lines ----"
            compose logs --no-color --tail 40 postgres postgres-standby pg-failover-watcher backend backend-read \
                gateway >"$WORK_DIR/logs.txt" 2>&1
            redact <"$WORK_DIR/logs.txt"
        fi
        echo "Tearing down project $PROJECT"
        compose down -v --remove-orphans --timeout 10 >/dev/null 2>&1
    fi
    [[ -n "$WORK_DIR" ]] && rm -rf "$WORK_DIR"
    [[ $status -eq 0 && $COMPLETED == false ]] && status=1
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

if [[ -n "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")$(docker volume ls -q \
        --filter "label=com.docker.compose.project=$PROJECT")" ]] && ! $FORCE; then
    echo "Compose project $PROJECT already has containers or volumes; this run would remove them with" \
        "'down -v'. Choose another COMPOSE_PROJECT or pass --force." >&2
    exit 2
fi
for name in "${FIXED_CONTAINER_NAMES[@]}"; do
    owner="$(docker ps -a --filter "name=^/${name}$" --format '{{.Label "com.docker.compose.project"}}')"
    if [[ -n "$(docker ps -aq --filter "name=^/${name}$")" && "$owner" != "$PROJECT" ]]; then
        echo "Container name $name is already used outside project $PROJECT (project: ${owner:-none}); stop it first." >&2
        exit 2
    fi
done

WORK_DIR="$(mktemp -d)"
umask 077
DB_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
EMAIL_OTP_SECRET="$(openssl rand -base64 32 | tr -d '\r\n')"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null \
    | openssl pkcs8 -topk8 -nocrypt -outform DER -out "$WORK_DIR/jwt-private.der"
JWT_PRIVATE_KEY="$(base64 < "$WORK_DIR/jwt-private.der" | tr -d '\r\n')"
JWT_PUBLIC_KEY="$(openssl pkey -inform DER -in "$WORK_DIR/jwt-private.der" -pubout -outform DER \
    | base64 | tr -d '\r\n')"
rm -f "$WORK_DIR/jwt-private.der"
REDIS_EDGE_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
REDIS_APP_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
RABBITMQ_PASSWORD="$(openssl rand -hex 24 | tr -d '\r\n')"
RABBITMQ_ERLANG_COOKIE="$(openssl rand -hex 24 | tr -d '\r\n')"
SECRETS=("$DB_PASSWORD" "$EMAIL_OTP_SECRET" "$JWT_PRIVATE_KEY" "$REDIS_EDGE_PASSWORD" "$REDIS_APP_PASSWORD"
    "$RABBITMQ_PASSWORD" "$RABBITMQ_ERLANG_COOKIE")
cat > "$WORK_DIR/ha.env" <<EOF
DB_PASSWORD=$DB_PASSWORD
EMAIL_OTP_SECRET=$EMAIL_OTP_SECRET
JWT_PRIVATE_KEY=$JWT_PRIVATE_KEY
JWT_PUBLIC_KEY=$JWT_PUBLIC_KEY
JWT_ISSUER=busbooking
CORS_ALLOWED_ORIGINS=
REDIS_EDGE_PASSWORD=$REDIS_EDGE_PASSWORD
REDIS_APP_PASSWORD=$REDIS_APP_PASSWORD
RABBITMQ_PASSWORD=$RABBITMQ_PASSWORD
RABBITMQ_ERLANG_COOKIE=$RABBITMQ_ERLANG_COOKIE
EOF
# Exported shell variables win over --env-file: export the generated values, drop the caller's others.
export DB_PASSWORD EMAIL_OTP_SECRET JWT_PRIVATE_KEY JWT_PUBLIC_KEY REDIS_EDGE_PASSWORD REDIS_APP_PASSWORD \
    RABBITMQ_PASSWORD RABBITMQ_ERLANG_COOKIE
export JWT_ISSUER=busbooking CORS_ALLOWED_ORIGINS=""
unset PG_REPLICATOR_PASSWORD APP_CACHE_ENABLED DB_LOCK_TIMEOUT_MS DB_STATEMENT_TIMEOUT_MS DB_POOL_TIMEOUT_MS \
    GATEWAY_RATE_LIMIT_ENABLED WORKER_REPLICAS
unset COMPOSE_FILE COMPOSE_PROFILES COMPOSE_ENV_FILES COMPOSE_PROJECT_NAME

echo "Project $PROJECT"
STARTED=true
if compose up -d --build --wait --wait-timeout 420; then
    echo "PASS  up -d --build --wait (compose.yaml + compose.ha.yaml)"
else
    echo "FAIL  up -d --build --wait (compose.yaml + compose.ha.yaml)"
    exit 1
fi

python3 -I "$REPO_DIR/scripts/smoke/ha-read-routing-smoke.py" \
    docker compose -p "$PROJECT" -f "$REPO_DIR/compose.yaml" -f "$REPO_DIR/compose.ha.yaml" \
    --env-file "$WORK_DIR/ha.env"
COMPLETED=true
echo "All HA checks passed"
