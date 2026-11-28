package com.example.busbooking.gateway.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stand-in for the backend: a JDK HTTP server on a random loopback port that records every
 * request it fully receives and answers with scripted responses.
 */
public final class StubBackend {

    /** A request the stub received completely (a request whose body could not be read is not recorded). */
    public record RecordedRequest(String method, String rawPath, String rawQuery, Map<String, List<String>> headers,
                                  byte[] body) {
        public Optional<String> header(String name) {
            List<String> values = headers(name);
            return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
        }

        public List<String> headers(String name) {
            return headers.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                    .findFirst()
                    .map(Map.Entry::getValue)
                    .orElse(List.of());
        }

        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** How the stub delivers a scripted response. */
    public enum Delivery {
        /** Headers and the whole body. */
        COMPLETE,
        /** Closes the connection before sending anything. */
        DROP_BEFORE_HEADERS,
        /** Sends the headers (with the full Content-Length), then closes before the first body byte. */
        DROP_AFTER_HEADERS,
        /** Sends the headers and half of the body, then stops sending for {@code stall}, then the rest. */
        STALL_BODY,
        /**
         * Sends the headers, then a chunked body that never ends: {@code body} again and again until the
         * connection breaks (or {@link #ENDLESS_LIMIT} passes). No kernel buffer can hold it, so whoever
         * reads it can never finish the response.
         */
        ENDLESS
    }

    /** Safety stop for an {@link Delivery#ENDLESS} body whose reader never goes away. */
    public static final Duration ENDLESS_LIMIT = Duration.ofSeconds(20);

    /** A scripted response; {@code delay} is waited before anything is sent. */
    public record StubResponse(int status, Map<String, List<String>> headers, byte[] body, Duration delay,
                               Delivery delivery, Duration stall) {
        public StubResponse(int status, Map<String, List<String>> headers, byte[] body, Duration delay) {
            this(status, headers, body, delay, Delivery.COMPLETE, Duration.ZERO);
        }

        public static StubResponse json(int status, String body) {
            return new StubResponse(status, Map.of("Content-Type", List.of("application/json")),
                    body.getBytes(StandardCharsets.UTF_8), Duration.ZERO);
        }

        public static StubResponse dropConnection() {
            return new StubResponse(200, Map.of(), new byte[0], Duration.ZERO, Delivery.DROP_BEFORE_HEADERS,
                    Duration.ZERO);
        }

        public StubResponse withHeader(String name, String value) {
            Map<String, List<String>> copy = new LinkedHashMap<>(headers);
            copy.put(name, List.of(value));
            return new StubResponse(status, copy, body, delay, delivery, stall);
        }

        public StubResponse withDelay(Duration newDelay) {
            return new StubResponse(status, headers, body, newDelay, delivery, stall);
        }

        public StubResponse droppedAfterHeaders() {
            return new StubResponse(status, headers, body, delay, Delivery.DROP_AFTER_HEADERS, Duration.ZERO);
        }

        public StubResponse withBodyStall(Duration newStall) {
            return new StubResponse(status, headers, body, delay, Delivery.STALL_BODY, newStall);
        }

        /** A body that never ends, made of {@code block} repeated (see {@link Delivery#ENDLESS}). */
        public static StubResponse endless(String contentType, byte[] block) {
            return new StubResponse(200, Map.of("Content-Type", List.of(contentType)), block, Duration.ZERO,
                    Delivery.ENDLESS, Duration.ZERO);
        }
    }

    private static final StubResponse DEFAULT_RESPONSE = StubResponse.json(200, "{\"stub\":true}");

    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private final Map<String, StubResponse> scripted = new ConcurrentHashMap<>();
    private final AtomicInteger endlessInProgress = new AtomicInteger();
    private volatile HttpServer server;
    private volatile ExecutorService executor;

    private StubBackend() { }

    /** Starts a stub on a random free loopback port. */
    public static StubBackend start() {
        StubBackend stub = new StubBackend();
        stub.bind();
        return stub;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String uri() {
        return "http://127.0.0.1:" + port();
    }

    /** Scripts the response for one method and raw path; anything else gets a small JSON 200. */
    public void respond(String method, String rawPath, StubResponse response) {
        scripted.put(method + " " + rawPath, response);
    }

    /** Number of {@link Delivery#ENDLESS} bodies still being written. */
    public int endlessInProgress() {
        return endlessInProgress.get();
    }

    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    public RecordedRequest onlyRequest() {
        List<RecordedRequest> received = requests();
        if (received.size() != 1) {
            throw new AssertionError("expected exactly one request at the stub but got " + received.size());
        }
        return received.getFirst();
    }

    /** Forgets recorded requests and scripted responses. */
    public void reset() {
        requests.clear();
        scripted.clear();
    }

    /** Stops the server and closes its connections, simulating a dead backend. */
    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            executor.shutdownNow();
            server = null;
        }
    }

    private void bind() {
        try {
            HttpServer created = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            ExecutorService pool = Executors.newCachedThreadPool();
            created.setExecutor(pool);
            created.createContext("/", this::handle);
            created.start();
            executor = pool;
            server = created;
        }
        catch (IOException ex) {
            throw new IllegalStateException("stub backend could not bind", ex);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readAllBytes();
            }
            String method = exchange.getRequestMethod();
            String rawPath = exchange.getRequestURI().getRawPath();
            Map<String, List<String>> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, new ArrayList<>(values)));
            requests.add(new RecordedRequest(method, rawPath, exchange.getRequestURI().getRawQuery(), headers, body));

            StubResponse response = scripted.getOrDefault(method + " " + rawPath, DEFAULT_RESPONSE);
            if (!response.delay().isZero()) {
                Thread.sleep(response.delay());
            }
            if (response.delivery() == Delivery.DROP_BEFORE_HEADERS) {
                return; // closing the exchange before any response closes the connection
            }
            response.headers().forEach((name, values) -> exchange.getResponseHeaders().put(name, values));
            if (response.delivery() == Delivery.ENDLESS) {
                writeEndless(exchange, response);
                return;
            }
            boolean empty = response.body().length == 0;
            exchange.sendResponseHeaders(response.status(), empty ? -1 : response.body().length);
            if (response.delivery() == Delivery.DROP_AFTER_HEADERS) {
                exchange.getResponseBody().flush();
                // Closing with the declared body unwritten makes the JDK server close the connection.
                return;
            }
            if (!empty) {
                OutputStream out = exchange.getResponseBody();
                if (response.delivery() == Delivery.STALL_BODY) {
                    int half = response.body().length / 2;
                    out.write(response.body(), 0, half);
                    out.flush();
                    Thread.sleep(response.stall());
                    out.write(response.body(), half, response.body().length - half);
                }
                else {
                    out.write(response.body());
                }
                out.close();
            }
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeEndless(HttpExchange exchange, StubResponse response) {
        endlessInProgress.incrementAndGet();
        try {
            exchange.sendResponseHeaders(response.status(), 0); // chunked
            OutputStream out = exchange.getResponseBody();
            long deadline = System.nanoTime() + ENDLESS_LIMIT.toNanos();
            while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted()) {
                out.write(response.body());
                out.flush();
            }
        }
        catch (IOException ex) {
            // The reader went away: the expected end of an endless body.
        }
        finally {
            endlessInProgress.decrementAndGet();
        }
    }
}
