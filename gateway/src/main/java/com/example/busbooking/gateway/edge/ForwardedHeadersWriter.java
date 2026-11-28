package com.example.busbooking.gateway.edge;

import java.net.InetSocketAddress;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

/**
 * The single writer of {@code X-Forwarded-For} and {@code X-Forwarded-Proto} on upstream requests.
 *
 * <p>With no trusted proxies configured, Spring Cloud Gateway 5.1 registers
 * {@code RemoveForwardedHeadersFilter} and {@code RemoveXForwardedHeadersFilter} (order 0), which strip
 * these headers from the upstream request just before it is sent. This header filter runs after them
 * and sets one value of each from the real connection: the TCP peer address as seen by Reactor Netty
 * and whether the connection is TLS (an SSL handler on the channel), never anything taken from a request
 * header.
 */
@Component
public class ForwardedHeadersWriter implements HttpHeadersFilter, Ordered {

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        HttpHeaders headers = HttpHeaders.copyOf(input);
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote != null) {
            headers.set("X-Forwarded-For",
                    remote.getAddress() != null ? remote.getAddress().getHostAddress() : remote.getHostString());
        }
        else {
            headers.remove("X-Forwarded-For");
        }
        headers.set("X-Forwarded-Proto", EdgeHeadersFilter.isHttps(exchange.getRequest()) ? "https" : "http");
        return headers;
    }
}
