package com.example.busbooking.integration;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

/**
 * Real Tomcat: the auth limiter keys on {@code request.getRemoteAddr()}, which Tomcat's RemoteIpValve
 * replaces only when {@code FORWARD_HEADERS_STRATEGY=native} and the TCP peer matches
 * {@code TRUSTED_PROXY_REGEX}. The client connects from 127.0.0.1 in every nested configuration.
 * Each nested class has its own context and closes it after its tests (one Hikari pool each).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "auth.rate-limit.login-limit=3")
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ForwardedClientIpIntegrationTest {
    private static final String BODY = "{\"email\":\"forwarded.ip.nobody@example.com\",\"password\":\"Password123\"}";

    @Nested
    @TestPropertySource(properties = {"FORWARD_HEADERS_STRATEGY=native", "TRUSTED_PROXY_REGEX=127\\\\.0\\\\.0\\\\.1"})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class TrustedPeer {
        @Value("${local.server.port}") int port;

        @Test
        void rateLimitIsKeyedByForwardedClient() throws Exception {
            for (int i = 0; i < 3; i++) {
                assertThat(login(port, "198.51.100.1").statusCode()).isNotEqualTo(429);
            }
            assertThat(login(port, "198.51.100.1").statusCode()).isEqualTo(429);
            assertThat(login(port, "198.51.100.2").statusCode()).isNotEqualTo(429);
        }

        @Test
        void clientValuesPrependedToTheForwardedHeaderCannotChooseTheKey() throws Exception {
            // Tomcat takes the rightmost value that does not match the trusted regex.
            for (int i = 1; i <= 3; i++) {
                assertThat(login(port, "203.0.113." + i + ", 198.51.100.9").statusCode()).isNotEqualTo(429);
            }
            assertThat(login(port, "203.0.113.4, 198.51.100.9").statusCode()).isEqualTo(429);
            assertThat(login(port, "198.51.100.9").statusCode()).isEqualTo(429);
        }
    }

    @Nested
    @TestPropertySource(properties = {"FORWARD_HEADERS_STRATEGY=native", "TRUSTED_PROXY_REGEX=10\\\\.255\\\\.255\\\\.255"})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class UntrustedPeer {
        @Value("${local.server.port}") int port;

        @Test
        void forwardedHeaderFromUntrustedPeerIsIgnored() throws Exception {
            assertForwardedHeadersCannotChooseTheKey(port);
        }
    }

    /**
     * An empty TRUSTED_PROXY_REGEX must reach RemoteIpValve.setInternalProxies("") and trust nobody. If it
     * were ever dropped as "no value", the valve would keep its private-range default, which includes the
     * 127.0.0.1 peer used here, and this test would fail.
     */
    @Nested
    @TestPropertySource(properties = "FORWARD_HEADERS_STRATEGY=native")
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class NativeWithoutTrustedProxy {
        @Value("${local.server.port}") int port;

        @Test
        void nativeStrategyWithoutTrustedRegexTrustsNobody() throws Exception {
            assertForwardedHeadersCannotChooseTheKey(port);
        }
    }

    @Nested
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class DefaultConfiguration {
        @Value("${local.server.port}") int port;

        @Test
        void forwardedHeadersAreIgnoredByDefault() throws Exception {
            assertForwardedHeadersCannotChooseTheKey(port);
        }
    }

    private static void assertForwardedHeadersCannotChooseTheKey(int port) throws Exception {
        for (int i = 1; i <= 3; i++) {
            assertThat(login(port, "198.51.100." + i).statusCode()).isNotEqualTo(429);
        }
        assertThat(login(port, "198.51.100.4").statusCode()).isEqualTo(429);
    }

    private static HttpResponse<String> login(int port, String forwardedFor) throws Exception {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            // 127.0.0.1 explicitly: "localhost" may resolve to ::1, which the trusted regex does not match.
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Forwarded", "for=\"" + forwardedFor + "\"")
                    .header("X-Real-IP", forwardedFor)
                    .POST(HttpRequest.BodyPublishers.ofString(BODY)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
