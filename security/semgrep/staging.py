"""Collect defensive gateway and persisted-state observations from a disposable stack."""

import base64
import json
from pathlib import Path
import runpy
import secrets
import subprocess
import tempfile

SUITE = Path("security/semgrep")
STAGING_PROPERTIES = {"P01", "P02", "P04", "P05", "P08"}
BOOKING_STATUS_SQL = "SELECT status FROM bookings WHERE id = :'booking';"


def openssl(*args, data=None):
    return subprocess.run(["openssl", *args], input=data, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, check=True, timeout=20).stdout


def prepare_credentials(path):
    key = openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048")
    private = openssl("pkcs8", "-topk8", "-nocrypt", "-outform", "DER", data=key)
    public = openssl("pkey", "-pubout", "-outform", "DER", data=key)
    path.write_text(
        f"JWT_PRIVATE_KEY={base64.b64encode(private).decode()}\n"
        f"JWT_PUBLIC_KEY={base64.b64encode(public).decode()}\n"
        f"DB_PASSWORD={secrets.token_hex(24)}\n"
        f"EMAIL_OTP_SECRET={base64.b64encode(secrets.token_bytes(32)).decode()}\n"
        f"REDIS_EDGE_PASSWORD={secrets.token_hex(24)}\n"
        "JWT_ISSUER=busbooking\nCORS_ALLOWED_ORIGINS=\nGATEWAY_RATE_LIMIT_ENABLED=true\n"
    )
    path.chmod(0o600)


def query(compose, sql, **variables):
    args = [value for name, datum in variables.items() for value in ("-v", f"{name}={datum}")]
    result = subprocess.run(
        [*compose, "exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
         "-U", "busbooking_user", "-d", "busbooking_dev_fresh", *args],
        input=sql, text=True, capture_output=True, check=True, timeout=25,
    )
    return result.stdout.strip()


def check(evidence, property_id, observations):
    evidence["staging_checks"][property_id] = {
        "passed": all(observations.values()),
        "observations": observations,
    }


def verify_candidate(compose, evidence):
    helper = runpy.run_path("scripts/gateway-authorization-smoke.py")
    suffix = secrets.token_hex(5)
    email = f"owner-{suffix}@example.com"
    password = f"Gt1-{secrets.token_hex(16)}"

    def request(label, method, endpoint, status, **kwargs):
        evidence["staging_step"] = label
        return helper["call_gateway"](compose, label, method, endpoint, status, **kwargs)

    request("register synthetic passenger", "POST", "/api/auth/register", 201, body={
        "fullName": "Gateway fixture", "email": email, "password": password, "phone": "0912345678",
    })
    evidence["staging_step"] = "seed isolated PostgreSQL"
    trip = helper["seed"](compose, suffix, email)
    tokens = {}
    profiles = {}
    for actor in ("owner", "other", "admin", "root"):
        token = request(f"{actor} login", "POST", "/api/auth/login", 200,
                        body={"email": f"{actor}-{suffix}@example.com", "password": password})["token"]
        tokens[actor] = token
        profiles[actor] = request(f"{actor} identity", "GET", "/api/users/me", 200, token=token)

    def write(method, endpoint, status, *, label, actor=None, **kwargs):
        token = tokens[actor] if actor else None
        return request(label, method, endpoint, status, token=token, **kwargs)

    booking = {"tripId": trip, "passengerName": "Gateway fixture", "passengerPhone": "0912345678", "quantity": 1}

    def seats():
        return int(query(compose, "SELECT available_seats FROM trips WHERE id = :'trip';", trip=trip))

    def booking_count():
        return int(query(compose, "SELECT count(*) FROM bookings WHERE trip_id = :'trip';", trip=trip))

    initial = (booking_count(), seats())
    write("POST", "/api/bookings", 401, label="anonymous booking", body=booking, error="UNAUTHORIZED")
    after_anonymous = (booking_count(), seats())
    check(evidence, "P02", {
        "synthetic_token_identity_at_gateway": all(
            profiles[actor]["email"] == f"{actor}-{suffix}@example.com" for actor in profiles
        ),
        "anonymous_rejection_left_booking_and_seats_unchanged": initial == after_anonymous == (0, 10),
    })

    created = write("POST", "/api/bookings", 201, label="owner creates booking",
                    actor="owner", body=booking, key=suffix)
    booking_id = created["id"]
    after_creation = (booking_count(), seats())
    replay = write("POST", "/api/bookings", 201, label="owner repeats booking",
                   actor="owner", body=booking, key=suffix)
    after_replay = (booking_count(), seats())
    check(evidence, "P08", {
        "one_row_and_one_reservation_created": after_creation == (1, 9),
        "same_intent_reused_booking": replay["id"] == booking_id,
        "retry_left_inventory_unchanged": after_creation == after_replay,
    })

    def booking_state():
        return query(compose, BOOKING_STATUS_SQL, booking=booking_id), seats()

    endpoint = f"/api/bookings/{booking_id}"
    confirmed = booking_state()
    write("DELETE", endpoint, 403, label="other passenger denied cancellation", actor="other", error="FORBIDDEN")
    after_denial = booking_state()
    write("DELETE", endpoint, 200, label="owner cancels booking", actor="owner")
    after_cancellation = booking_state()
    check(evidence, "P01", {
        "denial_left_booking_and_seats_unchanged": confirmed == after_denial == ("CONFIRMED", 9),
        "owner_cancelled_and_restored_seat": after_cancellation == ("CANCELLED", 10),
    })

    owner = profiles["owner"]["id"]
    profile_sql = """
        SELECT json_build_object('name', full_name, 'phone', phone, 'email', email,
                                 'role', role_id, 'verified', email_verified, 'status', status)
        FROM users WHERE id = :'owner';
    """

    def profile_state():
        return json.loads(query(compose, profile_sql, owner=owner))

    before = profile_state()
    changes = {"fullName": "Updated fixture", "phone": "0912345679"}
    write("PUT", "/api/users/me", 401, label="anonymous profile edit denied", body=changes, error="UNAUTHORIZED")
    after_denial = profile_state()
    updated = write("PUT", "/api/users/me", 200, label="owner edits profile", actor="owner", body=changes)
    after_edit = profile_state()
    check(evidence, "P04", {
        "denied_profile_unchanged": before == after_denial,
        "approved_columns_updated": (after_edit["name"], after_edit["phone"]) == ("Updated fixture", "0912345679"),
        "protected_columns_unchanged": all(before[key] == after_edit[key] for key in ("email", "role", "verified", "status")),
        "response_has_only_documented_fields": set(updated) == {"id", "fullName", "email", "phone", "role", "emailVerified"},
    })

    target = profiles["other"]["id"]
    endpoint = f"/api/admin/users/{target}/role"

    def role():
        return query(compose, "SELECT r.name FROM users u JOIN roles r ON r.id = u.role_id WHERE u.id = :'target';",
                     target=target)

    before = role()
    write("PUT", endpoint, 403, label="admin denied role change", actor="admin", body={"role": "ADMIN"}, error="FORBIDDEN")
    after_denial = role()
    write("PUT", endpoint, 200, label="super admin approves role change", actor="root", body={"role": "ADMIN"})
    after_approval = role()
    admin_trip = f"/api/admin/trips/{trip}"
    status_sql = "SELECT status FROM trips WHERE id = :'trip';"
    before_admin = query(compose, status_sql, trip=trip)
    write("DELETE", admin_trip, 403, label="passenger denied admin cancellation", actor="owner", error="FORBIDDEN")
    denied_admin = query(compose, status_sql, trip=trip)
    write("DELETE", admin_trip, 200, label="admin cancels empty trip", actor="admin")
    allowed_admin = query(compose, status_sql, trip=trip)
    check(evidence, "P05", {
        "denial_preserved_role": before == after_denial == "USER",
        "super_admin_changed_persisted_role": after_approval == "ADMIN",
        "denial_preserved_trip_status": before_admin == denied_admin == "SCHEDULED",
        "admin_changed_persisted_trip_status": allowed_admin == "CANCELLED",
    })


