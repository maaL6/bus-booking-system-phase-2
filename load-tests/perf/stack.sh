#!/usr/bin/env bash
# Starts, loads, resets and stops one load-test stack. Works with the bash 3.2 that macOS ships.
#
# Usage: load-tests/perf/stack.sh <command> <target>
#   target   init | current | current-nocache
#   build        build the image(s) for the target (init: from a git worktree of cc0ac24)
#   up           start the stack, load the dataset snapshot, create the template database
#   up-empty     start the stack with only the Flyway schema (used to build the snapshot)
#   reset        put the database back to the snapshot state and restart the application
#   check-seats  print the number of trips whose seat counter is wrong; exit 1 if not 0
#   url          print the base URL the load generator must call
#   psql [db]    run psql inside the postgres container (SQL on stdin)
#   down         stop the stack and delete its volumes
#
# Optional: PERF_EXTRA_COMPOSE=<file> adds one more Compose override for current targets (profiling,
# experiments). Never set it for a measurement that goes into the report.
#
# Only one stack can run at a time: every target uses the Compose project "busbooking-perf".
set -euo pipefail

PERF_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$PERF_DIR/../.." && pwd)"
WORK_DIR="$PERF_DIR/.work"
ENV_FILE="$PERF_DIR/.env.perf"
PROJECT="busbooking-perf"
INIT_COMMIT="cc0ac24"
INIT_IMAGE="busbooking-backend:init"
APP_DB="busbooking_dev_fresh"
TEMPLATE_DB="bb_template"
DB_USER="busbooking_user"
SNAPSHOT="$WORK_DIR/snapshot.dump"

COMMAND="${1:-}"
TARGET="${2:-}"
case "$TARGET" in
    init|current|current-nocache) ;;
    *) echo "usage: $0 <build|up|up-empty|reset|check-seats|url|psql|down> <init|current|current-nocache>" >&2; exit 2 ;;
esac

log() { echo "[stack $TARGET] $*" >&2; }

ensure_env() {
    [[ -f "$ENV_FILE" ]] && return 0
    log "generating $ENV_FILE"
    mkdir -p "$WORK_DIR"
    local der="$WORK_DIR/jwt-private.der" private public
    ( umask 077
      openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null \
          | openssl pkcs8 -topk8 -nocrypt -outform DER -out "$der"
      private="$(base64 < "$der" | tr -d '\r\n')"
      public="$(openssl pkey -inform DER -in "$der" -pubout -outform DER | base64 | tr -d '\r\n')"
      rm -f "$der"
      cat > "$ENV_FILE" <<ENV
DB_PASSWORD=$(openssl rand -hex 24)
EMAIL_OTP_SECRET=$(openssl rand -base64 32 | tr -d '\r\n')
JWT_SECRET=$(openssl rand -base64 48 | tr -d '\r\n')
JWT_PRIVATE_KEY=$private
JWT_PUBLIC_KEY=$public
JWT_ISSUER=busbooking
CORS_ALLOWED_ORIGINS=
REDIS_EDGE_PASSWORD=$(openssl rand -hex 24)
REDIS_APP_PASSWORD=$(openssl rand -hex 24)
RABBITMQ_PASSWORD=$(openssl rand -hex 24)
ENV
    )
}

compose() {
    # Compose gives exported shell variables priority over --env-file: drop the ones compose.yaml reads.
    ( unset DB_PASSWORD EMAIL_OTP_SECRET JWT_SECRET JWT_PRIVATE_KEY JWT_PUBLIC_KEY JWT_ISSUER CORS_ALLOWED_ORIGINS \
            REDIS_EDGE_PASSWORD REDIS_APP_PASSWORD RABBITMQ_PASSWORD DB_LOCK_TIMEOUT_MS DB_STATEMENT_TIMEOUT_MS \
            DB_POOL_TIMEOUT_MS GATEWAY_RATE_LIMIT_ENABLED BACKEND_REPLICAS WORKER_REPLICAS \
            COMPOSE_FILE COMPOSE_PROFILES COMPOSE_ENV_FILES COMPOSE_PROJECT_NAME
      case "$TARGET" in
          init)
              docker compose -p "$PROJECT" -f "$PERF_DIR/compose.init.yaml" --env-file "$ENV_FILE" "$@" ;;
          current)
              APP_CACHE_ENABLED=true docker compose -p "$PROJECT" --project-directory "$ROOT_DIR" \
                  -f "$ROOT_DIR/compose.yaml" -f "$PERF_DIR/compose.current.yaml" \
                  ${PERF_EXTRA_COMPOSE:+-f "$PERF_EXTRA_COMPOSE"} --env-file "$ENV_FILE" "$@" ;;
          current-nocache)
              APP_CACHE_ENABLED=false docker compose -p "$PROJECT" --project-directory "$ROOT_DIR" \
                  -f "$ROOT_DIR/compose.yaml" -f "$PERF_DIR/compose.current.yaml" \
                  ${PERF_EXTRA_COMPOSE:+-f "$PERF_EXTRA_COMPOSE"} --env-file "$ENV_FILE" "$@" ;;
      esac )
}

app_services() {
    if [[ "$TARGET" == init ]]; then echo "backend"; else echo "backend worker"; fi
}

