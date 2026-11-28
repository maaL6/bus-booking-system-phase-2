package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.GatewayAssertions;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import com.example.busbooking.gateway.support.TestKeystore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Profile {@code tls} with {@code gateway.tls.hsts-max-age-seconds=0} (what a development setup uses so
 * the browser does not pin every localhost port to HTTPS): over HTTPS the gateway sends no HSTS header at
 * all, on proxied responses, gateway errors and low-level errors, and removes one sent by the backend.
 * It never sends {@code max-age=0}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "management.server.port=0", "gateway.tls.hsts-max-age-seconds=0" })
@ActiveProfiles("tls")
class TlsHstsDisabledIntegrationTest {

    static final StubBackend stub = StubBackend.start();

    @TempDir static Path tempDir;
    static TestKeystore keystore;

    @BeforeAll
    static void generateKeystore() throws Exception {
        keystore = TestKeystore.create(tempDir);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("server.ssl.key-store", () -> keystore.path().toString());
        registry.add("server.ssl.key-store-password", () -> keystore.password());
    }

    @LocalServerPort int port;

    @BeforeEach
    void setUp() {
        stub.reset();
    }

    @Test
    void proxiedResponseHasNoHstsAndTheBackendValueIsRemoved() throws Exception {
        stub.respond("GET", "/api/trips", StubResponse.json(200, "{\"content\":[]}")
                .withHeader("Strict-Transport-Security", "max-age=1"));

        HttpResponse<String> response = get("/api/trips");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.sslSession()).isPresent();
        assertThat(stub.onlyRequest().headers("X-Forwarded-Proto")).containsExactly("https");
        assertThat(headers(response).apply("Strict-Transport-Security")).isEmpty();
        GatewayAssertions.assertEdgeResponseHeaders(headers(response));
    }

    @Test
    void gatewayErrorHasNoHsts() throws Exception {
        HttpResponse<String> response = get("/api/unknown");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(headers(response).apply("Strict-Transport-Security")).isEmpty();
    }

    @Test
    void lowLevelErrorHasNoHsts() throws Exception {
        try (SSLSocket socket = (SSLSocket) keystore.sslContext().getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET /api\\trips HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String text = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);

            assertThat(text).startsWith("HTTP/1.1 400");
            assertThat(text.toLowerCase()).doesNotContain("strict-transport-security");
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).sslContext(keystore.sslContext()).build();
        return client.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
