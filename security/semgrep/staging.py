"""Collect defensive gateway and persisted-state observations from a disposable stack."""

import base64
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import runpy
import secrets
import subprocess
import tempfile
from time import sleep, time
from urllib.parse import urlencode

SUITE = Path("security/semgrep")
STAGING_PROPERTIES = {"P01", "P02", "P03", "P04", "P05", "P08", "P09", "P11"}
BOOKING_STATUS_SQL = "SELECT status FROM bookings WHERE id = :'booking';"
PUBLIC_USER_FIELDS = {"id", "fullName", "email", "phone", "role", "emailVerified"}
ERROR_FIELDS = {"timestamp", "status", "error", "message", "path", "details"}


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
    return key


def fixture_token(key, subject, *, issuer, issued, expires):
    """Sign a negative test credential using only the disposable deployment key."""
    def segment(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")

    header = segment(b'{"alg":"RS256","typ":"JWT"}')
    claims = segment(json.dumps({
        "iss": issuer, "sub": str(subject), "iat": issued, "exp": expires,
    }, separators=(",", ":")).encode())
    signing_input = b".".join((header, claims))
    with tempfile.TemporaryFile() as key_file:
        key_file.write(key)
        key_file.seek(0)
        result = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", f"/dev/fd/{key_file.fileno()}"],
            input=signing_input, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            pass_fds=(key_file.fileno(),), check=True, timeout=20,
        )
    return b".".join((signing_input, segment(result.stdout))).decode()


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


def compose_output(compose, *args, timeout=25):
    return subprocess.run([*compose, *args], text=True, capture_output=True,
                          check=True, timeout=timeout).stdout


def mailbox(compose, endpoint):
    return json.loads(compose_output(compose, "exec", "-T", "mailpit", "wget", "-qO-",
                                     f"http://127.0.0.1:8025/api/v1/{endpoint}"))


def verify_registered_email(compose, request, email):
    def state():
        return json.loads(query(compose, """
            SELECT json_build_object('verified', u.email_verified, 'attempts', e.failed_attempts,
                                     'pending', e.user_id IS NOT NULL, 'sent_at', e.sent_at)
            FROM users u LEFT JOIN email_verifications e ON e.user_id = u.id WHERE u.email = :'email';
        """, email=email))

    search = "search?" + urlencode({"query": f"to:{email}"})
    for _ in range(12):
        messages = mailbox(compose, search).get("messages") or []
        if messages:
            break
        sleep(1)
    else:
        raise RuntimeError("Fixture verification mail was not received")
    message_id = messages[0].get("ID", "")
    if not re.fullmatch(r"[A-Za-z0-9_-]+", message_id):
        raise RuntimeError("Fixture verification mail has no usable identifier")
    code = re.search(r": ([0-9]{6})\b", mailbox(compose, f"message/{message_id}").get("Text", ""))
    if not code:
        raise RuntimeError("Fixture verification mail has no usable code")

    pending = state()
    request("immediate resend obeys cooldown", "POST", "/api/auth/resend-verification", 429,
            body={"email": email}, error="RATE_LIMITED")
    unchanged = state() == pending
    messages_after_resend = mailbox(compose, search).get("messages") or []
    request("verify fixture mailbox code", "POST", "/api/auth/verify-email", 204,
            body={"email": email, "code": code.group(1)})
    verified = state()
    return {
        "registration_created_pending_challenge": pending["pending"] and not pending["verified"]
        and pending["attempts"] == 0,
        "cooldown_preserved_challenge_and_mail_count": unchanged and len(messages_after_resend) == len(messages) == 1,
        "mailbox_verification_changed_persisted_account": verified["verified"] and not verified["pending"],
    }


