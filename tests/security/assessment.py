"""Evidence inventories, criterion verdicts and the filtered report gate."""
from collections import Counter
from urllib.parse import urlsplit
import json
import re
import xml.etree.ElementTree as ET

from traffic import operations

PACKAGE = "src/main/java/com/example/busbooking"
RESOURCES = "src/main/resources"
SECRET_PROPERTIES = {
    "spring.datasource.password": "DB_PASSWORD",
    "spring.mail.password": "SMTP_PASSWORD",
    "auth.bootstrap-super-admin.password": "BOOTSTRAP_SUPER_ADMIN_PASSWORD",
}
EVENTS = ("login", "access_denied", "rate_limited", "role_changed")
ACCEPTANCE_POLICY = "bus-booking-security-acceptance-v1"
OBSERVED_SOURCES = {
    "log-secret-markers": "runtime_log",
    "log-crlf-marker": "runtime_log",
    "security-event-review": "runtime_log",
    "http-auth-locations": "http_capture",
}


def api_scope(openapi):
    declared = operations(openapi)
    api = {operation for operation in declared if " /api/" in operation}
    return {"status": "PASS", "operations": sorted(api), "excluded": sorted(declared - api),
            "exclusion_reason": "non_api_framework_dispatch"}


def case_group(manifest, case):
    return manifest.get("case_groups", {}).get(case)


def ui_evidence(spec):
    reason = spec["reason"]
    return {
        "status": "MISSING", "reason": reason, "sources": spec["sources"],
        "revision": None, "start_command": None,
        "client_spider": {"status": "MISSING", "screens": [], "observed": 0, "declared": None, "reason": reason},
        "e2e": {"status": "MISSING", "proxy": "ZAP", "reason": reason,
                "roles": {role: {"status": "MISSING", "observed": 0, "declared": len(flows),
                                 "flows": {key: {"status": "MISSING", "assertion": assertion, "reason": reason}
                                           for key, assertion in flows.items()}}
                          for role, flows in spec["flows"].items()}},
    }


def validate_manifest(root, manifest, scope, scope_file):
    declared = set(re.findall(r"`(SEC-A\d{2}-\d{2})`", scope_file.read_text()))
    criteria = manifest["criteria"]
    if len(declared) != 28 or set(criteria) != declared:
        raise SystemExit("Manifest differs from the 28 criteria in the agreed scope.")
    if set(manifest["operations"]) != set(scope):
        raise SystemExit("OpenAPI operations changed. Review method/path coverage before running.")
    maven_sources = {path.stem: path for path in (root / "src/test/java").rglob("*.java")}
    groups = manifest["case_groups"]
    required = set(manifest["quick"]["required"]) | set(manifest["long_required"]) | set(manifest["ownership"])
    required.update(manifest.get("full_required", []))
    required.update(case for item in manifest["http_sessions"].values() for case in item)
    for criterion in criteria.values():
        required.update(criterion["http"] + criterion["long"])
        if not all(criterion.get(key) for key in ("identity", "assertion", "control", "acceptance")):
            raise SystemExit("Criterion requires identity, assertion, control and acceptance.")

        for ref in criterion.get("maven", []):
            cls, method = ref.split("#")
            if cls not in maven_sources or not re.search(rf"\bvoid\s+{re.escape(method)}\s*\(", maven_sources[cls].read_text()):
                raise SystemExit(f"Unknown Maven evidence reference: {ref}")
        for pattern in criterion["sources"]:
            if not any(root.glob(pattern)):
                raise SystemExit(f"Unknown source reference: {pattern}")
    if required - groups.keys():
        raise SystemExit("Unknown HTTP case references: " + ", ".join(sorted(required - groups.keys())))
    response_rules = manifest.get("required_response_assertions", {})
    known_assertions = {"no_store", "safe_response", "no_fixture_disclosure",
                        "error_contract", "response_fields", "case_invariant"}
    if any(case not in groups or not names or set(names) - known_assertions
           or len(names) != len(set(names)) for case, names in response_rules.items()):
        raise SystemExit("Invalid required HTTP response assertion references.")
    if any(case not in required or not phases or len(phases) != len(set(phases))
           for case, phases in manifest.get("required_state_phases", {}).items()):
        raise SystemExit("Invalid required PostgreSQL state phases.")
    if set(manifest["quick"]["maven_classes"]) - maven_sources.keys():
        raise SystemExit("Unknown quick-mode Maven class.")


