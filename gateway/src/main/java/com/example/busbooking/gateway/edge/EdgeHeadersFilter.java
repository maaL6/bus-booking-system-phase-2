package com.example.busbooking.gateway.edge;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Request and response header hygiene for every exchange, including those the gateway rejects.
 *
 * <p>Incoming: drops forwarding and client-address headers ({@code Forwarded}, {@code X-Forwarded},
 * {@code X-Forwarded-*}, {@code X-Original-*}, {@code X-Real-IP}, {@code X-Client-IP},
 * {@code True-Client-IP}, {@code X-Cluster-Client-IP}, {@code Via}), method-override headers (they must
 * not change what the backend does compared with what the gateway routed), and any request id sent by
 * the client, then sets a new
 * {@code X-Request-Id}. {@code X-Forwarded-For}/{@code -Proto} are written later, just before the
 * upstream call, by {@link ForwardedHeadersWriter}.
 *
 * <p>Outgoing: right before the response is committed, sets the request id and exactly one value of
 * each security header and removes {@code Server}. {@code Strict-Transport-Security} is set (never
 * appended, so a value from the backend cannot add a second one) when the client connection is TLS
 * and {@code gateway.tls.hsts-max-age-seconds} is positive, and removed otherwise (plain HTTP, or HSTS
 * turned off with 0): the gateway, not the backend, decides HSTS. {@code Cache-Control} is never
 * touched here.
 *
 * <p>Runs before {@link PathGuardFilter} so that rejected requests also get these headers.
 */
@Component
public class EdgeHeadersFilter implements WebFilter, Ordered {

    public static final String REQUEST_ID_ATTRIBUTE = "edge.requestId";
    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final int ORDER = AccessLogFilter.ORDER + 1;

    public static final String HSTS_HEADER = "Strict-Transport-Security";

    /** Set with exactly one value on every response leaving the gateway. */
    public static final Map<String, String> SECURITY_HEADERS = Map.of(
            "X-Content-Type-Options", "nosniff",
            "X-Frame-Options", "DENY",
            "Referrer-Policy", "no-referrer");

    /** Client-supplied headers that claim an address, a route or a method; never forwarded. */
    private static final Set<String> CLIENT_HEADERS_TO_DROP = Set.of("forwarded", "x-forwarded", "x-real-ip",
            "x-request-id", "x-client-ip", "true-client-ip", "x-cluster-client-ip", "via",
            "x-http-method-override", "x-http-method", "x-method-override");

    private final GatewayTlsProperties tls;

    public EdgeHeadersFilter(GatewayTlsProperties tls) {
        this.tls = tls;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    /**
     * Whether the client connection itself is TLS, as seen by Reactor Netty (an SSL handler in the
     * channel). Never derived from a request header.
     */
    public static boolean isHttps(ServerHttpRequest request) {
        return request.getSslInfo() != null;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String requestId = UUID.randomUUID().toString();
        exchange.getAttributes().put(REQUEST_ID_ATTRIBUTE, requestId);

        ServerHttpResponse response = exchange.getResponse();
        Optional<String> hsts = isHttps(exchange.getRequest()) ? tls.hstsHeaderValue() : Optional.empty();
        response.beforeCommit(() -> {
            HttpHeaders headers = response.getHeaders();
            headers.set(REQUEST_ID_HEADER, requestId);
            SECURITY_HEADERS.forEach(headers::set);
            headers.remove(HttpHeaders.SERVER);
            hsts.ifPresentOrElse(value -> headers.set(HSTS_HEADER, value), () -> headers.remove(HSTS_HEADER));
            return Mono.empty();
        });

        ServerHttpRequest request = exchange.getRequest().mutate().headers(headers -> {
            for (String name : List.copyOf(headers.headerNames())) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.startsWith("x-forwarded-") || lower.startsWith("x-original-")
                        || CLIENT_HEADERS_TO_DROP.contains(lower)) {
                    headers.remove(name);
                }
            }
            headers.set(REQUEST_ID_HEADER, requestId);
        }).build();
        return chain.filter(exchange.mutate().request(request).build());
    }
}
