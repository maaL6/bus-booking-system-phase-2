package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.TestJwt;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * The {@code EdgeRateLimit} limits of every route against a real Redis. All requests come from
 * 127.0.0.1, so each test starts from an empty Redis. The context is closed with the class, before
 * its Redis container stops, so Lettuce never sees the container go away.
 */
@Testcontainers
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "gateway.rate-limit.enabled=true",
        "gateway.cors.allowed-origins=" + EdgeRateLimitIntegrationTest.ALLOWED_ORIGIN,
        // The optional docs route is limited like the catalog.
        "gateway.docs-enabled=true",
        // Generous, so a cold connection never turns into a fail-open that would hide a real bug.
        "spring.data.redis.timeout=2000ms"})
class EdgeRateLimitIntegrationTest {

    static final String RATE_LIMITED_MESSAGE = "Too many requests; please try again later";
    static final String ALLOWED_ORIGIN = "https://app.example";

    @Container
    @ServiceConnection
    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4"))
            .withExposedPorts(6379);

    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
    }

    @LocalServerPort int port;

    GatewayHttp http;

    @BeforeEach
    void setUp() throws Exception {
        stub.reset();
        http = new GatewayHttp(port);
        assertThat(redisCli("FLUSHALL").getStdout()).contains("OK");
    }

    static ExecResult redisCli(String... command) throws Exception {
        String[] full = new String[command.length + 1];
        full[0] = "redis-cli";
        System.arraycopy(command, 0, full, 1, command.length);
        return redis.execInContainer(full);
    }

    static String bearer(String subject) {
        Instant now = Instant.now();
        return "Bearer " + TestJwt.token(subject, now.minusSeconds(60), now.plusSeconds(3600));
    }

    HttpResponse<String> postJson(String path) {
        return http.json("POST", path, "{}");
    }

    HttpResponse<String> createBooking(String subject) {
        return http.send(http.request("/api/bookings")
                .header("Authorization", bearer(subject))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build());
    }

    static void assertNoRateLimitHeaders(HttpResponse<?> response) {
        assertThat(response.headers().map().keySet())
                .noneMatch(name -> name.toLowerCase(java.util.Locale.ROOT).startsWith("x-ratelimit"));
    }

    static void assertRateLimited(HttpResponse<String> response, String path, String retryAfter) {
        assertGatewayError(response.statusCode(), headers(response), response.body(), 429, "RATE_LIMITED",
                RATE_LIMITED_MESSAGE, path);
        assertThat(response.headers().allValues("Retry-After")).containsExactly(retryAfter);
        assertNoRateLimitHeaders(response);
    }

    /**
     * Responses of a burst of requests sent concurrently, all released at once, and the time {@code T}
     * from the release to the last response.
     *
     * <p>The bucket refills on Redis {@code TIME} seconds, so while a burst lasts {@code T} the script
     * sees at most {@code floor(T) + 1} second boundaries: a route with capacity {@code C}, rate
     * {@code R} and cost {@code K} can let through at most {@code floor((C + (floor(T) + 1) * R) / K)}
     * requests. Asserting against that bound, instead of "request quota+1 is a 429", keeps the tests
     * independent of how fast the client is.
     */
    record Burst(List<HttpResponse<String>> responses, Duration elapsed) {

        long count(int status) {
            return responses.stream().filter(response -> response.statusCode() == status).count();
        }

        HttpResponse<String> firstWith(int status) {
            return responses.stream().filter(response -> response.statusCode() == status).findFirst().orElseThrow();
        }

        /** Most requests the bucket can allow during this burst (see the class comment of Burst). */
        long maxAllowed(long capacity, int rate, int cost) {
            return (capacity + (elapsed.toSeconds() + 1) * rate) / cost;
        }
    }

    Burst burst(int count, Supplier<HttpRequest> request) {
        ExecutorService clients = Executors.newFixedThreadPool(Math.min(count, 50));
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                HttpRequest built = request.get();
                futures.add(clients.submit(() -> {
                    start.await();
                    return http.send(built);
                }));
            }
            long started = System.nanoTime();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return new Burst(responses, Duration.ofNanos(System.nanoTime() - started));
        }
        catch (Exception ex) {
            throw new IllegalStateException("burst failed", ex);
        }
        finally {
            clients.shutdownNow();
        }
    }

    HttpRequest loginRequest(String origin) {
        HttpRequest.Builder builder = http.request("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"));
        if (origin != null) {
            builder.header("Origin", origin);
        }
        return builder.build();
    }

    HttpRequest postJsonRequest(String path) {
        return http.request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
    }

    HttpRequest bookingRequest(String subject) {
        return http.request("/api/bookings")
                .header("Authorization", bearer(subject))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
    }

    /**
     * Checks a burst against one bucket that started full: at least {@code quota} requests passed, no
     * more than the bucket can refill during the burst, every other one is the gateway's 429, and at
     * least one was refused. Fails with an explicit message when the burst was so slow that the bound
     * would allow every request, rather than with a misleading assertion.
     */
    static void assertBucket(Burst burst, String path, int quota, long capacity, int rate, int cost,
                             String retryAfter) {
        long sent = burst.responses().size();
        long allowed = burst.count(200);
        long max = burst.maxAllowed(capacity, rate, cost);
        if (max >= sent) {
            throw new AssertionError("runner too slow for this test to be meaningful: " + sent + " requests to "
                    + path + " took " + burst.elapsed().toMillis() + " ms, so the bucket may legitimately allow all");
        }
        assertThat(allowed).as("allowed on %s (burst of %d in %d ms)", path, sent, burst.elapsed().toMillis())
                .isBetween((long) quota, max);
        assertThat(allowed + burst.count(429)).as("every response is 200 or 429").isEqualTo(sent);
        assertRateLimited(burst.firstWith(429), path, retryAfter);
    }

    @ParameterizedTest
    @CsvSource({
            "/api/auth/register, 5, 12",
            "/api/auth/login, 10, 6",
            "/api/auth/verify-email, 20, 3",
            "/api/auth/resend-verification, 5, 12"})
    void authRoutesAllowTheirPerMinuteQuotaThenAnswer429(String path, int quota, String retryAfter) {
        // Every auth route: burst 60, 1 token/s, quota = 60 / cost, Retry-After = cost.
        int cost = Integer.parseInt(retryAfter);
        Burst burst = burst(quota + 5, () -> postJsonRequest(path));

        assertBucket(burst, path, quota, 60, 1, cost, retryAfter);
        assertThat(stub.requests()).hasSize((int) burst.count(200));
    }

    @Test
    void catalogAllowsABurstOf40ThenLimits() {
        assertBurstOf40Then20PerSecond("/api/trips");
    }

    @Test
    void docsRouteIsLimitedLikeTheCatalog() throws Exception {
        assertBurstOf40Then20PerSecond("/v3/api-docs");

        List<String> keys = Arrays.asList(redisCli("--raw", "KEYS", "*").getStdout().strip().split("\n"));
        assertThat(keys).containsExactlyInAnyOrder(
                "request_rate_limiter.{docs.127.0.0.1}.tokens",
                "request_rate_limiter.{docs.127.0.0.1}.timestamp");
    }

    /** 200 concurrent GETs from one address against an {@code ip, 20, 40, 1} bucket. */
    void assertBurstOf40Then20PerSecond(String path) {
        Burst burst = burst(200, () -> http.request(path).GET().build());
        long elapsedCeil = (burst.elapsed().toMillis() + 999) / 1000;
        long bound = 40 + 20 * (elapsedCeil + 1);
        if (bound >= 200) {
            throw new AssertionError("runner too slow for this test to be meaningful: 200 concurrent requests took "
                    + burst.elapsed().toMillis() + " ms, so 20 tokens/s could legitimately allow all of them");
        }
        long allowed = burst.count(200);
        assertThat(allowed).as("allowed of 200 concurrent requests in %d ms (bound %d)",
                burst.elapsed().toMillis(), bound).isGreaterThanOrEqualTo(40).isLessThanOrEqualTo(bound);
        assertThat(burst.count(429)).isGreaterThanOrEqualTo(1);
        assertThat(allowed + burst.count(429)).as("every response is 200 or 429").isEqualTo(200);
        burst.responses().stream().filter(response -> response.statusCode() != 200)
                .forEach(response -> assertRateLimited(response, path, "1"));
        assertThat(stub.requests()).hasSize((int) allowed);
    }

    @Test
    void bookingCreateIsLimitedTo5Per10sPerUser() {
        Burst burst = burst(8, () -> bookingRequest("101"));

        assertBucket(burst, "/api/bookings", 5, 10, 1, 2, "2");
        assertThat(stub.requests()).hasSize((int) burst.count(200));
    }

    @Test
    void usersHaveSeparateBuckets() {
        assertBucket(burst(8, () -> bookingRequest("201")), "/api/bookings", 5, 10, 1, 2, "2");

        // Same client address, another user: a full bucket of its own. Its bucket only fills up with
        // time, so these five pass however slow the client is.
        for (int i = 1; i <= 5; i++) {
            assertThat(createBooking("202").statusCode()).as("user 202 booking %d", i).isEqualTo(200);
        }
    }

    @Test
    void rateLimitedResponseHasTheStandardErrorBodyAndNoRateLimitHeaders() {
        Burst burst = burst(12, () -> loginRequest(null));

        assertBucket(burst, "/api/auth/login", 10, 60, 1, 6, "6");
        burst.responses().forEach(EdgeRateLimitIntegrationTest::assertNoRateLimitHeaders);
    }

    @Test
    void rateLimitedRequestsAreAccessLoggedWithTheirReason(CapturedOutput output) {
        Burst burst = burst(7, () -> postJsonRequest("/api/auth/register"));
        assertBucket(burst, "/api/auth/register", 5, 60, 1, 12, "12");
        String requestId = burst.firstWith(429).headers().firstValue("X-Request-Id").orElseThrow();

        // The access line is written when the exchange completes, which can be after the client has the response.
        Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(output.getOut().lines().filter(line -> line.contains("requestId=" + requestId)))
                        .singleElement().satisfies(line -> assertThat(line).contains("WARN",
                                "method=POST path=/api/auth/register route=auth-register status=429",
                                "reason=RATE_LIMITED").doesNotContain("UPSTREAM")));
    }

    @Test
    void rateLimitedResponseFromAnAllowedOriginKeepsCorsAndExposesRetryAfter() {
        Burst burst = burst(12, () -> loginRequest(ALLOWED_ORIGIN));
        assertBucket(burst, "/api/auth/login", 10, 60, 1, 6, "6");
        HttpResponse<String> limited = burst.firstWith(429);

        assertThat(limited.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ALLOWED_ORIGIN);
        // Browser code can only read Retry-After when it is exposed.
        assertThat(limited.headers().allValues("Access-Control-Expose-Headers").stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .map(value -> value.toLowerCase(java.util.Locale.ROOT)))
                .contains("retry-after");
    }

    @Test
    void preflightsAreAnsweredByCorsAndConsumeNoRateLimitTokens() {
        for (int i = 0; i < 30; i++) {
            HttpResponse<String> preflight = http.send(http.request("/api/auth/login")
                    .header("Origin", ALLOWED_ORIGIN)
                    .header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "content-type")
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .build());
            assertThat(preflight.statusCode()).as("preflight %d", i).isBetween(200, 299);
        }
        assertThat(stub.requests()).isEmpty();

        // The login bucket is untouched: at least the full quota of 10 passes (more only by refill;
        // 30 preflights costing one token each would have left none).
        Burst burst = burst(12, () -> loginRequest(ALLOWED_ORIGIN));
        assertBucket(burst, "/api/auth/login", 10, 60, 1, 6, "6");
        assertThat(stub.requests()).hasSize((int) burst.count(200));
    }

    @Test
    void bucketsRefillAfterTheRetryAfterInterval() throws InterruptedException {
        Burst burst = burst(12, () -> loginRequest(null));
        assertBucket(burst, "/api/auth/login", 10, 60, 1, 6, "6");
        long retryAfter = Long.parseLong(burst.firstWith(429).headers().firstValue("Retry-After").orElseThrow());

        // Whatever is left after the burst (0 to 5 tokens), Retry-After seconds add 6 more.
        Thread.sleep(Duration.ofSeconds(retryAfter).plusMillis(200));

        assertThat(postJson("/api/auth/login").statusCode()).isEqualTo(200);
    }

    @Test
    void rejectedRequestsNeverReachTheBackend() {
        Burst bookings = burst(8, () -> bookingRequest("301"));
        Burst resends = burst(7, () -> postJsonRequest("/api/auth/resend-verification"));

        assertBucket(bookings, "/api/bookings", 5, 10, 1, 2, "2");
        assertBucket(resends, "/api/auth/resend-verification", 5, 60, 1, 12, "12");
        // Exactly the allowed requests reached the backend; none of the 429s did.
        long forwarded = bookings.count(200) + resends.count(200);
        assertThat(stub.requests()).hasSize((int) forwarded);
        assertThat(stub.requests().stream().filter(r -> r.rawPath().equals("/api/bookings")).count())
                .isEqualTo(bookings.count(200));
    }

    @Test
    void redisKeysAreOnePairPerRouteAndClientAndExpire() throws Exception {
        // Forwarding headers and odd paths do not create keys of their own.
        for (String spoofed : List.of("198.51.100.1", "198.51.100.2", "{x}.tokens")) {
            http.send(http.request("/api/auth/login")
                    .header("Content-Type", "application/json")
                    .header("X-Forwarded-For", spoofed)
                    .header("X-Real-IP", spoofed)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build());
        }
        createBooking("401");
        http.get("/api/trips");

        List<String> keys = new ArrayList<>(Arrays.asList(redisCli("--raw", "KEYS", "*").getStdout().strip().split("\n")));
        assertThat(keys).containsExactlyInAnyOrder(
                "request_rate_limiter.{auth-login.127.0.0.1}.tokens",
                "request_rate_limiter.{auth-login.127.0.0.1}.timestamp",
                "request_rate_limiter.{booking-create.401}.tokens",
                "request_rate_limiter.{booking-create.401}.timestamp",
                "request_rate_limiter.{catalog-read.127.0.0.1}.tokens",
                "request_rate_limiter.{catalog-read.127.0.0.1}.timestamp");

        // The script sets a TTL of floor(2 * burstCapacity / replenishRate) seconds on both keys.
        assertThat(ttl("request_rate_limiter.{auth-login.127.0.0.1}.tokens")).isBetween(1L, 120L);
        assertThat(ttl("request_rate_limiter.{booking-create.401}.timestamp")).isBetween(1L, 20L);
        assertThat(ttl("request_rate_limiter.{catalog-read.127.0.0.1}.tokens")).isBetween(1L, 4L);
    }

    static long ttl(String key) throws Exception {
        return Long.parseLong(redisCli("TTL", key).getStdout().strip());
    }

    @Test
    void ipv6ClientsGetOneBucketPerSlash64() throws Exception {
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(java.net.URI.create("http://[::1]:" + port + "/api/trips"))
                    .timeout(Duration.ofSeconds(15)).GET().build());
        }
        catch (IllegalStateException ex) {
            org.junit.jupiter.api.Assumptions.abort("gateway not reachable over IPv6 loopback: " + ex.getCause());
            return;
        }
        assertThat(response.statusCode()).isEqualTo(200);

        // '/' and ':' stay inside the hash tag; the key names remain one pair per route and /64.
        List<String> keys = Arrays.asList(redisCli("--raw", "KEYS", "*").getStdout().strip().split("\n"));
        assertThat(keys).containsExactlyInAnyOrder(
                "request_rate_limiter.{catalog-read.::/64}.tokens",
                "request_rate_limiter.{catalog-read.::/64}.timestamp");
        assertThat(ttl("request_rate_limiter.{catalog-read.::/64}.tokens")).isBetween(1L, 4L);
    }
}
