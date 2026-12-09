package com.example.busbooking.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Guards the invariant between the gateway's per-route response timeouts and the backend's own
 * fail-fast budgets: for every route, {@code metadata.response-timeout > backend worst case + MARGIN_MS}.
 * Otherwise an overloaded backend that is about to answer 503 {@code SERVICE_BUSY} (with
 * {@code Retry-After}) is cut off by the gateway, and the client gets a 504 instead.
 *
 * <p>The backend values are read from the backend's own {@code src/main/resources/application.properties}
 * (the {@code ${ENV:default}} defaults) and from {@code compose.yaml}, so raising a backend budget (or a
 * Compose default) without raising the gateway timeouts fails this test. Values set through environment
 * variables at deploy time are not seen here: see docs/09-api-gateway.md (section 9.2) before raising them.
 *
 * <p>Worst-case model per request (docs/09-api-gateway.md, section 9.2, "Ngân sách timeout"):
 * <ul>
 *   <li>every JDBC connection checkout may wait the full Hikari {@code connection-timeout}; the count per
 *       route includes the JWT filter's user lookup, which runs whenever a Bearer token is sent (even on
 *       public routes);</li>
 *   <li>one statement per request may run up to {@code statement_timeout} (a lock wait is part of the
 *       statement and ends earlier, at {@code lock_timeout}); the first one that times out ends the request
 *       with 503;</li>
 *   <li>Redis app cache calls (principal and data get/set, the after-commit invalidation) may each take
 *       their timeouts before the cache circuit breaker opens;</li>
 *   <li>login and register wait at most the BCrypt bulkhead's acquire timeout, then hash once;</li>
 *   <li>booking create/cancel: no deadlock/serialization retry starts later than
 *       {@code booking.transient-retry.max-elapsed-ms} after the first attempt, so the retries add at most
 *       that window on top of one attempt.</li>
 * </ul>
 * Each GET failover attempt (BackendLoadBalancerFilter) gets its own full response timeout, so the
 * invariant is per attempt.
 */
class RouteTimeoutBudgetTest {

    /** Gateway-side slack: network, Tomcat, JSON, GC pauses. */
    static final long MARGIN_MS = 1_000;
    /** CPU time of one BCrypt(10) hash on a busy container, on top of the bulkhead wait. An estimate. */
    static final long BCRYPT_WORK_MS = 1_000;

    /** How much of the model each route can use. Every gateway route must be listed here. */
    record RouteCost(int connectionCheckouts, boolean bcrypt, boolean bookingRetry, boolean bookingAdmission) { }

    static final Map<String, RouteCost> ROUTE_COSTS = Map.ofEntries(
            // JWT user lookup + one read (trip by id, trip search or locations).
            Map.entry("catalog-read", new RouteCost(2, false, false, false)),
            // JWT lookup + existsByEmail + role lookup + the account/outbox transaction.
            Map.entry("auth-register", new RouteCost(4, true, false, false)),
            // JWT lookup + findByEmail.
            Map.entry("auth-login", new RouteCost(2, true, false, false)),
            Map.entry("auth-verify-email", new RouteCost(2, false, false, false)),
            Map.entry("auth-resend-verification", new RouteCost(2, false, false, false)),
            // JWT lookup + the profile read or the booking history.
            Map.entry("self-read", new RouteCost(2, false, false, false)),
            // JWT lookup + profile read + profile update.
            Map.entry("self-update", new RouteCost(3, false, false, false)),
            // JWT lookup + per-trip admission wait + the last booking transaction.
            Map.entry("booking-create", new RouteCost(2, false, true, true)),
            // GET: JWT lookup + read; DELETE (cancel) is retried like create.
            Map.entry("booking-read-cancel", new RouteCost(2, false, true, false)),
            // Role change: JWT lookup + actor + target + the role transaction; other admin calls use fewer.
            Map.entry("admin", new RouteCost(4, false, false, false)),
            // springdoc does not touch the database; only the JWT lookup when a token is sent.
            Map.entry("docs", new RouteCost(1, false, false, false)));

    static Map<String, Long> routeTimeouts;
    static Properties backend;
    static String compose;

    @BeforeAll
    static void load() throws IOException {
        routeTimeouts = gatewayRouteTimeouts();
        routeTimeouts.put("docs", (long) GatewayApplication.DOCS_RESPONSE_TIMEOUT_MS);
        backend = new Properties();
        try (Reader reader = Files.newBufferedReader(repoFile("src/main/resources/application.properties"),
                StandardCharsets.UTF_8)) {
            backend.load(reader);
        }
        compose = Files.readString(repoFile("compose.yaml"));
    }

    @Test
    void everyRouteHasABudget() {
        assertThat(routeTimeouts.keySet()).containsExactlyInAnyOrderElementsOf(ROUTE_COSTS.keySet());
    }

    @Test
    void everyRouteTimeoutExceedsTheBackendWorstCasePlusMargin() {
        List<String> violations = new ArrayList<>();
        routeTimeouts.forEach((route, timeout) -> {
            long worstCase = backendWorstCaseMs(ROUTE_COSTS.get(route));
            if (timeout <= worstCase + MARGIN_MS) {
                violations.add("%s: response-timeout %d ms <= backend worst case %d ms + margin %d ms"
                        .formatted(route, timeout, worstCase, MARGIN_MS));
            }
        });
        assertThat(violations).as("routes whose gateway timeout can cut off a backend 503").isEmpty();
    }

