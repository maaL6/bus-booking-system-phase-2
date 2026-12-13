#!/usr/bin/env bash
# Non-destructive availability and latency probe against a running BusBooking Gateway (or backend).
#
# Sends paced GET probes against /api/trips and /api/locations (default 4 req/s, well below the
# gateway's 20 req/s catalog rate limit), computes availability % and latency summary (min/avg/p95/max),
# and exits non-zero if availability is below MIN_AVAILABILITY or any 5xx/transport errors exceed budget.
#
# Usage:
#   scripts/smoke/availability-probe.sh [options]
#
# Options:
#   --url URL                 Base URL to probe (default: http://localhost:8080)
#   --duration SECONDS        Probe duration in seconds (default: 30)
#   --interval-ms MS          Delay between probes in milliseconds (default: 250)
#   --timeout SECONDS         Per-request curl timeout in seconds (default: 3)
#   --min-availability PCT    Minimum required 2xx availability percentage (default: 99.0)
#   --trip-id ID              Optional trip ID to also probe GET /api/trips/{id}
#   --compose-project NAME    Optional Compose project to verify gateway/backend health at start & end
set -euo pipefail

BASE_URL="http://localhost:8080"
DURATION=30
INTERVAL_MS=250
TIMEOUT_S=3
MIN_AVAIL="99.0"
TRIP_ID=""
COMPOSE_PROJECT_NAME=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --url)
            BASE_URL="${2:?--url requires a value}"
            shift 2
            ;;
        --duration)
            DURATION="${2:?--duration requires a value}"
            shift 2
            ;;
        --interval-ms)
            INTERVAL_MS="${2:?--interval-ms requires a value}"
            shift 2
            ;;
        --timeout)
            TIMEOUT_S="${2:?--timeout requires a value}"
            shift 2
            ;;
        --min-availability)
            MIN_AVAIL="${2:?--min-availability requires a value}"
            shift 2
            ;;
        --trip-id)
            TRIP_ID="${2:?--trip-id requires a value}"
            shift 2
            ;;
        --compose-project)
            COMPOSE_PROJECT_NAME="${2:?--compose-project requires a value}"
            shift 2
            ;;
        -h|--help)
            sed -n '2,18p' "$0"
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            exit 2
            ;;
    esac
done

BASE_URL="${BASE_URL%/}"
ENDPOINTS=("$BASE_URL/api/trips" "$BASE_URL/api/locations")
if [[ -n "$TRIP_ID" ]]; then
    ENDPOINTS+=("$BASE_URL/api/trips/$TRIP_ID")
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
LATENCIES_FILE="$TMP_DIR/latencies_ms.txt"
: > "$LATENCIES_FILE"

SLEEP_S="$(awk "BEGIN { printf \"%.3f\", $INTERVAL_MS / 1000.0 }")"

check_compose_health() {
    local phase=$1
    [[ -z "$COMPOSE_PROJECT_NAME" ]] && return 0
    local gw_health be_health
    gw_health="$(docker compose -p "$COMPOSE_PROJECT_NAME" exec -T gateway \
        curl -s --max-time 3 http://localhost:8081/actuator/health/readiness 2>/dev/null | tr -d '\r' || true)"
    be_health="$(docker compose -p "$COMPOSE_PROJECT_NAME" exec -T backend \
        curl -s --max-time 3 http://localhost:8085/actuator/health/readiness 2>/dev/null | tr -d '\r' || true)"
    echo "Health ($phase): gateway=${gw_health:-unreachable} backend=${be_health:-unreachable}"
    [[ "$gw_health" == *'"status":"UP"'* && "$be_health" == *'"status":"UP"'* ]]
}

echo "Probing $BASE_URL for ${DURATION}s (interval=${INTERVAL_MS}ms, timeout=${TIMEOUT_S}s, min_availability=${MIN_AVAIL}%)"

health_ok=true
check_compose_health "pre" || health_ok=false

total=0
ok_2xx=0
rate_429=0
err_5xx=0
err_conn=0
other_status=0

start_epoch=$(date +%s)
end_epoch=$((start_epoch + DURATION))
idx=0
ep_count=${#ENDPOINTS[@]}

while [[ $(date +%s) -lt $end_epoch ]]; do
    url="${ENDPOINTS[$((idx % ep_count))]}"
    idx=$((idx + 1))

    out="$(curl -s -o /dev/null -w '%{http_code} %{time_total}' --max-time "$TIMEOUT_S" "$url" || true)"
    code="${out%% *}"
    time_s="${out#* }"
    [[ -z "$code" ]] && code="000"
    [[ -z "$time_s" || "$time_s" == "$code" ]] && time_s="0"
    ms="$(awk "BEGIN { printf \"%.2f\", $time_s * 1000.0 }")"

    total=$((total + 1))
    printf '%s\n' "$ms" >> "$LATENCIES_FILE"

    if [[ "$code" =~ ^2[0-9]{2}$ ]]; then
        ok_2xx=$((ok_2xx + 1))
    elif [[ "$code" == "429" ]]; then
        rate_429=$((rate_429 + 1))
    elif [[ "$code" =~ ^5[0-9]{2}$ ]]; then
        err_5xx=$((err_5xx + 1))
        echo "  [WARN] $url -> HTTP $code (${ms} ms)"
    elif [[ "$code" == "000" ]]; then
        err_conn=$((err_conn + 1))
        echo "  [WARN] $url -> connection/timeout error (${ms} ms)"
    else
        other_status=$((other_status + 1))
        echo "  [WARN] $url -> HTTP $code (${ms} ms)"
    fi

    sleep "$SLEEP_S"
done

check_compose_health "post" || health_ok=false

if [[ $total -eq 0 ]]; then
    echo "FAIL  No probes executed"
    exit 1
fi

avail_pct="$(awk "BEGIN { printf \"%.2f\", ($ok_2xx * 100.0) / $total }")"
read -r min_ms avg_ms p95_ms max_ms < <(sort -n "$LATENCIES_FILE" | awk '
    { a[NR] = $1; sum += $1 }
    END {
        if (NR == 0) { print "0 0 0 0"; exit }
        p95_idx = int((NR * 95 + 99) / 100);
        if (p95_idx < 1) p95_idx = 1;
        if (p95_idx > NR) p95_idx = NR;
        printf "%.2f %.2f %.2f %.2f\n", a[1], sum / NR, a[p95_idx], a[NR]
    }')

echo ""
echo "---- Availability Summary ----"
echo "Total requests : $total"
echo "2xx OK         : $ok_2xx"
echo "429 Rate limit : $rate_429"
echo "5xx Errors     : $err_5xx"
echo "Conn/Timeout   : $err_conn"
echo "Other status   : $other_status"
echo "Availability   : ${avail_pct}% (target >= ${MIN_AVAIL}%)"
echo "Latency (ms)   : min=${min_ms} avg=${avg_ms} p95=${p95_ms} max=${max_ms}"

meets_slo="$(awk "BEGIN { print ($avail_pct >= $MIN_AVAIL) ? 1 : 0 }")"
if [[ "$meets_slo" == "1" ]] && $health_ok; then
    echo "PASS  Availability ${avail_pct}% meets target >= ${MIN_AVAIL}%"
    exit 0
else
    echo "FAIL  Availability ${avail_pct}% below target ${MIN_AVAIL}% or health check failed"
    exit 1
fi
