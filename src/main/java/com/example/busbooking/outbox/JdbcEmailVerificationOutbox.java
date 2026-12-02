package com.example.busbooking.outbox;

import com.example.busbooking.business.port.notification.EmailVerificationOutbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;

/** Persists verification events into {@code outbox_events} within the caller's PostgreSQL transaction. */
public final class JdbcEmailVerificationOutbox implements EmailVerificationOutbox {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final OutboxOtpSealer sealer;
    private final ObjectMapper json;

    public JdbcEmailVerificationOutbox(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            OutboxOtpSealer sealer,
            ObjectMapper json) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactionTemplate = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.json = Objects.requireNonNull(json, "json");
    }

    @Override
    public <T> T runInTransaction(Supplier<T> work) {
        return transactionTemplate.execute(status -> work.get());
    }

    @Override
    public void enqueue(String eventType, Long userId, String email, String code, Instant expiresAt) {
        String sealed = sealer.seal(eventType, userId, email, expiresAt, code);
        String payload = json.writeValueAsString(new OutboxStoredPayload(userId, email, expiresAt, sealed));
        jdbc.update("""
                INSERT INTO outbox_events (event_type, aggregate_type, aggregate_id, payload)
                VALUES (?, 'USER', ?, ?)
                """, eventType, userId, payload);
    }
}
