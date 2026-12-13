#!/usr/bin/env bash
set -euo pipefail
compose=(docker compose -f compose.yaml -f compose.dev.yaml --env-file /tmp/zap-ci.env)
trip_id=$("${compose[@]}" exec -T postgres psql -U busbooking_user -d busbooking_dev_fresh -Atq -v ON_ERROR_STOP=1 <<'SQL'
WITH origin AS (INSERT INTO locations (name, province, address) VALUES ('ZAP Origin', 'Hanoi', 'ZAP origin') RETURNING id),
dest AS (INSERT INTO locations (name, province, address) VALUES ('ZAP Destination', 'Danang', 'ZAP destination') RETURNING id),
route AS (INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status) SELECT origin.id, dest.id, 120, 'ACTIVE' FROM origin,dest RETURNING id),
operator AS (INSERT INTO bus_operators (name,address,phone,email,status) VALUES ('ZAP Operator','ZAP address','0900000000','zap-operator@example.com','ACTIVE') RETURNING id),
vehicle AS (INSERT INTO vehicles (operator_id,license_plate,vehicle_type,seat_capacity,status) SELECT id,'ZAP-CI-01','SLEEPER',40,'ACTIVE' FROM operator RETURNING id)
INSERT INTO trips (route_id,vehicle_id,departure_time,arrival_time,price,available_seats,status)
SELECT route.id,vehicle.id,localtimestamp + interval '7 days',localtimestamp + interval '7 days 2 hours',150000,40,'SCHEDULED' FROM route,vehicle RETURNING id;
SQL
)
[[ "$trip_id" =~ ^[0-9]+$ ]]
proxy=(curl -fsS --noproxy '' -x http://127.0.0.1:8090)
"${proxy[@]}" 'http://127.0.0.1:8086/api/trips?page=0&size=20' > /tmp/zap-trips.json
python3 -c 'import json,sys; assert any(str(t["id"]) == sys.argv[1] for t in json.load(open("/tmp/zap-trips.json"))["content"])' "$trip_id"
"${proxy[@]}" "http://127.0.0.1:8086/api/trips/$trip_id" > /dev/null
"${proxy[@]}" -H 'Content-Type: application/json' -d "{\"tripId\":$trip_id,\"passengerName\":\"CI Passenger\",\"passengerPhone\":\"0901234567\",\"quantity\":1}" http://127.0.0.1:8086/api/bookings > /tmp/zap-booking.json
booking_id=$(python3 -c 'import json; d=json.load(open("/tmp/zap-booking.json")); assert d["status"] == "CONFIRMED"; print(d["id"])')
[[ "$booking_id" =~ ^[0-9]+$ ]]
"${proxy[@]}" "http://127.0.0.1:8086/api/bookings/$booking_id" > /dev/null
"${proxy[@]}" 'http://127.0.0.1:8086/api/users/me/bookings?page=0&size=20' > /tmp/zap-history.json
python3 -c 'import json,sys; assert any(str(b["id"]) == sys.argv[1] for b in json.load(open("/tmp/zap-history.json"))["content"])' "$booking_id"
password="$(openssl rand -hex 16)Aa1!"
code=$(curl -sS -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' --data "{\"fullName\":\"CI Other\",\"email\":\"zap-other@example.com\",\"password\":\"$password\",\"phone\":\"0912345678\"}" http://127.0.0.1:8080/api/auth/register)
test "$code" = 201
"${compose[@]}" exec -T postgres psql -U busbooking_user -d busbooking_dev_fresh -c "UPDATE users SET email_verified=true WHERE email='zap-other@example.com'" >/dev/null
other_token=$(curl -fsS -H 'Content-Type: application/json' --data "{\"email\":\"zap-other@example.com\",\"password\":\"$password\"}" http://127.0.0.1:8080/api/auth/login | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')
echo "::add-mask::$other_token"
for method in GET DELETE; do
  code=$(curl -sS -o /dev/null -w '%{http_code}' -X "$method" -H "Authorization: Bearer $other_token" "http://127.0.0.1:8086/api/bookings/$booking_id")
  echo "Other user $method booking: $code"
  test "$code" = 403
done
echo 'Product flow: trip search, details, booking, history and ownership checks passed'

umask 077
printf '%s' "$other_token" > /tmp/zap-other-token
