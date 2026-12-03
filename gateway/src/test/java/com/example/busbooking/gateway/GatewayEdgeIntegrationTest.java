package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayAssertions.assertEdgeResponseHeaders;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertGatewayError;
import static com.example.busbooking.gateway.support.GatewayAssertions.assertNotFound;
import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.example.busbooking.gateway.support.GatewayHttp;
import com.example.busbooking.gateway.support.RawHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.RecordedRequest;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestJwt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        // The Origin pass-through test needs an origin the edge CORS check allows.
        "gateway.cors.allowed-origins=https://app.example.test"})
class GatewayEdgeIntegrationTest {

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
    void forwardsOnePeerAddressAndOneTransportScheme() {
        HttpResponse<String> response = http.send(http.request("/api/trips")
                .header("X-Forwarded-For", "192.0.2.17")
                .header("X-Forwarded-Proto", "https")
                .GET().build());
        assertThat(response.statusCode()).isEqualTo(200);
        var forwarded = stub.onlyRequest();
        var peer = forwarded.headers("X-Forwarded-For");
        var scheme = forwarded.headers("X-Forwarded-Proto");
        assertThat(peer).containsExactly("127.0.0.1");
        assertThat(scheme).containsExactly("http");
        System.out.println("CLASSROOM_EVIDENCE forwarding peer_values=%d scheme_values=%d peer_verified=%b".formatted(
                peer.size(), scheme.size(), peer.equals(List.of("127.0.0.1"))));
    }

    // Review Focus 2
    @Test
    void clientForwardingHeadersAreReplaced() {
        HttpResponse<String> response = http.send(http.request("/api/trips")
                .header("X-Forwarded-For", "6.6.6.6")
                .header("Forwarded", "for=6.6.6.6")
                .header("X-Real-IP", "6.6.6.6")
                .header("X-Forwarded-Host", "evil")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Port", "443")
                .header("X-Forwarded-Prefix", "/evil")
                .header("X-Request-Id", "client-id")
                .header("X-Client-IP", "6.6.6.6")
                .header("True-Client-IP", "6.6.6.6")
                .header("X-Cluster-Client-IP", "6.6.6.6")
                .header("X-Original-Forwarded-For", "6.6.6.6")
                .header("X-Original-URL", "/api/admin/users")
                .header("X-Original-Host", "evil")
                .header("X-Forwarded", "for=6.6.6.6")
                .header("Via", "1.1 evil")
                .header("X-HTTP-Method-Override", "DELETE")
                .header("X-HTTP-Method", "DELETE")
                .header("X-Method-Override", "DELETE")
                .GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        RecordedRequest received = stub.onlyRequest();
        assertThat(received.method()).isEqualTo("GET");
        for (String dropped : List.of("X-Client-IP", "True-Client-IP", "X-Cluster-Client-IP",
                "X-Original-Forwarded-For", "X-Original-URL", "X-Original-Host", "X-Forwarded", "Via",
                "X-HTTP-Method-Override", "X-HTTP-Method", "X-Method-Override")) {
            assertThat(received.headers(dropped)).as(dropped).isEmpty();
        }
        assertThat(received.headers("X-Forwarded-For")).containsExactly("127.0.0.1");
        assertThat(received.headers("X-Forwarded-Proto")).containsExactly("http");
        assertThat(received.headers("Forwarded")).isEmpty();
        assertThat(received.headers("X-Real-IP")).isEmpty();
        assertThat(received.headers("X-Forwarded-Host")).isEmpty();
        assertThat(received.headers("X-Forwarded-Port")).isEmpty();
        assertThat(received.headers("X-Forwarded-Prefix")).isEmpty();
        List<String> requestIds = received.headers("X-Request-Id");
        assertThat(requestIds).hasSize(1).doesNotContain("client-id");
        assertThatCode(() -> UUID.fromString(requestIds.getFirst())).doesNotThrowAnyException();
    }

    @Test
    void responseCarriesRequestIdAndSingleSecurityHeaders() {
        stub.respond("GET", "/api/trips", StubResponse.json(200, "{\"content\":[]}")
                .withHeader("X-Content-Type-Options", "nosniff")
                .withHeader("X-Frame-Options", "SAMEORIGIN")
                .withHeader("Server", "stub"));

        HttpResponse<String> response = http.get("/api/trips");

        assertThat(response.statusCode()).isEqualTo(200);
        String requestId = assertEdgeResponseHeaders(headers(response));
        assertThat(requestId).isEqualTo(stub.onlyRequest().header("X-Request-Id").orElseThrow());
    }

    @Test
    void plainHttpResponsesHaveNoHsts() {
        HttpResponse<String> routed = http.get("/api/trips");
        HttpResponse<String> notFound = http.get("/api/unknown");

        assertThat(routed.statusCode()).isEqualTo(200);
        assertThat(headers(routed).apply("Strict-Transport-Security")).isEmpty();
        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(headers(notFound).apply("Strict-Transport-Security")).isEmpty();
    }

    @Test
    void hstsFromTheBackendIsRemovedOverPlainHttp() {
        // HSTS over plain HTTP is meaningless, and the backend is not the one who decides it.
        stub.respond("GET", "/api/trips", StubResponse.json(200, "{\"content\":[]}")
                .withHeader("Strict-Transport-Security", "max-age=31536000"));

        HttpResponse<String> response = http.get("/api/trips");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(headers(response).apply("Strict-Transport-Security")).isEmpty();
    }

    @Test
    void gatewayGeneratedErrorsAlsoCarryRequestIdAndSecurityHeaders() {
        HttpResponse<String> notFound = http.get("/api/unknown");
        assertNotFound(notFound.statusCode(), headers(notFound), notFound.body(), "/api/unknown");

        RawHttp.Response rejected = RawHttp.get(port, "/api//trips");
        assertGatewayError(rejected.status(), rejected::headers, rejected.bodyText(),
                400, "INVALID_REQUEST", "Request cannot be processed", "/api//trips");

        HttpResponse<String> unsupported = http.send(http.request("/api/bookings")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("x")).build());
        assertGatewayError(unsupported.statusCode(), headers(unsupported), unsupported.body(),
                415, "UNSUPPORTED_MEDIA_TYPE", "Request cannot be processed", "/api/bookings");

        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void largeJsonResponseIsGzippedOnRequestAndSmallOneIsNot() throws IOException {
        String large = "{\"items\":\"" + "x".repeat(5 * 1024) + "\"}";
        String small = "{\"items\":\"" + "y".repeat(180) + "\"}";
        stub.respond("GET", "/api/trips", StubResponse.json(200, large));
        stub.respond("GET", "/api/locations", StubResponse.json(200, small));

        HttpResponse<byte[]> compressed = http.sendForBytes(http.request("/api/trips")
                .header("Accept-Encoding", "gzip").GET().build());
        assertThat(compressed.statusCode()).isEqualTo(200);
        assertThat(compressed.headers().allValues("Content-Encoding")).containsExactly("gzip");
        assertThat(gunzip(compressed.body())).isEqualTo(large);

        HttpResponse<byte[]> plain = http.sendForBytes(http.request("/api/locations")
                .header("Accept-Encoding", "gzip").GET().build());
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.headers().allValues("Content-Encoding")).isEmpty();
        assertThat(new String(plain.body(), StandardCharsets.UTF_8)).isEqualTo(small);

        HttpResponse<byte[]> notRequested = http.sendForBytes(http.request("/api/trips").GET().build());
        assertThat(notRequested.headers().allValues("Content-Encoding")).isEmpty();
        assertThat(new String(notRequested.body(), StandardCharsets.UTF_8)).isEqualTo(large);
    }

