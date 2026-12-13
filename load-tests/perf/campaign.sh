#!/usr/bin/env bash
# Official measurement campaign: every target x scenario x repetition, one target stack at a time.
#
# Usage: load-tests/perf/campaign.sh <results-set> <repetitions> <target>... -- <scenario>...
#   e.g. load-tests/perf/campaign.sh results-topology 3 init current current-pooled -- s1 s2 s3 s4
# Builds each target, brings it up, refreshes the k6 fixtures with the first target only if they are not
# from today (every target must be measured with the same fixtures, so later targets never refresh), runs every scenario for repetition 1, then 2, ... (run.sh resets the data before each run and
# waits for a quiet host), and takes the stack down. S2 uses 30 s steps (see docs/phase2Results/performance.md).
# A failed run is logged and the campaign goes on; the summary script skips runs without a summary.
set -euo pipefail

PERF_DIR="$(cd "$(dirname "$0")" && pwd)"
RESULTS_SET="${1:?results set}"; REPS="${2:?repetitions}"; shift 2
TARGETS=(); SCENARIOS=()
while [[ $# -gt 0 && "$1" != -- ]]; do TARGETS+=("$1"); shift; done
[[ "${1:-}" == -- ]] && shift
SCENARIOS=("$@")
[[ ${#TARGETS[@]} -gt 0 && ${#SCENARIOS[@]} -gt 0 ]] || { echo "usage: $0 <set> <reps> <target>... -- <scenario>..." >&2; exit 2; }

log() { echo "[campaign $(date '+%Y-%m-%d %H:%M:%S')] $*" >&2; }

fixtures_fresh() {
    local meta="$PERF_DIR/.work/fixtures/meta.json"
    [[ -f "$meta" ]] && python3 -c 'import sys, datetime, zoneinfo
today = datetime.datetime.now(zoneinfo.ZoneInfo("Asia/Ho_Chi_Minh")).date()
sys.exit(0 if datetime.date.fromisoformat(sys.argv[1]) == today else 1)' "$(jq -r '.today' "$meta")"
}

FIRST=true
for target in "${TARGETS[@]}"; do
    log "$target: build"
    "$PERF_DIR/stack.sh" build "$target" > /dev/null
    log "$target: up"
    "$PERF_DIR/stack.sh" up "$target"
    if $FIRST && ! fixtures_fresh; then
        log "$target: refresh fixtures"
        "$PERF_DIR/dataset/refresh_fixtures.sh" "$target"
    fi
    for rep in $(seq 1 "$REPS"); do
        for scenario in "${SCENARIOS[@]}"; do
            step=60
            [[ "$scenario" == s2 ]] && step=30
            log "$target $scenario run$rep"
            if ! RESULTS_SET="$RESULTS_SET" STEP_SECONDS="$step" "$PERF_DIR/run.sh" "$target" "$scenario" "$rep" \
                    > "$PERF_DIR/.work/campaign-last.log" 2>&1; then
                log "$target $scenario run$rep FAILED (see $PERF_DIR/$RESULTS_SET/$target/$scenario/run$rep)"
                cp "$PERF_DIR/.work/campaign-last.log" "$PERF_DIR/$RESULTS_SET/$target/$scenario/run$rep/run.log" 2>/dev/null || true
            fi
        done
    done
    log "$target: down"
    "$PERF_DIR/stack.sh" down "$target"
    FIRST=false
done
log "done"
