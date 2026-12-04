"""Execute the Semgrep classroom gate and retain a sanitized evidence record."""

import argparse
import hashlib
import json
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path
from time import time_ns

ASSIGNMENT = "82c2d32a42cdb037eb8f2451c284e52fd4c8cf56"
SEMGREP_VERSION = "1.176.0"
SUITE = Path("security/semgrep")
RULES = SUITE / "rules"
RULE_IDS = {
    "busbooking-spring-public-fallback",
    "busbooking-spring-public-admin-tree",
    "busbooking-gateway-management-wildcard",
}
JAVA_ROOTS = ("src/main/java", "gateway/src/main/java")
CONFIG_FILES = (
    "gateway/src/main/resources/application.yaml",
    "gateway/src/main/resources/application-tls.yaml",
)
TESTS = (
    "BookingServiceTest",
    "RoleManagementServiceTest",
    "PagingTest",
    "UserServiceTest",
    "AuthServiceTest",
    "SmtpEmailVerificationSenderTest",
)


class InvalidEvidence(Exception):
    pass


def command(*argv, timeout=60):
    return subprocess.run(argv, capture_output=True, text=True, timeout=timeout)


def git(*argv):
    result = command("git", *argv)
    if result.returncode:
        raise InvalidEvidence(f"Git command {argv[0]} failed")
    return result.stdout.strip()


def scanner(*argv):
    return command(
        "semgrep", *argv, "--json", "--metrics=off", "--disable-version-check",
        "--no-rewrite-rule-ids", timeout=180,
    )


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def fixture_results(result):
    report = json.loads(result.stdout)
    if report["config_with_errors"] or report["config_missing_tests"]:
        raise InvalidEvidence("Semgrep rule configuration or fixture discovery failed")
    checks = {}
    for config in report["results"].values():
        for rule, check in config["checks"].items():
            if check["errors"] or not check["matches"]:
                raise InvalidEvidence(f"Missing valid fixture evidence for {rule}")
            checks[rule] = {
                "passed": check["passed"],
                "matches": [
                    {
                        "fixture": Path(path).name,
                        "expected_lines": match["expected_lines"],
                        "reported_lines": match["reported_lines"],
                    }
                    for path, match in sorted(check["matches"].items())
                ],
            }
    if checks.keys() != RULE_IDS:
        raise InvalidEvidence("Rule fixture results do not match the required rules")
    if result.returncode and all(check["passed"] for check in checks.values()):
        raise InvalidEvidence("Semgrep rule test command failed")
    return checks


def scan_targets(scenario):
    if scenario == "candidate":
        tracked = git("ls-tree", "-r", "--name-only", ASSIGNMENT, "--", *JAVA_ROOTS)
        return sorted([path for path in tracked.splitlines() if path.endswith(".java")] + list(CONFIG_FILES))
    name = "Blocking.java" if scenario == "blocking" else "Candidate.java"
    return [str(SUITE / "fixtures" / name)]


def scan_results(result, targets):
    report = json.loads(result.stdout)
    scanned = sorted(report["paths"]["scanned"])
    errors = [{"type": entry.get("type"), "code": entry.get("code")} for entry in report["errors"]]
    findings = sorted(
        (
            {
                "rule_id": match["check_id"],
                "path": match["path"],
                "line": match["start"]["line"],
                "column": match["start"]["col"],
                "severity": match["extra"]["severity"],
                "cwe": match["extra"].get("metadata", {}).get("cwe"),
                "owasp_api": match["extra"].get("metadata", {}).get("owasp-api"),
            }
            for match in report["results"]
        ),
        key=lambda item: (item["path"], item["line"], item["column"], item["rule_id"]),
    )
    details = {"targets": scanned, "missing_targets": sorted(set(targets) - set(scanned)),
               "errors": errors, "findings": findings, "exit_code": result.returncode}
    return details


