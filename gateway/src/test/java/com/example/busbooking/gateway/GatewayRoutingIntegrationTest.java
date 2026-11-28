package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.JSON;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertNotFound;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.RecordedRequest;
import com.example.busbooking.gateway.support.TestJwt;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class GatewayRoutingIntegrationTest {

    /** The route table of the brief; Task 5 and 6 attach filters by these IDs. */
    static final Set<String> ROUTE_IDS = Set.of("catalog-read", "auth-register", "auth-login", "auth-verify-email",
            "auth-resend-verification", "self-read", "self-update", "booking-create", "booking-read-cancel", "admin");

    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
    }

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;
    @Autowired RouteLocator routeLocator;

    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub.reset();
        http = new GatewayHttp(port);
    }

    @Test
    void everyOpenApiOperationIsRouted() {
        assertThat(routeIds(routeLocator)).as("loaded routes").isEqualTo(ROUTE_IDS);

        JsonNode paths = JSON.readTree(Path.of("..", "docs", "openapi.json").toFile()).get("paths");
        List<Executable> checks = new ArrayList<>();
        for (Map.Entry<String, JsonNode> pathEntry : paths.properties()) {
            if (pathEntry.getKey().equals("/error")) {
                continue;
            }
            String path = pathEntry.getKey().replaceAll("\\{[^}]+}", "1");
            for (Map.Entry<String, JsonNode> operation : pathEntry.getValue().properties()) {
                String method = operation.getKey().toUpperCase(Locale.ROOT);
                checks.add(() -> assertRouted(method, path, operation.getValue()));
            }
        }
        assertThat(checks).as("operations in docs/openapi.json").hasSizeGreaterThanOrEqualTo(32);
        assertAll(checks);
    }

    /**
     * An operation the OpenAPI document marks as secured is refused at the edge without a token and
     * reaches the backend with a valid one; any other operation reaches it without a token.
     */
    private void assertRouted(String method, String path, JsonNode operation) {
        stub.reset();
        boolean secured = operation.has("security");
        if (secured) {
            HttpResponse<String> anonymous = http.send(request(method, path, operation, null));
            assertThat(anonymous.statusCode()).as("%s %s without a token", method, path).isEqualTo(401);
            assertThat(stub.requests()).as("%s %s without a token reaches backend", method, path).isEmpty();
        }

        HttpResponse<String> response = http.send(request(method, path, operation, secured ? TestJwt.bearer() : null));

        assertThat(response.statusCode()).as("%s %s status", method, path).isEqualTo(200);
        RecordedRequest received = stub.onlyRequest();
        assertThat(received.method()).as("%s %s method at backend", method, path).isEqualTo(method);
        assertThat(received.rawPath()).as("%s %s path at backend", method, path).isEqualTo(path);
    }

    private HttpRequest request(String method, String path, JsonNode operation, String authorization) {
        HttpRequest.Builder request = http.request(path);
        boolean hasBody = operation.has("requestBody");
        if (hasBody) {
            request.header("Content-Type", "application/json");
        }
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        for (JsonNode parameter : operation.path("parameters")) {
            if (parameter.get("in").asString().equals("header")) {
                request.header(parameter.get("name").asString(), "test-value");
            }
        }
        request.method(method, hasBody ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody());
        return request.build();
    }

    @Test
    void routedRequestKeepsMethodPathQueryAndBody() {
        String body = "{\"tripId\":7,\"quantity\":2}";
        HttpResponse<String> response = http.send(http.request("/api/bookings?source=app&note=a%20b%2Fc")
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "key-1")
                .header("Authorization", TestJwt.bearer())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"stub\":true}");
        RecordedRequest received = stub.onlyRequest();
        assertThat(received.method()).isEqualTo("POST");
        assertThat(received.rawPath()).isEqualTo("/api/bookings");
        assertThat(received.rawQuery()).isEqualTo("source=app&note=a%20b%2Fc");
        assertThat(received.bodyText()).isEqualTo(body);
        assertThat(received.header("Content-Type")).contains("application/json");

        stub.reset();
        assertThat(http.get("/api/trips/42?page=0&size=5").statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().rawPath()).isEqualTo("/api/trips/42");
        assertThat(stub.onlyRequest().rawQuery()).isEqualTo("page=0&size=5");
    }

    @Test
    void unknownPathsAre404JsonAndNeverReachBackend() {
        for (String path : List.of("/api/unknown", "/", "/actuator/health", "/api/trips/1/extra", "/api/trips/",
                "/api", "/api/auth/logout", "/api/users/me/bookings/1")) {
            HttpResponse<String> response = http.get(path);
            assertNotFound(response.statusCode(), headers(response), response.body(), path);
        }
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void wrongMethodOnKnownPathIs404() {
        HttpResponse<String> delete = http.send(http.request("/api/trips").DELETE().build());
        assertNotFound(delete.statusCode(), headers(delete), delete.body(), "/api/trips");

        HttpResponse<String> post = http.json("POST", "/api/locations", "{}");
        assertNotFound(post.statusCode(), headers(post), post.body(), "/api/locations");

        HttpResponse<String> getLogin = http.get("/api/auth/login");
        assertNotFound(getLogin.statusCode(), headers(getLogin), getLogin.body(), "/api/auth/login");

        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void backendActuatorIsNotRouted() {
        for (String path : List.of("/actuator/health/readiness", "/actuator/health/liveness", "/actuator/info")) {
            HttpResponse<String> response = http.get(path);
            assertNotFound(response.statusCode(), headers(response), response.body(), path);
        }
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void docsRouteIsClosedByDefault() {
        for (String path : List.of("/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui.html",
                "/swagger-ui/index.html")) {
            HttpResponse<String> response = http.get(path);
            assertNotFound(response.statusCode(), headers(response), response.body(), path);
        }
        assertThat(routeIds(routeLocator)).doesNotContain("docs");
        assertThat(stub.requests()).isEmpty();
    }

    @Nested
    @TestPropertySource(properties = "gateway.docs-enabled=true")
    class DocsEnabled {

        @LocalServerPort int docsPort;
        @Autowired RouteLocator docsRouteLocator;

        @Test
        void docsRouteOpensWhenEnabled() {
            Set<String> expected = new HashSet<>(ROUTE_IDS);
            expected.add("docs");
            assertThat(routeIds(docsRouteLocator)).isEqualTo(expected);

            GatewayHttp docsHttp = new GatewayHttp(docsPort);
            for (String path : List.of("/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui.html",
                    "/swagger-ui/index.html")) {
                stub.reset();
                assertThat(docsHttp.get(path).statusCode()).as(path).isEqualTo(200);
                assertThat(stub.onlyRequest().rawPath()).isEqualTo(path);
            }

            stub.reset();
            HttpResponse<String> post = docsHttp.json("POST", "/v3/api-docs", "{}");
            assertNotFound(post.statusCode(), headers(post), post.body(), "/v3/api-docs");
            assertThat(stub.requests()).isEmpty();
        }
    }

    @Test
    void edgePortDoesNotServeActuatorButManagementPortDoes() {
        HttpResponse<String> edge = http.get("/actuator/health");
        assertNotFound(edge.statusCode(), headers(edge), edge.body(), "/actuator/health");

        GatewayHttp management = new GatewayHttp(managementPort);
        HttpResponse<String> health = management.get("/actuator/health");
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(health.body()).get("status").asString()).isEqualTo("UP");
        assertThat(management.get("/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(management.get("/actuator/health/readiness").statusCode()).isEqualTo(200);
        assertThat(stub.requests()).isEmpty();
    }

    static Set<String> routeIds(RouteLocator locator) {
        return locator.getRoutes().map(Route::getId).collect(Collectors.toSet()).block();
    }
}
