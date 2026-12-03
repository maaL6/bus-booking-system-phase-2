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
PROFILE_FIELDS = {"id", "fullName", "email", "phone", "role", "emailVerified"}
TRIP_FIELDS = {"id", "routeId", "vehicleId", "route", "vehicle", "origin", "destination", "vehicleType",
               "operatorName", "departureTime", "arrivalTime", "price", "availableSeats", "status"}
ADMIN_TRIPS = "/api/admin/trips?page=0&size=1"
REQUIRED_REDIS_CHECKS = ("DEP-01", "DEP-02", "DEP-03", "DEP-04")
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
        self.required_condition = None

    def exec(self, service, command, payload=None):
        completed = subprocess.run([*self.compose, "exec", "-T", service, *command],
                                   input=payload, text=True, capture_output=True, timeout=20)
        if completed.returncode:
            raise MissingEvidence(f"{service} command did not complete")
        return json.loads(completed.stdout)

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
                idempotency_key=None, actor="anonymous", origin=None):
        self.phase = check_id
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key
        if body is not None:
            headers["Content-Type"] = "application/json"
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

    def mailbox_code(self, email):
        lookup = urlencode({"query": f"to:{email}"})
        base = "http://localhost:8025/api/v1"
        for _ in range(15):
            result = self.exec("mailpit", ["wget", "-qO-", f"{base}/search?{lookup}"])
            messages = result.get("messages") or []
            if messages:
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

        email = PASSENGER_EMAIL
        password = "Classroom-" + secrets.token_hex(12)
        account, _ = self.request("AUTH-03", "POST", "/api/auth/register", 201, actor="new passenger",
                                  body={"fullName": "Classroom Passenger", "email": email,
                                        "password": password, "phone": "0912345678"})
        if not self.prerequisite(account.get("email") == email, "registration did not return the fixture account"):
            return
        pending_identity = (set(account) == PROFILE_FIELDS and account.get("role") == "USER"
                            and account.get("emailVerified") is False)
        self.expect("PROP-05", pending_identity, initial_passenger_projection=pending_identity)
        pending, _ = self.request("AUTH-07", "POST", "/api/auth/login", 401, actor="pending passenger",
                                  body={"email": email, "password": password})
        self.expect("AUTH-08", "token" not in pending, no_session_token="token" not in pending)
        self.phase = "fixture-mailbox"
        code = self.mailbox_code(email)
        self.request("AUTH-04", "POST", "/api/auth/verify-email", 204, actor="new passenger",
                     body={"email": email, "code": code})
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
        changes = {"fullName": "Classroom Updated", "phone": "0912345679"}
        self.request("PROP-02", "PUT", "/api/users/me", 200, body=changes, token=token, actor="verified passenger")
        persisted, _ = self.request("PROP-03", "GET", "/api/users/me", 200, token=token, actor="verified passenger")
        unchanged = all(persisted.get(field) == profile.get(field) for field in ("id", "email", "role", "emailVerified"))
        applied = all(persisted.get(field) == value for field, value in changes.items())
        self.expect("PROP-04", identity and unchanged and applied,
                    allowed_edits_persisted=applied, protected_fields_unchanged=unchanged)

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
            self.check_admin_and_redis_outage(token, other_token)

    def check_admin_and_redis_outage(self, admin_token, passenger_token):
        if self.admin_read_policy(admin_token):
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
        changed = self.exec("postgres", [
            "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-v", f"fixture_email={PASSENGER_EMAIL}",
            "-U", "busbooking_user", "-d", "busbooking_dev_fresh",
        ], """
            UPDATE users SET role_id = (SELECT id FROM roles WHERE name = 'ADMIN')
            WHERE email = :'fixture_email' AND email_verified
              AND role_id = (SELECT id FROM roles WHERE name = 'USER')
            RETURNING 1;
        """)
        if not self.prerequisite(changed == 1, "fixture passenger role was not changed"):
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
        try:
            metadata = self.configure()
            try:
                self.traffic()
            except (MissingEvidence, OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
                self.required_condition = f"{self.phase}: {safe_diagnostic(error)}"
            observed_checks = {item["id"] for item in self.results}
            missing_checks = [check for check in REQUIRED_REDIS_CHECKS if check not in observed_checks]
            if self.observations:
                self.report_zap(metadata)
            if missing_checks:
                self.phase = "required-check-evidence"
                reason = "Required Redis outage checks absent: " + ", ".join(missing_checks)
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
                                   "missing_required_checks": missing_checks})
        self.write("verdict.json", {"assignment_sha": self.args.assignment, "submission_sha": self.args.submission,
                                   "case": self.args.case, "verdict": verdict, "reason": reason})
        return code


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
