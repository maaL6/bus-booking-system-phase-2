package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.busbooking.gateway.support.GatewayAssertions;
import com.example.busbooking.gateway.support.RawHttp;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.TestJwt;
import com.example.busbooking.gateway.support.TestKeystore;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import io.netty.buffer.ByteBufAllocator;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.netty.http.server.HttpServer;
import reactor.netty.tcp.SslProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.reactor.netty.NettyServerCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The opt-in {@code tls} profile: the edge port speaks TLS (1.3 and 1.2 only) with a keystore given by
 * the environment, while the management port stays plain HTTP. The keystore is a throwaway one made at
 * runtime with the {@code keytool} of the running JDK; nothing is committed. The test client trusts
 * only that one certificate, and only inside this class.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "management.server.port=0", "gateway.cors.allowed-origins=" + TlsProfileIntegrationTest.ALLOWED_ORIGIN })
@ActiveProfiles("tls")
class TlsProfileIntegrationTest {

    static final String HSTS = "max-age=31536000; includeSubDomains";
    static final String ALLOWED_ORIGIN = "https://app.example";

    static final StubBackend stub = StubBackend.start();

    @TempDir static Path tempDir;
    static TestKeystore keystore;

    @BeforeAll
    static void generateKeystore() throws Exception {
        keystore = TestKeystore.create(tempDir);
    }

    /** Remembers the Netty server as Spring Boot finally configured it (this customizer runs last). */
    static final AtomicReference<HttpServer> nettyServer = new AtomicReference<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class CaptureNettyServer {
        @Bean
        NettyServerCustomizer captureNettyServer() {
            return new LastNettyServerCustomizer();
        }
    }

    static final class LastNettyServerCustomizer implements NettyServerCustomizer, Ordered {
        @Override
        public HttpServer apply(HttpServer server) {
            nettyServer.set(server);
            return server;
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("server.ssl.key-store", () -> keystore.path().toString());
        registry.add("server.ssl.key-store-password", () -> keystore.password());
    }

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;
    @Autowired ServerProperties serverProperties;

    @BeforeEach
    void setUp() {
        stub.reset();
    }

    @Test
    void httpsRequestIsRoutedAndBackendSeesHttpsProto() throws Exception {
        HttpResponse<String> response = https(null, "/api/trips", "X-Forwarded-Proto", "http");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.sslSession()).isPresent();
        assertThat(stub.onlyRequest().headers("X-Forwarded-Proto")).containsExactly("https");
        assertThat(stub.onlyRequest().headers("X-Forwarded-For")).containsExactly("127.0.0.1");
    }

    @Test
    void httpsResponseCarriesHsts() throws Exception {
        HttpResponse<String> response = https(null, "/api/trips");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
        GatewayAssertions.assertEdgeResponseHeaders(headers(response));
    }

