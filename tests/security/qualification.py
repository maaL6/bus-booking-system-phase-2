"""Run and independently validate the Bus Booking routine qualification lanes."""
import argparse
from collections import Counter
from contextlib import redirect_stderr, redirect_stdout
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET


HERE = Path(__file__).resolve().parent
MANIFEST = HERE / "qualification-lanes.json"
FRAMEWORK = "55460f7040411004ed1816f3621b6ea8197ddfaa"
WORKFLOW = ".github/workflows/security-qualification.yml"
CONFIG = ("docs/openapi.json", "docs/security-objectives.md",
          "docs/security-assessment-scope.md", "docs/security-acceptance-p0-p1.md",
          "tests/security/scope.json", "pom.xml", ".mvn/wrapper/maven-wrapper.properties")
EXITS = {"PASS": 0, "FAIL": 1, "ERROR": 2, "BLOCKED": 3}
OBSERVATIONS = {"PASS", "FAIL", "ERROR", "MISSING"}
SHA = re.compile(r"[0-9a-f]{40}")
SHA256 = re.compile(r"[0-9a-f]{64}")


def git(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args]).decode().strip()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def file_hash(path):
    return sha(path.read_bytes())


def binding(product, framework, suite, revision):
    for root, expected in ((product, revision), (framework, FRAMEWORK), (suite, None)):
        head = git(root, "rev-parse", "HEAD")
        if expected is not None and head != expected:
            raise ValueError("REVISION_MISMATCH")
        if git(root, "status", "--porcelain", "--untracked-files=all"):
            raise ValueError("DIRTY_CHECKOUT")
    return {
        "product": revision, "framework": FRAMEWORK, "suite": git(suite, "rev-parse", "HEAD"),
        "production_tree": git(product, "rev-parse", "HEAD:src/main"),
        "product_java_test_tree": git(product, "rev-parse", "HEAD:src/test"),
        "product_security_test_tree": git(product, "rev-parse", "HEAD:tests/security"),
        "framework_suite_tree": git(framework, "rev-parse", "HEAD:tests/security"),
        "suite_security_tree": git(suite, "rev-parse", "HEAD:tests/security"),
        "configuration_sha256": {path: file_hash(product / path) for path in CONFIG},
        "lane_manifest_sha256": file_hash(MANIFEST),
        "workflow_sha256": file_hash(suite / WORKFLOW),
    }


def classify(required, rows, process_exit, cleanup):
    if set(Counter(row["case"] for row in rows).values()) - {1}:
        return "ERROR", "DUPLICATE_CASE"
    if {row["case"] for row in rows} - set(required):
        return "ERROR", "UNEXPECTED_CASE"
    if cleanup not in {"VERIFIED", "NOT_APPLICABLE"}:
        return "ERROR", "CLEANUP_UNVERIFIED"
    states = {row["status"] for row in rows}
    if process_exit == 3 and not rows:
        return "BLOCKED", "CAPABILITY_UNAVAILABLE"
    if (states & {"ERROR", "MISSING"} or len(rows) != len(required)
            or process_exit not in (0, 1) or ("FAIL" in states) != (process_exit == 1)):
        return "ERROR", "INCOMPLETE_OR_INCONSISTENT_EVIDENCE"
    return ("FAIL", "ASSERTION_FAILED") if "FAIL" in states else ("PASS", "CASES_VERIFIED")


class CaseResults(unittest.TestResult):
    def __init__(self):
        super().__init__()
        self.observed = {}
        self.rows = []

    def addSuccess(self, test):
        super().addSuccess(test)
        self.observed[test.id()] = "PASS"

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self.observed[test.id()] = "FAIL"

    def addError(self, test, err):
        super().addError(test, err)
        self.observed[test.id()] = "ERROR"

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        self.observed[test.id()] = "MISSING"

    def addSubTest(self, test, subtest, err):
        super().addSubTest(test, subtest, err)
        if err is not None:
            status = "FAIL" if issubclass(err[0], test.failureException) else "ERROR"
            if self.observed.get(test.id()) != "ERROR":
                self.observed[test.id()] = status

    def stopTest(self, test):
        if test.id() in self.observed:
            self.rows.append({"case": test.id(), "status": self.observed.pop(test.id())})
        super().stopTest(test)


def python_cases(root, filename):
    sys.path.insert(0, str(root))
    results = CaseResults()
    with open(os.devnull, "w") as sink, redirect_stdout(sink), redirect_stderr(sink):
        unittest.TestLoader().discover(str(root), pattern=filename).run(results)
    # Loading and class-level errors have no start/stop test pair.
    rows = results.rows + [{"case": case, "status": status} for case, status in results.observed.items()]
    return int(not results.wasSuccessful()), rows


