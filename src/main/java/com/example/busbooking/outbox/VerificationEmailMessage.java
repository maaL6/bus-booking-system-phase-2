package com.example.busbooking.outbox;

import java.time.Instant;

/** RabbitMQ verification email message; never holds plaintext OTP. */
public record VerificationEmailMessage(
        Long outboxId,
        String eventType,
        Long userId,
        String email,
        Instant expiresAt,
        String sealedCode) {
}