def properties(path):
    result = {}
    for line in path.read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            key, value = line.split("=", 1)
            result[key.strip()] = value.strip()
    return result


def signal(passed, reason, *, review=False, **metadata):
    return {"status": "REVIEW" if review else "PASS" if passed else "FAIL", "reason": reason, **metadata}


def property_ref(value, variable):
    return re.fullmatch(r"\$\{" + variable + r":?\}", value or "") is not None


def locations(root, glob, pattern):
    regex = re.compile(pattern)
    return [{"file": str(path.relative_to(root)), "line": line}
            for path in sorted(root.glob(glob))
            for line, source in enumerate(path.read_text().splitlines(), 1) if regex.search(source)]


def security_event_observation(logs, entries, sites):
    """Summarize fixture log delivery independently of named event coverage."""
    delivered = bool(re.search(r"(?m)Tomcat started on port \d+", logs))
    names = re.compile(
        r'(?:^|[\s,{])(?:security_event\s*=\s*([a-z_]+)(?=$|[\s,}])'
        r'|"security_event"\s*:\s*"([a-z_]+)")', re.IGNORECASE | re.MULTILINE,
    )
    counts = Counter((match[1] or match[2]).lower() for match in names.finditer(logs))
    actions = Counter()
    for entry in entries or ():
        request, status = entry["request"], entry["response"]["status"]
        path = urlsplit(request["url"]).path
        if request["method"] == "POST" and path == "/api/auth/login":
            if status in {200, 401}:
                actions["login"] += 1
        elif path.startswith("/api/") and status == 403:
            actions["access_denied"] += 1
        if path.startswith("/api/auth/") and status == 429:
            actions["rate_limited"] += 1
        if (request["method"] == "PUT" and status == 200
                and re.fullmatch(r"/api/admin/users/\d+/role", path)):
            actions["role_changed"] += 1
    observations = {
        event: {"action_witnesses": actions[event], "named_records": counts[event]}
        for event in EVENTS
    }
    if not delivered:
        status, reason = "MISSING", "fixture_log_delivery_unconfirmed"
    elif any(actions[event] and not counts[event] for event in EVENTS):
        status, reason = "REVIEW", "exercised_actions_without_named_records"
    elif any(not actions[event] for event in EVENTS):
        status, reason = "REVIEW", "required_actions_not_all_exercised"
    else:
        status, reason = "REVIEW", "named_records_require_correlation_and_field_review"
    return {"status": status, "reason": reason, "startup_delivery_control": delivered,
            "event_correlation_verified": False, "events": observations,
            "observed": sorted(event for event in EVENTS if counts[event]),
            "missing": sorted(event for event in EVENTS if not counts[event]), "sites": sites}