    @Test
    void httpsErrorResponsesCarryHstsToo() throws Exception {
        HttpResponse<String> response = https(null, "/api/unknown");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void lowLevelErrorsOverHttpsCarryHstsToo() throws Exception {
        // A backslash in the path is rejected by Reactor Netty before any WebFilter runs.
        try (SSLSocket socket = (SSLSocket) sslContext().getSocketFactory().createSocket("127.0.0.1", port)) {
            RawHttp.Response response = RawHttp.exchange(socket,
                    "GET /api\\trips HTTP/1.1\r\nHost: 127.0.0.1:" + port, new byte[0]);

            assertThat(response.status()).isEqualTo(400);
            assertThat(response.headers("Strict-Transport-Security")).containsExactly(HSTS);
        }
    }

    @Test
    void edge401OverHttpsCarriesHstsOnceAndBearerChallenge() throws Exception {
        HttpResponse<String> response = send(null, "GET", "/api/users/me");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(headers(response).apply("WWW-Authenticate")).containsExactly("Bearer");
        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void protectedRouteWithValidTokenOverHttpsIsProxiedWithHsts() throws Exception {
        HttpResponse<String> response = send(null, "GET", "/api/users/me", "Authorization", TestJwt.bearer());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
        assertThat(stub.onlyRequest().headers("X-Forwarded-Proto")).containsExactly("https");
    }

    @Test
    void corsPreflightOverHttpsCarriesHsts() throws Exception {
        HttpResponse<String> response = send(null, "OPTIONS", "/api/bookings", "Origin", ALLOWED_ORIGIN,
                "Access-Control-Request-Method", "POST",
                "Access-Control-Request-Headers", "authorization,content-type");

        assertThat(response.statusCode()).isBetween(200, 299);
        assertThat(headers(response).apply("Access-Control-Allow-Origin")).containsExactly(ALLOWED_ORIGIN);
        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void corsRejectionOverHttpsCarriesHsts() throws Exception {
        HttpResponse<String> response = send(null, "GET", "/api/trips", "Origin", "https://evil.example");

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(headers(response).apply("Access-Control-Allow-Origin")).isEmpty();
        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void backendHstsDoesNotDuplicateOrOverrideTheGatewayValue() throws Exception {
        // Once the gateway reports https, the backend's own Spring Security starts sending HSTS as well.
        stub.respond("GET", "/api/trips", StubResponse.json(200, "{\"content\":[]}")
                .withHeader("Strict-Transport-Security", "max-age=1"));

        HttpResponse<String> response = https(null, "/api/trips");

        assertThat(headers(response).apply("Strict-Transport-Security")).containsExactly(HSTS);
    }

    @Test
    void plainHttpOnTheTlsPortIsNotServed() throws Exception {
        // The server must end the connection without sending any HTTP response, and promptly: a hang
        // (read timeout) fails this test just like a 2xx would.
        long start = System.nanoTime();
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET /api/trips HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            byte[] received = readUntilClosed(socket.getInputStream());
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("time until the server closed")
                    .isLessThan(Duration.ofSeconds(5));
            assertThat(new String(received, StandardCharsets.ISO_8859_1)).as("bytes received").isEmpty();
        }

        HttpClient plain = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/trips"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        long clientStart = System.nanoTime();
        assertThatThrownBy(() -> plain.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class).isNotInstanceOf(HttpTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - clientStart)).as("time until the client failed")
                .isLessThan(Duration.ofSeconds(5));
        assertThat(stub.requests()).isEmpty();
    }

    /**
     * A JDK client cannot offer TLSv1.1 without relaxing {@code jdk.tls.disabledAlgorithms} for the whole
     * JVM, so this proves the requirement in two ways. The assertions on the protocols enabled on the
     * running server's SSL engine and on the bound property are the ones that guard the configuration (a
     * modern JDK refuses TLSv1.1 anyway, so the ClientHello below alone would not notice a config that
     * dropped the restriction). The hand-built TLSv1.1 ClientHello is answered with an alert while the
     * same bytes with the TLSv1.2 version get a ServerHello, so the refusal is about the version; it relies
     * on cipher suites 0xC02F and 0xC013 (ECDHE-RSA) staying available in the JDK.
     * {@link #tls12AndTls13ClientsBothConnect()} covers the versions that must work.
     */
    @Test
    void tls11IsRefused() throws Exception {
        assertThat(serverProperties.getSsl().getEnabledProtocols()).containsExactly("TLSv1.3", "TLSv1.2");
        SslProvider sslProvider = nettyServer.get().configuration().sslProvider();
        assertThat(sslProvider).as("SSL provider of the running Netty server").isNotNull();
        SSLEngine engine = sslProvider.getSslContext().newEngine(ByteBufAllocator.DEFAULT);
        assertThat(engine.getEnabledProtocols()).containsExactlyInAnyOrder("TLSv1.3", "TLSv1.2");

        assertThat(firstRecordType(clientHello(0x0303))).as("TLSv1.2 ClientHello gets a ServerHello")
                .isEqualTo(new int[] {0x16, 0x02});
        int[] refused = firstRecordType(clientHello(0x0302));
        assertThat(refused[0]).as("TLSv1.1 ClientHello gets an alert record").isEqualTo(0x15);
    }

    @Test
    void tls12AndTls13ClientsBothConnect() throws Exception {
        HttpResponse<String> tls12 = https("TLSv1.2", "/api/trips");
        HttpResponse<String> tls13 = https("TLSv1.3", "/api/trips");

        assertThat(tls12.statusCode()).isEqualTo(200);
        assertThat(tls12.sslSession().orElseThrow().getProtocol()).isEqualTo("TLSv1.2");
        assertThat(tls13.statusCode()).isEqualTo(200);
        assertThat(tls13.sslSession().orElseThrow().getProtocol()).isEqualTo("TLSv1.3");
    }

    @Test
    void managementPortStaysPlainHttp() throws Exception {
        HttpClient plain = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> health = plain.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + "/actuator/health"))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(GatewayAssertions.JSON.readTree(health.body()).get("status").asString()).isEqualTo("UP");
        assertThat(serverProperties.getSsl().isEnabled()).isTrue();
    }

