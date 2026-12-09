package com.example.busbooking.gateway.upstream;

import com.example.busbooking.gateway.error.UpstreamFailureMarker;
import io.micrometer.core.instrument.Metrics;
import io.netty.handler.timeout.ReadTimeoutException;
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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.PrematureCloseException;

/**
 * Distributes matched requests across the healthy backend instances of the route's pool (see
 * {@link BackendPools}) and transparently retries safe {@code GET} requests on another instance when a transport-level
 * connection error occurs before any response headers are received.
 *
 * <p>HTTP responses returned by a backend (including 4xx/5xx such as 503 {@code SERVICE_BUSY}),
 * non-{@code GET} requests, and timeouts are never retried.
 */
@Component
public class BackendLoadBalancerFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(BackendLoadBalancerFilter.class);

    private final BackendPools pools;

    public BackendLoadBalancerFilter(BackendPools pools) {
        this.pools = pools;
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
        BackendRegistry registry = pools.forRoute(exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR));
        List<URI> candidates = registry.selectCandidates(allowRetry);
        if (candidates.isEmpty()) {
            if (!registry.instances().isEmpty()) {
                Metrics.counter("gateway.upstream.circuit.open.rejected").increment();
                return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Upstream circuit breaker is open"));
            }
            return chain.filter(exchange);
        }
        return attempt(exchange, chain, registry, originalUrl, candidates, 0, allowRetry);
    }

    private Mono<Void> attempt(ServerWebExchange exchange, GatewayFilterChain chain, BackendRegistry registry,
                               URI originalUrl, List<URI> candidates, int index, boolean allowRetry) {
        URI targetBase = candidates.get(index);
        URI targetUrl = replaceBase(originalUrl, targetBase);
        if (index > 0) {
            clearPerAttemptAttributes(exchange);
        }
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR, targetUrl);
        return chain.filter(exchange)
                .doOnSuccess(ignored -> registry.recordSuccess(targetBase))
                .onErrorResume(ex -> {
                    if (isPreResponseTransportFailure(exchange, ex)) {
                        registry.markUnhealthy(targetBase);
                        if (allowRetry && index + 1 < candidates.size() && !exchange.getResponse().isCommitted()) {
                            Metrics.counter("gateway.upstream.get.failover").increment();
                            log.debug("GET failover after transport failure on {} (attempt {}/{}): {}",
                                    targetBase, index + 1, candidates.size(), ex.getClass().getSimpleName());
                            return attempt(exchange, chain, registry, originalUrl, candidates, index + 1, allowRetry);
                        }
                    } else if (isUpstreamTimeout(ex)) {
                        registry.recordTimeoutFailure(targetBase);
                    }
                    return Mono.error(ex);
                });
    }

    private static boolean isUpstreamTimeout(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ReadTimeoutException) {
                return true;
            }
            if (cause instanceof ResponseStatusException status
                    && status.getStatusCode().value() == HttpStatus.GATEWAY_TIMEOUT.value()) {
                return true;
            }
        }
        return false;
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

    /**
     * Swaps scheme, host and port of {@code originalUrl} for those of {@code targetBase} and keeps the
     * raw user info, path, query and fragment byte-for-byte. The parts are copied as raw strings and not
     * re-validated or re-encoded: {@code originalUrl} is already a valid {@link URI} (built by
     * {@code RouteToRequestUrlFilter}), and a strict re-check would reject characters such as {@code [}
     * that {@link URI} accepts in a query.
     */
    static URI replaceBase(URI originalUrl, URI targetBase) {
        if (targetBase.getScheme().equalsIgnoreCase(originalUrl.getScheme())
                && targetBase.getHost().equalsIgnoreCase(originalUrl.getHost())
                && targetBase.getPort() == originalUrl.getPort()) {
            return originalUrl;
        }
        StringBuilder url = new StringBuilder(targetBase.getScheme()).append("://");
        if (originalUrl.getRawUserInfo() != null) {
            url.append(originalUrl.getRawUserInfo()).append('@');
        }
        String host = targetBase.getHost();
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            url.append('[').append(host).append(']');
        }
        else {
            url.append(host);
        }
        if (targetBase.getPort() != -1) {
            url.append(':').append(targetBase.getPort());
        }
        if (originalUrl.getRawPath() != null) {
            url.append(originalUrl.getRawPath());
        }
        if (originalUrl.getRawQuery() != null) {
            url.append('?').append(originalUrl.getRawQuery());
        }
        if (originalUrl.getRawFragment() != null) {
            url.append('#').append(originalUrl.getRawFragment());
        }
        return URI.create(url.toString());
    }
}
