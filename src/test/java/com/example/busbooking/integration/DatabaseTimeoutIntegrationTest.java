package com.example.busbooking.integration;

import com.example.busbooking.exception.DatabaseBusy;
import com.example.busbooking.security.JwtService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.stereotype.Repository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DatabaseTimeoutIntegrationTest {

    private static final String KEY = "timeout-key-1";

    @TestBean
    Clock clock;

    // 2026-10-20 08:00 Vietnam time; the seeded trip departs on 2026-10-25.
    static Clock clock() {
        return Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    }

    /**
     * Test-only bean: a statement that runs longer than the configured statement_timeout. It is a
     * {@code @Repository} so it gets the same exception translation as the Spring Data repositories
     * (and their fragments such as the trip search) that run the application's heavy queries.
     */
    @Repository
    static class SlowQuery {
        @PersistenceContext
        private EntityManager entityManager;

        @Transactional
        public Object sleepFiveSeconds() {
            return entityManager.createNativeQuery("SELECT pg_sleep(5)").getSingleResult();
        }
    }

    /** Test-only bean: the same statement on a plain bean, without @Repository translation. */
    static class RawSlowQuery {
        @PersistenceContext
        private EntityManager entityManager;

        @Transactional
        public Object sleepFiveSeconds() {
            return entityManager.createNativeQuery("SELECT pg_sleep(5)").getSingleResult();
        }
    }

    @TestConfiguration
    static class SlowQueryConfig {
        @Bean
        SlowQuery slowQuery() {
            return new SlowQuery();
        }

        @Bean
        RawSlowQuery rawSlowQuery() {
            return new RawSlowQuery();
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired DataSource dataSource;
    @Autowired SlowQuery slowQuery;
    @Autowired RawSlowQuery rawSlowQuery;

    private final String fixture = "dbto_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final ExecutorService holder = Executors.newSingleThreadExecutor();
    private Long userId;
    private Long adminId;
    private Long originId;
    private Long destinationId;
    private Long routeId;
    private Long operatorId;
    private Long vehicleId;
    private Long tripId;

    @BeforeEach
    void seed() {
        userId = insertUser("user_" + fixture + "@example.com", "USER");
        adminId = insertUser("admin_" + fixture + "@example.com", "ADMIN");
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
                """, Long.class, operatorId, ("T-" + fixture.substring(5)).toUpperCase());
        LocalDateTime departure = LocalDateTime.of(2026, 10, 25, 8, 0);
        tripId = jdbc.queryForObject("""
                INSERT INTO trips (route_id, vehicle_id, departure_time, arrival_time, price, available_seats, status)
                VALUES (?, ?, ?, ?, ?, 4, 'SCHEDULED') RETURNING id
                """, Long.class, routeId, vehicleId, departure, departure.plusHours(2), new BigDecimal("150000.00"));
    }

    @AfterEach
    void clean() throws Exception {
        holder.shutdownNow();
        holder.awaitTermination(10, TimeUnit.SECONDS);
        jdbc.update("DELETE FROM booking_idempotency WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM bookings WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM trips WHERE route_id = ?", routeId);
        jdbc.update("DELETE FROM vehicles WHERE id = ?", vehicleId);
        jdbc.update("DELETE FROM bus_operators WHERE id = ?", operatorId);
        jdbc.update("DELETE FROM routes WHERE id = ?", routeId);
        jdbc.update("DELETE FROM locations WHERE id IN (?, ?)", originId, destinationId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", userId, adminId);
    }

    @Test
    void connectionsCarryConfiguredTimeouts() {
        assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("2s");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("3s");
        // The connection-init-sql time zone must still apply alongside the startup options.
        assertThat(jdbc.queryForObject("SHOW TimeZone", String.class)).isEqualTo("Asia/Ho_Chi_Minh");
    }

    @Test
    void bookingOnLockedTripFailsFastWith503() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<?> lock = holdInTransaction(release, "SELECT id FROM trips WHERE id = ? FOR UPDATE", tripId);

        long started = System.nanoTime();
        MockHttpServletResponse response = book(null);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        release.countDown();
        lock.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response);
        assertThat(elapsedMs).as("response time (ms)").isLessThan(4000);
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
        assertThat(bookingsOfTrip()).isZero();
    }

    @Test
    void adminCancelOnLockedTripFailsFastWith503() throws Exception {
        // Admin update/cancel lock the trip through a Spring Data repository (SELECT ... FOR UPDATE).
        CountDownLatch release = new CountDownLatch(1);
        Future<?> lock = holdInTransaction(release, "SELECT id FROM trips WHERE id = ? FOR UPDATE", tripId);

        long started = System.nanoTime();
        MockHttpServletResponse response = mvc.perform(delete("/api/admin/trips/" + tripId)
                .header("Authorization", "Bearer " + jwt.issue(adminId).value())).andReturn().getResponse();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        release.countDown();
        lock.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response);
        assertThat(elapsedMs).as("response time (ms)").isLessThan(4000);
        assertThat(jdbc.queryForObject("SELECT status FROM trips WHERE id = ?", String.class, tripId))
                .isEqualTo("SCHEDULED");
    }

    @Test
    void duplicateIdempotencyKeyBehindLongTransactionFailsFastWith503() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<?> first = holdInTransaction(release, """
                INSERT INTO booking_idempotency (user_id, idem_key, request_hash) VALUES (?, ?, ?)
                """, userId, KEY, "0".repeat(64));

        long started = System.nanoTime();
        MockHttpServletResponse response = book(KEY);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        release.countDown();
        first.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response);
        assertThat(elapsedMs).as("response time (ms)").isLessThan(4000);
        assertThat(bookingsOfTrip()).isZero();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_idempotency WHERE user_id = ?",
                Long.class, userId)).isZero();
    }

    @Test
    void slowStatementIsCancelledNotHung() {
        long started = System.nanoTime();
        assertThatThrownBy(slowQuery::sleepFiveSeconds).isInstanceOf(QueryTimeoutException.class);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).as("elapsed (ms)").isLessThan(4000);
    }

    @Test
    void exhaustedPoolFailsFastWith503() throws Exception {
        long started = System.nanoTime();
        MockHttpServletResponse response = withPoolExhausted(() -> mvc.perform(get("/api/trips")).andReturn().getResponse());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertServiceBusy(response);
        assertThat(elapsedMs).as("response time (ms)").isLessThan(5000);
    }

    @Test
    void authenticatedBookingWithExhaustedPoolFailsFastWith503() throws Exception {
        // The JWT filter loads the user from the database before the request reaches a controller,
        // so a busy pool must be answered at the filter boundary too: 503, never 401 or 500.
        String token = jwt.issue(userId).value();
        long started = System.nanoTime();
        MockHttpServletResponse response = withPoolExhausted(() -> mvc.perform(post("/api/bookings")
                .header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON).content(bookingBody()))
                .andReturn().getResponse());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertServiceBusy(response);
        assertThat(response.getContentAsString())
                .contains("\"status\":503").contains("\"path\":\"/api/bookings\"").contains("\"timestamp\"");
        assertThat(elapsedMs).as("response time (ms)").isLessThan(4000);
        assertThat(bookingsOfTrip()).isZero();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
    }

    @Test
    void slowStatementOnRawEntityManagerIsReportedAsBusy() {
        // Adapters such as TripRepositoryAdapter run native SQL on the EntityManager without
        // @Repository exception translation; their timeouts must still count as "database busy".
        long started = System.nanoTime();
        Throwable thrown = catchThrowable(rawSlowQuery::sleepFiveSeconds);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(thrown).isNotNull();
        assertThat(DatabaseBusy.matches(thrown)).as("busy: %s", thrown).isTrue();
        assertThat(elapsedMs).as("elapsed (ms)").isLessThan(4000);
    }

    /** Holds every connection of the test pool (maximum-pool-size 5) while {@code action} runs. */
    private <T> T withPoolExhausted(Callable<T> action) throws Exception {
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) {
                held.add(dataSource.getConnection());
            }
            return action.call();
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    /**
     * Runs {@code sql} in a transaction on another thread and keeps it open (uncommitted) until
     * {@code release} fires or 5 seconds pass, then rolls it back. Returns once the statement has run.
     */
    private Future<?> holdInTransaction(CountDownLatch release, String sql, Object... args) throws Exception {
        CountDownLatch acquired = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Future<?> future = holder.submit(() -> tx.executeWithoutResult(status -> {
            if (sql.strip().startsWith("SELECT")) {
                jdbc.queryForList(sql, args);
            } else {
                jdbc.update(sql, args);
            }
            acquired.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            status.setRollbackOnly();
        }));
        assertThat(acquired.await(5, TimeUnit.SECONDS)).as("holder took the lock").isTrue();
        return future;
    }

    private MockHttpServletResponse book(String key) throws Exception {
        var request = post("/api/bookings").header("Authorization", "Bearer " + jwt.issue(userId).value())
                .contentType(APPLICATION_JSON).content(bookingBody());
        if (key != null) request.header("Idempotency-Key", key);
        return mvc.perform(request).andReturn().getResponse();
    }

    private String bookingBody() {
        return """
                {"tripId":%d,"passengerName":"Nguyen Van A","passengerPhone":"0901234567","quantity":1}
                """.formatted(tripId);
    }

    private void assertServiceBusy(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as("status, body %s", response.getContentAsString()).isEqualTo(503);
        assertThat(response.getContentAsString())
                .contains("\"error\":\"SERVICE_BUSY\"")
                .contains("\"message\":\"Service is busy; retry shortly\"");
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
    }

    private Long bookingsOfTrip() {
        return jdbc.queryForObject("SELECT count(*) FROM bookings WHERE trip_id = ?", Long.class, tripId);
    }

    private Long insertUser(String email, String role) {
        Long roleId = jdbc.queryForObject("SELECT id FROM roles WHERE name = ?", Long.class, role);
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