WORKER_CPUS_MEASURED="0.1"
WORKER_CPUS_STARTUP="1.0"

# The worker is on no measured request path, but its JVM cannot start within its health check on the
# 0.1 CPU the budget gives it: it starts with more and is throttled as soon as it is healthy.
set_worker_cpus() {
    [[ "$TARGET" == init ]] && return 0
    local id
    for id in $(compose ps -a -q worker); do
        docker update --cpus "$1" "$id" >/dev/null
    done
}

base_url() {
    if [[ "$TARGET" == init ]]; then echo "http://localhost:8086"; else echo "http://localhost:8080"; fi
}

run_psql() {
    local db="$1"; shift
    compose exec -T postgres psql -X -q -v ON_ERROR_STOP=1 -U "$DB_USER" -d "$db" "$@"
}

wait_for_api() {
    local url; url="$(base_url)/api/locations"
    local i
    for i in $(seq 1 90); do
        if [[ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$url" || true)" == 200 ]]; then return 0; fi
        sleep 2
    done
    log "API did not answer 200 at $url within 180 s"
    return 1
}

refuse_if_another_stack() {
    local other
    other="$(docker ps --format '{{.Names}}' | grep -E '^busbooking-(db|docker-mailpit)$' || true)"
    if [[ -n "$other" ]] && ! docker ps --format '{{.Names}} {{.Label "com.docker.compose.project"}}' \
            | grep -E '^busbooking-(db|docker-mailpit) '"$PROJECT"'$' >/dev/null; then
        echo "another BusBooking stack is running ($other); stop it first" >&2
        exit 1
    fi
}

cmd_build() {
    ensure_env
    if [[ "$TARGET" == init ]]; then
        mkdir -p "$WORK_DIR"
        if [[ ! -d "$WORK_DIR/init" ]]; then
            git -C "$ROOT_DIR" worktree add --detach "$WORK_DIR/init" "$INIT_COMMIT" >&2
        fi
        docker build -t "$INIT_IMAGE" "$WORK_DIR/init" >&2
    else
        compose build >&2
    fi
}

cmd_up_empty() {
    ensure_env
    refuse_if_another_stack
    compose up -d --wait --wait-timeout 300 >&2
    set_worker_cpus "$WORKER_CPUS_MEASURED"
    wait_for_api
}

load_snapshot() {
    [[ -f "$SNAPSHOT" ]] || { log "missing $SNAPSHOT: run dataset/build_snapshot.sh first"; return 1; }
    log "loading the snapshot"
    # shellcheck disable=SC2046
    compose stop $(app_services) >&2
    local tables
    tables="$(run_psql "$APP_DB" -At -c "SELECT string_agg(format('%I', tablename), ', ')
        FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'")"
    run_psql "$APP_DB" -c "TRUNCATE $tables RESTART IDENTITY CASCADE"
    compose exec -T postgres pg_restore -U "$DB_USER" -d "$APP_DB" --data-only --disable-triggers \
        --exit-on-error < "$SNAPSHOT"
    run_psql "$APP_DB" -c "ANALYZE"
    run_psql postgres -c "DROP DATABASE IF EXISTS $TEMPLATE_DB"
    run_psql postgres -c "CREATE DATABASE $TEMPLATE_DB TEMPLATE $APP_DB"
    set_worker_cpus "$WORKER_CPUS_STARTUP"
    # shellcheck disable=SC2046
    compose up -d --wait --wait-timeout 300 $(app_services) >&2
    set_worker_cpus "$WORKER_CPUS_MEASURED"
    wait_for_api
}

cmd_up() {
    cmd_up_empty
    load_snapshot
    cmd_check_seats >/dev/null
    log "ready at $(base_url)"
}

cmd_reset() {
    # Only the backend is restarted: the worker is on no measured path and takes minutes to start within
    # its CPU limit. Dropping the database closes its connections; its pool reconnects by itself.
    compose stop backend >&2
    run_psql postgres -c "DROP DATABASE IF EXISTS $APP_DB WITH (FORCE)"
    run_psql postgres -c "CREATE DATABASE $APP_DB TEMPLATE $TEMPLATE_DB"
    if [[ "$TARGET" != init ]]; then
        compose exec -T redis-app sh -c 'redis-cli --no-auth-warning FLUSHALL' >/dev/null
    fi
    compose up -d --wait --wait-timeout 300 backend >&2
    wait_for_api
}

cmd_check_seats() {
    local bad
    bad="$(run_psql "$APP_DB" -At < "$PERF_DIR/sql/seat_invariant.sql")"
    echo "$bad"
    [[ "$bad" == 0 ]]
}

case "$COMMAND" in
    build)       cmd_build ;;
    up)          cmd_up ;;
    up-empty)    cmd_up_empty ;;
    reset)       cmd_reset ;;
    check-seats) cmd_check_seats ;;
    url)         base_url ;;
    psql)        run_psql "${3:-$APP_DB}" -At ;;
    dump)        compose exec -T postgres pg_dump -U "$DB_USER" -d "$APP_DB" -Fc --data-only \
                     --exclude-table=flyway_schema_history ;;
    down)        compose down -v --remove-orphans >&2 ;;
    *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
