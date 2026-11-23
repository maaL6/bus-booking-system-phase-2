package com.example.busbooking.integration;

import com.example.busbooking.business.port.repository.UserRepository;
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
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Trip and booking times are stored as Vietnam wall-clock time in TIMESTAMP (no zone) columns.
 * They must round-trip unchanged whatever the JVM default zone is; CI runs this under both UTC
 * and Asia/Ho_Chi_Minh (the zone used by compose.yaml).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TimeZoneRoundTripIntegrationTest {

    // 2026-10-20 01:00 UTC = 2026-10-20 08:00 in Vietnam.
    @TestBean
    Clock clock;

    static Clock clock() {
        return Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;

    private String suffix;
    private Long userId;
    private Long adminId;
    private Long originId;
    private Long destinationId;
    private Long routeId;
    private Long operatorId;
    private Long vehicleId;

    @BeforeEach
    void seed() {
        suffix = "tz_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        userId = insertUser("user_" + suffix + "@example.com", "USER");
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
                VALUES (?, ?, 'SLEEPER', 10, 'ACTIVE') RETURNING id
                """, Long.class, operatorId, ("Z-" + suffix).toUpperCase().substring(0, 17));
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM bookings WHERE user_id IN (?, ?)", userId, adminId);
        jdbc.update("DELETE FROM trips WHERE route_id = ?", routeId);
        jdbc.update("DELETE FROM vehicles WHERE id = ?", vehicleId);
        jdbc.update("DELETE FROM bus_operators WHERE id = ?", operatorId);
        jdbc.update("DELETE FROM routes WHERE id = ?", routeId);
        jdbc.update("DELETE FROM locations WHERE id IN (?, ?)", originId, destinationId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", userId, adminId);
    }

    @Test
    void tripInsertedWithSqlIsReturnedWithTheSameWallClockTime() throws Exception {
        Long tripId = jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, TIMESTAMP '2026-10-25 08:00:00', TIMESTAMP '2026-10-25 10:30:00', 150000, 10, 'SCHEDULED')
                RETURNING id
                """, Long.class, routeId, vehicleId);

        mvc.perform(get("/api/trips/" + tripId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departureTime").value("2026-10-25T08:00:00"))
                .andExpect(jsonPath("$.arrivalTime").value("2026-10-25T10:30:00"));
        mvc.perform(get("/api/trips").param("originId", originId.toString()).param("departureDate", "2026-10-25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(tripId))
                .andExpect(jsonPath("$.content[0].departureTime").value("2026-10-25T08:00:00"));
    }

    @Test
    void tripCreatedThroughApiIsStoredWithTheSameWallClockTime() throws Exception {
        String body = mvc.perform(post("/api/admin/trips").header("Authorization", bearer(adminId))
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"routeId":%d,"vehicleId":%d,"departureTime":"2026-10-25T08:00:00",
                                 "arrivalTime":"2026-10-25T10:30:00","price":150000}
                                """.formatted(routeId, vehicleId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.departureTime").value("2026-10-25T08:00:00"))
                .andReturn().getResponse().getContentAsString();
        long tripId = json.readTree(body).get("id").asLong();

        assertThat(jdbc.queryForObject("SELECT departure_time::text FROM trips WHERE id = ?", String.class, tripId))
                .isEqualTo("2026-10-25 08:00:00");
        assertThat(jdbc.queryForObject("SELECT arrival_time::text FROM trips WHERE id = ?", String.class, tripId))
                .isEqualTo("2026-10-25 10:30:00");
    }

    @Test
    void departureRulesCompareAgainstStoredVietnamWallClockTime() throws Exception {
        // Fixed clock is 08:00 Vietnam time: 07:55 has departed, 08:05 is still open.
        Long departed = insertTrip(LocalDateTime.of(2026, 10, 20, 7, 55));
        Long open = insertTrip(LocalDateTime.of(2026, 10, 20, 8, 5));

        mvc.perform(get("/api/trips").param("originId", originId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(open));

        mvc.perform(post("/api/bookings").header("Authorization", bearer(userId))
                        .contentType(APPLICATION_JSON).content(bookingBody(departed)))
                .andExpect(status().isBadRequest());
        String created = mvc.perform(post("/api/bookings").header("Authorization", bearer(userId))
                        .contentType(APPLICATION_JSON).content(bookingBody(open)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bookedAt").value("2026-10-20T08:00:00"))
                .andReturn().getResponse().getContentAsString();

        long bookingId = json.readTree(created).get("id").asLong();
        assertThat(jdbc.queryForObject("SELECT booked_at::text FROM bookings WHERE id = ?", String.class, bookingId))
                .isEqualTo("2026-10-20 08:00:00");
    }

    @Test
    void zonedUserTimestampsStillMapToTheCorrectInstant() {
        // The users trigger keeps created_at on UPDATE, so set it at insert time.
        Long zoned = jdbc.queryForObject("""
                INSERT INTO users (full_name, email, password, phone, role_id, status, email_verified, created_at)
                VALUES ('Zoned', ?, 'test-hash', '0900000000', (SELECT id FROM roles WHERE name = 'USER'),
                        'ACTIVE', TRUE, TIMESTAMPTZ '2026-10-20 08:00:00+07')
                RETURNING id
                """, Long.class, "zoned_" + suffix + "@example.com");
        try {
            assertThat(users.findById(zoned).orElseThrow().getCreatedAt())
                    .isEqualTo(Instant.parse("2026-10-20T01:00:00Z"));
        } finally {
            jdbc.update("DELETE FROM users WHERE id = ?", zoned);
        }
    }

    private String bookingBody(Long tripId) {
        return """
                {"tripId":%d,"passengerName":"Gio VN","passengerPhone":"0901234567","quantity":1}
                """.formatted(tripId);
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

    private Long insertTrip(LocalDateTime departure) {
        return jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, ?, ?, ?, 10, 'SCHEDULED') RETURNING id
                """, Long.class, routeId, vehicleId, departure, departure.plusHours(2), new BigDecimal("150000.00"));
    }
}