def component_results(result, started, evidence):
    evidence["maven_exit_code"] = result.returncode
    for test in TESTS:
        reports = [path for path in Path("target/surefire-reports").glob(f"TEST-*.{test}.xml")
                   if path.stat().st_mtime_ns >= started]
        if len(reports) != 1:
            raise InvalidEvidence(f"Missing unique fresh JUnit report for {test}")
        cases = ET.parse(reports[0]).getroot().findall("testcase")
        if not cases or any(case.find("skipped") is not None for case in cases):
            raise InvalidEvidence(f"Missing required executed test cases for {test}")
        evidence["component_tests"][test] = {
            case.attrib["name"]: "failed" if (
                case.find("failure") is not None or case.find("error") is not None
            ) else "passed"
            for case in cases
        }
    failures = [
        f"{test}.{case}" for test, cases in evidence["component_tests"].items()
        for case, outcome in cases.items() if outcome == "failed"
    ]
    if result.returncode and not failures:
        raise InvalidEvidence("Maven failed without a recorded assertion failure")
    return failures


def run(scenario, evidence):
    evidence["phase"] = "locked input verification"
    evidence["submission_sha"] = git("rev-parse", "HEAD")
    if git("status", "--porcelain", "--", "src", "gateway/src", "pom.xml", "gateway/pom.xml", str(SUITE)):
        raise InvalidEvidence("Required inputs include uncommitted changes")
    if command("git", "diff", "--quiet", ASSIGNMENT, "HEAD", "--", "src", "gateway/src",
               "pom.xml", "gateway/pom.xml", "mvnw", ".mvn", "compose.yaml").returncode:
        raise InvalidEvidence("Application inputs differ from the locked assignment")
    evidence["rule_hashes"] = {str(path): digest(path) for path in sorted(RULES.glob("*.yaml"))}
    version = command("semgrep", "--version", "--disable-version-check")
    evidence["semgrep_version"] = version.stdout.strip()
    if version.returncode or evidence["semgrep_version"] != SEMGREP_VERSION:
        raise InvalidEvidence(f"Expected Semgrep {SEMGREP_VERSION}")

    evidence["phase"] = "rule fixtures"
    evidence["rule_tests"] = fixture_results(scanner("--test", str(RULES)))

    evidence["phase"] = "Semgrep scan"
    targets = scan_targets(scenario)
    report = scanner(
        "scan", "--config", str(RULES / "spring-access.yaml"),
        "--config", str(RULES / "gateway-management.yaml"), "--strict",
        "--no-git-ignore", "--disable-nosem", *targets,
    )
    evidence["scan"] = scan_results(report, targets)
    scan = evidence["scan"]
    if scan["exit_code"] or scan["errors"] or scan["targets"] != targets:
        raise InvalidEvidence("Scan failed or observed targets differ from the required scope")
    if scenario == "missing-evidence":
        # Omit one required evidence record to exercise the normal validity check.
        del evidence["rule_tests"]["busbooking-spring-public-fallback"]
    if evidence["rule_tests"].keys() != RULE_IDS:
        raise InvalidEvidence("Required rule test evidence is missing")

    failures = [rule for rule, result in evidence["rule_tests"].items() if not result["passed"]]
    failures.extend(f"{item['rule_id']} at {item['path']}:{item['line']}" for item in scan["findings"])
    if scenario == "candidate":
        evidence["phase"] = "component checks"
        started = time_ns()
        maven = command("./mvnw", "-B", "-ntp", f"-Dtest={','.join(TESTS)}", "test", timeout=480)
        failures.extend(component_results(maven, started, evidence))
    evidence["phase"] = "complete"
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("candidate", "reference", "blocking", "missing-evidence"),
                        default="candidate")
    parser.add_argument("--output", required=True, type=Path)
    options = parser.parse_args()
    output = options.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    evidence = {"assignment_sha": ASSIGNMENT, "scenario": options.scenario,
                "engine": "Semgrep CE", "component_tests": {}}
    try:
        failures = run(options.scenario, evidence)
        evidence["verdict"] = "check failed" if failures else "pass"
        evidence["reasons"] = failures
    except (InvalidEvidence, OSError, ValueError, KeyError, ET.ParseError, subprocess.TimeoutExpired) as error:
        evidence["verdict"] = "invalid"
        evidence["reasons"] = [str(error)]
    (output / "verdict.json").write_text(json.dumps(evidence, sort_keys=True, indent=2) + "\n")
    print(f"{evidence['verdict']} ({evidence['phase']})")
    for reason in evidence["reasons"]:
        print(reason)
    return {"pass": 0, "check failed": 1, "invalid": 2}[evidence["verdict"]]


if __name__ == "__main__":
    raise SystemExit(main())