def inventory(root, openapi, logs=None, markers=None, fixture=None, entries=None):
    production = properties(root / RESOURCES / "application.properties")
    dev = properties(root / RESOURCES / "application-dev.properties")
    test = properties(root / RESOURCES / "application-test.properties")
    secret_ok = all(property_ref(production.get(key), env) and (key not in dev or property_ref(dev[key], env))
                    for key, env in SECRET_PROPERTIES.items())
    result = {
        "external-passwords": signal(secret_ok, "production_and_dev_password_properties_use_environment",
                                     test_database_default_present=not property_ref(test.get("spring.datasource.password"), "TEST_DB_PASSWORD")),
        "bootstrap-source": signal(
            property_ref(production.get("auth.bootstrap-super-admin.password"), "BOOTSTRAP_SUPER_ADMIN_PASSWORD")
            and production.get("auth.bootstrap-super-admin.enabled") == "${BOOTSTRAP_SUPER_ADMIN_ENABLED:false}",
            "bootstrap_password_source_and_opt_in"),
        "debug-config": signal(all(values.get("spring.jpa.show-sql", "false") == "false"
                                   and all(values.get(key, "false") == "false" for key in ("debug", "trace"))
                                   and not any(value.lower() in {"debug", "trace"} for key, value in values.items()
                                               if key.startswith("logging.level."))
                                   for values in (production, dev)),
                               "production_and_dev_debug_settings"),
        "sanitized-errors": signal(all(production.get("server.error.include-" + name) == "never"
                                       for name in ("message", "binding-errors", "stacktrace")),
                                   "production_generic_error_configuration"),
    }
    # Names and source locations are evidence. Matched lines and values stay private.
    literal_keys = [key for key, config in (("JWT_SECRET", "jwt.secret"), ("EMAIL_OTP_SECRET", "auth.email-otp-secret"))
                    if not property_ref(production.get(config), key)]
    security_defaults = locations(root, f"{PACKAGE}/**/*.java",
                                  r"new BCryptPasswordEncoder\(|\b(CODE_TTL|RESEND_COOLDOWN|MAX_ATTEMPTS)\s*=")
    result["external-security-config"] = signal(
        not literal_keys, "required_secret_without_environment_reference" if literal_keys else "review_policy_constants",
        review=not literal_keys, variables=literal_keys, policy_locations=security_defaults,
        external_rate_properties=sorted(key for key, value in production.items()
                                        if key.startswith("auth.rate-limit.") and value.startswith("${AUTH_RATE_")))

    dockerfile = (root / "Dockerfile").read_text()
    from_images = re.findall(r"^FROM\s+([^\s]+)", dockerfile, re.MULTILINE)
    compose_images = re.findall(r"^\s+image:\s+(\S+)", (root / "compose.yaml").read_text(), re.MULTILINE)
    pom = ET.parse(root / "pom.xml").getroot()
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    declarations = []
    for path in ("m:parent", "m:dependencies/m:dependency", "m:build/m:plugins/m:plugin"):
        for dep in pom.findall(path, ns):
            declarations.append({"artifact": dep.findtext("m:artifactId", namespaces=ns),
                                 "version_source": "explicit" if dep.find("m:version", ns) is not None else "managed"})
    result["replaceable-components"] = signal(
        bool(declarations and from_images and compose_images), "versions_or_management_declared_in_pom_and_image_references",
        maven_declarations=declarations, docker_base_count=len(from_images), compose_image_count=len(compose_images),
        compose_floating_tags=sum(image.endswith(":latest") for image in compose_images))
    entry = re.search(r"^ENTRYPOINT\s+(.+)$", dockerfile, re.MULTILINE)
    java_absolute = False
    if entry:
        try:
            command = json.loads(entry[1])[0]
            java_absolute = command.startswith("/") and command.endswith("/java")
        except (ValueError, TypeError, IndexError):
            pass
    result["container-java-path"] = signal(java_absolute, "absolute_java_entrypoint" if java_absolute else "java_resolves_via_path",
                                           review=not java_absolute)

    result["parameter-binding-review"] = signal(False, "review_parameters_and_dynamic_query_construction",
        review=True, binding_locations=locations(root, f"{PACKAGE}/data/**/*.java", r"@Query\(|jdbc\.(?:query\w*|update)\("))
    result["unchecked-update-review"] = signal(False, "review_rowcount_and_lock_invariants",
        review=True, ignored_update_locations=locations(root, f"{PACKAGE}/data/adapter/*.java", r"^\s*jdbc\.update\("))
    result["dto-and-jwt-review"] = signal(False, "review_dto_types_and_global_polymorphic_configuration", review=True,
        polymorphic_locations=locations(root, f"{PACKAGE}/**/*.java", r"activateDefaultTyping|enableDefaultTyping|@JsonTypeInfo|ObjectInputStream"))
    dispatch_sources = (
        "exception/ApiErrorController.java", "exception/GlobalExceptionHandler.java",
        "api/validation/AuthFieldValidator.java", "security/ratelimit/AuthRateLimitProperties.java",
    )
    legacy = [site for source in dispatch_sources
              for site in locations(root, f"{PACKAGE}/{source}", r"^\s*(?:case\s+[^:]+|default)\s*:")]
    missing_default = [source for source in dispatch_sources if "Validator" not in source
                       and not locations(root, f"{PACKAGE}/{source}", r"^\s*default\s*(?:->|:)")]
    result["switch-defaults"] = signal(not missing_default, "explicit_default_in_error_and_quota_dispatch",
                                       missing=missing_default)
    result["switch-fallthrough"] = signal(not legacy, "switch_arrow_rules_prevent_fallthrough",
                                          review=bool(legacy), legacy_cases=legacy)
    log_sites = locations(root, f"{PACKAGE}/**/*.java",
                          r"\b(?:log|logger|LOGGER|LOG)\.(?:info|debug|trace|warn|error|at\w+)\(|printStackTrace\(")
    result["log-sink-review"] = signal(False, "review_user_input_to_log_sinks_and_line_framing", review=True, sites=log_sites)
    result["query-contract"] = signal(not any(
        parameter.get("in") == "query" and parameter.get("name", "").lower() in {"password", "token", "jwt", "otp", "code", "email"}
        for path, methods in openapi["paths"].items() if path.startswith("/api/auth/")
        for operation in methods.values() if isinstance(operation, dict)
        for parameter in operation.get("parameters", [])), "openapi_auth_query_has_no_sensitive_fields")
    if logs is not None:
        secrets = {*markers, *fixture.passwords.values(), fixture.jwt_key, fixture.otp_key, "0901234567", "0912345678"}
        leaked = sum(bool(re.search(rf"(?<![0-9]){re.escape(value)}(?![0-9])", logs))
                     if value.isdigit() else value in logs for value in secrets)
        result["log-secret-markers"] = signal(leaked == 0, "runtime_marker_scan", matching_markers=leaked)
        raw_crlf = bool(re.search(r"(?m)^SECURITY_SUITE_CRLF_LINE@", logs))
        result["log-crlf-marker"] = signal(not raw_crlf, "crlf_marker_did_not_create_log_record")
        result["security-event-review"] = security_event_observation(logs, entries, log_sites)
        result["log-crlf-marker"]["delivery_control"] = "INPUT_TO_LOG_SINK_UNCONFIRMED"
        result["log-secret-markers"]["observation_scope"] = "fixture_application_log"
        if not logs.strip():
            result["log-crlf-marker"]["status"] = "MISSING"
            result["log-secret-markers"]["status"] = "MISSING"
    if entries:
        auth_requests = [item["request"] for item in entries if urlsplit(item["request"]["url"]).path.startswith("/api/auth/")]
        positive = [item for item in entries if item["response"]["status"] in {200, 204}
                    and urlsplit(item["request"]["url"]).path in {"/api/auth/login", "/api/auth/verify-email", "/api/auth/me"}]
        credentials = {"password", "email", "jwt", "otp", "code", "token"}
        query_ok = all(not any(param["name"].lower() in credentials for param in item["queryString"])
                       for item in auth_requests)

        def transport(item):
            request = item["request"]
            path = urlsplit(request["url"]).path
            if path.endswith("/me"):
                return any(header["name"].lower() == "authorization" and header["value"].startswith("Bearer ")
                           for header in request["headers"])
            data = json.loads(request.get("postData", {}).get("text", "{}"))
            return "email" in data and ("password" if path.endswith("/login") else "code") in data

        paths = {urlsplit(item["request"]["url"]).path for item in positive}
        result["http-auth-locations"] = signal(len(paths) == 3 and query_ok and all(map(transport, positive)),
                                               "captured_credentials_in_json_and_bearer_header")
    return result


