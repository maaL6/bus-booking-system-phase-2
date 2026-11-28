package com.example.busbooking.gateway.error;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Marks errors raised by the upstream call itself, so {@link GatewayErrorHandler} can tell them from
 * bugs in the gateway.
 *
 * <p>It runs immediately before {@link NettyRoutingFilter}, so the work inside the span it observes
 * is sending the request to the backend and receiving the response headers, together with the
 * {@code HttpHeadersFilter}s that {@link NettyRoutingFilter} applies to the request and response
 * headers ({@code RemoveHopByHopHeadersFilter}, {@code ForwardedHeadersWriter},
 * {@code UpstreamCorsHeadersFilter}): a bug in one of those is therefore reported as a 502, not a
 * 500. Upstream failures include connect errors, resets, and the backend client codec rejecting a
 * malformed response (an {@code IllegalArgumentException} for a bad status line, a
 * {@code TooLongHttpHeaderException} for oversized headers). Those exception types alone cannot be told apart from a gateway bug, which
 * is why the marker exists. Writing the response to the client happens later, in
 * {@code NettyWriteResponseFilter} (order -1), outside this span.
 */
@Component
public class UpstreamFailureMarker implements GlobalFilter, Ordered {

    /** Set to {@code true} when the error came out of the upstream call. */
    public static final String UPSTREAM_FAILURE_ATTRIBUTE = "edge.upstreamFailure";

    @Override
    public int getOrder() {
        return NettyRoutingFilter.ORDER - 1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return chain.filter(exchange)
                .doOnError(ex -> exchange.getAttributes().put(UPSTREAM_FAILURE_ATTRIBUTE, Boolean.TRUE));
    }
}