def java_cases(product, scratch, cases):
    java = Path(shutil.which("java") or "").resolve()
    jdk = Path(os.environ["JAVA_HOME"]) / "bin/java" if os.environ.get("JAVA_HOME") else java
    version = subprocess.check_output([str(jdk), "--version"], text=True).splitlines()[0]
    if not re.match(r"(openjdk|java) 21\b", version):
        raise ValueError("JDK_21_REQUIRED")
    archive = scratch / "product.tar"
    with archive.open("wb") as handle:
        subprocess.run(["git", "-C", str(product), "archive", "HEAD"], stdout=handle, check=True)
    checkout = scratch / "product"
    shutil.unpack_archive(archive, checkout, filter="data")
    classes = sorted({case.split("#")[0].rsplit(".", 1)[-1] for case in cases})
    process = subprocess.run(["sh", "./mvnw", "-B", "-ntp", "-Dtest=" + ",".join(classes), "test"],
                             cwd=checkout, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             timeout=720)
    rows = []
    for path in sorted((checkout / "target/surefire-reports").glob("TEST-*.xml")):
        for case in ET.parse(path).getroot().findall("testcase"):
            status = next((status for node, status in (("error", "ERROR"), ("failure", "FAIL"),
                           ("skipped", "MISSING")) if case.find(node) is not None), "PASS")
            rows.append({"case": case.attrib["classname"] + "#" + case.attrib["name"], "status": status})
    return process.returncode, rows, {
        "java": version, "java_sha256": file_hash(jdk),
        "maven_resolution": "wrapper-version-and-pom-bound; artifact content unrecorded",
    }


def execute(lane, spec, product, framework, suite):
    runtime = {}
    if lane == "scope":
        expected = b"28 criteria, 32 API operations, 7 excluded operations"
        result = subprocess.run([sys.executable, str(product / "tests/security/run.py"), "--validate"],
                                cwd=product, capture_output=True, timeout=60)
        rows = [{"case": "scope-manifest-and-openapi", "status": "PASS"}] if (
            result.returncode == 0 and result.stdout.strip() == expected) else []
        return result.returncode, rows, "NOT_APPLICABLE", runtime
    if lane == "java":
        process_exit, rows, cleanup = 2, [], "FAILED"
        try:
            with tempfile.TemporaryDirectory(prefix="bus-booking-routine-") as directory:
                process_exit, rows, runtime = java_cases(product, Path(directory), spec["cases"])
        except (OSError, ValueError, KeyError, ET.ParseError, subprocess.SubprocessError):
            pass
        finally:
            if "directory" in locals() and not Path(directory).exists():
                cleanup = "VERIFIED"
        return process_exit, rows, cleanup, runtime
    root = {"product-policy": product, "framework-policy": framework,
            "evidence-policy": suite, "observation-policy": suite}[lane]
    process_exit, rows = python_cases(root / "tests/security", spec["filename"])
    return process_exit, rows, "NOT_APPLICABLE", runtime


