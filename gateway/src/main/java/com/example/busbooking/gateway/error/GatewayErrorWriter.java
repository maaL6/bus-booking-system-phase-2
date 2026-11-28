package com.example.busbooking.gateway.error;

import java.time.Clock;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/** Writes the standard JSON error body for responses the gateway generates itself. */
@Component
public class GatewayErrorWriter {

    /** Exchange attribute holding the {@code error} code of a gateway-generated response (read by the access log). */
    public static final String ERROR_ATTRIBUTE = "edge.error";

    private final JsonMapper mapper;
    private final Clock clock;

    public GatewayErrorWriter(JsonMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    public Mono<Void> write(ServerWebExchange exchange, int status, String error, String message) {
        return write(exchange, status, error, message, HttpHeaders.EMPTY);
    }

    public Mono<Void> write(ServerWebExchange exchange, int status, String error, String message,
                            HttpHeaders extraHeaders) {
        exchange.getAttributes().put(ERROR_ATTRIBUTE, error);
        byte[] bytes = body(status, error, message, exchange.getRequest().getPath().value());

        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(status));
        HttpHeaders headers = response.getHeaders();
        // Drop anything copied from a backend response that failed before being committed (Set-Cookie,
        // Content-Encoding, ETag, Location...), but keep what the gateway itself set before routing:
        // CORS headers (Access-Control-*) and Vary. EdgeHeadersFilter re-adds its headers before commit.
        for (String name : List.copyOf(headers.headerNames())) {
            if (!isPreserved(name)) {
                headers.remove(name);
            }
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setCacheControl("no-store");
        headers.setContentLength(bytes.length);
        extraHeaders.forEach(headers::put);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    private static boolean isPreserved(String headerName) {
        return headerName.equalsIgnoreCase(HttpHeaders.VARY)
                || headerName.regionMatches(true, 0, "Access-Control-", 0, "Access-Control-".length());
    }

    /** The serialized error body, for the few responses written below Spring WebFlux. */
    public byte[] body(int status, String error, String message, String path) {
        return mapper.writeValueAsBytes(new GatewayErrorResponse(clock.instant(), status, error, message, path));
    }
}
