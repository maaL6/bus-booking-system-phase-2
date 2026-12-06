package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.JSON;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertEdgeResponseHeaders;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.RawBackend;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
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
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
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
     * Connect failure. The backend port is held by a bound socket that never listens: connecting is
     * refused deterministically, no other listener can take the port, and the gateway's pool cannot
     * hold a keep-alive connection to it.
     */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
    class BackendDown {

        static final Socket reservedPort = reservePort();

        @DynamicPropertySource
        static void deadBackend(DynamicPropertyRegistry registry) {
            registry.add("gateway.backend-uri", () -> "http://127.0.0.1:" + reservedPort.getLocalPort());
        }

        @LocalServerPort int downPort;

        @Test
        void backendDownIs503Json() {
            HttpResponse<String> response = new GatewayHttp(downPort).get("/api/trips");

            assertGatewayError(response.statusCode(), headers(response), response.body(),
                    503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable", "/api/trips");
            assertThat(response.headers().allValues("Retry-After")).containsExactly("1");
            assertNoInternals(response, reservedPort.getLocalPort());
        }

        private static Socket reservePort() {
            try {
                Socket socket = new Socket();
                socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                return socket;
            }
            catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    /** Backend responses that are not valid HTTP, which only a raw socket backend can send. */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
    @ExtendWith(OutputCaptureExtension.class)
    class MalformedBackend {

        static final RawBackend rawBackend = RawBackend.start();

        @DynamicPropertySource
        static void rawBackendUri(DynamicPropertyRegistry registry) {
            registry.add("gateway.backend-uri", rawBackend::uri);
        }

        @LocalServerPort int malformedPort;

        @Test
        void malformedStatusLineIs502(CapturedOutput output) {
            rawBackend.respond("/api/trips/1", "HTPP/9.x 200 OK\r\nContent-Length: 2\r\n\r\n{}");
            assertUpstreamError("/api/trips/1", output);
        }

        @Test
        void overlongBackendHeaderIs502(CapturedOutput output) {
            rawBackend.respond("/api/trips/2",
                    "HTTP/1.1 200 OK\r\nX-Big: " + "b".repeat(20_000) + "\r\nContent-Length: 2\r\n\r\n{}");
            assertUpstreamError("/api/trips/2", output);
        }

        private void assertUpstreamError(String path, CapturedOutput output) {
            int mark = output.getAll().length();
            int before = rawBackend.requestCount();

            HttpResponse<String> response = new GatewayHttp(malformedPort).get(path);

            assertGatewayError(response.statusCode(), headers(response), response.body(),
                    502, "UPSTREAM_ERROR", "Service returned an invalid response", path);
            assertThat(rawBackend.requestCount() - before).isEqualTo(1);
            String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                String logged = output.getAll().substring(mark);
                assertThat(logged.lines().filter(line -> line.contains("Upstream exchange failed")))
                        .singleElement().satisfies(line -> assertThat(line).contains("WARN", requestId));
                assertThat(logged).doesNotContain("\tat ");
                assertThat(logged.lines().filter(line -> line.contains(" ERROR "))
                        .filter(line -> !line.contains("MacOSDnsServerAddressStreamProvider"))).isEmpty();
            });
        }
    }

    /**
     * Headers a CORS filter sets on the response before routing (Access-Control-*, Vary) must survive a
     * gateway error, while headers copied from a failed backend response must not. A test-only filter
     * stands in for the CORS support.
     */
    @Nested
    @Import(GatewayUpstreamFailureIntegrationTest.CorsLikeHeadersFilter.class)
    class WithHeadersSetBeforeRouting {

        @LocalServerPort int corsPort;

        @Test
        void gatewayErrorsKeepAccessControlAndVaryHeaders() {
            GatewayHttp corsHttp = new GatewayHttp(corsPort);
            stub.respond("GET", "/api/trips/3", StubResponse.json(200, "{\"never\":\"sent\"}")
                    .withHeader("Set-Cookie", "session=abc")
                    .withHeader("Content-Encoding", "gzip")
                    .withHeader("ETag", "\"v1\"")
                    .withHeader("Location", "/internal")
                    .droppedAfterHeaders());

            HttpResponse<String> notFound = corsHttp.get("/api/unknown");
            assertThat(notFound.statusCode()).isEqualTo(404);
            HttpResponse<String> tooLarge = corsHttp.send(corsHttp.request("/api/auth/login")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("x".repeat(5000))).build());
            assertThat(tooLarge.statusCode()).isEqualTo(413);
            HttpResponse<String> upstreamError = corsHttp.get("/api/trips/3");
            assertThat(upstreamError.statusCode()).isEqualTo(502);

            for (HttpResponse<String> response : List.of(notFound, tooLarge, upstreamError)) {
                assertThat(response.headers().allValues("Access-Control-Allow-Origin"))
                        .containsExactly("https://app.example.test");
                assertThat(response.headers().allValues("Access-Control-Expose-Headers"))
                        .containsExactly("Retry-After, X-Request-Id");
                assertThat(response.headers().allValues("Vary")).containsExactly("Origin");
                for (String backendHeader : List.of("Set-Cookie", "Content-Encoding", "ETag", "Location")) {
                    assertThat(response.headers().allValues(backendHeader)).as(backendHeader).isEmpty();
                }
                assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
                assertEdgeResponseHeaders(headers(response));
            }
        }
    }

    /** Test-only stand-in for CORS processing: writes its headers straight onto the response before routing. */
    static class CorsLikeHeadersFilter implements WebFilter, Ordered {
        @Override
        public int getOrder() {
            return 0;
        }

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
            HttpHeaders headers = exchange.getResponse().getHeaders();
            headers.set("Access-Control-Allow-Origin", "https://app.example.test");
            headers.set("Access-Control-Expose-Headers", "Retry-After, X-Request-Id");
            headers.set("Vary", "Origin");
            return chain.filter(exchange);
        }
    }

    @Test
    void clientGoingAwayMidResponseIsAClientAbort(CapturedOutput output) throws IOException {
        // The backend body never ends, so the gateway cannot finish the response before the client goes
        // away, whatever the kernel's socket buffers can absorb (a fixed 8 MB body fitted into them on Linux).
        byte[] block = new byte[64 * 1024];
        Arrays.fill(block, (byte) 'q');
        stub.respond("GET", "/api/trips/8", StubResponse.endless("application/octet-stream", block));
        int mark = output.getAll().length();

        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("GET /api/trips/8 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            // Read the response head and some body: the exchange is demonstrably mid-response.
            byte[] received = socket.getInputStream().readNBytes(128 * 1024);
            assertThat(new String(received, 0, 15, StandardCharsets.US_ASCII)).isEqualTo("HTTP/1.1 200 OK");
            socket.setSoLinger(true, 0); // reset instead of a graceful close
        }

        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(output.getAll().substring(mark)
                .lines().filter(line -> line.contains("AccessLogFilter") && line.contains("path=/api/trips/8 ")))
                .singleElement().satisfies(line -> assertThat(line)
                        .contains("INFO", "status=499", "reason=CLIENT_ABORT")));
        // The gateway dropped the upstream exchange too, so the stub stopped writing.
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> stub.endlessInProgress() == 0);
        String logged = output.getAll().substring(mark);
        assertThat(logged).doesNotContain("Upstream exchange failed", "UPSTREAM_ERROR", "\tat ");
        assertThat(logged.lines().filter(line -> line.contains(" ERROR "))
                .filter(line -> !line.contains("MacOSDnsServerAddressStreamProvider"))).isEmpty();
    }

    @Test
    void slowBackendIs504WithinRouteTimeout() {
        stub.respond("GET", "/api/trips", StubResponse.json(200, "{}").withDelay(Duration.ofSeconds(9)));

        long started = System.nanoTime();
        HttpResponse<String> response = http.get("/api/trips");
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                504, "UPSTREAM_TIMEOUT", "Service did not respond in time", "/api/trips");
        assertThat(response.headers().allValues("Retry-After")).isEmpty();
        // The route's 6 s metadata wins over the 10 s global fallback.
        assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(5900)).isLessThan(Duration.ofMillis(7500));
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
    void gatewayErrorAfterBackendHeadersDropsTheBackendHeaders(CapturedOutput output) {
        int mark = output.getAll().length();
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
        // Spring cancels the failed body after passing its error on; that cancel is not a client abort.
        assertAccessLine(output, mark, response, "WARN", "status=502", "reason=UPSTREAM_ERROR");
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
        // Longer than the catalog-read route timeout (6 s).
        stub.respond("GET", "/api/trips/1", StubResponse.json(200, "{}").withDelay(Duration.ofSeconds(8)));
        stub.respond("GET", "/api/trips/2", StubResponse.dropConnection());

        HttpResponse<String> timeout = http.get("/api/trips/1");
        HttpResponse<String> upstreamError = http.get("/api/trips/2");

        assertThat(timeout.statusCode()).isEqualTo(504);
        assertThat(upstreamError.statusCode()).isEqualTo(502);
        for (HttpResponse<String> response : List.of(timeout, upstreamError)) {
            assertNoInternals(response, stub.port());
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
            assertThat(output.getAll().lines().filter(line -> line.contains("path=/api/trips/9 ")))
                    .noneMatch(line -> line.contains("CLIENT_ABORT"));
            // That WARN line is the only log of the cut exchange.
            assertThat(output.getAll()).doesNotContain("ReadTimeoutException", "Error finishing response", "\tat ");
        }

        @Test
        void backendStallingAfterItsHeadersIs504LoggedAsUpstreamTimeout(CapturedOutput output) {
            int mark = output.getAll().length();
            // A one-byte body: the stub sends the headers and "half" of it (nothing), then stalls.
            stub.respond("GET", "/api/trips/10", new StubResponse(200,
                    Map.of("Content-Type", List.of("application/json")), new byte[] {'1'}, Duration.ZERO)
                    .withBodyStall(Duration.ofSeconds(4)));

            HttpResponse<String> response = new GatewayHttp(stallPort).get("/api/trips/10");

            assertGatewayError(response.statusCode(), headers(response), response.body(),
                    504, "UPSTREAM_TIMEOUT", "Service did not respond in time", "/api/trips/10");
            assertAccessLine(output, mark, response, "WARN", "status=504", "reason=UPSTREAM_TIMEOUT");
        }
    }

    /**
     * The request's access line, written in a doFinally that may run after the client got the response,
     * is exactly one line with {@code expected}, and no line about the request says CLIENT_ABORT.
     */
    private static void assertAccessLine(CapturedOutput output, int mark, HttpResponse<String> response,
                                         String... expected) {
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            List<String> lines = output.getAll().substring(mark).lines()
                    .filter(line -> line.contains("requestId=" + requestId)).toList();
            assertThat(lines.stream().filter(line -> line.contains("AccessLogFilter")))
                    .singleElement().satisfies(line -> assertThat(line).contains(expected));
            assertThat(lines).noneMatch(line -> line.contains("CLIENT_ABORT"));
        });
    }

    private static void assertNoInternals(HttpResponse<String> response, int backendPort) {
        // The timestamp is dropped so its digits cannot be mistaken for the stub port.
        ObjectNode body = (ObjectNode) JSON.readTree(response.body());
        body.remove("timestamp");
        String text = body.toString().toLowerCase(Locale.ROOT);
        assertThat(text).doesNotContain("localhost", "127.0.0.1", String.valueOf(backendPort), "exception",
                "reactor", "netty", "connection", "timeout:");
    }

    @AfterAll
    static void stopStub() {
        stub.stop();
    }
}