def store(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")
    temporary.replace(path)


def run_lane(args, manifest):
    start = time.monotonic()
    lane = args.lane
    spec = manifest["lanes"][lane]
    data = None
    try:
        data = binding(args.product, args.framework, args.suite, args.product_revision)
        process_exit, rows, cleanup, extra = execute(lane, spec, args.product, args.framework, args.suite)
        status, reason = classify(spec["cases"], rows, process_exit, cleanup)
    except (ValueError, OSError, subprocess.SubprocessError):
        process_exit, rows, cleanup, extra = None, [], "UNKNOWN", {}
        status, reason = "ERROR", "BINDING_OR_EXECUTION_UNAVAILABLE"
    runtime = {"os": platform.system(), "architecture": platform.machine(),
               "python": platform.python_version(), "python_sha256": file_hash(Path(sys.executable)),
               "runner_image": os.getenv("ImageVersion") or None, **extra}
    # Only manifest case IDs and bounded status codes are published.
    rows = [row if row["case"] in spec["cases"] else {"case": "unexpected-case", "status": row["status"]}
            for row in rows]
    receipt = {"schema_version": 1, "mode": "routine", "lane": lane, "binding": data,
               "fixture": spec["fixture"], "images": [], "source": args.source, "runtime": runtime,
               "process_exit": process_exit, "observations": rows, "cleanup": cleanup,
               "status": status, "reason": reason, "duration_ms": round((time.monotonic() - start) * 1000),
               "release_acceptance": "NOT_EVALUATED"}
    store(args.out, receipt)
    return EXITS[status]


RECEIPT_KEYS = {"schema_version", "mode", "lane", "binding", "fixture", "images", "source", "runtime",
                "process_exit", "observations", "cleanup", "status", "reason", "duration_ms",
                "release_acceptance"}


def verify(receipt, lane, spec, expected_binding, source):
    if (not isinstance(receipt, dict) or set(receipt) != RECEIPT_KEYS
            or type(receipt["schema_version"]) is not int or receipt["schema_version"] != 1
            or receipt["mode"] != "routine"
            or receipt["lane"] != lane or not isinstance(expected_binding, dict)
            or receipt["binding"] != expected_binding or receipt["source"] != source
            or receipt["fixture"] != spec["fixture"] or receipt["images"] != []
            or receipt["release_acceptance"] != "NOT_EVALUATED"
            or type(receipt["duration_ms"]) is not int or receipt["duration_ms"] < 0
            or type(receipt["process_exit"]) is not int):
        raise ValueError("INVALID_RECEIPT_BINDING")
    rows = receipt["observations"]
    runtime = receipt["runtime"]
    required_runtime = {"os", "architecture", "python", "python_sha256", "runner_image"}
    java_fields = {"java", "java_sha256", "maven_resolution"}
    if (not isinstance(runtime, dict) or not required_runtime <= runtime.keys()
            or runtime.keys() - (required_runtime | (java_fields if lane == "java" else set()))
            or any(not isinstance(runtime[k], str) or not runtime[k] for k in required_runtime - {"runner_image"})
            or not SHA256.fullmatch(runtime["python_sha256"])
            or runtime["runner_image"] is not None and not isinstance(runtime["runner_image"], str)
            or lane == "java" and receipt["status"] in {"PASS", "FAIL"} and (
                not java_fields <= runtime.keys() or not isinstance(runtime["java_sha256"], str)
                or not SHA256.fullmatch(runtime["java_sha256"]) or not isinstance(runtime["java"], str)
                or not re.match(r"(openjdk|java) 21\b", runtime["java"])
                or runtime["maven_resolution"] != "wrapper-version-and-pom-bound; artifact content unrecorded")):
        raise ValueError("INVALID_RUNTIME")
    if not isinstance(rows, list) or any(
        not isinstance(row, dict) or set(row) != {"case", "status"} or not isinstance(row["case"], str)
        or not isinstance(row["status"], str) or row["status"] not in OBSERVATIONS for row in rows
    ):
        raise ValueError("INVALID_OBSERVATION")
    if lane == "java" and receipt["cleanup"] == "NOT_APPLICABLE":
        raise ValueError("MISSING_CLEANUP")
    actual = (receipt["status"], receipt["reason"])
    if actual != classify(spec["cases"], rows, receipt["process_exit"], receipt["cleanup"]):
        raise ValueError("VERDICT_MISMATCH")
    if actual[1] in {"DUPLICATE_CASE", "UNEXPECTED_CASE"}:
        raise ValueError(actual[1])
    return receipt["status"]


def unique_keys(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("DUPLICATE_JSON_KEY")
    return result


def verify_lanes(args, manifest):
    try:
        expected = binding(args.product, args.framework, args.suite, args.product_revision)
    except (ValueError, OSError, subprocess.SubprocessError):
        expected = None
    results = {}
    for lane, spec in manifest["lanes"].items():
        if args.lane and args.lane != lane:
            continue
        path = args.input / lane / "receipt.json"
        try:
            data = path.read_bytes()
            receipt = json.loads(data, object_pairs_hook=unique_keys)
            status = verify(receipt, lane, spec, expected, args.source)
            results[lane] = {"validation": "VALID", "status": status, "sha256": sha(data),
                             "duration_ms": receipt["duration_ms"], "cleanup": receipt["cleanup"]}
        except FileNotFoundError:
            results[lane] = {"validation": "MISSING", "status": "ERROR"}
        except (ValueError, TypeError, OSError):
            results[lane] = {"validation": "INVALID", "status": "ERROR"}
    status = max((item["status"] for item in results.values()), key=("PASS", "FAIL", "BLOCKED", "ERROR").index)
    store(args.out, {"schema_version": 1, "binding": expected, "source": args.source,
                     "lanes": results, "excluded": manifest["excluded"], "status": status,
                     "release_acceptance": "NOT_EVALUATED"})
    return EXITS[status]


def main():
    manifest = json.loads(MANIFEST.read_text())
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("run", "verify"))
    parser.add_argument("--lane", choices=manifest["lanes"])
    for name in ("product", "framework", "suite", "out"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--product-revision", required=True)
    parser.add_argument("--input", type=Path)
    parser.add_argument("--hosted-run", nargs=3, metavar=("RUN_ID", "ATTEMPT", "EVENT"),
                        help="verify externally downloaded receipts for this hosted run")
    args = parser.parse_args()
    if args.suite.resolve() / "tests/security" != HERE or not SHA.fullmatch(args.product_revision):
        parser.error("Suite checkout and full product SHA are required")
    if (args.action == "run" and args.lane is None) or (args.action == "verify" and args.input is None):
        parser.error("Run requires a lane and verify requires an input directory")
    run_id, attempt = os.getenv("GITHUB_RUN_ID"), os.getenv("GITHUB_RUN_ATTEMPT")
    event = os.getenv("GITHUB_EVENT_NAME")
    args.source = {"mode": "github-actions", "run_id": run_id, "attempt": attempt, "event": event} if (
        os.getenv("GITHUB_ACTIONS") == "true" and run_id and attempt and event) else {"mode": "local"}
    if args.hosted_run:
        run_id, attempt, event = args.hosted_run
        if args.action != "verify" or not run_id.isdecimal() or not attempt.isdecimal() or event != "workflow_dispatch":
            parser.error("--hosted-run requires verify, a numeric run and attempt, and workflow_dispatch")
        args.source = {"mode": "github-actions", "run_id": run_id, "attempt": attempt, "event": event}
    return run_lane(args, manifest) if args.action == "run" else verify_lanes(args, manifest)


if __name__ == "__main__":
    sys.exit(main())
