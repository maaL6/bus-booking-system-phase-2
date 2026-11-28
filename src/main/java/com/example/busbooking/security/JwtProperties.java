package com.example.busbooking.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

@ConfigurationProperties(prefix = "jwt")
public class JwtProperties {
    private static final int MIN_RSA_BITS = 2048;

    private String privateKey;
    private long expirationMs = 86_400_000;
    private String issuer = "busbooking";

    public String getPrivateKey() { return privateKey; }
    public void setPrivateKey(String privateKey) { this.privateKey = privateKey; }
    public long getExpirationMs() { return expirationMs; }
    public void setExpirationMs(long expirationMs) { this.expirationMs = expirationMs; }
    public String getIssuer() { return issuer; }
    public void setIssuer(String issuer) { this.issuer = issuer; }

    /**
     * Decodes {@code JWT_PRIVATE_KEY} (Base64 of a PKCS#8 DER RSA private key) and derives its public key.
     * Validates outside property binding so a rejected key is never rendered in a binding error; no message
     * carries key material and no library exception is chained as a cause.
     */
    public KeyPair validatedKeyPair() {
        // An unset JWT_PRIVATE_KEY reaches here as the literal "${JWT_PRIVATE_KEY}": configuration-properties
        // binding leaves unresolvable placeholders as text. "$" and "{" are not Base64, so no real key starts so.
        if (privateKey == null || privateKey.isBlank() || privateKey.startsWith("${")) {
            throw new IllegalStateException("JWT_PRIVATE_KEY is required");
        }
        byte[] decoded;
        try { decoded = Base64.getDecoder().decode(privateKey); }
        catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("JWT_PRIVATE_KEY must be valid Base64");
        }
        KeyPair pair = rsaKeyPair(decoded);
        if (expirationMs < 1000 || expirationMs % 1000 != 0) {
            throw new IllegalStateException("JWT_EXPIRATION_MS must be positive whole seconds in milliseconds");
        }
        if (issuer == null || issuer.isBlank() || !issuer.equals(issuer.strip())) {
            throw new IllegalStateException("JWT_ISSUER must be nonblank without surrounding whitespace");
        }
        return pair;
    }

    private static KeyPair rsaKeyPair(byte[] pkcs8) {
        KeyFactory rsa;
        try { rsa = KeyFactory.getInstance("RSA"); }
        catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("RSA is not available in this JVM");
        }
        PrivateKey key;
        try { key = rsa.generatePrivate(new PKCS8EncodedKeySpec(pkcs8)); }
        catch (GeneralSecurityException | RuntimeException notPkcs8Rsa) {
            throw invalidKey();
        }
        // Only a key carrying the CRT parameters (as `openssl genpkey` writes) includes the public exponent.
        if (!(key instanceof RSAPrivateCrtKey crt) || crt.getPublicExponent().signum() <= 0) {
            throw invalidKey();
        }
        if (crt.getModulus().bitLength() < MIN_RSA_BITS) {
            throw new IllegalStateException("JWT_PRIVATE_KEY requires an RSA key of at least 2048 bits");
        }
        PublicKey publicKey;
        try {
            publicKey = rsa.generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
        } catch (GeneralSecurityException | RuntimeException inconsistent) {
            throw invalidKey();
        }
        var pair = new KeyPair(publicKey, key);
        requireMatchingPair(pair);
        return pair;
    }

    /** Fails startup on an internally inconsistent key instead of issuing tokens that can never verify. */
    private static void requireMatchingPair(KeyPair pair) {
        byte[] probe = "busbooking-jwt-key-check".getBytes(StandardCharsets.US_ASCII);
        boolean matches;
        try {
            var signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(pair.getPrivate());
            signer.update(probe);
            byte[] signature = signer.sign();
            var verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pair.getPublic());
            verifier.update(probe);
            matches = verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException failed) {
            matches = false;
        }
        if (!matches) {
            throw invalidKey();
        }
    }

    private static IllegalStateException invalidKey() {
        return new IllegalStateException("JWT_PRIVATE_KEY must be a PKCS#8 RSA private key");
    }

    @Override
    public String toString() { return "JwtProperties[REDACTED]"; }
}
