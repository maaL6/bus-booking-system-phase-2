SET LOCAL statement_timeout = 0;
SET LOCAL lock_timeout = '5s';

-- Query indexes kept only when EXPLAIN (ANALYZE, BUFFERS) on the large dataset
-- (~276k trips, ~1M bookings) showed an application query using them and running faster.
-- Evidence: load-tests/results/phase2_indexes/explain-v17.md.
-- idx_routes_destination_id was tried and rejected: routes is tiny and no plan used it.
-- Flyway runs this migration in a transaction, so plain CREATE INDEX (no CONCURRENTLY).

-- Trip search filtered by origin + destination (+ date): page and count queries.
-- Partial: only usable when the SQL carries status = 'SCHEDULED' as a literal.
CREATE INDEX idx_trips_route_departure ON trips (route_id, departure_time) WHERE status = 'SCHEDULED';

-- Unfiltered trip search: ORDER BY departure_time, id LIMIT n without a sort over all upcoming trips.
CREATE INDEX idx_trips_departure_id ON trips (departure_time, id) WHERE status = 'SCHEDULED';

-- Vehicle delete/deactivate guards (hasAnyTrips, hasOperationalTrips) and the operator
-- dependency check; re-adds the index V16 deferred.
CREATE INDEX idx_trips_vehicle_id ON trips (vehicle_id);

-- A user's booking history: WHERE user_id = ? ORDER BY booked_at DESC, id DESC LIMIT n, and its count.
CREATE INDEX idx_bookings_user_booked ON bookings (user_id, booked_at DESC, id DESC);

-- Confirmed seats of one trip: SUM(quantity) WHERE trip_id = ? AND status = 'CONFIRMED' (index-only scan).
CREATE INDEX idx_bookings_trip_confirmed ON bookings (trip_id) INCLUDE (quantity) WHERE status = 'CONFIRMED';
