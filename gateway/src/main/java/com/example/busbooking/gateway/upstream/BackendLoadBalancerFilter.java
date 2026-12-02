package com.example.busbooking.gateway.upstream;

import com.example.busbooking.gateway.error.UpstreamFailureMarker;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.PrematureCloseException;

/**
 * Distributes matched requests across healthy backend instances from {@link BackendRegistry} and
 * transparently retries safe {@code GET} requests on another instance when a transport-level
 * connection error occurs before any response headers are received.
 *
 * <p>HTTP responses returned by a backend (including 4xx/5xx such as 503 {@code SERVICE_BUSY}),
 * non-{@code GET} requests, and timeouts are never retried.
 */
@Component
public class BackendLoadBalancerFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(BackendLoadBalancerFilter.class);

    private final BackendRegistry registry;

    public BackendLoadBalancerFilter(BackendRegistry registry) {
        this.registry = registry;
    }

    @Override
    public int getOrder() {
        // Runs after RouteToRequestUrlFilter (10000) and wraps UpstreamFailureMarker + NettyRoutingFilter.
        return NettyRoutingFilter.ORDER - 2;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        URI originalUrl = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR);
        if (originalUrl == null || (!"http".equalsIgnoreCase(originalUrl.getScheme())
                && !"https".equalsIgnoreCase(originalUrl.getScheme()))) {
            return chain.filter(exchange);
        }
        boolean allowRetry = HttpMethod.GET.equals(exchange.getRequest().getMethod());
        List<URI> candidates = registry.selectCandidates(allowRetry);
        if (candidates.isEmpty()) {
            return chain.filter(exchange);
        }
        return attempt(exchange, chain, originalUrl, candidates, 0, allowRetry);
    }

    private Mono<Void> attempt(ServerWebExchange exchange, GatewayFilterChain chain, URI originalUrl,
                               List<URI> candidates, int index, boolean allowRetry) {
        URI targetBase = candidates.get(index);
        URI targetUrl = replaceBase(originalUrl, targetBase);
        if (index > 0) {
            clearPerAttemptAttributes(exchange);
        }
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR, targetUrl);
        return chain.filter(exchange)
                .onErrorResume(ex -> {
                    if (isPreResponseTransportFailure(exchange, ex)) {
                        registry.markUnhealthy(targetBase);
                        if (allowRetry && index + 1 < candidates.size() && !exchange.getResponse().isCommitted()) {
                            log.debug("GET failover after transport failure on {} (attempt {}/{}): {}",
                                    targetBase, index + 1, candidates.size(), ex.getClass().getSimpleName());
                            return attempt(exchange, chain, originalUrl, candidates, index + 1, allowRetry);
                        }
                    }
                    return Mono.error(ex);
                });
    }

    private static void clearPerAttemptAttributes(ServerWebExchange exchange) {
        exchange.getAttributes().remove(ServerWebExchangeUtils.GATEWAY_ALREADY_ROUTED_ATTR);
        exchange.getAttributes().remove(UpstreamFailureMarker.UPSTREAM_FAILURE_ATTRIBUTE);
        exchange.getAttributes().remove(ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR);
        exchange.getAttributes().remove(ServerWebExchangeUtils.CLIENT_RESPONSE_CONN_ATTR);
    }

    private static boolean isPreResponseTransportFailure(ServerWebExchange exchange, Throwable ex) {
        if (exchange.getAttribute(ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR) != null) {
            return false;
        }
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof UnknownHostException
                    || cause instanceof PrematureCloseException) {
                return true;
            }
        }
        return false;
    }

    private static URI replaceBase(URI originalUrl, URI targetBase) {
        if (targetBase.getScheme().equalsIgnoreCase(originalUrl.getScheme())
                && targetBase.getHost().equalsIgnoreCase(originalUrl.getHost())
                && targetBase.getPort() == originalUrl.getPort()) {
            return originalUrl;
        }
        return UriComponentsBuilder.fromUri(originalUrl)
                .scheme(targetBase.getScheme())
                .host(targetBase.getHost())
                .port(targetBase.getPort())
                .build(true)
                .toUri();
    }
}
