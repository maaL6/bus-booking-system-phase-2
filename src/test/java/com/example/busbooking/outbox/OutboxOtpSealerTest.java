package com.example.busbooking.outbox;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxOtpSealerTest {

    private static final String SECRET = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Test
    void sealsAndUnsealsOtpWithoutExposingPlaintextAndRejectsTampering() {
        OutboxOtpSealer sealer = new OutboxOtpSealer(SECRET);
        Instant expiresAt = Instant.parse("2026-12-03T10:15:30Z");

        String sealed = sealer.seal("UserRegistered", 42L, "user@example.com", expiresAt, "654321");
        assertThat(sealed).doesNotContain("654321");
        assertThat(new String(Base64.getDecoder().decode(sealed), StandardCharsets.UTF_8)).doesNotContain("654321");

        String unsealed = sealer.unseal("UserRegistered", 42L, "user@example.com", expiresAt, sealed);
        assertThat(unsealed).isEqualTo("654321");

        // Bound to eventType, userId, email, and expiresAt via AAD.
        assertThatThrownBy(() -> sealer.unseal("VerificationRequested", 42L, "user@example.com", expiresAt, sealed))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sealer.unseal("UserRegistered", 99L, "user@example.com", expiresAt, sealed))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sealer.unseal("UserRegistered", 42L, "other@example.com", expiresAt, sealed))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsWeakOrInvalidSecret() {
        assertThatThrownBy(() -> new OutboxOtpSealer("not-base64!"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboxOtpSealer(Base64.getEncoder().encodeToString("short".getBytes())))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
