import unittest

from gate import findings, operations, reconcile, verdict
from journeys import ORIGIN, SELF_CHECK, CheckError, directives, har_entry


def entry(path, request_id=None):
    fields = [("X-Request-ID", request_id)] if request_id else []
    return har_entry("GET", path, [], b"", 200, "OK", fields, "")


class GateTests(unittest.TestCase):
    def setUp(self):
        self.entries = {
            "owner": entry("/api/bookings/2", "request-owner"),
            "admin": entry("/api/bookings/2", "request-admin"),
            "control": entry(SELF_CHECK),
        }
        self.cases = {actor: {"operation": "GET /api/bookings/{bookingId}", "checks": {"status": True}}
                      for actor in ("owner", "admin")}

    def test_same_method_route_and_status_require_separate_witnesses(self):
        copied = [self.entries["owner"], self.entries["owner"], self.entries["control"]]
        reconciliation = reconcile(self.entries, copied, self.cases)
        self.assertEqual(reconciliation, {"sent": 3, "exported": 3, "missing": 1, "unexpected": 1})
        self.assertFalse(self.cases["owner"]["observedByZap"])
        self.assertFalse(self.cases["admin"]["observedByZap"])

    def test_passive_result_keeps_unknown_rules_and_omits_control(self):
        native = {"site": [{"alerts": [
            {"pluginid": "10021", "riskcode": "1", "confidence": "2",
             "instances": [{"method": "GET", "uri": ORIGIN + SELF_CHECK}]},
            {"pluginid": "10015", "alertRef": "10015-1", "riskcode": "1", "confidence": "2",
             "instances": [{"method": "GET", "uri": ORIGIN + "/api/bookings/2", "evidence": "private marker"}]},
        ]}]}
        control, alerts = findings(native, self.entries, self.cases)
        self.assertTrue(control)
        self.assertEqual(alerts, [{"ruleId": "10015", "alertRef": "10015-1", "risk": "Low", "confidence": 2,
                                   "operation": "GET /api/bookings/{bookingId}", "instances": 1}])
        native["site"][0]["alerts"][1]["instances"][0]["uri"] = ORIGIN + "/api/bookings/3"
        with self.assertRaises(CheckError):
            findings(native, self.entries, self.cases)

    def test_distinguish_incomplete_evidence_contract_failure_and_advisory_alerts(self):
        history = reconcile(self.entries, list(self.entries.values()), self.cases)
        receipt = {"cases": self.cases, "coverage": {"missing": []},
                   "zap": {"exitCode": 0, "controlPassed": True, "history": history},
                   "alerts": [{"risk": "Medium"}]}
        self.assertEqual(verdict(receipt), "PASS")
        receipt["alerts"][0]["risk"] = "High"
        self.assertEqual(verdict(receipt), "FAIL")
        receipt["alerts"].clear()
        receipt["coverage"]["missing"].append("POST /api/bookings")
        self.assertEqual(verdict(receipt), "FAIL")
        receipt["zap"]["controlPassed"] = False
        self.assertEqual(verdict(receipt), "ERROR")

    def test_openapi_boundary_and_exact_cache_directive(self):
        declared = operations({"paths": {"/api/bookings": {"post": {}, "parameters": []},
                                         "/error": {"get": {}}}})
        self.assertEqual(declared, {"POST /api/bookings"})
        self.assertNotIn("no-store", directives(["private, x-no-store, max-age=30"]))
        self.assertIn("no-store", directives(["private", "No-Store, max-age=0"]))
