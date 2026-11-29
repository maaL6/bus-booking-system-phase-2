"""Run a network-disabled passive scan and publish only filtered CI evidence."""
import argparse
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import re
import subprocess
import sys

from journeys import CheckError, Gateway, ORIGIN, SELF_CHECK, exercise, har_entry

HERE = Path(__file__).resolve().parent
METHODS = {"get", "post", "put", "delete", "patch", "head", "options", "trace"}
RISKS = ("Informational", "Low", "Medium", "High")


def operations(openapi):
    return {f"{method.upper()} {path}" for path, item in openapi["paths"].items()
            for method in item if path.startswith("/api/") and method in METHODS}


def key(entry):
    request, response = entry["request"], entry["response"]
    response_ids = tuple(item["value"] for item in response["headers"]
                         if item["name"].lower() == "x-request-id")
    return request["method"], request["url"], response["status"], response_ids


def reconcile(entries, processed, cases):
    expected = Counter(map(key, entries.values()))
    observed = Counter(map(key, processed))
    for case, details in cases.items():
        witness = key(entries[case])
        details["observedByZap"] = len(witness[-1]) == 1 and expected[witness] == observed[witness] == 1
    return {"sent": sum(expected.values()), "exported": sum(observed.values()),
            "missing": sum((expected - observed).values()), "unexpected": sum((observed - expected).values())}


def findings(document, entries, cases):
    routes = {(entries[case]["request"]["method"], entries[case]["request"]["url"]): details["operation"]
              for case, details in cases.items()}
    counts = Counter()
    control = False
    for site in document["site"]:
        for alert in site["alerts"]:
            rule = str(int(alert["pluginid"]))
            ref = str(alert.get("alertRef", rule))
            risk, confidence = int(alert["riskcode"]), int(alert["confidence"])
            if not re.fullmatch(r"[0-9]+(?:-[0-9]+)?", ref) or not 0 <= risk < len(RISKS) or not 0 <= confidence <= 4:
                raise CheckError("Unexpected ZAP alert format")
            for instance in alert["instances"]:
                route = instance["method"], instance["uri"]
                if route == ("GET", ORIGIN + SELF_CHECK):
                    control |= rule == "10021"
                    continue
                if route not in routes:
                    raise CheckError("ZAP alert on an uncaptured exchange")
                counts[rule, ref, risk, confidence, routes[route]] += 1
    alerts = [{"ruleId": rule, "alertRef": ref, "risk": RISKS[risk], "confidence": confidence,
               "operation": route, "instances": count}
              for (rule, ref, risk, confidence, route), count in sorted(counts.items())]
    return control, alerts


def scan(scratch, api, receipt):
    plan = (HERE / "zap.yaml").read_bytes()
    pin = (HERE / "image.txt").read_text().strip()
    if not re.fullmatch(r"zaproxy/zap-stable@sha256:[0-9a-f]{64}", pin):
        raise CheckError("Invalid ZAP image pin")
    entries = {**api.entries, "control": har_entry(
        "GET", SELF_CHECK, [], b"", 200, "OK", [("Content-Type", "text/html")], "<html>Passive control</html>")}
    work = scratch / "zap"
    work.mkdir()
    (work / "zap.yaml").write_bytes(plan)
    (work / "traffic.har").write_text(json.dumps({"log": {
        "version": "1.2", "creator": {"name": "Bus Booking gateway CI", "version": "1"},
        "entries": list(entries.values())}}))
    # The parent is private. The image's unprivileged ZAP user can access the bind-mounted child.
    for file in work.iterdir():
        file.chmod(0o644)
    work.chmod(0o777)
    name = scratch.name.lower().replace(".", "-") + "-zap"
    execution = receipt["zap"] = {"image": pin, "planSha256": sha256(plan).hexdigest()}
    with (scratch / "zap.log").open("w") as log:
        if subprocess.run(["docker", "image", "inspect", pin], stdout=subprocess.DEVNULL, stderr=log,
                          timeout=30).returncode:
            subprocess.run(["docker", "pull", pin], stdout=log, stderr=log, timeout=240, check=True)
        try:
            result = subprocess.run(["docker", "run", "--rm", "--name", name, "--network", "none",
                                     "--pull", "never", "-v", f"{work}:/zap/wrk", "--entrypoint", "zap.sh", pin,
                                     "-cmd", "-config", "autoupdate.checkOnStart=false",
                                     "-autorun", "/zap/wrk/zap.yaml"], stdout=log, stderr=log, timeout=420)
            execution["exitCode"] = result.returncode
        finally:
            # The unique name is owned by this invocation. --rm handles normal exit.
            subprocess.run(["docker", "rm", "-f", name], stdout=log, stderr=log, timeout=30)

    if execution["exitCode"] != 0:
        raise CheckError("ZAP Automation Framework did not complete successfully")
    processed = json.loads((work / "processed.har").read_text())["log"]["entries"]
    report = json.loads((work / "alerts.json").read_text())
    version = str(report.get("@version", ""))
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise CheckError("Missing native ZAP version")
    execution["version"] = version
    execution["history"] = reconcile(entries, processed, api.cases)
    execution["controlPassed"], receipt["alerts"] = findings(report, entries, api.cases)


