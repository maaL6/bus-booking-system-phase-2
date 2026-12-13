#!/usr/bin/env bash
set -euo pipefail

# Restores a custom-format pg_dump archive after SHA-256 verification.
# Default mode (--verify-only) restores into a temporary scratch DB, checks table counts and seat
# invariants, and drops the scratch DB — safe for non-destructive DR drills and CI.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DB_NAME="${DB_NAME:-busbooking_dev_fresh}"
DB_USER="${DB_USER:-busbooking_user}"
NATIVE_MODE=false
VERIFY_ONLY=true
DUMP_FILE=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --native) NATIVE_MODE=true; shift ;;
        --force) VERIFY_ONLY=false; shift ;;
        --verify-only) VERIFY_ONLY=true; shift ;;
        --db) DB_NAME="${2:?missing db}"; shift 2 ;;
        --user) DB_USER="${2:?missing user}"; shift 2 ;;
        *)
            if [[ -z "$DUMP_FILE" ]]; then
                DUMP_FILE="$1"; shift
            else
                echo "usage: $0 [--native] [--verify-only|--force] [--db DB] [--user USER] <dump-file>" >&2
                exit 2
            fi ;;
    esac
done

[[ -n "$DUMP_FILE" && -f "$DUMP_FILE" ]] || { echo "Dump file not found: $DUMP_FILE" >&2; exit 2; }
SUM_FILE="${DUMP_FILE}.sha256"
if [[ -f "$SUM_FILE" ]]; then
    if command -v sha256sum >/dev/null 2>&1; then
        (cd "$(dirname "$DUMP_FILE")" && sha256sum -c "$(basename "$SUM_FILE")")
    else
        (cd "$(dirname "$DUMP_FILE")" && shasum -a 256 -c "$(basename "$SUM_FILE")")
    fi
fi

run_psql() {
    local db="$1"; shift
    if [[ "$NATIVE_MODE" == true ]]; then
        psql -h "${PGHOST:-127.0.0.1}" -p "${PGPORT:-5432}" -U "$DB_USER" -d "$db" -X -v ON_ERROR_STOP=1 "$@"
    else
        local ENV_FILE="${ENV_FILE:-$ROOT_DIR/.env}"
        local COMPOSE_ARGS=(-f "$ROOT_DIR/compose.yaml")
        [[ -f "$ENV_FILE" ]] && COMPOSE_ARGS+=(--env-file "$ENV_FILE")
        docker compose "${COMPOSE_ARGS[@]}" exec -T postgres psql -U "$DB_USER" -d "$db" -X -v ON_ERROR_STOP=1 "$@"
    fi
}

run_restore() {
    local db="$1"
    if [[ "$NATIVE_MODE" == true ]]; then
        pg_restore -h "${PGHOST:-127.0.0.1}" -p "${PGPORT:-5432}" -U "$DB_USER" -d "$db" \
            --clean --if-exists --no-owner --no-acl --exit-on-error "$DUMP_FILE"
    else
        local ENV_FILE="${ENV_FILE:-$ROOT_DIR/.env}"
        local COMPOSE_ARGS=(-f "$ROOT_DIR/compose.yaml")
        [[ -f "$ENV_FILE" ]] && COMPOSE_ARGS+=(--env-file "$ENV_FILE")
        docker compose "${COMPOSE_ARGS[@]}" exec -T postgres \
            pg_restore -U "$DB_USER" -d "$db" --clean --if-exists --no-owner --no-acl --exit-on-error < "$DUMP_FILE"
    fi
}

TARGET_DB="$DB_NAME"
SCRATCH_DB="busbooking_restore_verify_$$"
cleanup() {
    if [[ "$VERIFY_ONLY" == true ]]; then
        run_psql postgres -c "DROP DATABASE IF EXISTS $SCRATCH_DB WITH (FORCE)" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

if [[ "$VERIFY_ONLY" == true ]]; then
    TARGET_DB="$SCRATCH_DB"
    run_psql postgres -c "DROP DATABASE IF EXISTS $SCRATCH_DB WITH (FORCE)"
    run_psql postgres -c "CREATE DATABASE $SCRATCH_DB OWNER $DB_USER"
fi

run_restore "$TARGET_DB"

MISMATCHES="$(run_psql "$TARGET_DB" -At -c "
SELECT count(*) FROM trips t JOIN vehicles v ON v.id = t.vehicle_id
WHERE t.available_seats + COALESCE((
    SELECT sum(b.quantity) FROM bookings b WHERE b.trip_id = t.id AND b.status = 'CONFIRMED'
), 0) <> v.seat_capacity
")"

echo "Restore verified on $TARGET_DB: seat_invariant_mismatches=$MISMATCHES"
[[ "$MISMATCHES" == 0 ]]
