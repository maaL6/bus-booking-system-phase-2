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
PROFILE_FIELDS = {"id", "fullName", "email", "phone", "role", "emailVerified"}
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
                idempotency_key=None, actor="anonymous"):
        self.phase = check_id
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key
        if body is not None:
            headers["Content-Type"] = "application/json"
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
        scoped = self.zap("pscan/view/scanOnlyInScope")["scanOnlyInScope"]
        rules = self.zap("pscan/view/scanners")["scanners"]
        addons = self.zap("autoupdate/view/installedAddons")["installedAddons"]
        if mode != "safe" or str(scoped).lower() != "true" or include != [SCOPE] or exclude or not rules:
            raise MissingEvidence("Required ZAP mode, scope, or passive scanner rules were unavailable")
        passive_addons = [{"id": a["id"], "version": a["version"]} for a in addons
                          if a.get("id") in {"pscan", "pscanrules", "authhelper"}]
        return {"version": version, "mode": mode, "scope": include, "excluded": exclude, "only_in_scope": True,
                "passive_addons": passive_addons, "passive_rule_count": len(rules)}

    def traffic(self):
        catalog, _ = self.request("CATALOG-01", "GET", "/api/trips?page=0&size=1", 200)
        self.check_catalog(catalog)
        _, challenge = self.request("AUTH-01", "GET", "/api/users/me", 401)
        self.expect("AUTH-02", challenge.get("www-authenticate") == "Bearer",
                    bearer_challenge=challenge.get("www-authenticate") == "Bearer")
        self.request("INV-01", "GET", "/v3/api-docs", 404)
        self.request("INV-02", "GET", "/actuator/health", 404)

        email = "passenger@example.com"
        password = "Classroom-" + secrets.token_hex(12)
        account, _ = self.request("AUTH-03", "POST", "/api/auth/register", 201, actor="new passenger",
                                  body={"fullName": "Classroom Passenger", "email": email,
                                        "password": password, "phone": "0912345678"})
        if not self.prerequisite(account.get("email") == email, "registration did not return the fixture account"):
            return
        self.phase = "fixture-mailbox"
        code = self.mailbox_code(email)
        self.request("AUTH-04", "POST", "/api/auth/verify-email", 204, actor="new passenger",
                     body={"email": email, "code": code})
        login, _ = self.request("AUTH-05", "POST", "/api/auth/login", 200, actor="verified passenger",
                                body={"email": email, "password": password})
        token = login.get("token")
        if not self.prerequisite(isinstance(token, str) and bool(token), "no fixture access token"):
            return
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
        details, _ = self.request("OBJ-01", "GET", f"/api/bookings/{booking_id}", 200,
                                  token=token, actor="booking owner")
        self.expect("OBJ-02", details.get("id") == booking_id and details.get("tripId") == self.args.trip,
                    fixture_booking_matches=details.get("id") == booking_id)

    def check_catalog(self, catalog):
        rows = catalog.get("content")
        count = len(rows) if isinstance(rows, list) else None
        first_matches = count == 1 and isinstance(rows[0], dict) and rows[0].get("id") == self.args.trip
        self.expect("CATALOG-02", catalog.get("size") == 1 and catalog.get("totalElements") == 2 and first_matches,
                    expected_page_size=1, observed_row_count=count, fixture_first_trip=first_matches,
                    two_fixture_trips=catalog.get("totalElements") == 2)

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
        try:
            metadata = self.configure()
            try:
                self.traffic()
            except (MissingEvidence, OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
                self.required_condition = f"{self.phase}: {safe_diagnostic(error)}"
            if self.observations:
                self.report_zap(metadata)
            if self.required_condition:
                raise MissingEvidence(self.required_condition)
            failed = [item["id"] for item in self.results if not item["passed"]]
            verdict, code = ("check failed", 1) if failed else ("pass", 0)
            if failed:
                reason = "Blocking assertions: " + ", ".join(failed)
        except (MissingEvidence, OSError, ValueError, KeyError, subprocess.TimeoutExpired) as error:
            verdict, code = "invalid", 2
            reason = f"{self.phase}: {safe_diagnostic(error)}"
        self.write("checks.json", {"results": self.results, "transactions": self.observations})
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
