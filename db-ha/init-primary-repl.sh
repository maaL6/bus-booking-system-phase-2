#!/usr/bin/env bash
set -euo pipefail

# Runs inside docker-entrypoint-initdb.d on primary first boot.
# Creates the replication role and enables streaming replication in postgresql.conf + pg_hba.conf.

REPLICATOR_USER="${PG_REPLICATOR_USER:-replicator}"
REPLICATOR_PASSWORD="${PG_REPLICATOR_PASSWORD:?PG_REPLICATOR_PASSWORD_required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<-EOSQL
    DO \$\$
    BEGIN
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$REPLICATOR_USER') THEN
            EXECUTE format('CREATE ROLE %I WITH REPLICATION LOGIN PASSWORD %L', '$REPLICATOR_USER', '$REPLICATOR_PASSWORD');
        END IF;
    END
    \$\$;
EOSQL

cat >> "$PGDATA/postgresql.conf" <<'EOF'
wal_level = replica
max_wal_senders = 10
max_replication_slots = 10
hot_standby = on
wal_keep_size = 256MB
EOF

echo "host replication $REPLICATOR_USER all scram-sha-256" >> "$PGDATA/pg_hba.conf"
