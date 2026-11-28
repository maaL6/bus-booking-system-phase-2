package com.example.busbooking.integration;

import com.example.busbooking.data.repository.SpringDataTripRepository;
import com.example.busbooking.data.repository.TripSearchRow;
import com.example.busbooking.domain.enums.TripStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest
@ActiveProfiles("test")
class TripSearchRepositoryIntegrationTest {

    // Trip times are Vietnam wall-clock time; "now" is passed in by the caller.
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 20, 8, 0);
    private static final LocalDate DAY = LocalDate.of(2026, 10, 25);
    private static final PageRequest FIRST_PAGE = PageRequest.of(0, 20);
    // The shared test database may hold bookable trips from other tests or earlier runs, so a search
    // without an origin/destination filter is read in one big page and narrowed to this fixture's routes.
    // Assumes the shared test database holds far fewer bookable trips than the page size, so the
    // fixture's rows are always inside this page.
    private static final PageRequest EVERYTHING = PageRequest.of(0, 100_000);

    @Autowired SpringDataTripRepository repository;
    @Autowired JdbcTemplate jdbc;

    private final String fixture = "ts_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private Long locationA;
    private Long locationB;
    private Long locationC;
    private Long routeAB;
    private Long routeAC;
    private Long operatorId;
    private Long vehicleId;
    private Long tripAB;
    private Long tripAC;

    @BeforeEach
    void seed() {
        locationA = insertLocation("A " + fixture);
        locationB = insertLocation("B " + fixture);
        locationC = insertLocation("C " + fixture);
        routeAB = insertRoute(locationA, locationB, 120);
        routeAC = insertRoute(locationA, locationC, 90);
        operatorId = jdbc.queryForObject("""
                INSERT INTO bus_operators (name, address, phone, email, status)
                VALUES (?, 'Test address', '0900000000', ?, 'ACTIVE') RETURNING id
                """, Long.class, "Operator " + fixture, "operator_" + fixture + "@example.com");
        vehicleId = jdbc.queryForObject("""
                INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
                VALUES (?, ?, 'SLEEPER', 10, 'ACTIVE') RETURNING id
                """, Long.class, operatorId, ("T-" + fixture).toUpperCase());
        // A->B departs later than A->C but is inserted first, so ordering by id alone would be wrong.
        tripAB = insertTrip(routeAB, DAY.atTime(10, 0), "SCHEDULED");
        tripAC = insertTrip(routeAC, DAY.atTime(8, 0), "SCHEDULED");
        insertTrip(routeAB, DAY.atTime(12, 0), "CANCELLED");
        insertTrip(routeAB, NOW.minusHours(1), "SCHEDULED");
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM trips WHERE route_id IN (?, ?)", routeAB, routeAC);
        jdbc.update("DELETE FROM vehicles WHERE id = ?", vehicleId);
        jdbc.update("DELETE FROM bus_operators WHERE id = ?", operatorId);
        jdbc.update("DELETE FROM routes WHERE id IN (?, ?)", routeAB, routeAC);
        jdbc.update("DELETE FROM locations WHERE id IN (?, ?, ?)", locationA, locationB, locationC);
    }

    @Test
    void noFilterReturnsOnlyBookableTripsOrderedByDepartureThenId() {
        Page<TripSearchRow> page = repository.searchBookable(null, null, null, null, NOW, EVERYTHING);

        // Only the two SCHEDULED future trips of the fixture; the cancelled and the past one are excluded.
        assertThat(fixtureIds(page)).containsExactly(tripAC, tripAB);
        assertThat(page.getTotalElements()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void originOnlyFilters() {
        Page<TripSearchRow> page = repository.searchBookable(locationA, null, null, null, NOW, FIRST_PAGE);

        assertThat(ids(page)).containsExactly(tripAC, tripAB);
        assertThat(page.getTotalElements()).isEqualTo(2);
    }

    @Test
    void destinationOnlyFilters() {
        Page<TripSearchRow> page = repository.searchBookable(null, locationC, null, null, NOW, FIRST_PAGE);

        assertThat(ids(page)).containsExactly(tripAC);
        assertThat(page.getTotalElements()).isEqualTo(1);
    }

    @Test
    void dateOnlyFiltersWholeDay() {
        Page<TripSearchRow> day = repository.searchBookable(null, null,
                DAY.atStartOfDay(), DAY.plusDays(1).atStartOfDay(), NOW, EVERYTHING);
        Page<TripSearchRow> nextDay = repository.searchBookable(null, null,
                DAY.plusDays(1).atStartOfDay(), DAY.plusDays(2).atStartOfDay(), NOW, EVERYTHING);

        assertThat(fixtureIds(day)).containsExactly(tripAC, tripAB);
        assertThat(day.getTotalElements()).isGreaterThanOrEqualTo(2);
        assertThat(fixtureIds(nextDay)).isEmpty();
    }

    @Test
    void allFiltersCombined() {
        Page<TripSearchRow> page = repository.searchBookable(locationA, locationB,
                DAY.atStartOfDay(), DAY.plusDays(1).atStartOfDay(), NOW, FIRST_PAGE);

        assertThat(ids(page)).containsExactly(tripAB);
        assertThat(page.getTotalElements()).isEqualTo(1);
    }

    @Test
    void rowCarriesNamesCapacityAndOperator() {
        Page<TripSearchRow> page = repository.searchBookable(locationA, locationB, null, null, NOW, FIRST_PAGE);

        assertThat(page.getContent()).hasSize(1);
        TripSearchRow row = page.getContent().getFirst();
        assertThat(row.id()).isEqualTo(tripAB);
        assertThat(row.routeId()).isEqualTo(routeAB);
        assertThat(row.vehicleId()).isEqualTo(vehicleId);
        assertThat(row.departureTime()).isEqualTo(DAY.atTime(10, 0));
        assertThat(row.arrivalTime()).isEqualTo(DAY.atTime(12, 0));
        assertThat(row.price()).isEqualByComparingTo("150000.00");
        assertThat(row.availableSeats()).isEqualTo(4);
        assertThat(row.status()).isEqualTo(TripStatus.SCHEDULED);
        assertThat(row.origin()).isEqualTo("A " + fixture);
        assertThat(row.destination()).isEqualTo("B " + fixture);
        assertThat(row.estimatedDurationMinutes()).isEqualTo(120);
        assertThat(row.vehicleType()).isEqualTo("SLEEPER");
        assertThat(row.seatCapacity()).isEqualTo(10);
        assertThat(row.operatorName()).isEqualTo("Operator " + fixture);
    }

    @Test
    void totalElementsMatchesFilterNotPageSize() {
        // The count query joins route only when an origin/destination filter is present. Without one the
        // table may hold other trips, so the total is compared with the size of the full result instead.
        Page<TripSearchRow> everything = repository.searchBookable(null, null, null, null, NOW, EVERYTHING);
        Page<TripSearchRow> page = repository.searchBookable(null, null, null, null, NOW, PageRequest.of(0, 1));

        assertThat(page.getContent()).hasSize(1);
        // The one-row page is full, so Spring runs the count query; it must equal the rows the large page
        // really returned (a large page is not full, so its own total is just its content size).
        assertThat(page.getTotalElements()).isEqualTo(everything.getContent().size());
        assertThat(page.getTotalElements()).isGreaterThanOrEqualTo(2);

        // With the origin filter the fixture is the whole result, so paging is exact.
        Page<TripSearchRow> first = repository.searchBookable(locationA, null, null, null, NOW, PageRequest.of(0, 1));
        assertThat(ids(first)).containsExactly(tripAC);
        assertThat(first.getTotalElements()).isEqualTo(2);

        Page<TripSearchRow> second = repository.searchBookable(locationA, null, null, null, NOW, PageRequest.of(1, 1));
        assertThat(ids(second)).containsExactly(tripAB);
        assertThat(second.getTotalElements()).isEqualTo(2);

        Page<TripSearchRow> byOrigin = repository.searchBookable(locationA, null, null, null, NOW, PageRequest.of(0, 1));
        assertThat(ids(byOrigin)).containsExactly(tripAC);
        assertThat(byOrigin.getTotalElements()).isEqualTo(2);

        Page<TripSearchRow> byDestinationAndDay = repository.searchBookable(null, locationB,
                DAY.atStartOfDay(), DAY.plusDays(1).atStartOfDay(), NOW, PageRequest.of(0, 1));
        assertThat(ids(byDestinationAndDay)).containsExactly(tripAB);
        assertThat(byDestinationAndDay.getTotalElements()).isEqualTo(1);
    }

    @Test
    void mismatchedDateBoundsAreRejected() {
        Throwable thrown = catchThrowable(() -> repository.searchBookable(
                null, null, DAY.atStartOfDay(), null, NOW, FIRST_PAGE));

        // Through the repository proxy Spring may translate it to InvalidDataAccessApiUsageException.
        Throwable cause = thrown instanceof IllegalArgumentException ? thrown : rootCause(thrown);
        assertThat(cause).isInstanceOf(IllegalArgumentException.class);
    }

    private static Throwable rootCause(Throwable thrown) {
        Throwable cause = thrown;
        while (cause != null && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static List<Long> ids(Page<TripSearchRow> page) {
        return page.getContent().stream().map(TripSearchRow::id).toList();
    }

    /** Ids of the rows that belong to this test's own routes, in the order the query returned them. */
    private List<Long> fixtureIds(Page<TripSearchRow> page) {
        return page.getContent().stream()
                .filter(row -> row.routeId().equals(routeAB) || row.routeId().equals(routeAC))
                .map(TripSearchRow::id).toList();
    }

    private Long insertLocation(String name) {
        return jdbc.queryForObject("""
                INSERT INTO locations (name, province, address)
                VALUES (?, 'Test Province', ?) RETURNING id
                """, Long.class, name, name + " address");
    }

    private Long insertRoute(Long originId, Long destinationId, int durationMinutes) {
        return jdbc.queryForObject("""
                INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
                VALUES (?, ?, ?, 'ACTIVE') RETURNING id
                """, Long.class, originId, destinationId, durationMinutes);
    }

    private Long insertTrip(Long routeId, LocalDateTime departure, String status) {
        return jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, routeId, vehicleId, departure, departure.plusHours(2),
                new BigDecimal("150000.00"), 4, status);
    }
}
