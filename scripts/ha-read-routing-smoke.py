"""Check read routing and failover on a disposable stack started with compose.yaml + compose.ha.yaml.

Replay on the standby is paused while the checks run, so the standby is frozen at a known point:
anything written after the pause is visible on the primary only. A read that must see its own writes
(login after registering, booking detail, booking history, the admin lists) has to come from the
primary; the public catalog (trip detail, location lookup) is allowed to come from the standby and is
shown to do so. The run ends with a failover: the primary is stopped and bookings must succeed on the
promoted standby.
"""

import json
import secrets
import subprocess
import sys
import time

DB = ["-U", "busbooking_user", "-d", "busbooking_dev_fresh"]


def run(compose, *args, stdin=None, timeout=60):
    return subprocess.run([*compose, *args], input=stdin, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, check=True, timeout=timeout).stdout


def sql(compose, service, statement):
    return run(compose, "exec", "-T", service, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", *DB,
               stdin=statement).strip()


def call(compose, method, path, *, token=None, body=None):
    """Sends a request to the gateway listener inside the gateway container; returns (status, json)."""
    config = []
    if token:
        config.append(f'header = "Authorization: Bearer {token}"')
    if body is not None:
        config.append('header = "Content-Type: application/json"')
        config.append(f"data = {json.dumps(json.dumps(body))}")
    out = run(compose, "exec", "-T", "gateway", "curl", "-sS", "--haproxy-protocol", "--max-time", "10",
              "--config", "-", "--request", method, "--write-out", "\n%{http_code}",
              f"http://127.0.0.1:8080{path}", stdin="\n".join(config))
    payload, _, status = out.rpartition("\n")
    try:
        data = json.loads(payload) if payload else None
    except json.JSONDecodeError:
        data = payload
    return int(status), data


FAILURES = []


def check(label, condition, detail=""):
    if condition:
        print(f"PASS  {label}", flush=True)
    else:
        print(f"FAIL  {label}{f' ({detail})' if detail else ''}", flush=True)
        FAILURES.append(label)
    return condition


def expect(compose, label, method, path, status, **kwargs):
    got, data = call(compose, method, path, **kwargs)
    check(f"{label} -> {status}", got == status, f"got {got}: {str(data)[:200]}")
    return data if got == status else None


def register(compose, email, password):
    return expect(compose, f"register {email}", "POST", "/api/auth/register", 201, body={
        "fullName": "HA fixture", "email": email, "password": password, "phone": "0912345678"})


def seed(compose, suffix, owner_email, admin_email):
    statement = rf"""
        BEGIN;
        UPDATE users SET email_verified = true WHERE email IN ('{owner_email}', '{admin_email}');
        UPDATE users SET role_id = (SELECT id FROM roles WHERE name = 'ADMIN') WHERE email = '{admin_email}';
        INSERT INTO locations (name, province, address) VALUES ('HA origin {suffix}', 'Fixture', 'Fixture')
        RETURNING id AS origin \gset
        INSERT INTO locations (name, province, address) VALUES ('HA destination {suffix}', 'Fixture', 'Fixture')
        RETURNING id AS destination \gset
        INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
        VALUES (:origin, :destination, 120, 'ACTIVE') RETURNING id AS route \gset
        INSERT INTO bus_operators (name, address, phone, email, status)
        VALUES ('HA operator {suffix}', 'Fixture', '0912345678', 'ha-operator-{suffix}@example.com', 'ACTIVE')
        RETURNING id AS operator \gset
        INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
        VALUES (:operator, 'HA-{suffix.upper()}', 'SLEEPER', 10, 'ACTIVE') RETURNING id AS vehicle \gset
        WITH departure AS (SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh') + interval '3 days' AS at)
        INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
        SELECT :route, :vehicle, at, at + interval '2 hours', 150000, 10, 'SCHEDULED' FROM departure
        RETURNING id;
        COMMIT;
    """
    return int(sql(compose, "postgres", statement))


