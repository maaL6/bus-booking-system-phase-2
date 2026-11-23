"""Checks that evidence loss, assertion failures and passive alerts stay distinct."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import unittest

from assessment import assess, security_acceptance
from journeys import Journeys, fields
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
                self.wfile.write(b'{"id":42,"status":"CONFIRMED"}')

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
