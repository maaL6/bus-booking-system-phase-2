"""Send fixed contract tests through the local gateway and record their HTTPS exchanges."""
from datetime import datetime, timedelta
from http.client import HTTPConnection, HTTPSConnection
import json
import os
import re
import secrets
import ssl
from time import monotonic, sleep
from urllib.parse import parse_qsl, urlsplit
from zoneinfo import ZoneInfo

ORIGIN = "https://127.0.0.1"
FRONTEND = "https://frontend.example.test"
PHONE = "0901234567"
HSTS = "max-age=300"
ADMIN = "/api/admin"
AUTH = "/api/auth"
SELF_CHECK = "/_zap_fixture_control"


class CheckError(ValueError):
    """A controlled execution error whose message may be published."""


def headers(items):
    return [{"name": name, "value": value} for name, value in items]


def directives(fields):
    return {directive.strip().lower() for field in fields for directive in field.split(",")}


def har_entry(method, path, request_headers, body, status, reason, response_headers, text):
    response = {name.lower(): value for name, value in response_headers}
    request = {
        "method": method, "url": ORIGIN + path, "httpVersion": "HTTP/1.1",
        "headers": headers([("Host", "127.0.0.1"), *request_headers]), "cookies": [],
        "queryString": headers(parse_qsl(urlsplit(path).query)), "headersSize": -1, "bodySize": len(body),
    }
    if body:
        request["postData"] = {"mimeType": "application/json", "text": body.decode()}
    size = len(text.encode())
    return {
        "startedDateTime": datetime.now().astimezone().isoformat(), "time": 0,
        "request": request, "cache": {}, "timings": {"send": 0, "wait": 0, "receive": 0},
        "response": {
            "status": status, "statusText": reason, "httpVersion": "HTTP/1.1",
            "headers": headers(response_headers), "cookies": [],
            "content": {"size": size, "text": text, "mimeType": response.get("content-type", "")},
            "redirectURL": response.get("location", ""), "headersSize": -1, "bodySize": size,
        },
    }


