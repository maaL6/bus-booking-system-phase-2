#!/usr/bin/env bash
set -euo pipefail

# Logical PostgreSQL backup with integrity verification (.dump + .sha256) and retention pruning.
# Supports both Docker Compose (default) and native PostgreSQL (--native, e.g. Kaggle/host).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
BACKUP_DIR="${BACKUP_DIR:-$ROOT_DIR/backups/postgres}"
KEEP_COUNT="${BACKUP_KEEP_COUNT:-7}"
DB_NAME="${DB_NAME:-busbooking_dev_fresh}"
DB_USER="${DB_USER:-busbooking_user}"
NATIVE_MODE=false

while [[ $# -gt 0 ]]; do
    case "$1" in
        --native) NATIVE_MODE=true; shift ;;
        --out-dir) BACKUP_DIR="${2:?missing dir}"; shift 2 ;;
        --db) DB_NAME="${2:?missing db}"; shift 2 ;;
        --user) DB_USER="${2:?missing user}"; shift 2 ;;
        --keep) KEEP_COUNT="${2:?missing keep count}"; shift 2 ;;
        *) echo "usage: $0 [--native] [--out-dir DIR] [--db DB] [--user USER] [--keep N]" >&2; exit 2 ;;
    esac
done

mkdir -p "$BACKUP_DIR"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
DUMP_FILE="$BACKUP_DIR/${DB_NAME}-${STAMP}.dump"
SUM_FILE="${DUMP_FILE}.sha256"

if [[ "$NATIVE_MODE" == true ]]; then
    PGHOST="${PGHOST:-127.0.0.1}"
    PGPORT="${PGPORT:-5432}"
    export PGHOST PGPORT
    pg_dump -U "$DB_USER" -d "$DB_NAME" -Fc --no-owner --no-acl -f "$DUMP_FILE"
    pg_restore --list "$DUMP_FILE" >/dev/null
else
    ENV_FILE="${ENV_FILE:-$ROOT_DIR/.env}"
    COMPOSE_ARGS=(-f "$ROOT_DIR/compose.yaml")
    [[ -f "$ENV_FILE" ]] && COMPOSE_ARGS+=(--env-file "$ENV_FILE")
    docker compose "${COMPOSE_ARGS[@]}" exec -T postgres \
        pg_dump -U "$DB_USER" -d "$DB_NAME" -Fc --no-owner --no-acl > "$DUMP_FILE"
    docker compose "${COMPOSE_ARGS[@]}" exec -T postgres \
        pg_restore --list < "$DUMP_FILE" >/dev/null
fi

if command -v sha256sum >/dev/null 2>&1; then
    (cd "$BACKUP_DIR" && sha256sum "$(basename "$DUMP_FILE")" > "$(basename "$SUM_FILE")")
else
    (cd "$BACKUP_DIR" && shasum -a 256 "$(basename "$DUMP_FILE")" > "$(basename "$SUM_FILE")")
fi

# Prune older dumps beyond KEEP_COUNT
mapfile -t DUMPS < <(ls -1t "$BACKUP_DIR/${DB_NAME}-"*.dump 2>/dev/null || true)
if (( ${#DUMPS[@]} > KEEP_COUNT )); then
    for old in "${DUMPS[@]:KEEP_COUNT}"; do
        rm -f "$old" "${old}.sha256"
    done
fi

echo "Backup OK: $DUMP_FILE ($(wc -c < "$DUMP_FILE") bytes)"
