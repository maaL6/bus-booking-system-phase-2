"""Regression checks for the CI decision using synthetic report metadata."""

import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest


class ReportGateTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.operations = [
            {"method": "GET", "path": "/api/users/me", "observed": {"user:200": 1}},
            {"method": "GET", "path": "/api/admin/bookings", "observed": {"user:403": 1}},
        ]
        for name in ("report.html", "active-report.html"):
            (self.directory / name).write_text("<html></html>", encoding="utf-8")
        for name in ("report.json", "active-report.json"):
            self.write_json(name, {"@programName": "ZAP", "site": []})
        self.write_json("active-scans.json", {"scans": [{"state": "FINISHED", "progress": "100", "reqCount": "2"}]})
        self.write_json("coverage.json", {"operations": self.operations})

    def write_json(self, name, data):
        (self.directory / name).write_text(json.dumps(data), encoding="utf-8")

    def gate(self, *options):
        script = Path(__file__).with_name("check-zap-reports.py")
        return subprocess.run(
            [sys.executable, script, *options, self.directory], text=True, capture_output=True, timeout=5,
        )

    def test_clean_reports_pass(self):
        result = self.gate()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_passive_job_needs_only_the_passive_report_and_enforces_its_policy(self):
        for name in ("active-report.html", "active-report.json", "active-scans.json", "coverage.json"):
            (self.directory / name).unlink()
        result = self.gate("--passive-only")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.write_json("report.json", {"@programName": "ZAP", "site": [
            {"alerts": [{"riskcode": "2", "pluginid": "123"}]},
        ]})
        result = self.gate("--passive-only")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("report.json: rule 123 has risk 2", result.stderr)

    def test_reported_server_error_fails(self):
        self.operations[0]["observed"]["user:500"] = 2
        self.write_json("coverage.json", {"operations": self.operations, "unmatched_server_errors": {"503": 1}})
        result = self.gate()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("GET /api/users/me: 2 HTTP 500 responses", result.stderr)
        self.assertIn("Outside OpenAPI: 1 HTTP 503 responses", result.stderr)

    def test_missing_report_fails(self):
        (self.directory / "active-report.json").unlink()
        result = self.gate()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("active-report.json", result.stderr)

    def test_medium_alert_and_missing_control_fail(self):
        self.write_json("active-report.json", {"@programName": "ZAP", "site": [
            {"alerts": [{"riskcode": "2", "pluginid": "123"}]},
        ]})
        self.write_json("coverage.json", {"operations": self.operations[:1]})
        result = self.gate()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("rule 123 has risk 2", result.stderr)
        self.assertIn("missing user:403 for GET /api/admin/bookings", result.stderr)


if __name__ == "__main__":
    unittest.main()
