package com.example.busbooking.gateway.jwt;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Checks access tokens at the edge with the same rules as the backend's {@code JwtService.verify}:
 * at most 8192 characters, RS256 only, signed by the configured public key, matching {@code iss},
 * {@code sub} a positive user ID, {@code iat} and {@code exp} present, {@code iat} not in the future,
 * {@code exp} after {@code iat}, now strictly before {@code exp}, no clock skew.
 *
 * <p>The key is fixed by configuration: header parameters such as {@code jwk}, {@code jku},
 * {@code x5c} or {@code kid} never select it.
 */
@Component
public final class EdgeJwtVerifier {

    private static final int MAX_TOKEN_LENGTH = 8192;
    private static final Pattern USER_ID = Pattern.compile("[1-9][0-9]*");

    private final Clock clock;
    private final JwtParser parser;

    public EdgeJwtVerifier(EdgeJwtProperties properties, Clock clock) {
        this.clock = clock;
        var builder = Jwts.parser();
        var algorithms = builder.sig();
        // Accept RS256 only: no HMAC (algorithm confusion with the public key), no RS384/RS512/PS*/ES*/EdDSA.
        String rs256 = Jwts.SIG.RS256.getId();
        Jwts.SIG.get().values().stream()
                .filter(algorithm -> !rs256.equals(algorithm.getId()))
                .forEach(algorithms::remove);
        this.parser = builder
                .verifyWith(properties.validatedPublicKey())
                .requireIssuer(properties.validatedIssuer())
                .clock(() -> Date.from(clock.instant()))
                .clockSkewSeconds(0)
                .build();
    }

    /** The subject (a positive user ID as a string) when the token is valid; empty otherwise. Never throws. */
    public Optional<String> verify(String token) {
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            return Optional.empty();
        }
        try {
            Claims claims = parser.parseSignedClaims(token).getPayload();
            String subject = claims.getSubject();
            Date issuedAt = claims.getIssuedAt();
            Date expiresAt = claims.getExpiration();
            if (subject == null || !USER_ID.matcher(subject).matches() || issuedAt == null || expiresAt == null) {
                return Optional.empty();
            }
            Long.parseLong(subject); // the backend parses sub as a long; a larger number never authenticates
            Instant issued = issuedAt.toInstant();
            Instant expiry = expiresAt.toInstant();
            Instant now = clock.instant();
            // Enforce the exact expiry boundary independently of the parser's Date comparison.
            if (issued.isAfter(now) || !expiry.isAfter(issued) || !now.isBefore(expiry)) {
                return Optional.empty();
            }
            return Optional.of(subject);
        }
        catch (RuntimeException invalid) {
            // JwtException, IllegalArgumentException (NumberFormatException) or any parser failure:
            // the token is simply not valid; details are dropped because some carry token fragments.
            return Optional.empty();
        }
    }
}
