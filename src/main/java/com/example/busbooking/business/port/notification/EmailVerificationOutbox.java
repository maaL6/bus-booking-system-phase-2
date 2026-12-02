package com.example.busbooking.business.port.notification;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * Transactional outbox port for queuing email verification events in the same database transaction
 * as account/challenge persistence, without storing plaintext OTPs or calling SMTP on HTTP threads.
 */
public interface EmailVerificationOutbox {

    <T> T runInTransaction(Supplier<T> work);

    void enqueue(String eventType, Long userId, String email, String code, Instant expiresAt);
}
