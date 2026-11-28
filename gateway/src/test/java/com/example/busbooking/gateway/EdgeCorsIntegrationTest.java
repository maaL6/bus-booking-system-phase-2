package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertEdgeResponseHeaders;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.cors.EdgeCorsConfig;
import com.example.busbooking.gateway.error.GatewayErrorWriter;
import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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

    private static List<String> splitValues(HttpResponse<?> response, String name) {
        return response.headers().allValues(name).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip)
                .toList();
    }
}
