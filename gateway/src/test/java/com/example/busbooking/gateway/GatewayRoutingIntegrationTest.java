package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.JSON;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertNotFound;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.RawHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.RecordedRequest;
import com.example.busbooking.gateway.support.TestJwt;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.server.PathContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.util.pattern.PathPatternParser;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class GatewayRoutingIntegrationTest {

    /** The route table of the brief; Task 5 and 6 attach filters by these IDs. */
    static final Set<String> ROUTE_IDS = Set.of("catalog-read", "auth-register", "auth-login", "auth-verify-email",
            "auth-resend-verification", "self-read", "self-update", "booking-create", "booking-read-cancel", "admin");

    static final StubBackend stub = StubBackend.start();

    /**
     * Where Redis would be: a socket that never answers. Rate limiting is off in the test defaults
     * (src/test/resources/config/application.yaml), so nothing may ever connect to it.
     */
    static final ServerSocket redisTrap = listen();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", redisTrap::getLocalPort);
    }

    static ServerSocket listen() {
        try {
            return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        }
        catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;
    @Autowired RouteLocator routeLocator;
    @Autowired RouteDefinitionLocator routeDefinitions;

    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub.reset();
        http = new GatewayHttp(port);
    }

    @Test
    void gatewayInventoryMatchesApiOperationsAndJwtPolicy() {
        var routes = routeDefinitions.getRouteDefinitions().collectList().block(Duration.ofSeconds(5));
        assertThat(routes).extracting(route -> route.getId()).containsExactlyInAnyOrderElementsOf(ROUTE_IDS);
        assertThat(routeIds(routeLocator)).isEqualTo(ROUTE_IDS);
        var parser = new PathPatternParser();
        var covered = new HashSet<String>();
        var documented = new HashSet<String>();
        var apiPaths = openApiPaths().properties().stream()
                .filter(path -> path.getKey().startsWith("/api/")).toList();
        apiPaths.forEach(path -> path.getValue().properties().forEach(operation ->
                documented.add(operation.getKey().toUpperCase(Locale.ROOT) + " " + path.getKey())));
        for (var route : routes) {
            String routeId = route.getId();
            var predicates = route.getPredicates().stream().collect(Collectors.toMap(
                    predicate -> predicate.getName(), predicate -> predicate.getArgs().values()));
            assertThat(predicates).as("predicates on %s", routeId).containsOnlyKeys("Method", "Path");
            var methods = predicates.get("Method");
            var pathArgs = predicates.get("Path");
            assertThat(pathArgs).as("strict path matching on %s", routeId).contains("false");
            boolean jwtRequired = route.getFilters().stream().anyMatch(filter -> filter.getName().equals("RequireJwt"));
            for (String sourcePattern : pathArgs) {
                if (sourcePattern.equals("false")) {
                    continue;
                }
                if (routeId.equals("admin")) {
                    assertThat(sourcePattern).isEqualTo("/api/admin/**");
                } else {
                    assertThat(sourcePattern).startsWith("/api/").doesNotContain("*");
                }
                var pattern = parser.parse(sourcePattern);
                for (String method : methods) {
                    var matching = apiPaths.stream()
                            .filter(path -> path.getValue().has(method.toLowerCase(Locale.ROOT)))
                            .filter(path -> pattern.matches(PathContainer.parsePath(
                                    path.getKey().replaceAll("\\{[^}]+}", "1"))))
                            .toList();
                    assertThat(matching).as("documented operations for %s %s", method, sourcePattern).isNotEmpty();
                    for (var path : matching) {
                        String operation = method + " " + path.getKey();
                        assertThat(covered.add(operation)).as("unique gateway route for %s", operation).isTrue();
                        assertThat(jwtRequired).as("JWT policy for %s", operation)
                                .isEqualTo(path.getValue().get(method.toLowerCase(Locale.ROOT)).has("security"));
                    }
                }
            }
        }
        assertThat(covered).containsExactlyInAnyOrderElementsOf(documented);
    }

    @Test
    void everyOpenApiOperationIsRouted() {
        assertThat(routeIds(routeLocator)).as("loaded routes").isEqualTo(ROUTE_IDS);

        JsonNode paths = openApiPaths();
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
    void unsupportedMethodsAre404OnEveryRoute() {
        // One representative path per route.
        Map<String, String> routePaths = Map.of(
                "catalog-read", "/api/trips/1", "auth-register", "/api/auth/register", "auth-login", "/api/auth/login",
                "auth-verify-email", "/api/auth/verify-email",
                "auth-resend-verification", "/api/auth/resend-verification", "self-read", "/api/users/me/bookings",
                "self-update", "/api/users/me", "booking-create", "/api/bookings",
                "booking-read-cancel", "/api/bookings/1", "admin", "/api/admin/trips/1");
        assertThat(routePaths.keySet()).isEqualTo(ROUTE_IDS);
        for (String path : routePaths.values()) {
            for (String method : List.of("TRACE", "OPTIONS", "CONNECT")) {
                RawHttp.Response response = RawHttp.bodyless(port, method, path);
                assertNotFound(response.status(), response::headers, response.bodyText(), path);
            }
        }
        // HEAD on GET routes: same 404 status and headers, no body.
        for (String path : List.of("/api/trips", "/api/locations", "/api/auth/me", "/api/bookings/1", "/api/admin/trips")) {
            RawHttp.Response head = RawHttp.bodyless(port, "HEAD", path);
            assertThat(head.status()).as("HEAD %s", path).isEqualTo(404);
            assertThat(head.body()).isEmpty();
        }

        // The admin route accepts exactly the methods the admin API uses in docs/openapi.json.
        Set<String> adminMethods = new HashSet<>();
        for (Map.Entry<String, JsonNode> pathEntry : openApiPaths().properties()) {
            if (pathEntry.getKey().startsWith("/api/admin/")) {
                pathEntry.getValue().propertyNames().forEach(m -> adminMethods.add(m.toUpperCase(Locale.ROOT)));
            }
        }
        assertThat(adminMethods).isNotEmpty();
        for (String method : List.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE")) {
            if (!adminMethods.contains(method)) {
                RawHttp.Response response = RawHttp.bodyless(port, method, "/api/admin/trips/1");
                assertThat(response.status()).as("%s /api/admin/trips/1", method).isEqualTo(404);
            }
        }
        assertThat(stub.requests()).isEmpty();

        // A method-override header changes nothing: routed as the real method, header not forwarded.
        HttpResponse<String> overridden = http.send(http.request("/api/locations")
                .header("X-HTTP-Method-Override", "POST").GET().build());
        assertThat(overridden.statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().method()).isEqualTo("GET");
        assertThat(stub.onlyRequest().headers("X-HTTP-Method-Override")).isEmpty();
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

        @Test
        void docsRouteRejectsAnyRequestBody() {
            stub.reset();
            // Rejected from the declared length alone, so the body is never sent.
            RawHttp.Response declared = RawHttp.headOnly(docsPort, """
                    GET /v3/api-docs HTTP/1.1\r
                    Host: 127.0.0.1\r
                    Content-Length: 5""");
            assertGatewayError(declared.status(), declared::headers, declared.bodyText(),
                    413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/v3/api-docs");

            // A chunked body is counted while it is forwarded and cut at its first byte.
            RawHttp.Response chunked = RawHttp.exchange(docsPort, """
                    GET /swagger-ui/index.html HTTP/1.1\r
                    Host: 127.0.0.1\r
                    Transfer-Encoding: chunked""", "5\r\nhello\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            assertGatewayError(chunked.status(), chunked::headers, chunked.bodyText(),
                    413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/swagger-ui/index.html");

            // The backend may have seen the start of the chunked request, but never a complete one.
            Awaitility.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(stub.requests()).isEmpty());

            // A bodyless request still passes.
            assertThat(new GatewayHttp(docsPort).get("/v3/api-docs").statusCode()).isEqualTo(200);
            assertThat(stub.onlyRequest().rawPath()).isEqualTo("/v3/api-docs");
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

    @Test
    void gatewayStartsWithoutRedisWhenRateLimitIsDisabled() throws IOException {
        // Every rate-limited route kind is served: public, per IP, per user.
        assertThat(http.get("/api/trips").statusCode()).isEqualTo(200);
        assertThat(http.json("POST", "/api/auth/login", "{}").statusCode()).isEqualTo(200);
        assertThat(http.send(http.request("/api/users/me").header("Authorization", TestJwt.bearer()).GET().build())
                .statusCode()).isEqualTo(200);
        assertThat(stub.requests()).hasSize(3);

        GatewayHttp management = new GatewayHttp(managementPort);
        HttpResponse<String> health = management.get("/actuator/health");
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(health.body()).get("status").asString()).isEqualTo("UP");

        // No connection was ever attempted to the Redis address, at startup or per request.
        redisTrap.setSoTimeout(200);
        assertThatThrownBy(redisTrap::accept).isInstanceOf(SocketTimeoutException.class);
    }

    static JsonNode openApiPaths() {
        return JSON.readTree(Path.of("..", "docs", "openapi.json").toFile()).get("paths");
    }

    static Set<String> routeIds(RouteLocator locator) {
        return locator.getRoutes().map(Route::getId).collect(Collectors.toSet()).block();
    }
}
