package com.example.busbooking.integration;

import com.example.busbooking.api.dto.booking.BookingResponse;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.exception.BusinessException;
import com.example.busbooking.security.JwtService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TripBookingIntegrationTest {

    // Fixed "now": 2026-10-20 01:00 UTC = 2026-10-20 08:00 Vietnam time (trip times are Vietnam local).
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 20, 8, 0);

    @TestBean
    Clock clock;

    static Clock clock() {
        return Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired BookingService bookingService;
    @Autowired ObjectMapper json;
    @Autowired TripRepository tripRepository;
    @Autowired PlatformTransactionManager transactionManager;

    private final String fixture = "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private Long userId;
    private Long otherUserId;
    private Long adminId;
    private Long originId;
    private Long destinationId;
    private Long routeId;
    private Long vehicleId;
    private Long tripId;

    @BeforeEach
    void seed() {
        String suffix = fixture + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        Long userRole = roleId("USER");
        Long adminRole = roleId("ADMIN");
        userId = insertUser("user_" + suffix + "@example.com", userRole);
        otherUserId = insertUser("other_" + suffix + "@example.com", userRole);
        adminId = insertUser("admin_" + suffix + "@example.com", adminRole);
        originId = insertLocation("Origin " + suffix);
        destinationId = insertLocation("Destination " + suffix);
        routeId = jdbc.queryForObject("""
                INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
                VALUES (?, ?, 120, 'ACTIVE') RETURNING id
                """, Long.class, originId, destinationId);
        Long operatorId = jdbc.queryForObject("""
                INSERT INTO bus_operators (name, address, phone, email, status)
                VALUES (?, 'Test address', '0900000000', ?, 'ACTIVE') RETURNING id
                """, Long.class, "Operator " + suffix, "operator_" + suffix + "@example.com");
        vehicleId = jdbc.queryForObject("""
                INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
                VALUES (?, ?, 'SLEEPER', 10, 'ACTIVE') RETURNING id
                """, Long.class, operatorId, ("T-" + suffix.substring(0, Math.min(17, suffix.length()))).toUpperCase());
        tripId = insertTrip(LocalDateTime.of(2026, 10, 25, 8, 0), 4, "SCHEDULED");
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM bookings WHERE user_id IN (?, ?, ?)", userId, otherUserId, adminId);
        jdbc.update("DELETE FROM trips WHERE route_id = ?", routeId);
        jdbc.update("DELETE FROM vehicles WHERE id = ?", vehicleId);
        jdbc.update("DELETE FROM bus_operators WHERE email LIKE ?", "operator_" + fixture + "%");
        jdbc.update("DELETE FROM routes WHERE id = ?", routeId);
        jdbc.update("DELETE FROM locations WHERE id IN (?, ?)", originId, destinationId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)", userId, otherUserId, adminId);
    }

    @Test
    @Order(1)
    void tripSearchSupportsFiltersWholeDateAndDetailedResponse() throws Exception {
        insertTrip(LocalDateTime.of(2026, 10, 25, 23, 59), 3, "SCHEDULED");
        insertTrip(LocalDateTime.of(2026, 10, 26, 0, 0), 2, "SCHEDULED");

        MvcResult result = mvc.perform(get("/api/trips")
                        .param("originId", originId.toString())
                        .param("destinationId", destinationId.toString())
                        .param("departureDate", "2026-10-25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].departureTime").value("2026-10-25T08:00:00"))
                .andExpect(jsonPath("$.content[1].departureTime").value("2026-10-25T23:59:00"))
                .andExpect(jsonPath("$.content[0].route.origin").value(org.hamcrest.Matchers.startsWith("Origin " + fixture)))
                .andExpect(jsonPath("$.content[0].route.destination").value(org.hamcrest.Matchers.startsWith("Destination " + fixture)))
                .andExpect(jsonPath("$.content[0].vehicle.vehicleType").value("SLEEPER"))
                .andExpect(jsonPath("$.content[0].vehicle.operatorName").value(org.hamcrest.Matchers.startsWith("Operator " + fixture)))
                .andReturn();

        TripResponse[] trips = json.treeToValue(json.readTree(result.getResponse().getContentAsString()).get("content"),
                TripResponse[].class);
        assertThat(trips[0].routeId()).isEqualTo(routeId);
        assertThat(trips[0].vehicleId()).isEqualTo(vehicleId);
    }

    @Test
    @Order(2)
    void tripSearchAndGetHandleEmptyInvalidAndMissingRequests() throws Exception {
        mvc.perform(get("/api/trips").param("originId", "not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        mvc.perform(get("/api/trips").param("departureDate", "2026-02-30"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/trips").param("originId", "999999999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));
        mvc.perform(get("/api/trips/" + (tripId + 999999)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    @Order(3)
    void bookingLifecyclePersistsValuesProtectsOwnershipAndRestoresSeats() throws Exception {
        String token = jwt.issue(userId).value();
        String otherPassengerToken = jwt.issue(otherUserId).value();
        BigDecimal tripPrice = jdbc.queryForObject("SELECT price FROM trips WHERE id = ?", BigDecimal.class, tripId);
        String body = """
                {"tripId":%d,"passengerName":"Nguyen Van A","passengerPhone":"0901234567","quantity":2}
                """.formatted(tripId);

        MvcResult created = mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.tripId").value(tripId))
                .andExpect(jsonPath("$.quantity").value(2))
                .andExpect(jsonPath("$.unitPrice").value(150000.00))
                .andExpect(jsonPath("$.totalAmount").value(300000.00))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.bookingCode").value(org.hamcrest.Matchers.hasLength(23)))
                .andReturn();
        BookingResponse booking = json.readValue(created.getResponse().getContentAsString(), BookingResponse.class);
        assertThat(jdbc.queryForObject("SELECT user_id FROM bookings WHERE id = ?", Long.class, booking.id()))
                .isEqualTo(userId);
        assertThat(jdbc.queryForObject("SELECT unit_price FROM bookings WHERE id = ?", BigDecimal.class, booking.id()))
                .isEqualByComparingTo(tripPrice);
        assertThat(jdbc.queryForObject("SELECT total_amount FROM bookings WHERE id = ?", BigDecimal.class, booking.id()))
                .isEqualByComparingTo(tripPrice.multiply(BigDecimal.valueOf(2)));
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId)).isEqualTo(2);

        mvc.perform(get("/api/bookings/" + booking.id()).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(booking.id()));
        mvc.perform(get("/api/bookings/" + booking.id()).header("Authorization", "Bearer " + otherPassengerToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/bookings/" + booking.id()).header("Authorization", "Bearer " + jwt.issue(adminId).value()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/me/bookings").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].id").value(booking.id()));
        String bookingStatusQuery = "SELECT status FROM bookings WHERE id = ?";
        String availableSeatsQuery = "SELECT available_seats FROM trips WHERE id = ?";
        String bookingStatusBeforeDenial = jdbc.queryForObject(bookingStatusQuery, String.class, booking.id());
        int seatsBeforeDenial = jdbc.queryForObject(availableSeatsQuery, Integer.class, tripId);
        assertThat(bookingStatusBeforeDenial).isEqualTo("CONFIRMED");
        assertThat(seatsBeforeDenial).isEqualTo(2);

        MvcResult deniedCancellation = mvc.perform(delete("/api/bookings/" + booking.id())
                        .header("Authorization", "Bearer " + otherPassengerToken))
                .andExpect(status().isForbidden())
                .andReturn();
        String bookingStatusAfterDenial = jdbc.queryForObject(bookingStatusQuery, String.class, booking.id());
        int seatsAfterDenial = jdbc.queryForObject(availableSeatsQuery, Integer.class, tripId);
        assertThat(bookingStatusAfterDenial).isEqualTo(bookingStatusBeforeDenial);
        assertThat(seatsAfterDenial).isEqualTo(seatsBeforeDenial);

        mvc.perform(delete("/api/bookings/" + booking.id()).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(jdbc.queryForObject(availableSeatsQuery, Integer.class, tripId)).isEqualTo(4);
        mvc.perform(delete("/api/bookings/" + booking.id()).header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("BUSINESS_ERROR"));
        String finalStatus = jdbc.queryForObject(bookingStatusQuery, String.class, booking.id());
        int finalSeats = jdbc.queryForObject(availableSeatsQuery, Integer.class, tripId);
        assertThat(finalStatus).isEqualTo("CANCELLED");
        assertThat(finalSeats).isEqualTo(4);
        System.out.println(("CLASSROOM_EVIDENCE cancellation is_cancelled=%b seats_after_repeat=%d"
                + " denial_status=%d booking_status_unchanged=%b seats_before_denial=%d seats_after_denial=%d")
                .formatted("CANCELLED".equals(finalStatus), finalSeats, deniedCancellation.getResponse().getStatus(),
                        bookingStatusBeforeDenial.equals(bookingStatusAfterDenial), seatsBeforeDenial, seatsAfterDenial));
    }

    @Test
    @Order(4)
    void bookingRejectsMissingInvalidAuthValidationAndInsufficientSeats() throws Exception {
        String body = """
                {"tripId":%d,"passengerName":"A","passengerPhone":"0901234567","quantity":1}
                """.formatted(tripId);
        mvc.perform(post("/api/bookings").contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/bookings").header("Authorization", "Bearer invalid")
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + jwt.issue(userId).value())
                        .contentType(APPLICATION_JSON).content(body.replace("\"quantity\":1", "\"quantity\":0")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        String tooMany = body.replace("\"quantity\":1", "\"quantity\":5");
        mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + jwt.issue(userId).value())
                        .contentType(APPLICATION_JSON).content(tooMany))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("INSUFFICIENT_SEATS"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, tripId)).isZero();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId)).isEqualTo(4);
    }

    @Test
    @Order(5)
    void concurrentRequestsCannotOversellSeats() throws Exception {
        jdbc.update("UPDATE trips SET available_seats = 1 WHERE id = ?", tripId);
        String body = """
                {"tripId":%d,"passengerName":"Concurrent","passengerPhone":"0901234567","quantity":1}
                """.formatted(tripId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> request = () -> mvc.perform(post("/api/bookings")
                            .header("Authorization", "Bearer " + jwt.issue(userId).value())
                            .contentType(APPLICATION_JSON).content(body))
                    .andReturn().getResponse().getStatus();
            Future<Integer> first = pool.submit(request);
            Future<Integer> second = pool.submit(request);
            int firstStatus = first.get(20, TimeUnit.SECONDS);
            int secondStatus = second.get(20, TimeUnit.SECONDS);
            assertNotEquals(firstStatus, secondStatus);
            assertThat(java.util.List.of(firstStatus, secondStatus))
                    .containsExactlyInAnyOrder(201, 409);
            assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, tripId)).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(6)
    void bookingSaveFailureRollsBackSeatReservation() {
        assertThatThrownBy(() -> bookingService.create(
                userId, tripId, " ", "0901234567", 1, null))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, tripId))
                .isZero();
    }

    @Test
    @Order(7)
    void publicSearchOnlyReturnsScheduledTripsThatHaveNotDeparted() throws Exception {
        Long departed = insertTrip(NOW.minusHours(1), 4, "SCHEDULED");
        Long departingNow = insertTrip(NOW, 4, "SCHEDULED");
        Long nextMinute = insertTrip(NOW.plusMinutes(1), 4, "SCHEDULED");
        Long cancelled = insertTrip(NOW.plusHours(2), 4, "CANCELLED");
        Long inProgress = insertTrip(NOW.plusHours(3), 4, "IN_PROGRESS");
        Long completed = insertTrip(NOW.plusHours(4), 4, "COMPLETED");

        MvcResult sameDay = mvc.perform(get("/api/trips")
                        .param("originId", originId.toString())
                        .param("destinationId", destinationId.toString())
                        .param("departureDate", "2026-10-20"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(tripIds(sameDay)).containsExactly(nextMinute);

        MvcResult anyDay = mvc.perform(get("/api/trips").param("originId", originId.toString()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(tripIds(anyDay)).containsExactly(nextMinute, tripId)
                .doesNotContain(departed, departingNow, cancelled, inProgress, completed);

        mvc.perform(get("/api/trips")
                        .param("originId", originId.toString())
                        .param("departureDate", "2026-10-19"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));
    }

    @Test
    @Order(8)
    void departedTripStaysReadableButCannotBeBooked() throws Exception {
        Long departed = insertTrip(NOW.minusMinutes(5), 4, "SCHEDULED");
        Long departingNow = insertTrip(NOW, 4, "SCHEDULED");
        String token = jwt.issue(userId).value();

        mvc.perform(get("/api/trips/" + departed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(departed))
                .andExpect(jsonPath("$.status").value("SCHEDULED"));

        var beforeCutoff = assertDepartureDenial(departed, token);
        var atCutoff = assertDepartureDenial(departingNow, token);
        Long nextMinute = insertTrip(NOW.plusMinutes(1), 4, "SCHEDULED");
        var accepted = mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"tripId":%d,"passengerName":"On time","passengerPhone":"0901234567","quantity":1}
                                """.formatted(nextMinute)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bookedAt").value("2026-10-20T08:00:00"))
                .andExpect(jsonPath("$.tripId").value(nextMinute))
                .andReturn();
        var available = reservationState(nextMinute, accepted.getResponse().getStatus());
        assertThat(available).isEqualTo(new ReservationObservation(201, 3, 1));
        System.out.println(("CLASSROOM_EVIDENCE departure_cutoff before_status=%d before_seats=%d before_bookings=%d"
                + " at_status=%d at_seats=%d at_bookings=%d after_status=%d after_seats=%d after_bookings=%d").formatted(
                beforeCutoff.httpStatus(), beforeCutoff.seats(), beforeCutoff.bookings(),
                atCutoff.httpStatus(), atCutoff.seats(), atCutoff.bookings(),
                available.httpStatus(), available.seats(), available.bookings()));
    }

    private ReservationObservation assertDepartureDenial(long trip, String token) throws Exception {
        var denied = mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + token)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"tripId":%d,"passengerName":"Passenger","passengerPhone":"0901234567","quantity":1}
                                """.formatted(trip)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_ERROR"))
                .andExpect(jsonPath("$.message").value("Request cannot be processed"))
                .andReturn();
        assertThat(denied.getResolvedException()).isInstanceOf(BusinessException.class)
                .hasMessage("Trip is no longer open for booking");
        var observation = reservationState(trip, denied.getResponse().getStatus());
        assertThat(observation).isEqualTo(new ReservationObservation(400, 4, 0));
        return observation;
    }

    private ReservationObservation reservationState(long trip, int httpStatus) {
        int seats = jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, trip);
        long bookings = jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, trip);
        return new ReservationObservation(httpStatus, seats, bookings);
    }

    private record ReservationObservation(int httpStatus, int seats, long bookings) { }

    @Test
    @Order(9)
    void adminCancelRacingWithBookingNeverLeavesConfirmedBookingOnCancelledTrip() throws Exception {
        String userToken = jwt.issue(userId).value();
        String adminToken = jwt.issue(adminId).value();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                // Booking does more work per request than cancel; staggering the cancel start lets
                // both orders (booking first, cancel first) happen across the rounds.
                long cancelDelayMillis = round % 5;
                Long trip = insertTrip(NOW.plusDays(2).plusMinutes(round), 4, "SCHEDULED");
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> booking = pool.submit(() -> {
                    start.await();
                    return mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + userToken)
                                    .contentType(APPLICATION_JSON)
                                    .content("""
                                            {"tripId":%d,"passengerName":"Racer","passengerPhone":"0901234567","quantity":1}
                                            """.formatted(trip)))
                            .andReturn().getResponse().getStatus();
                });
                Future<Integer> cancel = pool.submit(() -> {
                    start.await();
                    Thread.sleep(cancelDelayMillis);
                    return mvc.perform(delete("/api/admin/trips/" + trip)
                                    .header("Authorization", "Bearer " + adminToken))
                            .andReturn().getResponse().getStatus();
                });
                start.countDown();

                assertThat(booking.get(20, TimeUnit.SECONDS)).as("booking status, round %d", round).isLessThan(500);
                assertThat(cancel.get(20, TimeUnit.SECONDS)).as("cancel status, round %d", round).isLessThan(500);

                String tripStatus = jdbc.queryForObject("SELECT status FROM trips WHERE id = ?", String.class, trip);
                Integer seats = jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, trip);
                Long confirmed = jdbc.queryForObject(
                        "SELECT count(*) FROM bookings WHERE trip_id = ? AND status = 'CONFIRMED'", Long.class, trip);
                if ("CANCELLED".equals(tripStatus)) {
                    assertThat(confirmed).as("confirmed bookings on cancelled trip, round %d", round).isZero();
                    assertThat(seats).as("seats of cancelled trip, round %d", round).isEqualTo(4);
                } else {
                    assertThat(tripStatus).as("trip status, round %d", round).isEqualTo("SCHEDULED");
                    assertThat(seats).as("seats of scheduled trip, round %d", round).isEqualTo(4 - confirmed.intValue());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(10)
    void releaseSeatsNeverExceedsVehicleCapacity() {
        // Seeded trip: 4 available seats on a vehicle with seat_capacity 10.
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        Boolean released2 = tx.execute(status -> tripRepository.releaseSeats(tripId, 2));
        assertThat(released2).isTrue();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(6);

        Boolean released5 = tx.execute(status -> tripRepository.releaseSeats(tripId, 5));
        assertThat(released5).isFalse();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(6);

        Boolean released4 = tx.execute(status -> tripRepository.releaseSeats(tripId, 4));
        assertThat(released4).isTrue();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(10);
    }

    private java.util.List<Long> tripIds(MvcResult result) throws Exception {
        TripResponse[] trips = json.treeToValue(json.readTree(result.getResponse().getContentAsString()).get("content"),
                TripResponse[].class);
        return java.util.Arrays.stream(trips).map(TripResponse::id).toList();
    }

    private Long roleId(String name) {
        return jdbc.queryForObject("SELECT id FROM roles WHERE name = ?", Long.class, name);
    }

    private Long insertUser(String email, Long roleId) {
        return jdbc.queryForObject("""
                INSERT INTO users (full_name, email, password, phone, role_id, status, email_verified)
                VALUES (?, ?, 'test-hash', '0900000000', ?, 'ACTIVE', TRUE) RETURNING id
                """, Long.class, email, email, roleId);
    }

    private Long insertLocation(String name) {
        return jdbc.queryForObject("""
                INSERT INTO locations (name, province, address)
                VALUES (?, 'Test Province', ?) RETURNING id
                """, Long.class, name, name + " address");
    }

    private Long insertTrip(LocalDateTime departure, int seats, String status) {
        return jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, routeId, vehicleId, departure, departure.plusHours(2),
                new BigDecimal("150000.00"), seats, status);
    }
}
