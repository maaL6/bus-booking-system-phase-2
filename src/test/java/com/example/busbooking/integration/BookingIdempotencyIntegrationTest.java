package com.example.busbooking.integration;

import com.example.busbooking.api.dto.booking.BookingResponse;
import com.example.busbooking.security.JwtService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BookingIdempotencyIntegrationTest {

    private static final String KEY = "order-7f3a_01";
    private static final String KEY_MESSAGE = "Must be 1-64 characters of letters, digits, '-' or '_'";

    @TestBean
    Clock clock;

    // 2026-10-20 08:00 Vietnam time; the seeded trip departs on 2026-10-25.
    static Clock clock() {
        return Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;

    private final String fixture = "idem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private Long userId;
    private Long otherUserId;
    private Long originId;
    private Long destinationId;
    private Long routeId;
    private Long operatorId;
    private Long vehicleId;
    private Long tripId;

    @BeforeEach
    void seed() {
        Long userRole = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'USER'", Long.class);
        userId = insertUser("user_" + fixture + "@example.com", userRole);
        otherUserId = insertUser("other_" + fixture + "@example.com", userRole);
        originId = insertLocation("Origin " + fixture);
        destinationId = insertLocation("Destination " + fixture);
        routeId = jdbc.queryForObject("""
                INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
                VALUES (?, ?, 120, 'ACTIVE') RETURNING id
                """, Long.class, originId, destinationId);
        operatorId = jdbc.queryForObject("""
                INSERT INTO bus_operators (name, address, phone, email, status)
                VALUES (?, 'Test address', '0900000000', ?, 'ACTIVE') RETURNING id
                """, Long.class, "Operator " + fixture, "operator_" + fixture + "@example.com");
        vehicleId = jdbc.queryForObject("""
                INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
                VALUES (?, ?, 'SLEEPER', 10, 'ACTIVE') RETURNING id
                """, Long.class, operatorId, ("I-" + fixture.substring(5)).toUpperCase());
        tripId = insertTrip(LocalDateTime.of(2026, 10, 25, 8, 0));
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM booking_idempotency WHERE user_id IN (?, ?)", userId, otherUserId);
        jdbc.update("DELETE FROM bookings WHERE user_id IN (?, ?)", userId, otherUserId);
        jdbc.update("DELETE FROM trips WHERE route_id = ?", routeId);
        jdbc.update("DELETE FROM vehicles WHERE id = ?", vehicleId);
        jdbc.update("DELETE FROM bus_operators WHERE id = ?", operatorId);
        jdbc.update("DELETE FROM routes WHERE id = ?", routeId);
        jdbc.update("DELETE FROM locations WHERE id IN (?, ?)", originId, destinationId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", userId, otherUserId);
    }

    @Test
    void sameKeySamePayloadReturnsSameBookingAndReservesOnce() throws Exception {
        BookingResponse first = created(book(userId, KEY, body(1)));
        BookingResponse second = created(book(userId, KEY, body(1)));

        assertThat(second.bookingCode()).isEqualTo(first.bookingCode());
        assertThat(second).isEqualTo(first);
        assertThat(bookingsOfTrip()).isEqualTo(1L);
        assertThat(availableSeats()).isEqualTo(3);
    }

    @Test
    void sameKeyDifferentPayloadIs422() throws Exception {
        created(book(userId, KEY, body(1)));

        book(userId, KEY, body(2))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.error").value("IDEMPOTENCY_KEY_REUSED"))
                .andExpect(jsonPath("$.message").value("Idempotency-Key was already used with a different request"));
        assertThat(availableSeats()).isEqualTo(3);
        assertThat(bookingsOfTrip()).isEqualTo(1L);
        System.out.println("CLASSROOM_EVIDENCE replay_conflict seats_after_conflict=%d bookings_after_conflict=%d".formatted(
                availableSeats(), bookingsOfTrip()));
    }

    @Test
    void concurrentSameKeyCreatesExactlyOneBooking() throws Exception {
        // Test pool is 5 connections; 4 threads keep one spare, so the leader can always commit within lock_timeout.
        int threads = 4;
        String token = token(userId);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + token)
                                    .header("Idempotency-Key", KEY)
                                    .contentType(APPLICATION_JSON).content(body(1)))
                            .andReturn();
                }));
            }
            start.countDown();

            Set<String> codes = new HashSet<>();
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(30, TimeUnit.SECONDS);
                assertThat(result.getResponse().getStatus()).isEqualTo(201);
                codes.add(json.readValue(result.getResponse().getContentAsString(), BookingResponse.class).bookingCode());
            }
            assertThat(codes).hasSize(1);
            assertThat(bookingsOfTrip()).isEqualTo(1L);
            assertThat(availableSeats()).isEqualTo(3);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void replayAfterCancelReturnsCancelledBookingWithoutRebooking() throws Exception {
        BookingResponse first = created(book(userId, KEY, body(1)));
        mvc.perform(delete("/api/bookings/" + first.id()).header("Authorization", "Bearer " + token(userId)))
                .andExpect(status().isOk());

        BookingResponse replay = created(book(userId, KEY, body(1)));

        assertThat(replay.status().name()).isEqualTo("CANCELLED");
        assertThat(replay.bookingCode()).isEqualTo(first.bookingCode());
        assertThat(bookingsOfTrip()).isEqualTo(1L);
        assertThat(availableSeats()).isEqualTo(4);
    }

    @Test
    void sameKeyFromTwoUsersCreatesTwoBookings() throws Exception {
        BookingResponse mine = created(book(userId, KEY, body(1)));
        BookingResponse theirs = created(book(otherUserId, KEY, body(1)));

        assertThat(theirs.bookingCode()).isNotEqualTo(mine.bookingCode());
        assertThat(bookingsOfTrip()).isEqualTo(2L);
        assertThat(availableSeats()).isEqualTo(2);
    }

    @Test
    void failedBookingDoesNotConsumeKey() throws Exception {
        book(userId, KEY, body(5))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("INSUFFICIENT_SEATS"));
        assertThat(idempotencyRows()).isZero();

        created(book(userId, KEY, body(1)));
        assertThat(availableSeats()).isEqualTo(3);
    }

    @Test
    void missingHeaderKeepsOldBehaviour() throws Exception {
        BookingResponse first = created(book(userId, null, body(1)));
        BookingResponse second = created(book(userId, null, body(1)));

        assertThat(second.bookingCode()).isNotEqualTo(first.bookingCode());
        assertThat(bookingsOfTrip()).isEqualTo(2L);
        assertThat(availableSeats()).isEqualTo(2);
        assertThat(idempotencyRows()).isZero();
    }

    @Test
    void malformedKeyIs400() throws Exception {
        // "" is what the server receives both for an empty header and for a whitespace-only one
        // (Tomcat trims header values), so it covers both cases.
        for (String key : List.of("has space", "k".repeat(65), "")) {
            book(userId, key, body(1))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details['Idempotency-Key']").value(KEY_MESSAGE));
        }
        created(book(userId, "k".repeat(64), body(1)));
        assertThat(bookingsOfTrip()).isEqualTo(1L);
        assertThat(availableSeats()).isEqualTo(3);
    }

    @Test
    void oversizedOrMalformedPassengerFieldsAre400() throws Exception {
        String longName = """
                {"tripId":%d,"passengerName":"%s","passengerPhone":"0901234567","quantity":1}
                """.formatted(tripId, "A".repeat(101));
        String badPhone = """
                {"tripId":%d,"passengerName":"A","passengerPhone":"abc","quantity":1}
                """.formatted(tripId);
        String tooMany = body(101);
        for (String[] invalid : new String[][]{{longName, "passengerName"}, {badPhone, "passengerPhone"},
                {tooMany, "quantity"}}) {
            book(userId, null, invalid[0])
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details." + invalid[1]).exists());
        }
        assertThat(bookingsOfTrip()).isZero();
        assertThat(availableSeats()).isEqualTo(4);
    }

    @Test
    void phoneWithCountryCodeIsAccepted() throws Exception {
        book(userId, null, """
                {"tripId":%d,"passengerName":"A","passengerPhone":"+84901234567","quantity":1}
                """.formatted(tripId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.passengerPhone").value("+84901234567"));
    }

    @Test
    void concurrentSameKeyWhereFirstFailsLetsTheOtherBook() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                // Fresh 4-seat trip and key per round; the latch lets either request reach the INSERT first.
                Long trip = insertTrip(LocalDateTime.of(2026, 10, 26, 8, 0).plusMinutes(round));
                String key = "race-fail-" + round;
                MvcResult[] results = race(pool, key, bodyFor(trip, 5), bodyFor(trip, 1));
                MockHttpServletResponse tooMany = results[0].getResponse();
                MockHttpServletResponse one = results[1].getResponse();

                assertThat(tooMany.getStatus()).as("quantity 5 status, round %d", round).isIn(409, 422);
                assertThat(json.readTree(tooMany.getContentAsString()).get("error").asString())
                        .as("quantity 5 error, round %d", round)
                        .isEqualTo(tooMany.getStatus() == 409 ? "INSUFFICIENT_SEATS" : "IDEMPOTENCY_KEY_REUSED");
                assertThat(one.getStatus()).as("quantity 1 status, round %d", round).isEqualTo(201);
                BookingResponse booked = json.readValue(one.getContentAsString(), BookingResponse.class);

                assertThat(jdbc.queryForList("""
                        SELECT id FROM bookings WHERE trip_id = ? AND status = 'CONFIRMED' AND quantity = 1
                        """, Long.class, trip)).as("confirmed bookings, round %d", round).containsExactly(booked.id());
                assertThat(jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, trip))
                        .as("bookings, round %d", round).isEqualTo(1L);
                assertThat(seatsOf(trip)).as("seats, round %d", round).isEqualTo(3);
                assertThat(jdbc.queryForList("""
                        SELECT booking_id FROM booking_idempotency WHERE user_id = ? AND idem_key = ?
                        """, Long.class, userId, key)).as("idempotency row, round %d", round)
                        .containsExactly(booked.id());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentSameKeyDifferentPayloadBooksExactlyOne() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            MvcResult[] results = race(pool, KEY, body(1), body(2));
            int[] quantities = {1, 2};
            int winner = -1;
            for (int i = 0; i < 2; i++) {
                MockHttpServletResponse response = results[i].getResponse();
                assertThat(response.getStatus()).as("quantity %d status", quantities[i]).isIn(201, 422);
                if (response.getStatus() == 201) {
                    assertThat(winner).as("more than one 201").isEqualTo(-1);
                    winner = i;
                } else {
                    assertThat(json.readTree(response.getContentAsString()).get("error").asString())
                            .isEqualTo("IDEMPOTENCY_KEY_REUSED");
                }
            }
            assertThat(winner).as("one request must get 201").isNotEqualTo(-1);
            assertThat(bookingsOfTrip()).isEqualTo(1L);
            assertThat(availableSeats()).isEqualTo(4 - quantities[winner]);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Sends two bookings for {@code userId} with the same key, released together; results in argument order. */
    private MvcResult[] race(ExecutorService pool, String key, String firstBody, String secondBody) throws Exception {
        String token = token(userId);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> futures = new ArrayList<>();
        for (String body : List.of(firstBody, secondBody)) {
            futures.add(pool.submit(() -> {
                start.await();
                return mvc.perform(post("/api/bookings").header("Authorization", "Bearer " + token)
                                .header("Idempotency-Key", key)
                                .contentType(APPLICATION_JSON).content(body))
                        .andReturn();
            }));
        }
        start.countDown();
        return new MvcResult[]{futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS)};
    }

    private ResultActions book(Long user, String key, String body) throws Exception {
        var request = post("/api/bookings").header("Authorization", "Bearer " + token(user))
                .contentType(APPLICATION_JSON).content(body);
        if (key != null) request.header("Idempotency-Key", key);
        return mvc.perform(request);
    }

    private BookingResponse created(ResultActions actions) throws Exception {
        MvcResult result = actions.andExpect(status().isCreated()).andReturn();
        return json.readValue(result.getResponse().getContentAsString(), BookingResponse.class);
    }

    private String body(int quantity) {
        return bodyFor(tripId, quantity);
    }

    private String bodyFor(Long trip, int quantity) {
        return """
                {"tripId":%d,"passengerName":"Nguyen Van A","passengerPhone":"0901234567","quantity":%d}
                """.formatted(trip, quantity);
    }

    private String token(Long user) {
        return jwt.issue(user).value();
    }

    private Integer availableSeats() {
        return seatsOf(tripId);
    }

    private Integer seatsOf(Long trip) {
        return jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, trip);
    }

    private Long insertTrip(LocalDateTime departure) {
        return jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, ?, ?, ?, 4, 'SCHEDULED') RETURNING id
                """, Long.class, routeId, vehicleId, departure, departure.plusHours(2), new BigDecimal("150000.00"));
    }

    private Long bookingsOfTrip() {
        return jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, tripId);
    }

    private Long idempotencyRows() {
        return jdbc.queryForObject("SELECT count(*) FROM booking_idempotency WHERE user_id IN (?, ?)",
                Long.class, userId, otherUserId);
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
}
