#!/usr/bin/env python3
"""Turns the raw results of run.sh into one CSV and one Markdown report.

    python3 load-tests/perf/report/summarize.py \
        --raw load-tests/perf/results-raw --out load-tests/results/phase2_before_after

Rules that keep the comparison honest:
  * latency percentiles come only from accepted responses (the lat_ok metric); the error rate is always
    reported next to them, so a fast failure cannot improve p95;
  * a load step that dropped iterations did not reach its offered rate and never counts towards capacity;
  * a run whose seat counters do not add up is invalid and is left out of the medians;
  * a run where the k6 process itself used a lot of CPU is flagged generator-limited;
  * a run during which other processes on the host used a lot of CPU is left out as well: they compete
    with the containers for cores, so its numbers describe the machine's load, not the system under test.
"""
import argparse
import csv
import json
import re
import statistics
from pathlib import Path

TARGETS = ["init", "current", "current-nocache", "current-pooled"]
SCENARIOS = ["s0", "s1", "s1b", "s2", "s3", "s4"]
# p95 objective (ms) used for the capacity verdict; scenarios without one have no capacity line.
SLO_P95_MS = {"s1": 300.0, "s2": 500.0}
MAX_ERROR_RATE = 0.01
# k6 CPU, in percent of one core, above which the generator is suspected of limiting the test.
K6_CPU_LIMIT = 800.0
# CPU of everything on the host that is neither k6 nor the Docker VM, in percent of one core, above
# which a run is discarded.
HOST_NOISE_LIMIT = 300.0
# "gateway" is the sum of every gateway instance; the two backend pools are reported apart.
SERVICES = ["postgres", "backend", "backend-read", "gateway", "edge-lb", "redis-app", "redis-edge", "rabbitmq",
            "worker", "k6"]


def parse_metric_key(key):
    match = re.fullmatch(r"([^{]+)\{(.*)\}", key)
    if not match:
        return key, {}
    tags = dict(part.split(":", 1) for part in match.group(2).split(",") if ":" in part)
    return match.group(1), tags


def _values(summary, name, scenario, kind):
    selector = f"scenario:{scenario}" + (f",kind:{kind}" if kind != "all" else "")
    return summary["metrics"].get(f"{name}{{{selector}}}", {}).get("values", {})


def step_rows(summary, step_seconds):
    """One row per (scenario step, kind); kind "all" is every request of the step together."""
    pairs = set()
    for key in summary["metrics"]:
        name, tags = parse_metric_key(key)
        if name == "req_total" and "scenario" in tags:
            pairs.add((tags["scenario"], tags.get("kind", "all")))
    rows = []
    for scenario, kind in sorted(pairs):
        total = _values(summary, "req_total", scenario, kind).get("count", 0)
        failed = _values(summary, "req_failed", scenario, kind).get("count", 0)
        latency = _values(summary, "lat_ok", scenario, kind)
        dropped = summary["metrics"].get(f"dropped_iterations{{scenario:{scenario}}}", {}) \
            .get("values", {}).get("count", 0)
        rate = re.fullmatch(r"step_(\d+)", scenario)
        rows.append({
            "step": scenario,
            "rate": int(rate.group(1)) if rate else None,
            "kind": kind,
            "total": total,
            "ok_rps": (total - failed) / step_seconds if step_seconds else None,
            "error_rate": failed / total if total else 0.0,
            "p50": latency.get("med"),
            "p95": latency.get("p(95)"),
            "p99": latency.get("p(99)"),
            "resp_bytes": _values(summary, "resp_bytes", scenario, kind).get("avg"),
            "dropped": dropped,
        })
    return rows


def capacity(steps, p95_slo_ms, max_error_rate):
    """Highest offered rate such that it and every lower step met the objective; None if none did."""
    best = None
    for item in sorted(steps, key=lambda s: s["rate"]):
        ok = (item["p95"] is not None and item["p95"] < p95_slo_ms
              and item["error_rate"] < max_error_rate and not item["dropped"])
        if not ok:
            break
        best = item["rate"]
    return best


