#!/usr/bin/env bash
# Builds the dataset both stacks are measured on: generates the large dataset on the init schema
# (Flyway V1-V16), dumps it data-only and exports the fixture lists for k6.
#
# The dump comes from the V16 schema, so it loads into init (V16) and into the current code (V19):
# V17-V19 only add indexes and new tables.
#
# The dataset depends on the day it is generated (trips are laid out around "today"): measure both
# stacks within 7 days of building it, or rebuild and measure both again.
set -euo pipefail

PERF_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ROOT_DIR="$(cd "$PERF_DIR/../.." && pwd)"
WORK_DIR="$PERF_DIR/.work"
STACK="$PERF_DIR/stack.sh"
mkdir -p "$WORK_DIR/fixtures"

"$STACK" build init
"$STACK" down init || true
"$STACK" up-empty init

echo "[snapshot] generating the dataset" >&2
"$STACK" psql init < "$ROOT_DIR/load-tests/datasets/generate_large_dataset.sql" >/dev/null

echo "[snapshot] dumping" >&2
"$STACK" dump init > "$WORK_DIR/snapshot.dump"

echo "[snapshot] exporting fixtures" >&2
"$STACK" psql init < "$PERF_DIR/dataset/export_fixtures.sql" > "$WORK_DIR/fixtures/all.json"
jq -c '.routes' "$WORK_DIR/fixtures/all.json" > "$WORK_DIR/fixtures/routes.json"
jq -c '.users'  "$WORK_DIR/fixtures/all.json" > "$WORK_DIR/fixtures/users.json"
jq -c '.meta'   "$WORK_DIR/fixtures/all.json" > "$WORK_DIR/fixtures/meta.json"

sha="$(shasum -a 256 "$WORK_DIR/snapshot.dump" | cut -d' ' -f1)"
jq -n --arg generatedAt "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --arg sha256 "$sha" \
      --slurpfile all "$WORK_DIR/fixtures/all.json" \
      '{generatedAt: $generatedAt, sha256: $sha256, counts: $all[0].counts,
        contentionSeats: $all[0].meta.contentionSeats,
        contentionTripIds: ($all[0].meta.contentionTripIds | length),
        bookableTripIds: ($all[0].meta.bookableTripIds | length),
        searchDates: ($all[0].meta.searchDates | length),
        routes: ($all[0].routes | length)}' > "$WORK_DIR/snapshot.manifest.json"
rm -f "$WORK_DIR/fixtures/all.json"
cat "$WORK_DIR/snapshot.manifest.json"

"$STACK" down init
