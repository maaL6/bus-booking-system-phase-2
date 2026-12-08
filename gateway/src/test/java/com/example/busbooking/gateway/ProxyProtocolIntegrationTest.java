package com.example.busbooking.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.busbooking.gateway.support.RawHttp;
import com.example.busbooking.gateway.support.StubBackend;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * {@code gateway.proxy-protocol=true}: the client address comes from the load balancer's PROXY header,
 * connections without one are refused, and the management port is not affected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.server.port=0", "gateway.proxy-protocol=true"})
class ProxyProtocolIntegrationTest {

    static final StubBackend stub = StubBackend.start();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("gateway.backend-uri", stub::uri);
    }

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;

    @BeforeEach
    void setUp() {
        stub.reset();
    }

    @Test
    void clientAddressComesFromTheProxyHeaderV1() throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.getOutputStream().write("PROXY TCP4 203.0.113.7 198.51.100.1 51000 8080\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            RawHttp.Response response = RawHttp.exchange(socket,
                    "GET /api/trips HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nX-Forwarded-For: 10.9.9.9", new byte[0]);

            assertThat(response.status()).isEqualTo(200);
        }
        assertThat(stub.onlyRequest().headers("X-Forwarded-For")).containsExactly("203.0.113.7");
    }

    @Test
    void clientAddressComesFromTheProxyHeaderV2() throws IOException {
        byte[] header = {
            // signature
            0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A,
            0x21,                               // version 2, command PROXY
            0x11,                               // TCP over IPv4
            0x00, 0x0C,                         // 12 address bytes follow
            (byte) 198, 51, 100, 23,            // source address
            (byte) 192, 0, 2, 1,                // destination address
            (byte) 0xC7, 0x38,                  // source port 51000
            0x1F, (byte) 0x90,                  // destination port 8080
        };
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.getOutputStream().write(header);
            RawHttp.Response response = RawHttp.exchange(socket,
                    "GET /api/locations HTTP/1.1\r\nHost: 127.0.0.1:" + port, new byte[0]);

            assertThat(response.status()).isEqualTo(200);
        }
        assertThat(stub.onlyRequest().headers("X-Forwarded-For")).containsExactly("198.51.100.23");
    }

    @Test
    void connectionWithoutAProxyHeaderIsClosedAndNeverReachesTheBackend() throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET /api/trips HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            assertThat(readUntilClosed(socket.getInputStream())).doesNotContain("200");
        }
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void managementPortStillAnswersPlainHttp() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + "/actuator/health/readiness"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
    }

    /** Everything the peer sends before it closes the connection; a reset counts as closed. */
    private static String readUntilClosed(InputStream in) throws IOException {
        try {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
        catch (SocketException reset) {
            return "";
        }
    }
}
