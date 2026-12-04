import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import generate


class ReportTest(unittest.TestCase):
    sha = "f45f6993c0128e71a7e367e2be9c5eb32a2081c9"
    repo = "maaL6/bus-booking-system-phase-2"

    def test_selects_latest_matching_workflow_on_security(self):
        run = {
            "id": 1,
            "path": ".github/workflows/zap-baseline.yml",
            "created_at": "2026-12-04T00:00:00Z",
            "head_sha": self.sha,
            "head_branch": "security",
            "head_repository": {"full_name": self.repo},
        }
        current = dict(run, id=2, path=".github/workflows/active-dast.yaml")
        other_sha = dict(current, id=3, head_sha="a" * 40)
        with patch.object(generate, "pages", return_value=[run, current, other_sha]):
            self.assertEqual(generate.latest_runs(self.repo, self.sha), {"Active DAST": current})

    def test_formats_alerts_and_reviewed_observations(self):
        alerts = {"alerts": [
            {"rule_id": "10111", "risk": "Informational", "confidence": "High",
             "cwe_id": None, "route": "/api/auth/login"},
        ]}
        run = {"status": "completed"}
        artifacts = [
            ("zap-evidence-clean-1", "https://example.com/1", alerts),
            ("zap-evidence-clean-2", "https://example.com/2", alerts),
        ]
        with tempfile.TemporaryDirectory() as workspace:
            output = Path(workspace) / "report.md"
            args = ["generate.py", "--repo", self.repo, "--sha", self.sha, "--output", str(output)]
            with (
                patch.object(sys, "argv", args),
                patch.object(generate, "latest_runs", return_value={"Passive DAST": run}),
                patch.object(generate, "source_reports", return_value=artifacts),
            ):
                generate.main()
            report = output.read_text(encoding="utf-8")
        self.assertEqual(
            [line for line in report.splitlines() if line.startswith("## ")],
            ["## ZAP", "## Semgrep", "## Quan sát"],
        )
        self.assertEqual(report.count("Rule `10111`"), 1)
        self.assertIn("`risk: Informational`", report)
        self.assertIn("https://example.com/1", report)
        self.assertIn("https://example.com/2", report)
        self.assertIn("**Nghi ngờ · Path Traversal.**", report)

    def test_require_complete_skips_report_for_partial_results(self):
        with tempfile.TemporaryDirectory() as workspace:
            output = Path(workspace) / "report.md"
            args = ["generate.py", "--repo", self.repo, "--sha", self.sha,
                    "--output", str(output), "--require-complete"]
            with (
                patch.object(sys, "argv", args),
                patch.object(generate, "latest_runs", return_value={}),
                patch("builtins.print"),
            ):
                generate.main()
            self.assertFalse(output.exists())

    def test_run_id_uses_artifacts_from_the_current_run(self):
        with tempfile.TemporaryDirectory() as workspace:
            output = Path(workspace) / "report.md"
            args = ["generate.py", "--repo", self.repo, "--sha", self.sha,
                    "--output", str(output), "--run-id", "123"]
            with (patch.object(sys, "argv", args),
                  patch.object(generate, "latest_runs") as latest,
                  patch.object(generate, "source_reports", return_value=[]) as sources):
                generate.main()
            latest.assert_not_called()
            self.assertEqual(sources.call_count, 3)
            for call in sources.call_args_list:
                self.assertEqual(call.args[1]["id"], 123)
                self.assertEqual(call.args[1]["head_sha"], self.sha)
            self.assertIn(self.sha, output.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
