package com.example.busbooking.integration;

import com.example.busbooking.exception.DatabaseBusy;
import com.example.busbooking.security.JwtService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class DatabaseTimeoutIntegrationTest {

    private static final String KEY = "timeout-key-1";

    // Each bound leaves about 2 s of slack over the timeout the call waits for (test profile defaults:
    // lock_timeout 1.5 s, statement_timeout 2 s, Hikari connection-timeout 1 s), far below a hang.
    private static final long LOCK_WAIT_BOUND_MS = 3_500;
    private static final long STATEMENT_BOUND_MS = 4_000;
    private static final long POOL_WAIT_BOUND_MS = 3_000;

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

    private static boolean warmedUp;

    @BeforeEach
    void seed() throws Exception {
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
        warmUp();
    }

    /**
     * Pays the one-off cold-start cost (MVC and security wiring, the JIT, the first pooled connections) once,
     * so it cannot eat into the roughly 2 s of headroom the first timed test has over its timeout.
     */
    private void warmUp() throws Exception {
        if (warmedUp) return;
        mvc.perform(get("/api/trips")).andReturn();
        mvc.perform(get("/api/users/me/bookings").header("Authorization", "Bearer " + jwt.issue(userId).value()))
                .andReturn();
        warmedUp = true;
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
    void connectionsCarryConfiguredTimeouts() throws Exception {
        // The defaults are part of the gateway timeout budget (gateway RouteTimeoutBudgetTest).
        String lockTimeout = jdbc.queryForObject("SHOW lock_timeout", String.class);
        String statementTimeout = jdbc.queryForObject("SHOW statement_timeout", String.class);
        assertThat(lockTimeout).isEqualTo("1500ms");
        assertThat(statementTimeout).isEqualTo("2s");
        assertThat(dataSource.unwrap(HikariDataSource.class).getConnectionTimeout()).isEqualTo(1_000);
        // The connection-init-sql time zone must still apply alongside the startup options.
        assertThat(jdbc.queryForObject("SHOW TimeZone", String.class)).isEqualTo("Asia/Ho_Chi_Minh");
        System.out.println("CLASSROOM_EVIDENCE database_budget lock_is_1500_ms=%b statement_is_two_seconds=%b".formatted(
                "1500ms".equals(lockTimeout), "2s".equals(statementTimeout)));
    }

    @Test
    void bookingOnLockedTripFailsFastWith503() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<?> lock = holdInTransaction(release, "SELECT id FROM trips WHERE id = ? FOR UPDATE", tripId);

        Timed<MockHttpServletResponse> response = timed(() -> book(null));
        release.countDown();
        lock.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response.value());
        assertThat(response.ms()).as("response time (ms)").isLessThan(LOCK_WAIT_BOUND_MS);
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
        assertThat(bookingsOfTrip()).isZero();
    }

    @Test
    void adminCancelOnLockedTripFailsFastWith503() throws Exception {
        // Admin update/cancel lock the trip through a Spring Data repository (SELECT ... FOR UPDATE).
        CountDownLatch release = new CountDownLatch(1);
        Future<?> lock = holdInTransaction(release, "SELECT id FROM trips WHERE id = ? FOR UPDATE", tripId);

        String token = jwt.issue(adminId).value();
        Timed<MockHttpServletResponse> response = timed(() -> mvc.perform(delete("/api/admin/trips/" + tripId)
                .header("Authorization", "Bearer " + token)).andReturn().getResponse());
        release.countDown();
        lock.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response.value());
        assertThat(response.ms()).as("response time (ms)").isLessThan(LOCK_WAIT_BOUND_MS);
        assertThat(jdbc.queryForObject("SELECT status FROM trips WHERE id = ?", String.class, tripId))
                .isEqualTo("SCHEDULED");
    }

    @Test
    void duplicateIdempotencyKeyBehindLongTransactionFailsFastWith503() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<?> first = holdInTransaction(release, """
                INSERT INTO booking_idempotency (user_id, idem_key, request_hash) VALUES (?, ?, ?)
                """, userId, KEY, "0".repeat(64));

        Timed<MockHttpServletResponse> response = timed(() -> book(KEY));
        release.countDown();
        first.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response.value());
        assertThat(response.ms()).as("response time (ms)").isLessThan(LOCK_WAIT_BOUND_MS);
        assertThat(bookingsOfTrip()).isZero();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_idempotency WHERE user_id = ?",
                Long.class, userId)).isZero();
    }

    @Test
    void slowStatementIsCancelledNotHung() throws Exception {
        Timed<Throwable> thrown = timed(() -> catchThrowable(slowQuery::sleepFiveSeconds));

        assertThat(thrown.value()).isInstanceOf(QueryTimeoutException.class);
        assertThat(thrown.ms()).as("elapsed (ms)").isLessThan(STATEMENT_BOUND_MS);
    }

    @Test
    void exhaustedPoolFailsFastWith503() throws Exception {
        Timed<MockHttpServletResponse> response =
                withPoolExhausted(() -> mvc.perform(get("/api/trips")).andReturn().getResponse());

        assertServiceBusy(response.value());
        assertThat(response.ms()).as("response time (ms)").isLessThan(POOL_WAIT_BOUND_MS);
    }

    @Test
    void tripDetailWithExhaustedPoolFailsFastWith503() throws Exception {
        // GET /api/trips/{id} reads outside a transaction, so the pool timeout does not arrive as
        // CannotCreateTransactionException but as DataAccessResourceFailureException: still 503, never 500.
        Timed<MockHttpServletResponse> response =
                withPoolExhausted(() -> mvc.perform(get("/api/trips/999999")).andReturn().getResponse());

        assertServiceBusy(response.value());
        assertThat(response.ms()).as("response time (ms)").isLessThan(POOL_WAIT_BOUND_MS);
    }

    @Test
    void authenticatedBookingWithExhaustedPoolFailsFastWith503() throws Exception {
        // The JWT filter loads the user from the database before the request reaches a controller,
        // so a busy pool must be answered at the filter boundary too: 503, never 401 or 500.
        String token = jwt.issue(userId).value();
        Timed<MockHttpServletResponse> response = withPoolExhausted(() -> mvc.perform(post("/api/bookings")
                .header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON).content(bookingBody()))
                .andReturn().getResponse());

        assertServiceBusy(response.value());
        assertThat(response.value().getContentAsString())
                .contains("\"status\":503").contains("\"path\":\"/api/bookings\"").contains("\"timestamp\"");
        assertThat(response.ms()).as("response time (ms)").isLessThan(POOL_WAIT_BOUND_MS);
        assertThat(bookingsOfTrip()).isZero();
        assertThat(jdbc.queryForObject("SELECT available_seats FROM trips WHERE id = ?", Integer.class, tripId))
                .isEqualTo(4);
    }

    @Test
    void slowStatementOnRawEntityManagerIsReportedAsBusy() throws Exception {
        // Adapters such as TripRepositoryAdapter run native SQL on the EntityManager without
        // @Repository exception translation; their timeouts must still count as "database busy".
        Timed<Throwable> thrown = timed(() -> catchThrowable(rawSlowQuery::sleepFiveSeconds));

        assertThat(thrown.value()).isNotNull();
        assertThat(DatabaseBusy.matches(thrown.value())).as("busy: %s", thrown.value()).isTrue();
        assertThat(thrown.ms()).as("elapsed (ms)").isLessThan(STATEMENT_BOUND_MS);
    }

    @Test
    void busyAnsweredByTheHandlerIsLoggedWithoutSqlOrValues(CapturedOutput output) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<?> lock = holdInTransaction(release, "SELECT id FROM trips WHERE id = ? FOR UPDATE", tripId);

        MockHttpServletResponse response = book(null);
        release.countDown();
        lock.get(10, TimeUnit.SECONDS);

        assertServiceBusy(response);
        assertBusyLogged(output.getAll(), "POST /api/bookings", "jakarta.persistence.PessimisticLockException");
    }

    @Test
    void busyAnsweredByTheFilterBoundaryIsLoggedWithoutSqlOrValues(CapturedOutput output) throws Exception {
        String token = jwt.issue(userId).value();
        Timed<MockHttpServletResponse> response = withPoolExhausted(() -> mvc.perform(post("/api/bookings")
                .header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON).content(bookingBody()))
                .andReturn().getResponse());

        assertServiceBusy(response.value());
        assertBusyLogged(output.getAll(), "POST /api/bookings",
                "org.springframework.transaction.CannotCreateTransactionException");
    }

    /** Exactly one WARN for the request: method, path, exception class name; never SQL, values or messages. */
    private void assertBusyLogged(String log, String requestLine, String exceptionClass) {
        // MockMvc's own result printing also echoes the response body, so look at log-framework WARN lines only.
        List<String> warnings = log.lines().filter(line -> line.contains(" WARN ")).toList();
        List<String> busy = warnings.stream().filter(line -> line.contains("SERVICE_BUSY")).toList();
        assertThat(busy).as("SERVICE_BUSY WARN lines in:%n%s", log).hasSize(1);
        assertThat(busy.get(0)).contains(requestLine).contains(exceptionClass);
        assertThat(String.join("\n", warnings)).doesNotContain("pg_sleep").doesNotContain("UPDATE")
                .doesNotContain("SELECT").doesNotContain("INSERT").doesNotContain(fixture).doesNotContain("0901234567");
    }

    /**
     * Holds every connection of the pool while {@code action} runs; only the action is timed, not the
     * opening of the held connections.
     */
    private <T> Timed<T> withPoolExhausted(Callable<T> action) throws Exception {
        int poolSize = dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < poolSize; i++) {
                held.add(dataSource.getConnection());
            }
            return timed(action);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    /**
     * Runs {@code sql} in a transaction on another thread and keeps it open (uncommitted) until
     * {@code release} fires or 10 seconds pass, then rolls it back. Returns once the statement has run.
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
                // A generous cap, so a slow booking cannot outlive the lock and slip through as a 201; the tests
                // release the holder as soon as their assertion has what it needs.
                release.await(10, TimeUnit.SECONDS);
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

    private record Timed<T>(T value, long ms) { }

    /** Runs {@code action} and measures only its own duration. */
    private static <T> Timed<T> timed(Callable<T> action) throws Exception {
        long started = System.nanoTime();
        T value = action.call();
        return new Timed<>(value, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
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
