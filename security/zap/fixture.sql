WITH origin AS (
    INSERT INTO locations (name, province, address)
    VALUES ('Classroom Origin', 'Classroom', '1 Test Road') RETURNING id
), destination AS (
    INSERT INTO locations (name, province, address)
    VALUES ('Classroom Destination', 'Classroom', '2 Test Road') RETURNING id
), route AS (
    INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
    SELECT origin.id, destination.id, 120, 'ACTIVE' FROM origin CROSS JOIN destination RETURNING id
), operator AS (
    INSERT INTO bus_operators (name, address, phone, email, status)
    VALUES ('Classroom Operator', '3 Test Road', '0900000100', 'operator@example.com', 'ACTIVE') RETURNING id
), vehicle AS (
    INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
    SELECT id, 'QA-01234', 'SLEEPER', 10, 'ACTIVE' FROM operator RETURNING id
)
INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
SELECT route.id, vehicle.id, (now() AT TIME ZONE 'Asia/Ho_Chi_Minh') + interval '2 days',
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh') + interval '50 hours', 100000, 10, 'SCHEDULED'
FROM route CROSS JOIN vehicle RETURNING id;
