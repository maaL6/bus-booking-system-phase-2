package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.JSON;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class GatewayUpstreamFailureIntegrationTest {

    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
    }

    @LocalServerPort int port;

    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub.reset();
        http = new GatewayHttp(port);
    }

    @AfterEach
    void restartStub() {
        stub.reset();
    }

    @Test
    void backendDownIs503Json() {
        stub.stop();

        HttpResponse<String> response = http.get("/api/trips");

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable", "/api/trips");
        assertThat(response.headers().allValues("Retry-After")).containsExactly("1");
    }

    @Test
    void slowBackendIs504WithinRouteTimeout() {
        stub.respond("GET", "/api/trips", StubResponse.json(200, "{}").withDelay(Duration.ofSeconds(5)));

        long started = System.nanoTime();
        HttpResponse<String> response = http.get("/api/trips");
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                504, "UPSTREAM_TIMEOUT", "Service did not respond in time", "/api/trips");
        assertThat(response.headers().allValues("Retry-After")).isEmpty();
        assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(2900)).isLessThan(Duration.ofMillis(4500));
    }

    @Test
    void backendErrorsPassThroughUnchangedAndAreNotRetried() {
        stub.respond("GET", "/api/trips", StubResponse.json(503, "{\"error\":\"SERVICE_BUSY\"}")
                .withHeader("Retry-After", "1"));

        HttpResponse<String> response = http.get("/api/trips");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"error\":\"SERVICE_BUSY\"}");
        assertThat(response.headers().allValues("Retry-After")).containsExactly("1");
        assertThat(response.headers().allValues("Cache-Control")).isEmpty();
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void emptyBackendErrorIsNotReplacedByAGatewayBody() {
        stub.respond("GET", "/api/trips/1", new StubResponse(400, Map.of(), new byte[0], Duration.ZERO));

        HttpResponse<String> response = http.get("/api/trips/1");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().allValues("Content-Type")).isEmpty();
        assertThat(response.headers().allValues("X-Request-Id")).hasSize(1);
    }

    @Test
    void failedPostIsNeverRetried() {
        stub.respond("POST", "/api/bookings", StubResponse.json(500, "{\"error\":\"INTERNAL_ERROR\"}"));

        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Content-Type", "application/json")
                .header("Authorization", TestJwt.bearer())
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo("{\"error\":\"INTERNAL_ERROR\"}");
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void gatewayErrorBodiesNeverLeakInternals() {
        stub.respond("GET", "/api/trips/1", StubResponse.json(200, "{}").withDelay(Duration.ofSeconds(5)));
        stub.respond("GET", "/api/trips/2", StubResponse.dropConnection());
        HttpResponse<String> timeout = http.get("/api/trips/1");
        HttpResponse<String> internal = http.get("/api/trips/2");
        int stubPort = stub.port();
        stub.stop();
        HttpResponse<String> unavailable = http.get("/api/trips");

        assertThat(timeout.statusCode()).isEqualTo(504);
        assertGatewayError(internal.statusCode(), headers(internal), internal.body(),
                500, "INTERNAL_ERROR", "An internal error occurred", "/api/trips/2");
        assertThat(unavailable.statusCode()).isEqualTo(503);
        for (HttpResponse<String> response : List.of(timeout, internal, unavailable)) {
            // The timestamp is dropped so its digits cannot be mistaken for the stub port.
            ObjectNode body = (ObjectNode) JSON.readTree(response.body());
            body.remove("timestamp");
            String text = body.toString().toLowerCase(Locale.ROOT);
            assertThat(text).doesNotContain("localhost", "127.0.0.1", String.valueOf(stubPort), "exception",
                    "reactor", "netty", "connection", "timeout:");
        }
    }
}