def median_of_runs(values):
    present = [v for v in values if v is not None]
    if not present:
        return None, None, None
    return statistics.median(present), min(present), max(present)


def run_is_invalid(manifest):
    return bool(manifest.get("seatViolations"))


def to_mib(text):
    match = re.fullmatch(r"\s*([0-9.]+)\s*([KMG]i?B|B)\s*", text)
    if not match:
        return None
    factor = {"B": 1 / 1048576, "KiB": 1 / 1024, "KB": 1 / 1024, "MiB": 1, "MB": 1, "GiB": 1024, "GB": 1024}
    return float(match.group(1)) * factor[match.group(2)]


def service_of(container):
    if container == "k6":
        return "k6"
    if container == "busbooking-db":
        return "postgres"
    match = re.fullmatch(r"busbooking-perf-(.+)-\d+", container)
    service = match.group(1) if match else container
    return "gateway" if service == "gateway-2" else service


def resources(stats):
    """Per service: mean over time of the summed CPU of its replicas, and peak summed memory."""
    by_service = {}
    for row in stats:
        by_service.setdefault(service_of(row["name"]), {}).setdefault(row.get("t"), []).append(row)
    usage = {}
    for service, samples in by_service.items():
        cpu = [sum(r["cpu"] for r in rows) for rows in samples.values()]
        mem = [sum(r["mem_mib"] or 0 for r in rows) for rows in samples.values()]
        usage[service] = {"cpu_mean": statistics.mean(cpu), "cpu_max": max(cpu), "mem_peak_mib": max(mem)}
    return usage


def step_cpu(stats, rates, step_seconds):
    """Mean CPU per service during each load step. Steps are located from the end of the run (the last
    sample that still has a k6 row), because setup delays the first step by an unknown time."""
    k6_times = [row["t"] for row in stats if row["name"] == "k6"]
    if not k6_times or not rates:
        return {}
    end = max(k6_times) + 1
    start = end - len(rates) * step_seconds
    samples = {}
    for row in stats:
        index = (row["t"] - start) // step_seconds
        if row["t"] >= start and 0 <= index < len(rates):
            samples.setdefault(rates[index], {}).setdefault(service_of(row["name"]), {}) \
                .setdefault(row["t"], []).append(row["cpu"])
    return {rate: {service: statistics.mean(sum(values) for values in by_time.values())
                   for service, by_time in services.items()}
            for rate, services in samples.items()}


def generator_limited(stats, cpu_limit=K6_CPU_LIMIT):
    k6 = [row["cpu"] for row in stats if row["name"] == "k6"]
    return bool(k6) and statistics.mean(k6) >= cpu_limit


def noisy_host(stats, cpu_limit=HOST_NOISE_LIMIT):
    other = [row["cpu"] for row in stats if row["name"] == "host-other"]
    return bool(other) and statistics.mean(other) >= cpu_limit


def read_stats(path):
    rows = []
    if not path.exists():
        return rows
    with path.open() as handle:
        for line in csv.DictReader(handle):
            try:
                rows.append({"t": int(line["timestamp"]), "name": line["name"],
                             "cpu": float(line["cpu_percent"]), "mem_mib": to_mib(line["memory"])})
            except (ValueError, KeyError, TypeError):
                continue
    return rows


def load_runs(raw):
    runs = []
    for manifest_path in sorted(raw.glob("*/*/run*/manifest.json")):
        directory = manifest_path.parent
        summary_path = directory / "summary.json"
        if not summary_path.exists():
            continue
        manifest = json.loads(manifest_path.read_text())
        stats = read_stats(directory / "stats.csv")
        summary = json.loads(summary_path.read_text())
        runs.append({
            "target": manifest["target"], "scenario": manifest["scenario"], "run": manifest["run"],
            "manifest": manifest, "noisy": noisy_host(stats),
            "invalid": run_is_invalid(manifest) or noisy_host(stats),
            "generator_limited": generator_limited(stats),
            "rows": step_rows(summary, manifest.get("stepSeconds", 60)),
            "resources": resources(stats),
            "step_cpu": step_cpu(stats, sorted({row["rate"] for row in step_rows(summary, 1) if row["rate"]}),
                                 manifest.get("stepSeconds", 60)),
            "counters": {name: summary["metrics"].get(name, {}).get("values", {}).get("count")
                         for name in ("booking_created", "booking_conflict", "booking_busy", "booking_error")},
            "rejected": {name[len("rejected_status_"):]: metric["values"]["count"]
                         for name, metric in summary["metrics"].items()
                         if name.startswith("rejected_status_") and metric["values"].get("count")},
        })
    return runs


