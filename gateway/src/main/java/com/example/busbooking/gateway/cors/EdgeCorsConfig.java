package com.example.busbooking.gateway.cors;

import com.example.busbooking.gateway.edge.EdgeHeadersFilter;
import com.example.busbooking.gateway.edge.PathGuardFilter;
import com.example.busbooking.gateway.error.GatewayErrorWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.DefaultCorsProcessor;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * CORS for {@code /api/**}, answered at the edge. The gateway is the only source of CORS headers:
 * preflights never reach the backend, a disallowed origin is a 403 JSON error that is not forwarded,
 * and any {@code Access-Control-*} header in a backend response is dropped so the client sees exactly
 * one {@code Access-Control-Allow-Origin}, the gateway's.
 *
 * <p>The filter runs after {@link EdgeHeadersFilter} and {@link PathGuardFilter} and before routing,
 * so a CORS rejection carries the request id and security headers and is access-logged. A path-guard
 * 400 is produced before this filter runs and therefore carries no CORS headers.
 *
 * <p>{@link GatewayErrorWriter} clears all response headers before writing a gateway-generated error.
 * The CORS headers of an accepted request are therefore re-applied just before commit, so that a
 * browser on an allowed origin can also read gateway errors (404, 413, 502/503/504...). The CORS
 * rejection itself carries none.
 */
@Configuration(proxyBeanMethods = false)
public class EdgeCorsConfig {

    public static final int ORDER = PathGuardFilter.ORDER + 1;

    static final String REJECTED_ATTRIBUTE = "edge.corsRejected";
    static final String HEADERS_ATTRIBUTE = "edge.corsHeaders";

    @Bean
    public EdgeCorsWebFilter edgeCorsWebFilter(@Value("${gateway.cors.allowed-origins:}") String allowedOrigins,
                                               GatewayErrorWriter writer) {
        List<String> origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::strip)
                .filter(origin -> !origin.isEmpty())
                .toList();
        if (origins.stream().anyMatch(origin -> origin.contains("*"))) {
            throw new IllegalStateException("CORS origins must use explicit origins without wildcards");
        }
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(origins);
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Request-Id"));
        cors.setExposedHeaders(List.of("Retry-After", "X-Request-Id"));
        cors.setAllowCredentials(false);
        cors.setMaxAge(600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", cors);
        return new EdgeCorsWebFilter(source, writer);
    }

    /** Drops CORS headers from backend responses; only the gateway answers CORS. */
    @Bean
    public HttpHeadersFilter upstreamCorsHeadersFilter() {
        return new HttpHeadersFilter() {
            @Override
            public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
                HttpHeaders headers = HttpHeaders.copyOf(input);
                for (String name : List.copyOf(headers.headerNames())) {
                    if (name.toLowerCase(Locale.ROOT).startsWith("access-control-")) {
                        headers.remove(name);
                    }
                }
                return headers;
            }

            @Override
            public boolean supports(Type type) {
                return type == Type.RESPONSE;
            }
        };
    }

    /** {@link CorsWebFilter} whose rejections are the standard gateway error. */
    public static class EdgeCorsWebFilter extends CorsWebFilter implements Ordered {

        private final GatewayErrorWriter writer;

        EdgeCorsWebFilter(CorsConfigurationSource source, GatewayErrorWriter writer) {
            super(source, new RecordingCorsProcessor());
            this.writer = writer;
        }

        @Override
        public int getOrder() {
            return ORDER;
        }

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
            exchange.getResponse().beforeCommit(() -> {
                restoreCorsHeaders(exchange);
                return Mono.empty();
            });
            return super.filter(exchange, chain).then(Mono.defer(() ->
                    exchange.getAttribute(REJECTED_ATTRIBUTE) != null
                            ? writer.write(exchange, 403, "FORBIDDEN", "Cross-origin request is not allowed")
                            : Mono.empty()));
        }
    }

    /**
     * Puts back the CORS headers recorded for an accepted request: {@code Access-Control-*} replaced
     * (so exactly one value each), {@code Vary} values added only where missing.
     */
    static void restoreCorsHeaders(ServerWebExchange exchange) {
        HttpHeaders recorded = exchange.getAttribute(HEADERS_ATTRIBUTE);
        if (recorded == null || exchange.getAttribute(REJECTED_ATTRIBUTE) != null) {
            return;
        }
        HttpHeaders headers = exchange.getResponse().getHeaders();
        recorded.forEach((name, values) -> {
            if (name.equalsIgnoreCase(HttpHeaders.VARY)) {
                List<String> present = headers.getOrEmpty(HttpHeaders.VARY);
                values.stream().filter(value -> !present.contains(value))
                        .forEach(value -> headers.add(HttpHeaders.VARY, value));
            }
            else {
                headers.put(name, values);
            }
        });
    }

    /**
     * Spring's checks, with one stricter rule: a preflight is rejected when <em>any</em> requested
     * header is not allowed (Spring alone answers with the allowed subset). A rejection is only
     * recorded on the exchange. {@link CorsWebFilter}
     * then ends the exchange without calling the rest of the chain, and {@link EdgeCorsWebFilter}
     * writes the error body.
     */
    static final class RecordingCorsProcessor extends DefaultCorsProcessor {

        @Override
        protected @Nullable List<String> checkHeaders(CorsConfiguration config, List<String> requestHeaders) {
            List<String> allowed = super.checkHeaders(config, requestHeaders);
            long requested = requestHeaders.stream().filter(header -> !header.isBlank()).count();
            return allowed != null && allowed.size() == requested ? allowed : null;
        }

        @Override
        public boolean process(@Nullable CorsConfiguration config, ServerWebExchange exchange) {
            boolean valid = super.process(config, exchange);
            if (!valid) {
                exchange.getAttributes().put(REJECTED_ATTRIBUTE, Boolean.TRUE);
                return false;
            }
            HttpHeaders recorded = new HttpHeaders();
            exchange.getResponse().getHeaders().forEach((name, values) -> {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.startsWith("access-control-") || lower.equals("vary")) {
                    recorded.put(name, List.copyOf(values));
                }
            });
            if (!recorded.isEmpty()) {
                exchange.getAttributes().put(HEADERS_ATTRIBUTE, recorded);
            }
            return true;
        }
    }
}
