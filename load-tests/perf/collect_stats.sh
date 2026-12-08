#!/usr/bin/env bash
# Samples CPU and memory of every container of the load-test stack, and of the k6 process, about every
# 2 s until <out-dir>/.stop-stats appears. Output: <out-dir>/stats.csv (timestamp,name,cpu_percent,memory).
# cpu_percent is "percent of one core" for both containers (docker stats) and k6 (ps).
# The row "host-other" is the CPU of everything else on the machine: host processes other than k6 and
# the Docker VM, plus containers that are not part of the stack. That work competes with the
# measurement; summarize.py discards a run where it is high.
set -uo pipefail

OUT_DIR="${1:?usage: collect_stats.sh <out-dir>}"
CSV="$OUT_DIR/stats.csv"
PERF_CONTAINERS='^(busbooking-perf-|busbooking-db$|busbooking-docker-mailpit$)'
echo "timestamp,name,cpu_percent,memory" > "$CSV"

while [[ ! -e "$OUT_DIR/.stop-stats" ]]; do
    now="$(date +%s)"
    all="$(docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' 2>/dev/null \
        | sed -e 's/%//' -e 's# / .*$##')"
    printf '%s\n' "$all" | awk -F, -v perf="$PERF_CONTAINERS" -v now="$now" \
        '$1 ~ perf {print now "," $0}' >> "$CSV"
    foreign="$(printf '%s\n' "$all" | awk -F, -v perf="$PERF_CONTAINERS" \
        'NF >= 2 && $1 !~ perf {s += $2} END {printf "%.0f", s}')"
    k6_pid="$(pgrep -x k6 | head -n 1 || true)"
    if [[ -n "$k6_pid" ]]; then
        ps -o %cpu=,rss= -p "$k6_pid" 2>/dev/null \
            | awk -v now="$now" '{printf "%s,k6,%s,%sKiB\n", now, $1, $2}' >> "$CSV"
    fi
    "$(dirname "$0")/host_noise.sh" --host-only \
        | awk -v now="$now" -v foreign="${foreign:-0}" '{printf "%s,host-other,%s,0KiB\n", now, $1 + foreign}' >> "$CSV"
    sleep 1
done
rm -f "$OUT_DIR/.stop-stats"
