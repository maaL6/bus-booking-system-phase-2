"""Receipt gate controls through the same CLI as the PR workflow."""

import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


RUNNER = Path(__file__).with_name("run.py")
CASE_IDS = ("profile-read", "booking-read-owner")


class VerifyReceiptTests(unittest.TestCase):
    def setUp(self):
        self.receipt = {
            "status": "PASS",
            "fixture": {"backendReady": True},
            "cleanup": {"processes": True, "containers": True},
            "cases": [
                {"caseId": case_id, "status": "PASS", "reason": "CACHE_NO_STORE_PRESENT",
                 "identityMatches": True, "cacheControl": ["no-store"]}
                for case_id in CASE_IDS
            ],
        }

    def verify(self, receipt, *arguments):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "receipt.json"
            path.write_text(json.dumps(receipt), encoding="utf-8")
            return subprocess.run([sys.executable, str(RUNNER), "--verify", str(path), *arguments],
                                  capture_output=True, check=False, timeout=10).returncode

    def test_accepts_both_cases_and_an_explicit_single_case(self):
        self.assertEqual(self.verify(self.receipt), 0)
        self.receipt["cases"].pop()
        self.assertEqual(self.verify(self.receipt, "--case", CASE_IDS[0]), 0)

    def test_rejects_false_or_incomplete_pass(self):
        mutations = {
            "failed suite": lambda value: value.update(status="FAIL"),
            "backend down": lambda value: value["fixture"].update(backendReady=False),
            "missing readiness": lambda value: value["fixture"].clear(),
            "truthy readiness": lambda value: value["fixture"].update(backendReady="true"),
            "processes left": lambda value: value["cleanup"].update(processes=False),
            "containers left": lambda value: value["cleanup"].update(containers=False),
            "cleanup error": lambda value: value["cleanup"].update(error="FIXTURE_CLEANUP_ERROR"),
            "missing case": lambda value: value["cases"].pop(),
            "duplicate case": lambda value: value["cases"][1].update(caseId=CASE_IDS[0]),
            "wrong reason": lambda value: value["cases"][0].update(reason="CACHE_NO_STORE_MISSING"),
            "wrong identity": lambda value: value["cases"][0].update(identityMatches=False),
            "missing directive": lambda value: value["cases"][0].update(cacheControl=["no-cache"]),
        }
        for name, mutate in mutations.items():
            with self.subTest(name=name):
                receipt = copy.deepcopy(self.receipt)
                mutate(receipt)
                self.assertEqual(self.verify(receipt), 1)
