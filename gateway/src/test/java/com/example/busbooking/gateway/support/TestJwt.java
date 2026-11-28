package com.example.busbooking.gateway.support;

import io.jsonwebtoken.Jwts;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

/**
 * Test-only RSA key pair, generated once per test JVM, and RS256 tokens signed with it. Its public
 * key is the gateway's {@code JWT_PUBLIC_KEY} in every Spring Boot test (see
 * {@link TestJwtEnvironmentPostProcessor}); no key material is stored anywhere.
 */
public final class TestJwt {

    public static final String ISSUER = "busbooking";

    private static final KeyPair KEYS = rsa(2048);

    private TestJwt() { }

    public static KeyPair keys() {
        return KEYS;
    }

    /** Base64 (one line) of the X.509 DER public key, the format of {@code JWT_PUBLIC_KEY}. */
    public static String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(KEYS.getPublic().getEncoded());
    }

    /** An RS256 token for {@code subject} valid from {@code issuedAt} until {@code expiresAt}. */
    public static String token(String subject, Instant issuedAt, Instant expiresAt) {
        return Jwts.builder()
                .subject(subject)
                .issuer(ISSUER)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt))
                .signWith(KEYS.getPrivate(), Jwts.SIG.RS256)
                .compact();
    }

    /** A token for user 1 that is valid now on the system clock (issued a minute ago, valid for an hour). */
    public static String validToken() {
        Instant now = Instant.now();
        return token("1", now.minusSeconds(60), now.plusSeconds(3600));
    }

    /** {@code Authorization} value carrying {@link #validToken()}. */
    public static String bearer() {
        return "Bearer " + validToken();
    }

    public static KeyPair rsa(int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        }
        catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
