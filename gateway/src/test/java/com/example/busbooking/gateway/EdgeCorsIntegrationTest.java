package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertEdgeResponseHeaders;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertNotFound;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.cors.EdgeCorsConfig;
import com.example.busbooking.gateway.error.GatewayErrorWriter;
import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "gateway.cors.allowed-origins=https://app.example"})
class EdgeCorsIntegrationTest {

    static final String ALLOWED = "https://app.example";
    static final String UNKNOWN = "https://evil.example";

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

    @Test
    void preflightFromAllowedOriginIsAnsweredAtTheEdge() {
        HttpResponse<String> response = http.send(preflight(ALLOWED));

        assertThat(response.statusCode()).isBetween(200, 299);
        assertThat(response.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ALLOWED);
        assertThat(response.headers().allValues("Access-Control-Max-Age")).containsExactly("600");
        assertThat(splitValues(response, "Access-Control-Allow-Methods")).contains("POST");
        assertThat(splitValues(response, "Access-Control-Allow-Headers"))
                .map(String::toLowerCase)
                .contains("authorization", "content-type", "idempotency-key");
        assertThat(response.headers().allValues("Access-Control-Allow-Credentials")).isEmpty();
        assertEdgeResponseHeaders(headers(response));
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void preflightFromUnknownOriginIs403Json() {
        HttpResponse<String> response = http.send(preflight(UNKNOWN));

        assertForbidden(response, "/api/bookings");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void actualRequestFromAllowedOriginHasExactlyOneAllowOriginHeader() {
        stub.respond("GET", "/api/trips", StubResponse.json(200, "[]")
                .withHeader("Access-Control-Allow-Origin", "*")
                .withHeader("Access-Control-Expose-Headers", "X-Backend-Secret"));

        HttpResponse<String> response = http.send(http.request("/api/trips").header("Origin", ALLOWED).GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("[]");
        assertThat(response.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ALLOWED);
        assertThat(splitValues(response, "Access-Control-Expose-Headers")).doesNotContain("X-Backend-Secret");
        assertEdgeResponseHeaders(headers(response));
        assertThat(stub.onlyRequest().rawPath()).isEqualTo("/api/trips");
    }

    @Test
    void actualRequestFromUnknownOriginIs403JsonAndNotForwarded() {
        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Origin", UNKNOWN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        assertForbidden(response, "/api/bookings");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void requestsWithoutOriginAreUntouched() {
        HttpResponse<String> response = http.get("/api/trips");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"stub\":true}");
        assertThat(response.headers().map().keySet())
                .noneMatch(name -> name.toLowerCase().startsWith("access-control-"));
        assertThat(stub.onlyRequest().rawPath()).isEqualTo("/api/trips");
    }

    @Test
    void exposedHeadersIncludeRetryAfterAndRequestId() {
        HttpResponse<String> response = http.send(http.request("/api/trips").header("Origin", ALLOWED).GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(splitValues(response, "Access-Control-Expose-Headers"))
                .map(String::toLowerCase)
                .contains("retry-after", "x-request-id");
    }

    @Test
    void gatewayGeneratedErrorForAllowedOriginKeepsCorsHeaders() {
        HttpResponse<String> notFound = http.send(http.request("/api/unknown").header("Origin", ALLOWED).GET().build());
        assertNotFound(notFound.statusCode(), headers(notFound), notFound.body(), "/api/unknown");
        assertCorsHeadersOfAllowedOrigin(notFound);

        HttpResponse<String> tooLarge = http.send(http.request("/api/auth/login")
                .header("Origin", ALLOWED)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"pad\":\"" + "p".repeat(5000) + "\"}")).build());
        assertGatewayError(tooLarge.statusCode(), headers(tooLarge), tooLarge.body(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/auth/login");
        assertCorsHeadersOfAllowedOrigin(tooLarge);
        assertThat(stub.requests()).isEmpty();
    }

    /** A gateway whose backend address has nothing listening: every routed request is a 503. */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "management.server.port=0",
            "gateway.cors.allowed-origins=https://app.example"})
    class BackendDown {

        static final Socket reservedPort = reservePort();

        @DynamicPropertySource
        static void deadBackend(DynamicPropertyRegistry registry) {
            registry.add("gateway.backend-uri", () -> "http://127.0.0.1:" + reservedPort.getLocalPort());
        }

        @LocalServerPort int downPort;

        @Test
        void unavailableBackendErrorForAllowedOriginKeepsCorsHeaders() {
            GatewayHttp down = new GatewayHttp(downPort);
            HttpResponse<String> unavailable = down.send(down.request("/api/trips").header("Origin", ALLOWED).GET().build());

            assertGatewayError(unavailable.statusCode(), headers(unavailable), unavailable.body(),
                    503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable", "/api/trips");
            assertThat(unavailable.headers().allValues("Retry-After")).containsExactly("1");
            assertCorsHeadersOfAllowedOrigin(unavailable);
        }

        /** Bound but never listening, so connections to it are refused. */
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

    /** The backend sends its own CORS headers, then drops the connection before the body: a pre-commit 502. */
    @Test
    void upstreamErrorAfterBackendCorsHeadersHasOnlyTheGatewaysAllowOrigin() {
        stub.respond("GET", "/api/trips/3", StubResponse.json(200, "{\"never\":\"sent\"}")
                .withHeader("Access-Control-Allow-Origin", "*")
                .withHeader("Access-Control-Expose-Headers", "X-Backend-Secret")
                .droppedAfterHeaders());

        HttpResponse<String> response = http.send(http.request("/api/trips/3").header("Origin", ALLOWED).GET().build());

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                502, "UPSTREAM_ERROR", "Service returned an invalid response", "/api/trips/3");
        assertCorsHeadersOfAllowedOrigin(response);
        assertThat(response.headers().allValues("Access-Control-Expose-Headers"))
                .singleElement().satisfies(value -> assertThat(value).doesNotContain("X-Backend-Secret"));
    }

    @Test
    void nonCorsOptionsIsNotFoundButPreflightToTheSamePathIsAnswered() {
        HttpResponse<String> plain = http.send(http.request("/api/admin/users")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());
        assertNotFound(plain.statusCode(), headers(plain), plain.body(), "/api/admin/users");

        HttpResponse<String> preflight = http.send(http.request("/api/admin/users")
                .header("Origin", ALLOWED)
                .header("Access-Control-Request-Method", "GET")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());
        assertThat(preflight.statusCode()).isEqualTo(200);
        assertThat(preflight.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ALLOWED);
        assertEdgeResponseHeaders(headers(preflight));
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void proxiedResponseFromAllowedOriginVariesOnOrigin() {
        stub.respond("GET", "/api/trips", StubResponse.json(200, "[]").withHeader("Vary", "Accept-Encoding"));

        HttpResponse<String> response = http.send(http.request("/api/trips").header("Origin", ALLOWED).GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(splitValues(response, "Vary")).contains("Origin", "Accept-Encoding");
    }

    @Test
    void preflightAskingForDisallowedMethodIs403() {
        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Origin", ALLOWED)
                .header("Access-Control-Request-Method", "PATCH")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());

        assertForbidden(response, "/api/bookings");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void preflightAskingForDisallowedHeaderIs403() {
        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Origin", ALLOWED)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type,x-custom")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());

        assertForbidden(response, "/api/bookings");
        assertThat(stub.requests()).isEmpty();
    }

    /** CORS applies to /api/** only: elsewhere a foreign Origin gets the ordinary 404 of an unrouted path. */
    @Test
    void pathOutsideApiWithForeignOriginIsOrdinaryNotFound() {
        HttpResponse<String> response = http.send(http.request("/swagger-ui.html").header("Origin", UNKNOWN).GET().build());

        assertNotFound(response.statusCode(), headers(response), response.body(), "/swagger-ui.html");
        assertThat(response.headers().allValues("Access-Control-Allow-Origin")).isEmpty();
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void corsRejectionIsAccessLoggedAsWarning(CapturedOutput output) {
        HttpResponse<String> response = http.send(preflight(UNKNOWN));
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();

        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(output.getAll().lines().filter(line -> line.contains(requestId)).toList())
                        .singleElement().satisfies(line -> assertThat(line).contains("WARN", "method=OPTIONS",
                                "path=/api/bookings ", "route=-", "status=403", "reason=FORBIDDEN")));
    }

    @Test
    void wildcardOriginFailsStartup() {
        new ApplicationContextRunner()
                .withUserConfiguration(EdgeCorsConfig.class)
                .withBean(GatewayErrorWriter.class, () -> new GatewayErrorWriter(JsonMapper.builder().build(),
                        Clock.systemUTC()))
                .withPropertyValues("gateway.cors.allowed-origins=https://app.example,*")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = context.getStartupFailure();
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertThat(root).isInstanceOf(IllegalStateException.class)
                            .hasMessage("CORS origins must use explicit origins without wildcards");
                });
    }

