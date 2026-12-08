-- Trips whose seat counter disagrees with their confirmed bookings. Must return 0.
-- Same condition as the Phase 1 notebook check, over every trip instead of a fixture list.
SELECT count(*)
FROM (
    SELECT t.id
    FROM trips t
    JOIN vehicles v ON v.id = t.vehicle_id
    LEFT JOIN bookings b ON b.trip_id = t.id AND b.status = 'CONFIRMED'
    GROUP BY t.id, t.available_seats, v.seat_capacity
    HAVING t.available_seats + COALESCE(SUM(b.quantity), 0) <> v.seat_capacity
) inconsistent;
