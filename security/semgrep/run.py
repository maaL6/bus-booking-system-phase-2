"""Execute the Semgrep classroom gate and retain a sanitized evidence record."""

import argparse
import hashlib
import json
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path
from time import time_ns

from role_policy import admin_role_policy
from staging import staging_results

ASSIGNMENT = "82c2d32a42cdb037eb8f2451c284e52fd4c8cf56"
PRODUCT_BASELINE = "314b71c70e16f8c2a254fd98628fbe02159fbeee"
SEMGREP_VERSION = "1.176.0"
SUITE = Path("security/semgrep")
RULES = SUITE / "rules"
RULE_IDS = {
    "busbooking-location-search-without-native-result-cap",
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
    "OpenApiContractIntegrationTest",
    "JwtServiceTest#issuedTokenUsesRs256+rejectsExpiredTokensAtTheExactBoundaryWithoutSleep+rejectsDifferentKeysAndIssuer",
    "AuthServiceIntegrationTest#registrationSendsOtpAndLoginSucceedsOnlyAfterOneTimeVerification"
    "+wrongAttemptsPersistAndFiveFailuresBlockEvenCorrectCode+expiresExactlyAtTenMinutesWithoutSleeping"
    "+resendingHasCooldownAndInvalidatesPreviousChallenge+concurrentResendSendsOnlyOneEmailAndCooldownIsAtomic"
    "+persistedChallengesStayBoundToTheirOwnAccount+smtpFailureKeepsRecoverablePendingAccountAndResendWorks"
    "+mailTransportHasFiniteConnectReadAndWriteTimeouts",
    "AuthRequestRateLimiterTest#enforcesQuotaPerIpAndEndpointAndResetsAtWindowBoundary"
    "+concurrentRequestsNeverExceedTheQuota",
    "JwtAuthIntegrationTest#validTokenCannotAuthenticateAfterAccountIsDisabled"
    "+validTokenCannotAuthenticateAfterAccountDeletion+validTokenCannotAuthenticateAfterEmailVerificationIsRevoked",
    "ProfileAndRolesIntegrationTest#onlyDocumentedProfileAndBookingPropertiesAreWritable"
    "+numericRoleValuesAre400AndNeverChangeTheTargetRole+dedicatedProfileUpdateDoesNotOverwriteConcurrentRoleOrReviveAnIneligibleUser",
    "TripBookingIntegrationTest#concurrentRequestsCannotOversellSeats+departedTripStaysReadableButCannotBeBooked",
    "BookingIdempotencyIntegrationTest#sameKeyFromTwoUsersCreatesTwoBookings+failedBookingDoesNotConsumeKey",
    "AdminManagementIntegrationTest#readAndCreateRequireAdminRoleAndValidJwt",
    "ForwardedClientIpIntegrationTest$TrustedPeer#rateLimitIsKeyedByForwardedClient",
    "ForwardedClientIpIntegrationTest$UntrustedPeer#forwardedHeaderFromUntrustedPeerIsIgnored",
    "DatabaseTimeoutIntegrationTest#connectionsCarryConfiguredTimeouts",
)
GATEWAY_TESTS = (
    "GatewayRoutingIntegrationTest#gatewayInventoryMatchesApiOperationsAndJwtPolicy"
    "+edgePortDoesNotServeActuatorButManagementPortDoes+unknownPathsAre404JsonAndNeverReachBackend"
    "+docsRouteIsClosedByDefault",
    "GatewayRoutingIntegrationTest$DocsEnabled#docsRouteOpensWhenEnabled",
    "EdgeJwtVerifierTest#validTokenReturnsItsSubject+invalidExactlyAtExpiry+wrongIssuerIsRejected",
    "GatewayUpstreamFailureIntegrationTest#slowBackendIs504WithinRouteTimeout+timeoutsAndPoolLimitsAreBound",
    "GatewayEdgeIntegrationTest#responseCarriesRequestIdAndSingleSecurityHeaders"
    "+forwardsOnePeerAddressAndOneTransportScheme+declaredBodyOverLimitIs413+bodyExactlyAtLimitPasses"
    "+adminBodyLimitIs16KB+nonJsonWriteIs415",
    "EdgeCorsIntegrationTest#actualRequestFromAllowedOriginHasExactlyOneAllowOriginHeader"
    "+actualRequestFromUnknownOriginIs403JsonAndNotForwarded",
    "TlsProfileIntegrationTest#httpsRequestIsRoutedAndBackendSeesHttpsProto+httpsResponseCarriesHsts"
    "+managementPortStaysPlainHttp",
    "EdgeRateLimitIntegrationTest#bookingCreateIsLimitedTo5Per10sPerUser+usersHaveSeparateBuckets"
    "+catalogAllowsABurstOf40ThenLimits+authRoutesAllowTheirPerMinuteQuotaThenAnswer429",
    "EdgeRateLimitRedisHangsIntegrationTest#concurrentRequestsFailOpenWithinTheRedisTimeoutWhenRedisHangs",
    "EdgeRateLimitGatewayFilterFactoryTest#rejectionIs429WithRetryAfterAndNoBackendCall"
    "+successfulRedisCallAfterFailuresLogsRecovery",
)
LOCKED_PATHS = (
    "src", "gateway/src", "pom.xml", "gateway/pom.xml", "mvnw", ".mvn",
    "compose.yaml", "compose.tls.yaml", "Dockerfile", ".dockerignore", "gateway/Dockerfile", "gateway/.dockerignore",
    "docs/openapi.json", "scripts/smoke/gateway-authorization-smoke.py",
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
                "property": match["extra"].get("metadata", {}).get("property"),
            }
            for match in report["results"]
        ),
        key=lambda item: (item["path"], item["line"], item["column"], item["rule_id"]),
    )
    details = {"targets": scanned, "missing_targets": sorted(set(targets) - set(scanned)),
               "errors": errors, "findings": findings, "exit_code": result.returncode}
    return details


