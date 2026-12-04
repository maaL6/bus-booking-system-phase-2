#!/usr/bin/env python3
"""Send fixed application traffic through ZAP and retain an allowlisted evidence record."""

import argparse
import json
import os
import re
import secrets
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode, urlsplit


TARGET = "http://gateway:8080"
SCOPE = r"http://gateway:8080(?:/.*)?"
PASSENGER_EMAIL = "passenger@example.com"
ROOT_EMAIL = "classroom-root@example.com"
PROFILE_FIELDS = {"id", "fullName", "email", "phone", "role", "emailVerified"}
TRIP_FIELDS = {"id", "routeId", "vehicleId", "route", "vehicle", "origin", "destination", "vehicleType",
               "operatorName", "departureTime", "arrivalTime", "price", "availableSeats", "status"}
ADMIN_TRIPS = "/api/admin/trips?page=0&size=1"
REQUIRED_REDIS_CHECKS = ("DEP-01", "DEP-02", "DEP-03", "DEP-04")
REQUIRED_STAGING_WRITES = (
    "PROFILE-WRITE-00", "PROFILE-WRITE-01", "PROFILE-WRITE-02", "PROFILE-WRITE-03",
    "CANCEL-OWNER-01", "CANCEL-OWNER-02", "CANCEL-OWNER-03", "CANCEL-OWNER-04", "CANCEL-OWNER-05",
    "CANCEL-ADMIN-00", "CANCEL-ADMIN-02", "CANCEL-ADMIN-03", "CANCEL-ADMIN-04",
    "CANCEL-ROOT-00", "CANCEL-ROOT-02", "CANCEL-ROOT-03", "CANCEL-ROOT-04",
    "TRIP-WRITE-01", "TRIP-WRITE-02", "TRIP-WRITE-03", "TRIP-WRITE-04", "TRIP-WRITE-05",
    "TRIP-WRITE-06", "TRIP-WRITE-07", "TRIP-WRITE-08", "TRIP-WRITE-09",
    "BOOK-WRITE-01", "BOOK-WRITE-02", "BOOK-WRITE-03", "BOOK-WRITE-04",
    "ROLE-WRITE-01", "ROLE-WRITE-02", "ROLE-WRITE-03", "ROLE-WRITE-04", "ROLE-WRITE-05",
)
REQUIRED_GATEWAY_CHECKS = (
    "REGISTER-01", "REGISTER-02", "REGISTER-03", "REGISTER-04", "OTP-01", "OTP-02", "OTP-03", "OTP-04", "OTP-05", "OTP-06",
    "OTP-07", "OTP-08", "OTP-09", "HISTORY-01", "HISTORY-02", "HISTORY-03", "HISTORY-04",
    "HISTORY-05", "HISTORY-06", "PRIV-READ-01", "PRIV-READ-02", "PRIV-READ-03",
    "REPLAY-01", "REPLAY-02", "REPLAY-03", "REPLAY-04", "REPLAY-05", "REPLAY-06",
    "REPLAY-07", "REPLAY-08", "LIMIT-01", "LIMIT-02", "LIMIT-03", "LIMIT-04", "LIMIT-05",
    "LIMIT-06", "LIMIT-07", "LIMIT-08", "LIMIT-09", "QUOTA-01", "QUOTA-02", "QUOTA-03",
    "QUOTA-04", "QUOTA-05",
)
EDGE_HEADERS = {
    "x-content-type-options": "nosniff",
    "x-frame-options": "DENY",
    "referrer-policy": "no-referrer",
}
# The bridge has access to the daemon's loopback listener. It returns raw HTTP
# transiently to this process over stdin/stdout, with no credential arguments.
BRIDGE = """
import http.client, json, sys
request = json.load(sys.stdin)
connection = http.client.HTTPConnection('127.0.0.1', 8090, timeout=12)
connection.request(**request)
response = connection.getresponse()
body = response.read(2_000_001)
if len(body) > 2_000_000:
    raise ValueError('Response exceeded evidence size limit')
print(json.dumps([response.status, response.getheaders(), body.decode('utf-8', 'replace')]))
"""


class MissingEvidence(Exception):
    pass


def matches_error(body, status, code, message, path):
    timestamp = body.get("timestamp")
    return (set(body) == {"timestamp", "status", "error", "message", "path"}
            and isinstance(timestamp, str)
            and re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z", timestamp) is not None
            and (body.get("status"), body.get("error"), body.get("message"), body.get("path"))
            == (status, code, message, path))


def matches_trip_projection(trip):
    return (type(trip) is dict and set(trip) == TRIP_FIELDS
            and type(trip["route"]) is dict and set(trip["route"]) == {
                "origin", "destination", "estimatedDurationMinutes"}
            and type(trip["vehicle"]) is dict and set(trip["vehicle"]) == {
                "vehicleType", "seatCapacity", "operatorName"}
            and all(type(trip[key]) is expected for key, expected in (
                ("id", int), ("routeId", int), ("vehicleId", int), ("availableSeats", int),
                ("origin", str), ("destination", str), ("vehicleType", str), ("operatorName", str),
                ("departureTime", str), ("arrivalTime", str), ("status", str)))
            and type(trip["price"]) in (int, float)
            and type(trip["route"]["estimatedDurationMinutes"]) is int
            and all(type(trip["route"][key]) is str for key in ("origin", "destination"))
            and type(trip["vehicle"]["seatCapacity"]) is int
            and all(type(trip["vehicle"][key]) is str for key in ("vehicleType", "operatorName")))


