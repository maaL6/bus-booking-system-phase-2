package com.example.busbooking.gateway;

import static com.example.busbooking.gateway.support.GatewayHttp.headers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.busbooking.gateway.support.GatewayAssertions;
import com.example.busbooking.gateway.support.StubBackend;
import com.example.busbooking.gateway.support.StubBackend.StubResponse;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The opt-in {@code tls} profile: the edge port speaks TLS (1.3 and 1.2 only) with a keystore given by
 * the environment, while the management port stays plain HTTP. The keystore is a throwaway one made at
 * runtime with the {@code keytool} of the running JDK; nothing is committed. The test client trusts
 * only that one certificate, and only inside this class.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@ActiveProfiles("tls")
class TlsProfileIntegrationTest {

    static final String HSTS = "max-age=31536000; includeSubDomains";

    static final StubBackend stub = StubBackend.start();

    @TempDir static Path tempDir;
    static Path keystore;
    static String keystorePassword;

    @BeforeAll
    static void generateKeystore() throws Exception {
        keystore = tempDir.resolve("gateway-test.p12");
        keystorePassword = UUID.randomUUID().toString().replace("-", "");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        ProcessBuilder builder = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "gateway",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "1", "-dname", "CN=localhost",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass:env", "TEST_KEYSTORE_PASSWORD")
                .redirectErrorStream(true);
        builder.environment().put("TEST_KEYSTORE_PASSWORD", keystorePassword);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("keytool finished").isTrue();
        assertThat(process.exitValue()).as("keytool output: %s", output).isZero();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
        registry.add("server.ssl.key-store", () -> keystore.toString());
        registry.add("server.ssl.key-store-password", () -> keystorePassword);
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
        try (SSLSocket socket = (SSLSocket) sslContext().getSocketFactory().createSocket("localhost", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET /api\\trips HTTP/1.1\r\nHost: localhost:" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String text = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);

            assertThat(text).startsWith("HTTP/1.1 400");
            assertThat(text.toLowerCase(Locale.ROOT).split("strict-transport-security: ", -1))
                    .as("exactly one HSTS header").hasSize(2);
            assertThat(text).contains("Strict-Transport-Security: " + HSTS + "\r\n");
        }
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
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET /api/trips HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String text = new String(readUntilClosed(socket.getInputStream()), StandardCharsets.ISO_8859_1);
            assertThat(text).as("bytes received by a plain HTTP client").doesNotStartWith("HTTP/1.1 2");
            assertThat(text).doesNotContain("\"stub\"");
        }
        HttpClient plain = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/trips"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        assertThatThrownBy(() -> plain.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(IOException.class);
        assertThat(stub.requests()).isEmpty();
    }

    /**
     * A JDK client cannot offer TLSv1.1 without relaxing {@code jdk.tls.disabledAlgorithms} for the whole
     * JVM, so this proves the requirement in two ways: the configured protocols are exactly TLSv1.3 and
     * TLSv1.2; and a hand-built TLSv1.1 ClientHello is answered with an alert, while the same bytes with
     * the TLSv1.2 version are answered with a ServerHello (so the refusal is about the protocol version).
     * {@link #tls12AndTls13ClientsBothConnect()} covers the versions that must work.
     */
    @Test
    void tls11IsRefused() throws Exception {
        assertThat(serverProperties.getSsl().getEnabledProtocols()).containsExactly("TLSv1.3", "TLSv1.2");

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
        HttpClient.Builder client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).sslContext(sslContext());
        if (protocol != null) {
            SSLParameters parameters = new SSLParameters();
            parameters.setProtocols(new String[] {protocol});
            client.sslParameters(parameters);
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://localhost:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET();
        for (int i = 0; i < extraHeaders.length; i += 2) {
            request.header(extraHeaders[i], extraHeaders[i + 1]);
        }
        return client.build().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** An SSL context of this test only, trusting just the certificate of the generated keystore. */
    private static SSLContext sslContext() throws Exception {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            trusted.load(in, keystorePassword.toCharArray());
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), new SecureRandom());
        return context;
    }

    private static byte[] readUntilClosed(InputStream in) throws IOException {
        try {
            return in.readAllBytes();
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