def verdict(receipt):
    zap = receipt["zap"]
    coverage = receipt["coverage"]
    if (zap["exitCode"] != 0 or not zap["controlPassed"]
            or zap["history"]["missing"] or zap["history"]["unexpected"]
            or any(not case["observedByZap"] for case in receipt["cases"].values())):
        return "ERROR"
    if coverage["missing"]:
        return "FAIL"
    if (any(not all(case["checks"].values()) for case in receipt["cases"].values())
            or any(alert["risk"] == "High" for alert in receipt["alerts"])):
        return "FAIL"
    return "PASS"


def write_summary(output, receipt):
    lines = ["# Bus Booking passive ZAP", "", f"**{receipt['status']}** · `{receipt['productRevision']}`"]
    coverage = receipt.get("coverage")
    if coverage:
        lines += ["", f"OpenAPI operations with verified ZAP traffic: **{len(coverage['observed'])}/{coverage['declared']}**.",
                  f"Gateway cases captured: **{len(receipt['cases'])}** (including CORS preflights)."]
        if coverage["missing"]:
            lines += ["", "Missing operations: " + ", ".join(f"`{op}`" for op in coverage["missing"])]
    if receipt.get("error"):
        lines += ["", f"Execution error during {receipt['stage']} ({receipt['error']})."]
    failed = [f"{case}: " + ", ".join(name for name, ok in row["checks"].items() if not ok)
              for case, row in receipt["cases"].items() if not all(row["checks"].values())]
    if failed:
        lines += ["", "## Failed contract checks", "", *(f"- {item}" for item in failed)]
    if "controlPassed" in receipt.get("zap", {}):
        zap = receipt["zap"]
        lines += ["", "## Passive findings", "", f"ZAP {zap['version']}. Detector control: {zap['controlPassed']}."]
        history = zap["history"]
        lines.append(f"History: {history['exported']}/{history['sent']} exported, "
                     f"{history['missing']} missing, {history['unexpected']} unexpected.")
        counts = Counter(alert["risk"] for alert in receipt["alerts"])
        lines.append(" · ".join(f"{risk} {counts[risk]}" for risk in reversed(RISKS)))
        for alert in receipt["alerts"]:
            lines.append(f"- {alert['risk']} · `{alert['alertRef']}` · `{alert['operation']}` "
                         f"({alert['instances']} reported instances)")
    (output / "summary.md").write_text("\n".join(lines) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--openapi", type=Path, required=True)
    parser.add_argument("--gateway-port", type=int, required=True)
    parser.add_argument("--backend-container", required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    receipt = {"productRevision": args.revision, "boundary": "compose-gateway-https-loopback",
               "status": "ERROR", "stage": "contract", "cases": {}, "alerts": []}
    try:
        source = args.openapi.read_bytes()
        declared = operations(json.loads(source))
        if not declared:
            raise CheckError("Empty business API inventory")
        receipt["openapiSha256"] = sha256(source).hexdigest()
        api = Gateway(args.gateway_port, args.backend_container, args.scratch / "gateway.pem", declared, receipt)
        exercise(api)
        receipt["stage"] = "passive"
        scan(args.scratch, api, receipt)
        observed = {row["operation"] for row in api.cases.values() if row["observedByZap"]} & declared
        receipt["coverage"] = {"declared": len(declared), "observed": sorted(observed),
                               "missing": sorted(declared - observed)}
        receipt["status"] = verdict(receipt)
        if receipt["status"] == "ERROR":
            receipt["error"] = "ZAP control or history reconciliation failed"
        else:
            receipt["stage"] = "complete"
    except CheckError as error:
        receipt["error"] = str(error)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        receipt["error"] = type(error).__name__
    (args.output / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    write_summary(args.output, receipt)
    return {"PASS": 0, "FAIL": 1, "ERROR": 2}[receipt["status"]]


if __name__ == "__main__":
    sys.exit(main())
