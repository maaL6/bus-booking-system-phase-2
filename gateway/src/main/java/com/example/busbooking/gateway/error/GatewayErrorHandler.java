package com.example.busbooking.gateway.error;

import com.example.busbooking.gateway.edge.EdgeHeadersFilter;
import java.net.ConnectException;
import java.net.UnknownHostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Turns every failure inside the gateway into the standard JSON error. Ordered before Spring Boot's
 * default handler (order -1); the message is fixed per error code so upstream addresses, exception
 * names and stack traces never reach the client.
 */
@Component
@Order(-2)
public class GatewayErrorHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);
    private static final String REJECTED = "Request cannot be processed";

    private record Failure(int status, String error, String message) { }

    private static final Failure INVALID_REQUEST = new Failure(400, "INVALID_REQUEST", REJECTED);
    private static final Failure NOT_FOUND = new Failure(404, "NOT_FOUND", REJECTED);
    private static final Failure PAYLOAD_TOO_LARGE = new Failure(413, "PAYLOAD_TOO_LARGE", "Request body is too large");
    private static final Failure UNSUPPORTED_MEDIA_TYPE = new Failure(415, "UNSUPPORTED_MEDIA_TYPE", REJECTED);
    private static final Failure INTERNAL_ERROR = new Failure(500, "INTERNAL_ERROR", "An internal error occurred");
    private static final Failure UPSTREAM_UNAVAILABLE =
            new Failure(503, "UPSTREAM_UNAVAILABLE", "Service is temporarily unavailable");
    private static final Failure UPSTREAM_TIMEOUT = new Failure(504, "UPSTREAM_TIMEOUT", "Service did not respond in time");

    private final GatewayErrorWriter writer;

    public GatewayErrorHandler(GatewayErrorWriter writer) {
        this.writer = writer;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(ex);
        }
        Failure failure = classify(ex);
        if (failure == INTERNAL_ERROR) {
            log.error("Unhandled gateway error requestId={}",
                    exchange.getAttributeOrDefault(EdgeHeadersFilter.REQUEST_ID_ATTRIBUTE, "-"), ex);
        }
        else if (failure == UPSTREAM_UNAVAILABLE) {
            HttpHeaders retry = new HttpHeaders();
            retry.set(HttpHeaders.RETRY_AFTER, "1");
            return writer.write(exchange, failure.status(), failure.error(), failure.message(), retry);
        }
        return writer.write(exchange, failure.status(), failure.error(), failure.message());
    }

    private static Failure classify(Throwable ex) {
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
            // Includes Netty's ConnectTimeoutException (a ConnectException) for the 1 s connect timeout.
            if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
                return UPSTREAM_UNAVAILABLE;
            }
        }
        return INTERNAL_ERROR;
    }
}
