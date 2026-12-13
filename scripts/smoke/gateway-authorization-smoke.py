"""Exercise booking and role contracts through a disposable Compose gateway."""

from functools import partial
import json
import secrets
import subprocess
import sys


def call_gateway(compose, label, method, path, expected, *, token=None, body=None, key=None, error=None):
    # Use the gateway listener in the container, so login checks from the host start
    # with an independent client quota. Pass headers and JSON through stdin.
    config = []
    if token:
        config.append(f'header = "Authorization: Bearer {token}"')
    if key:
        config.append(f'header = "Idempotency-Key: {key}"')
    if body is not None:
        config.append('header = "Content-Type: application/json"')
        config.append(f"data = {json.dumps(json.dumps(body))}")
    response = subprocess.run(
        [*compose, "exec", "-T", "gateway", "curl", "-sS", "--haproxy-protocol", "--max-time", "10",
         "--config", "-", "--request", method, "--write-out", "\n%{http_code}", f"http://127.0.0.1:8080{path}"],
        input="\n".join(config), text=True, stdout=subprocess.PIPE, check=True, timeout=30,
    )
    payload, _, status = response.stdout.rpartition("\n")
    if status != str(expected):
        raise AssertionError(f"{label}: expected HTTP {expected}, got {status}")
    result = json.loads(payload)
    if error is not None and result.get("error") != error:
        raise AssertionError(f"{label}: expected API error {error}")
    print(f"PASS {label} -> {expected}", flush=True)
    return result


def seed(compose, suffix, owner_email):
    # Interpolated values are generated hex and a fixed email template. psql runs only
    # against the throwaway PostgreSQL service. The API handles all booking and role operations.
    sql = rf"""
        BEGIN;
        UPDATE users SET email_verified = true WHERE email = '{owner_email}';
        INSERT INTO users (full_name, email, password, phone, role_id, email_verified)
        SELECT 'Gateway fixture', fixture.name || '-{suffix}@example.com', owner.password, '0912345678',
               roles.id, true
        FROM (VALUES ('other', 'USER'), ('admin', 'ADMIN'), ('root', 'SUPER_ADMIN')) AS fixture(name, role)
        JOIN roles ON roles.name = fixture.role
        CROSS JOIN users AS owner
        WHERE owner.email = '{owner_email}';

        INSERT INTO locations (name, province, address)
        VALUES ('Gateway origin {suffix}', 'Fixture', 'Fixture') RETURNING id AS origin
        \gset
        INSERT INTO locations (name, province, address)
        VALUES ('Gateway destination {suffix}', 'Fixture', 'Fixture') RETURNING id AS destination
        \gset
        INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
        VALUES (:origin, :destination, 120, 'ACTIVE') RETURNING id AS route
        \gset
        INSERT INTO bus_operators (name, address, phone, email, status)
        VALUES ('Gateway operator {suffix}', 'Fixture', '0912345678', 'operator-{suffix}@example.com', 'ACTIVE')
        RETURNING id AS operator
        \gset
        INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
        VALUES (:operator, 'GT-{suffix.upper()}', 'SLEEPER', 10, 'ACTIVE') RETURNING id AS vehicle
        \gset
        WITH departure AS (SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh') + interval '1 day' AS at)
        INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
        SELECT :route, :vehicle, at, at + interval '2 hours', 150000, 10, 'SCHEDULED' FROM departure
        RETURNING id;
        COMMIT;
    """
    result = subprocess.run(
        [*compose, "exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
         "-U", "busbooking_user", "-d", "busbooking_dev_fresh"],
        input=sql, text=True, stdout=subprocess.PIPE, check=True, timeout=30,
    )
    return int(result.stdout)


