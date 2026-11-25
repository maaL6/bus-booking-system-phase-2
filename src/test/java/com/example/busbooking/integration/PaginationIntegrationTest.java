package com.example.busbooking.integration;

import com.example.busbooking.security.JwtService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaginationIntegrationTest {

    // 2026-10-20 01:00 UTC = 08:00 Vietnam time; trip times are Vietnam local.
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 20, 8, 0);

    @TestBean
    Clock clock;

    static Clock clock() {
        return Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;

    private String suffix;
    private Long userId;
    private Long otherUserId;
    private Long adminId;
    private Long originId;
    private Long destinationId;
    private Long routeId;
    private Long operatorId;
    private Long vehicleId;
    /** Bookable trips in the expected search order (departure time, then id). */
    private final List<Long> bookableTrips = new ArrayList<>();

    @BeforeEach
    void seed() {
        suffix = "pg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        userId = insertUser("user_" + suffix + "@example.com", "USER");
        otherUserId = insertUser("other_" + suffix + "@example.com", "USER");
        adminId = insertUser("admin_" + suffix + "@example.com", "ADMIN");
        originId = insertLocation("Origin " + suffix);
        destinationId = insertLocation("Destination " + suffix);
        routeId = jdbc.queryForObject("""
                INSERT INTO routes (origin_id, destination_id, estimated_duration_minutes, status)
                VALUES (?, ?, 120, 'ACTIVE') RETURNING id
                """, Long.class, originId, destinationId);
        operatorId = jdbc.queryForObject("""
                INSERT INTO bus_operators (name, address, phone, email, status)
                VALUES (?, 'Test address', '0900000000', ?, 'ACTIVE') RETURNING id
                """, Long.class, "Operator " + suffix, "operator_" + suffix + "@example.com");
        vehicleId = jdbc.queryForObject("""
                INSERT INTO vehicles (operator_id, license_plate, vehicle_type, seat_capacity, status)
                VALUES (?, ?, 'SLEEPER', 40, 'ACTIVE') RETURNING id
                """, Long.class, operatorId, ("P-" + suffix).toUpperCase().substring(0, 17));

        // Seven bookable trips; three share 09:00 so page boundaries must fall back to id ordering.
        LocalDateTime nine = NOW.plusHours(1);
        for (LocalDateTime departure : new LocalDateTime[]{nine, nine, nine,
                NOW.plusDays(1), NOW.plusDays(2), NOW.plusDays(3), NOW.plusDays(4)}) {
            bookableTrips.add(insertTrip(departure, "SCHEDULED"));
        }
        // Not listed by public search, but visible to admins.
        insertTrip(NOW.minusHours(2), "SCHEDULED");
        insertTrip(NOW.plusDays(5), "CANCELLED");
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM bookings WHERE user_id IN (?, ?, ?)", userId, otherUserId, adminId);
        jdbc.update("DELETE FROM trips WHERE route_id = ?", routeId);
        jdbc.update("DELETE FROM vehicles WHERE id = ?", vehicleId);
        jdbc.update("DELETE FROM bus_operators WHERE id = ?", operatorId);
        jdbc.update("DELETE FROM routes WHERE id = ?", routeId);
        jdbc.update("DELETE FROM locations WHERE id IN (?, ?)", originId, destinationId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)", userId, otherUserId, adminId);
    }

    @Test
    void publicSearchWalksEveryPageInStableOrderWithoutGapsOrDuplicates() throws Exception {
        List<Long> seen = new ArrayList<>();
        int[] expectedSizes = {3, 3, 1};
        for (int page = 0; page < 3; page++) {
            JsonNode body = read(get("/api/trips").param("originId", originId.toString())
                    .param("page", String.valueOf(page)).param("size", "3"));
            assertThat(body.get("page").asInt()).isEqualTo(page);
            assertThat(body.get("size").asInt()).isEqualTo(3);
            assertThat(body.get("totalElements").asLong()).isEqualTo(7);
            assertThat(body.get("totalPages").asInt()).isEqualTo(3);
            assertThat(body.get("hasNext").asBoolean()).isEqualTo(page < 2);
            assertThat(body.get("content").size()).isEqualTo(expectedSizes[page]);
            seen.addAll(ids(body));
        }
        assertThat(seen).containsExactlyElementsOf(bookableTrips);
    }

    @Test
    void publicSearchDefaultsAndPagePastTheEnd() throws Exception {
        JsonNode defaults = read(get("/api/trips").param("originId", originId.toString()));
        assertThat(defaults.get("page").asInt()).isZero();
        assertThat(defaults.get("size").asInt()).isEqualTo(20);
        assertThat(defaults.get("totalPages").asInt()).isEqualTo(1);
        assertThat(defaults.get("hasNext").asBoolean()).isFalse();
        assertThat(ids(defaults)).containsExactlyElementsOf(bookableTrips);

        JsonNode beyond = read(get("/api/trips").param("originId", originId.toString())
                .param("page", "5").param("size", "3"));
        assertThat(beyond.get("content").size()).isZero();
        assertThat(beyond.get("totalElements").asLong()).isEqualTo(7);
        assertThat(beyond.get("hasNext").asBoolean()).isFalse();

        JsonNode none = read(get("/api/trips").param("originId", "999999999"));
        assertThat(none.get("content").size()).isZero();
        assertThat(none.get("totalElements").asLong()).isZero();
        assertThat(none.get("totalPages").asInt()).isZero();
    }

    @Test
    void invalidPagingParametersAreRejectedOnEveryPagedEndpoint() throws Exception {
        String admin = bearer(adminId);
        String user = bearer(userId);
        List<MockHttpServletRequestBuilder> endpoints = List.of(
                get("/api/trips"),
                get("/api/admin/trips").header("Authorization", admin),
                get("/api/admin/bookings").header("Authorization", admin),
                get("/api/users/me/bookings").header("Authorization", user));
        for (MockHttpServletRequestBuilder endpoint : endpoints) {
            mvc.perform(endpoint.param("page", "-1"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details.page").exists());
        }
        for (String size : new String[]{"0", "101"}) {
            mvc.perform(get("/api/trips").param("size", size))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.details.size").exists());
        }
        mvc.perform(get("/api/trips").param("size", "100")).andExpect(status().isOk());
        mvc.perform(get("/api/trips").param("page", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }

    @Test
    void bookingHistoryIsPagedNewestFirstAndOnlyContainsOwnBookings() throws Exception {
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            created.add(book(userId, bookableTrips.get(3 + i % 4)));
        }
        book(otherUserId, bookableTrips.get(3));

        // Every booking shares the fixed clock's bookedAt, so newest-first falls back to id descending.
        List<Long> expected = created.reversed();
        List<Long> seen = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            JsonNode body = read(get("/api/users/me/bookings").header("Authorization", bearer(userId))
                    .param("page", String.valueOf(page)).param("size", "2"));
            assertThat(body.get("totalElements").asLong()).isEqualTo(5);
            assertThat(body.get("totalPages").asInt()).isEqualTo(3);
            seen.addAll(ids(body));
        }
        assertThat(seen).containsExactlyElementsOf(expected);
    }

    @Test
    void adminBookingListCountsOnlyFilteredRows() throws Exception {
        Long trip = bookableTrips.get(4);
        List<Long> onTrip = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            onTrip.add(book(userId, trip));
        }
        book(otherUserId, trip); // Matches trip and status only.
        book(userId, bookableTrips.get(5)); // Matches user and status only.
        Long cancelled = book(userId, trip); // Matches user and trip only.
        mvc.perform(delete("/api/bookings/{id}", cancelled).header("Authorization", bearer(userId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        JsonNode first = read(get("/api/admin/bookings").header("Authorization", bearer(adminId))
                .param("tripId", trip.toString()).param("userId", userId.toString())
                .param("status", "CONFIRMED").param("size", "2"));
        JsonNode second = read(get("/api/admin/bookings").header("Authorization", bearer(adminId))
                .param("tripId", trip.toString()).param("userId", userId.toString())
                .param("status", "CONFIRMED").param("size", "2").param("page", "1"));

        for (JsonNode page : List.of(first, second)) {
            assertThat(page.get("totalElements").asLong()).isEqualTo(3);
            assertThat(page.get("totalPages").asInt()).isEqualTo(2);
            for (JsonNode row : page.get("content")) {
                assertThat(row.get("tripId").asLong()).isEqualTo(trip);
                assertThat(row.get("status").asString()).isEqualTo("CONFIRMED");
            }
        }
        assertThat(first.get("hasNext").asBoolean()).isTrue();
        assertThat(second.get("hasNext").asBoolean()).isFalse();
        List<Long> seen = new ArrayList<>(ids(first));
        seen.addAll(ids(second));
        assertThat(seen).containsExactlyElementsOf(onTrip.reversed());
        for (Long bookingId : seen) {
            assertThat(jdbc.queryForObject("SELECT user_id FROM bookings WHERE id = ?", Long.class, bookingId))
                    .isEqualTo(userId);
        }
    }

    @Test
    void adminTripListPagesTripsInEveryState() throws Exception {
        JsonNode body = read(get("/api/admin/trips").header("Authorization", bearer(adminId))
                .param("routeId", routeId.toString()).param("size", "4"));

        // 7 bookable + 1 departed + 1 cancelled.
        assertThat(body.get("totalElements").asLong()).isEqualTo(9);
        assertThat(body.get("totalPages").asInt()).isEqualTo(3);
        assertThat(body.get("content").size()).isEqualTo(4);

        JsonNode last = read(get("/api/admin/trips").header("Authorization", bearer(adminId))
                .param("routeId", routeId.toString()).param("size", "4").param("page", "2"));
        assertThat(last.get("content").size()).isEqualTo(1);
        assertThat(last.get("content").get(0).get("status").asString()).isEqualTo("CANCELLED");
    }

    private JsonNode read(MockHttpServletRequestBuilder request) throws Exception {
        String body = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("content").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private Long book(Long user, Long trip) throws Exception {
        String body = mvc.perform(post("/api/bookings").header("Authorization", bearer(user))
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"tripId":%d,"passengerName":"Paging","passengerPhone":"0901234567","quantity":1}
                                """.formatted(trip)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("id").asLong();
    }

    private String bearer(Long user) {
        return "Bearer " + jwt.issue(user).value();
    }

    private Long insertUser(String email, String role) {
        return jdbc.queryForObject("""
                INSERT INTO users (full_name, email, password, phone, role_id, status, email_verified)
                VALUES (?, ?, 'test-hash', '0900000000', (SELECT id FROM roles WHERE name = ?), 'ACTIVE', TRUE)
                RETURNING id
                """, Long.class, email, email, role);
    }

    private Long insertLocation(String name) {
        return jdbc.queryForObject("""
                INSERT INTO locations (name, province, address)
                VALUES (?, 'Test Province', ?) RETURNING id
                """, Long.class, name, name + " address");
    }

    private Long insertTrip(LocalDateTime departure, String status) {
        return jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, ?, ?, ?, 40, ?) RETURNING id
                """, Long.class, routeId, vehicleId, departure, departure.plusHours(2),
                new BigDecimal("150000.00"), status);
    }
}