def check_baseline(report, path):
    if path is None:
        return {"status": "REVIEW", "reason": "no_reviewed_baseline"}
    try:
        baseline = json.loads(path.read_text())
        # An earlier run becomes a baseline only after a reviewer adds this block.
        review = baseline["baseline_review"]
        rules = {str(int(rule)) for rule in review["blocking_rules"]}
        keys = ("openapi_sha256", "scope_sha256", "manifest_sha256", "zap_plan_sha256")
        compatible = baseline["zap"]["status"] == "PASS" and baseline["mode"] == report["mode"] and all(
            baseline[key] == report[key] for key in keys)
        compatible &= baseline["images"]["zap"]["id"] == report["images"]["zap"]["id"]
        compatible &= baseline["zap"]["addons_bundled"] == report["zap"]["addons_bundled"]
        compatible &= baseline["zap"]["version"] == report["zap"]["version"]
        compatible &= review["approved"] is True
        if not compatible:
            return {"status": "MISSING", "reason": "baseline_incompatible"}
        previous, current = Counter(), Counter()
        for item in baseline["zap"]["alerts"]:
            previous[item["rule_id"], item["operation"]] += int(item["instances"])
        for item in report["zap"]["alerts"]:
            current[item["rule_id"], item["operation"]] += int(item["instances"])
        blocking = []
        for item in report["zap"]["alerts"]:
            key = (item["rule_id"], item["operation"])
            item["baseline"] = "EXISTING" if key in previous else "NEW"
            if key not in previous and item["rule_id"] in rules:
                blocking.append({"rule_id": item["rule_id"], "operation": item["operation"]})
        deltas = [{"rule_id": rule, "operation": operation, "baseline_instances": previous[rule, operation],
                   "observed_instances": current[rule, operation]}
                  for rule, operation in sorted(previous.keys() | current.keys())]
        return {"status": "FAIL" if blocking else "PASS", "blocking_alerts": blocking,
                "baseline_run_id": baseline.get("run_id"), "instance_comparison": deltas}
    except (OSError, ValueError, TypeError, KeyError):
        return {"status": "MISSING", "reason": "baseline_unreadable_or_unreviewed"}


