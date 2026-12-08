package com.example.busbooking.outbox;

import java.time.Instant;

/** JSON payload persisted in {@code outbox_events.payload}; never holds plaintext OTP. */
public record OutboxStoredPayload(
        Long userId,
        String email,
        Instant expiresAt,
        String sealedCode) {
}