def wait_until(label, predicate, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(1)
    return check(label, False, f"not true within {seconds} s")


def flush_cache(compose):
    run(compose, "exec", "-T", "redis-app", "redis-cli", "--no-auth-warning", "FLUSHALL")


def main(compose):
    suffix = secrets.token_hex(4)
    password = f"Ha1-{secrets.token_hex(12)}"
    owner, admin = f"ha-owner-{suffix}@example.com", f"ha-admin-{suffix}@example.com"

    check("standby is a hot standby", sql(compose, "postgres-standby", "SELECT pg_is_in_recovery()") == "t")
    register(compose, owner, password)
    register(compose, admin, password)
    trip = seed(compose, suffix, owner, admin)
    # The seeded rows must have reached the standby before it is frozen.
    wait_until("standby replays the fixture", lambda: sql(
        compose, "postgres-standby", f"SELECT count(*) FROM trips WHERE id = {trip}") == "1", 30)
    owner_token = (expect(compose, "owner login", "POST", "/api/auth/login", 200,
                          body={"email": owner, "password": password}) or {}).get("token")
    admin_token = (expect(compose, "admin login", "POST", "/api/auth/login", 200,
                          body={"email": admin, "password": password}) or {}).get("token")

    sql(compose, "postgres-standby", "SELECT pg_wal_replay_pause()")
    wait_until("standby replay paused", lambda: sql(
        compose, "postgres-standby", "SELECT pg_get_wal_replay_pause_state()") == "paused", 15)
    try:
        # Accounts: registering writes the primary; the login right after reads the account.
        late = f"ha-late-{suffix}@example.com"
        register(compose, late, password)
        sql(compose, "postgres", f"UPDATE users SET email_verified = true WHERE email = '{late}'")
        expect(compose, "login of an account the standby has not seen", "POST", "/api/auth/login", 200,
               body={"email": late, "password": password})

        booking = {"tripId": trip, "passengerName": "HA fixture", "passengerPhone": "0912345678", "quantity": 1}
        created = expect(compose, "booking while the standby is frozen", "POST", "/api/bookings", 201,
                         token=owner_token, body=booking)
        booking_id = created and created["id"]
        expect(compose, "booking detail right after booking", "GET", f"/api/bookings/{booking_id}", 200,
               token=owner_token)
        history = expect(compose, "booking history right after booking", "GET", "/api/users/me/bookings", 200,
                         token=owner_token)
        check("history lists the new booking",
              history is not None and booking_id in [row["id"] for row in history["content"]])
        listing = expect(compose, "admin booking list right after booking", "GET",
                         f"/api/admin/bookings?tripId={trip}", 200, token=admin_token)
        check("admin list shows the new booking",
              listing is not None and booking_id in [row["id"] for row in listing["content"]])

        # The public catalog reads the frozen standby: the seat taken above is not visible there yet.
        flush_cache(compose)
        detail = expect(compose, "public trip detail", "GET", f"/api/trips/{trip}", 200)
        check("public trip detail comes from the standby (10 seats, primary has 9)",
              detail is not None and detail["availableSeats"] == 10,
              f"availableSeats={detail and detail['availableSeats']}")
        sql(compose, "postgres", f"INSERT INTO locations (name, province, address) "
                                 f"VALUES ('HA late {suffix}', 'Fixture', 'Fixture')")
        public = expect(compose, "public location lookup", "GET", f"/api/locations?q=HA%20late%20{suffix}", 200)
        check("public location lookup comes from the standby (new location not listed)", public == [])
        admin_locations = expect(compose, "admin location list", "GET",
                                 f"/api/admin/locations?q=HA%20late%20{suffix}", 200, token=admin_token)
        check("admin location list reads the primary (new location listed)",
              admin_locations is not None and len(admin_locations) == 1)
    finally:
        sql(compose, "postgres-standby", "SELECT pg_wal_replay_resume()")

    def caught_up():
        flush_cache(compose)
        status, data = call(compose, "GET", f"/api/trips/{trip}")
        return status == 200 and data["availableSeats"] == 9
    if wait_until("standby catches up after resume", caught_up, 30):
        check("public trip detail shows the booking once the standby has replayed it", True)

    # Failover: stop the primary; the watcher promotes the standby and writes go there.
    run(compose, "stop", "postgres", timeout=120)
    promoted = wait_until("standby promoted", lambda: sql(
        compose, "postgres-standby", "SELECT pg_is_in_recovery()") == "f", 60)
    check("watcher promoted the standby", promoted)
    booking = {"tripId": trip, "passengerName": "HA fixture", "passengerPhone": "0912345678", "quantity": 1}
    after = {}

    def booked():
        status, data = call(compose, "POST", "/api/bookings", token=owner_token, body=booking)
        if status == 201:
            after["id"] = data["id"]
        return status == 201
    if wait_until("booking after failover", booked, 60):
        check("booking after failover -> 201", True)
        expect(compose, "booking detail after failover", "GET", f"/api/bookings/{after['id']}", 200,
               token=owner_token)
        flush_cache(compose)
        detail = expect(compose, "public trip detail after failover", "GET", f"/api/trips/{trip}", 200)
        check("seat count after failover is 8", detail is not None and detail["availableSeats"] == 8,
              f"availableSeats={detail and detail['availableSeats']}")

    if FAILURES:
        print(f"{len(FAILURES)} check(s) failed", flush=True)
        sys.exit(1)


if __name__ == "__main__":
    if sys.argv[1:3] != ["docker", "compose"]:
        sys.exit("Pass the command for a disposable stack: docker compose [OPTIONS]")
    main(sys.argv[1:])
