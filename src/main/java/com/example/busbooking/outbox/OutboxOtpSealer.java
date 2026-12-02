package com.example.busbooking.outbox;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;

/**
 * Seals short-lived email OTP codes with AES-256-GCM before persisting them in {@code outbox_events}
 * or publishing to RabbitMQ so plaintext OTPs never rest in logs, tables, or broker queues.
 */
public final class OutboxOtpSealer {

    private static final String KEY_DERIVATION_CONTEXT = "busbooking:outbox-otp-seal:v1";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private final SecretKey aesKey;
    private final SecureRandom random = new SecureRandom();

    public OutboxOtpSealer(String base64Secret) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64Secret);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IllegalArgumentException("EMAIL_OTP_SECRET must be valid Base64", invalid);
        }
        if (decoded.length < 32) {
            throw new IllegalArgumentException("EMAIL_OTP_SECRET requires at least 32 decoded bytes");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(decoded, "HmacSHA256"));
            byte[] derived = mac.doFinal(KEY_DERIVATION_CONTEXT.getBytes(StandardCharsets.UTF_8));
            this.aesKey = new SecretKeySpec(derived, "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot derive outbox sealing key", e);
        }
    }

    public String seal(String eventType, Long userId, String email, Instant expiresAt, String code) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(email, "email");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(code, "code");

        byte[] iv = new byte[IV_LENGTH];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(eventType, userId, email, expiresAt));
            byte[] encrypted = cipher.doFinal(code.getBytes(StandardCharsets.UTF_8));
            byte[] combined = ByteBuffer.allocate(IV_LENGTH + encrypted.length)
                    .put(iv)
                    .put(encrypted)
                    .array();
            return Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot seal outbox OTP", e);
        }
    }

    public String unseal(String eventType, Long userId, String email, Instant expiresAt, String sealedCode) {
        if (sealedCode == null || sealedCode.isBlank()) {
            throw new IllegalArgumentException("Missing sealed outbox OTP");
        }
        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(sealedCode);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Malformed sealed outbox OTP", invalid);
        }
        if (combined.length <= IV_LENGTH) {
            throw new IllegalArgumentException("Malformed sealed outbox OTP payload");
        }
        byte[] iv = new byte[IV_LENGTH];
        byte[] encrypted = new byte[combined.length - IV_LENGTH];
        System.arraycopy(combined, 0, iv, 0, IV_LENGTH);
        System.arraycopy(combined, IV_LENGTH, encrypted, 0, encrypted.length);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(eventType, userId, email, expiresAt));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot unseal outbox OTP", e);
        }
    }

    private static byte[] aad(String eventType, Long userId, String email, Instant expiresAt) {
        return (eventType + "\n" + userId + "\n" + email + "\n" + expiresAt).getBytes(StandardCharsets.UTF_8);
    }
}
