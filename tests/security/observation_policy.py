"""Reduce read-only projections for runtime, logging and scanner compatibility."""
from datetime import datetime, timedelta
import json
from pathlib import PurePosixPath
import re

from qualification import SHA256, unique_keys


EVENTS = {
    "login": {"allowed": {"authenticated"}, "denied": {"authentication_rejected"}},
    "access_denied": {"denied": {"authorization_denied"}},
    "rate_limited": {"denied": {"quota_exhausted"}},
    "role_changed": {"allowed": {"role_updated"}},
}
EVENT_FIELDS = {"security_event", "timestamp", "actor_alias", "operation", "outcome",
                "correlation_id", "reason_category"}
BASELINE_FIELDS = ("os", "architecture", "platform_manifest", "scanner_image_id", "scanner_version",
                   "addons_sha256", "openapi_sha256", "scope_sha256", "case_manifest_sha256",
                   "plan_sha256", "configuration_sha256", "mode")


def decision(status, reason, **observations):
    return {"status": status, "reason": reason, **observations}


def frames(capture):
    if not isinstance(capture, str) or capture and (not capture.endswith("\n") or "\r" in capture):
        raise ValueError("invalid JSON Lines framing")
    records = [json.loads(line, object_pairs_hook=unique_keys) for line in capture.split("\n")[:-1]]
    if any(not isinstance(record, dict) for record in records):
        raise ValueError("expected structured records")
    return records


def valid_event(event):
    try:
        timestamp = datetime.fromisoformat(event["timestamp"])
        return (
            event.keys() == EVENT_FIELDS
            and timestamp.utcoffset() == timedelta(0)
            and re.fullmatch(r"[a-z][a-z0-9_-]{0,31}", event["actor_alias"])
            and re.fullmatch(r"[a-z][a-z0-9_.-]{0,63}", event["operation"])
            and re.fullmatch(r"[a-f0-9]{32}", event["correlation_id"])
            and event["reason_category"] in EVENTS[event["security_event"]][event["outcome"]]
        )
    except (ValueError, TypeError, KeyError):
        return False


def evaluate_log(*, authority, observed_sink, control_capture, control_id, boundary_seen, expected, capture,
                 fixture_message=None, canaries=()):
    """Classify one isolated action and its sink capture. Never return captured data."""
    if not authority or authority != observed_sink or control_capture is None or capture is None:
        return decision("MISSING", "AUTHORITATIVE_SINK_UNAVAILABLE")
    if not isinstance(control_id, str) or not re.fullmatch(r"[a-f0-9]{32}", control_id):
        return decision("ERROR", "INVALID_CONTROL_IDENTITY")
    try:
        control = frames(control_capture)
    except ValueError:
        return decision("ERROR", "INVALID_DELIVERY_CONTROL")
    if control != [{"security_event": "sink_delivery_control", "correlation_id": control_id}]:
        return decision("MISSING", "POSITIVE_DELIVERY_UNCONFIRMED")
    if boundary_seen is not True:
        return decision("MISSING", "INPUT_BOUNDARY_UNOBSERVED")
    fields = EVENT_FIELDS - {"timestamp"}
    if (not isinstance(expected, dict) or expected.keys() != fields
            or not valid_event(dict(expected, timestamp="2000-01-01T00:00:00Z"))
            or expected["correlation_id"] == control_id
            or any(not isinstance(canary, str) or not canary for canary in canaries)):
        return decision("ERROR", "INVALID_EXPECTED_EVENT")
    try:
        rows = frames(capture)
    except ValueError:
        return decision("FAIL", "RECORD_FRAMING_INVALID", boundary_observed=True)
    serialized = json.dumps(rows, ensure_ascii=False)
    if any(canary in serialized for canary in canaries):
        return decision("FAIL", "SENSITIVE_CANARY_VISIBLE", boundary_observed=True)
    if not rows:
        return decision("REVIEW", "CORRELATED_EVENT_ABSENT", records=0)
    if len(rows) != 1:
        return decision("FAIL", "RECORD_COUNT_MISMATCH", records=len(rows))
    row = rows[0]
    if fixture_message is not None and row.pop("fixture_message", None) != fixture_message:
        return decision("FAIL", "STRUCTURED_FIELD_MISMATCH", records=1)
    if not valid_event(row):
        return decision("FAIL", "EVENT_SCHEMA_INVALID", records=1)
    if any(row[key] != value for key, value in expected.items()):
        return decision("FAIL", "EVENT_CORRELATION_OR_FIELDS_MISMATCH", records=1)
    return decision("PASS", "CORRELATED_STRUCTURED_EVENT_OBSERVED", records=1)


