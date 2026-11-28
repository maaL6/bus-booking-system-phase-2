package com.example.busbooking.gateway.edge;

import java.util.List;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Rejects with 400 any request whose raw (undecoded) path could be read differently by the gateway
 * and the backend: {@code .} and {@code ..} segments (and any {@code ..}), empty segments, matrix
 * parameters, backslashes, their percent-encoded forms, encoded NUL, and any {@code %25} (an encoded
 * percent sign, which would let a second decoding produce one of the above). Runs before routing; the
 * query string is not inspected.
 */
@Component
public class PathGuardFilter implements WebFilter, Ordered {

    public static final int ORDER = EdgeHeadersFilter.ORDER + 1;

    private static final List<String> FORBIDDEN = List.of("..", "//", ";", "\\", "%2e", "%2f", "%5c", "%00", "%3b",
            "%25");

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String rawPath = exchange.getRequest().getURI().getRawPath();
        if (rawPath == null || isSuspicious(rawPath)) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST));
        }
        return chain.filter(exchange);
    }

    static boolean isSuspicious(String rawPath) {
        String lower = rawPath.toLowerCase(Locale.ROOT);
        return FORBIDDEN.stream().anyMatch(lower::contains) || lower.endsWith("/.") || lower.contains("/./");
    }
}
