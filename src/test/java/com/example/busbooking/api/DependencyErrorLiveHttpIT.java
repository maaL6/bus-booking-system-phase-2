package com.example.busbooking.api;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

// Opt-in, like the other loopback HTTP smoke tests. Use a disposable busbooking_test database.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "spring.mail.host=127.0.0.1"})
@ActiveProfiles("test")
class DependencyErrorLiveHttpIT {
    private static final String PATH = "/api/auth/register";
    private static final String SMTP_EMAIL = "error.smtp.fixture@example.com";
    private static final String DB_EMAIL = "error.db.fixture@example.com";
    private static final String SMTP_MARKER = "smtp-fixture-unavailable";
    private static final String DB_MARKER = "database-fixture-unavailable";
    private static final String PASSWORD = "FixturePassword123";
    private static final ServerSocket SMTP = smtpSocket();

    @Value("${local.server.port}") int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void smtpProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.mail.port", SMTP::getLocalPort);
    }

    @AfterAll
    static void closeSmtp() throws IOException {
        SMTP.close();
    }

    @Test
    void smtpTemporaryFailureReturnsOnlyTheRecoverableAccountContract() throws Exception {
        requireTestDatabase();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var rejected = worker.submit(() -> {
                try (var connection = SMTP.accept()) {
                    connection.getOutputStream().write(("421 " + SMTP_MARKER + "\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    connection.getOutputStream().flush();
                    return true;
                }
            });
            var response = register(SMTP_EMAIL);
            assertThat(rejected.get(5, TimeUnit.SECONDS)).isTrue();
            assertError(response, 503, "EMAIL_DELIVERY_UNAVAILABLE",
                    "Account is pending verification; request another code later", SMTP_MARKER);
            assertThat(jdbc.queryForObject("SELECT email_verified FROM users WHERE email = ?",
                    Boolean.class, SMTP_EMAIL)).isFalse();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM email_verifications v JOIN users u ON u.id = v.user_id WHERE u.email = ?
                    """, Long.class, SMTP_EMAIL)).isEqualTo(1L);
        } finally {
            jdbc.update("DELETE FROM users WHERE email = ?", SMTP_EMAIL);
        }
    }

    @Test
    void databaseWriteFailureReturnsOnlyTheGenericErrorContract() throws Exception {
        requireTestDatabase();
        jdbc.execute("""
                CREATE FUNCTION test_registration_write_failure() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'database-fixture-unavailable' USING ERRCODE = '23514';
                END;
                $$;
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER test_registration_write_failure BEFORE INSERT ON users
                    FOR EACH ROW WHEN (NEW.email = 'error.db.fixture@example.com')
                    EXECUTE FUNCTION test_registration_write_failure()
                    """);
            assertError(register(DB_EMAIL), 500, "INTERNAL_ERROR", "An internal error occurred", DB_MARKER);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ?", Long.class, DB_EMAIL)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS test_registration_write_failure ON users");
            jdbc.execute("DROP FUNCTION test_registration_write_failure()");
            jdbc.update("DELETE FROM users WHERE email = ?", DB_EMAIL);
        }
    }

    private void requireTestDatabase() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("busbooking_test");
    }

    private HttpResponse<String> register(String email) throws Exception {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH))
                    .timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of(
                            "fullName", "Error Fixture", "email", email, "password", PASSWORD, "phone", "0901234567"))))
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private void assertError(HttpResponse<String> response, int status, String code, String message,
                             String dependencyMarker) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                value -> assertThat(value).startsWith("application/json"));
        var body = json.readTree(response.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("timestamp", "status", "error", "message", "path");
        assertThat(Instant.parse(body.get("timestamp").asString())).isNotNull();
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("error").asString()).isEqualTo(code);
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.get("path").asString()).isEqualTo(PATH);
        assertThat(response.body().contains(dependencyMarker) || response.body().contains(PASSWORD)).isFalse();
    }

    private static ServerSocket smtpSocket() {
        try {
            var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(10_000);
            return socket;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot start the local SMTP failure fixture", failure);
        }
    }
}
