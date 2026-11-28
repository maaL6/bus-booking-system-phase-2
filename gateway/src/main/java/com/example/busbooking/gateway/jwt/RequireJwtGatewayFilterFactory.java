package com.example.busbooking.gateway.jwt;

import com.example.busbooking.gateway.error.GatewayErrorWriter;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * {@code RequireJwt}: a protected route needs exactly one {@code Authorization: Bearer <token>} line
 * (scheme case-insensitive, one space, no whitespace in the token, as the backend's
 * {@code JwtAuthenticationFilter} parses it) carrying a token {@link EdgeJwtVerifier} accepts.
 * Otherwise the gateway answers the backend's 401 itself and the backend is never contacted.
 *
 * <p>On success the subject is stored in {@link #SUBJECT_ATTRIBUTE} and the request is forwarded
 * unchanged: {@code Authorization} as received, no identity headers added. The backend still
 * verifies the token and makes every authorization decision.
 */
@Component
public class RequireJwtGatewayFilterFactory extends AbstractGatewayFilterFactory<Object> {

    /** Exchange attribute holding the verified subject (the key for per-user rate limits). */
    public static final String SUBJECT_ATTRIBUTE = "edge.jwt.subject";

    private static final Pattern BEARER = Pattern.compile("Bearer ([^\\s]+)", Pattern.CASE_INSENSITIVE);

    private final EdgeJwtVerifier verifier;
    private final GatewayErrorWriter errors;

    public RequireJwtGatewayFilterFactory(EdgeJwtVerifier verifier, GatewayErrorWriter errors) {
        super(Object.class);
        this.verifier = verifier;
        this.errors = errors;
    }

    @Override
    public GatewayFilter apply(Object config) {
        return (exchange, chain) -> {
            Optional<String> subject = bearerToken(exchange).flatMap(verifier::verify);
            if (subject.isEmpty()) {
                return unauthorized(exchange);
            }
            exchange.getAttributes().put(SUBJECT_ATTRIBUTE, subject.get());
            return chain.filter(exchange);
        };
    }

    /**
     * The token of the only {@code Authorization} line. Reactor Netty keeps repeated header lines as
     * separate values (refused here); a comma-folded line contains whitespace and fails the pattern.
     */
    private static Optional<String> bearerToken(ServerWebExchange exchange) {
        List<String> values = exchange.getRequest().getHeaders().getOrEmpty(HttpHeaders.AUTHORIZATION);
        if (values.size() != 1) {
            return Optional.empty();
        }
        Matcher bearer = BEARER.matcher(values.getFirst());
        return bearer.matches() ? Optional.of(bearer.group(1)) : Optional.empty();
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        HttpHeaders challenge = new HttpHeaders();
        challenge.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        return errors.write(exchange, 401, "UNAUTHORIZED", "Authentication is required", challenge);
    }
}
