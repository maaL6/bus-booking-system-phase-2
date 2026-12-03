package com.example.busbooking.integration;

import com.example.busbooking.BusBookingApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Closes a real application (Tomcat, graceful shutdown) the way SIGTERM does and checks that, during
 * the pre-stop delay, readiness answers 503 while new connections and ordinary GET and POST requests
 * are still served. Every request uses a new HttpClient, so a new TCP connection.
 *
 * <p>Owns its context (no Spring test-context cache) and closes it, so it adds no lasting Hikari pool.
 */
class PreStopDelayIntegrationTest {

    private static final long PRE_STOP_DELAY_MS = 3_000;

    @Test
    void readinessRefusesTrafficWhileRequestsAreStillServedDuringThePreStopDelay() throws Exception {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(BusBookingApplication.class)
                .profiles("test")
                .registerShutdownHook(false)
                // Command-line arguments: they take precedence over application.properties.
                .run("--server.port=0", "--app.shutdown.pre-stop-delay-ms=" + PRE_STOP_DELAY_MS);
        Thread closer = new Thread(context::close, "test-context-close");
        try {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            assertThat(get(port, "/actuator/health/readiness")).isEqualTo(200);

            long closeStarted = System.nanoTime();
            closer.start();

            int readiness = awaitReadinessNot200(port, Duration.ofSeconds(2));
            assertThat(readiness).as("readiness during the pre-stop delay").isEqualTo(503);

            // Still inside the delay: the replica keeps accepting connections and serving requests.
            assertThat(get(port, "/actuator/health/liveness")).isEqualTo(200);
            assertThat(get(port, "/api/locations")).isEqualTo(200);
            assertThat(post(port, "/api/auth/login",
                    "{\"email\":\"prestop.nobody@example.com\",\"password\":\"Password123\"}")).isEqualTo(401);
            long elapsedMs = (System.nanoTime() - closeStarted) / 1_000_000;
            assertThat(elapsedMs).as("checks ran inside the delay").isLessThan(PRE_STOP_DELAY_MS);

            closer.join(Duration.ofSeconds(30));
            assertThat(closer.isAlive()).isFalse();
            assertThat(context.isActive()).isFalse();
            assertThat((System.nanoTime() - closeStarted) / 1_000_000)
                    .as("web server shutdown waited for the delay").isGreaterThanOrEqualTo(PRE_STOP_DELAY_MS);
        } finally {
            if (!closer.isAlive() && context.isActive()) {
                context.close();
            }
            closer.join(Duration.ofSeconds(30));
        }
    }

    private static int awaitReadinessNot200(int port, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        int last = -1;
        while (System.nanoTime() < deadline) {
            try {
                last = get(port, "/actuator/health/readiness");
                if (last != 200) {
                    return last;
                }
            } catch (IOException refused) {
                last = -1; // connection refused or reset: the server stopped accepting
            }
            Thread.sleep(20);
        }
        return last;
    }

    private static int get(int port, String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET());
    }

    private static int post(int port, String path, String json) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private static int send(HttpRequest.Builder request) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()) {
            return client.send(request.timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
