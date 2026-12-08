#!/usr/bin/env bash
# Re-exports the k6 fixtures from the pristine template database of a running stack, without rebuilding
# the dataset. The fixtures only name trips and search dates at least 2 days after the day of export, so
# they go stale on the second day after it; run.sh refuses to measure with stale fixtures.
#
# Usage: load-tests/perf/dataset/refresh_fixtures.sh <target>      (after: stack.sh up <target>)
set -euo pipefail

PERF_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FIXTURES="$PERF_DIR/.work/fixtures"
TARGET="${1:?target}"
mkdir -p "$FIXTURES"

"$PERF_DIR/stack.sh" psql "$TARGET" bb_template < "$PERF_DIR/dataset/export_fixtures.sql" > "$FIXTURES/all.json"
jq -e '(.meta.bookableTripIds | length) == 20000 and (.meta.contentionTripIds | length) == 5' \
    "$FIXTURES/all.json" > /dev/null || { echo "[fixtures] the dataset no longer has enough future trips; rebuild the snapshot" >&2; exit 1; }
jq -c '.routes' "$FIXTURES/all.json" > "$FIXTURES/routes.json"
jq -c '.users'  "$FIXTURES/all.json" > "$FIXTURES/users.json"
jq -c '.meta'   "$FIXTURES/all.json" > "$FIXTURES/meta.json"
rm -f "$FIXTURES/all.json"
echo "[fixtures] exported for $(jq -r '.today' "$FIXTURES/meta.json")" >&2