class Gateway:
    def __init__(self, gateway_port, mail_port, cert, operations, receipt):
        self.gateway_port = gateway_port
        self.mail_port = mail_port
        self.tls = ssl.create_default_context(cafile=str(cert))
        self.operations = operations
        self.cases = receipt["cases"]
        self.entries = {}
        self.tokens = {}
        self.roles = {"anonymous": "ANONYMOUS"}

    def call(self, case, method, route, expected, *, actor="anonymous", body=None, extra=(), no_store=False):
        path, _, _ = route.partition("?")
        operation = f"{method} {path}"
        if operation not in self.operations and method != "OPTIONS":
            matches = [item for item in self.operations if re.fullmatch(
                re.sub(r"\\\{[^}]+\\\}", r"[0-9]+", re.escape(item)), operation)]
            if len(matches) != 1:
                raise CheckError(f"{case}: operation missing or ambiguous in OpenAPI")
            operation, = matches
        if case in self.entries:
            raise CheckError("Duplicate case ID")
        fields = {"Accept": "application/json", **dict(extra)}
        payload = json.dumps(body, ensure_ascii=True).encode() if body is not None else b""
        if payload:
            fields.update({"Content-Type": "application/json", "Content-Length": str(len(payload))})
        if actor != "anonymous":
            fields["Authorization"] = "Bearer " + self.tokens[actor]
        connection = HTTPSConnection("127.0.0.1", self.gateway_port, context=self.tls, timeout=15)
        try:
            connection.request(method, route, body=payload or None, headers=fields)
            response = connection.getresponse()
            response_headers = response.getheaders()
            text = response.read().decode()
            status = response.status
            reason = response.reason
        finally:
            connection.close()
        wire = {}
        for name, value in response_headers:
            wire.setdefault(name.lower(), []).append(value)
        self.entries[case] = har_entry(method, route, list(fields.items()), payload,
                                       status, reason, response_headers, text)
        checks = {
            "status": status == expected,
            "edgeHeaders": all(wire.get(name) == [value] for name, value in (
                ("strict-transport-security", HSTS), ("x-content-type-options", "nosniff"),
                ("x-frame-options", "DENY"), ("referrer-policy", "no-referrer"))) and "server" not in wire,
            "noSessionCookie": all(not value.lstrip().lower().startswith("jsessionid=")
                                   for value in wire.get("set-cookie", [])),
        }
        if no_store or expected >= 400:
            checks["noStore"] = "no-store" in directives(wire.get("cache-control", []))
        if expected == 401:
            checks["bearerChallenge"] = any(value.lower().startswith("bearer")
                                            for value in wire.get("www-authenticate", []))
        self.cases[case] = {"operation": operation, "actor": actor, "lastWitnessedRole": self.roles.get(actor),
                            "expectedStatus": expected,
                            "status": status, "checks": checks}
        try:
            data = json.loads(text) if text else None
        except ValueError:
            data = None
        return data, wire

    def expect(self, case, passed):
        self.cases[case]["responseContract"] = bool(passed)

    def identity(self, case, data):
        valid = isinstance(data, dict) and type(data.get("id")) is int and data["id"] > 0
        self.expect(case, valid)
        if not valid:
            raise CheckError(f"{case}: resource ID missing")
        return data["id"]

    def data(self, *args, **kwargs):
        data, _ = self.call(*args, **kwargs)
        return data

    def otp(self, email):
        deadline = monotonic() + 20
        while monotonic() < deadline:
            connection = HTTPConnection("127.0.0.1", self.mail_port, timeout=5)
            try:
                connection.request("GET", "/api/v1/messages")
                response = connection.getresponse()
                if response.status != 200:
                    raise CheckError("Mailpit HTTP failed")
                inbox = json.loads(response.read())
            finally:
                connection.close()
            for message in inbox["messages"]:
                if any(recipient["Address"] == email for recipient in message["To"]):
                    match = re.search(r"(?<![0-9])[0-9]{6}(?![0-9])", message["Snippet"])
                    if match:
                        return match.group()
            sleep(0.25)
        raise CheckError("Mailpit OTP missing")

    def user(self, actor, password, role="USER"):
        email = f"{actor}@security.example.com"
        identifier = None
        if role == "USER":
            case = f"register-{actor}"
            data = self.data(case, "POST", AUTH + "/register", 201, no_store=True,
                             body={"email": email, "password": password, "fullName": "Fixture User", "phone": PHONE})
            identifier = self.identity(case, data)
        case = f"verify-{actor}"
        self.call(case, "POST", AUTH + "/verify-email", 204, no_store=True,
                  body={"email": email, "code": self.otp(email)})
        if self.cases[case]["status"] != 204:
            raise CheckError(f"{case}: verification failed")
        return self.login(actor, email, password, role, identifier)

    def login(self, actor, email, password, role, identifier=None):
        case = f"login-{actor}"
        data = self.data(case, "POST", AUTH + "/login", 200, no_store=True,
                         body={"email": email, "password": password})
        token = data.get("token") if isinstance(data, dict) else None
        if not isinstance(token, str) or not token:
            raise CheckError(f"{case}: login token missing")
        self.tokens[actor] = token
        case = f"identity-{actor}"
        data = self.data(case, "GET", AUTH + "/me", 200, actor=actor, no_store=True)
        account = self.identity(case, data)
        valid = (identifier is None or account == identifier) and self.matches(
            data, email=email, role=role, emailVerified=True)
        self.expect(case, valid)
        if not valid:
            raise CheckError(f"{case}: identity or role not established")
        self.roles[actor] = role
        self.cases[case]["lastWitnessedRole"] = role
        return account

    @staticmethod
    def matches(data, **expected):
        return isinstance(data, dict) and all(data.get(key) == value for key, value in expected.items())

    @classmethod
    def contains(cls, data, identifier):
        items = data.get("content") if isinstance(data, dict) else data
        return isinstance(items, list) and any(cls.matches(item, id=identifier) for item in items)


