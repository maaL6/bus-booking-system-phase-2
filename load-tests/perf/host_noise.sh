#!/usr/bin/env bash
# Prints the CPU, in percent of one core, used by everything that competes with a measurement:
#   * host processes that are neither the load generator nor the Docker VM, and
#   * containers that do not belong to the load-test stack (they run inside the Docker VM, so the host's
#     process list only shows them as part of the VM).
# With --wait [limit] it first blocks until that number has stayed below the limit (default 300) for
# 3 minutes, so a measurement never starts while the machine is busy with something else.
# With --host-only it prints the first part alone (collect_stats.sh adds the containers itself).
set -uo pipefail

PERF_CONTAINERS='^(busbooking-perf-|busbooking-db$|busbooking-docker-mailpit$)'

host_processes() {
    # Match the command alone ($2...), not the whole line: "ps" prints "  12.3 k6", and a pattern anchored at
    # the line start never matched, so k6 itself used to be counted as noise.
    ps -Ao %cpu=,comm= | awk '{cmd = $0; sub(/^ *[0-9.]+ +/, "", cmd)}
        cmd !~ /(^|\/)k6$/ && cmd !~ /Virtualization|com\.docker|Docker/ {s += $1} END {printf "%.0f\n", s}'
}

other_containers() {
    docker stats --no-stream --format '{{.Name}} {{.CPUPerc}}' 2>/dev/null \
        | awk -v perf="$PERF_CONTAINERS" '$1 !~ perf {sub(/%/, "", $2); s += $2} END {printf "%.0f\n", s}'
}

sample() {
    echo $(( $(host_processes) + $(other_containers) ))
}

case "${1:-}" in
    --host-only)
        host_processes
        exit 0 ;;
    --wait)
        limit="${2:-300}"; quiet=0; announced=false
        while (( quiet < ${NOISE_QUIET_SAMPLES:-36} )); do
            now="$(sample)"
            if (( now < limit )); then
                quiet=$((quiet + 1))
            else
                quiet=0
                $announced || { echo "[noise] machine busy (${now} % of a core used by other processes and containers); waiting" >&2; announced=true; }
            fi
            sleep 3
        done ;;
esac
sample
