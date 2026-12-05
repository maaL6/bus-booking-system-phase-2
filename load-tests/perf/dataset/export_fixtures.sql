-- One JSON object with everything the k6 scripts need to pick realistic inputs.
-- "Future" means departing at least 2 days after the dataset's own "today" (Vietnam time), so the
-- trips stay bookable for the whole measurement window.
WITH p AS (
    SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today
),
future AS (
    SELECT t.id, t.route_id, t.available_seats
    FROM trips t, p
    WHERE t.status = 'SCHEDULED' AND t.departure_time >= p.today + 2
),
routes_w AS (
    SELECT r.origin_id, r.destination_id, count(*) AS weight
    FROM future f JOIN routes r ON r.id = f.route_id
    WHERE r.status = 'ACTIVE'
    GROUP BY r.origin_id, r.destination_id
),
contention AS (
    SELECT f.id, f.available_seats
    FROM future f
    WHERE f.available_seats BETWEEN 40 AND 45
    ORDER BY md5(f.id::text)
    LIMIT 5
),
bookable AS (
    SELECT f.id
    FROM future f
    WHERE f.available_seats >= 10 AND f.id NOT IN (SELECT id FROM contention)
    ORDER BY md5(f.id::text)
    LIMIT 20000
)
SELECT json_build_object(
    'routes', (SELECT json_agg(json_build_object('originId', origin_id, 'destinationId', destination_id,
                                                 'weight', weight) ORDER BY weight DESC, origin_id, destination_id)
               FROM routes_w),
    'users', (SELECT json_agg('user' || g || '@seed.busbooking.test' ORDER BY g) FROM generate_series(1, 500) g),
    'meta', json_build_object(
        'today', (SELECT today FROM p),
        'searchDates', (SELECT json_agg((p.today + g)::text ORDER BY g) FROM p, generate_series(2, 15) g),
        'contentionTripIds', (SELECT json_agg(id ORDER BY id) FROM contention),
        'contentionSeats', (SELECT sum(available_seats) FROM contention),
        'bookableTripIds', (SELECT json_agg(id ORDER BY id) FROM bookable)
    ),
    'counts', json_build_object(
        'trips', (SELECT count(*) FROM trips),
        'users', (SELECT count(*) FROM users),
        'bookings', (SELECT count(*) FROM bookings),
        'routes', (SELECT count(*) FROM routes),
        'vehicles', (SELECT count(*) FROM vehicles),
        'locations', (SELECT count(*) FROM locations)
    )
);
