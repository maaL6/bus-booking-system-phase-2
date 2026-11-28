package com.example.busbooking.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.TcpProxy;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Redis was reachable and goes away while the gateway holds its connection (crash, restart, network
 * cut): Lettuce reconnects in the background, and meanwhile every rate-limited request must fail open
 * at once instead of queueing its command until the Redis timeout. The Redis-down class covers a
 * Redis that was never reachable; this one needs a real Redis first, behind a proxy the test cuts.
 */
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "gateway.rate-limit.enabled=true",
        // Long on purpose: a request that waited for the timeout could not pass for a fast fail-open.
        "spring.data.redis.timeout=2000ms"})
class EdgeRateLimitRedisLostIntegrationTest {

    static final GenericContainer<?> redis = startRedis();
    static final TcpProxy proxy = TcpProxy.start(redis.getHost(), redis.getMappedPort(6379));
    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", proxy::port);
    }

    /**
     * Started once and left to Testcontainers' reaper when the JVM exits: stopping it in an
     * {@code @AfterAll} would cut the connection before the context closes, and Lettuce would log
     * errors for reconnect attempts into its shut-down event loops.
     */
    static GenericContainer<?> startRedis() {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("redis:7.4")).withExposedPorts(6379);
        container.start();
        return container;
    }

    @LocalServerPort int port;
    @Autowired LettuceConnectionFactory connectionFactory;

    @Test
    void lettuceRejectsCommandsWhileDisconnectedAndKeepsBootsOptions() {
        ClientOptions options = connectionFactory.getClientConfiguration().getClientOptions().orElseThrow();

        assertThat(options.getDisconnectedBehavior()).isEqualTo(DisconnectedBehavior.REJECT_COMMANDS);
        assertThat(options.isAutoReconnect()).isTrue();
        // Set by Spring Boot from spring.data.redis.connect-timeout and kept by the gateway's customizer.
        assertThat(options.getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(options.getTimeoutOptions().isTimeoutCommands()).isTrue();
        assertThat(connectionFactory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(2000));
    }

    @Test
    void requestsFailOpenAtOnceOnceTheRedisConnectionIsLost(CapturedOutput output) {
        stub.reset();
        GatewayHttp http = new GatewayHttp(port);

        // The limiter really talks to Redis through the proxy before the cut.
        assertThat(http.get("/api/trips").statusCode()).isEqualTo(200);
        assertThat(proxy.acceptedConnections()).isPositive();
        assertThat(output.getOut()).doesNotContain("fail-open");

        proxy.cut();
        // The first request after the cut may still race the client noticing the closed connection.
        assertThat(http.get("/api/trips").statusCode()).isEqualTo(200);

        for (int i = 1; i <= 5; i++) {
            long started = System.nanoTime();
            int status = http.get("/api/trips").statusCode();
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(status).as("request %d", i).isEqualTo(200);
            // Buffered until the 2000 ms timeout without the fix; rejected immediately with it.
            assertThat(took).as("request %d after the cut", i).isLessThan(Duration.ofMillis(500));
        }
        assertThat(output.getOut()).contains("fail-open", "route=catalog-read");
        assertThat(stub.requests()).hasSize(7);

        // Lettuce still reconnects in the background: once Redis is back, the limiter uses it again.
        // (This also leaves no reconnect attempt pending when the context closes.)
        proxy.resume();
        Awaitility.await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    assertThat(http.get("/api/trips").statusCode()).isEqualTo(200);
                    assertThat(output.getOut()).contains("Rate limiter Redis recovered");
                });
    }
}