class Suite:
    def __init__(self, args):
        self.args = args
        self.compose = ["docker", "compose", "-p", args.project, "--env-file", args.env_file,
                        "-f", "compose.yaml", "-f", "security/zap/compose.yaml"]
        self.results = []
        self.observations = []
        self.phase = "zap-readiness"
        self.staging_writes = {}
        self.required_condition = None

    def exec(self, service, command, payload=None):
        completed = subprocess.run([*self.compose, "exec", "-T", service, *command],
                                   input=payload, text=True, capture_output=True, timeout=20)
        if completed.returncode:
            raise MissingEvidence(f"{service} command did not complete")
        return json.loads(completed.stdout)

    def postgres(self, query, **variables):
        options = [part for key, value in variables.items() for part in ("-v", f"{key}={value}")]
        return self.exec("postgres", [
            "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", *options,
            "-U", "busbooking_user", "-d", "busbooking_dev_fresh",
        ], query)

    def fixture_role(self, email, role):
        return self.postgres("""
            UPDATE users SET role_id = (SELECT id FROM roles WHERE name = :'role')
            WHERE email = :'email' AND email_verified
              AND role_id = (SELECT id FROM roles WHERE name = 'USER')
            RETURNING 1;
        """, email=email, role=role) == 1

    def http(self, method, url, headers=None, body=None):
        request = {"method": method, "url": url, "headers": headers or {}, "body": body}
        return self.exec("zap", ["python3", "-c", BRIDGE], json.dumps(request))

    def zap(self, endpoint, **parameters):
        query = urlencode(parameters)
        status, _, body = self.http("GET", f"/JSON/{endpoint}/?{query}",
                                    {"X-ZAP-API-Key": os.environ["CLASSROOM_ZAP_KEY"]})
        if status != 200:
            raise MissingEvidence(f"ZAP endpoint {endpoint} returned HTTP {status}")
        return json.loads(body)

    def write(self, name, data):
        (self.args.output / name).write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")

    def expect(self, check_id, passed, **signals):
        self.results.append({"id": check_id, "passed": bool(passed), **signals})

    def request(self, check_id, method, route, expected_status, *, body=None, token=None,
                idempotency_key=None, actor="anonymous", origin=None, media_type="application/json"):
        self.phase = check_id
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key
        if body is not None:
            headers["Content-Type"] = media_type
        if origin:
            headers["Origin"] = origin
        status, pairs, raw = self.http(method, f"{TARGET}{route}", headers,
                                       json.dumps(body) if body is not None else None)
        received = {name.lower(): value for name, value in pairs}
        self.expect(check_id, status == expected_status, expected_status=expected_status, status=status)
        request_id = received.get("x-request-id", "")
        self.observations.append({"test": check_id, "method": method, "route": route, "actor": actor,
                                  "status": status, "request_id": request_id if re.fullmatch(r"[a-f0-9-]{36}", request_id) else None})
        try:
            body = json.loads(raw) if raw else {}
        except ValueError:
            body = {}
        return body if isinstance(body, dict) else {}, received

    def prerequisite(self, available, reason):
        if not available:
            self.required_condition = reason
        return available

    def mailbox_messages(self, email):
        lookup = urlencode({"query": f"to:{email}"})
        result = self.exec("mailpit", ["wget", "-qO-", f"http://localhost:8025/api/v1/search?{lookup}"])
        return result.get("messages") or []

    def mailbox_code(self, email, count=1):
        base = "http://localhost:8025/api/v1"
        for _ in range(15):
            messages = self.mailbox_messages(email)
            if len(messages) >= count:
                message_id = messages[0].get("ID", "")
                if not re.fullmatch(r"[A-Za-z0-9_-]+", message_id):
                    raise MissingEvidence("Mailpit fixture response lacked a message identifier")
                message = self.exec("mailpit", ["wget", "-qO-", f"{base}/message/{message_id}"])
                code = re.search(r": ([0-9]{6})\b", message.get("Text", ""))
                if code:
                    return code.group(1)
            time.sleep(1)
        raise MissingEvidence("Mailpit did not yield a verification code for the fixture recipient")

    def configure(self):
        for _ in range(40):
            try:
                version = self.zap("core/view/version")["version"]
                break
            except (MissingEvidence, OSError, ValueError, KeyError):
                time.sleep(1)
        else:
            raise MissingEvidence("ZAP daemon did not become ready")
        self.phase = "zap-scope"
        self.zap("core/action/setMode", mode="safe")
        self.zap("context/action/newContext", contextName="classroom")
        self.zap("context/action/includeInContext", contextName="classroom", regex=SCOPE)
        self.zap("pscan/action/setScanOnlyInScope", onlyInScope="true")
        mode = self.zap("core/view/mode")["mode"]
        include = self.zap("context/view/includeRegexs", contextName="classroom")["includeRegexs"]
        exclude = self.zap("context/view/excludeRegexs", contextName="classroom")["excludeRegexs"]
        in_scope = self.zap("context/view/context", contextName="classroom")["context"]["inScope"]
        scoped = self.zap("pscan/view/scanOnlyInScope")["scanOnlyInScope"]
        rules = self.zap("pscan/view/scanners")["scanners"]
        addons = self.zap("autoupdate/view/installedAddons")["installedAddons"]
        if (mode != "safe" or str(scoped).lower() != "true" or str(in_scope).lower() != "true"
                or include != [SCOPE] or exclude or not rules):
            raise MissingEvidence("Required ZAP mode, scope, or passive scanner rules were unavailable")
        passive_addons = [{"id": a["id"], "version": a["version"]} for a in addons
                          if a.get("id") in {"pscan", "pscanrules", "authhelper"}]
        return {"version": version, "mode": mode, "scope": include, "excluded": exclude,
                "context_in_scope": True, "only_in_scope": True,
                "passive_addons": passive_addons, "passive_rule_count": len(rules)}

    def registration_boundaries(self, registration):
        email = registration["email"]
        route = "/api/auth/register"
        for request_id, check_id, field, value in (
                ("REGISTER-01", "REGISTER-02", "role", "USER"),
                ("REGISTER-03", "REGISTER-04", "emailVerified", False)):
            denied, _ = self.request(request_id, "POST", route, 400, body={**registration, field: value})
            no_account = self.verification_snapshot(email) == {}
            no_mail = len(self.mailbox_messages(email)) == 0
            self.expect(check_id, denied.get("error") == "INVALID_REQUEST" and no_account and no_mail,
                        rejected_server_owned_field=field, no_account_or_challenge=no_account, no_mail=no_mail)

    def verification_snapshot(self, email):
        # The digest is used only for in-memory equality checks and is never retained.
        return self.postgres("""
            SELECT coalesce((SELECT row_to_json(state) FROM (
                SELECT r.name AS role, u.email_verified AS verified, e.failed_attempts AS attempts,
                       e.code_hash AS digest, e.sent_at, e.expires_at
                FROM users u JOIN roles r ON r.id = u.role_id
                LEFT JOIN email_verifications e ON e.user_id = u.id WHERE u.email = :'email'
            ) AS state), '{}'::json);
        """, email=email)

    def verification_policy(self, email):
        route = "/api/auth/verify-email"
        resend_route = "/api/auth/resend-verification"
        self.phase = "fixture-mailbox"
        code = self.mailbox_code(email)
        pending = self.verification_snapshot(email)
        if not (pending.get("digest") and pending.get("attempts") == 0
                and pending.get("verified") is False and pending.get("role") == "USER"):
            raise MissingEvidence("Registration did not persist a pending passenger challenge")
        wrong_code = f"{(int(code) + 1) % 1000000:06d}"
        denied, _ = self.request("OTP-01", "POST", route, 400, actor="pending passenger",
                                 body={"email": email, "code": wrong_code})
        after_denial = self.verification_snapshot(email)
        self.expect("OTP-02", denied.get("error") == "INVALID_VERIFICATION_CODE"
                    and after_denial == {**pending, "attempts": 1},
                    pending_user_preserved=(after_denial.get("role"), after_denial.get("verified")) == ("USER", False),
                    one_failed_attempt=after_denial.get("attempts") == 1,
                    same_challenge=after_denial.get("digest") == pending["digest"])
        cooldown, _ = self.request("OTP-03", "POST", resend_route, 429, actor="pending passenger", body={"email": email})
        cooldown_unchanged = self.verification_snapshot(email) == after_denial
        cooldown_mail_count = len(self.mailbox_messages(email))
        self.expect("OTP-04", cooldown_unchanged and cooldown_mail_count == 1
                    and cooldown.get("message") == "Please wait before requesting another code",
                    unchanged_challenge=cooldown_unchanged, sent_messages=cooldown_mail_count)
        self.phase = "fixture-resend-window"
        aged = self.postgres("""
            UPDATE email_verifications SET sent_at = now() - interval '61 seconds'
            WHERE user_id = (SELECT id FROM users WHERE email = :'email') RETURNING 1;
        """, email=email)
        if aged != 1:
            raise MissingEvidence("Pending resend time fixture could not be established")
        self.request("OTP-05", "POST", resend_route, 202, actor="pending passenger", body={"email": email})
        new_code = self.mailbox_code(email, count=2)
        replacement = self.verification_snapshot(email)
        mail_count = len(self.mailbox_messages(email))
        self.expect("OTP-06", replacement.get("digest") and replacement.get("attempts") == 0
                    and replacement.get("sent_at") != pending["sent_at"] and mail_count == 2
                    and replacement.get("verified") is False,
                    attempt_budget_reset=replacement.get("attempts") == 0,
                    renewed_timestamp=replacement.get("sent_at") != pending["sent_at"], sent_messages=mail_count)
        self.request("AUTH-04", "POST", route, 204, actor="pending passenger", body={"email": email, "code": new_code})
        verified = self.verification_snapshot(email)
        self.request("OTP-07", "POST", route, 400, actor="verified passenger", body={"email": email, "code": new_code})
        self.request("OTP-08", "POST", resend_route, 202, actor="verified passenger", body={"email": email})
        unchanged = self.verification_snapshot(email) == verified
        mail_count = len(self.mailbox_messages(email))
        self.expect("OTP-09", verified.get("verified") is True and verified.get("digest") is None
                    and unchanged and mail_count == 2,
                    account_verified=verified.get("verified") is True, challenge_consumed=verified.get("digest") is None,
                    replay_and_ineligible_resend_preserved_state=unchanged, sent_messages=mail_count)

    @staticmethod
    def body_limit(response, route):
        return matches_error(response, 413, "PAYLOAD_TOO_LARGE", "Request body is too large", route)

    @staticmethod
    def media_limit(response, route):
        return matches_error(response, 415, "UNSUPPORTED_MEDIA_TYPE", "Request cannot be processed", route)

    def catalog_limits(self):
        response, _ = self.request("LIMIT-01", "GET", "/api/trips", 413, body={"fixture": True})
        self.expect("LIMIT-02", self.body_limit(response, "/api/trips"),
                    gateway_zero_body_limit=self.body_limit(response, "/api/trips"))
        self.request("LIMIT-03", "GET", "/api/trips?size=101", 400)

    def profile_gateway_limits(self, changes, token, user_id, before):
        route = "/api/users/me"
        large, _ = self.request("LIMIT-04", "PUT", route, 413, token=token, actor="verified passenger",
                                body={**changes, "fixtureNote": "x" * 4096})
        after_large = self.profile_snapshot(user_id)
        wrong_media, _ = self.request("LIMIT-05", "PUT", route, 415, token=token, actor="verified passenger",
                                      body=changes, media_type="text/plain")
        after_media = self.profile_snapshot(user_id)
        rejected = self.body_limit(large, route) and self.media_limit(wrong_media, route)
        self.expect("LIMIT-06", rejected and before == after_large == after_media,
                    gateway_rejection=rejected, profile_unchanged=before == after_large == after_media)

    def verified_fixture(self, prefix, email, actor):
        password = "Classroom-" + secrets.token_hex(12)
        account, _ = self.request(f"{prefix}-01", "POST", "/api/auth/register", 201, actor=actor,
                                  body={"fullName": "Classroom Fixture", "email": email,
                                        "password": password, "phone": "0912345678"})
        self.phase = f"{prefix}-fixture-account"
        if account.get("email") != email or type(account.get("id")) is not int:
            raise MissingEvidence("Registration did not return the intended synthetic account")
        code = self.mailbox_code(email)
        self.request(f"{prefix}-02", "POST", "/api/auth/verify-email", 204, actor=actor,
                     body={"email": email, "code": code})
        login, _ = self.request(f"{prefix}-03", "POST", "/api/auth/login", 200, actor=actor,
                                body={"email": email, "password": password})
        token = login.get("token")
        if not isinstance(token, str) or not token:
            raise MissingEvidence("No verified fixture access token")
        return account["id"], token

    def booking_snapshot(self, booking_id):
        return self.postgres("""
            SELECT row_to_json(state) FROM (
                SELECT b.user_id, b.trip_id, b.quantity, b.status, t.available_seats
                FROM bookings b JOIN trips t ON t.id = b.trip_id WHERE b.id = :'id'
            ) AS state;
        """, id=booking_id)

    def cancel_booking(self, prefix, booking_id, owner_id, allowed_token, allowed_actor, denied_token=None):
        self.phase = f"{prefix}-fixture-state"
        before = self.booking_snapshot(booking_id)
        if (before["user_id"], before["trip_id"], before["quantity"], before["status"],
                before["available_seats"]) != (owner_id, self.args.trip, 1, "CONFIRMED", 9):
            raise MissingEvidence("Booking ownership or starting seat inventory could not be established")
        route = f"/api/bookings/{booking_id}"
        snapshots = {"before": before}
        if denied_token is not None:
            denied, _ = self.request(f"{prefix}-01", "DELETE", route, 403,
                                     token=denied_token, actor="non-owner passenger")
            after_denial = self.booking_snapshot(booking_id)
            correct_denial = matches_error(denied, 403, "FORBIDDEN",
                                           "You do not have permission to perform this operation", route)
            self.expect(f"{prefix}-05", before == after_denial and correct_denial,
                        denial_preserved_state=before == after_denial, correct_denial=correct_denial)
            snapshots["after_denial"] = after_denial
        allowed, _ = self.request(f"{prefix}-02", "DELETE", route, 200, token=allowed_token, actor=allowed_actor)
        after_cancel = self.booking_snapshot(booking_id)
        self.request(f"{prefix}-03", "DELETE", route, 400, token=allowed_token, actor=allowed_actor)
        after_repeat = self.booking_snapshot(booking_id)

        cancelled_once = after_cancel == {**before, "status": "CANCELLED", "available_seats": 10}
        repeat_preserved_state = after_repeat == after_cancel
        correct_cancel = allowed.get("id") == booking_id and allowed.get("status") == "CANCELLED"
        self.expect(f"{prefix}-04", cancelled_once and repeat_preserved_state and correct_cancel,
                    cancelled_once=cancelled_once, repeat_preserved_state=repeat_preserved_state,
                    correct_cancel=correct_cancel)
        snapshots.update(after_cancel=after_cancel, after_repeat=after_repeat)
        self.staging_writes[prefix] = {
            label: {key: state[key] for key in ("status", "available_seats")}
            for label, state in snapshots.items()
        }

    def profile_snapshot(self, user_id):
        return self.postgres("""
            SELECT row_to_json(state) FROM (
                SELECT full_name, phone, email, role_id, email_verified, status, updated_at
                FROM users WHERE id = :'id'
            ) AS state;
        """, id=user_id)

    def traffic(self):
        catalog, _ = self.request("CATALOG-01", "GET", "/api/trips?page=0&size=1", 200)
        self.check_catalog(catalog)
        _, cors = self.request("CFG-02", "GET", "/api/trips", 403, origin="https://classroom-client.example")
        blocked_cors = "access-control-allow-origin" not in cors and "access-control-allow-credentials" not in cors
        self.expect("CFG-03", blocked_cors, no_cross_origin_access=blocked_cors)
        _, challenge = self.request("AUTH-01", "GET", "/api/users/me", 401)
        self.expect("AUTH-02", challenge.get("www-authenticate") == "Bearer",
                    bearer_challenge=challenge.get("www-authenticate") == "Bearer")
        self.request("INV-01", "GET", "/v3/api-docs", 404)
        self.request("INV-02", "GET", "/actuator/health", 404)

        self.catalog_limits()
        email = PASSENGER_EMAIL
        password = "Classroom-" + secrets.token_hex(12)
        registration = {"fullName": "Classroom Passenger", "email": email,
                        "password": password, "phone": "0912345678"}
        self.registration_boundaries(registration)
        account, _ = self.request("AUTH-03", "POST", "/api/auth/register", 201, actor="new passenger",
                                  body=registration)
        if not self.prerequisite(account.get("email") == email, "registration did not return the fixture account"):
            return
        pending_identity = (set(account) == PROFILE_FIELDS and account.get("role") == "USER"
                            and account.get("emailVerified") is False)
        self.expect("PROP-05", pending_identity, initial_passenger_projection=pending_identity)
        pending, _ = self.request("AUTH-07", "POST", "/api/auth/login", 401, actor="pending passenger",
                                  body={"email": email, "password": password})
        self.expect("AUTH-08", "token" not in pending, no_session_token="token" not in pending)
        self.verification_policy(email)
        bad_login, bad_headers = self.request("AUTH-09", "POST", "/api/auth/login", 401, actor="verified passenger",
                                              body={"email": email, "password": password + "-typo"})
        rejected = matches_error(bad_login, 401, "UNAUTHORIZED", "Authentication is required", "/api/auth/login")
        self.expect("AUTH-10", rejected and bad_headers.get("www-authenticate") == "Bearer",
                    generic_error_envelope=rejected, bearer_challenge=bad_headers.get("www-authenticate") == "Bearer")
        login, _ = self.request("AUTH-05", "POST", "/api/auth/login", 200, actor="verified passenger",
                                body={"email": email, "password": password})
        token = login.get("token")
        if not self.prerequisite(isinstance(token, str) and bool(token), "no fixture access token"):
            return
        login_user = login.get("user")
        login_projection = (set(login) == {"token", "tokenType", "expiresIn", "user"}
                            and isinstance(login_user, dict) and set(login_user) == PROFILE_FIELDS
                            and login_user.get("id") == account.get("id")
                            and login_user.get("emailVerified") is True)
        self.expect("PROP-06", login_projection, login_projection_matches=login_projection)
        profile, _ = self.request("AUTH-06", "GET", "/api/users/me", 200, token=token, actor="verified passenger")
        identity = (profile.get("id") == account.get("id") and profile.get("email") == email
                    and profile.get("role") == "USER" and profile.get("emailVerified") is True)
        self.expect("PROP-01", identity and set(profile) == PROFILE_FIELDS, fixture_identity_matches=identity,
                    exact_profile_field_set=set(profile) == PROFILE_FIELDS)
        if not self.prerequisite(identity and type(profile.get("id")) is int,
                                 "Profile fixture identity was not established"):
            return
        owner_id = profile["id"]
        changes = {"fullName": "Classroom Updated", "phone": "0912345679"}
        before = self.profile_snapshot(owner_id)
        self.profile_gateway_limits(changes, token, owner_id, before)
        self.request("PROFILE-WRITE-00", "PUT", "/api/users/me", 401, body=changes)
        after_anonymous = self.profile_snapshot(owner_id)
        self.request("PROFILE-WRITE-01", "PUT", "/api/users/me", 400, token=token, actor="verified passenger",
                     body={**changes, "role": "USER"})
        after_rejected = self.profile_snapshot(owner_id)
        self.expect("PROFILE-WRITE-02", before == after_anonymous == after_rejected,
                    anonymous_write_preserved_state=before == after_anonymous,
                    rejected_fields_preserved_state=before == after_rejected)
        self.request("PROP-02", "PUT", "/api/users/me", 200, body=changes, token=token, actor="verified passenger")
        persisted, _ = self.request("PROP-03", "GET", "/api/users/me", 200, token=token, actor="verified passenger")
        unchanged = all(persisted.get(field) == profile.get(field) for field in ("id", "email", "role", "emailVerified"))
        applied = all(persisted.get(field) == value for field, value in changes.items())
        self.expect("PROP-04", identity and unchanged and applied,
                    allowed_edits_persisted=applied, protected_fields_unchanged=unchanged)
        after_allowed = self.profile_snapshot(owner_id)
        stored_edits = (after_allowed["full_name"], after_allowed["phone"]) == (changes["fullName"], changes["phone"])
        stored_boundary = all(before[key] == after_allowed[key] for key in ("email", "role_id", "email_verified", "status"))
        self.expect("PROFILE-WRITE-03", stored_edits and stored_boundary,
                    stored_edits=stored_edits, stored_protected_fields_unchanged=stored_boundary)

        payload = {"tripId": self.args.trip, "passengerName": "Classroom Passenger",
                   "passengerPhone": "0912345678", "quantity": 1}
        booking, _ = self.request("FLOW-01", "POST", "/api/bookings", 201, token=token, body=payload,
                                  idempotency_key="classroom-POST", actor="booking owner")
        booking_id = booking.get("id")
        if not self.prerequisite(isinstance(booking_id, int), "no fixture booking identifier"):
            return
        replay, _ = self.request("FLOW-02", "POST", "/api/bookings", 201, token=token, body=payload,
                                 idempotency_key="classroom-POST", actor="booking owner")
        self.expect("FLOW-03", replay.get("id") == booking_id and replay.get("quantity") == 1,
                    same_booking=replay.get("id") == booking_id, single_seat_quantity=replay.get("quantity") == 1)
        trip, _ = self.request("FLOW-04", "GET", f"/api/trips/{self.args.trip}", 200)
        seats = trip.get("availableSeats")
        self.expect("FLOW-05", seats == 9, expected_seats=9, observed_seats=seats if type(seats) is int else None)
        self.expect("PROP-08", matches_trip_projection(trip), exact_public_trip_projection=matches_trip_projection(trip))
        details, _ = self.request("OBJ-01", "GET", f"/api/bookings/{booking_id}", 200,
                                  token=token, actor="booking owner")
        self.expect("OBJ-02", details.get("id") == booking_id and details.get("tripId") == self.args.trip,
                    fixture_booking_matches=details.get("id") == booking_id)

        other_token = self.other_passenger_policy(booking_id)
        if other_token:
            self.replay_and_history(owner_id, booking_id, token, other_token, payload)
            self.cancel_booking("CANCEL-OWNER", booking_id, owner_id, token, "booking owner", denied_token=other_token)
            self.check_admin_and_redis_outage(token, other_token, (owner_id, payload))

    def booking_inventory(self):
        return self.postgres("""
            SELECT json_build_object('seats', t.available_seats, 'bookings',
                (SELECT count(*) FROM bookings b WHERE b.trip_id = t.id), 'keys',
                (SELECT count(*) FROM booking_idempotency i JOIN bookings b ON b.id = i.booking_id
                 WHERE b.trip_id = t.id))
            FROM trips t WHERE t.id = :'id';
        """, id=self.args.trip)

    def replay_and_history(self, owner_id, booking_id, owner_token, other_token, payload):
        route = "/api/bookings"
        key = "classroom-POST"
        before = self.booking_inventory()
        conflict, _ = self.request("REPLAY-01", "POST", route, 422, token=owner_token, actor="booking owner",
                                   body={**payload, "quantity": 2}, idempotency_key=key)
        after_conflict = self.booking_inventory()
        owner_key = self.postgres("""
            SELECT to_json(booking_id) FROM booking_idempotency WHERE user_id = :'owner' AND idem_key = :'key';
        """, owner=owner_id, key=key)
        self.expect("REPLAY-02", before == after_conflict and owner_key == booking_id
                    and conflict.get("error") == "IDEMPOTENCY_KEY_REUSED",
                    protected_inventory_unchanged=before == after_conflict, original_key_preserved=owner_key == booking_id)

        other, _ = self.request("HISTORY-01", "GET", "/api/auth/me", 200, token=other_token, actor="second passenger")
        other_id = other.get("id")
        if type(other_id) is not int or other_id == owner_id or other.get("role") != "USER":
            raise MissingEvidence("Separate confirmed passenger identity was not established")
        second, _ = self.request("REPLAY-03", "POST", route, 201, token=other_token, actor="second passenger",
                                 body={**payload, "userId": owner_id, "unitPrice": 99999, "totalAmount": 99999},
                                 idempotency_key=key)
        second_id = second.get("id")
        if type(second_id) is not int:
            raise MissingEvidence("No persisted second booking identifier for the history fixture")
        stored = self.postgres("""
            SELECT json_build_object('owner', b.user_id, 'unit_price', b.unit_price, 'total', b.total_amount,
                                     'trip_price', t.price, 'key_matches', i.booking_id = b.id)
            FROM bookings b JOIN trips t ON b.trip_id = t.id
            JOIN booking_idempotency i ON i.user_id = b.user_id AND i.idem_key = :'key' WHERE b.id = :'id';
        """, id=second_id, key=key)
        after_booking = self.booking_inventory()
        owner_and_price = (stored["owner"] == other_id and stored["unit_price"] == stored["total"] == stored["trip_price"])
        exact_delta = after_booking == {k: before[k] + (-1 if k == "seats" else 1) for k in before}
        self.expect("REPLAY-04", second_id != booking_id and owner_and_price and stored["key_matches"] and exact_delta,
                    distinct_booking=second_id != booking_id, server_owned_identity_and_price=owner_and_price,
                    exact_inventory_delta=exact_delta, separate_retry_key=stored["key_matches"])

        history_route = "/api/users/me/bookings"
        owner_history, _ = self.request("HISTORY-02", "GET", history_route, 200, token=owner_token, actor="booking owner")
        other_history, _ = self.request("HISTORY-03", "GET", history_route, 200, token=other_token, actor="second passenger")
        owner_scoped = [row.get("id") for row in owner_history.get("content", [])] == [booking_id]
        other_scoped = [row.get("id") for row in other_history.get("content", [])] == [second_id]
        self.expect("HISTORY-06", owner_scoped and other_scoped, owner_only_history=owner_scoped,
                    second_passenger_only_history=other_scoped)

        self.request("REPLAY-05", "DELETE", f"/api/bookings/{second_id}", 200, token=other_token, actor="second passenger")
        after_cancel = self.booking_inventory()
        self.expect("REPLAY-06", after_cancel == {**after_booking, "seats": before["seats"]},
                    second_cancellation_restored_one_seat=after_cancel["seats"] == before["seats"],
                    booking_and_key_rows_retained=all(after_cancel[k] == after_booking[k] for k in ("bookings", "keys")))
        replay, _ = self.request("REPLAY-07", "POST", route, 201, token=other_token, actor="second passenger",
                                 body=payload, idempotency_key=key)
        replayed_cancelled = replay.get("id") == second_id and replay.get("status") == "CANCELLED"
        inventory_preserved = self.booking_inventory() == after_cancel
        self.expect("REPLAY-08", replayed_cancelled and inventory_preserved,
                    cancelled_booking_replayed=replayed_cancelled, retry_preserved_inventory=inventory_preserved)

    def healthy_redis_policy(self, admin_id, admin_token):
        # Prepare near-empty synthetic buckets to check the live edge decisions with one request each.
        source = self.exec("zap", ["python3", "-c",
                                   "import json,socket; print(json.dumps(socket.gethostbyname(socket.gethostname())))"])
        if re.fullmatch(r"10\.247\.252\.\d{1,3}", source) is None:
            raise MissingEvidence("ZAP fixture source is outside the staging edge network")
        for case, route_id, key, route, token, delay in (
                ("IP", "catalog-read", source, "/api/trips", None, "1"),
                ("USER", "admin", str(admin_id), ADMIN_TRIPS, admin_token, "1")):
            self.phase = f"quota-fixture-{case}"
            prefix = f"request_rate_limiter.{{{route_id}.{key}}}."
            seeded = self.exec("redis-edge", ["sh", "-ec", """
                timestamp=$(redis-cli --raw TIME | head -1)
                redis-cli --json MSET "$1" 0 "$2" "$((timestamp + 30))"
            """, "quota-fixture", prefix + "tokens", prefix + "timestamp"])
            if seeded != "OK":
                raise MissingEvidence("The healthy Redis quota fixture was not established")
            attempt = "QUOTA-01" if case == "IP" else "QUOTA-03"
            evidence = "QUOTA-02" if case == "IP" else "QUOTA-04"
            body, headers = self.request(attempt, "GET", route, 429, token=token,
                                         actor="fixture administrator" if token else "anonymous")
            decision_matches = (body.get("error") == "RATE_LIMITED"
                                and body.get("message") == "Too many requests; please try again later"
                                and headers.get("retry-after") == delay)
            self.expect(evidence, decision_matches, healthy_redis=True, expected_gateway_limit=decision_matches)
            self.exec("redis-edge", ["redis-cli", "--json", "DEL", prefix + "tokens", prefix + "timestamp"])
        self.request("QUOTA-05", "GET", "/api/trips", 200)

    def check_admin_and_redis_outage(self, admin_token, passenger_token, booking_fixture=None):
        if self.admin_read_policy(admin_token):
            if booking_fixture is not None:
                self.privileged_writes(admin_token, passenger_token, *booking_fixture)
                self.healthy_redis_policy(booking_fixture[0], admin_token)
            self.redis_outage_policy(admin_token, passenger_token)
        elif self.required_condition is None:
            self.required_condition = "ROLE-06 did not establish the administrator baseline for the Redis outage"

    def other_passenger_policy(self, booking_id):
        email = "second-passenger@example.com"
        password = "Classroom-" + secrets.token_hex(12)
        account, _ = self.request("OBJ-03", "POST", "/api/auth/register", 201, actor="second passenger",
                                  body={"fullName": "Second Passenger", "email": email,
                                        "password": password, "phone": "0912345678"})
        if not self.prerequisite(account.get("email") == email, "registration did not return the second account"):
            return
        self.phase = "second-fixture-mailbox"
        code = self.mailbox_code(email)
        self.request("OBJ-04", "POST", "/api/auth/verify-email", 204, actor="second passenger",
                     body={"email": email, "code": code})
        login, _ = self.request("OBJ-05", "POST", "/api/auth/login", 200, actor="second passenger",
                                body={"email": email, "password": password})
        token = login.get("token")
        if not self.prerequisite(isinstance(token, str) and bool(token), "no second fixture access token"):
            return
        account_view, _ = self.request("OBJ-06", "GET", "/api/users/me", 200, token=token, actor="second passenger")
        booking_route = f"/api/bookings/{booking_id}"
        denied, _ = self.request("OBJ-07", "GET", booking_route, 403,
                                 token=token, actor="second passenger")
        identity = (account_view.get("id") == account.get("id") and account_view.get("email") == email
                    and account_view.get("role") == "USER" and account_view.get("emailVerified") is True)
        safe_error = matches_error(denied, 403, "FORBIDDEN", "You do not have permission to perform this operation",
                                   booking_route)
        self.expect("OBJ-08", identity and safe_error, distinct_verified_passenger=identity,
                    exact_booking_denial_envelope=safe_error)
        return token

    def admin_read_policy(self, token):
        route = ADMIN_TRIPS
        self.request("ROLE-01", "GET", route, 401)
        denied, _ = self.request("ROLE-02", "GET", route, 403, token=token, actor="verified passenger")
        self.expect("ROLE-03", "content" not in denied, no_trip_page="content" not in denied)

        self.phase = "fixture-admin-role"
        # Change only the synthetic account after the passenger flow. Reuse its unchanged token.
        if not self.prerequisite(self.fixture_role(PASSENGER_EMAIL, "ADMIN"), "fixture passenger role was not changed"):
            return
        identity, _ = self.request("ROLE-04", "GET", "/api/auth/me", 200, token=token, actor="fixture administrator")
        admin, _ = self.request("ROLE-05", "GET", route, 200, token=token, actor="fixture administrator")
        rows = admin.get("content")
        admin_role = identity.get("role") == "ADMIN" and identity.get("email") == PASSENGER_EMAIL
        fixture_trip = (isinstance(rows, list) and len(rows) == 1 and isinstance(rows[0], dict)
                        and rows[0].get("id") == self.args.trip)
        self.expect("ROLE-06", admin_role and fixture_trip,
                    same_account_with_admin_role=admin_role, returned_fixture_trip=fixture_trip)
        return admin_role and fixture_trip

    def privileged_writes(self, admin_token, passenger_token, admin_id, payload):
        root_id, root_token = self.verified_fixture("ROOT", ROOT_EMAIL, "synthetic root fixture")
        self.phase = "fixture-root-role"
        if not self.fixture_role(ROOT_EMAIL, "SUPER_ADMIN"):
            raise MissingEvidence("Verified root fixture role was not established")
        root, _ = self.request("ROOT-04", "GET", "/api/auth/me", 200, token=root_token, actor="fixture super admin")
        passenger, _ = self.request("ROLE-07", "GET", "/api/auth/me", 200,
                                    token=passenger_token, actor="second passenger")
        passenger_id = passenger.get("id")
        if (root.get("id"), root.get("role"), root.get("emailVerified")) != (root_id, "SUPER_ADMIN", True):
            raise MissingEvidence("Root fixture identity did not match the privileged context")
        if (type(passenger_id) is not int or passenger_id in (admin_id, root_id)
                or passenger.get("role") != "USER" or passenger.get("emailVerified") is not True):
            raise MissingEvidence("Second passenger identity did not match the denied context")

        self.request("HISTORY-04", "GET", "/api/users/me/bookings", 403, token=admin_token,
                     actor="fixture administrator")
        self.request("HISTORY-05", "GET", "/api/users/me/bookings", 403, token=root_token,
                     actor="fixture super admin")
        self.role_write_policy(passenger_id, passenger_token, admin_token, root_token)
        self.admin_trip_write(passenger_token, admin_token)
        self.booking_role_denials(payload, admin_token, root_token)
        for prefix, allowed, actor in (
                ("CANCEL-ADMIN", admin_token, "fixture administrator"),
                ("CANCEL-ROOT", root_token, "fixture super admin")):
            booking, _ = self.request(f"{prefix}-00", "POST", "/api/bookings", 201,
                                      token=passenger_token, body=payload, actor="second passenger")
            if type(booking.get("id")) is not int:
                raise MissingEvidence("No booking identifier for privileged cancellation")
            read_id = "PRIV-READ-01" if prefix == "CANCEL-ADMIN" else "PRIV-READ-02"
            view, _ = self.request(read_id, "GET", f"/api/bookings/{booking['id']}", 200,
                                   token=allowed, actor=actor)
            owned_by_passenger = self.booking_snapshot(booking["id"])["user_id"] == passenger_id
            self.expect(f"{read_id}-FIXTURE", view.get("id") == booking["id"] and owned_by_passenger,
                        passenger_fixture_matches=view.get("id") == booking["id"] and owned_by_passenger)
            self.cancel_booking(prefix, booking["id"], passenger_id, allowed, actor)
        self.expect("PRIV-READ-03", all(row["passed"] for row in self.results if row["id"].startswith("PRIV-READ-")))

    def booking_role_denials(self, payload, admin_token, root_token):
        def stored_inventory():
            return self.postgres("""
                SELECT json_build_object('available_seats', t.available_seats,
                    'booking_rows', (SELECT count(*) FROM bookings b WHERE b.trip_id = t.id))
                FROM trips t WHERE t.id = :'id';
            """, id=self.args.trip)

        before = stored_inventory()
        self.request("BOOK-WRITE-01", "POST", "/api/bookings", 403, token=admin_token,
                     body=payload, actor="fixture administrator")
        after_admin = stored_inventory()
        self.request("BOOK-WRITE-02", "POST", "/api/bookings", 403, token=root_token,
                     body=payload, actor="fixture super admin")
        after_root = stored_inventory()
        self.expect("BOOK-WRITE-03", before == after_admin, admin_denial_preserved_inventory=before == after_admin)
        self.expect("BOOK-WRITE-04", before == after_root, root_denial_preserved_inventory=before == after_root)

    def role_write_policy(self, target, passenger_token, admin_token, root_token):
        def stored_role():
            return self.postgres("""
                SELECT to_json(r.name) FROM users u JOIN roles r ON r.id = u.role_id
                WHERE u.id = :'id' AND u.email_verified;
            """, id=target)

        self.phase = "role-write-fixture"
        before = stored_role()
        if before != "USER":
            raise MissingEvidence("The role-change target is not an eligible passenger fixture")
        route = f"/api/admin/users/{target}/role"
        promote = {"role": "ADMIN"}
        self.request("ROLE-WRITE-01", "PUT", route, 403, body=promote, token=passenger_token, actor="second passenger")
        after_passenger = stored_role()
        self.request("ROLE-WRITE-02", "PUT", route, 403, body=promote, token=admin_token, actor="fixture administrator")
        after_admin = stored_role()
        self.request("ROLE-WRITE-03", "PUT", route, 200, body=promote, token=root_token, actor="fixture super admin")
        after_root = stored_role()
        self.request("ROLE-WRITE-04", "PUT", route, 200, body={"role": "USER"},
                     token=root_token, actor="fixture super admin")
        after_restore = stored_role()
        observed = [before, after_passenger, after_admin, after_root, after_restore]
        expected = ["USER", "USER", "USER", "ADMIN", "USER"]
        self.expect("ROLE-WRITE-05", observed == expected, stored_roles=observed)

    def admin_trip_write(self, passenger_token, admin_token):
        self.phase = "admin-trip-write-fixture"
        payload = self.postgres("""
            SELECT json_build_object('routeId', route_id, 'vehicleId', vehicle_id,
                'departureTime', departure_time + interval '7 days',
                'arrivalTime', arrival_time + interval '7 days', 'price', 100000)
            FROM trips WHERE id = :'id';
        """, id=self.args.trip)

        def stored_trips():
            return self.postgres("""
                SELECT coalesce(json_agg(id ORDER BY id), '[]') FROM trips
                WHERE route_id = :'route' AND vehicle_id = :'vehicle' AND departure_time = :'departure';
            """, route=payload["routeId"], vehicle=payload["vehicleId"], departure=payload["departureTime"])

        if stored_trips():
            raise MissingEvidence("The trip-write fixture slot was already occupied")
        oversized, _ = self.request("LIMIT-07", "POST", "/api/admin/trips", 413, token=admin_token,
                                    body={**payload, "fixtureNote": "x" * 16384}, actor="fixture administrator")
        after_oversize = stored_trips()
        wrong_media, _ = self.request("LIMIT-08", "POST", "/api/admin/trips", 415, token=admin_token,
                                      body=payload, media_type="text/plain", actor="fixture administrator")
        after_media = stored_trips()
        rejected = (self.body_limit(oversized, "/api/admin/trips") and self.media_limit(wrong_media, "/api/admin/trips"))
        self.expect("LIMIT-09", rejected and after_oversize == after_media == [],
                    gateway_rejection=rejected, unchanged_trip_rows=after_oversize == after_media == [])
        self.request("TRIP-WRITE-01", "POST", "/api/admin/trips", 403, token=passenger_token,
                     body=payload, actor="second passenger")
        after_denial = stored_trips()
        created, _ = self.request("TRIP-WRITE-02", "POST", "/api/admin/trips", 201, token=admin_token,
                                  body=payload, actor="fixture administrator")
        after_allowed = stored_trips()
        trip_id = created.get("id")
        self.expect("TRIP-WRITE-03", after_denial == [] and type(trip_id) is int and after_allowed == [trip_id],
                    rows_after_denial=len(after_denial), rows_after_allowed=len(after_allowed),
                    response_matches_persisted_trip=after_allowed == [trip_id])
        if type(trip_id) is not int or trip_id not in after_allowed:
            raise MissingEvidence("No persisted trip identifier for the update and cancellation fixtures")

        def stored_trip():
            return self.postgres("""
                SELECT row_to_json(state) FROM (
                    SELECT available_seats, status, price, route_id, vehicle_id, departure_time, arrival_time
                    FROM trips WHERE id = :'id'
                ) AS state;
            """, id=trip_id)

        route = f"/api/admin/trips/{trip_id}"
        before = stored_trip()
        self.request("TRIP-WRITE-04", "PUT", route, 403, token=passenger_token,
                     body={**payload, "price": 125000}, actor="second passenger")
        after_denied_update = stored_trip()
        updated, _ = self.request("TRIP-WRITE-05", "PUT", route, 200, token=admin_token,
                                  body={**payload, "price": 125000}, actor="fixture administrator")
        after_update = stored_trip()
        self.expect("TRIP-WRITE-06", before == after_denied_update
                    and after_update == {**before, "price": 125000} and updated.get("price") == 125000,
                    denied_update_preserved_state=before == after_denied_update,
                    persisted_price=after_update["price"])
        self.request("TRIP-WRITE-07", "DELETE", route, 403, token=passenger_token, actor="second passenger")
        after_denied_cancel = stored_trip()
        cancelled, _ = self.request("TRIP-WRITE-08", "DELETE", route, 200, token=admin_token,
                                     actor="fixture administrator")
        after_cancel = stored_trip()
        self.expect("TRIP-WRITE-09", after_update == after_denied_cancel
                    and after_cancel == {**after_update, "status": "CANCELLED"}
                    and cancelled.get("status") == "CANCELLED",
                    denied_cancel_preserved_state=after_update == after_denied_cancel,
                    stored_status=after_cancel["status"])

    def redis_outage_policy(self, admin_token, passenger_token):
        self.phase = "fixture-redis-outage"
        stopped = subprocess.run([*self.compose, "stop", "--timeout", "5", "redis-edge"],
                                 capture_output=True, timeout=20)
        services = subprocess.run([*self.compose, "ps", "--status", "running", "--services"],
                                  capture_output=True, text=True, timeout=20)
        if not self.prerequisite(stopped.returncode == 0 and services.returncode == 0
                                 and {"gateway", "backend"} <= set(services.stdout.splitlines())
                                 and "redis-edge" not in services.stdout.splitlines(),
                                 "Redis outage fixture did not leave gateway and backend running"):
            return
        self.request("DEP-01", "GET", ADMIN_TRIPS, 401)
        denied, _ = self.request("DEP-02", "GET", ADMIN_TRIPS, 403, token=passenger_token, actor="second passenger")
        allowed, _ = self.request("DEP-03", "GET", ADMIN_TRIPS, 200, token=admin_token, actor="fixture administrator")
        forbidden = matches_error(denied, 403, "FORBIDDEN", "You do not have permission to access this resource",
                                  "/api/admin/trips")
        rows = allowed.get("content")
        entitled = (isinstance(rows, list) and len(rows) == 1 and isinstance(rows[0], dict)
                    and rows[0].get("id") == self.args.trip)
        self.expect("DEP-04", forbidden and entitled, redis_stopped=True,
                    passenger_denied_by_backend=forbidden, administrator_received_fixture=entitled)

    def check_catalog(self, catalog):
        rows = catalog.get("content")
        count = len(rows) if isinstance(rows, list) else None
        first_matches = count == 1 and isinstance(rows[0], dict) and rows[0].get("id") == self.args.trip
        self.expect("CATALOG-02", catalog.get("size") == 1 and catalog.get("totalElements") == 2 and first_matches,
                    expected_page_size=1, observed_row_count=count, fixture_first_trip=first_matches,
                    two_fixture_trips=catalog.get("totalElements") == 2)
        projection = (count == 1 and matches_trip_projection(rows[0])
                      and set(catalog) == {"content", "page", "size", "totalElements", "totalPages", "hasNext"})
        self.expect("PROP-07", projection, exact_catalog_projection=projection)

    def report_zap(self, metadata):
        self.phase = "zap-passive-drain"
        deadline = time.monotonic() + 65
        zeros = 0
        while time.monotonic() < deadline:
            queued = int(self.zap("pscan/view/recordsToScan")["recordsToScan"])
            zeros = zeros + 1 if queued == 0 else 0
            if zeros == 2:
                break
            time.sleep(1)
        else:
            raise MissingEvidence("ZAP passive scan queue did not finish")

        self.phase = "zap-correlation"
        history = self.zap("core/view/messages", baseurl=TARGET)["messages"]
        indexed = {}
        for message in history:
            raw = message["responseHeader"]
            request_id = re.search(r"(?im)^x-request-id:\s*([\w-]+)", raw)
            if request_id:
                indexed[request_id.group(1)] = message

        for observation in self.observations:
            message = indexed.get(observation["request_id"])
            if not message:
                continue
            method, uri, _ = message["requestHeader"].splitlines()[0].split(" ", 2)
            uri = uri.removeprefix(TARGET)
            status = int(message["responseHeader"].splitlines()[0].split()[1])
            if (method, uri, status) == (observation["method"], observation["route"], observation["status"]):
                observation["zap_message_id"] = message["id"]

        edge = next(item for item in self.observations if item["test"] == "CATALOG-01")
        message = indexed.get(edge["request_id"], {})
        headers = message.get("responseHeader", "")
        observed = {name: re.findall(rf"(?im)^{re.escape(name)}:[ \t]*([^\r\n]*)", headers) == [value]
                    for name, value in EDGE_HEADERS.items()}
        if self.args.case == "synthetic-failure":
            observed["x-content-type-options"] = False
        if "zap_message_id" in edge:
            self.expect("CFG-01", all(observed.values()), header_contract=observed,
                        synthetic=self.args.case == "synthetic-failure")
        if self.args.case == "missing-evidence":
            edge.pop("zap_message_id", None)
        alerts = self.zap("alert/view/alerts", baseurl=TARGET)["alerts"]
        test_by_message = {str(obs["zap_message_id"]): obs["test"] for obs in self.observations if "zap_message_id" in obs}
        report = [{"rule_id": a.get("pluginId"), "risk": a.get("risk"), "confidence": a.get("confidence"),
                   "route": urlsplit(a["url"]).path, "message_id": a.get("messageId"),
                   "cwe_id": alert_cwe(a),
                   "test": test_by_message.get(str(a.get("messageId")))}
                  for a in alerts if a.get("url", "").startswith(f"{TARGET}/")]
        self.write("zap-report.json", {"assignment_sha": self.args.assignment, "submission_sha": self.args.submission,
                                      "case": self.args.case, "session": metadata, "records_to_scan": 0,
                                      "transactions": self.observations, "alerts": report})
        unlinked = [obs["test"] for obs in self.observations if "zap_message_id" not in obs]
        if unlinked:
            raise MissingEvidence("Required ZAP transaction absent: " + ", ".join(unlinked))

    def run(self):
        reason = None
        missing_checks = list(REQUIRED_REDIS_CHECKS)
        missing_staging_checks = list(REQUIRED_STAGING_WRITES + REQUIRED_GATEWAY_CHECKS)
        try:
            metadata = self.configure()
            try:
                self.traffic()
            except (MissingEvidence, OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
                self.required_condition = f"{self.phase}: {safe_diagnostic(error)}"
            observed_checks = {item["id"] for item in self.results}
            missing_checks = [check for check in REQUIRED_REDIS_CHECKS if check not in observed_checks]
            missing_staging_checks = [check for check in REQUIRED_STAGING_WRITES + REQUIRED_GATEWAY_CHECKS if check not in observed_checks]
            if self.observations:
                self.report_zap(metadata)
            if missing_checks:
                self.phase = "required-check-evidence"
                reason = "Required Redis outage checks absent: " + ", ".join(missing_checks)
                if self.required_condition:
                    reason += ". " + self.required_condition
                raise MissingEvidence(reason)
            if missing_staging_checks:
                self.phase = "required-staging-evidence"
                reason = "Required staging checks absent: " + ", ".join(missing_staging_checks)
                if self.required_condition:
                    reason += ". " + self.required_condition
                raise MissingEvidence(reason)
            if self.required_condition:
                raise MissingEvidence(self.required_condition)
            failed = [item["id"] for item in self.results if not item["passed"]]
            verdict, code = ("check failed", 1) if failed else ("pass", 0)
            if failed:
                reason = "Blocking assertions: " + ", ".join(failed)
        except (MissingEvidence, OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
            verdict, code = "invalid", 2
            reason = f"{self.phase}: {safe_diagnostic(error)}"
        self.write("checks.json", {"results": self.results, "transactions": self.observations,
                                   "missing_required_checks": missing_checks,
                                   "missing_staging_checks": missing_staging_checks,
                                   "staging_writes": self.staging_writes})
        self.write("verdict.json", {"assignment_sha": self.args.assignment, "submission_sha": self.args.submission,
                                   "case": self.args.case, "verdict": verdict, "reason": reason})
        return code


def alert_cwe(alert):
    value = str(alert.get("cweid", alert.get("cweId", "")))
    return int(value) if re.fullmatch(r"[1-9][0-9]{0,5}", value) else None


def safe_diagnostic(error):
    return str(error) if isinstance(error, MissingEvidence) else type(error).__name__


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("project", "env_file", "assignment", "submission", "case"):
        parser.add_argument(name)
    parser.add_argument("trip", type=int)
    parser.add_argument("output", type=Path)
    return Suite(parser.parse_args()).run()


if __name__ == "__main__":
    raise SystemExit(main())
