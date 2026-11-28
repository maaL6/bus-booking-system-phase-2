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

    @ParameterizedTest
    @CsvSource({
            "/api/auth/register, 5, 12",
            "/api/auth/login, 10, 6",
            "/api/auth/verify-email, 20, 3",
            "/api/auth/resend-verification, 5, 12"})
    void authRoutesAllowTheirPerMinuteQuotaThenAnswer429(String path, int quota, String retryAfter) {
        for (int i = 1; i <= quota; i++) {
            HttpResponse<String> response = postJson(path);
            assertThat(response.statusCode()).as("request %d of %d on %s", i, quota, path).isEqualTo(200);
        }
        assertRateLimited(postJson(path), path, retryAfter);
        assertThat(stub.requests()).hasSize(quota);
    }

    @Test
    void catalogAllowsABurstOf40ThenLimits() {
        int ok = 0;
        int limited = 0;
        for (int i = 0; i < 200; i++) {
            HttpResponse<String> response = http.get("/api/trips");
            if (response.statusCode() == 200) {
                ok++;
            }
            else {
                assertRateLimited(response, "/api/trips", "1");
                limited++;
            }
        }
        assertThat(ok).isGreaterThanOrEqualTo(40);
        assertThat(limited).isGreaterThanOrEqualTo(1);
        assertThat(stub.requests()).hasSize(ok);
    }

    @Test
    void bookingCreateIsLimitedTo5Per10sPerUser() {
        for (int i = 1; i <= 5; i++) {
            assertThat(createBooking("101").statusCode()).as("booking %d", i).isEqualTo(200);
        }
        assertRateLimited(createBooking("101"), "/api/bookings", "2");
        assertThat(stub.requests()).hasSize(5);
    }

    @Test
    void usersHaveSeparateBuckets() {
        for (int i = 1; i <= 5; i++) {
            assertThat(createBooking("201").statusCode()).isEqualTo(200);
        }
        assertThat(createBooking("201").statusCode()).isEqualTo(429);

        // Same client address, another user: a full bucket of its own.
        for (int i = 1; i <= 5; i++) {
            assertThat(createBooking("202").statusCode()).as("user 202 booking %d", i).isEqualTo(200);
        }
    }

    @Test
    void rateLimitedResponseHasTheStandardErrorBodyAndNoRateLimitHeaders() {
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> allowed = postJson("/api/auth/login");
            assertThat(allowed.statusCode()).isEqualTo(200);
            assertNoRateLimitHeaders(allowed);
        }
        assertRateLimited(postJson("/api/auth/login"), "/api/auth/login", "6");
    }

    @Test
    void rateLimitedRequestsAreAccessLoggedWithTheirReason(CapturedOutput output) {
        for (int i = 0; i < 5; i++) {
            postJson("/api/auth/register");
        }
        String requestId = postJson("/api/auth/register").headers().firstValue("X-Request-Id").orElseThrow();

        assertThat(output.getOut().lines().filter(line -> line.contains("requestId=" + requestId)))
                .singleElement().satisfies(line -> assertThat(line).contains("WARN",
                        "method=POST path=/api/auth/register route=auth-register status=429", "reason=RATE_LIMITED")
                        .doesNotContain("UPSTREAM"));
    }

    HttpResponse<String> loginFrom(String origin) {
        return http.send(http.request("/api/auth/login")
                .header("Origin", origin)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build());
    }

    @Test
    void rateLimitedResponseFromAnAllowedOriginKeepsCorsAndExposesRetryAfter() {
        for (int i = 0; i < 10; i++) {
            assertThat(loginFrom(ALLOWED_ORIGIN).statusCode()).isEqualTo(200);
        }
        HttpResponse<String> limited = loginFrom(ALLOWED_ORIGIN);

        assertRateLimited(limited, "/api/auth/login", "6");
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

        // The login bucket is untouched: the full quota of 10 is still there.
        for (int i = 1; i <= 10; i++) {
            assertThat(loginFrom(ALLOWED_ORIGIN).statusCode()).as("login %d", i).isEqualTo(200);
        }
        assertThat(loginFrom(ALLOWED_ORIGIN).statusCode()).isEqualTo(429);
        assertThat(stub.requests()).hasSize(10);
    }

    @Test
    void bucketsRefillAfterTheRetryAfterInterval() throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            assertThat(postJson("/api/auth/login").statusCode()).isEqualTo(200);
        }
        HttpResponse<String> limited = postJson("/api/auth/login");
        assertThat(limited.statusCode()).isEqualTo(429);
        long retryAfter = Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow());

        Thread.sleep(Duration.ofSeconds(retryAfter).plusMillis(200));

        assertThat(postJson("/api/auth/login").statusCode()).isEqualTo(200);
    }

    @Test
    void rejectedRequestsNeverReachTheBackend() {
        int forwarded = 0;
        for (int i = 0; i < 7; i++) {
            if (createBooking("301").statusCode() == 200) {
                forwarded++;
            }
            if (postJson("/api/auth/resend-verification").statusCode() == 200) {
                forwarded++;
            }
        }
        assertThat(forwarded).isEqualTo(10);
        assertThat(stub.requests()).hasSize(10);
        assertThat(stub.requests().stream().map(StubBackend.RecordedRequest::rawPath).distinct())
                .containsExactlyInAnyOrder("/api/bookings", "/api/auth/resend-verification");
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
