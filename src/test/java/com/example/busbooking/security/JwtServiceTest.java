package com.example.busbooking.security;

import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.time.*;
import java.util.*;

import static com.example.busbooking.security.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.*;

class JwtServiceTest {
    private final JwtService jwt = new JwtService(properties(), CLOCK);

    @Test
    void issuesOnlyIdentityAndRequiredClaimsWithTtlInSeconds() {
        var result = jwt.issue(42L);
        assertThat(result.expiresInSeconds()).isEqualTo(3600);
        var verified = jwt.verify(result.value());
        assertThat(verified).isEqualTo(new VerifiedToken(42L, NOW, NOW.plusSeconds(3600)));
        var parsed = Jwts.parser().verifyWith(KEY_PAIR.getPublic()).clock(() -> Date.from(NOW))
                .build().parseSignedClaims(result.value());
        assertThat(parsed.getPayload()).containsOnlyKeys("sub", "iat", "exp", "iss");
        assertThat(result.toString()).doesNotContain(result.value());
        assertThat(verified.toString()).doesNotContain(result.value());
    }

    @Test
    void issuedTokenUsesRs256() {
        String token = jwt.issue(42L).value();
        var parsed = Jwts.parser().verifyWith(KEY_PAIR.getPublic()).clock(() -> Date.from(NOW))
                .build().parseSignedClaims(token);
        assertThat(parsed.getHeader().getAlgorithm()).isEqualTo("RS256");
        assertThat(decodeJson(token.split("\\.")[0])).isEqualTo("{\"alg\":\"RS256\"}");
    }

