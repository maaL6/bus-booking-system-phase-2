package com.example.busbooking.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Redis accepts connections but never answers (overloaded or paused). Spring Data Redis opens its
 * shared connection synchronously under a lock; if that happened on the Netty event loop, concurrent
 * requests would queue behind each other for seconds. They must instead each fail open within the
 * Redis timeout.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "gateway.rate-limit.enabled=true",
        "spring.data.redis.timeout=200ms"})
class EdgeRateLimitRedisHangsIntegrationTest {

    static final StubBackend stub = StubBackend.start();
    /** Completes TCP handshakes from its backlog, never reads or writes. */
    static final ServerSocket silentRedis = listen();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", silentRedis::getLocalPort);
    }

    static ServerSocket listen() {
        try {
            return new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        }
        catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @AfterAll
    static void close() throws IOException {
        silentRedis.close();
    }

    @LocalServerPort int port;

    @Test
    void concurrentRequestsFailOpenWithinTheRedisTimeoutWhenRedisHangs() {
        GatewayHttp http = new GatewayHttp(port);
        // One thread per request, so all 20 are in flight at once whatever the size of the machine.
        ExecutorService clients = Executors.newFixedThreadPool(20);
        try {
            long started = System.nanoTime();
            List<CompletableFuture<Integer>> responses = IntStream.range(0, 20)
                    .mapToObj(i -> CompletableFuture.supplyAsync(() -> http.get("/api/trips").statusCode(), clients))
                    .toList();

            assertThat(responses).allSatisfy(response -> assertThat(response.join()).isEqualTo(200));
            // Serialized behind a blocked event loop, 20 requests take 20 x 200 ms and more.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1500));
            assertThat(stub.requests()).hasSize(20);
        }
        finally {
            clients.shutdownNow();
        }
    }
}
