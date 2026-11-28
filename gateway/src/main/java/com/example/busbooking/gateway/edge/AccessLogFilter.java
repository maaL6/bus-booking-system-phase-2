package com.example.busbooking.gateway.edge;

import com.example.busbooking.gateway.error.GatewayErrorHandler;
import com.example.busbooking.gateway.error.GatewayErrorWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * One access-log line per exchange, written once the final status is known:
 * {@code requestId=.. method=.. path=.. route=.. status=.. durationMs=..}. The path is logged
 * without its query string, escaped and capped by {@link #loggablePath}; headers and bodies are never
 * logged. Responses the gateway generates itself, and exchanges that failed after the response was
 * committed, are logged at WARN with {@code reason=<error code>}. A client that disconnects before the
 * response completes is logged with {@code status=499 reason=CLIENT_ABORT}.
 *
 * <p>Outermost filter: it hands any error from the rest of the chain to {@link GatewayErrorHandler}
 * so that the status it logs is the one the client receives.
 */
@Component
public class AccessLogFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;

    static final int MAX_LOGGED_PATH = 200;
    static final int MAX_LOGGED_METHOD = 16;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final Logger log = LoggerFactory.getLogger(AccessLogFilter.class);

    private final GatewayErrorHandler errorHandler;

    public AccessLogFilter(GatewayErrorHandler errorHandler) {
        this.errorHandler = errorHandler;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        long started = System.nanoTime();
        ServerWebExchange observed = exchange.mutate().response(new AbortDetectingResponse(exchange)).build();
        return chain.filter(observed)
                .onErrorResume(ex -> errorHandler.handle(observed, ex))
                .doFinally(signal -> log(observed, started, signal));
    }

    /**
     * Marks the exchange as a client abort when the body being written to the client is cancelled
     * before it ended. That only happens when the client connection goes away mid-response. How the
     * exchange then ends depends on the platform: with kqueue (macOS) the server cancels it, which
     * {@link #log} sees as {@link SignalType#CANCEL}; on Linux the failed write is absorbed and the
     * exchange completes normally, so without this mark a reset mid-response would be logged as
     * {@code status=200}.
     *
     * <p>A cancel that arrives once the body has ended is not a client abort, and is ignored: Spring's
     * {@code ChannelSendOperator} passes a body error on and then cancels the body anyway
     * ({@code WriteCompletionBarrier.onError}), and under {@link #writeAndFlushWith} {@code concatMap}
     * cancels the group being written when the outer publisher fails (and the outer publisher when a
     * group fails). Each write therefore keeps its own {@link BodyState}. The operators recording the
     * terminal signals sit upstream of the cancel hook, so a completion or error is recorded before the
     * downstream reacts to it with a cancel.
     */
    static final class AbortDetectingResponse extends ServerHttpResponseDecorator {

        private final ServerWebExchange exchange;

        AbortDetectingResponse(ServerWebExchange exchange) {
            super(exchange.getResponse());
            this.exchange = exchange;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            return super.writeWith(new BodyState().watch(body));
        }

        @Override
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
            BodyState state = new BodyState();
            return super.writeAndFlushWith(state.watch(body).map(state::watch));
        }

        /**
         * What one write has seen of its body: how many of its publishers (the body, or the outer
         * publisher and each group it emitted) have been handed to the write and not yet completed, and
         * whether any of them failed. The body is unfinished while one is open and none failed; only
         * then is a cancel a client abort.
         */
        private final class BodyState {

            private final AtomicInteger open = new AtomicInteger();
            private final AtomicBoolean failed = new AtomicBoolean();

            <T> Flux<T> watch(Publisher<T> publisher) {
                // Counted when handed over rather than on subscribe, so a group the outer publisher
                // emitted but concatMap has not subscribed to yet still counts as unfinished body.
                open.incrementAndGet();
                return Flux.from(publisher)
                        .doOnComplete(open::decrementAndGet)
                        .doOnError(ex -> failed.set(true))
                        .doOnCancel(() -> {
                            if (!failed.get() && open.get() > 0) {
                                markClientAbort();
                            }
                        });
            }
        }

        private void markClientAbort() {
            exchange.getAttributes().put(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE, Boolean.TRUE);
        }
    }

    private static void log(ServerWebExchange exchange, long started, SignalType signal) {
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String requestId = exchange.getAttributeOrDefault(EdgeHeadersFilter.REQUEST_ID_ATTRIBUTE, "-");
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String method = exchange.getRequest().getMethod().name();
        String rawPath = exchange.getRequest().getURI().getRawPath();
        String routeId = route != null ? route.getId() : "-";
        String error = exchange.getAttribute(GatewayErrorWriter.ERROR_ATTRIBUTE);
        // A gateway error whose response was already committed is what the client got (or, once body
        // bytes went out, what cut the response short): a later cancel or abort mark must not hide it.
        // GatewayErrorHandler never records an error when it classifies the failure as CLIENT_ABORT.
        boolean errorWritten = error != null && exchange.getResponse().isCommitted();
        if (!errorWritten && (signal == SignalType.CANCEL
                || Boolean.TRUE.equals(exchange.getAttribute(GatewayErrorHandler.CLIENT_ABORT_ATTRIBUTE)))) {
            write(requestId, method, rawPath, routeId, 499, durationMs, "CLIENT_ABORT", false);
            return;
        }
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        write(requestId, method, rawPath, routeId, status != null ? status.value() : 200, durationMs, error,
                error != null);
    }

    /**
     * Writes one access-log line; {@code reason} is the gateway error code or null. {@code rawPath} is
     * passed through {@link #loggablePath} and {@code method} through {@link #loggableMethod} here.
     */
    static void write(String requestId, String method, String rawPath, String routeId, int status, long durationMs,
                      String reason, boolean warn) {
        String path = loggablePath(rawPath);
        method = loggableMethod(method);
        if (reason == null) {
            log.info("requestId={} method={} path={} route={} status={} durationMs={}",
                    requestId, method, path, routeId, status, durationMs);
        }
        else if (warn) {
            log.warn("requestId={} method={} path={} route={} status={} durationMs={} reason={}",
                    requestId, method, path, routeId, status, durationMs, reason);
        }
        else {
            log.info("requestId={} method={} path={} route={} status={} durationMs={} reason={}",
                    requestId, method, path, routeId, status, durationMs, reason);
        }
    }

    /**
     * Makes a raw request path safe for a one-line log: every character outside visible ASCII
     * (0x21-0x7E) becomes {@code %XX} (characters up to 0xFF as one byte, since Netty reads the request
     * line as ISO-8859-1; anything above as its UTF-8 bytes), and the result is cut at
     * {@value #MAX_LOGGED_PATH} characters, never inside an escape, with {@code ...} appended.
     */
    static String loggablePath(String rawPath) {
        return loggable(rawPath, MAX_LOGGED_PATH);
    }

    private static String loggable(String rawPath, int max) {
        if (rawPath == null) {
            return "-";
        }
        StringBuilder out = new StringBuilder(Math.min(rawPath.length(), max) + 3);
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            String piece;
            if (c >= 0x21 && c <= 0x7E) {
                piece = String.valueOf(c);
            }
            else if (c <= 0xFF) {
                piece = escape((byte) c);
            }
            else {
                int end = Character.isHighSurrogate(c) && i + 1 < rawPath.length() ? i + 2 : i + 1;
                StringBuilder bytes = new StringBuilder();
                for (byte b : rawPath.substring(i, end).getBytes(StandardCharsets.UTF_8)) {
                    bytes.append(escape(b));
                }
                piece = bytes.toString();
                i = end - 1;
            }
            if (out.length() + piece.length() > max) {
                return out.append("...").toString();
            }
            out.append(piece);
        }
        return out.toString();
    }

    private static String escape(byte b) {
        return new String(new char[] {'%', HEX[(b >> 4) & 0xF], HEX[b & 0xF]});
    }

    /** Like {@link #loggablePath}, capped at {@value #MAX_LOGGED_METHOD} characters. */
    static String loggableMethod(String method) {
        return loggable(method, MAX_LOGGED_METHOD);
    }
}