def evaluate_java_runtime(projection, approval):
    """Compare sanitized read-only observations with the owner's expected image and startup."""
    if not approval or projection is None:
        return decision("MISSING", "APPROVED_DEPLOYMENT_RUNTIME_REQUIRED")
    if not isinstance(projection, dict) or not isinstance(approval, dict):
        return decision("ERROR", "INVALID_RUNTIME_EVIDENCE")
    keys = ("image", "binary_sha256", "startup_sha256", "resolved_java", "effective_uid", "effective_gid")
    if any(projection.get(key) is None or approval.get(key) is None for key in keys):
        return decision("MISSING", "EFFECTIVE_IDENTITY_OR_STARTUP_UNOBSERVED")
    if (any(not isinstance(approval[key], str) or not SHA256.fullmatch(approval[key])
            for key in ("binary_sha256", "startup_sha256"))
            or not isinstance(approval["image"], str) or not re.fullmatch(r"sha256:[a-f0-9]{64}", approval["image"])
            or not isinstance(approval["resolved_java"], str) or not PurePosixPath(approval["resolved_java"]).is_absolute()
            or any(type(approval[key]) is not int or approval[key] < 0 for key in ("effective_uid", "effective_gid"))):
        return decision("ERROR", "INVALID_APPROVED_RUNTIME_IDENTITY")
    if projection["image"] != approval["image"]:
        return decision("ERROR", "IMAGE_MISMATCH")
    if any(projection[key] != approval[key] for key in keys[1:]):
        return decision("FAIL", "RESOLUTION_IDENTITY_OR_STARTUP_MISMATCH")
    paths = projection.get("ordered_search")
    expected_paths = approval.get("ordered_search")
    if not isinstance(expected_paths, list) or any(
        not isinstance(path, str) or not PurePosixPath(path).is_absolute() for path in expected_paths
    ):
        return decision("MISSING", "APPROVED_SEARCH_CONFIGURATION_REQUIRED")
    if isinstance(paths, list) and paths != expected_paths:
        return decision("FAIL", "EFFECTIVE_SEARCH_CONFIGURATION_MISMATCH")
    ownership = projection.get("ownership_and_write_access")
    if not isinstance(paths, list) or not isinstance(ownership, list) or not ownership or len(paths) != len(ownership) - 1:
        return decision("MISSING", "SEARCH_AND_PERMISSION_EVIDENCE_REQUIRED")
    if any(not isinstance(row, dict) for row in ownership):
        return decision("ERROR", "INVALID_PERMISSION_EVIDENCE")
    if [row.get("path") for row in ownership] != paths + [approval["resolved_java"]]:
        return decision("ERROR", "SEARCH_PERMISSION_ORDER_MISMATCH")
    for row in ownership:
        if (type(row.get("owner_uid")) is not int or row["owner_uid"] < 0
                or row.get("acl_and_mounts_reviewed") is not True
                or type(row.get("unauthorized_write")) is not bool):
            return decision("MISSING", "EFFECTIVE_PERMISSIONS_UNOBSERVED")
    if any(row["unauthorized_write"] for row in ownership):
        return decision("FAIL", "UNAUTHORIZED_WRITE_OBSERVED")
    return decision("PASS", "APPROVED_RUNTIME_RESOLUTION_OBSERVED", entries=len(ownership))


def baseline_compatibility(current, approved):
    if not approved or approved.get("approved") is not True:
        return decision("REVIEW", "NO_APPROVED_BASELINE")
    if any(not current.get(key) or not approved.get(key) for key in BASELINE_FIELDS):
        return decision("MISSING", "BASELINE_IDENTITY_INCOMPLETE")
    mismatched = [key for key in BASELINE_FIELDS if current[key] != approved[key]]
    if mismatched:
        return decision("MISSING", "BASELINE_INCOMPATIBLE", fields=mismatched)
    return decision("REVIEW", "COMPATIBLE_BASELINE_REQUIRES_ALERT_TRIAGE")
