#!/usr/bin/env bash
set -euo pipefail

# Lightweight primary watchdog + automatic standby promotion (leader election for 2-node cluster).
# Promotes standby via pg_promote() after FAILURE_THRESHOLD consecutive failed healthchecks on primary.

PRIMARY_HOST="${PG_PRIMARY_HOST:-postgres}"
STANDBY_HOST="${PG_STANDBY_HOST:-postgres-standby}"
PG_PORT="${PG_PORT:-5432}"
PG_USER="${POSTGRES_USER:-busbooking_user}"
PG_DB="${POSTGRES_DB:-busbooking_dev_fresh}"
export PGPASSWORD="${DB_PASSWORD:?DB_PASSWORD_required}"

FAILURE_THRESHOLD="${PG_FAILOVER_FAILURES:-3}"
POLL_INTERVAL="${PG_FAILOVER_POLL_SECONDS:-2}"

failures=0
promoted=false

echo "pg-failover-watcher started (primary=$PRIMARY_HOST standby=$STANDBY_HOST threshold=$FAILURE_THRESHOLD)"

while true; do
    if [[ "$promoted" == true ]]; then
        sleep "$POLL_INTERVAL"
        continue
    fi

    if pg_isready -h "$PRIMARY_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DB" -t 2 >/dev/null 2>&1; then
        failures=0
    else
        failures=$((failures + 1))
        echo "Primary $PRIMARY_HOST healthcheck failed ($failures/$FAILURE_THRESHOLD)"
        if (( failures >= FAILURE_THRESHOLD )); then
            in_recovery="$(psql -h "$STANDBY_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DB" -At -c "SELECT pg_is_in_recovery();" 2>/dev/null || true)"
            if [[ "$in_recovery" == "t" ]]; then
                echo "Promoting standby $STANDBY_HOST to primary..."
                if psql -h "$STANDBY_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DB" -At -c "SELECT pg_promote(wait => true);" >/dev/null; then
                    echo "Failover complete: $STANDBY_HOST is now primary"
                    promoted=true
                fi
            elif [[ "$in_recovery" == "f" ]]; then
                echo "Standby $STANDBY_HOST is already primary"
                promoted=true
            fi
        fi
    fi
    sleep "$POLL_INTERVAL"
done