def catalog(api):
    def create(case, resource, payload, expected=201):
        return api.identity(case, api.data(case, "POST", f"{ADMIN}/{resource}", expected, actor="admin", body=payload))

    location = {"name": "Fixture Terminal", "province": "Fixture Province", "address": "Fixture Street"}
    origin = create("location-create", "locations", location)
    destination = create("location-create-destination", "locations", {**location, "name": "Other Terminal"})
    operator = {"name": "Fixture Operator", "address": "Fixture Depot",
                "email": "operator@security.example.com", "phone": PHONE}
    operator_id = create("operator-create", "operators", operator)
    route = {"originId": origin, "destinationId": destination, "estimatedDurationMinutes": 90}
    route_id = create("route-create", "routes", route)
    vehicle = {"operatorId": operator_id, "licensePlate": "29B12345", "vehicleType": "Coach", "seatCapacity": 3}
    vehicle_id = create("vehicle-create", "vehicles", vehicle)
    departure = datetime.now(ZoneInfo("Asia/Ho_Chi_Minh")).replace(tzinfo=None, microsecond=0) + timedelta(days=2)
    trip = {"routeId": route_id, "vehicleId": vehicle_id, "departureTime": departure.isoformat(),
            "arrivalTime": (departure + timedelta(hours=2)).isoformat(), "price": 125}
    trip_id = create("trip-create", "trips", trip)
    for resource, identifier, update in (
        ("locations", origin, {**location, "address": "Updated Street"}),
        ("operators", operator_id, {**operator, "status": "ACTIVE"}),
        ("routes", route_id, {**route, "status": "ACTIVE"}),
        ("vehicles", vehicle_id, {**vehicle, "status": "ACTIVE"}),
        ("trips", trip_id, trip),
    ):
        case = f"admin-update-{resource}"
        data = api.data(case, "PUT", f"{ADMIN}/{resource}/{identifier}", 200, actor="admin", body=update)
        api.expect(case, api.matches(data, id=identifier))
        case = f"admin-list-{resource}"
        data = api.data(case, "GET", f"{ADMIN}/{resource}", 200, actor="admin")
        api.expect(case, api.contains(data, identifier))
    for resource, identifier in (("locations", origin), ("trips", trip_id)):
        case = f"public-list-{resource}"
        data = api.data(case, "GET", f"/api/{resource}", 200)
        api.expect(case, api.contains(data, identifier))
    return trip_id


