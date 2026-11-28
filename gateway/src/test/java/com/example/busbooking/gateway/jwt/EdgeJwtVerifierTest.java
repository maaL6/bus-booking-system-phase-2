package com.example.busbooking.gateway.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.example.busbooking.gateway.support.TestJwt;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Jwks;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.RsaPublicJwk;
import io.jsonwebtoken.security.SignatureAlgorithm;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class EdgeJwtVerifierTest {

    static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");
    static final Instant IAT = NOW.minusSeconds(600);
    static final Instant EXP = NOW.plusSeconds(3600);
    static final KeyPair KEYS = TestJwt.keys();
    static final KeyPair OTHER_KEYS = TestJwt.rsa(2048);

    static EdgeJwtVerifier verifierAt(Instant now) {
        return new EdgeJwtVerifier(properties(TestJwt.publicKeyBase64()), Clock.fixed(now, ZoneOffset.UTC));
    }

    static EdgeJwtProperties properties(String publicKey) {
        EdgeJwtProperties properties = new EdgeJwtProperties();
        properties.setPublicKey(publicKey);
        properties.setIssuer("busbooking");
        return properties;
    }

    static JwtBuilder claims() {
        return Jwts.builder().subject("42").issuer("busbooking").issuedAt(Date.from(IAT)).expiration(Date.from(EXP));
    }

    static String rs256(JwtBuilder builder) {
        return builder.signWith(KEYS.getPrivate(), Jwts.SIG.RS256).compact();
    }

    final EdgeJwtVerifier verifier = verifierAt(NOW);

    // --- Accepted -----------------------------------------------------------------------------------

    @Test
    void validTokenReturnsItsSubject() {
        assertThat(verifier.verify(rs256(claims()))).contains("42");
    }

    @Test
    void validOneSecondBeforeExpiry() {
        assertThat(verifierAt(EXP.minusSeconds(1)).verify(rs256(claims()))).contains("42");
    }

    @Test
    void tokenOfExactly8192CharactersIsAccepted() {
        String token = signedTokenOfLength(8192);
        assertThat(verifier.verify(token)).contains("42");
    }

    /** A correctly signed RS256 token of exactly {@code length} characters (padded header and claims). */
    static String signedTokenOfLength(int length) {
        for (int headerPad = 0; headerPad < 4; headerPad++) {
            int estimate = (length - paddedToken(headerPad, 0).length()) * 3 / 4;
            for (int pad = Math.max(0, estimate - 4); pad <= estimate + 4; pad++) {
                String token = paddedToken(headerPad, pad);
                if (token.length() == length) {
                    return token;
                }
            }
        }
        throw new AssertionError("no token of length " + length);
    }

    private static String paddedToken(int headerPad, int pad) {
        return rs256(claims().header().add("x", "h".repeat(headerPad)).and().claim("pad", "p".repeat(pad)));
    }

    // --- Rules of JwtService.verify -----------------------------------------------------------------

    @Test
    void invalidExactlyAtExpiry() {
        assertThat(verifierAt(EXP).verify(rs256(claims()))).isEmpty();
    }

    @Test
    void invalidAfterExpiry() {
        assertThat(verifierAt(EXP.plusSeconds(1)).verify(rs256(claims()))).isEmpty();
    }

    @Test
    void issuedAtInTheFutureIsRejected() {
        assertThat(verifier.verify(rs256(claims().issuedAt(Date.from(NOW.plusSeconds(1)))))).isEmpty();
        assertThat(verifier.verify(rs256(claims().issuedAt(Date.from(NOW))))).contains("42");
    }

    @Test
    void expiryNotAfterIssuedAtIsRejected() {
        assertThat(verifierAt(IAT).verify(rs256(claims().expiration(Date.from(IAT))))).isEmpty();
    }

    @Test
    void missingExpiryIsRejected() {
        assertThat(verifier.verify(rs256(claims().expiration(null)))).isEmpty();
    }

    @Test
    void missingIssuedAtIsRejected() {
        assertThat(verifier.verify(rs256(claims().issuedAt(null)))).isEmpty();
    }

    @Test
    void missingSubjectIsRejected() {
        assertThat(verifier.verify(rs256(claims().subject(null)))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "01", "abc", "-1", "1.0", " 1", "9223372036854775808"})
    void subjectThatIsNotAPositiveUserIdIsRejected(String subject) {
        assertThat(verifier.verify(rs256(claims().subject(subject)))).isEmpty();
    }

    @Test
    void wrongIssuerIsRejected() {
        assertThat(verifier.verify(rs256(claims().issuer("someone-else")))).isEmpty();
        assertThat(verifier.verify(rs256(claims().issuer(null)))).isEmpty();
    }

    @Test
    void tokenLongerThan8192CharactersIsRejected() {
        String token = signedTokenOfLength(8193);

        // Positive control: the token is otherwise valid; only its length is refused.
        assertThat(Jwts.parser().verifyWith(KEYS.getPublic()).clock(() -> Date.from(NOW)).build()
                .parseSignedClaims(token).getPayload().getSubject()).isEqualTo("42");
        assertThat(verifier.verify(token)).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "abc", "a.b.c", "a.b", "....", "eyJhbGciOiJSUzI1NiJ9.e30.", "Bearer x.y.z"})
    void garbageIsRejectedWithoutThrowing(String token) {
        assertThatCode(() -> assertThat(verifier.verify(token)).isEmpty()).doesNotThrowAnyException();
    }

    @Test
    void tamperedSignatureIsRejected() {
        String token = rs256(claims());
        int last = token.length() - 2;
        String tampered = token.substring(0, last) + (token.charAt(last) == 'A' ? 'B' : 'A') + token.charAt(last + 1);
        assertThat(verifier.verify(tampered)).isEmpty();
    }

    // --- Review Focus 4 -----------------------------------------------------------------------------

    @Test
    void hs256TokenSignedWithThePublicKeyBytesIsRejected() {
        String token = claims().signWith(Keys.hmacShaKeyFor(KEYS.getPublic().getEncoded()), Jwts.SIG.HS256).compact();
        assertThat(verifier.verify(token)).isEmpty();
    }

    @Test
    void unsignedAlgNoneTokenIsRejected() {
        String token = claims().compact();
        assertThat(token).endsWith(".");
        assertThat(verifier.verify(token)).isEmpty();
    }

    static Stream<Arguments> otherRsaAlgorithms() {
        return Stream.of(Arguments.of(Jwts.SIG.RS384), Arguments.of(Jwts.SIG.RS512), Arguments.of(Jwts.SIG.PS256),
                Arguments.of(Jwts.SIG.PS384), Arguments.of(Jwts.SIG.PS512));
    }

    @ParameterizedTest
    @MethodSource("otherRsaAlgorithms")
    void rsaAlgorithmsOtherThanRs256FromTheRightKeyAreRejected(SignatureAlgorithm algorithm) {
        String token = claims().signWith(KEYS.getPrivate(), algorithm).compact();

        // Positive control: the same token is genuine for a parser that allows every algorithm.
        assertThat(Jwts.parser().verifyWith(KEYS.getPublic()).clock(() -> Date.from(NOW)).build()
                .parseSignedClaims(token).getPayload().getSubject()).isEqualTo("42");
        assertThat(verifier.verify(token)).isEmpty();
    }

    @Test
    void tokenFromAnotherRsaKeyIsRejected() {
        String token = claims().signWith(OTHER_KEYS.getPrivate(), Jwts.SIG.RS256).compact();
        assertThat(verifier.verify(token)).isEmpty();
    }

    @Test
    void embeddedJwkAndKeyIdCannotSelectTheVerificationKey() {
        RsaPublicJwk attackerJwk = Jwks.builder().key((RSAPublicKey) OTHER_KEYS.getPublic()).build();
        String token = claims().header().jwk(attackerJwk).keyId("busbooking").and()
                .signWith(OTHER_KEYS.getPrivate(), Jwts.SIG.RS256).compact();

        // Positive control: the token is genuine for the attacker's own key.
        assertThat(Jwts.parser().verifyWith(OTHER_KEYS.getPublic()).clock(() -> Date.from(NOW)).build()
                .parseSignedClaims(token).getPayload().getSubject()).isEqualTo("42");
        assertThat(verifier.verify(token)).isEmpty();
    }

    @Test
    void verifierNeverThrowsForAnyTokenShape() {
        assertThatCode(() -> {
            verifier.verify(claims().signWith(KEYS.getPrivate(), Jwts.SIG.RS384).compact());
            verifier.verify("eyJhbGciOiJSUzI1NiJ9.!!!.###");
            verifier.verify("e30.e30.e30");
        }).doesNotThrowAnyException();
    }

    // --- Configuration ------------------------------------------------------------------------------

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "${JWT_PUBLIC_KEY}"})
    void missingPublicKeyFailsStartup(String value) {
        assertConfigurationError(value, "JWT_PUBLIC_KEY is required");
    }

    @Test
    void invalidBase64FailsWithFixedMessage() {
        assertConfigurationError("not*base64!secret-material", "JWT_PUBLIC_KEY must be valid Base64");
    }

    static Stream<Arguments> notAnX509RsaPublicKey() throws Exception {
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        byte[] random = new byte[300];
        new java.security.SecureRandom().nextBytes(random);
        Base64.Encoder base64 = Base64.getEncoder();
        return Stream.of(
                Arguments.of("EC public key", base64.encodeToString(ec.generateKeyPair().getPublic().getEncoded())),
                Arguments.of("random bytes", base64.encodeToString(random)),
                Arguments.of("RSA private key", base64.encodeToString(KEYS.getPrivate().getEncoded())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notAnX509RsaPublicKey")
    void keyThatIsNotAnX509RsaPublicKeyFailsWithFixedMessage(String description, String value) {
        assertConfigurationError(value, "JWT_PUBLIC_KEY must be an X.509 RSA public key");
    }

    @Test
    void rsaKeyBelow2048BitsFailsWithFixedMessage() {
        String weak = Base64.getEncoder().encodeToString(TestJwt.rsa(1024).getPublic().getEncoded());
        assertConfigurationError(weak, "JWT_PUBLIC_KEY requires an RSA key of at least 2048 bits");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" busbooking", "busbooking "})
    void invalidIssuerFailsStartup(String issuer) {
        EdgeJwtProperties properties = properties(TestJwt.publicKeyBase64());
        properties.setIssuer(issuer);
        IllegalStateException error = catchThrowableOfType(IllegalStateException.class,
                () -> new EdgeJwtVerifier(properties, Clock.systemUTC()));
        assertThat(error).hasMessage("JWT_ISSUER must be nonblank without surrounding whitespace").hasNoCause();
    }

    @Test
    void propertiesNeverRenderTheKey() {
        assertThat(properties(TestJwt.publicKeyBase64()).toString()).isEqualTo("EdgeJwtProperties[REDACTED]");
    }

    private static void assertConfigurationError(String value, String message) {
        IllegalStateException error = catchThrowableOfType(IllegalStateException.class,
                () -> new EdgeJwtVerifier(properties(value), Clock.systemUTC()));
        assertThat(error).hasMessage(message).hasNoCause();
        if (value != null && !value.isBlank()) {
            assertThat(error.getMessage()).doesNotContain(value);
        }
        assertThat(error.getSuppressed()).isEmpty();
    }
}