def verify_redis_recovery(compose, request, passenger_token, admin_token, login_body):
    route = "/api/admin/trips"
    compose_output(compose, "stop", "--timeout", "5", "redis-edge")
    running = set(compose_output(compose, "ps", "--services", "--status", "running").splitlines())
    if "redis-edge" in running or not {"gateway", "backend"} <= running:
        raise RuntimeError("Redis outage fixture did not preserve the gateway and backend")
    request("passenger stays denied during Redis outage", "GET", route, 403,
            token=passenger_token, error="FORBIDDEN")
    request("admin read stays available during Redis outage", "GET", route, 200, token=admin_token)
    logs = compose_output(compose, "logs", "--no-color", "gateway")
    if "Rate limiter unavailable, request allowed without limit (fail-open): route=admin" not in logs:
        return {"gateway_reported_redis_degradation": False}
    # Four fixture logins started the backend's fresh, default ten-request login window.
    for attempt in range(6):
        request(f"normal login within degraded-mode budget {attempt + 1}", "POST", "/api/auth/login", 200,
                body=login_body)
    request("backend quota blocks excess login while Redis is down", "POST", "/api/auth/login", 429,
            body=login_body, error="RATE_LIMITED")
    compose_output(compose, "up", "-d", "--no-deps", "--wait", "--wait-timeout", "25", "redis-edge", timeout=35)
    for _ in range(8):
        request("admin read after Redis restart", "GET", route, 200, token=admin_token)
        logs = compose_output(compose, "logs", "--no-color", "gateway")
        if "Rate limiter Redis recovered: failOpenDecisions=" in logs:
            break
        sleep(1)
    return {
        "gateway_reported_redis_degradation": True,
        "passenger_denied_and_admin_read_available_during_outage": True,
        "backend_login_budget_enforced_during_outage": True,
        "gateway_observed_redis_recovery": "Rate limiter Redis recovered: failOpenDecisions=" in logs,
    }