def exercise(api):
    password = f"Fixture-{secrets.token_hex(12)}!"
    api.call("anonymous-profile", "GET", "/api/users/me", 401)
    api.call("anonymous-admin", "GET", ADMIN + "/locations", 401)
    api.call("resend-accepted", "POST", AUTH + "/resend-verification", 202, no_store=True,
             body={"email": "absent@security.example.com"})
    for case, origin, expected in (("cors-allowed", FRONTEND, 200), ("cors-denied", "https://other.example.test", 403)):
        _, fields = api.call(case, "OPTIONS", "/api/users/me", expected,
                             extra=(("Origin", origin), ("Access-Control-Request-Method", "GET"),
                                    ("Access-Control-Request-Headers", "authorization")))
        allow = fields.get("access-control-allow-origin", [])
        api.expect(case, allow == ([origin] if expected == 200 else [])
                   and "access-control-allow-credentials" not in fields and
                   (expected != 200 or ("authorization" in directives(fields.get("access-control-allow-headers", []))
                                        and "origin" in directives(fields.get("vary", [])))))
    owner = api.user("owner", password)
    other = api.user("other", password)
    admin = api.user("admin", password)
    api.user("root", os.environ["BOOTSTRAP_SUPER_ADMIN_PASSWORD"], "SUPER_ADMIN")
    role_path = f"{ADMIN}/users/{admin}/role"
    api.call("user-admin-denied", "GET", ADMIN + "/locations", 403, actor="owner")
    data = api.data("root-grants-admin", "PUT", role_path, 200, actor="root", no_store=True, body={"role": "ADMIN"})
    api.expect("root-grants-admin", api.matches(data, id=admin, role="ADMIN"))
    api.login("admin-promoted", "admin@security.example.com", password, "ADMIN", admin)
    api.tokens["admin"] = api.tokens.pop("admin-promoted")
    api.roles["admin"] = api.roles.pop("admin-promoted")
    api.call("admin-role-change-denied", "PUT", f"{ADMIN}/users/{other}/role", 403,
             actor="admin", body={"role": "ADMIN"})

    for actor, identifier in (("owner", owner), ("other", other)):
        case = f"profile-{actor}"
        data = api.data(case, "GET", "/api/users/me", 200, actor=actor, no_store=True)
        api.expect(case, api.matches(data, id=identifier, email=f"{actor}@security.example.com"))
    data = api.data("profile-update", "PUT", "/api/users/me", 200, actor="owner", no_store=True,
                    body={"fullName": "Fixture Updated", "phone": PHONE})
    api.expect("profile-update", api.matches(data, id=owner, fullName="Fixture Updated"))

    trip = catalog(api)
    trip_path = f"/api/trips/{trip}"
    api.expect("trip-detail", api.matches(api.data("trip-detail", "GET", trip_path, 200), id=trip))
    api.call("trip-not-found", "GET", "/api/trips/999999", 404)
    data = api.data("booking-create", "POST", "/api/bookings", 201, actor="owner", no_store=True,
                    body={"tripId": trip, "passengerName": "Fixture Passenger", "passengerPhone": PHONE, "quantity": 1})
    booking = api.identity("booking-create", data)
    booking_path = f"/api/bookings/{booking}"
    api.call("booking-anonymous", "GET", booking_path, 401)
    api.call("booking-other-denied", "GET", booking_path, 403, actor="other")
    api.call("cancel-other-denied", "DELETE", booking_path, 403, actor="other")
    for actor in ("owner", "admin"):
        case = f"booking-read-{actor}"
        data = api.data(case, "GET", booking_path, 200, actor=actor, no_store=True)
        api.expect(case, api.matches(data, id=booking, status="CONFIRMED", tripId=trip))
    for actor, expected in (("owner", True), ("other", False)):
        case = f"history-{actor}"
        data = api.data(case, "GET", "/api/users/me/bookings", 200, actor=actor, no_store=True)
        api.expect(case, isinstance(data, dict) and isinstance(data.get("content"), list)
                   and api.contains(data, booking) == expected)
    data = api.data("admin-bookings", "GET", ADMIN + "/bookings", 200, actor="admin", no_store=True)
    api.expect("admin-bookings", api.contains(data, booking))
    data = api.data("cancel-owner", "DELETE", booking_path, 200, actor="owner", no_store=True)
    api.expect("cancel-owner", api.matches(data, id=booking, status="CANCELLED"))
    data = api.data("seats-restored", "GET", trip_path, 200)
    api.expect("seats-restored", api.matches(data, availableSeats=3))
    api.call("trip-cancel", "DELETE", f"{ADMIN}/trips/{trip}", 200, actor="admin")
    data = api.data("root-demotes-admin", "PUT", role_path, 200, actor="root", no_store=True, body={"role": "USER"})
    api.expect("root-demotes-admin", api.matches(data, id=admin, role="USER"))
    api.call("old-admin-token-denied", "GET", ADMIN + "/trips", 403, actor="admin")
    data = api.data("old-admin-token-identity", "GET", AUTH + "/me", 200, actor="admin", no_store=True)
    api.expect("old-admin-token-identity", api.matches(data, id=admin, role="USER"))
