"""Enforce CI policy on reports already produced by ZAP. This script makes no HTTP requests."""

import argparse
import json
from pathlib import Path
import sys


def check_reports(directory, passive_only=False):
    errors = []
    reports = ("report",) if passive_only else ("report", "active-report")
    for report_name in reports:
        path = directory / f"{report_name}.html"
        if not path.is_file() or not path.stat().st_size:
            errors.append(f"{path.name}: missing or empty report")
        path = directory / f"{report_name}.json"
        report = json.loads(path.read_text(encoding="utf-8"))
        if report["@programName"] != "ZAP" or not isinstance(report["site"], list):
            raise ValueError(f"{path.name}: expected a ZAP report")
        for site in report["site"]:
            for alert in site["alerts"]:
                risk = int(alert["riskcode"])
                if risk >= 2:
                    # Rule IDs and risk levels are enough to look up a finding in the artifact.
                    errors.append(f"{path.name}: rule {int(alert['pluginid'])} has risk {risk} (Medium or higher)")

    if passive_only:
        return errors

    scans = json.loads((directory / "active-scans.json").read_text(encoding="utf-8"))["scans"]
    if not scans or any(scan["state"] != "FINISHED" or int(scan["progress"]) != 100
                        or int(scan["reqCount"]) <= 0 for scan in scans):
        errors.append("active-scans.json: expected a finished scan with requests")

    coverage = json.loads((directory / "coverage.json").read_text(encoding="utf-8"))
    operations = {}
    for row in coverage["operations"]:
        method, path, observed = row["method"], row["path"], row["observed"]
        operations[method, path] = observed
        for observation, count in observed.items():
            status = observation.split(":", 1)[1]
            if status.isdigit() and 500 <= int(status) < 600 and count > 0:
                errors.append(f"{method} {path}: {count} HTTP {status} responses")
    for status, count in coverage.get("unmatched_server_errors", {}).items():
        if count > 0:
            errors.append(f"Outside OpenAPI: {count} HTTP {int(status)} responses")

    for method, path, check in (("GET", "/api/users/me", "user:200"),
                                ("GET", "/api/admin/bookings", "user:403")):
        if operations.get((method, path), {}).get(check, 0) <= 0:
            errors.append(f"coverage.json: missing {check} for {method} {path}")
    return errors


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--passive-only", action="store_true", help="Check the passive scan reports only")
    args = parser.parse_args()
    try:
        failures = check_reports(args.directory, args.passive_only)
    except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError) as error:
        sys.exit(f"ZAP report gate: {error}")
    if failures:
        sys.exit("ZAP report gate failed:\n" + "\n".join(failures))
    print("ZAP report gate passed")
