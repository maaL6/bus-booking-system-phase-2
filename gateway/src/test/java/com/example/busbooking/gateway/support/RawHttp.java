package com.example.busbooking.gateway.support;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Minimal HTTP/1.1 client over a plain socket. It sends the request target and headers exactly as
 * given (no path normalisation, no header restrictions), which the JDK client does not allow.
 *
 * <p>Requests are sent on a persistent connection (no {@code Connection: close}) and exactly one
 * response is read by its framing (status line, headers, then {@code Content-Length} bytes or the
 * chunked body), not until the server closes the connection. Reason: when the gateway answers before
 * it has consumed the request body, Reactor Netty discards the rest of the body on a persistent
 * connection, but on a {@code Connection: close} request it closes right after the response; request
 * bytes still unread on its side then make the kernel send a TCP reset, which can destroy the
 * response before the client reads it (seen as "Connection reset" or "Broken pipe"). Requests the
 * gateway must reject from their headers alone should not send the body at all ({@link #headOnly}).
 */
public final class RawHttp {

    public record Response(int status, List<String[]> headers, byte[] body) {
        public Optional<String> header(String name) {
            return headers(name).stream().findFirst();
        }

        public List<String> headers(String name) {
            return headers.stream().filter(h -> h[0].equalsIgnoreCase(name)).map(h -> h[1]).toList();
        }

        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private RawHttp() { }

    /**
     * Sends {@code head} (request line and headers, without the blank line) and {@code body}, reads one
     * complete response and closes the connection.
     */
    public static Response exchange(int port, String head, byte[] body) {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            return exchange(socket, head, body);
        }
        catch (IOException ex) {
            throw new IllegalStateException("raw HTTP exchange failed", ex);
        }
    }

    /**
     * Same as {@link #exchange(int, String, byte[])} over a socket the caller opened (for example an
     * {@code SSLSocket}); the caller closes it.
     */
    public static Response exchange(Socket socket, String head, byte[] body) {
        try {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write((head + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
            return read(socket.getInputStream(), head.startsWith("HEAD "));
        }
        catch (IOException ex) {
            throw new IllegalStateException("raw HTTP exchange failed", ex);
        }
    }

    /**
     * Sends only {@code head}, whose headers declare a body (for example {@code Content-Length}), and
     * reads the response without ever sending that body: for requests the gateway must reject from
     * their headers alone. A gateway that waited for the body instead would time out the read.
     */
    public static Response headOnly(int port, String head) {
        return exchange(port, head, new byte[0]);
    }

    public static Response get(int port, String rawTarget) {
        return bodyless(port, "GET", rawTarget);
    }

    /** A bodyless request with any method name. */
    public static Response bodyless(int port, String method, String rawTarget) {
        return exchange(port, method + " " + rawTarget + " HTTP/1.1\r\nHost: 127.0.0.1:" + port, new byte[0]);
    }

    private static Response read(InputStream raw, boolean headRequest) throws IOException {
        InputStream in = new BufferedInputStream(raw);
        String statusLine = line(in);
        int status = Integer.parseInt(statusLine.split(" ")[1]);
        List<String[]> headers = new ArrayList<>();
        for (String line = line(in); !line.isEmpty(); line = line(in)) {
            int colon = line.indexOf(':');
            headers.add(new String[] {line.substring(0, colon).trim(), line.substring(colon + 1).trim()});
        }
        if (headRequest || status / 100 == 1 || status == 204 || status == 304) {
            return new Response(status, headers, new byte[0]);
        }
        boolean chunked = headers.stream().anyMatch(h -> h[0].equalsIgnoreCase("Transfer-Encoding")
                && h[1].toLowerCase(Locale.ROOT).contains("chunked"));
        if (chunked) {
            return new Response(status, headers, dechunk(in));
        }
        Optional<String> length = headers.stream().filter(h -> h[0].equalsIgnoreCase("Content-Length"))
                .map(h -> h[1]).findFirst();
        if (length.isPresent()) {
            int size = Integer.parseInt(length.get());
            byte[] body = in.readNBytes(size);
            if (body.length != size) {
                throw new EOFException("response body truncated: " + body.length + " of " + size + " bytes");
            }
            return new Response(status, headers, body);
        }
        // No framing: the body ends when the server closes the connection (HTTP/1.1 requires this to
        // come with Connection: close, so the server does close).
        return new Response(status, headers, in.readAllBytes());
    }

    /** One CRLF-terminated line, without the line break; fails if the connection ends first. */
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                throw new EOFException("connection closed inside the response head: "
                        + bytes.toString(StandardCharsets.ISO_8859_1));
            }
            if (c != '\r') {
                bytes.write(c);
            }
        }
        return bytes.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] dechunk(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            int size = Integer.parseInt(line(in).split(";")[0].trim(), 16);
            if (size == 0) {
                // Trailer section, ended by an empty line.
                while (!line(in).isEmpty()) {
                    // ignore trailers
                }
                return out.toByteArray();
            }
            byte[] chunk = in.readNBytes(size);
            if (chunk.length != size) {
                throw new EOFException("truncated chunk");
            }
            out.write(chunk);
            line(in);
        }
    }
}
