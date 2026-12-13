#!/usr/bin/env bash
set -euo pipefail

# Entrypoint for the streaming hot standby replica.
# Clones primary via pg_basebackup on first start, then launches postgres in hot standby mode.

PGDATA="${PGDATA:-/var/lib/postgresql/data}"
PRIMARY_HOST="${PG_PRIMARY_HOST:-postgres}"
PRIMARY_PORT="${PG_PRIMARY_PORT:-5432}"
REPLICATOR_USER="${PG_REPLICATOR_USER:-replicator}"
export PGPASSWORD="${PG_REPLICATOR_PASSWORD:?PG_REPLICATOR_PASSWORD_required}"

if [[ ! -s "$PGDATA/PG_VERSION" ]]; then
    echo "Initializing standby from $PRIMARY_HOST:$PRIMARY_PORT..."
    until pg_isready -h "$PRIMARY_HOST" -p "$PRIMARY_PORT" -t 2 >/dev/null 2>&1; do
        sleep 1
    done
    rm -rf "${PGDATA:?}"/*
    pg_basebackup -h "$PRIMARY_HOST" -p "$PRIMARY_PORT" -U "$REPLICATOR_USER" \
        -D "$PGDATA" -Fp -Xs -P -R
    chmod 0700 "$PGDATA"
fi

exec docker-entrypoint.sh postgres -c hot_standby=on -c max_connections="${PG_MAX_CONNECTIONS:-300}"
