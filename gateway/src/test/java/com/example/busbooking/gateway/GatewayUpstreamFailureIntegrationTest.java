package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.JSON;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertEdgeResponseHeaders;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.reactor.netty.autoconfigure.NettyServerProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@ExtendWith(OutputCaptureExtension.class)
class GatewayUpstreamFailureIntegrationTest {

    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
    }

    @LocalServerPort int port;
    @Autowired HttpClientProperties httpClientProperties;
    @Autowired NettyServerProperties nettyServerProperties;
    @Value("${gateway.upstream-read-idle-timeout}") Duration upstreamReadIdleTimeout;

    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub.reset();
        http = new GatewayHttp(port);
    }

    /**
     * Connect failure. The stub here never served a request, so the gateway's pool cannot hold a
     * keep-alive connection to it that would turn the refused connect into a different failure.
     */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
    class BackendDown {

        static final StubBackend deadStub = StubBackend.start();

        @DynamicPropertySource
        static void deadBackend(DynamicPropertyRegistry registry) {
            String uri = deadStub.uri();
            deadStub.stop();
            registry.add("gateway.backend-uri", () -> uri);
        }

        @LocalServerPort int downPort;

        @Test
        void backendDownIs503Json() {
            HttpResponse<String> response = new GatewayHttp(downPort).get("/api/trips");

            assertGatewayError(response.statusCode(), headers(response), response.body(),
                    503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable", "/api/trips");
            assertThat(response.headers().allValues("Retry-After")).containsExactly("1");
            assertNoInternals(response);
        }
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
        // The route's 3 s metadata wins over the 10 s global fallback.
        assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(2900)).isLessThan(Duration.ofMillis(4500));
    }

    @Test
    void timeoutsAndPoolLimitsAreBound() {
        assertThat(httpClientProperties.getConnectTimeout()).isEqualTo(1000);
        assertThat(httpClientProperties.getResponseTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(httpClientProperties.getPool().getMaxIdleTime()).isEqualTo(Duration.ofSeconds(15));
        assertThat(httpClientProperties.getPool().getMaxLifeTime()).isEqualTo(Duration.ofMinutes(5));
        assertThat(nettyServerProperties.getIdleTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(upstreamReadIdleTimeout).isEqualTo(Duration.ofSeconds(30));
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
    void backendDroppingTheConnectionIs502LoggedWithoutStackTrace(CapturedOutput output) {
        stub.respond("POST", "/api/bookings", StubResponse.dropConnection());
        int mark = output.getAll().length();

        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Content-Type", "application/json")
                .header("Authorization", TestJwt.bearer())
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                502, "UPSTREAM_ERROR", "Service returned an invalid response", "/api/bookings");
        assertThat(response.headers().allValues("Retry-After")).isEmpty();
        assertThat(stub.requests()).as("not retried").hasSize(1);
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            String logged = output.getAll().substring(mark);
            assertThat(logged.lines().filter(line -> line.contains("PrematureCloseException")))
                    .singleElement().satisfies(line -> assertThat(line)
                            .contains("WARN", "GatewayErrorHandler", "requestId=" + requestId));
            assertThat(logged.lines().filter(line -> line.contains("AccessLogFilter") && line.contains(requestId)))
                    .singleElement().satisfies(line -> assertThat(line).contains("WARN", "reason=UPSTREAM_ERROR"));
            assertThat(logged).doesNotContain("\tat ");
            // The only ERROR tolerated is Netty's one-time macOS DNS notice on the first upstream call.
            assertThat(logged.lines().filter(line -> line.contains(" ERROR "))
                    .filter(line -> !line.contains("MacOSDnsServerAddressStreamProvider"))).isEmpty();
        });
    }

    @Test
    void gatewayErrorAfterBackendHeadersDropsTheBackendHeaders() {
        stub.respond("GET", "/api/trips/1", StubResponse.json(200, "{\"never\":\"sent\"}")
                .withHeader("Set-Cookie", "session=abc")
                .withHeader("Content-Encoding", "gzip")
                .withHeader("ETag", "\"v1\"")
                .withHeader("Location", "http://127.0.0.1:" + stub.port() + "/internal")
                .droppedAfterHeaders());

        HttpResponse<String> response = http.get("/api/trips/1");

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                502, "UPSTREAM_ERROR", "Service returned an invalid response", "/api/trips/1");
        for (String backendHeader : List.of("Set-Cookie", "Content-Encoding", "ETag", "Location")) {
            assertThat(response.headers().allValues(backendHeader)).as(backendHeader).isEmpty();
        }
        assertEdgeResponseHeaders(headers(response));
    }

    @Test
    void clientAbortIsLoggedAs499(CapturedOutput output) throws IOException {
        stub.respond("GET", "/api/trips/7", StubResponse.json(200, "{}").withDelay(Duration.ofMillis(1500)));

        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.getOutputStream().write("GET /api/trips/7 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !stub.requests().isEmpty());
        }

        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(output.getAll().lines()
                .filter(line -> line.contains("AccessLogFilter") && line.contains("path=/api/trips/7 ")))
                .singleElement().satisfies(line -> assertThat(line)
                        .contains("INFO", "route=catalog-read", "status=499", "reason=CLIENT_ABORT")));
    }

    @Test
    void gatewayErrorBodiesNeverLeakInternals() {
        stub.respond("GET", "/api/trips/1", StubResponse.json(200, "{}").withDelay(Duration.ofSeconds(5)));
        stub.respond("GET", "/api/trips/2", StubResponse.dropConnection());

        HttpResponse<String> timeout = http.get("/api/trips/1");
        HttpResponse<String> upstreamError = http.get("/api/trips/2");

        assertThat(timeout.statusCode()).isEqualTo(504);
        assertThat(upstreamError.statusCode()).isEqualTo(502);
        for (HttpResponse<String> response : List.of(timeout, upstreamError)) {
            assertNoInternals(response);
        }
    }

    /** Upstream body stalls are bounded by a read-idle timeout (lowered to 1 s here to keep the test fast). */
    @Nested
    @TestPropertySource(properties = "gateway.upstream-read-idle-timeout=1s")
    class StalledBody {

        @LocalServerPort int stallPort;

        @Test
        void stalledBackendBodyIsCutAndBothConnectionsAreReleased(CapturedOutput output) throws IOException {
            byte[] body = ("{\"items\":\"" + "z".repeat(4000) + "\"}").getBytes(StandardCharsets.UTF_8);
            stub.respond("GET", "/api/trips/9", new StubResponse(200,
                    Map.of("Content-Type", List.of("application/json")), body, Duration.ZERO)
                    .withBodyStall(Duration.ofSeconds(6)));

            long started = System.nanoTime();
            byte[] received;
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), stallPort)) {
                socket.setSoTimeout(10_000);
                OutputStream out = socket.getOutputStream();
                out.write("GET /api/trips/9 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                InputStream in = socket.getInputStream();
                received = in.readAllBytes(); // returns only when the gateway closes the client connection
            }
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

            String text = new String(received, StandardCharsets.ISO_8859_1);
            assertThat(text).startsWith("HTTP/1.1 200");
            assertThat(received.length).as("the client never gets the whole body")
                    .isLessThan(body.length);
            assertThat(elapsed).isLessThan(Duration.ofSeconds(4));
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(output.getAll().lines()
                    .filter(line -> line.contains("AccessLogFilter") && line.contains("path=/api/trips/9 ")))
                    .singleElement().satisfies(line -> assertThat(line)
                            .contains("WARN", "status=200", "reason=UPSTREAM_TIMEOUT")));
            // That WARN line is the only log of the cut exchange.
            assertThat(output.getAll()).doesNotContain("ReadTimeoutException", "Error finishing response", "\tat ");
        }
    }

    private static void assertNoInternals(HttpResponse<String> response) {
        // The timestamp is dropped so its digits cannot be mistaken for the stub port.
        ObjectNode body = (ObjectNode) JSON.readTree(response.body());
        body.remove("timestamp");
        String text = body.toString().toLowerCase(Locale.ROOT);
        assertThat(text).doesNotContain("localhost", "127.0.0.1", String.valueOf(stub.port()), "exception",
                "reactor", "netty", "connection", "timeout:");
    }

    @AfterAll
    static void stopStub() {
        stub.stop();
    }
}
