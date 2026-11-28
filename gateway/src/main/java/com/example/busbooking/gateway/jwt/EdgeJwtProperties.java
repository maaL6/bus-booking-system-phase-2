package com.example.busbooking.gateway.jwt;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code gateway.jwt.*}: the backend's RSA public key ({@code JWT_PUBLIC_KEY}, Base64 of the X.509
 * DER encoding, one line) and the expected issuer ({@code JWT_ISSUER}). The gateway never holds the
 * private key.
 */
@ConfigurationProperties(prefix = "gateway.jwt")
public class EdgeJwtProperties {

    private static final int MIN_RSA_BITS = 2048;

    private String publicKey;
    private String issuer = "busbooking";

    public String getPublicKey() {
        return publicKey;
    }

    public void setPublicKey(String publicKey) {
        this.publicKey = publicKey;
    }

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer;
    }

    /**
     * Decodes and checks {@code JWT_PUBLIC_KEY}. Runs outside property binding so a rejected key is
     * never rendered in a binding error; messages are fixed, carry no key material and chain no cause.
     */
    public PublicKey validatedPublicKey() {
        // An unset JWT_PUBLIC_KEY reaches here as the literal "${JWT_PUBLIC_KEY}": binding leaves an
        // unresolvable placeholder as text. "$" and "{" are not Base64, so no real key starts so.
        if (publicKey == null || publicKey.isBlank() || publicKey.startsWith("${")) {
            throw new IllegalStateException("JWT_PUBLIC_KEY is required");
        }
        byte[] der;
        try {
            der = Base64.getDecoder().decode(publicKey);
        }
        catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("JWT_PUBLIC_KEY must be valid Base64");
        }
        PublicKey key;
        try {
            key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        }
        catch (GeneralSecurityException | RuntimeException notX509Rsa) {
            throw notRsaPublicKey();
        }
        if (!(key instanceof RSAPublicKey rsa) || rsa.getPublicExponent().compareTo(BigInteger.ONE) <= 0) {
            throw notRsaPublicKey();
        }
        if (rsa.getModulus().bitLength() < MIN_RSA_BITS) {
            throw new IllegalStateException("JWT_PUBLIC_KEY requires an RSA key of at least 2048 bits");
        }
        return key;
    }

    /** The expected {@code iss}; must match the backend's {@code JWT_ISSUER} exactly. */
    public String validatedIssuer() {
        if (issuer == null || issuer.isBlank() || !issuer.equals(issuer.strip())) {
            throw new IllegalStateException("JWT_ISSUER must be nonblank without surrounding whitespace");
        }
        return issuer;
    }

    private static IllegalStateException notRsaPublicKey() {
        return new IllegalStateException("JWT_PUBLIC_KEY must be an X.509 RSA public key");
    }

    @Override
    public String toString() {
        return "EdgeJwtProperties[REDACTED]";
    }
}