def staging_results(evidence):
    evidence["staging_checks"] = {}
    evidence["staging_step"] = "prepare credentials"
    with tempfile.TemporaryDirectory(prefix="semgrep-staging-") as directory:
        credentials = Path(directory) / "compose.env"
        prepare_credentials(credentials)
        compose = ["docker", "compose", "-p", f"semgrep-{secrets.token_hex(6)}", "--env-file", str(credentials),
                   "-f", "compose.yaml", "-f", str(SUITE / "compose.staging.yaml")]
        try:
            evidence["staging_step"] = "start isolated gateway, backend, PostgreSQL, mail and Redis"
            started = subprocess.run([*compose, "up", "-d", "--build", "--wait", "--wait-timeout", "200"],
                                     capture_output=True, text=True, timeout=480)
            evidence["compose_start_exit_code"] = started.returncode
            if started.returncode:
                log = (started.stdout + started.stderr).lower()
                hints = {
                    "network allocation": ("overlap", "fully subnetted"),
                    "service readiness": ("unhealthy", "wait timeout", "deadline exceeded"),
                    "image setup": ("failed to solve", "failed to fetch", "no matching manifest"),
                    "docker unavailable": ("docker daemon", "docker api"),
                }
                evidence["compose_start_hints"] = [label for label, terms in hints.items()
                                                   if any(term in log for term in terms)]
                raise RuntimeError("Isolated stack could not become ready")
            try:
                verify_candidate(compose, evidence)
            except AssertionError as error:
                # The helper names the expected and observed HTTP status without retaining response bodies.
                evidence["staging_assertion_failure"] = str(error)
                return [f"Staging contract failed at {evidence['staging_step']}"]
        finally:
            stopped = subprocess.run([*compose, "down", "--volumes", "--remove-orphans", "--timeout", "10"],
                                     capture_output=True, timeout=45)
            evidence["compose_cleanup_exit_code"] = stopped.returncode
            if stopped.returncode:
                raise RuntimeError("Could not clean up disposable stack")
    if evidence["staging_checks"].keys() != STAGING_PROPERTIES:
        raise RuntimeError("Staging property evidence is incomplete")
    evidence["staging_step"] = "complete"
    return [key for key, check in evidence["staging_checks"].items() if not check["passed"]]