def check_authorization(compose):
    request = partial(call_gateway, compose)
    suffix = secrets.token_hex(5)
    password = f"Gt1-{secrets.token_hex(16)}"
    owner_email = f"owner-{suffix}@example.com"
    request("register owner", "POST", "/api/auth/register", 201, body={
        "fullName": "Gateway fixture", "email": owner_email, "password": password, "phone": "0912345678",
    })
    trip = seed(compose, suffix, owner_email)
    tokens = {}
    for actor in ("owner", "other", "admin", "root"):
        login = request(f"{actor} login", "POST", "/api/auth/login", 200, body={
            "email": f"{actor}-{suffix}@example.com", "password": password,
        })
        tokens[actor] = login["token"]

    request("public trip", "GET", f"/api/trips/{trip}", 200)
    locations = request("public location search", "GET", f"/api/locations?q=Gateway%20origin%20{suffix}", 200)
    assert len(locations) == 1, "public location search did not return the fixture"
    booking = {"tripId": trip, "passengerName": "Gateway fixture", "passengerPhone": "0912345678", "quantity": 1}
    request("anonymous booking", "POST", "/api/bookings", 401, body=booking, error="UNAUTHORIZED")
    created = request("owner booking", "POST", "/api/bookings", 201, token=tokens["owner"], body=booking, key=suffix)
    booking_id = created["id"]
    replay = request("owner booking replay", "POST", "/api/bookings", 201, token=tokens["owner"], body=booking, key=suffix)
    assert replay["id"] == booking_id and created["status"] == "CONFIRMED", "booking replay changed identity"
    other = request("other user booking", "POST", "/api/bookings", 201, token=tokens["other"], body=booking)
    assert other["id"] != booking_id, "two accounts received the same booking"

    detail = f"/api/bookings/{booking_id}"
    owned = request("owner booking detail", "GET", detail, 200, token=tokens["owner"])
    assert owned["id"] == booking_id and owned["status"] == "CONFIRMED", "owner detail did not show its booking"
    request("other user booking detail", "GET", detail, 403, token=tokens["other"], error="FORBIDDEN")
    request("other user booking cancellation", "DELETE", detail, 403, token=tokens["other"], error="FORBIDDEN")
    for actor, own_id in (("owner", booking_id), ("other", other["id"])):
        history = request(f"{actor} booking history", "GET", "/api/users/me/bookings", 200, token=tokens[actor])
        assert [row["id"] for row in history["content"]] == [own_id], f"{actor} history includes unexpected rows"
    trip_before_cancel = request("trip after replay and denied cancellation", "GET", f"/api/trips/{trip}", 200)
    assert trip_before_cancel["availableSeats"] == 8, "unexpected seats after two bookings"
    admin_trip = f"/api/admin/trips/{trip}"
    request("user trip cancellation", "DELETE", admin_trip, 403, token=tokens["owner"], error="FORBIDDEN")
    request("admin cancellation with confirmed bookings", "DELETE", admin_trip, 409, token=tokens["admin"],
            error="TRIP_CONFLICT")

    admin_list = f"/api/admin/bookings?tripId={trip}"
    request("anonymous admin list", "GET", admin_list, 401, error="UNAUTHORIZED")
    request("user admin list", "GET", admin_list, 403, token=tokens["owner"], error="FORBIDDEN")
    for actor in ("admin", "root"):
        listing = request(f"{actor} booking list", "GET", admin_list, 200, token=tokens[actor])
        assert {row["id"] for row in listing["content"]} == {booking_id, other["id"]}, f"{actor} list differs"

    profile = request("other user profile", "GET", "/api/users/me", 200, token=tokens["other"])
    role_path = f"/api/admin/users/{profile['id']}/role"
    request("anonymous role change", "PUT", role_path, 401, body={"role": "ADMIN"}, error="UNAUTHORIZED")
    for actor in ("owner", "admin"):
        request(f"{actor} role change", "PUT", role_path, 403, token=tokens[actor],
                body={"role": "ADMIN"}, error="FORBIDDEN")
    unchanged = request("profile after denied role changes", "GET", "/api/users/me", 200, token=tokens["other"])
    assert unchanged["role"] == "USER", "denied request modified role"
    promoted = request("root role change", "PUT", role_path, 200, token=tokens["root"], body={"role": "ADMIN"})
    assert promoted["role"] == "ADMIN", "root request did not promote the target"
    request("promoted account with existing token", "GET", admin_list, 200, token=tokens["other"])

    cancelled = request("owner booking cancellation", "DELETE", detail, 200, token=tokens["owner"])
    assert cancelled["id"] == booking_id and cancelled["status"] == "CANCELLED", "unexpected cancellation result"
    trip_after_cancel = request("trip after owner cancellation", "GET", f"/api/trips/{trip}", 200)
    assert trip_after_cancel["availableSeats"] == 9, "cancellation did not restore one seat"
    request("admin cancels remaining booking", "DELETE", f"/api/bookings/{other['id']}", 200, token=tokens["admin"])
    ended = request("admin cancels empty trip", "DELETE", admin_trip, 200, token=tokens["admin"])
    assert ended["status"] == "CANCELLED" and ended["availableSeats"] == 10, "unexpected final trip state"


if __name__ == "__main__":
    if sys.argv[1:3] != ["docker", "compose"]:
        sys.exit("Pass the command for a disposable stack: docker compose [OPTIONS]")
    check_authorization(sys.argv[1:])