    @Test
    void alreadyGzippedBackendResponseIsNotCompressedTwice() throws IOException {
        StringBuilder json = new StringBuilder("{\"items\":\"");
        Random random = new Random(42);
        for (int i = 0; i < 6000; i++) {
            json.append((char) ('a' + random.nextInt(26)));
        }
        String original = json.append("\"}").toString();
        ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipped)) {
            gzip.write(original.getBytes(StandardCharsets.UTF_8));
        }
        assertThat(gzipped.size()).as("compressed body still over the 1 KB threshold").isGreaterThan(1024);
        stub.respond("GET", "/api/trips", new StubResponse(200, Map.of("Content-Type", List.of("application/json"),
                "Content-Encoding", List.of("gzip")), gzipped.toByteArray(), Duration.ZERO));

        HttpResponse<byte[]> response = http.sendForBytes(http.request("/api/trips")
                .header("Accept-Encoding", "gzip").GET().build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().allValues("Content-Encoding")).containsExactly("gzip");
        assertThat(response.body()).isEqualTo(gzipped.toByteArray());
        assertThat(gunzip(response.body())).isEqualTo(original);
    }

    // Review Focus 3
    @Test
    void backendCacheControlPassesThroughUntouched() {
        stub.respond("GET", "/api/trips/1", StubResponse.json(200, "{}").withHeader("Cache-Control", "no-store"));
        stub.respond("GET", "/api/trips/2", StubResponse.json(200, "{}").withHeader("Cache-Control", "public, max-age=60"));

        assertThat(http.get("/api/trips/1").headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(http.get("/api/trips/2").headers().allValues("Cache-Control")).containsExactly("public, max-age=60");
        assertThat(http.get("/api/trips/3").headers().allValues("Cache-Control")).isEmpty();
    }

    @Test
    void authorizationIdempotencyKeyAndOriginReachBackendUnchanged() {
        String authorization = TestJwt.bearer();
        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Content-Type", "application/json")
                .header("Authorization", authorization)
                .header("Idempotency-Key", "6f1c2e8a-key")
                .header("Origin", "https://app.example.test")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        assertThat(response.statusCode()).isEqualTo(200);
        RecordedRequest received = stub.onlyRequest();
        assertThat(received.headers("Authorization")).containsExactly(authorization);
        assertThat(received.headers("Idempotency-Key")).containsExactly("6f1c2e8a-key");
        assertThat(received.headers("Origin")).containsExactly("https://app.example.test");
    }

    // Review Focus 1
    @ParameterizedTest
    @ValueSource(strings = {"/api/trips/../admin/users", "/api/trips/%2e%2e/admin", "/api//trips", "/api/trips%2f1",
            "/api/trips%2F1", "/api/trips;x=1", "/api/trips%3bx=1", "/api/trips%5c1", "/api/trips/%00",
            "/api/trips/%2E%2E/admin", "/api/trips%3B", "/api/trips%5C1", "/api/admin/..",
            "/api/trips/.", "/api/trips/./1", "/./api/trips", "/api/trips%252e%252e", "/api/%25",
            "/api/trips/.."})
    void suspiciousPathsAre400BeforeRouting(String rawPath) {
        RawHttp.Response response = RawHttp.get(port, rawPath);

        assertGatewayError(response.status(), response::headers, response.bodyText(),
                400, "INVALID_REQUEST", "Request cannot be processed", rawPath);
        assertThat(stub.requests()).isEmpty();
    }

    /**
     * Requests that Reactor Netty (backslash, invalid Host, over-long request line) or Spring's
     * request adapter (characters java.net.URI rejects, malformed escapes) refuse before any WebFilter
     * runs still get the standard JSON error and edge headers.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/api/trips|x", "/api/trips{x}", "/api/trips^", "/api/trips%zz", "/api/trips/%",
            "/api/trips\\1"})
    void requestsRejectedBelowTheFiltersStillGetTheStandardError(String rawPath) {
        RawHttp.Response response = RawHttp.get(port, rawPath);

        assertGatewayError(response.status(), response::headers, response.bodyText(),
                400, "INVALID_REQUEST", "Request cannot be processed", rawPath);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void invalidHostAndOverlongRequestLineGetTheStandardError() {
        RawHttp.Response badHost = RawHttp.exchange(port, "GET /api/trips HTTP/1.1\r\nHost: bad host:x", new byte[0]);
        assertGatewayError(badHost.status(), badHost::headers, badHost.bodyText(),
                400, "INVALID_REQUEST", "Request cannot be processed", "/api/trips");

        String longPath = "/api/trips/" + "1".repeat(5000);
        RawHttp.Response tooLong = RawHttp.get(port, longPath);
        assertThat(tooLong.status()).isEqualTo(414);
        assertThat(tooLong.headers("Content-Type")).containsExactly("application/json");
        assertThat(tooLong.headers("Cache-Control")).containsExactly("no-store");
        assertEdgeResponseHeaders(tooLong::headers);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void queryStringsAreNotInspectedByThePathGuard() {
        RawHttp.Response response = RawHttp.get(port, "/api/locations?q=..%2F%2e;%5c%00//");

        assertThat(response.status()).isEqualTo(200);
        assertThat(stub.onlyRequest().rawQuery()).isEqualTo("q=..%2F%2e;%5c%00//");
    }

    @Test
    void pipelinedRejectedRequestsAreAttributedInOrder() throws IOException {
        byte[] raw;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET /api/trips|first HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                    + "GET /api/trips|second HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            raw = socket.getInputStream().readAllBytes();
        }
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        int first = text.indexOf("\"path\":\"/api/trips|first\"");
        int second = text.indexOf("\"path\":\"/api/trips|second\"");
        assertThat(first).as("first response").isNotNegative();
        assertThat(second).as("second response").isGreaterThan(first);
    }

    @Test
    void bodiesOnBodylessRoutesAre413() {
        // Rejected from the declared length alone, so the body is never sent.
        RawHttp.Response declared = RawHttp.headOnly(port, """
                GET /api/trips HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Length: 5""");
        assertGatewayError(declared.status(), declared::headers, declared.bodyText(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/trips");

        // A chunked body is only counted while it is forwarded, which on a protected route happens after
        // RequireJwt: with a valid token it is a 413 (without one it is a 401, see EdgeJwtIntegrationTest).
        RawHttp.Response chunkedDelete = RawHttp.exchange(port, """
                DELETE /api/bookings/1 HTTP/1.1\r
                Host: 127.0.0.1\r
                Authorization: %s\r
                Transfer-Encoding: chunked""".formatted(TestJwt.bearer()),
                chunked("x".repeat(100).getBytes(StandardCharsets.US_ASCII), 50));
        assertGatewayError(chunkedDelete.status(), chunkedDelete::headers, chunkedDelete.bodyText(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/bookings/1");

        // A declared Content-Length over the limit is a 413 before the token is looked at (none is sent).
        RawHttp.Response selfRead = RawHttp.headOnly(port, """
                GET /api/users/me HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Length: 2""");
        assertGatewayError(selfRead.status(), selfRead::headers, selfRead.bodyText(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/users/me");

        Awaitility.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(stub.requests()).isEmpty());
    }

    @Test
    void bodylessRequestsOnBodylessRoutesStillPass() {
        assertThat(RawHttp.exchange(port, """
                GET /api/trips HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Length: 0""", new byte[0]).status()).isEqualTo(200);
        assertThat(RawHttp.exchange(port, "GET /api/users/me HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: "
                + TestJwt.bearer(), new byte[0]).status()).isEqualTo(200);
        assertThat(RawHttp.exchange(port, "DELETE /api/bookings/1 HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: "
                + TestJwt.bearer(), new byte[0]).status()).isEqualTo(200);
        assertThat(stub.requests()).hasSize(3);
    }

    @Test
    void declaredBodyOverLimitIs413() {
        // Rejected from the declared length alone: the body is never sent, and the read would time out
        // if the gateway waited for it.
        RawHttp.Response response = RawHttp.headOnly(port, """
                POST /api/auth/login HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Type: application/json\r
                Content-Length: 4097""");

        assertGatewayError(response.status(), response::headers, response.bodyText(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/auth/login");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void keepAliveClientSendingACompleteOverLimitBodyReads413AndKeepsItsConnection() throws IOException {
        // The common real case: a keep-alive client writes the whole body it declared before reading.
        byte[] body = jsonOfSize(4097);
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            RawHttp.Response response = RawHttp.exchange(socket, """
                    POST /api/auth/login HTTP/1.1\r
                    Host: 127.0.0.1\r
                    Content-Type: application/json\r
                    Content-Length: %d""".formatted(body.length), body);
            assertGatewayError(response.status(), response::headers, response.bodyText(),
                    413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/auth/login");
            assertThat(stub.requests()).isEmpty();

            // The unread body was discarded, not parsed as a request: the same connection serves the next one.
            RawHttp.Response next = RawHttp.exchange(socket, "GET /api/trips HTTP/1.1\r\nHost: 127.0.0.1",
                    new byte[0]);
            assertThat(next.status()).isEqualTo(200);
            assertThat(stub.onlyRequest().rawPath()).isEqualTo("/api/trips");
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void chunkedBodyOverLimitIs413(CapturedOutput output) {
        RawHttp.Response response = RawHttp.exchange(port, """
                POST /api/auth/login HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Type: application/json\r
                Transfer-Encoding: chunked""", chunked(jsonOfSize(6000), 1000));

        assertGatewayError(response.status(), response::headers, response.bodyText(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/auth/login");
        // The backend may have seen the start of the body, but never a complete request.
        Awaitility.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(stub.requests()).isEmpty());
        // The aborted upstream request is expected: no library WARN or stack trace for it.
        assertThat(output.getAll()).doesNotContain("HttpClientConnect", "\tat ");
    }

    @Test
    void bodyExactlyAtLimitPasses() {
        byte[] body = jsonOfSize(4096);
        HttpResponse<String> declared = http.send(http.request("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
        assertThat(declared.statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().body()).isEqualTo(body);

        stub.reset();
        RawHttp.Response chunked = RawHttp.exchange(port, """
                POST /api/auth/login HTTP/1.1\r
                Host: 127.0.0.1\r
                Content-Type: application/json\r
                Transfer-Encoding: chunked""", chunked(body, 1000));
        assertThat(chunked.status()).isEqualTo(200);
        assertThat(stub.onlyRequest().body()).isEqualTo(body);
    }

    @Test
    void adminBodyLimitIs16KB() {
        byte[] atLimit = jsonOfSize(16384);
        HttpResponse<String> passes = http.send(http.request("/api/admin/locations")
                .header("Content-Type", "application/json")
                .header("Authorization", TestJwt.bearer())
                .POST(HttpRequest.BodyPublishers.ofByteArray(atLimit)).build());
        assertThat(passes.statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().body()).isEqualTo(atLimit);

        stub.reset();
        HttpResponse<String> tooLarge = http.send(http.request("/api/admin/locations")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(jsonOfSize(16385))).build());
        assertGatewayError(tooLarge.statusCode(), headers(tooLarge), tooLarge.body(),
                413, "PAYLOAD_TOO_LARGE", "Request body is too large", "/api/admin/locations");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void nonJsonWriteIs415() {
        HttpResponse<String> textPlain = http.send(http.request("/api/bookings")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
        assertGatewayError(textPlain.statusCode(), headers(textPlain), textPlain.body(),
                415, "UNSUPPORTED_MEDIA_TYPE", "Request cannot be processed", "/api/bookings");

        HttpResponse<String> missing = http.send(http.request("/api/bookings")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
        assertGatewayError(missing.statusCode(), headers(missing), missing.body(),
                415, "UNSUPPORTED_MEDIA_TYPE", "Request cannot be processed", "/api/bookings");

        for (String contentType : List.of("*/*", "application/*", "application/xml", "not a media type")) {
            HttpResponse<String> response = http.send(http.request("/api/admin/trips/1")
                    .header("Content-Type", contentType)
                    .PUT(HttpRequest.BodyPublishers.ofString("{}")).build());
            assertGatewayError(response.statusCode(), headers(response), response.body(),
                    415, "UNSUPPORTED_MEDIA_TYPE", "Request cannot be processed", "/api/admin/trips/1");
        }
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void jsonWithCharsetPasses() {
        HttpResponse<String> response = http.send(http.request("/api/bookings")
                .header("Content-Type", "application/json;charset=UTF-8")
                .header("Authorization", TestJwt.bearer())
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().header("Content-Type")).contains("application/json;charset=UTF-8");
    }

    @Test
    void bodylessDeleteNeedsNoContentType() {
        assertThat(http.send(http.request("/api/bookings/1").header("Authorization", TestJwt.bearer()).DELETE().build())
                .statusCode()).isEqualTo(200);
        assertThat(stub.onlyRequest().method()).isEqualTo("DELETE");

        stub.reset();
        assertThat(http.send(http.request("/api/admin/trips/1").header("Authorization", TestJwt.bearer()).DELETE().build())
                .statusCode()).isEqualTo(200);
        assertThat(http.send(http.request("/api/admin/trips?page=0").header("Authorization", TestJwt.bearer()).GET().build())
                .statusCode()).isEqualTo(200);
        assertThat(stub.requests()).hasSize(2);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void accessLogHasOneLinePerRequestWithoutQueryOrSecrets(CapturedOutput output) {
        HttpResponse<String> response = http.send(http.request("/api/trips?token=abc&page=0")
                .header("Authorization", "Bearer secret-token-value")
                .GET().build());
        assertThat(response.statusCode()).isEqualTo(200);
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();

        HttpResponse<String> rejected = http.get("/api/unknown?token=abc");
        String rejectedId = rejected.headers().firstValue("X-Request-Id").orElseThrow();

        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(linesContaining(output, requestId)).singleElement().satisfies(line -> assertThat(line)
                    .contains("INFO", "requestId=" + requestId, "method=GET", "path=/api/trips ",
                            "route=catalog-read", "status=200", "durationMs="));
            assertThat(linesContaining(output, rejectedId)).singleElement().satisfies(line -> assertThat(line)
                    .contains("WARN", "requestId=" + rejectedId, "method=GET", "path=/api/unknown ", "route=-",
                            "status=404", "reason=NOT_FOUND"));
        });
        assertThat(output.getAll()).doesNotContain("token=abc", "secret-token-value");
    }

    private static List<String> linesContaining(CapturedOutput output, String text) {
        return output.getAll().lines().filter(line -> line.contains(text)).toList();
    }

    /** A JSON document of exactly {@code size} bytes. */
    private static byte[] jsonOfSize(int size) {
        String prefix = "{\"pad\":\"";
        String suffix = "\"}";
        return (prefix + "p".repeat(size - prefix.length() - suffix.length()) + suffix).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] chunked(byte[] body, int chunkSize) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int offset = 0; offset < body.length; offset += chunkSize) {
            int length = Math.min(chunkSize, body.length - offset);
            out.writeBytes((Integer.toHexString(length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body, offset, length);
            out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.writeBytes("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static String gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