def verify_candidate(compose, evidence, signing_key):
    helper = runpy.run_path("scripts/smoke/gateway-authorization-smoke.py")
    suffix = secrets.token_hex(5)
    email = f"owner-{suffix}@example.com"
    password = f"Gt1-{secrets.token_hex(16)}"

    def request(label, method, endpoint, status, **kwargs):
        evidence["staging_step"] = label
        try:
            return helper["call_gateway"](compose, label, method, endpoint, status, **kwargs)
        except json.JSONDecodeError as error:
            # The shared helper has already checked status before decoding the body.
            if status == 204 and not error.doc.strip():
                return None
            raise

    registration_body = {"fullName": "Gateway fixture", "email": email, "password": password, "phone": "0912345678"}
    rejected = request("registration rejects server-owned role input", "POST", "/api/auth/register", 400,
                       body={**registration_body, "role": "USER"}, error="INVALID_REQUEST")
    unset_before_registration = query(compose, "SELECT count(*) FROM users WHERE email = :'email';", email=email) == "0"
    registered = request("register synthetic passenger", "POST", "/api/auth/register", 201, body=registration_body)
    evidence["staging_step"] = "verify synthetic mailbox and account state"
    check(evidence, "P03", verify_registered_email(compose, request, email))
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
    for actor in ("admin", "root"):
        write("POST", "/api/bookings", 403, label=f"{actor} denied passenger-only booking",
              actor=actor, body=booking, key=suffix, error="FORBIDDEN")
    after_wrong_role = (booking_count(), seats())
    denied_keys = query(compose, "SELECT count(*) FROM booking_idempotency WHERE idem_key = :'key';", key=suffix)
    now = int(time())
    for label, issuer, issued, expires in (
        ("expired fixture", "busbooking", now - 180, now - 60),
        ("wrong-issuer fixture", "fixture-untrusted-issuer", now - 60, now + 180),
    ):
        token = fixture_token(signing_key, profiles["owner"]["id"], issuer=issuer, issued=issued, expires=expires)
        request(f"gateway rejects {label} on write", "POST", "/api/bookings", 401,
                token=token, body=booking, error="UNAUTHORIZED")
    after_invalid_credentials = (booking_count(), seats())
    authentication_observations = {
        "synthetic_token_identity_at_gateway": all(
            profiles[actor]["email"] == f"{actor}-{suffix}@example.com" for actor in profiles
        ),
        "anonymous_rejection_left_booking_and_seats_unchanged": initial == after_anonymous == (0, 10),
        "expired_and_wrong_issuer_credentials_preserved_booking_state": after_invalid_credentials == initial,
    }

    created = write("POST", "/api/bookings", 201, label="owner creates booking",
                    actor="owner", body=booking, key=suffix)
    booking_id = created["id"]
    after_creation = (booking_count(), seats())
    replay = write("POST", "/api/bookings", 201, label="owner repeats booking",
                   actor="owner", body=booking, key=suffix)
    after_replay = (booking_count(), seats())

    def idempotency_record(actor):
        return query(compose, """
            SELECT row_to_json(entry) FROM (
                SELECT request_hash, booking_id FROM booking_idempotency
                WHERE user_id = :'user_id' AND idem_key = :'key'
            ) AS entry;
        """, user_id=profiles[actor]["id"], key=suffix)

    before_conflict = idempotency_record("owner")
    write("POST", "/api/bookings", 422, label="same key rejects different reservation intent",
          actor="owner", body={**booking, "quantity": 2}, key=suffix, error="IDEMPOTENCY_KEY_REUSED")
    after_conflict = (booking_count(), seats())
    inventory_observations = {
        "one_row_and_one_reservation_created": after_creation == (1, 9),
        "wrong_role_left_booking_seats_and_idempotency_unchanged": after_wrong_role == initial and denied_keys == "0",
        "same_intent_reused_booking": replay["id"] == booking_id,
        "retry_left_inventory_unchanged": after_creation == after_replay,
        "conflicting_intent_preserved_inventory_and_idempotency_record": (
            after_replay == after_conflict and bool(before_conflict)
            and before_conflict == idempotency_record("owner")
            and json.loads(before_conflict)["booking_id"] == booking_id
            and query(compose, BOOKING_STATUS_SQL, booking=booking_id) == "CONFIRMED"
        ),
    }

    def booking_state():
        return query(compose, BOOKING_STATUS_SQL, booking=booking_id), seats()

    endpoint = f"/api/bookings/{booking_id}"
    owner_view = write("GET", endpoint, 200, label="owner reads booking", actor="owner")
    admin_view = write("GET", endpoint, 200, label="admin reads booking", actor="admin")
    write("GET", endpoint, 403, label="second passenger denied booking read", actor="other", error="FORBIDDEN")
    histories = {
        actor: write("GET", "/api/users/me/bookings", 200, label=f"{actor} reads own history", actor=actor)["content"]
        for actor in ("owner", "other")
    }
    confirmed = booking_state()
    write("DELETE", endpoint, 403, label="other passenger denied cancellation", actor="other", error="FORBIDDEN")
    after_denial = booking_state()
    write("DELETE", endpoint, 200, label="owner cancels booking", actor="owner")
    after_cancellation = booking_state()
    check(evidence, "P01", {
        "owner_and_admin_responses_show_the_right_booking": owner_view["id"] == admin_view["id"] == booking_id,
        "histories_are_scoped_to_the_passenger": [row["id"] for row in histories["owner"]] == [booking_id]
        and not histories["other"],
        "denial_left_booking_and_seats_unchanged": confirmed == after_denial == ("CONFIRMED", 9),
        "owner_cancelled_and_restored_seat": after_cancellation == ("CANCELLED", 10),
    })

    evidence["staging_step"] = "repeat two concurrent requests for the same reservation"
    race_key = f"{suffix}-race"

    def reserve_same_intent():
        return helper["call_gateway"](compose, "ordinary concurrent booking", "POST", "/api/bookings", 201,
                                      token=tokens["owner"], body=booking, key=race_key)["id"]

    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(reserve_same_intent)
        second = executor.submit(reserve_same_intent)
        racing_ids = [first.result(), second.result()]
    inventory_observations["concurrent_replay_reserved_only_one_seat"] = (
        racing_ids[0] == racing_ids[1] and racing_ids[0] != booking_id and (booking_count(), seats()) == (2, 9)
    )
    write("DELETE", f"/api/bookings/{racing_ids[0]}", 200, label="admin cancels concurrent fixture", actor="admin")
    inventory_observations["admin_cancellation_restored_capacity"] = (
        seats() == 10 and query(compose, BOOKING_STATUS_SQL, booking=racing_ids[0]) == "CANCELLED"
    )
    separate = write("POST", "/api/bookings", 201, label="second passenger uses own key scope",
                     actor="other", body=booking, key=suffix)
    separate_id = separate["id"]
    separate_record = json.loads(idempotency_record("other"))
    inventory_observations["same_key_in_another_account_created_independent_booking"] = (
        separate_id != booking_id and separate_record["booking_id"] == separate_id
        and idempotency_record("owner") == before_conflict and (booking_count(), seats()) == (3, 9)
    )
    write("DELETE", f"/api/bookings/{separate_id}", 200, label="second passenger cancels own fixture", actor="other")
    check(evidence, "P08", inventory_observations)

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
    write("PUT", "/api/users/me", 400, label="authenticated edit rejects server-owned role",
          actor="owner", body={**changes, "role": "USER"}, error="INVALID_REQUEST")
    after_validation = profile_state()
    updated = write("PUT", "/api/users/me", 200, label="owner edits profile", actor="owner", body=changes)
    after_edit = profile_state()
    field_observations = {
        "denied_profile_unchanged": before == after_denial == after_validation,
        "approved_columns_updated": (after_edit["name"], after_edit["phone"]) == ("Updated fixture", "0912345679"),
        "protected_columns_unchanged": all(before[key] == after_edit[key] for key in ("email", "role", "verified", "status")),
        "response_has_only_documented_fields": set(updated) == PUBLIC_USER_FIELDS,
        "registration_role_rejected_without_account": unset_before_registration,
        "registration_response_and_error_use_public_shape": set(registered) == PUBLIC_USER_FIELDS
        and set(rejected) <= ERROR_FIELDS,
    }

    target = profiles["other"]["id"]
    endpoint = f"/api/admin/users/{target}/role"

    def role():
        return query(compose, "SELECT r.name FROM users u JOIN roles r ON r.id = u.role_id WHERE u.id = :'target';",
                     target=target)

    admin_list = f"/api/admin/bookings?tripId={trip}"
    write("GET", admin_list, 403, label="original passenger token denied administrative list",
          actor="other", error="FORBIDDEN")
    target_sql = """
        SELECT row_to_json(target) FROM (
            SELECT email, phone, full_name, status, email_verified, role_id
            FROM users WHERE id = :'target'
        ) AS target;
    """

    def target_state():
        return json.loads(query(compose, target_sql, target=target))

    before = role()
    target_before = target_state()
    role_error = write("PUT", endpoint, 400, label="role request rejects unrelated field", actor="root",
                       body={"role": "ADMIN", "status": "ACTIVE"}, error="INVALID_REQUEST")
    target_after_bad_field = target_state()
    write("PUT", endpoint, 403, label="admin denied role change", actor="admin", body={"role": "ADMIN"}, error="FORBIDDEN")
    after_denial = role()
    target_after_denial = target_state()
    role_response = write("PUT", endpoint, 200, label="super admin approves role change", actor="root", body={"role": "ADMIN"})
    after_approval = role()
    target_after_approval = target_state()
    field_observations.update({
        "invalid_role_request_preserved_target_and_error_shape": target_before == target_after_bad_field
        and set(role_error) <= ERROR_FIELDS,
        "role_response_uses_public_shape": set(role_response) == PUBLIC_USER_FIELDS,
        "role_change_did_not_modify_unrelated_target_columns": all(
            target_before[key] == target_after_approval[key] for key in target_before if key != "role_id"
        ) and target_after_denial == target_before,
    })
    check(evidence, "P04", field_observations)
    write("GET", admin_list, 200, label="same token authorizes newly promoted holder", actor="other")
    write("PUT", endpoint, 200, label="super admin restores passenger role", actor="root", body={"role": "USER"})
    after_restoration = role()
    write("GET", admin_list, 403, label="same token denied after restoring passenger role",
          actor="other", error="FORBIDDEN")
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
        "same_token_enforced_current_role_after_promotion_and_demotion": after_restoration == "USER",
        "denial_preserved_trip_status": before_admin == denied_admin == "SCHEDULED",
        "admin_changed_persisted_trip_status": allowed_admin == "CANCELLED",
    })

    evidence["staging_step"] = "controlled Redis degradation and recovery"
    check(evidence, "P11", verify_redis_recovery(
        compose, request, tokens["owner"], tokens["admin"], {"email": email, "password": password},
    ))
    fixture_status = query(compose, "UPDATE users SET status = 'INACTIVE' WHERE id = :'id' RETURNING status;",
                           id=target)
    write("GET", "/api/users/me", 401, label="original token cannot authenticate disabled holder",
          actor="other", error="UNAUTHORIZED")
    authentication_observations["same_token_rejected_after_account_disabled"] = fixture_status == "INACTIVE"
    check(evidence, "P02", authentication_observations)