def compare_situations(report, manifest):
    def declared(key):
        return {(op, persona, status) for op, spec in manifest["operations"].items()
                for persona, statuses in spec.get(key, {}).items() for status in statuses}

    expected = declared("situations")
    if report["mode"] == "long":
        expected.update(declared("long_situations"))
    observed = {(row["operation"], row["persona"], row["actual_http"]) for row in report["http"]
                if row.get("operation") and "actual_http" in row and row["status"] == "PASS"
                and report["http_case_status"].get(row["id"]) == "PASS"}
    return {"declared": len(expected), "observed": len(observed & expected),
            "missing": [{"operation": op, "persona": persona, "expected_http": status}
                        for op, persona, status in sorted(expected - observed)]}


def security_acceptance(report, required_criteria):
    """Decide acceptance from recorded evidence without changing its verdicts."""
    checks = []

    def require(identifier, status, reason=None):
        if status not in ("PASS", "FAIL", "MISSING", "REVIEW"):
            status = "MISSING"
        check = {"id": identifier, "status": status}
        if reason:
            check["reason"] = reason
        checks.append(check)

    require("execution", report["gate"])
    if report["mode"] not in {"full", "long"}:
        require("qualification_mode", "MISSING", "requires_full_or_long")
    for key in sorted(required_criteria):
        require(key, report["criteria"].get(key, {}).get("status"))

    baseline = report.get("baseline", {})
    require("passive_baseline", baseline.get("status"), baseline.get("reason"))
    for index, alert in enumerate(report.get("zap", {}).get("alerts", []), start=1):
        require(f"passive_alert:{index}", alert.get("triage", {}).get("status"),
                f"{alert['rule_id']} · {alert['operation']}")
    for index, drift in enumerate(report["contract_drift"], start=1):
        require(f"contract_drift:{index}", drift.get("runtime_status"), drift["operation"])

    active = report.get("capabilities", {}).get("authenticated_active_dast", {})
    require("authenticated_active_dast", active.get("status"), active.get("reason"))
    # Cleanup failure can make execution incomplete even when an assertion has already failed.
    if report["gate"] != "FAIL" and any(
        "FAIL" in evidence.values() for evidence in (report["http_case_status"], report["maven"])
    ):
        require("failed_assertions", "FAIL")

    blockers = [check for check in checks if check["status"] != "PASS"]
    statuses = {check["status"] for check in blockers}
    status = next((value for value in ("FAIL", "MISSING", "REVIEW") if value in statuses), "PASS")
    return {"policy": ACCEPTANCE_POLICY, "status": status, "checks": checks, "blockers": blockers}