    @Test
    void lockTimeoutEndsBeforeStatementTimeout() {
        // A lock wait must surface as lock_timeout (55P03), never race statement_timeout.
        assertThat(lockTimeoutMs()).isLessThan(statementTimeoutMs());
    }

    @Test
    void composeDefaultsMatchTheBackendDefaults() {
        // compose.yaml repeats the defaults for backend and worker; they must not drift from the budget above.
        assertComposeDefaults("DB_POOL_TIMEOUT_MS", poolTimeoutMs());
        assertComposeDefaults("DB_STATEMENT_TIMEOUT_MS", statementTimeoutMs());
        assertComposeDefaults("DB_LOCK_TIMEOUT_MS", lockTimeoutMs());
        assertComposeDefaults("AUTH_BCRYPT_ACQUIRE_TIMEOUT_MS", backendLong("auth.bcrypt.acquire-timeout-ms"));
        assertComposeDefaults("REDIS_APP_CONNECT_TIMEOUT_MS", backendLong("spring.data.redis.connect-timeout"));
        assertComposeDefaults("REDIS_APP_TIMEOUT_MS", backendLong("spring.data.redis.timeout"));
    }

    static long backendWorstCaseMs(RouteCost cost) {
        long redisConnect = backendLong("spring.data.redis.connect-timeout");
        long redisCommand = backendLong("spring.data.redis.timeout");
        // Cold shared connection (connect + command), principal and data get/set (4 commands), and the
        // after-commit invalidation on its own connection (connect + handshake + command).
        long redis = (redisConnect + redisCommand) + 4 * redisCommand + (redisConnect + 2 * redisCommand);
        long total = cost.connectionCheckouts() * poolTimeoutMs() + statementTimeoutMs() + redis;
        if (cost.bcrypt()) {
            total += backendLong("auth.bcrypt.acquire-timeout-ms") + BCRYPT_WORK_MS;
        }
        if (cost.bookingRetry()) {
            total += backendLong("booking.transient-retry.max-elapsed-ms");
        }
        if (cost.bookingAdmission()) {
            total += backendLong("booking.admission.acquire-timeout-ms");
        }
        return total;
    }

    static long poolTimeoutMs() {
        return backendLong("spring.datasource.hikari.connection-timeout");
    }

    static long statementTimeoutMs() {
        return pgOption("statement_timeout");
    }

    static long lockTimeoutMs() {
        return pgOption("lock_timeout");
    }

    private static long pgOption(String name) {
        String options = backend.getProperty("spring.datasource.hikari.data-source-properties.options");
        assertThat(options).as("backend Hikari options").isNotNull();
        Matcher matcher = Pattern.compile("-c " + name + "=(\\S+)").matcher(options);
        assertThat(matcher.find()).as("%s in %s", name, options).isTrue();
        return Long.parseLong(defaultOf(matcher.group(1)));
    }

    private static long backendLong(String key) {
        String value = backend.getProperty(key);
        assertThat(value).as("backend property %s", key).isNotNull();
        return Long.parseLong(defaultOf(value.strip()));
    }

    /** {@code ${ENV:123}} gives 123, a plain number is returned as is. */
    private static String defaultOf(String value) {
        Matcher placeholder = Pattern.compile("\\$\\{[A-Z0-9_]+:([0-9]+)}").matcher(value);
        return placeholder.matches() ? placeholder.group(1) : value;
    }

    private static void assertComposeDefaults(String variable, long expected) {
        Matcher matcher = Pattern.compile(Pattern.quote(variable) + ": \\$\\{" + Pattern.quote(variable)
                + ":-([0-9]+)}").matcher(compose);
        List<Long> defaults = new ArrayList<>();
        while (matcher.find()) {
            defaults.add(Long.parseLong(matcher.group(1)));
        }
        assertThat(defaults).as("compose.yaml defaults of %s", variable).isNotEmpty().containsOnly(expected);
    }

    private static Map<String, Long> gatewayRouteTimeouts() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("gateway", new ClassPathResource("application.yaml"));
        Map<String, Object> flat = new LinkedHashMap<>();
        for (PropertySource<?> source : sources) {
            for (String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                flat.putIfAbsent(name, source.getProperty(name));
            }
        }
        String prefix = "spring.cloud.gateway.server.webflux.routes[";
        Map<String, Long> timeouts = new LinkedHashMap<>();
        for (int i = 0; flat.containsKey(prefix + i + "].id"); i++) {
            String id = String.valueOf(flat.get(prefix + i + "].id"));
            Object timeout = flat.get(prefix + i + "].metadata.response-timeout");
            assertThat(timeout).as("metadata.response-timeout of route %s", id).isNotNull();
            timeouts.put(id, Long.parseLong(String.valueOf(timeout)));
        }
        assertThat(timeouts).as("routes in application.yaml").isNotEmpty();
        return timeouts;
    }

    /** Surefire runs with the gateway module as working directory; the backend lives one level up. */
    private static Path repoFile(String relative) {
        Path path = Path.of("..").resolve(relative).normalize();
        assertThat(path).as("backend file (run the gateway tests from a full checkout)").exists();
        return path;
    }
}
