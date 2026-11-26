package com.example.busbooking.integration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V17 adds the query indexes that EXPLAIN (ANALYZE) on the large dataset showed to be used
 * and to cut execution time (see load-tests/results/phase2_indexes/explain-v17.md).
 */
@SpringBootTest
@ActiveProfiles("test")
class QueryIndexMigrationIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void v17CreatesQueryIndexes() {
        List<String> names = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'", String.class);
        assertThat(names).contains(
                "idx_trips_route_departure",
                "idx_trips_departure_id",
                "idx_trips_vehicle_id",
                "idx_bookings_user_booked",
                "idx_bookings_trip_confirmed");
        // Rejected: no application query used it on the large dataset.
        assertThat(names).doesNotContain("idx_routes_destination_id");
    }

    @Test
    void partialTripIndexesOnlyCoverScheduledTrips() {
        for (String index : List.of("idx_trips_departure_id", "idx_trips_route_departure")) {
            String def = jdbc.queryForObject(
                    "SELECT indexdef FROM pg_indexes WHERE indexname = ?", String.class, index);
            assertThat(def).contains("WHERE").contains("SCHEDULED");
        }
    }

    @Test
    void confirmedBookingsIndexOnlyCoversConfirmedBookings() {
        String def = jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = ?", String.class, "idx_bookings_trip_confirmed");
        assertThat(def).contains("CONFIRMED").contains("quantity");
    }
}
