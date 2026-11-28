package com.example.busbooking.gateway.error;

import com.example.busbooking.gateway.edge.EdgeHeadersFilter;
import io.netty.handler.timeout.ReadTimeoutException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.http.client.PrematureCloseException;
import reactor.netty.http.server.HttpServerResponse;

/**
 * Turns every failure inside the gateway into the standard JSON error. Ordered before Spring Boot's
 * default handler (order -1); the message is fixed per error code so upstream addresses, exception
 * names and stack traces never reach the client.
 *
 * <p>Attribution, checked in this order:
 * <ol>
 * <li>{@link ResponseStatusException}: by status (404, 400, 413, 415, and SCG's 504 response timeout).
 * <li>Connect failure ({@link ConnectException}, which includes Netty's connect timeout, or
 *     {@link UnknownHostException}): 503.
 * <li>Netty {@link ReadTimeoutException} (the upstream read-idle bound): 504.
 * <li>Client connection already closed: the client went away (for example a reset while the
 *     response was being written to it). Logged as 499 {@code CLIENT_ABORT}, with no body and no
 *     error log. A failed write to the client always closes its channel, so this check is reliable.
 *     When both sides fail at once, the client side wins, because there is nobody left to answer.
 * <li>Upstream failure, answered with 502: an error that came out of the upstream call (marked by
 *     {@link UpstreamFailureMarker}), a Reactor Netty client {@link PrematureCloseException}, or an
 *     {@link IOException} after the request was routed while the client is still connected. The last
 *     case is the backend connection breaking while its body is read.
 * <li>Anything else is a gateway bug: 500, logged at ERROR with the stack trace.
 * </ol>
 */
@Component
@Order(-2)
public class GatewayErrorHandler implements ErrorWebExceptionHandler {

    /** Exchange attribute set when the exchange ended because the client went away. */
    public static final String CLIENT_ABORT_ATTRIBUTE = "edge.clientAbort";

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);
    private static final String REJECTED = "Request cannot be processed";

    private record Failure(int status, String error, String message) { }

    private static final Failure INVALID_REQUEST = new Failure(400, "INVALID_REQUEST", REJECTED);
    private static final Failure NOT_FOUND = new Failure(404, "NOT_FOUND", REJECTED);
    private static final Failure PAYLOAD_TOO_LARGE = new Failure(413, "PAYLOAD_TOO_LARGE", "Request body is too large");
    private static final Failure UNSUPPORTED_MEDIA_TYPE = new Failure(415, "UNSUPPORTED_MEDIA_TYPE", REJECTED);
    private static final Failure CLIENT_ABORT = new Failure(499, "CLIENT_ABORT", "");
    private static final Failure INTERNAL_ERROR = new Failure(500, "INTERNAL_ERROR", "An internal error occurred");
    private static final Failure UPSTREAM_ERROR = new Failure(502, "UPSTREAM_ERROR", "Service returned an invalid response");
    private static final Failure UPSTREAM_UNAVAILABLE =
            new Failure(503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable");
    private static final Failure UPSTREAM_TIMEOUT = new Failure(504, "UPSTREAM_TIMEOUT", "Service did not respond in time");

    private final GatewayErrorWriter writer;

    public GatewayErrorHandler(GatewayErrorWriter writer) {
        this.writer = writer;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        Failure failure = classify(exchange, ex);
        String requestId = exchange.getAttributeOrDefault(EdgeHeadersFilter.REQUEST_ID_ATTRIBUTE, "-");
        if (failure == CLIENT_ABORT) {
            exchange.getAttributes().put(CLIENT_ABORT_ATTRIBUTE, Boolean.TRUE);
            return Mono.empty();
        }
        if (failure == INTERNAL_ERROR) {
            log.error("Unhandled gateway error requestId={}", requestId, ex);
        }
        if (exchange.getResponse().isCommitted()) {
            // Too late for an error body (for example a backend body that stalled mid-response). Record
            // the reason for the access log (its WARN line is the only log of an upstream failure here)
            // and close the client connection, so the client sees the response end early instead of
            // waiting for bytes that will never come.
            exchange.getAttributes().put(GatewayErrorWriter.ERROR_ATTRIBUTE, failure.error());
            HttpServerResponse nativeResponse = nativeResponse(exchange);
            if (nativeResponse != null) {
                nativeResponse.withConnection(Connection::dispose);
                return Mono.empty();
            }
            return Mono.error(ex);
        }
        if (failure == UPSTREAM_ERROR) {
            log.warn("Upstream exchange failed requestId={} cause={}", requestId, rootCause(ex).getClass().getName());
        }
        if (failure == UPSTREAM_UNAVAILABLE) {
            HttpHeaders retry = new HttpHeaders();
            retry.set(HttpHeaders.RETRY_AFTER, "1");
            return writer.write(exchange, failure.status(), failure.error(), failure.message(), retry);
        }
        return writer.write(exchange, failure.status(), failure.error(), failure.message());
    }

    private static Failure classify(ServerWebExchange exchange, Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ResponseStatusException status) {
                return switch (status.getStatusCode().value()) {
                    case 400 -> INVALID_REQUEST;
                    case 404 -> NOT_FOUND;
                    case 413 -> PAYLOAD_TOO_LARGE;
                    case 415 -> UNSUPPORTED_MEDIA_TYPE;
                    case 503 -> UPSTREAM_UNAVAILABLE;
                    case 504 -> UPSTREAM_TIMEOUT;
                    default -> INTERNAL_ERROR;
                };
            }
            if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
                return UPSTREAM_UNAVAILABLE;
            }
            if (cause instanceof ReadTimeoutException) {
                return UPSTREAM_TIMEOUT;
            }
        }
        if (clientGone(exchange)) {
            return CLIENT_ABORT;
        }
        if (Boolean.TRUE.equals(exchange.getAttribute(UpstreamFailureMarker.UPSTREAM_FAILURE_ATTRIBUTE))
                || hasCause(ex, PrematureCloseException.class)
                || (hasCause(ex, IOException.class) && ServerWebExchangeUtils.isAlreadyRouted(exchange))) {
            return UPSTREAM_ERROR;
        }
        return INTERNAL_ERROR;
    }

    private static boolean clientGone(ServerWebExchange exchange) {
        HttpServerResponse nativeResponse = nativeResponse(exchange);
        if (nativeResponse == null) {
            return false;
        }
        boolean[] gone = {false};
        nativeResponse.withConnection(connection -> gone[0] = !connection.channel().isActive());
        return gone[0];
    }

    /** The Reactor Netty response, or null when not running on Reactor Netty (for example a mock). */
    private static HttpServerResponse nativeResponse(ServerWebExchange exchange) {
        try {
            return ServerHttpResponseDecorator.getNativeResponse(exchange.getResponse())
                    instanceof HttpServerResponse nativeResponse ? nativeResponse : null;
        }
        catch (IllegalStateException ex) {
            return null;
        }
    }

    private static boolean hasCause(Throwable ex, Class<? extends Throwable> type) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static Throwable rootCause(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }
}
