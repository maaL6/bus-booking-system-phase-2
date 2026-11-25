"""Checks that evidence loss, assertion failures and passive alerts stay distinct."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import json
import unittest
from unittest.mock import patch

from assessment import assess, security_acceptance, security_event_observation
from journeys import Journeys, fields, one_booking_history
from run import exit_code
from traffic import ORIGIN, SELF_CHECK, archive, entry, filter_alerts, reconcile, Response

OP = "GET /api/bookings/{bookingId}"
CRITERION = "SEC-A01-02"


class ReportTest(unittest.TestCase):
    def setUp(self):
        self.manifest = {
            "criteria": {CRITERION: {"http": ["owner-reads"], "title": "Booking owner"}},
            "operations": {OP: {"situations": {"owner": [200]}}},
            "long_required": [],
            "contract_drift": [],
        }
        self.report = {
            "mode": "standard", "cleanup": "PASS", "scope": {"operations": [OP]},
            "http": [{"id": "owner-reads", "status": "PASS", "operation": OP,
                      "persona": "owner", "actual_http": 200}],
            "maven": {}, "maven_exit": 0, "stages": {},
            "zap": {"status": "PASS", "operations": [OP], "alerts": []},
        }

    def test_complete_evidence_passes(self):
        assess(self.report, self.manifest)
        self.assertEqual(self.report["gate"], "PASS")
        self.assertEqual(self.report["acceptance"], "MISSING")

    def test_missing_exchange_is_not_a_failed_security_assertion(self):
        self.report["zap"].update(operations=[], status="MISSING")
        assess(self.report, self.manifest)
        self.assertEqual(self.report["gate"], "MISSING")
        self.assertEqual(self.report["criteria"][CRITERION]["status"], "PASS")

    def test_valid_status_with_wrong_content_fails(self):
        self.report["http"][0]["status"] = "FAIL"
        assess(self.report, self.manifest)
        self.assertEqual(self.report["gate"], "FAIL")
        self.assertEqual(self.report["criteria"][CRITERION]["status"], "FAIL")

    def test_exact_401_does_not_satisfy_403(self):
        self.manifest["operations"][OP]["situations"] = {"owner": [401, 403]}
        self.report["http"][0]["actual_http"] = 401
        assess(self.report, self.manifest)
        self.assertEqual(self.report["coverage"]["http_situations"], {
            "declared": 2, "observed": 1, "missing": [
                {"operation": OP, "persona": "owner", "expected_http": 403},
            ],
        })
        self.assertEqual(self.report["gate"], "MISSING")

    def test_claimed_pass_needs_required_assertion_and_exact_pair(self):
        self.manifest["required_response_assertions"] = {"owner-reads": ["case_invariant"]}
        row = self.report["http"][0]
        for expected, assertion in ((200, None), (200, False), (200, 1), (201, True)):
            with self.subTest(expected=expected, assertion=assertion):
                row.update(expected_http=expected, assertion={"case_invariant": assertion})
                assess(self.report, self.manifest)
                self.assertEqual(self.report["http_case_status"]["owner-reads"], "MISSING")
                self.assertEqual(self.report["gate"], "MISSING")
        row.update(expected_http=200, assertion={"case_invariant": True})
        assess(self.report, self.manifest)
        self.assertEqual(self.report["http_case_status"]["owner-reads"], "PASS")

    def test_state_case_needs_distinct_postgresql_phases(self):
        self.manifest["criteria"][CRITERION]["http"].append("state")
        self.manifest["required_state_phases"] = {"state": ["before", "after"]}
        phase = {"id": "state", "source": "postgresql", "phase": "before",
                 "status": "PASS", "state_matches": True}
        self.report["http"].extend([phase, phase.copy()])
        assess(self.report, self.manifest)
        self.assertEqual(self.report["http_case_status"]["state"], "MISSING")
        self.report["http"][-1]["phase"] = "after"
        assess(self.report, self.manifest)
        self.assertEqual(self.report["http_case_status"]["state"], "PASS")
        del self.report["http"][-1]["state_matches"]
        assess(self.report, self.manifest)
        self.assertEqual(self.report["http_case_status"]["state"], "MISSING")
        self.report["http"][-1]["status"] = "FAIL"
        assess(self.report, self.manifest)
        self.assertEqual(self.report["gate"], "FAIL")

    def test_persisted_summary_must_agree_with_claimed_pass(self):
        case = "booking-committed-boundary"
        self.manifest["criteria"][CRITERION]["http"].append(case)
        self.manifest["required_state_phases"] = {case: ["owner_created"]}
        row = dict(id=case, source="postgresql", phase="owner_created", status="PASS",
                   state_matches=True, expected_seats=1, actual_seats=2, expected_bookings=1,
                   actual_bookings=1, booking_rows_match=True)
        self.report["http"].append(row)
        assess(self.report, self.manifest)
        self.assertEqual(self.report["http_case_status"][case], "MISSING")
        row["actual_seats"] = 1
        assess(self.report, self.manifest)
        self.assertEqual(self.report["http_case_status"][case], "PASS")

    def test_log_delivery_and_event_witnesses_are_distinct(self):
        actions = [{"request": {"method": "POST", "url": ORIGIN + "/api/auth/login"},
                    "response": {"status": 200}}]
        missing = security_event_observation("", actions, [])
        self.assertEqual(missing["status"], "MISSING")
        self.assertFalse(missing["startup_delivery_control"])
        started = 'Tomcat started on port 1234'
        absent = security_event_observation(started, actions, [])
        self.assertEqual(absent["reason"], "exercised_actions_without_named_records")
        self.assertEqual(absent["events"]["login"], {"action_witnesses": 1, "named_records": 0})
        logs = started + '\n{"security_event":"login"}\nsecurity_event=login_extra'
        present = security_event_observation(logs, actions, [])
        self.assertEqual(present["events"]["login"], {"action_witnesses": 1, "named_records": 1})
        self.assertEqual(present["status"], "REVIEW")
        self.assertFalse(present["event_correlation_verified"])

    def test_archive_multiplicity_and_report_redaction(self):
        response = Response(200, {"content-type": "application/json"}, '{"fixture":"synthetic"}')
        message = entry("GET", "/api/bookings/42?q=private", [], "", list(response.headers.items()), response, 0)
        sent = archive([message, message])["log"]["entries"]
        self.assertEqual(reconcile(sent, sent, {OP})["missing"], 0)
        self.assertEqual(reconcile(sent, sent[1:], {OP})["missing"], 1)
        raw = {"site": [{"alerts": [{"pluginid": "10021", "riskcode": "1", "confidence": "2", "instances": [
            {"uri": ORIGIN + SELF_CHECK, "method": "GET"},
            {"uri": ORIGIN + "/api/bookings/42?q=private", "method": "GET", "evidence": "private"},
        ]}]}]}
        sentinel, alerts = filter_alerts(raw, {OP})
        self.assertTrue(sentinel)
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0]["operation"], OP)
        self.assertNotIn("private", str(alerts))

    def test_quality_gate_detects_missing_no_store_over_loopback(self):
        self.report["mode"] = "full"

        class FixtureResponse(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                if self.server.no_store:
                    self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(json.dumps(booking_body()).encode())

            def log_message(self, *_):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), FixtureResponse) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                observed = {}
                for variant, no_store in (("control", True), ("header_removed", False)):
                    with self.subTest(variant=variant):
                        server.no_store = no_store
                        journey = Journeys(server.server_port, None, {OP}, {}, None, progress=lambda _: None)
                        journey.call("owner-reads", "GET", "/api/bookings/42", 200, persona="owner",
                                     sensitive=True, verify=lambda body, _: fields(body, id=42, status="CONFIRMED"))
                        self.report["http"] = journey.results
                        assess(self.report, self.manifest)
                        case = journey.results[0]
                        observed[variant] = {
                            "http_status": case["actual_http"], "case": case["status"],
                            "no_store_assertion": case["assertion"]["no_store"],
                            "execution": self.report["gate"], "acceptance": self.report["acceptance"],
                        }
                self.assertEqual(observed["control"], {"http_status": 200, "case": "PASS",
                                 "no_store_assertion": True, "execution": "PASS", "acceptance": "MISSING"})
                self.assertEqual(observed["header_removed"], {"http_status": 200, "case": "FAIL",
                                 "no_store_assertion": False, "execution": "FAIL", "acceptance": "FAIL"})
                print(f"Loopback cache-policy regression evidence: {observed}", flush=True)
            finally:
                server.shutdown()
                thread.join(timeout=5)


def booking_body():
    return {"id": 42, "bookingCode": "fixture-code", "tripId": 7, "passengerName": "Fixture",
            "passengerPhone": "0901234567", "quantity": 2, "unitPrice": 125, "totalAmount": 250,
            "status": "CONFIRMED", "bookedAt": "2026-11-25T09:00:00"}


class ResponseObligationTest(unittest.TestCase):
    def setUp(self):
        self.journey = Journeys(None, None, {OP}, {"user": "canary-fixture-secret"}, None,
                               progress=lambda _: None,
                               required_response={"owner-reads": ["case_invariant", "response_fields", "no_store"]})

    def observe(self, body, status, *, verify=None, headers=None):
        headers = headers or {"content-type": "application/json", "cache-control": "no-store"}
        response = Response(status, headers, json.dumps(body))
        capture = entry("GET", "/api/bookings/42", [], "", list(headers.items()), response, 0)
        with patch("journeys.exchange", return_value=(response, capture)):
            self.journey.call("owner-reads" if status == 200 else "denied", "GET", "/api/bookings/42",
                              status, sensitive=True, verify=verify)
        return self.journey.results[-1]

    def test_required_predicate_is_neither_optional_nor_replaced_by_shape(self):
        omitted = self.observe(booking_body(), 200)
        self.assertEqual(omitted["status"], "MISSING")
        self.assertIsNone(omitted["assertion"]["case_invariant"])
        verify = lambda body, _: fields(body, id=42, totalAmount=250)
        self.assertEqual(self.observe(booking_body(), 200, verify=verify)["status"], "PASS")
        for body in ({**booking_body(), "id": 99},
                     {**booking_body(), "documentedLater": "fixture"},
                     {**booking_body(), "passengerName": "canary-fixture-secret"}):
            with self.subTest(body=body):
                result = self.observe(body, 200, verify=verify)
                self.assertEqual(result["status"], "FAIL")
                self.assertNotIn("canary-fixture-secret", json.dumps(result))

    def test_error_distinguishes_shape_and_disclosure(self):
        body = {"timestamp": "2026-11-25T02:00:00Z", "status": 403, "error": "FORBIDDEN",
                "message": "You do not have permission to perform this operation", "path": "/api/bookings/42"}
        self.assertEqual(self.observe(body, 403)["status"], "PASS")
        for message in ("detail canary-fixture-secret", "database response SQLSTATE",
                        "Caused by: org.postgresql.PSQLException"):
            observed = self.observe({**body, "message": message}, 403)
            self.assertEqual(observed["status"], "FAIL")
            self.assertTrue(observed["assertion"]["error_contract"])
            self.assertFalse(observed["assertion"]["no_fixture_disclosure"])
        observed = self.observe({**body, "extra": "unexpected"}, 403)
        self.assertFalse(observed["assertion"]["error_contract"])
        self.assertTrue(observed["assertion"]["no_fixture_disclosure"])

    def test_history_requires_entire_fixture_membership_and_totals(self):
        row = booking_body()
        row.pop("unitPrice")
        page = {"page": 0, "size": 20, "totalElements": 1, "totalPages": 1,
                "hasNext": False, "content": [row]}
        self.assertTrue(one_booking_history(page, 42, 7, 2, 250))
        self.assertFalse(one_booking_history({**page, "content": [row, {**row, "id": 99}]}, 42, 7, 2, 250))
        self.assertFalse(one_booking_history({**page, "totalElements": 2}, 42, 7, 2, 250))


class SecurityAcceptanceTest(unittest.TestCase):
    def setUp(self):
        self.report = {
            "gate": "PASS", "mode": "full", "criteria": {CRITERION: {"status": "PASS"}},
            "baseline": {"status": "PASS"}, "contract_drift": [], "maven": {}, "http_case_status": {},
            "capabilities": {"authenticated_active_dast": {"status": "PASS"}},
        }

    def test_all_explicit_requirements_can_pass(self):
        result = security_acceptance(self.report, [CRITERION])
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["blockers"], [])
        self.assertEqual(exit_code({**self.report, "acceptance": result["status"]}, True), 0)

    def test_review_and_missing_are_preserved(self):
        for state in ("REVIEW", "MISSING", "FAIL"):
            with self.subTest(state=state):
                self.report["criteria"][CRITERION]["status"] = state
                result = security_acceptance(self.report, [CRITERION])
                self.assertEqual(result["status"], state)
                self.assertEqual(result["blockers"], [{"id": CRITERION, "status": state}])
                self.assertEqual(self.report["criteria"][CRITERION]["status"], state)
                assessed = {**self.report, "acceptance": state}
                self.assertEqual(exit_code(assessed, False), 0)
                self.assertEqual(exit_code(assessed, True), 3)

    def test_baseline_and_alert_review_block_acceptance(self):
        self.report["baseline"] = {"status": "REVIEW", "reason": "no_reviewed_baseline"}
        self.report["zap"] = {"alerts": [{"rule_id": "10021", "operation": OP, "triage": {"status": "REVIEW"}}]}
        result = security_acceptance(self.report, [CRITERION])
        self.assertEqual(result["status"], "REVIEW")
        self.assertEqual([item["id"] for item in result["blockers"]], ["passive_baseline", "passive_alert:1"])

    def test_passive_success_does_not_satisfy_authenticated_active_evidence(self):
        self.report["zap"] = {"status": "PASS"}
        self.report["capabilities"] = {"active_scan": {"status": "PASS"}}
        result = security_acceptance(self.report, [CRITERION])
        self.assertEqual(result["status"], "MISSING")
        self.assertEqual(result["blockers"], [{"id": "authenticated_active_dast", "status": "MISSING"}])

    def test_quick_and_contract_drift_block_acceptance(self):
        self.report["mode"] = "quick"
        self.report["contract_drift"] = [{"operation": OP, "runtime_status": "REVIEW"}]
        result = security_acceptance(self.report, [CRITERION])
        self.assertEqual(result["status"], "MISSING")
        self.assertEqual([item["id"] for item in result["blockers"]], ["qualification_mode", "contract_drift:1"])

    def test_assertion_failure_remains_visible_if_execution_is_incomplete(self):
        self.report["gate"] = "MISSING"
        self.report["http_case_status"] = {"failed-before-cleanup": "FAIL"}
        result = security_acceptance(self.report, [CRITERION])
        self.assertEqual(result["status"], "FAIL")
        self.assertEqual([item["id"] for item in result["blockers"]], ["execution", "failed_assertions"])
        self.assertEqual(exit_code({**self.report, "acceptance": result["status"]}, True), 2)


if __name__ == "__main__":
    unittest.main()
