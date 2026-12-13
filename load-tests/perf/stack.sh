#!/usr/bin/env bash
# Starts, loads, resets and stops one load-test stack. Works with the bash 3.2 that macOS ships.
#
# Usage: load-tests/perf/stack.sh <command> <target>
#   target   init | current | current-nocache | current-pooled
#            current         two gateways behind edge-lb, two backend pools (the repo's compose.yaml)
#            current-nocache the same without the redis-app cache
#            current-pooled  the same code and the same CPU per tier, but one gateway and one backend
#                            pool for every route: what the split costs and buys
#   build        build the image(s) for the target (init: from a git worktree of cc0ac24)
#   up           start the stack, load the dataset snapshot, create the template database
#   up-empty     start the stack with only the Flyway schema (used to build the snapshot)
#   reset        put the database back to the snapshot state and restart the application
#   check-seats  print the number of trips whose seat counter is wrong; exit 1 if not 0
#   cpu-limits   print the CPU limit in force on every container of the stack
#   cpus <startup|measured>  give the slow-starting services their start-up allowance, or their measured limits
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
    init|current|current-nocache|current-pooled) ;;
    *) echo "usage: $0 <build|up|up-empty|reset|check-seats|url|psql|down> <init|current|current-nocache|current-pooled>" >&2; exit 2 ;;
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
            BACKEND_READ_REPLICAS BACKEND_READ_URIS GATEWAY_2_REPLICAS \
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
          current-pooled)
              # One gateway, one backend pool: no gateway-2, no backend-read, and an empty read-pool list.
              APP_CACHE_ENABLED=true GATEWAY_2_REPLICAS=0 BACKEND_READ_REPLICAS=0 BACKEND_READ_URIS="" \
                  docker compose -p "$PROJECT" --project-directory "$ROOT_DIR" \
                  -f "$ROOT_DIR/compose.yaml" -f "$PERF_DIR/compose.current.yaml" \
                  ${PERF_EXTRA_COMPOSE:+-f "$PERF_EXTRA_COMPOSE"} --env-file "$ENV_FILE" "$@" ;;
      esac )
}

# The services that hold database connections: stopped while the database is replaced.
app_services() {
    case "$TARGET" in
        init)           echo "backend" ;;
        current-pooled) echo "backend worker" ;;
        *)              echo "backend backend-read worker" ;;
    esac
}

# The backend pools alone (the worker is left running by reset).
backend_services() {
    case "$TARGET" in
        init|current-pooled) echo "backend" ;;
        *)                   echo "backend backend-read" ;;
    esac
}

# Per-replica CPU of the two backend pools in the split targets (two replicas each, 1.4 in total).
# A single-run pilot on 2026-12-13 (30 s steps; load-tests/results/phase2_topology/pilot-split.md) moved
# CPU from the read pool (public search, trip detail) to the write pool (bookings, accounts, admin):
#   write 0.4 / read 0.3   S1 search 800 req/s   S2 booking  800 req/s
#   write 0.45 / read 0.25 S1 search 400 req/s   S2 booking  800 req/s
#   write 0.5 / read 0.2   S1 search 200 req/s   S2 booking 1200 req/s
# Neither pool can spare CPU: what one gains the other loses, and below 0.3 per replica the read pool
# saturates on per-request JVM work even with the cache. 0.4 / 0.3 is the only split that is not worse on
# both paths, so it stays the default. PERF_BACKEND_CPUS and PERF_BACKEND_READ_CPUS override the split for
# experiments; never set them for a reported measurement.
BACKEND_CPUS="${PERF_BACKEND_CPUS:-0.4}"
BACKEND_READ_CPUS="${PERF_BACKEND_READ_CPUS:-0.3}"

# "<service> <cpus>" per line: the CPU limit each slow-starting service (the JVMs and RabbitMQ) is measured with. Each tier has the same
# total in every current target (gateways 1.0, backends 1.4); see compose.current.yaml.
measured_cpus() {
    case "$TARGET" in
        init) ;;
        current-pooled)
            printf '%s\n' "gateway 1.0" "backend 0.7" "worker 0.1" "rabbitmq 0.2" ;;
        *)
            printf '%s\n' "gateway 0.5" "gateway-2 0.5" "backend $BACKEND_CPUS" "backend-read $BACKEND_READ_CPUS" \
                "worker 0.1" "rabbitmq 0.2" ;;
    esac
}

JVM_CPUS_STARTUP="1.0"

# The JVM services cannot start within their health checks on the small limits of the budget: they
# start with JVM_CPUS_STARTUP and are throttled to their measured limits as soon as they are healthy.
# $1: "startup" or "measured".
set_jvm_cpus() {
    local mode=$1 service cpus id
    measured_cpus | while read -r service cpus; do
        [[ "$mode" == startup ]] && cpus="$JVM_CPUS_STARTUP"
        for id in $(compose ps -a -q "$service"); do
            docker update --cpus "$cpus" "$id" >/dev/null
        done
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
    set_jvm_cpus measured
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
    set_jvm_cpus startup
    # shellcheck disable=SC2046
    compose up -d --wait --wait-timeout 300 $(app_services) >&2
    set_jvm_cpus measured
    wait_for_api
}

cmd_up() {
    cmd_up_empty
    load_snapshot
    cmd_check_seats >/dev/null
    log "ready at $(base_url)"
}

cmd_reset() {
    # Only the backend pools are restarted: the worker is on no measured path. Dropping the database
    # closes its connections; its pool reconnects by itself.
    # shellcheck disable=SC2046
    compose stop $(backend_services) >&2
    run_psql postgres -c "DROP DATABASE IF EXISTS $APP_DB WITH (FORCE)"
    run_psql postgres -c "CREATE DATABASE $APP_DB TEMPLATE $TEMPLATE_DB"
    if [[ "$TARGET" != init ]]; then
        compose exec -T redis-app sh -c 'redis-cli --no-auth-warning FLUSHALL' >/dev/null
    fi
    set_jvm_cpus startup
    # shellcheck disable=SC2046
    compose up -d --wait --wait-timeout 300 $(backend_services) >&2
    set_jvm_cpus measured
    wait_for_api
}

# "<container>=<cpus>" for every container of the stack: the limits in force right now.
cmd_cpu_limits() {
    local id
    for id in $(compose ps -q); do
        docker inspect -f '{{.Name}}={{.HostConfig.NanoCpus}}' "$id"
    done | sed -e 's#^/##' | awk -F= '{printf "%s=%.2f\n", $1, $2 / 1000000000}' | sort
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
    cpu-limits)  cmd_cpu_limits ;;
    cpus)        set_jvm_cpus "${3:?startup or measured}" ;;
    url)         base_url ;;
    psql)        run_psql "${3:-$APP_DB}" -At ;;
    dump)        compose exec -T postgres pg_dump -U "$DB_USER" -d "$APP_DB" -Fc --data-only \
                     --exclude-table=flyway_schema_history ;;
    down)        compose down -v --remove-orphans >&2 ;;
    *) echo "unknown command: $COMMAND" >&2; exit 2 ;;
esac
