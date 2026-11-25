"""Synthetic controls for non-promotable runtime and logging evidence."""
from copy import deepcopy
import json
import unittest

from observation_policy import BASELINE_FIELDS, EVENTS, baseline_compatibility, evaluate_java_runtime, evaluate_log


class LoggingPolicyTest(unittest.TestCase):
    def setUp(self):
        self.expected = {"security_event": "login", "actor_alias": "fixture-user", "operation": "auth.login",
                         "outcome": "allowed", "reason_category": "authenticated", "correlation_id": "a" * 32}
        self.event = dict(self.expected, timestamp="2026-11-25T01:00:00Z")
        self.control = "b" * 32
        self.args = dict(authority="synthetic-json-lines", observed_sink="synthetic-json-lines",
                         control_capture=self.line({"security_event": "sink_delivery_control",
                                                    "correlation_id": self.control}),
                         control_id=self.control, boundary_seen=True, expected=self.expected,
                         capture=self.line(self.event))

    @staticmethod
    def line(record):
        return json.dumps(record) + "\n"

    def check(self, status, reason, **changes):
        result = evaluate_log(**(self.args | changes))
        self.assertEqual((result["status"], result["reason"]), (status, reason))
        self.assertNotIn("fixture-user", json.dumps(result))
        return result

    def test_accepts_each_named_event_and_login_outcome(self):
        for name, outcomes in EVENTS.items():
            for outcome, reasons in outcomes.items():
                expected = dict(self.expected, security_event=name, outcome=outcome,
                                reason_category=next(iter(reasons)))
                with self.subTest(name=name, outcome=outcome):
                    self.check("PASS", "CORRELATED_STRUCTURED_EVENT_OBSERVED",
                               expected=expected, capture=self.line(dict(self.event, **expected)))

    def test_missing_delivery_and_unobserved_boundary_are_distinct(self):
        self.check("MISSING", "AUTHORITATIVE_SINK_UNAVAILABLE", authority=None)
        self.check("MISSING", "AUTHORITATIVE_SINK_UNAVAILABLE", observed_sink="other")
        self.check("MISSING", "POSITIVE_DELIVERY_UNCONFIRMED", control_capture="")
        self.check("MISSING", "INPUT_BOUNDARY_UNOBSERVED", boundary_seen=False)

    def test_delivered_sink_with_no_event_preserves_review(self):
        self.check("REVIEW", "CORRELATED_EVENT_ABSENT", capture="")

    def test_exact_structured_value_preserves_record_boundaries(self):
        message = "first line\r\nsecond line | synthetic"
        self.check("PASS", "CORRELATED_STRUCTURED_EVENT_OBSERVED",
                   fixture_message=message, capture=self.line(dict(self.event, fixture_message=message)))
        self.check("FAIL", "STRUCTURED_FIELD_MISMATCH", fixture_message=message)
        self.check("FAIL", "RECORD_COUNT_MISMATCH", capture=self.line(self.event) * 2)
        self.check("FAIL", "RECORD_FRAMING_INVALID", capture=self.line(self.event)[:-1])
        self.check("FAIL", "RECORD_FRAMING_INVALID", capture=self.line(self.event).replace("\n", "\r\n"))
        self.check("FAIL", "RECORD_FRAMING_INVALID", capture='{"x":1,"x":2}\n')

    def test_schema_correlation_and_canaries_are_independent(self):
        self.check("FAIL", "EVENT_CORRELATION_OR_FIELDS_MISMATCH",
                   capture=self.line(dict(self.event, correlation_id="c" * 32)))
        self.check("FAIL", "EVENT_SCHEMA_INVALID", capture=self.line(dict(self.event, unexpected="extra")))
        self.check("FAIL", "EVENT_SCHEMA_INVALID", capture=self.line(dict(self.event, timestamp="2026-11-25")))
        result = self.check("FAIL", "SENSITIVE_CANARY_VISIBLE",
                            capture=self.line(dict(self.event, unexpected="example_canary")),
                            canaries=("example_canary",))
        self.assertNotIn("example_canary", json.dumps(result))


class RuntimePolicyTest(unittest.TestCase):
    def setUp(self):
        self.approval = dict(image="sha256:" + "a" * 64, binary_sha256="b" * 64, startup_sha256="c" * 64,
                             resolved_java="/approved/bin/java", effective_uid=1000, effective_gid=1000,
                             ordered_search=["/controlled/bin"])
        self.observed = self.approval | {
            "ordered_search": ["/controlled/bin"],
            "ownership_and_write_access": [
                dict(path=path, owner_uid=0, acl_and_mounts_reviewed=True, unauthorized_write=False)
                for path in ("/controlled/bin", "/approved/bin/java")
            ],
        }

    def test_effective_runtime_needs_image_and_permissions(self):
        self.assertEqual(evaluate_java_runtime(None, self.approval)["status"], "MISSING")
        self.assertEqual(evaluate_java_runtime(self.observed, None)["status"], "MISSING")
        self.assertEqual(evaluate_java_runtime(self.observed, self.approval)["status"], "PASS")
        partial = deepcopy(self.observed)
        partial["ownership_and_write_access"][0]["acl_and_mounts_reviewed"] = False
        self.assertEqual(evaluate_java_runtime(partial, self.approval)["status"], "MISSING")

    def test_runtime_wrong_image_and_unsafe_permissions_cannot_pass(self):
        changed = self.observed | {"image": "sha256:" + "d" * 64}
        self.assertEqual(evaluate_java_runtime(changed, self.approval)["reason"], "IMAGE_MISMATCH")
        different_search = self.observed | {"ordered_search": ["/different/bin"]}
        self.assertEqual(evaluate_java_runtime(different_search, self.approval)["reason"],
                         "EFFECTIVE_SEARCH_CONFIGURATION_MISMATCH")
        wrong_order = self.observed | {"ownership_and_write_access":
                                      list(reversed(self.observed["ownership_and_write_access"]))}
        self.assertEqual(evaluate_java_runtime(wrong_order, self.approval)["reason"], "SEARCH_PERMISSION_ORDER_MISMATCH")
        writable = deepcopy(self.observed)
        writable["ownership_and_write_access"][0]["unauthorized_write"] = True
        self.assertEqual(evaluate_java_runtime(writable, self.approval)["status"], "FAIL")


class BaselinePolicyTest(unittest.TestCase):
    def test_every_platform_and_configuration_field_must_match(self):
        current = dict.fromkeys(BASELINE_FIELDS, "fixture-value")
        approved = current | {"approved": True}
        self.assertEqual(baseline_compatibility(current, None)["reason"], "NO_APPROVED_BASELINE")
        self.assertEqual(baseline_compatibility(current, approved)["status"], "REVIEW")
        for field in BASELINE_FIELDS:
            with self.subTest(field=field):
                result = baseline_compatibility(current | {field: "different"}, approved)
                self.assertEqual(result, dict(status="MISSING", reason="BASELINE_INCOMPATIBLE", fields=[field]))
        self.assertEqual(baseline_compatibility({}, approved)["reason"], "BASELINE_IDENTITY_INCOMPLETE")