    @Test
    void hs256TokenSignedWithThePublicKeyBytesIsRejected() {
        // Algorithm confusion: an attacker who knows the public key uses it as an HMAC secret.
        // End-to-end check of the attack only: jjwt 0.13 already refuses to verify an HS* token with a PublicKey
        // (key-type mismatch), so this passes even without the registry restriction. The restriction itself
        // is proven by rs384AndPs256TokensFromTheRightKeyAreRejected.
        byte[] publicKeyBytes = KEY_PAIR.getPublic().getEncoded();
        assertRejected(builder(validClaims())
                .signWith(new SecretKeySpec(publicKeyBytes, "HmacSHA256"), Jwts.SIG.HS256).compact());
        // Hand-built too, so no guard on the library's signing path can hide how the verifier behaves.
        assertRejected(hmacSigned(publicKeyBytes));
        String pem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(publicKeyBytes)
                + "\n-----END PUBLIC KEY-----\n";
        assertRejected(hmacSigned(pem.getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void unsignedAlgNoneTokenIsRejected() {
        assertRejected(builder(validClaims()).compact());
        String payload = encodeJson(validPayloadJson());
        String validSignature = jwt.issue(42L).value().split("\\.")[2];
        for (String header : List.of("{\"alg\":\"none\"}", "{\"alg\":\"None\"}", "{\"alg\":\"NONE\"}")) {
            assertRejected(encodeJson(header) + "." + payload + ".");
            assertRejected(encodeJson(header) + "." + payload + "." + validSignature);
        }
    }

    @Test
    void rs384AndPs256TokensFromTheRightKeyAreRejected() {
        PrivateKey key = KEY_PAIR.getPrivate();
        for (var algorithm : List.of(Jwts.SIG.RS384, Jwts.SIG.RS512, Jwts.SIG.PS256, Jwts.SIG.PS384, Jwts.SIG.PS512)) {
            String token = builder(validClaims()).signWith(key, algorithm).compact();
            // A permissive parser accepts the same token, so only the algorithm restriction rejects it.
            assertThat(Jwts.parser().verifyWith(KEY_PAIR.getPublic()).clock(() -> Date.from(NOW)).build()
                    .parseSignedClaims(token).getPayload().getSubject()).isEqualTo("42");
            assertRejected(token);
        }
    }

    @Test
    void tokenFromAnotherRsaKeyIsRejected() {
        var otherKey = rsaKeyPair(2048).getPrivate();
        assertRejected(builder(validClaims()).signWith(otherKey, Jwts.SIG.RS256).compact());
        assertRejected(builder(validClaims()).header().keyId("busbooking").and()
                .signWith(otherKey, Jwts.SIG.RS256).compact());
    }

    @Test
    void legacyHs256TokenIsRejected() {
        // The HS256 test secret used before the RS256 cut-over, and the all-zero key the old unit tests used.
        for (String secret : List.of("cGhhc2UyLXRlc3Qtb25seS1qd3Qta2V5LTMyLWJ5dGVz", encode(new byte[64]))) {
            var key = new SecretKeySpec(Base64.getDecoder().decode(secret), "HmacSHA256");
            assertRejected(builder(validClaims()).signWith(key, Jwts.SIG.HS256).compact());
            assertRejected(hmacSigned(Base64.getDecoder().decode(secret)));
        }
    }

    @Test
    void rejectsNonpositiveOrMissingIdAtIssuance() {
        for (Long id : new Long[] {null, 0L, -1L}) {
            assertThatThrownBy(() -> jwt.issue(id)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsExpiredTokensAtTheExactBoundaryWithoutSleep() {
        String token = jwt.issue(42L).value();
        assertThat(new JwtService(properties(), Clock.fixed(NOW.plusSeconds(3599), ZoneOffset.UTC)).verify(token).userId())
                .isEqualTo(42L);
        assertRejectedAt(token, NOW.plusSeconds(3600));
        assertRejectedAt(token, NOW.plusSeconds(3601));
    }

    @Test
    void issuesWholeSecondDatesEvenWithFractionalClock() {
        var fractional = new JwtService(properties(), Clock.fixed(NOW.plusMillis(987), ZoneOffset.UTC));
        var result = fractional.issue(42L);
        assertThat(fractional.verify(result.value()).issuedAt()).isEqualTo(NOW);
        assertThat(fractional.verify(result.value()).expiresAt()).isEqualTo(NOW.plusSeconds(3600));
    }

    @Test
    void rejectsDifferentKeysAndIssuer() {
        String token = jwt.issue(42L).value();
        var differentKey = properties(encode(rsaKeyPair(2048).getPrivate().getEncoded()));
        assertThatThrownBy(() -> new JwtService(differentKey, CLOCK).verify(token)).isInstanceOf(JwtAuthenticationException.class);
        var differentIssuer = properties();
        differentIssuer.setIssuer("other-app");
        assertThatThrownBy(() -> new JwtService(differentIssuer, CLOCK).verify(token)).isInstanceOf(JwtAuthenticationException.class);
    }

    @Test
    void requiresAllFourClaims() {
        for (String claim : List.of("sub", "iat", "exp", "iss")) {
            Map<String, Object> claims = validClaims();
            claims.remove(claim);
            assertRejected(sign(claims));
        }
    }

    @Test
    void rejectsNoncanonicalOrOutOfRangeSubjects() {
        for (String subject : List.of("", "0", "-1", "1.5", "abc", "+1", "01", " 1", "9223372036854775808")) {
            var claims = validClaims();
            claims.put("sub", subject);
            assertRejected(sign(claims));
        }
    }

    @Test
    void rejectsFutureIssuedAtAndInvalidDateOrder() {
        var future = validClaims();
        future.put("iat", Date.from(NOW.plusSeconds(1)));
        assertRejected(sign(future));
        var unordered = validClaims();
        unordered.put("iat", Date.from(NOW.plusSeconds(3601)));
        assertRejected(sign(unordered));
        var equal = validClaims();
        equal.put("exp", Date.from(NOW));
        assertRejected(sign(equal));
    }

    @Test
    void rejectsMalformedMissingOrOversizedTokensWithoutLeakingParserDetails() {
        for (String token : new String[] {null, "", " ", "not-a-token", "a.b.c", "a".repeat(8193)}) {
            assertRejected(token);
        }
        String token = jwt.issue(42L).value();
        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + encodeJson("{\"sub\":\"999\"}") + "." + parts[2];
        assertRejected(tampered);
    }

    @Test
    void rejectsWrongClaimTypesAndFutureNotBefore() {
        String payload = "{\"sub\":\"42\",\"iss\":\"busbooking-test\",\"iat\":\"not-a-date\",\"exp\":1792630800}";
        assertRejected(Jwts.builder().content(payload).signWith(KEY_PAIR.getPrivate(), Jwts.SIG.RS256).compact());
        var notYetValid = validClaims();
        notYetValid.put("nbf", Date.from(NOW.plusSeconds(60)));
        assertRejected(sign(notYetValid));
    }

    private Map<String, Object> validClaims() {
        var claims = new HashMap<String, Object>();
        claims.put("sub", "42");
        claims.put("iss", "busbooking-test");
        claims.put("iat", Date.from(NOW));
        claims.put("exp", Date.from(NOW.plusSeconds(3600)));
        return claims;
    }

    private static String validPayloadJson() {
        return "{\"sub\":\"42\",\"iss\":\"busbooking-test\",\"iat\":" + NOW.getEpochSecond()
                + ",\"exp\":" + NOW.plusSeconds(3600).getEpochSecond() + "}";
    }

    private io.jsonwebtoken.JwtBuilder builder(Map<String, Object> claims) { return Jwts.builder().claims(claims); }
    private String sign(Map<String, Object> claims) {
        return builder(claims).signWith(KEY_PAIR.getPrivate(), Jwts.SIG.RS256).compact();
    }

    private static String hmacSigned(byte[] secret) {
        String signingInput = encodeJson("{\"alg\":\"HS256\",\"typ\":\"JWT\"}") + "." + encodeJson(validPayloadJson());
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String encodeJson(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeJson(String part) {
        return new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
    }

    private void assertRejectedAt(String token, Instant now) {
        assertThatThrownBy(() -> new JwtService(properties(), Clock.fixed(now, ZoneOffset.UTC)).verify(token))
                .isInstanceOf(JwtAuthenticationException.class).hasMessage("Authentication is required");
    }

    private void assertRejected(String token) {
        assertThatThrownBy(() -> jwt.verify(token)).isInstanceOf(JwtAuthenticationException.class)
                .hasMessage("Authentication is required").hasNoCause();
    }
}