    // Task 5: preflights never carry Authorization, so the CORS filter must answer them before RequireJwt.
    @Test
    void preflightToProtectedRoutesIsAnsweredWithoutAToken() {
        for (String[] target : List.of(new String[] {"/api/bookings", "POST"}, new String[] {"/api/users/me", "GET"},
                new String[] {"/api/users/me", "PUT"}, new String[] {"/api/admin/trips", "DELETE"})) {
            HttpResponse<String> response = http.send(http.request(target[0])
                    .header("Origin", ALLOWED)
                    .header("Access-Control-Request-Method", target[1])
                    .header("Access-Control-Request-Headers", "authorization,content-type")
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .build());

            assertThat(response.statusCode()).as("preflight %s %s", target[1], target[0]).isBetween(200, 299);
            assertThat(response.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ALLOWED);
            assertThat(response.headers().allValues("WWW-Authenticate")).isEmpty();
        }
        assertThat(stub.requests()).isEmpty();
    }

    // Task 5: an edge 401 for an allowed origin stays readable by the browser.
    @Test
    void edge401FromAllowedOriginKeepsExactlyOneAllowOriginHeader() {
        HttpResponse<String> missing = http.send(http.request("/api/users/me").header("Origin", ALLOWED).GET().build());
        HttpResponse<String> invalid = http.send(http.request("/api/bookings")
                .header("Origin", ALLOWED)
                .header("Authorization", "Bearer not-a-valid-token")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        for (HttpResponse<String> response : List.of(missing, invalid)) {
            String path = response.request().uri().getPath();
            assertGatewayError(response.statusCode(), headers(response), response.body(),
                    401, "UNAUTHORIZED", "Authentication is required", path);
            assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly("Bearer");
            assertCorsHeadersOfAllowedOrigin(response);
        }
        assertThat(stub.requests()).isEmpty();
    }

    private HttpRequest preflight(String origin) {
        return http.request("/api/bookings")
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization,content-type,idempotency-key")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build();
    }

    private static void assertForbidden(HttpResponse<String> response, String path) {
        assertGatewayError(response.statusCode(), headers(response), response.body(),
                403, "FORBIDDEN", "Cross-origin request is not allowed", path);
        assertThat(response.headers().allValues("Access-Control-Allow-Origin")).isEmpty();
    }

    private static void assertCorsHeadersOfAllowedOrigin(HttpResponse<?> response) {
        assertThat(response.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ALLOWED);
        assertThat(splitValues(response, "Vary")).contains("Origin");
        assertThat(splitValues(response, "Access-Control-Expose-Headers")).map(String::toLowerCase)
                .contains("retry-after", "x-request-id");
    }

    private static List<String> splitValues(HttpResponse<?> response, String name) {
        return response.headers().allValues(name).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .toList();
    }
}
