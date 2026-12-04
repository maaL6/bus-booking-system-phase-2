"""Offline regressions for passive response assertions and verdicts."""

import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

from suite import REQUIRED_REDIS_CHECKS, Suite, matches_error


class BookingDenialContractTest(unittest.TestCase):
    path = "/api/bookings/17"
    message = "You do not have permission to perform this operation"

    def envelope(self):
        return {"timestamp": "2026-12-03T04:05:06.789Z", "status": 403, "error": "FORBIDDEN",
                "message": self.message, "path": self.path}

    def check(self, envelope):
        return matches_error(envelope, 403, "FORBIDDEN", self.message, self.path)

    def test_standard_denial_is_accepted(self):
        self.assertTrue(self.check(self.envelope()))

    def test_nested_private_marker_is_rejected(self):
        envelope = self.envelope()
        envelope["details"] = {"fixture": [{"passengerName": "Synthetic Passenger"}]}
        self.assertFalse(self.check(envelope))

    def test_known_fields_cannot_carry_arbitrary_values(self):
        for field in ("message", "path", "timestamp"):
            with self.subTest(field=field):
                envelope = self.envelope()
                envelope[field] = "Synthetic Passenger"
                self.assertFalse(self.check(envelope))


class RedisOutageEvidenceTest(unittest.TestCase):
    def test_failed_admin_baseline_preserves_failure_and_marks_required_outage_evidence_missing(self):
        with TemporaryDirectory() as root:
            output = Path(root)
            suite = Suite(SimpleNamespace(project="offline", env_file="unused", output=output,
                                          assignment="fixture", submission="fixture", case="offline"))

            def failed_baseline(_token):
                suite.expect("ROLE-06", False, returned_fixture_trip=False)
                return False

            with (patch.object(suite, "configure", return_value={}),
                  patch.object(suite, "traffic",
                               side_effect=lambda: suite.check_admin_and_redis_outage("admin", "passenger")),
                  patch.object(suite, "admin_read_policy", side_effect=failed_baseline),
                  patch.object(suite, "redis_outage_policy") as outage):
                self.assertEqual(suite.run(), 2)
                outage.assert_not_called()

            checks = json.loads((output / "checks.json").read_text())
            self.assertEqual(checks["results"], [
                {"id": "ROLE-06", "passed": False, "returned_fixture_trip": False}])
            self.assertEqual(checks["missing_required_checks"], ["DEP-01", "DEP-02", "DEP-03", "DEP-04"])
            verdict = json.loads((output / "verdict.json").read_text())
            self.assertEqual(verdict["verdict"], "invalid")
            self.assertIn("Required Redis outage checks absent", verdict["reason"])
            self.assertIn("ROLE-06", verdict["reason"])


class StagingWriteEvidenceTest(unittest.TestCase):
    def test_missing_write_evidence_blocks_candidate_even_if_outage_checks_passed(self):
        with TemporaryDirectory() as root:
            output = Path(root)
            suite = Suite(SimpleNamespace(project="offline", env_file="unused", output=output,
                                          assignment="fixture", submission="fixture", case="offline"))

            def only_outage_checks():
                for check_id in REQUIRED_REDIS_CHECKS:
                    suite.expect(check_id, True)

            with (patch.object(suite, "configure", return_value={}),
                  patch.object(suite, "traffic", side_effect=only_outage_checks)):
                self.assertEqual(suite.run(), 2)

            checks = json.loads((output / "checks.json").read_text())
            self.assertFalse(checks["missing_required_checks"])
            self.assertIn("CANCEL-OWNER-05", checks["missing_staging_write_checks"])
            self.assertTrue(all(check["passed"] for check in checks["results"]))
            verdict = json.loads((output / "verdict.json").read_text())
            self.assertEqual(verdict["verdict"], "invalid")
            self.assertIn("Required staging write checks absent", verdict["reason"])
