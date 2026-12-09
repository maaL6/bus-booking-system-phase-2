package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.RawHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import com.example.busbooking.gateway.upstream.BackendRegistry;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class BackendFailoverIntegrationTest {

    static final StubBackend stub1 = StubBackend.start();
    static final StubBackend stub2 = StubBackend.start();

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub1::uri);
        registry.add("gateway.backend.uris[0]", stub1::uri);
        registry.add("gateway.backend.uris[1]", stub2::uri);
        registry.add("gateway.backend.unhealthy-cooldown", () -> "5s");
    }

    @LocalServerPort int port;
    @Autowired BackendRegistry registry;
    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub1.reset();
        stub2.reset();
        registry.resetStates();
        http = new GatewayHttp(port);
    }

    @Test
    void distributesGetAcrossBothBackendsAndFailsOverOnConnectionDrop() {
        // First verify traffic spreads across both replicas.
        for (int i = 0; i < 4; i++) {
            assertThat(http.get("/api/trips").statusCode()).isEqualTo(200);
        }
        assertThat(stub1.requests()).hasSize(2);
        assertThat(stub2.requests()).hasSize(2);

        stub1.reset();
        stub2.reset();

        // Simulate stub1 dropping the socket before sending headers (e.g. abrupt shutdown).
        stub1.respond("GET", "/api/trips", StubResponse.dropConnection());

        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = http.get("/api/trips");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("{\"stub\":true}");
        }
        // Only the first probe hit stub1 before cooldown evicted it; stub2 served all 6 requests.
        assertThat(stub1.requests()).hasSizeLessThanOrEqualTo(1);
        assertThat(stub2.requests()).hasSize(6);
    }

    /**
     * With two instances, the request URL is rebased onto whichever instance is chosen. The query must
     * reach both instances byte-for-byte as the client sent it: no 500 for characters such as {@code [},
     * no second round of percent-encoding, {@code +} left alone.
     */
    @ParameterizedTest
    @ValueSource(strings = {"ids[]=1", "filter[from]=HN", "a=%5B1%5D", "q=%C3%A9%E2%82%AC", "q=a+b"})
    void queryStringReachesEveryInstanceUnchanged(String rawQuery) {
        // Round-robin over two instances: two consecutive requests land on stub1 and stub2.
        for (int i = 0; i < 2; i++) {
            RawHttp.Response response = RawHttp.get(port, "/api/trips?" + rawQuery);
            assertThat(response.status()).as("status for ?%s (attempt %d), body %s", rawQuery, i + 1,
                    response.bodyText()).isEqualTo(200);
        }
        assertThat(stub1.onlyRequest().rawPath()).isEqualTo("/api/trips");
        assertThat(stub1.onlyRequest().rawQuery()).isEqualTo(rawQuery);
        assertThat(stub2.onlyRequest().rawPath()).isEqualTo("/api/trips");
        assertThat(stub2.onlyRequest().rawQuery()).isEqualTo(rawQuery);
    }

    @Test
    void backendHttp503IsNeverRetriedOnSecondInstance() {
        stub1.respond("GET", "/api/trips", StubResponse.json(503, "{\"error\":\"SERVICE_BUSY\"}")
                .withHeader("Retry-After", "1"));
        stub2.respond("GET", "/api/trips", StubResponse.json(503, "{\"error\":\"SERVICE_BUSY\"}")
                .withHeader("Retry-After", "1"));

        HttpResponse<String> response = http.get("/api/trips");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(stub1.requests().size() + stub2.requests().size()).isEqualTo(1);
    }

    /**
     * The route timeout applies per attempt, not to the whole request: a replica that dies late (before any
     * header) leaves the next replica a full timeout, so its own 503 SERVICE_BUSY still reaches the client
     * instead of a gateway 504. Here the two attempts take 8 s together, more than catalog-read's 6 s.
     */
    @Test
    void eachGetFailoverAttemptGetsAFullRouteTimeout() {
        // Round robin over two replicas: the request after the priming one starts on the other replica.
        assertThat(http.get("/api/locations").statusCode()).isEqualTo(200);
        StubBackend first = stub1.requests().isEmpty() ? stub1 : stub2;
        StubBackend second = first == stub1 ? stub2 : stub1;
        stub1.reset();
        stub2.reset();
        first.respond("GET", "/api/trips/5", StubResponse.dropConnection().withDelay(Duration.ofSeconds(4)));
        second.respond("GET", "/api/trips/5", StubResponse.json(503, "{\"error\":\"SERVICE_BUSY\"}")
                .withHeader("Retry-After", "1").withDelay(Duration.ofSeconds(4)));

        long started = System.nanoTime();
        HttpResponse<String> response = http.get("/api/trips/5");
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"error\":\"SERVICE_BUSY\"}");
        assertThat(response.headers().allValues("Retry-After")).containsExactly("1");
        assertThat(first.requests()).hasSize(1);
        assertThat(second.requests()).hasSize(1);
        assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(7900));
    }

    @Test
    void postIsNeverRetriedEvenWhenSelectedBackendDropsConnection() {
        stub1.respond("POST", "/api/bookings", StubResponse.dropConnection());
        stub2.respond("POST", "/api/bookings", StubResponse.dropConnection());

        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Content-Type", "application/json")
                .header("Authorization", TestJwt.bearer())
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                502, "UPSTREAM_ERROR", "Service returned an invalid response", "/api/bookings");
        assertThat(stub1.requests().size() + stub2.requests().size()).isEqualTo(1);
    }

    @Test
    void openCircuitFailsFastWith503WithoutWaitingForBackendTimeout() {
        stub1.respond("GET", "/api/trips", StubResponse.dropConnection());
        stub2.respond("GET", "/api/trips", StubResponse.dropConnection());

        // Each GET attempts both instances once; 3 GETs record 3 transport failures per instance,
        // tripping both circuits OPEN.
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> response = http.get("/api/trips");
            assertThat(response.statusCode()).isEqualTo(502);
        }
        int requestsBeforeOpen = stub1.requests().size() + stub2.requests().size();
        assertThat(registry.healthyInstanceCount()).isZero();

        // Subsequent calls fail fast immediately without contacting either backend.
        HttpResponse<String> fastFail = http.get("/api/trips");
        assertGatewayError(fastFail.statusCode(), headers(fastFail), fastFail.body(),
                503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable", "/api/trips");
        assertThat(fastFail.headers().allValues("Retry-After")).containsExactly("1");
        assertThat(stub1.requests().size() + stub2.requests().size()).isEqualTo(requestsBeforeOpen);
    }

    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class ActiveReadinessAndStoppedReplica {

        static final StubBackend healthy = StubBackend.start();
        static final StubBackend shuttingDown = StubBackend.start();

        @DynamicPropertySource
        static void backends(DynamicPropertyRegistry registry) {
            registry.add("gateway.backend-uri", healthy::uri);
            registry.add("gateway.backend.uris[0]", healthy::uri);
            registry.add("gateway.backend.uris[1]", shuttingDown::uri);
            registry.add("gateway.backend.health-check-enabled", () -> "true");
            registry.add("gateway.backend.refresh-interval", () -> "200ms");
            registry.add("gateway.backend.health-check-timeout", () -> "500ms");
        }

        @LocalServerPort int probePort;

        @Test
        void unreadyReplicaIsSkippedByActiveProbeAndStoppedReplicaFailsOver() {
            GatewayHttp probeHttp = new GatewayHttp(probePort);
            shuttingDown.respond("GET", "/actuator/health/readiness",
                    StubResponse.json(503, "{\"status\":\"OUT_OF_SERVICE\"}"));

            // Wait for the readiness probe to mark shuttingDown unready.
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                healthy.reset();
                shuttingDown.reset();
                shuttingDown.respond("GET", "/actuator/health/readiness",
                        StubResponse.json(503, "{\"status\":\"OUT_OF_SERVICE\"}"));
                for (int i = 0; i < 4; i++) {
                    HttpResponse<String> res = probeHttp.send(probeHttp.request("/api/bookings")
                            .header("Content-Type", "application/json")
                            .header("Authorization", TestJwt.bearer())
                            .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
                    assertThat(res.statusCode()).isEqualTo(200);
                }
                assertThat(healthy.requests()).hasSize(4);
                assertThat(shuttingDown.requests().stream()
                        .filter(req -> !req.rawPath().equals("/actuator/health/readiness"))).isEmpty();
            });

            // Mark shuttingDown healthy again, wait for traffic to return, then hard-stop it.
            shuttingDown.respond("GET", "/actuator/health/readiness", StubResponse.json(200, "{\"status\":\"UP\"}"));
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(probeHttp.get("/api/trips").statusCode()).isEqualTo(200);
                assertThat(shuttingDown.requests().stream()
                        .filter(req -> req.rawPath().equals("/api/trips"))).isNotEmpty();
            });

            shuttingDown.stop();
            for (int i = 0; i < 6; i++) {
                assertThat(probeHttp.get("/api/trips").statusCode()).isEqualTo(200);
            }

            // Stopping the remaining backend returns 503 UPSTREAM_UNAVAILABLE.
            healthy.stop();
            HttpResponse<String> allDown = probeHttp.get("/api/trips");
            assertGatewayError(allDown.statusCode(), headers(allDown), allDown.body(),
                    503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable", "/api/trips");
        }

        @AfterAll
        static void stopStubs() {
            healthy.stop();
            shuttingDown.stop();
        }
    }

    @AfterAll
    static void stopStubs() {
        stub1.stop();
        stub2.stop();
    }
}