def aggregate(runs):
    """Median/min/max over the valid runs of each (target, scenario, step, kind)."""
    groups = {}
    for run in runs:
        if run["invalid"]:
            continue
        for row in run["rows"]:
            groups.setdefault((run["target"], run["scenario"], row["step"], row["kind"]), []).append((run, row))
    result = []
    for (target, scenario, step, kind), items in groups.items():
        line = {"target": target, "scenario": scenario, "step": step, "kind": kind,
                "rate": items[0][1]["rate"], "runs": len(items),
                "dropped": max(row["dropped"] for _, row in items),
                "generator_limited": any(run["generator_limited"] for run, _ in items)}
        for field in ("ok_rps", "error_rate", "p50", "p95", "p99", "resp_bytes"):
            line[field], line[field + "_min"], line[field + "_max"] = median_of_runs(
                [row[field] for _, row in items])
        for service in SERVICES:
            cpu, _, _ = median_of_runs([run["resources"].get(service, {}).get("cpu_mean") for run, _ in items])
            mem, _, _ = median_of_runs([run["resources"].get(service, {}).get("mem_peak_mib") for run, _ in items])
            line[f"cpu_{service}"], line[f"mem_{service}"] = cpu, mem
        result.append(line)
    order = {name: i for i, name in enumerate(TARGETS)}
    result.sort(key=lambda l: (SCENARIOS.index(l["scenario"]) if l["scenario"] in SCENARIOS else 99,
                               l["rate"] or 0, l["step"], l["kind"], order.get(l["target"], 99)))
    return result


def _num(value, digits=1):
    return "–" if value is None else f"{value:.{digits}f}"


def write_csv(lines, path):
    if not lines:
        path.write_text("")
        return
    with path.open("w", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(lines[0].keys()))
        writer.writeheader()
        writer.writerows(lines)


