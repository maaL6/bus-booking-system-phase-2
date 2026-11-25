"""Named defensive HTTP journeys for the disposable Bus Booking fixture."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from threading import Barrier, BrokenBarrierError, Lock
import base64
import json
import re
import time
from urllib.parse import urlsplit

from traffic import exchange, template, with_query

AUTH = "/api/auth"
BOOKINGS = "/api/bookings"
PROFILE = "/api/users/me"
TRIPS = "/api/trips"
ADMIN = "/api/admin"
ADMIN_TRIPS = ADMIN + "/trips"
ADMIN_BOOKINGS = ADMIN + "/bookings"
TTL = 120
PHONE = "0901234567"
SAFE_ERRORS = {
    400: {"INVALID_REQUEST", "VALIDATION_ERROR", "INVALID_VERIFICATION_CODE", "BUSINESS_ERROR"},
    401: {"UNAUTHORIZED"}, 403: {"FORBIDDEN"}, 404: {"NOT_FOUND"},
    409: {"INSUFFICIENT_SEATS", "TRIP_CONFLICT"}, 429: {"RATE_LIMITED"},
    500: {"INTERNAL_ERROR"},
}


USER_FIELDS = {"id", "fullName", "email", "phone", "role", "emailVerified"}
LOGIN_FIELDS = {"token", "tokenType", "expiresIn", "user"}
BOOKING_FIELDS = {
    "id", "bookingCode", "tripId", "passengerName", "passengerPhone", "quantity",
    "unitPrice", "totalAmount", "status", "bookedAt",
}
HISTORY_FIELDS = BOOKING_FIELDS - {"unitPrice"}
PAGE_FIELDS = {"content", "page", "size", "totalElements", "totalPages", "hasNext"}
ERROR_FIELDS = {"timestamp", "status", "error", "message", "path"}
INTERNAL_DETAIL = re.compile(
    r"\b(?:SQLSTATE|Caused by:|Traceback|jdbc:|spring\.datasource\.|"
    r"(?:java|org\.springframework|org\.postgresql|org\.hibernate)\.[\w.$]+)"
    r"|(?:^|\n)\s*at [\w.$]+\([^)]*\.java:\d+\)", re.IGNORECASE,
)


def response_shape(operation, status, data):
    if status not in (200, 201):
        return None
    if operation == "POST /api/auth/login":
        return isinstance(data, dict) and data.keys() == LOGIN_FIELDS and (
            isinstance(data["user"], dict) and data["user"].keys() == USER_FIELDS
        )
    if operation in {
        "POST /api/auth/register", "GET /api/auth/me", "GET /api/users/me",
        "PUT /api/users/me", "PUT /api/admin/users/{userId}/role",
    }:
        return isinstance(data, dict) and data.keys() == USER_FIELDS
    if operation in {
        "POST /api/bookings", "GET /api/bookings/{bookingId}", "DELETE /api/bookings/{bookingId}",
    }:
        return isinstance(data, dict) and data.keys() == BOOKING_FIELDS
    if operation == "GET /api/users/me/bookings":
        return isinstance(data, dict) and data.keys() == PAGE_FIELDS and isinstance(data["content"], list) and all(
            isinstance(row, dict) and row.keys() == HISTORY_FIELDS for row in data["content"]
        )
    return None


def string_values(data):
    if isinstance(data, str):
        yield data
    elif isinstance(data, (dict, list)):
        for value in (data.values() if isinstance(data, dict) else data):
            yield from string_values(value)


def error_contract(data, status, path, content_type):
    if not isinstance(data, dict) or data.keys() - {"details"} != ERROR_FIELDS:
        return False
    details = data.get("details", {})
    if not isinstance(details, dict) or any(not isinstance(value, str) for value in details.values()):
        return False
    if details and data["error"] != "VALIDATION_ERROR":
        return False
    return (
        type(data["status"]) is int and data["status"] == status
        and isinstance(data["error"], str) and data["error"] in SAFE_ERRORS[status]
        and isinstance(data["timestamp"], str) and bool(data["timestamp"])
        and data["path"] == urlsplit(path).path
        and isinstance(data["message"], str) and bool(data["message"].strip())
        and (status != 500 or data["message"] == "An internal error occurred")
        and content_type.split(";", 1)[0].strip().lower() == "application/json"
    )


def one_booking_history(data, booking_id, trip_id, quantity, total):
    return fields(data, page=0, totalElements=1, totalPages=1, hasNext=False) and (
        isinstance(data.get("content"), list) and len(data["content"]) == 1
        and fields(data["content"][0], id=booking_id, tripId=trip_id, quantity=quantity,
                   totalAmount=total, status="CONFIRMED")
    )


class FixtureError(Exception):
    """A journey dependency did not produce the required fixture."""


def fields(data, **expected):
    return isinstance(data, dict) and all(data.get(key) == value for key, value in expected.items())


def contains(data, identifier):
    return isinstance(data, list) and any(fields(row, id=identifier) for row in data)


def page_contains(data, identifier):
    return isinstance(data, dict) and contains(data.get("content"), identifier)


def excludes_secrets(data, allow_token=False):
    blocked = {"password", "passwordhash", "otp", "code", "stacktrace", "exception", "trace"}
    if not allow_token:
        blocked.add("token")
    if isinstance(data, list):
        return all(excludes_secrets(value, allow_token) for value in data)
    if isinstance(data, dict):
        return all(key.lower() not in blocked and excludes_secrets(value, allow_token)
                   for key, value in data.items())
    return True


class Journeys:
    def __init__(self, port, mail_port, scope, passwords, sql, progress=print, ownership=None, required_response=None):
        self.emit = progress
        self.last_progress = None
        self.ownership = ownership or {}
        self.required_response = required_response or {}
        self.started = time.monotonic()
        self.port = port
        self.mail_port = mail_port
        self.scope = scope
        self.passwords = passwords
        self.sql = sql
        self.tokens = {}
        self.issued_tokens = set()
        self.otp_values = set()
        self.login_times = []
        self.entries = []
        self.results = []
        self.markers = set(passwords.values())
        self.lock = Lock()

    def progress(self, line):
        self.last_progress = line
        self.emit(line)

    def check(self, case, passed, *, missing=False, **details):
        with self.lock:
            status = "MISSING" if missing else "PASS" if passed else "FAIL"
            self.results.append({"id": case, "status": status, "source": "http",
                                 "sequence": len(self.results) + 1,
                                 "elapsed_seconds": round(time.monotonic() - self.started, 3), **details})
            self.progress(f"{case}: {status}")

    def call(self, case, method, path, status, *, persona="public", body=None, verify=None,
             sensitive=False, token=None, actor=None):
        self.progress(f"{case}: running")
        token = token if token is not None else self.tokens.get(persona)
        response, captured = exchange(self.port, method, path, body, token)
        with self.lock:
            self.entries.append(captured)
        operation = template(method, captured["request"]["url"], self.scope)
        directives = {item.strip().lower() for item in response.headers.get("cache-control", "").split(",")}
        header_ok = not sensitive or "no-store" in directives
        data = response.data()
        login_success = path == AUTH + "/login" and status == 200 and response.status == 200
        safe = (response.status == 204 and response.body == "") or (
            data is not None and excludes_secrets(data, allow_token=login_success))
        payload = data
        issued = set(self.issued_tokens)
        if login_success and isinstance(data, dict):
            payload = {key: value for key, value in data.items() if key != "token"}
            if isinstance(data.get("token"), str) and data["token"]:
                issued.add(data["token"])
        # Error paths echo the URL by contract. Fixture numeric markers must not match path IDs.
        # Inspect decoded values so JSON escaping cannot conceal a fixture disclosure.
        error_text = payload
        if response.status >= 400 and isinstance(payload, dict):
            error_text = {key: value for key, value in payload.items() if key not in {"path", "timestamp"}}
        secrets = set(self.passwords.values()) | issued
        values_safe = all(not any(secret and secret in value for secret in secrets)
                          for value in string_values(payload))
        fixture_values = self.markers - secrets - self.otp_values
        otp_pattern = r"(?<![0-9])(?:%s)(?![0-9])" % "|".join(map(re.escape, sorted(self.otp_values)))
        error_disclosure = response.status >= 400 and any(
            INTERNAL_DETAIL.search(value) or any(marker in value for marker in fixture_values)
            or (self.otp_values and re.search(otp_pattern, value))
            for value in string_values(error_text)
        )
        error_ok = status not in SAFE_ERRORS or error_contract(
            data, status, path, response.headers.get("content-type", "")
        )
        shape = response_shape(operation, status, data)
        required = self.required_response.get(case, [])
        invariant = bool(verify(data, response)) if verify is not None else None
        assertions = {"no_store": header_ok if sensitive else None, "safe_response": safe,
                      "no_fixture_disclosure": values_safe and not error_disclosure,
                      "error_contract": error_ok if status in SAFE_ERRORS else None,
                      "response_fields": shape, "case_invariant": invariant}
        passed = response.status == status and all(value is not False for value in assertions.values())
        self.check(case, passed, missing=passed and any(assertions[name] is None for name in required),
                   operation=operation, persona=persona, actor=actor or persona,
                   ownership=self.ownership.get(case), expected_http=status, actual_http=response.status,
                   assertion=assertions)
        return data, response

    def otp(self, email, earlier_id=None):
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            inbox, _ = exchange(self.mail_port, "GET", "/api/v1/messages")
            if inbox.status != 200:
                raise FixtureError("Mailpit HTTP")
            for message in inbox.data()["messages"]:
                if message["ID"] != earlier_id and any(recipient["Address"] == email for recipient in message["To"]):
                    match = re.search(r"(?<![0-9])[0-9]{6}(?![0-9])", message["Snippet"])
                    if match:
                        return match.group(), message["ID"]
            time.sleep(0.2)
        raise FixtureError("Mailpit recipient or OTP missing")

    def register(self, name):
        email = f"{name}@security.example.com"
        self.markers.update({email, f"Fixture {name}"})
        user, response = self.call("register-" + name, "POST", AUTH + "/register", 201,
            body={"fullName": f"Fixture {name}", "email": email, "password": self.passwords["user"], "phone": PHONE},
            sensitive=True, verify=lambda data, _: fields(data, email=email, role="USER", emailVerified=False))
        if response.status != 201 or not isinstance(user, dict) or not isinstance(user.get("id"), int):
            raise FixtureError("registration fixture")
        return email, user["id"]

    def login(self, email, password, persona, expected=200, case=None):
        expected_role = {"owner": "USER", "other": "USER", "admin": "ADMIN", "root": "SUPER_ADMIN"}[persona]
        self.login_times.append(time.monotonic())
        data, response = self.call(case or f"login-{persona}", "POST", AUTH + "/login", expected,
            body={"email": email, "password": password}, sensitive=True, actor=persona,
            verify=(lambda data, _: (
                fields(data, tokenType="Bearer", expiresIn=TTL) and isinstance(data.get("token"), str)
                and bool(data["token"].strip())
                and fields(data.get("user"), email=email, role=expected_role, emailVerified=True)))
            if expected == 200 else None)
        if expected == 200:
            if response.status != 200 or not isinstance(data, dict) or not isinstance(data.get("token"), str):
                raise FixtureError("login fixture")
            self.tokens[persona] = data["token"]
            self.markers.add(data["token"])
            self.issued_tokens.add(data["token"])
        return response

    def verify_otp(self, case, email, code, status=204):
        self.markers.add(code)
        self.otp_values.add(code)
        return self.call(case, "POST", AUTH + "/verify-email", status,
                         body={"email": email, "code": code}, sensitive=True)

    def admin_call(self, case, method, path, status, body=None, verify=None, sensitive=False):
        for persona, expected in [("public", 401), ("owner", 403)]:
            self.call(f"{case}-{persona}", method, path, expected, persona=persona, body=body)
        return self.call(case, method, path, status, persona="admin", body=body, verify=verify, sensitive=sensitive)[0]

    @staticmethod
    def identifier(resource):
        if not isinstance(resource, dict) or not isinstance(resource.get("id"), int):
            raise FixtureError("resource ID missing")
        return resource["id"]

    def auth(self, long):
        root_email = "root@security.example.com"
        self.markers.update({root_email, "Fixture Root"})
        root_code, _ = self.otp(root_email)
        self.verify_otp("verify-root", root_email, root_code)
        self.login(root_email, self.passwords["root"], "root")

        self.owner = self.register("owner")
        email, owner_id = self.owner
        self.login(email, self.passwords["user"], "owner", 401, "login-pending")
        code, _ = self.otp(email)
        self.verify_otp("verify-owner", email, code)
        self.verify_otp("otp-single-use", email, code, 400)
        self.login(email, self.passwords["user"], "owner")

        other_email, self.other_id = self.register("other")
        code, _ = self.otp(other_email)
        self.verify_otp("verify-other", other_email, code)
        self.login(other_email, self.passwords["user"], "other")

        self.admin_email, self.admin_id = self.register("admin")
        code, _ = self.otp(self.admin_email)
        self.verify_otp("verify-admin", self.admin_email, code)
        self.role_path = f"{ADMIN}/users/{self.admin_id}/role"
        self.call("role-public", "PUT", self.role_path, 401, body={"role": "ADMIN"})
        self.call("role-user", "PUT", self.role_path, 403, persona="owner", body={"role": "ADMIN"})
        self.check("role-unchanged", self.sql(
            "SELECT r.name FROM users u JOIN roles r ON r.id = u.role_id "
            f"WHERE u.id = {self.admin_id}") == "USER", source="postgresql")
        self.call("role-promote", "PUT", self.role_path, 200, persona="root", body={"role": "ADMIN"},
                  verify=lambda data, _: fields(data, id=self.admin_id, role="ADMIN"))
        self.login(self.admin_email, self.passwords["user"], "admin")
        self.call("role-admin", "PUT", self.role_path, 403, persona="admin", body={"role": "USER"})
        self.call("role-rejected-state", "GET", AUTH + "/me", 200, persona="admin",
                  verify=lambda data, _: fields(data, id=self.admin_id, role="ADMIN"))
        self.call("role-enum", "PUT", self.role_path, 400, persona="root", body={"role": 1})
        self.call("role-enum-state", "GET", AUTH + "/me", 200, persona="admin",
                  verify=lambda data, _: fields(data, id=self.admin_id, role="ADMIN"))

        self.call("auth-anonymous", "GET", AUTH + "/me", 401)
        self.call("auth-invalid-token", "GET", AUTH + "/me", 401, persona="invalid", token="invalid")
        self.call("auth-identity", "GET", AUTH + "/me", 200, persona="owner", sensitive=True,
                  verify=lambda data, response: fields(data, id=owner_id, email=email, role="USER", emailVerified=True)
                  and "set-cookie" not in response.headers)
        for persona, role, address, user_id in [
            ("other", "USER", other_email, self.other_id),
            ("admin", "ADMIN", self.admin_email, self.admin_id),
            ("root", "SUPER_ADMIN", root_email, None),
        ]:
            self.call(f"session-{persona}", "GET", AUTH + "/me", 200, persona=persona, sensitive=True,
                      verify=lambda data, _: fields(data, email=address, role=role, emailVerified=True)
                      and isinstance(data.get("id"), int) and (user_id is None or data["id"] == user_id))
        # Auth credentials are carried in JSON and Bearer headers by the positive controls.
        self.call("auth-resend-generic", "POST", AUTH + "/resend-verification", 202,
                  body={"email": "absent@security.example.com"}, sensitive=True,
                  verify=lambda data, _: data == {
                      "message": "If the account is eligible, a verification email has been sent"})

        before = self.mail_total()
        bad_email = "invalid\r\nSECURITY_SUITE_CRLF_LINE@security.example.com"
        self.call("smtp-register-crlf", "POST", AUTH + "/register", 400,
                  body={"fullName": "Fixture CRLF", "email": bad_email, "password": self.passwords["user"], "phone": PHONE})
        self.call("smtp-resend-crlf", "POST", AUTH + "/resend-verification", 400, body={"email": bad_email})
        self.check("smtp-no-delivery", self.mail_total() == before, source="mailpit")

        hashes = self.sql("SELECT password FROM users WHERE email IN ('owner@security.example.com',"
                          "'other@security.example.com') ORDER BY email").splitlines()
        bcrypt = [re.fullmatch(r"\$2[aby]\$(\d\d)\$([./A-Za-z0-9]{22})[./A-Za-z0-9]{31}", value)
                  for value in hashes]
        self.check("bcrypt-random-salt", len(bcrypt) == 2 and all(bcrypt)
                   and bcrypt[0][2] != bcrypt[1][2], source="postgresql")
        self.check("bcrypt-cost", len(bcrypt) == 2 and all(bcrypt) and all(int(match[1]) >= 10 for match in bcrypt), source="postgresql")

        if long:
            self.pending, _ = self.register("pending")
            self.pending_code, self.pending_mail = self.otp(self.pending)
            self.otp_deadline = time.monotonic() + 601
            self.call("otp-cooldown", "POST", AUTH + "/resend-verification", 429, body={"email": self.pending},
                      verify=lambda _, response: response.headers.get("retry-after", "").isdigit())

    def mail_total(self):
        response, _ = exchange(self.mail_port, "GET", "/api/v1/messages")
        if response.status != 200:
            raise FixtureError("Mailpit count")
        return response.data()["total"]

    def profile_record(self, user_id):
        return json.loads(self.sql(
            "SELECT json_build_array(u.id, u.full_name, u.email, u.phone, r.name, u.email_verified, u.status) "
            "FROM users u JOIN roles r ON r.id = u.role_id "
            f"WHERE u.id = {user_id}"))

    def profile(self):
        email, owner_id = self.owner
        update = {"fullName": "Updated Fixture", "phone": "0912345678"}
        self.markers.add(update["fullName"])
        self.call("profile-anonymous", "GET", PROFILE, 401)
        self.call("profile-write-anonymous", "PUT", PROFILE, 401, body=update)
        self.call("profile-read", "GET", PROFILE, 200, persona="owner", sensitive=True,
                  verify=lambda data, _: fields(data, id=owner_id, email=email, fullName="Fixture owner"))
        owner_before = self.profile_record(owner_id)
        other_before = self.profile_record(self.other_id)
        self.call("profile-extra-field", "PUT", PROFILE, 400, persona="owner", body={**update, "role": "ADMIN"})
        self.call("profile-denied-state", "GET", PROFILE, 200, persona="owner",
                  verify=lambda data, _: fields(data, id=owner_id, fullName="Fixture owner", role="USER"))
        rejected_owner = self.profile_record(owner_id) == owner_before
        rejected_other = self.profile_record(self.other_id) == other_before
        self.check("profile-committed-boundary", rejected_owner and rejected_other,
                   source="postgresql", phase="rejected", state_matches=rejected_owner and rejected_other,
                   owner_record_matches=rejected_owner, other_record_matches=rejected_other)
        self.call("profile-write", "PUT", PROFILE, 200, persona="owner", body=update, sensitive=True,
                  verify=lambda data, _: fields(data, id=owner_id, email=email, role="USER", **update))
        self.call("profile-write-state", "GET", AUTH + "/me", 200, persona="owner", sensitive=True,
                  verify=lambda data, _: fields(data, id=owner_id, **update))
        expected_owner = [owner_id, update["fullName"], email, update["phone"], "USER", True, "ACTIVE"]
        accepted_owner = self.profile_record(owner_id) == expected_owner
        accepted_other = self.profile_record(self.other_id) == other_before
        self.check("profile-committed-boundary", accepted_owner and accepted_other,
                   source="postgresql", phase="accepted", state_matches=accepted_owner and accepted_other,
                   owner_record_matches=accepted_owner, other_record_matches=accepted_other)
        self.call("unlisted-method-denied", "DELETE", PROFILE, 403, persona="owner")

    def catalog(self):
        loc = f"{ADMIN}/locations"
        # An ordinary name with punctuation checks literal search and persistence.
        location = {"name": "O'Connor Terminal", "province": "Fixture Province", "address": "First Street"}
        a = self.identifier(self.admin_call("location-create", "POST", loc, 201, location,
                            lambda data, _: fields(data, **location)))
        b = self.identifier(self.call("location-create-second", "POST", loc, 201, persona="admin",
                            body={**location, "name": "Other Terminal"})[0])
        location["address"] = "Updated Street"
        self.admin_call("location-update", "PUT", f"{loc}/{a}", 200, location,
                        lambda data, _: fields(data, id=a, **location))
        self.admin_call("location-list", "GET", with_query(loc, q=location["name"]), 200,
                        verify=lambda data, _: contains(data, a) and not contains(data, b))
        self.call("locations-public", "GET", with_query("/api/locations", q=location["name"]), 200,
                  verify=lambda data, _: contains(data, a) and not contains(data, b))

        op = f"{ADMIN}/operators"
        operator = {"name": "Security Bus", "address": "Fixture Depot", "email": "operator@security.example.com", "phone": PHONE}
        oid = self.identifier(self.admin_call("operator-create", "POST", op, 201, operator,
                              lambda data, _: fields(data, name=operator["name"], status="ACTIVE")))
        self.admin_call("operator-update", "PUT", f"{op}/{oid}", 200,
                        {**operator, "address": "New Depot", "status": "ACTIVE"},
                        lambda data, _: fields(data, id=oid, address="New Depot"))
        self.admin_call("operator-list", "GET", op, 200, verify=lambda data, _: contains(data, oid))

        route = {"originId": a, "destinationId": b, "estimatedDurationMinutes": 90}
        ro = f"{ADMIN}/routes"
        rid = self.identifier(self.admin_call("route-create", "POST", ro, 201, route,
                              lambda data, _: fields(data, status="ACTIVE")))
        self.admin_call("route-update", "PUT", f"{ro}/{rid}", 200,
                        {**route, "estimatedDurationMinutes": 100, "status": "ACTIVE"},
                        lambda data, _: fields(data, id=rid, estimatedDurationMinutes=100))
        self.admin_call("route-list", "GET", ro, 200, verify=lambda data, _: contains(data, rid))

        ve = f"{ADMIN}/vehicles"
        vehicle = {"operatorId": oid, "licensePlate": "29B12345", "vehicleType": "Coach", "seatCapacity": 2}
        vid = self.identifier(self.admin_call("vehicle-create", "POST", ve, 201, vehicle,
                              lambda data, _: fields(data, seatCapacity=2, status="ACTIVE")))
        self.admin_call("vehicle-update", "PUT", f"{ve}/{vid}", 200, {**vehicle, "status": "ACTIVE", "seatCapacity": 3},
                        lambda data, _: fields(data, id=vid, seatCapacity=3))
        self.admin_call("vehicle-list", "GET", ve, 200, verify=lambda data, _: contains(data, vid))
        depart = datetime.now(timezone.utc).replace(tzinfo=None, microsecond=0) + timedelta(days=2)
        self.trip_body = {"routeId": rid, "vehicleId": vid, "departureTime": depart.isoformat(),
                          "arrivalTime": (depart + timedelta(hours=2)).isoformat(), "price": 125}
        self.trip_id = self.identifier(self.admin_call("trip-create", "POST", ADMIN_TRIPS, 201, self.trip_body,
                                       lambda data, _: fields(data, status="SCHEDULED", availableSeats=3)))
        self.trip = f"{TRIPS}/{self.trip_id}"
        self.admin_call("trip-update", "PUT", f"{ADMIN_TRIPS}/{self.trip_id}", 200, self.trip_body,
                        lambda data, _: fields(data, id=self.trip_id, price=125))
        self.admin_call("trip-list", "GET", ADMIN_TRIPS, 200, verify=lambda data, _: page_contains(data, self.trip_id))
        self.call("trips-public", "GET", TRIPS, 200, verify=lambda data, _: page_contains(data, self.trip_id))
        self.call("trip-public-detail", "GET", self.trip, 200, verify=lambda data, _: fields(data, id=self.trip_id))
        self.call("trip-not-found", "GET", "/api/trips/999999", 404)

    def booking_state(self, phase, expected_seats, expected_rows):
        seats, rows = json.loads(self.sql(
            "SELECT json_build_array(available_seats, "
            "coalesce((SELECT json_agg(json_build_array(id, user_id, quantity, unit_price, total_amount, status) "
            "ORDER BY id) FROM bookings WHERE trip_id = trips.id), '[]'::json)) "
            f"FROM trips WHERE id = {self.trip_id}"))
        expected_rows = sorted(expected_rows)
        rows_match = rows == expected_rows
        self.check("booking-committed-boundary", seats == expected_seats and rows_match,
                   source="postgresql", phase=phase, state_matches=seats == expected_seats and rows_match,
                   expected_seats=expected_seats, actual_seats=seats,
                   expected_bookings=len(expected_rows), actual_bookings=len(rows), booking_rows_match=rows_match)

    def booking(self):
        booking_body = {"tripId": self.trip_id, "passengerName": "Fixture Passenger", "passengerPhone": PHONE, "quantity": 2}
        self.markers.add(booking_body["passengerName"])
        self.call("booking-anonymous", "POST", BOOKINGS, 401, body=booking_body)
        for name in ["admin", "root"]:
            self.call(f"booking-create-{name}", "POST", BOOKINGS, 403, persona=name, body=booking_body)
            self.call(f"booking-history-{name}", "GET", PROFILE + "/bookings", 403, persona=name)
        self.call("booking-insufficient-seats", "POST", BOOKINGS, 409, persona="owner", body={**booking_body, "quantity": 4})
        self.booking_state("creation_rejected", 3, [])
        data, _ = self.call("booking-create", "POST", BOOKINGS, 201, persona="owner", sensitive=True, body=booking_body,
                            verify=lambda data, _: fields(data, tripId=self.trip_id, quantity=2,
                                                          status="CONFIRMED", unitPrice=125, totalAmount=250))
        bid = self.identifier(data)
        owner_row = [bid, self.owner[1], 2, 125, 250, "CONFIRMED"]
        self.booking_state("owner_created", 1, [owner_row])
        booking = f"{BOOKINGS}/{bid}"
        self.call("booking-read-anonymous", "GET", booking, 401)
        self.call("booking-cancel-anonymous", "DELETE", booking, 401)
        self.call("booking-read-other", "GET", booking, 403, persona="other")
        self.call("booking-cancel-other", "DELETE", booking, 403, persona="other")
        self.booking_state("cancellation_rejected", 1, [owner_row])
        for name in ["owner", "admin", "root"]:
            self.call(f"booking-read-{name}", "GET", booking, 200, persona=name, sensitive=True,
                      verify=lambda data, _: fields(data, id=bid, tripId=self.trip_id, status="CONFIRMED",
                                                    quantity=2, unitPrice=125, totalAmount=250,
                                                    passengerName=booking_body["passengerName"], passengerPhone=PHONE))
        self.call("booking-history-anonymous", "GET", PROFILE + "/bookings", 401)
        self.call("booking-history-owner", "GET", PROFILE + "/bookings", 200, persona="owner", sensitive=True,
                  verify=lambda data, _: one_booking_history(data, bid, self.trip_id, 2, 250))
        other_data, _ = self.call("booking-create-other-owned", "POST", BOOKINGS, 201, persona="other",
                                  body={**booking_body, "quantity": 1}, sensitive=True,
                                  verify=lambda data, _: fields(data, tripId=self.trip_id, status="CONFIRMED",
                                                                quantity=1, unitPrice=125, totalAmount=125))
        other_id = self.identifier(other_data)
        other_row = [other_id, self.other_id, 1, 125, 125, "CONFIRMED"]
        self.booking_state("other_created", 0, [owner_row, other_row])
        other_booking = f"{BOOKINGS}/{other_id}"
        self.call("booking-history-other", "GET", PROFILE + "/bookings", 200, persona="other", sensitive=True,
                  verify=lambda data, _: one_booking_history(data, other_id, self.trip_id, 1, 125))
        self.call("booking-history-owner-isolated", "GET", PROFILE + "/bookings", 200, persona="owner", sensitive=True,
                  verify=lambda data, _: one_booking_history(data, bid, self.trip_id, 2, 250))
        self.call("booking-cancel-other-owned", "DELETE", other_booking, 200, persona="other", sensitive=True,
                  verify=lambda data, _: fields(data, id=other_id, status="CANCELLED"))
        other_row[-1] = "CANCELLED"
        self.booking_state("other_cancelled", 1, [owner_row, other_row])
        self.admin_call("admin-booking-list", "GET", ADMIN_BOOKINGS, 200,
                        verify=lambda data, _: page_contains(data, bid), sensitive=True)
        self.call("trip-cancel-conflict", "DELETE", f"{ADMIN_TRIPS}/{self.trip_id}", 409, persona="admin")
        self.call("booking-cancel-owner", "DELETE", booking, 200, persona="owner", sensitive=True,
                  verify=lambda data, _: fields(data, id=bid, status="CANCELLED"))
        owner_row[-1] = "CANCELLED"
        self.booking_state("owner_cancelled", 3, [owner_row, other_row])
        self.call("booking-restored", "GET", self.trip, 200, verify=lambda data, _: fields(data, availableSeats=3))
        self.call("booking-cancel-repeat", "DELETE", booking, 400, persona="owner")
        self.booking_state("repeat_cancellation_rejected", 3, [owner_row, other_row])
        for name in ["admin", "root"]:
            data, _ = self.call(f"booking-create-for-{name}", "POST", BOOKINGS, 201, persona="owner",
                                body=booking_body, sensitive=True,
                                verify=lambda data, _: fields(data, tripId=self.trip_id, status="CONFIRMED",
                                                              quantity=2, unitPrice=125, totalAmount=250))
            new_id = self.identifier(data)
            self.call(f"booking-cancel-{name}", "DELETE", f"{BOOKINGS}/{new_id}", 200, persona=name, sensitive=True,
                      verify=lambda data, _: fields(data, id=new_id, status="CANCELLED"))
        self.call("booking-final-seats", "GET", self.trip, 200, verify=lambda data, _: fields(data, availableSeats=3))

    def finish(self):
        self.admin_call("trip-cancel", "DELETE", f"{ADMIN_TRIPS}/{self.trip_id}", 200,
                        verify=lambda data, _: fields(data, id=self.trip_id, status="CANCELLED"))
        self.call("booking-cancelled-trip", "POST", BOOKINGS, 400, persona="owner",
                  body={"tripId": self.trip_id, "passengerName": "Fixture Passenger", "passengerPhone": PHONE, "quantity": 1})
        self.call("role-demote", "PUT", self.role_path, 200, persona="root", body={"role": "USER"},
                  verify=lambda data, _: fields(data, id=self.admin_id, role="USER"))
        self.call("role-revoked-old-token", "GET", ADMIN_TRIPS, 403, persona="admin")
        self.call("role-old-token-current-user", "GET", AUTH + "/me", 200, persona="admin", sensitive=True,
                  verify=lambda data, _: fields(data, id=self.admin_id, role="USER"))

    def long_concurrency(self, selected_cycle=None):
        cycles = range(12) if selected_cycle is None else [selected_cycle]
        for cycle in cycles:
            body = {**self.trip_body, "departureTime":
                    (datetime.fromisoformat(self.trip_body["departureTime"]) + timedelta(days=cycle+1)).isoformat(),
                    "arrivalTime": (datetime.fromisoformat(self.trip_body["arrivalTime"]) + timedelta(days=cycle+1)).isoformat()}
            data, _ = self.call(f"race-trip-{cycle}", "POST", ADMIN_TRIPS, 201, persona="admin", body=body)
            trip_id = self.identifier(data)
            start = Barrier(2, timeout=10)

            def reserve(persona):
                self.progress(f"race-{cycle}-{persona}: running")
                try:
                    start.wait()
                except BrokenBarrierError as error:
                    raise FixtureError("race barrier did not synchronize") from error
                launched = time.monotonic() - self.started
                response, captured = exchange(
                    self.port, "POST", BOOKINGS,
                    {"tripId": trip_id, "passengerName": "Fixture Race", "passengerPhone": PHONE, "quantity": 3},
                    self.tokens[persona])
                return time.monotonic() - self.started, launched, persona, response, captured

            with ThreadPoolExecutor(max_workers=2) as executor:
                attempts = sorted(executor.map(reserve, ("owner", "other")))
            for finished, launched, persona, response, captured in attempts:
                self.entries.append(captured)
                data = response.data()
                created = response.status == 201 and fields(data, tripId=trip_id, status="CONFIRMED", quantity=3)
                conflict = response.status == 409 and fields(data, error="INSUFFICIENT_SEATS", status=409)
                self.check(f"race-{cycle}-{persona}", created or conflict,
                           operation=f"POST {BOOKINGS}", persona=persona, expected_http=[201, 409],
                           actual_http=response.status, request_started_seconds=round(launched, 6),
                           response_received_seconds=round(finished, 6))
            self.progress(f"race-invariant-{cycle}: running")
            http_statuses = sorted(attempt[3].status for attempt in attempts)
            seats, bookings, confirmed = map(int, self.sql(
                "SELECT available_seats, (SELECT count(*) FROM bookings WHERE trip_id = trips.id), "
                "(SELECT count(*) FROM bookings WHERE trip_id = trips.id AND status = 'CONFIRMED') "
                f"FROM trips WHERE id = {trip_id}").split("|"))
            self.check(f"race-invariant-{cycle}",
                       http_statuses == [201, 409] and (seats, bookings, confirmed) == (0, 1, 1),
                       source="http+postgresql", actual_http_pair=http_statuses,
                       available_seats=seats, bookings=bookings, confirmed_bookings=confirmed)

    def rate(self):
        # Login is the only one of the four endpoint-specific buckets consumed here.
        if time.monotonic() - self.login_times[0] > 45:
            self.until(self.login_times[-1] + 61)
            already_used = 0
        else:
            already_used = len(self.login_times)
        for attempt in range(10 - already_used):
            self.call(f"login-quota-attempt-{attempt}", "POST", AUTH + "/login", 401,
                      body={"email": self.owner[0], "password": self.passwords["wrong"]}, sensitive=True)
        _, response = self.call("login-limit", "POST", AUTH + "/login", 429,
                                body={"email": self.owner[0], "password": self.passwords["wrong"]},
                                verify=lambda _, result: result.headers.get("retry-after", "").isdigit()
                                and 0 < int(result.headers["retry-after"]) <= 60)
        retry = response.headers.get("retry-after", "")
        passed = response.status == 429 and retry.isdigit() and 0 < int(retry) <= 60
        return time.monotonic() + (int(retry) + 1 if passed else 61)

    def until(self, deadline, case=None):
        if case:
            self.progress(f"{case}: waiting for the real-time boundary")
        while time.monotonic() < deadline:
            time.sleep(min(1, max(0, deadline - time.monotonic())))

    def long_temporal(self, rate_deadline, group=None):
        if group in (None, "rate_recovery"):
            self.until(rate_deadline, "login-after-window")
            self.login(self.owner[0], self.passwords["user"], "owner", case="login-after-window")
        if group == "rate_recovery":
            return
        if group in (None, "jwt"):
            token = self.tokens["owner"]
            encoded = token.split(".")[1]
            claim = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
            self.check("jwt-issued-lifetime", claim["exp"] - claim["iat"] == TTL)
            self.call("jwt-live-before-expiry", "GET", AUTH + "/me", 200, persona="owner", sensitive=True,
                      verify=lambda data, _: fields(data, id=self.owner[1]))
            self.until(time.monotonic() + max(0, claim["exp"] - time.time()) + 2, "jwt-live-after-expiry")
            self.call("jwt-live-after-expiry", "GET", AUTH + "/me", 401, persona="expired", token=token)
            self.login(self.owner[0], self.passwords["user"], "owner", case="login-fresh-after-expiry")
            self.call("jwt-fresh-control", "GET", AUTH + "/me", 200, persona="owner",
                      verify=lambda data, _: fields(data, id=self.owner[1]))
        if group in (None, "otp"):
            self.until(self.otp_deadline, "otp-live-after-expiry")
            self.verify_otp("otp-live-after-expiry", self.pending, self.pending_code, 400)
            self.call("otp-resend-after-cooldown", "POST", AUTH + "/resend-verification", 202,
                      body={"email": self.pending}, sensitive=True)
            new_code, new_mail = self.otp(self.pending, self.pending_mail)
            self.check("otp-resend-previous-mail", new_mail != self.pending_mail, source="mailpit")
            self.verify_otp("otp-fresh-control", self.pending, new_code)