def assess(report, manifest, baseline_path=None):
    mode = report["mode"]
    quick = mode == "quick"
    selected = report.get("selected_case")
    rows_by_case = {}
    for row in report["http"]:
        rows_by_case.setdefault(row["id"], []).append(row)
    priority = ("FAIL", "MISSING", "REVIEW", "PASS")

    def verdict(statuses):
        return next((status for status in priority if status in statuses), "MISSING")

    response_rules = manifest.get("required_response_assertions", {})
    state_phases = manifest.get("required_state_phases", {})

    def row_status(case, row):
        if row["status"] != "PASS":
            return row["status"]
        if case in state_phases and row.get("state_matches") is not True:
            return "MISSING"
        if case == "booking-committed-boundary":
            values = [row.get(field) for field in
                      ("expected_seats", "actual_seats", "expected_bookings", "actual_bookings")]
            if (any(type(value) is not int or value < 0 for value in values)
                    or values[0] != values[1] or values[2] != values[3]
                    or row.get("booking_rows_match") is not True):
                return "MISSING"
        if case == "profile-committed-boundary" and any(
            row.get(field) is not True for field in ("owner_record_matches", "other_record_matches")
        ):
            return "MISSING"
        if case not in response_rules:
            return "PASS"
        assertions = row.get("assertion", {})
        if not isinstance(assertions, dict) or any(
            assertions.get(name) is not True for name in response_rules[case]
        ):
            return "MISSING"
        if (type(row.get("expected_http")) is not int or type(row.get("actual_http")) is not int
                or row["actual_http"] != row["expected_http"]):
            return "MISSING"
        return "PASS"

    def case_status(case, rows):
        statuses = {row_status(case, row) for row in rows}
        if case in state_phases:
            phases = Counter(row.get("phase") for row in rows if row.get("source") == "postgresql")
            if phases != Counter(state_phases[case]) or sum(phases.values()) != len(rows):
                statuses.add("MISSING")
        return verdict(statuses)

    http = {case: case_status(case, rows) for case, rows in rows_by_case.items()}
    required = {case for criterion in manifest["criteria"].values() for case in criterion.get("http", [])}
    if mode in {"full", "long"}:
        required.update(manifest.get("full_required", []))
    if mode == "long":
        required.update(manifest["long_required"])
    if quick:
        required = set(manifest["quick"]["required"])
    elif selected:
        required = {selected}
    report["http_missing"] = sorted(case for case in required if http.get(case, "MISSING") == "MISSING")
    report["http_case_status"] = {case: http.get(case, "MISSING") for case in sorted(required | http.keys())}
    report["criteria"] = {}
    for key, criterion in manifest["criteria"].items():
        http_cases = criterion.get("http", []) + (criterion.get("long", []) if mode == "long" else [])
        evidence = {f"http:{case}": http.get(case, "MISSING") for case in http_cases}
        evidence.update({f"maven:{case}": report["maven"].get(case, "MISSING") for case in criterion.get("maven", [])})
        evidence.update({f"{OBSERVED_SOURCES.get(case, 'static')}:{case}": report["static"].get(case, {}).get("status", "MISSING")
                         for case in criterion.get("static", [])})
        evidence.update({f"zap:{case}": report.get("zap", {}).get("status", "MISSING")
                         for case in criterion.get("zap", [])})
        evidence.update({f"browser:{case}": report.get("frontend", {}).get("e2e", {}).get("status", "MISSING")
                         for case in criterion.get("browser", [])})
        report["criteria"][key] = {**criterion, "status": verdict(set(evidence.values())), "evidence": evidence}

    for item in report.get("zap", {}).get("alerts", []):
        item["baseline"] = "UNCLASSIFIED"
        item["triage"] = {"status": "REVIEW", "basis": "passive_observation",
                          "owner": report.get("triage_owner", "security-reviewer"), "recheck": "repeat_full_and_verify_the_rule_on_the_mapped_operation"}
    report["baseline"] = check_baseline(report, baseline_path)
    zap_operations = set(report.get("zap", {}).get("operations", []))
    api_operations = set(report["scope"]["operations"])
    direct_operations = {row.get("operation") for row in report["http"]
                         if http.get(row["id"]) == "PASS" and "actual_http" in row}

    def coverage(observed):
        missing = sorted(api_operations - observed)
        return {"observed": len(observed & api_operations),
                "declared": len(api_operations) if api_operations else None, "missing": missing}

    criteria_status = Counter(row["status"] for row in report["criteria"].values())
    ownership = manifest.get("ownership", {})
    ownership_passed = {row["id"] for row in report["http"]
                        if http.get(row["id"]) == "PASS" and row.get("ownership") == ownership.get(row["id"])}
    report["coverage"] = {
        "criteria": {"observed": len(manifest["criteria"]) - criteria_status["MISSING"],
                     "declared": len(manifest["criteria"]), "statuses": dict(criteria_status)},
        "zap_operations": coverage(zap_operations),
        "http_operations": coverage(direct_operations),
        "http_situations": compare_situations(report, manifest),
        "ownership_situations": {"observed": len(ownership_passed & ownership.keys()), "declared": len(ownership),
                                 "missing": sorted(ownership.keys() - ownership_passed)},
    }
    report["http_sessions"] = {
        role: {"status": verdict({http.get(case, "MISSING") for case in cases}),
               "cases": {case: http.get(case, "MISSING") for case in cases}}
        for role, cases in manifest.get("http_sessions", {}).items()
    }
    report["contract_drift"] = []
    for drift in manifest["contract_drift"]:
        observed = {row["actual_http"] for row in report["http"]
                    if row.get("operation") == drift["operation"] and "actual_http" in row}
        report["contract_drift"].append({**drift, "observed_http": sorted(observed),
                   "runtime_status": "MISSING" if not observed else "REVIEW"})
    failed = "FAIL" in http.values() or "FAIL" in report["maven"].values() or any(
        row["status"] == "FAIL" for row in report["criteria"].values()) or report["baseline"]["status"] == "FAIL"
    missing = (any(stage["status"] != "PASS" for stage in report["stages"].values())
               or bool(report["http_missing"]))
    if not selected:
        missing |= report.get("maven_exit") != 0
        missing |= any(row["status"] == "MISSING" for row in report["http_sessions"].values())
        if not quick:
            missing = bool(missing or report.get("zap", {}).get("status") != "PASS"
                           or report["coverage"]["zap_operations"]["missing"]
                           or report["coverage"]["http_situations"]["missing"]
                           or report["coverage"]["ownership_situations"]["missing"]
                           or report["baseline"]["status"] == "MISSING"
                           or any(status == "MISSING" for row in report["criteria"].values()
                                  for source, status in row["evidence"].items()
                                  if not source.startswith("browser:")))
    report["gate"] = ("MISSING" if report["cleanup"] != "PASS" or report.get("interrupted")
                      else "FAIL" if failed else "MISSING" if missing else "PASS")
    report["security_acceptance"] = security_acceptance(report, manifest["criteria"])
    report["acceptance"] = report["security_acceptance"]["status"]