    /** Request to the TLS port; {@code protocol} limits the client to one TLS version when not null. */
    private HttpResponse<String> https(String protocol, String path, String... extraHeaders) throws Exception {
        return send(protocol, "GET", path, extraHeaders);
    }

    private HttpResponse<String> send(String protocol, String method, String path, String... extraHeaders)
            throws Exception {
        HttpClient.Builder client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).sslContext(sslContext());
        if (protocol != null) {
            SSLParameters parameters = new SSLParameters();
            parameters.setProtocols(new String[] {protocol});
            client.sslParameters(parameters);
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).method(method, HttpRequest.BodyPublishers.noBody());
        for (int i = 0; i < extraHeaders.length; i += 2) {
            request.header(extraHeaders[i], extraHeaders[i + 1]);
        }
        return client.build().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static SSLContext sslContext() throws Exception {
        return keystore.sslContext();
    }

    /** Everything read until the server closes; a reset counts as closed, a read timeout is rethrown. */
    private static byte[] readUntilClosed(InputStream in) throws IOException {
        try {
            return in.readAllBytes();
        }
        catch (SocketTimeoutException ex) {
            throw ex;
        }
        catch (IOException ex) {
            return new byte[0]; // reset by peer: nothing was served
        }
    }

    /** First TLS record type and, for a handshake record, the handshake type; {@code {-1, -1}} if closed. */
    private int[] firstRecordType(byte[] hello) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(hello);
            socket.getOutputStream().flush();
            byte[] header = new byte[6];
            int read = 0;
            try {
                while (read < header.length) {
                    int n = socket.getInputStream().read(header, read, header.length - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
            }
            catch (IOException ex) {
                // connection reset
            }
            return new int[] {read > 0 ? header[0] & 0xff : -1, read > 5 ? header[5] & 0xff : -1};
        }
    }

    /** A minimal ClientHello offering two ECDHE-RSA suites, with the given client version. */
    private static byte[] clientHello(int version) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        out.writeShort(version);
        out.write(new byte[32]);
        out.writeByte(0); // session id
        out.writeShort(4); // TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256, TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA
        out.writeShort(0xC02F);
        out.writeShort(0xC013);
        out.writeByte(1);
        out.writeByte(0); // null compression
        out.writeShort(22); // extensions: supported_groups(secp256r1), ec_point_formats, signature_algorithms
        out.writeShort(0x000A);
        out.writeShort(4);
        out.writeShort(2);
        out.writeShort(0x0017);
        out.writeShort(0x000B);
        out.writeShort(2);
        out.writeByte(1);
        out.writeByte(0);
        out.writeShort(0x000D);
        out.writeShort(4);
        out.writeShort(2);
        out.writeShort(0x0401);
        byte[] hello = body.toByteArray();

        ByteArrayOutputStream record = new ByteArrayOutputStream();
        DataOutputStream rec = new DataOutputStream(record);
        rec.writeByte(0x16);
        rec.writeShort(0x0301);
        rec.writeShort(hello.length + 4);
        rec.writeByte(0x01);
        rec.writeByte(0);
        rec.writeShort(hello.length);
        rec.write(hello);
        return record.toByteArray();
    }
}
