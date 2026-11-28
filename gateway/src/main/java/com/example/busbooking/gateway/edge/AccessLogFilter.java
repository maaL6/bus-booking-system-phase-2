package com.example.busbooking.gateway.edge;

import com.example.busbooking.gateway.error.GatewayErrorHandler;
import com.example.busbooking.gateway.error.GatewayErrorWriter;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * One access-log line per exchange, written once the final status is known:
 * {@code requestId=.. method=.. path=.. route=.. status=.. durationMs=..}. The path is logged
 * without its query string; headers and bodies are never logged. Responses the gateway generates
 * itself are logged at WARN with {@code reason=<error code>}.
 *
 * <p>Outermost filter: it hands any error from the rest of the chain to {@link GatewayErrorHandler}
 * so that the status it logs is the one the client receives.
 */
@Component
public class AccessLogFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;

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
        return chain.filter(exchange)
                .onErrorResume(ex -> errorHandler.handle(exchange, ex))
                .doFinally(signal -> log(exchange, started));
    }

    private static void log(ServerWebExchange exchange, long started) {
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String requestId = exchange.getAttributeOrDefault(EdgeHeadersFilter.REQUEST_ID_ATTRIBUTE, "-");
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        String error = exchange.getAttribute(GatewayErrorWriter.ERROR_ATTRIBUTE);
        write(requestId, exchange.getRequest().getMethod().name(), exchange.getRequest().getURI().getRawPath(),
                route != null ? route.getId() : "-", status != null ? status.value() : 200, durationMs, error);
    }

    /** Writes one access-log line; {@code error} is the gateway error code, or null for a response that passed through. */
    static void write(String requestId, String method, String rawPath, String routeId, int status, long durationMs,
                      String error) {
        if (error == null) {
            log.info("requestId={} method={} path={} route={} status={} durationMs={}",
                    requestId, method, rawPath, routeId, status, durationMs);
        }
        else {
            log.warn("requestId={} method={} path={} route={} status={} durationMs={} reason={}",
                    requestId, method, rawPath, routeId, status, durationMs, error);
        }
    }
}
