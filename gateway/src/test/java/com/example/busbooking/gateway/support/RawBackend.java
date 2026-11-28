package com.example.busbooking.gateway.support;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A backend that answers with arbitrary raw bytes (for responses the JDK server cannot produce, such
 * as a malformed status line). It reads a bodyless request's head, writes the bytes scripted for the
 * request path, and closes the connection.
 */
public final class RawBackend {

    private final ServerSocket server;
    private final Map<String, byte[]> responses = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();

    private RawBackend(ServerSocket server) {
        this.server = server;
    }

    public static RawBackend start() {
        try {
            RawBackend backend = new RawBackend(new ServerSocket(0, 50, InetAddress.getLoopbackAddress()));
            Thread acceptor = new Thread(backend::acceptLoop, "raw-backend");
            acceptor.setDaemon(true);
            acceptor.start();
            return backend;
        }
        catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public String uri() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    public void respond(String rawPath, String rawResponse) {
        responses.put(rawPath, rawResponse.getBytes(StandardCharsets.ISO_8859_1));
    }

    public int requestCount() {
        return requests.get();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                String head = readHead(socket.getInputStream());
                requests.incrementAndGet();
                String path = head.split(" ", 3)[1];
                byte[] response = responses.getOrDefault(path,
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().write(response);
                socket.getOutputStream().flush();
            }
            catch (IOException | RuntimeException ex) {
                // next connection
            }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < 4 && (b = in.read()) >= 0) {
            head.write(b);
            matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return head.toString(StandardCharsets.ISO_8859_1);
    }
}
