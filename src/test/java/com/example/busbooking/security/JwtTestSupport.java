package com.example.busbooking.security;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.*;
import java.util.Base64;

public final class JwtTestSupport {
    public static final Instant NOW = Instant.parse("2026-10-22T00:00:00Z");
    public static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    /** RSA 2048 pair generated per test JVM; never written anywhere. */
    public static final KeyPair KEY_PAIR = rsaKeyPair(2048);
    /** Base64 of the PKCS#8 DER private key, the format of {@code JWT_PRIVATE_KEY}. */
    public static final String PRIVATE_KEY = encode(KEY_PAIR.getPrivate().getEncoded());

    private JwtTestSupport() { }

    public static JwtProperties properties() {
        return properties(PRIVATE_KEY);
    }

    public static JwtProperties properties(String privateKey) {
        var properties = new JwtProperties();
        properties.setPrivateKey(privateKey);
        properties.setIssuer("busbooking-test");
        properties.setExpirationMs(3_600_000);
        return properties;
    }

    public static KeyPair rsaKeyPair(int bits) {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String encode(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
