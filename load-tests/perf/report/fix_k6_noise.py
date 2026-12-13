"""One-off correction of the "host-other" CPU samples taken before host_noise.sh stopped counting k6.

Until 2026-12-13 (epoch 1797109136) host_noise.sh matched the k6 process against the whole "ps" line
("  12.3 k6"), so the load generator itself was counted as noise. stats.csv also has a separate "k6" row
sampled in the same loop iteration, so for every sample older than the cutoff the true value is
host-other - k6 (never below 0). The original file is kept as stats.uncorrected.csv and the manifest's
hostOtherCpu is recomputed; runs already corrected are left alone.

    python3 load-tests/perf/report/fix_k6_noise.py <raw-results-dir> [cutoff-epoch]
"""

import csv
import json
import statistics
import sys
from pathlib import Path

DEFAULT_CUTOFF = 1797109136


def correct(run_dir, cutoff):
    stats = run_dir / "stats.csv"
    original = run_dir / "stats.uncorrected.csv"
    if original.exists() or not stats.exists():
        return False
    with stats.open() as handle:
        rows = list(csv.DictReader(handle))
    k6 = {row["timestamp"]: float(row["cpu_percent"]) for row in rows if row["name"] == "k6"}
    changed = False
    for row in rows:
        if row["name"] == "host-other" and int(row["timestamp"]) < cutoff:
            fixed = max(0.0, float(row["cpu_percent"]) - k6.get(row["timestamp"], 0.0))
            if fixed != float(row["cpu_percent"]):
                row["cpu_percent"] = f"{fixed:.1f}"
                changed = True
    if not changed:
        return False
    stats.rename(original)
    with stats.open("w", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=["timestamp", "name", "cpu_percent", "memory"])
        writer.writeheader()
        writer.writerows(rows)
    manifest_path = run_dir / "manifest.json"
    manifest = json.loads(manifest_path.read_text())
    other = [float(row["cpu_percent"]) for row in rows if row["name"] == "host-other"]
    manifest["hostOtherCpuUncorrected"] = manifest.get("hostOtherCpu")
    manifest["hostOtherCpu"] = round(statistics.mean(other)) if other else 0
    manifest["hostOtherCorrection"] = f"k6 subtracted from host-other samples before epoch {cutoff}"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    return True


def main():
    raw = Path(sys.argv[1])
    cutoff = int(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_CUTOFF
    for manifest in sorted(raw.glob("*/*/run*/manifest.json")):
        run_dir = manifest.parent
        if correct(run_dir, cutoff):
            data = json.loads(manifest.read_text())
            print(f"{run_dir}: host-other {data['hostOtherCpuUncorrected']} -> {data['hostOtherCpu']} % of a core")


if __name__ == "__main__":
    main()
