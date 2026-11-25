"""Synthetic qualification receipt controls, without product dispatch."""
from copy import deepcopy
import unittest

from qualification import classify, verify


class ReceiptTest(unittest.TestCase):
    def setUp(self):
        self.lane = "java"
        self.binding = {"product": "product", "framework": "framework"}
        self.spec = {"cases": ["required"], "fixture": "synthetic-unit"}
        self.source = {"mode": "local"}
        self.receipt = {
            "schema_version": 1, "mode": "routine", "lane": self.lane, "binding": self.binding,
            "fixture": self.spec["fixture"], "images": [], "source": self.source,
            "runtime": {
                "os": "Linux", "architecture": "amd64", "python": "3.13", "python_sha256": "a" * 64,
                "runner_image": None, "java": "openjdk 21.0.13", "java_sha256": "b" * 64,
                "maven_resolution": "wrapper-version-and-pom-bound; artifact content unrecorded",
            },
            "process_exit": 0, "observations": [{"case": "required", "status": "PASS"}],
            "cleanup": "VERIFIED", "status": "PASS", "reason": "CASES_VERIFIED",
            "duration_ms": 0, "release_acceptance": "NOT_EVALUATED",
        }

    def validate(self, receipt):
        return verify(receipt, self.lane, self.spec, self.binding, self.source)

    def test_keeps_execution_and_release_acceptance_separate(self):
        self.assertEqual(self.validate(self.receipt), "PASS")
        for claim in ("PASS", "FAIL", "MISSING"):
            with self.subTest(claim=claim), self.assertRaises(ValueError):
                self.validate(dict(self.receipt, release_acceptance=claim))

    def test_rejects_missing_or_malformed_receipt(self):
        for receipt in ({}, dict(self.receipt, observations="invalid")):
            with self.subTest(receipt=receipt), self.assertRaises(ValueError):
                self.validate(receipt)

    def test_rejects_wrong_revision_and_run(self):
        for field, value in (("binding", {"product": "wrong"}), ("source", {"mode": "github-actions"})):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.validate(dict(self.receipt, **{field: value}))

    def test_rejects_duplicate_case(self):
        records = self.receipt["observations"] * 2
        with self.assertRaises(ValueError):
            self.validate(dict(self.receipt, observations=records, status="ERROR", reason="DUPLICATE_CASE"))

    def test_rejects_missing_case_or_observation(self):
        for records in ([], [{"case": "required"}], [{"case": "required", "status": "MISSING"}]):
            with self.subTest(records=records), self.assertRaises(ValueError):
                self.validate(dict(self.receipt, observations=records))

    def test_rejects_inconsistent_process_exit(self):
        with self.assertRaises(ValueError):
            self.validate(dict(self.receipt, process_exit=1))

    def test_preserves_failed_assertion(self):
        failed = deepcopy(self.receipt)
        failed["observations"][0]["status"] = "FAIL"
        failed.update(process_exit=1, status="FAIL", reason="ASSERTION_FAILED")
        self.assertEqual(self.validate(failed), "FAIL")

    def test_cleanup_failure_invalidates_success(self):
        with self.assertRaises(ValueError):
            self.validate(dict(self.receipt, cleanup="FAILED"))
        self.assertEqual(classify([], [], 0, "FAILED"), ("ERROR", "CLEANUP_UNVERIFIED"))

    def test_preserves_blocked_capability(self):
        receipt = dict(self.receipt, process_exit=3, observations=[], status="BLOCKED",
                       reason="CAPABILITY_UNAVAILABLE")
        self.assertEqual(self.validate(receipt), "BLOCKED")