def check_profiles(compose_base, evidence):
    def services(*files):
        flags = [value for file in files for value in ("-f", file)]
        return json.loads(compose_output(compose_base, *flags, "config", "--format", "json"))["services"]

    normal = services("compose.yaml")
    secure = services("compose.yaml", "compose.tls.yaml")
    normal_gateway = normal["gateway"]
    tls_gateway = secure["gateway"]

    def listeners(service):
        return {(int(port["published"]), int(port["target"])) for port in service.get("ports", ())}

    trusted_peer = str(secure["backend"]["environment"]["TRUSTED_PROXY_REGEX"])
    gateway_address = str(tls_gateway["networks"]["app"]["ipv4_address"])
    check(evidence, "P09", {
        "backend_trusts_the_declared_gateway_peer": (
            secure["backend"]["environment"]["FORWARD_HEADERS_STRATEGY"] == "native"
            and re.fullmatch(trusted_peer, gateway_address) is not None
            and re.fullmatch(trusted_peer, "192.0.2.1") is None
        ),
        "normal_profile_publishes_only_http": listeners(normal_gateway) == {(8080, 8080)},
        "tls_overlay_publishes_only_tls": listeners(tls_gateway) == {(8443, 8443)},
        "tls_profile_uses_read_only_bundle": tls_gateway["environment"]["SPRING_PROFILES_ACTIVE"] == "tls"
        and any(volume["target"] == "/etc/gateway/tls/gateway.p12" and volume["read_only"]
                for volume in tls_gateway["volumes"]),
        "backend_and_dependencies_have_no_published_listeners": all(
            not service.get("ports") for name, service in secure.items() if name != "gateway"
        ),
        "tls_overlay_preserves_credential_separation_and_bootstrap_default": (
            "JWT_PUBLIC_KEY" in tls_gateway["environment"] and "JWT_PRIVATE_KEY" not in tls_gateway["environment"]
            and "JWT_PRIVATE_KEY" in secure["backend"]["environment"]
            and "GATEWAY_TLS_KEYSTORE_PASSWORD" not in secure["backend"]["environment"]
            and secure["backend"]["environment"]["BOOTSTRAP_SUPER_ADMIN_ENABLED"] == "false"
        ),
    })


def staging_results(evidence):
    evidence["staging_checks"] = {}
    evidence["staging_step"] = "prepare credentials"
    with tempfile.TemporaryDirectory(prefix="semgrep-staging-") as directory:
        credentials = Path(directory) / "compose.env"
        signing_key = prepare_credentials(credentials)
        with credentials.open("a") as env_file:
            env_file.write(f"GATEWAY_TLS_KEYSTORE_PASSWORD={secrets.token_hex(16)}\n")
        compose_base = ["docker", "compose", "-p", f"semgrep-{secrets.token_hex(6)}", "--env-file", str(credentials)]
        evidence["staging_step"] = "resolve HTTP and TLS deployment profiles"
        check_profiles(compose_base, evidence)
        compose = [*compose_base, "-f", "compose.yaml", "-f", str(SUITE / "compose.staging.yaml")]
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
                verify_candidate(compose, evidence, signing_key)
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
