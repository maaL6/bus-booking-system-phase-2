#!/usr/bin/env bash
# One measurement: reset the data, warm up, run one k6 scenario while sampling resources, check the
# seat counters after a write scenario, and write a manifest.
#
# Usage: load-tests/perf/run.sh <target> <scenario> <run-number>
#   target    init | current | current-nocache | current-pooled   (the stack must already be up: stack.sh up <target>)
#   scenario  s0 | s1 | s1b | s2 | s3 | s4
# Optional environment: RATES="50,100" (override the load steps), STEP_SECONDS, WARMUP_SECONDS,
# HOST_NOISE_LIMIT (default 300; the run waits until other host processes use less CPU than this),
# RESULTS_SET (default results-raw: the directory under load-tests/perf that receives the results).
# Results: load-tests/perf/<RESULTS_SET>/<target>/<scenario>/run<N>/{summary.json,stats.csv,manifest.json,k6.log}
set -euo pipefail

PERF_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$PERF_DIR/../.." && pwd)"
STACK="$PERF_DIR/stack.sh"
TARGET="${1:?target}"; SCENARIO="${2:?scenario}"; RUN="${3:?run number}"

case "$SCENARIO" in
    s0)  SCRIPT=s0_low_load.js;           WARM=true;  WRITES=false ;;
    s1)  SCRIPT=s1_search_saturation.js;  WARM=true;  WRITES=false ;;
    s1b) SCRIPT=s1b_unbounded_list.js;    WARM=false; WRITES=false ;;
    s2)  SCRIPT=s2_booking_saturation.js; WARM=true;  WRITES=true ;;
    s3)  SCRIPT=s3_seat_contention.js;    WARM=false; WRITES=true ;;
    s4)  SCRIPT=s4_mixed_surge.js;        WARM=true;  WRITES=true ;;
    *) echo "unknown scenario: $SCENARIO" >&2; exit 2 ;;
esac

OUT_DIR="$PERF_DIR/${RESULTS_SET:-results-raw}/$TARGET/$SCENARIO/run$RUN"
rm -rf "$OUT_DIR"; mkdir -p "$OUT_DIR"
export TARGET
export BASE_URL; BASE_URL="$("$STACK" url "$TARGET")"
export FIXTURES_DIR="$PERF_DIR/.work/fixtures"
export OUT_DIR

# The fixtures name trips and dates from 2 days after their export day onwards. Later than the day after
# the export, some of those trips have departed: the current code rejects bookings on them (400) and
# returns less for a search on a past date, while the init code does neither.
FIXTURES_DAY="$(jq -r '.today' "$FIXTURES_DIR/meta.json")"
if ! python3 -c 'import sys, datetime, zoneinfo
exported = datetime.date.fromisoformat(sys.argv[1])
today = datetime.datetime.now(zoneinfo.ZoneInfo("Asia/Ho_Chi_Minh")).date()
sys.exit(0 if today <= exported + datetime.timedelta(days=1) else 1)' "$FIXTURES_DAY"; then
    echo "[run] fixtures exported on $FIXTURES_DAY are stale; run dataset/refresh_fixtures.sh $TARGET" >&2
    exit 3
fi

"$PERF_DIR/host_noise.sh" --wait "${HOST_NOISE_LIMIT:-300}" > /dev/null
echo "[run] $TARGET $SCENARIO run$RUN: reset" >&2
"$STACK" reset "$TARGET"

if $WARM; then
    # The JVMs were just restarted. With their measured CPU limits (as low as 0.3 CPU) the JIT compiler
    # alone keeps them at the limit for minutes, and the first load steps would measure compilation, not
    # the system. They warm up with the start-up allowance and get their measured limits back before
    # anything is measured. (No effect on init: its limits never change.)
    echo "[run] warm-up" >&2
    "$STACK" cpus "$TARGET" startup
    WARMUP=1 k6 run --quiet "$PERF_DIR/k6/$SCRIPT" > "$OUT_DIR/warmup.log" 2>&1 || true
    "$STACK" cpus "$TARGET" measured
    sleep 5
fi

"$PERF_DIR/collect_stats.sh" "$OUT_DIR" &
STATS_PID=$!
STARTED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "[run] measuring" >&2
K6_EXIT=0
k6 run --quiet "$PERF_DIR/k6/$SCRIPT" > "$OUT_DIR/k6.log" 2>&1 || K6_EXIT=$?
touch "$OUT_DIR/.stop-stats"
wait "$STATS_PID" 2>/dev/null || true

SEAT_VIOLATIONS=null
if $WRITES; then
    SEAT_VIOLATIONS="$("$STACK" check-seats "$TARGET" || true)"
fi

if [[ "$TARGET" == init ]]; then
    IMAGES="$(docker image inspect --format '{{.Id}}' busbooking-backend:init)"
else
    IMAGES="$(docker image inspect --format '{{.Id}}' busbooking-perf-backend busbooking-perf-gateway | tr '\n' ' ')"
fi
jq -n --arg target "$TARGET" --arg scenario "$SCENARIO" --argjson run "$RUN" --arg startedAt "$STARTED" \
      --arg commit "$(git -C "$ROOT_DIR" rev-parse HEAD)" --arg images "$IMAGES" \
      --arg dirtyDiff "$(cd "$ROOT_DIR" && { git diff HEAD -- src gateway/src load-tests/perf; git ls-files --others --exclude-standard -- src gateway/src | sort | xargs cat 2>/dev/null; } | shasum -a 256 | cut -d' ' -f1)" \
      --arg scriptSha "$(cat "$PERF_DIR/k6/$SCRIPT" "$PERF_DIR"/k6/lib/*.js | shasum -a 256 | cut -d' ' -f1)" \
      --arg k6 "$(k6 version | head -n 1)" --arg docker "$(docker version --format '{{.Server.Version}}')" \
      --arg fixturesDay "$FIXTURES_DAY" --argjson hostOtherCpu "$(awk -F, '$2 == "host-other" {s += $3; n++} END {printf "%.0f", n ? s / n : 0}' "$OUT_DIR/stats.csv")" \
      --arg cpuLimits "$("$STACK" cpu-limits "$TARGET" | tr '\n' ' ')" \
      --argjson k6Exit "$K6_EXIT" --argjson stepSeconds "${STEP_SECONDS:-60}" --argjson seatViolations "${SEAT_VIOLATIONS:-null}" \
      --slurpfile snapshot "$PERF_DIR/.work/snapshot.manifest.json" \
      '{target: $target, scenario: $scenario, run: $run, startedAt: $startedAt, harnessCommit: $commit,
        uncommittedChangesSha256: (if $dirtyDiff == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" then null else $dirtyDiff end),
        images: ($images | split(" ") | map(select(. != ""))), scriptSha256: $scriptSha, k6: $k6,
        docker: $docker, k6Exit: $k6Exit,
        cpuLimits: ($cpuLimits | split(" ") | map(select(. != "") | split("=") | {key: .[0], value: (.[1] | tonumber)}) | from_entries), hostOtherCpu: $hostOtherCpu, fixturesDay: $fixturesDay, stepSeconds: $stepSeconds, seatViolations: $seatViolations,
        snapshotSha256: $snapshot[0].sha256, snapshotGeneratedAt: $snapshot[0].generatedAt}' \
      > "$OUT_DIR/manifest.json"

cat "$OUT_DIR/k6.log" | tail -n 30
echo "[run] done: k6 exit $K6_EXIT, seat violations $SEAT_VIOLATIONS -> $OUT_DIR" >&2
