#!/usr/bin/env bash
# Samples CPU and memory of every container of the load-test stack, and of the k6 process, about every
# 2 s until <out-dir>/.stop-stats appears. Output: <out-dir>/stats.csv (timestamp,name,cpu_percent,memory).
# cpu_percent is "percent of one core" for both containers (docker stats) and k6 (ps).
set -uo pipefail

OUT_DIR="${1:?usage: collect_stats.sh <out-dir>}"
CSV="$OUT_DIR/stats.csv"
echo "timestamp,name,cpu_percent,memory" > "$CSV"

while [[ ! -e "$OUT_DIR/.stop-stats" ]]; do
    now="$(date +%s)"
    ids="$(docker ps -q --filter label=com.docker.compose.project=busbooking-perf)"
    if [[ -n "$ids" ]]; then
        # shellcheck disable=SC2086
        docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' $ids 2>/dev/null \
            | sed -e 's/%//' -e 's# / .*$##' -e "s/^/$now,/" >> "$CSV"
    fi
    k6_pid="$(pgrep -x k6 | head -n 1 || true)"
    if [[ -n "$k6_pid" ]]; then
        ps -o %cpu=,rss= -p "$k6_pid" 2>/dev/null \
            | awk -v now="$now" '{printf "%s,k6,%s,%sKiB\n", now, $1, $2}' >> "$CSV"
    fi
    sleep 1
done
rm -f "$OUT_DIR/.stop-stats"
