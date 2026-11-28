package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.JSON;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.ratelimit.EdgeRateLimitGatewayFilterFactory;
import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Rate limiting enabled, but Redis points at a closed port: requests pass (fail-open), the failure is
 * logged without credentials, and the gateway stays healthy. A fresh context per test, so the
 * throttled fail-open warning starts from scratch in each one.
 */
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "gateway.rate-limit.enabled=true",
        "spring.data.redis.timeout=200ms",
        "spring.data.redis.password=" + EdgeRateLimitRedisDownIntegrationTest.PASSWORD})
class EdgeRateLimitRedisDownIntegrationTest {

    static final String PASSWORD = "edge-redis-test-password-7f3a";
    static final int CLOSED_PORT = closedPort();
    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> CLOSED_PORT);
    }

    /** A loopback port nothing listens on: bound once to pick it, then released. */
    static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
        catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;

    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub.reset();
        http = new GatewayHttp(port);
    }

    /**
     * Each refused connection leaves a Lettuce initialization timer (spring.data.redis.timeout)
     * pending. Closing the context before they fire makes Netty log an ERROR per timer into the
     * already terminated event loops, so the context is closed only once they have run.
     */
    @AfterEach
    void letPendingRedisTimersExpire() throws InterruptedException {
        // Do not remove: without it Lettuce logs an ERROR stack trace when the context closes during a pending connect.
        Thread.sleep(500);
    }

    @Test
    void requestsAreServedWhenRedisIsDown() {
        for (int i = 1; i <= 15; i++) {
            long started = System.nanoTime();
            HttpResponse<String> response = http.json("POST", "/api/auth/login", "{}");
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(response.statusCode()).as("login %d", i).isEqualTo(200);
            assertThat(took).as("login %d", i).isLessThan(Duration.ofMillis(1500));
        }
        assertThat(stub.requests()).hasSize(15);
    }

    @Test
    void redisFailureIsLoggedWithoutCredentials(CapturedOutput output) {
        for (int i = 0; i < 15; i++) {
            assertThat(http.json("POST", "/api/auth/login", "{}").statusCode()).isEqualTo(200);
        }

        List<String> warnings = output.getOut().lines()
                .filter(line -> line.contains(EdgeRateLimitGatewayFilterFactory.class.getSimpleName()))
                .toList();
        // Throttled: 15 failing requests produce one warning, not 15.
        assertThat(warnings).singleElement().satisfies(line -> assertThat(line)
                .contains("WARN", "fail-open", "route=auth-login")
                .doesNotContain("127.0.0.1", String.valueOf(CLOSED_PORT), "request_rate_limiter"));
        assertThat(output.getAll()).doesNotContain(PASSWORD);
    }

    @Test
    void redisFailureIsNeverReportedAsAnUpstreamError(CapturedOutput output) {
        // The limiter decides (here: fail-open) before routing, outside the upstream call span, so a
        // Redis error can never become a 502 UPSTREAM_ERROR or a 500.
        for (String path : List.of("/api/auth/login", "/api/auth/register")) {
            HttpResponse<String> response = http.json("POST", path, "{}");
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
            // The access line is written when the exchange completes, possibly after the client has the response.
            Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(output.getOut().lines().filter(line -> line.contains("requestId=" + requestId)))
                            .singleElement().satisfies(line -> assertThat(line).contains("status=200")
                                    .doesNotContain("reason=")));
        }
        assertThat(stub.requests()).hasSize(2);
    }

    @Test
    void healthStaysUpWhenRedisIsDownAndRateLimitingIsEnabled() {
        assertThat(http.json("POST", "/api/auth/login", "{}").statusCode()).isEqualTo(200);

        GatewayHttp management = new GatewayHttp(managementPort);
        for (String path : List.of("/actuator/health", "/actuator/health/readiness", "/actuator/health/liveness")) {
            HttpResponse<String> health = management.get(path);
            assertThat(health.statusCode()).as(path).isEqualTo(200);
            assertThat(JSON.readTree(health.body()).get("status").asString()).as(path).isEqualTo("UP");
        }
    }
}
