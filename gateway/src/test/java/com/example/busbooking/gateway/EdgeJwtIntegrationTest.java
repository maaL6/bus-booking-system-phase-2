package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.jwt.RequireJwtGatewayFilterFactory;
import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.RawHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.RecordedRequest;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import io.jsonwebtoken.Jwts;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
class EdgeJwtIntegrationTest {

    static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");
    static final String SUBJECT_HEADER = "X-Test-Edge-Subject";

    /** One request per protected route: method, path, whether it carries a JSON body. */
    record Protected(String route, String method, String path, boolean body) { }

    static final List<Protected> PROTECTED = List.of(
            new Protected("self-read", "GET", "/api/users/me", false),
            new Protected("self-read", "GET", "/api/auth/me", false),
            new Protected("self-read", "GET", "/api/users/me/bookings", false),
            new Protected("self-update", "PUT", "/api/users/me", true),
            new Protected("booking-create", "POST", "/api/bookings", true),
            new Protected("booking-read-cancel", "GET", "/api/bookings/7", false),
            new Protected("booking-read-cancel", "DELETE", "/api/bookings/7", false),
            new Protected("admin", "GET", "/api/admin/trips", false),
            new Protected("admin", "POST", "/api/admin/locations", true));

    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
    }

    @TestConfiguration
    static class FixedClockAndSubjectProbe {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        GlobalFilter subjectProbe() {
            return new SubjectProbe();
        }
    }

    /**
     * Test-only: exposes the verified subject (set by RequireJwt) as a response header. Explicitly
     * ordered first, far from the UpstreamFailureMarker span just before NettyRoutingFilter.
     */
    static final class SubjectProbe implements GlobalFilter, Ordered {
        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
            exchange.getResponse().beforeCommit(() -> Mono.fromRunnable(() -> {
                String subject = exchange.getAttribute(RequireJwtGatewayFilterFactory.SUBJECT_ATTRIBUTE);
                if (subject != null) {
                    exchange.getResponse().getHeaders().set(SUBJECT_HEADER, subject);
                }
            }));
            return chain.filter(exchange);
        }
    }

    @LocalServerPort int port;

    GatewayHttp http;

    @BeforeEach
    void setUp() {
        stub.reset();
        http = new GatewayHttp(port);
    }

    static String token(String subject) {
        return TestJwt.token(subject, NOW.minusSeconds(60), NOW.plusSeconds(3600));
    }

    HttpResponse<String> send(Protected target, String authorization) {
        HttpRequest.Builder request = http.request(target.path());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (target.body()) {
            request.header("Content-Type", "application/json");
        }
        request.method(target.method(), target.body()
                ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody());
        return http.send(request.build());
    }

    @Test
    void validTokenIsForwardedUnchangedOnEveryProtectedRoute() {
        String authorization = "Bearer " + token("42");
        for (Protected target : PROTECTED) {
            stub.reset();
            HttpResponse<String> response = send(target, authorization);

            assertThat(response.statusCode()).as("%s %s", target.method(), target.path()).isEqualTo(200);
            RecordedRequest received = stub.onlyRequest();
            assertThat(received.method()).isEqualTo(target.method());
            assertThat(received.rawPath()).isEqualTo(target.path());
            assertThat(received.headers("Authorization")).as("%s %s", target.method(), target.path())
                    .containsExactly(authorization);
        }

        // No identity headers are added: the backend sees the same header names as on a public route.
        stub.reset();
        send(new Protected("catalog-read", "GET", "/api/trips", false), authorization);
        Set<String> publicNames = headerNames(stub.onlyRequest());
        stub.reset();
        send(PROTECTED.getFirst(), authorization);
        assertThat(headerNames(stub.onlyRequest())).isEqualTo(publicNames);
    }

    @Test
    void missingTokenOnProtectedRouteIs401AtEdge() {
        for (Protected target : PROTECTED) {
            HttpResponse<String> response = send(target, null);
            assertUnauthorized(response.statusCode(), headers(response), response.body(), target.path());
        }
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void invalidTokenIs401AtEdge() {
        String expired = TestJwt.token("42", NOW.minusSeconds(3600), NOW);
        String foreign = Jwts.builder().subject("42").issuer(TestJwt.ISSUER)
                .issuedAt(Date.from(NOW.minusSeconds(60))).expiration(Date.from(NOW.plusSeconds(60)))
                .signWith(TestJwt.rsa(2048).getPrivate(), Jwts.SIG.RS256).compact();
        for (String token : List.of(expired, foreign, "not-a-jwt")) {
            for (Protected target : PROTECTED) {
                HttpResponse<String> response = send(target, "Bearer " + token);
                assertUnauthorized(response.statusCode(), headers(response), response.body(), target.path());
            }
        }
        assertThat(stub.requests()).isEmpty();
    }

    // Review Focus 4
    @Test
    void twoAuthorizationHeadersAre401() {
        String valid = "Bearer " + token("42");

        // Two header lines: Reactor Netty keeps them as two values.
        RawHttp.Response twoLines = RawHttp.exchange(port, "GET /api/users/me HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Authorization: " + valid + "\r\nAuthorization: " + valid, new byte[0]);
        assertUnauthorized(twoLines.status(), twoLines::headers, twoLines.bodyText(), "/api/users/me");

        // The same two values folded into one comma-separated line.
        for (String folded : List.of(valid + ", " + valid, valid + "," + valid)) {
            RawHttp.Response oneLine = RawHttp.exchange(port, "GET /api/users/me HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Authorization: " + folded, new byte[0]);
            assertUnauthorized(oneLine.status(), oneLine::headers, oneLine.bodyText(), "/api/users/me");
        }

        // Positive control: one line with the same token passes.
        RawHttp.Response single = RawHttp.exchange(port, "GET /api/users/me HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Authorization: " + valid, new byte[0]);
        assertThat(single.status()).isEqualTo(200);
        assertThat(stub.onlyRequest().headers("Authorization")).containsExactly(valid);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Basic abc", "Basic dXNlcjpwYXNz", "Token %s", "Bearer", "Bearer ", "Bearer%s",
            "Bearer  %s", "Bearer\t%s", "Bearer %s extra", "%s"})
    void nonBearerSchemeIs401(String shape) {
        String authorization = shape.formatted(token("42"));
        HttpResponse<String> response = send(PROTECTED.getFirst(), authorization);

        assertUnauthorized(response.statusCode(), headers(response), response.body(), "/api/users/me");
        assertThat(stub.requests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"bearer", "BEARER", "BeArEr"})
    void lowercaseBearerSchemeIsAccepted(String scheme) {
        String authorization = scheme + " " + token("42");
        HttpResponse<String> response = send(PROTECTED.getFirst(), authorization);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().headers("Authorization")).containsExactly(authorization);
    }

    @Test
    void publicRoutesNeitherRequireNorInspectTokens() {
        for (String garbage : List.of("garbage", "Bearer not-a-jwt", "Basic abc")) {
            stub.reset();
            HttpResponse<String> trips = http.send(http.request("/api/trips").header("Authorization", garbage)
                    .GET().build());
            assertThat(trips.statusCode()).isEqualTo(200);
            assertThat(stub.onlyRequest().headers("Authorization")).containsExactly(garbage);
            assertThat(trips.headers().allValues(SUBJECT_HEADER)).isEmpty();

            stub.reset();
            HttpResponse<String> login = http.send(http.request("/api/auth/login").header("Authorization", garbage)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build());
            assertThat(login.statusCode()).isEqualTo(200);
            assertThat(stub.onlyRequest().headers("Authorization")).containsExactly(garbage);
        }

        stub.reset();
        assertThat(http.get("/api/locations").statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().headers("Authorization")).isEmpty();
    }

    @Test
    void edge401BodyMatchesBackendContract() {
        HttpResponse<String> response = send(new Protected("booking-create", "POST", "/api/bookings", true),
                "Bearer " + TestJwt.token("42", NOW.minusSeconds(3600), NOW.minusSeconds(1)));

        assertGatewayError(response.statusCode(), headers(response), response.body(),
                401, "UNAUTHORIZED", "Authentication is required", "/api/bookings");
        assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly("Bearer");
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(response.body()).doesNotContainIgnoringCase("jwt").doesNotContainIgnoringCase("expired");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void bodyLimitAndContentTypeAreCheckedBeforeTheToken() {
        HttpResponse<String> textPlain = http.send(http.request("/api/bookings")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
        assertGatewayError(textPlain.statusCode(), headers(textPlain), textPlain.body(),
                415, "UNSUPPORTED_MEDIA_TYPE", "Request cannot be processed", "/api/bookings");

        HttpResponse<String> tooLarge = http.send(http.request("/api/bookings")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"pad\":\"" + "p".repeat(5000) + "\"}")).build());
        assertGatewayError(tooLarge.statusCode(), headers(tooLarge), tooLarge.body(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/bookings");

        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void chunkedBodyOverLimitWithoutTokenIs401() {
        // A chunked body is counted only while it is forwarded, which happens after RequireJwt: without a
        // token the request is rejected from its headers alone, before any chunk of the (over-limit) body.
        RawHttp.Response response = RawHttp.headOnly(port, """
                POST /api/bookings HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Type: application/json\r
                Transfer-Encoding: chunked""");

        assertUnauthorized(response.status(), response::headers, response.bodyText(), "/api/bookings");
        Awaitility.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(stub.requests()).isEmpty());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void edge401IsLoggedAsWarnWithReasonUnauthorizedAndNoTokenValues(CapturedOutput output) {
        HttpResponse<String> missing = send(PROTECTED.getFirst(), null);
        HttpResponse<String> invalid = send(PROTECTED.getFirst(), "Bearer secret-edge-token-value");
        assertThat(missing.statusCode()).isEqualTo(401);
        assertThat(invalid.statusCode()).isEqualTo(401);

        for (HttpResponse<String> response : List.of(missing, invalid)) {
            String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(output.getAll().lines().filter(line -> line.contains(requestId)))
                            .singleElement().satisfies(line -> assertThat(line)
                                    .contains("WARN", "AccessLogFilter", "requestId=" + requestId, "method=GET",
                                            "path=/api/users/me ", "route=self-read", "status=401",
                                            "reason=UNAUTHORIZED")
                                    .doesNotContain("Bearer", "Authorization")));
        }
        assertThat(output.getAll()).doesNotContain("secret-edge-token-value");
    }

    @Test
    void edge401IsNeverReportedAsAnUpstreamFailure() {
        // RequireJwt answers before the upstream call, so a backend that would drop the connection (a 502
        // if reached, see GatewayUpstreamFailureIntegrationTest) cannot turn the edge 401 into an upstream error.
        for (Protected target : PROTECTED) {
            stub.respond(target.method(), target.path(), StubResponse.dropConnection());
        }
        for (Protected target : PROTECTED) {
            HttpResponse<String> response = send(target, null);
            assertUnauthorized(response.statusCode(), headers(response), response.body(), target.path());
        }
        assertThat(stub.requests()).isEmpty();

        // Positive control: with a valid token the same request does reach the dropping backend.
        HttpResponse<String> forwarded = send(PROTECTED.getFirst(), "Bearer " + token("42"));
        assertThat(forwarded.statusCode()).isEqualTo(502);
    }

    @Test
    void verifiedSubjectIsStoredInTheExchangeForLaterFilters() {
        HttpResponse<String> response = send(PROTECTED.getFirst(), "Bearer " + token("9001"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().allValues(SUBJECT_HEADER)).containsExactly("9001");

        HttpResponse<String> rejected = send(PROTECTED.getFirst(), null);
        assertThat(rejected.statusCode()).isEqualTo(401);
        assertThat(rejected.headers().allValues(SUBJECT_HEADER)).isEmpty();
    }

    private static void assertUnauthorized(int status, Function<String, List<String>> header, String body, String path) {
        assertGatewayError(status, header, body, 401, "UNAUTHORIZED", "Authentication is required", path);
        assertThat(header.apply("WWW-Authenticate")).containsExactly("Bearer");
    }

    private static Set<String> headerNames(RecordedRequest request) {
        return request.headers().keySet().stream().map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }
}