def component_results(module, selectors, evidence):
    reports_dir = Path(module) / "target/surefire-reports"
    pom = str(Path(module) / "pom.xml")
    started = time_ns()
    result = command("./mvnw", "-B", "-ntp", "-f", pom, f"-Dtest={','.join(selectors)}", "test", timeout=390)
    module_evidence = {"exit_code": result.returncode, "suites": {}}
    evidence["component_tests"][module] = module_evidence
    failures = []
    expected = {}
    for selector in selectors:
        selected_class, _, methods = selector.partition("#")
        test = selected_class.partition("$")[0]
        # Surefire aggregates JUnit nested-class cases in the enclosing XML report.
        expected.setdefault(test, set()).update(filter(None, methods.split("+")))
    for test, methods in expected.items():
        reports = [path for path in reports_dir.glob(f"TEST-*.{test}.xml")
                   if path.stat().st_mtime_ns >= started]
        if len(reports) != 1:
            raise InvalidEvidence(f"{module}: missing unique fresh JUnit report for {test}")
        cases = ET.parse(reports[0]).getroot().findall("testcase")
        names = {re.split(r"[(\[]", case.attrib["name"], maxsplit=1)[0] for case in cases}
        if not cases or (methods and names != methods):
            raise InvalidEvidence(f"{module}: unexpected executed test selection for {test}")
        outcomes = module_evidence["suites"][test] = {}
        for case in cases:
            name = case.attrib["name"]
            if case.find("skipped") is not None or case.find("error") is not None:
                outcomes[name] = "invalid"
                raise InvalidEvidence(f"{module}: skipped or errored test {test}.{name}")
            failed = case.find("failure") is not None
            outcomes[name] = "failed" if failed else "passed"
            if failed:
                failures.append(f"{module}/{test}.{name}")
    if bool(result.returncode) != bool(failures):
        raise InvalidEvidence(f"{module}: Maven and the recorded assertions disagree")
    return failures


def run(scenario, evidence):
    evidence["phase"] = "locked input verification"
    evidence["submission_sha"] = git("rev-parse", "HEAD")
    if git("status", "--porcelain", "--", *LOCKED_PATHS, str(SUITE)):
        raise InvalidEvidence("Required inputs include uncommitted changes")
    if command("git", "diff", "--quiet", PRODUCT_BASELINE, "HEAD", "--", *LOCKED_PATHS).returncode:
        raise InvalidEvidence("Application inputs differ from the locked product baseline")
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
        "--config", str(RULES / "gateway-management.yaml"),
        "--config", str(RULES / "location-result-bound.yaml"), "--strict",
        "--no-git-ignore", "--disable-nosem", *targets,
    )
    evidence["scan"] = scan_results(report, targets)
    scan = evidence["scan"]
    if scan["exit_code"] or scan["errors"] or scan["targets"] != targets:
        raise InvalidEvidence("Scan failed or observed targets differ from the required scope")
    if scenario == "missing-evidence":
        # Omit one required evidence record to exercise the normal validity check.
        del evidence["rule_tests"]["busbooking-location-search-without-native-result-cap"]
    if evidence["rule_tests"].keys() != RULE_IDS:
        raise InvalidEvidence("Required rule test evidence is missing")

    failures = [rule for rule, result in evidence["rule_tests"].items() if not result["passed"]]
    failures.extend(f"{item['rule_id']} at {item['path']}:{item['line']}" for item in scan["findings"])
    if scenario == "candidate":
        evidence["phase"] = "admin route role policy"
        decisions = evidence["admin_role_policy"] = admin_role_policy()
        failures.extend(f"P05 role policy for {operation}" for operation, decision in decisions.items()
                        if not decision["passed"])
        evidence["phase"] = "backend component checks"
        failures.extend(component_results(".", TESTS, evidence))
        evidence["phase"] = "gateway component checks"
        failures.extend(component_results("gateway", GATEWAY_TESTS, evidence))
        evidence["phase"] = "staging gateway and persisted state"
        failures.extend(staging_results(evidence))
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
    except (InvalidEvidence, OSError, ValueError, KeyError, RuntimeError, ET.ParseError, subprocess.SubprocessError) as error:
        evidence["verdict"] = "invalid"
        # Tool errors can contain invocation details. Keep process diagnostics structural.
        if isinstance(error, subprocess.SubprocessError):
            evidence["reasons"] = [f"{type(error).__name__} in {evidence['phase']}"]
        else:
            evidence["reasons"] = [str(error)]
    (output / "verdict.json").write_text(json.dumps(evidence, sort_keys=True, indent=2) + "\n")
    print(f"{evidence['verdict']} ({evidence['phase']})")
    for reason in evidence["reasons"]:
        print(reason)
    return {"pass": 0, "check failed": 1, "invalid": 2}[evidence["verdict"]]


if __name__ == "__main__":
    raise SystemExit(main())