def write_report(lines, runs, path):
    out = ["# Kết quả đo tải trước/sau Pha 2", "",
           "Sinh bởi `load-tests/perf/report/summarize.py`. Độ trễ chỉ tính trên phản hồi được chấp nhận; "
           "tỷ lệ lỗi đứng cạnh. Số trong ngoặc là nhỏ nhất–lớn nhất giữa các lần đo.", ""]
    for scenario in SCENARIOS:
        scoped = [l for l in lines if l["scenario"] == scenario]
        if not scoped:
            continue
        out += [f"## {scenario.upper()}", ""]
        slo = SLO_P95_MS.get(scenario)
        if slo:
            out += [f"Năng lực (nấc cao nhất đạt p95 < {slo:.0f} ms, lỗi < {MAX_ERROR_RATE:.0%}, không bỏ rơi request):", ""]
            for target in TARGETS:
                steps = [l for l in scoped if l["target"] == target and l["kind"] == "all" and l["rate"]]
                if steps:
                    value = capacity(steps, slo, MAX_ERROR_RATE)
                    out.append(f"- `{target}`: {'dưới nấc thấp nhất' if value is None else f'{value} req/s'}")
            out.append("")
        out += ["| Nấc | Loại request | Đích | Lần đo | req/s thành công | p50 ms | p95 ms | p99 ms | Lỗi | Phản hồi (byte) | Bỏ rơi | Ghi chú |",
                "|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|"]
        for l in scoped:
            note = "máy phát tải nghi bị nghẽn" if l["generator_limited"] else ""
            out.append(
                f"| {l['step']} | {l['kind']} | {l['target']} | {l['runs']} | {_num(l['ok_rps'])} | {_num(l['p50'])} "
                f"| {_num(l['p95'])} ({_num(l['p95_min'])}–{_num(l['p95_max'])}) | {_num(l['p99'])} "
                f"| {_num((l['error_rate'] or 0) * 100, 2)} % | {_num(l['resp_bytes'], 0)} | {l['dropped']:.0f} | {note} |")
        out.append("")
        out += ["CPU trung bình (% của một nhân) và RSS đỉnh (MiB) trong cả lần đo, theo service:", "",
                "| Đích | " + " | ".join(SERVICES) + " |", "|---|" + "---:|" * len(SERVICES)]
        for target in TARGETS:
            sample = next((l for l in scoped if l["target"] == target), None)
            if sample:
                cells = [f"{_num(sample[f'cpu_{svc}'], 0)} % / {_num(sample[f'mem_{svc}'], 0)}"
                         if sample[f"cpu_{svc}"] is not None else "–" for svc in SERVICES]
                out.append(f"| {target} | " + " | ".join(cells) + " |")
        out.append("")
        stepped = [r for r in runs if r["scenario"] == scenario and not r["invalid"] and r["step_cpu"]]
        if stepped:
            out += ["CPU trung bình theo nấc tải (% của một nhân, trung vị giữa các lần đo):", "",
                    "| Nấc | Đích | " + " | ".join(SERVICES[:-1]) + " |", "|---|---|" + "---:|" * (len(SERVICES) - 1)]
            for rate in sorted({rate for r in stepped for rate in r["step_cpu"]}):
                for target in TARGETS:
                    usage = [r["step_cpu"][rate] for r in stepped if r["target"] == target and rate in r["step_cpu"]]
                    if usage:
                        cells = []
                        for svc in SERVICES[:-1]:
                            value, _, _ = median_of_runs([u.get(svc) for u in usage])
                            cells.append("–" if value is None else f"{value:.0f} %")
                        out.append(f"| step_{rate} | {target} | " + " | ".join(cells) + " |")
            out.append("")
        booking = [r for r in runs if r["scenario"] == scenario and r["counters"]["booking_created"] is not None]
        if booking:
            out += ["| Đích | Lần | Đặt thành công | Hết ghế (409) | Bận, thử lại | Lỗi | Lệch bộ đếm ghế |",
                    "|---|---:|---:|---:|---:|---:|---:|"]
            for r in booking:
                c = r["counters"]
                out.append(f"| {r['target']} | {r['run']} | {_num(c['booking_created'], 0)} | {_num(c['booking_conflict'], 0)} "
                           f"| {_num(c['booking_busy'], 0)} | {_num(c['booking_error'], 0)} "
                           f"| {r['manifest'].get('seatViolations')} |")
            out.append("")
        rejected = [r for r in runs if r["scenario"] == scenario and r.get("rejected")]
        if rejected:
            out += ["Request không được chấp nhận, theo mã HTTP (0 = không có phản hồi: timeout hoặc đứt kết nối):", ""]
            out += [f"- `{r['target']}` lần {r['run']}: "
                    + ", ".join(f"{code}: {count:.0f}" for code, count in sorted(r["rejected"].items()))
                    for r in rejected]
            out.append("")
    invalid = [r for r in runs if r["invalid"]]
    if invalid:
        out += ["## Lần đo bị loại", ""]
        out += [f"- `{r['target']}` {r['scenario']} lần {r['run']}: "
                + ("máy đo bận việc khác trong lúc đo" if r["noisy"]
                   else f"{r['manifest']['seatViolations']} chuyến lệch bộ đếm ghế")
                for r in invalid]
        out.append("")
    path.write_text("\n".join(out))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--raw", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    runs = load_runs(args.raw)
    lines = aggregate(runs)
    args.out.mkdir(parents=True, exist_ok=True)
    write_csv(lines, args.out / "summary.csv")
    write_report(lines, runs, args.out / "report.md")
    print(f"{len(runs)} run(s), {len(lines)} row(s) -> {args.out}")


if __name__ == "__main__":
    main()
