package com.example.busbooking.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Claims pending rows from {@code outbox_events} using {@code FOR UPDATE SKIP LOCKED}, publishes
 * sealed events to RabbitMQ without holding DB locks across I/O, and records completion or backoff.
 *
 * <p>A row becomes PUBLISHED (and its payload is erased) only after the broker confirmed the message
 * and did not return it (see {@link ConfirmedRabbitPublisher}); every other outcome keeps the payload
 * and schedules a retry. A batch stops at the first publish failure and gives its unattempted rows back
 * at once, and no row is started unless it can finish within the claim lease, so another relay
 * instance never re-claims a row this one is still publishing. Delivery is at least once: a crash
 * between the confirm and the PUBLISHED update re-sends the row after the lease.
 */
@Component
@ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    /** Kept free at the end of the lease for the PUBLISHED/backoff update and clock differences. */
    private static final long LEASE_SAFETY_MS = 2_000L;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final ConfirmedRabbitPublisher publisher;
    private final ObjectMapper json;
    private final int batchSize;
    private final int leaseSeconds;
    private final int maxAttempts;
    private final String routingKey;
    /** Upper bound for one row: the send (connect) plus the confirm wait, each up to the confirm timeout. */
    private final long rowBudgetMs;

    public OutboxRelay(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            ConfirmedRabbitPublisher publisher,
            ObjectMapper json,
            int batchSize,
            int leaseSeconds,
            int maxAttempts) {
        this(jdbc, transactionManager, publisher, json, batchSize, leaseSeconds, maxAttempts, false);
    }

    @Autowired
    public OutboxRelay(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            ConfirmedRabbitPublisher publisher,
            ObjectMapper json,
            @Value("${app.outbox.relay.batch-size:20}") int batchSize,
            @Value("${app.outbox.relay.lease-seconds:30}") int leaseSeconds,
            @Value("${app.outbox.relay.max-attempts:20}") int maxAttempts,
            @Value("${app.rabbitmq.quorum-queues:false}") boolean quorumQueues) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactionTemplate = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.json = Objects.requireNonNull(json, "json");
        this.batchSize = Math.max(1, batchSize);
        this.leaseSeconds = Math.max(5, leaseSeconds);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.routingKey = quorumQueues ? RabbitOutboxConfig.QUORUM_ROUTING_KEY : RabbitOutboxConfig.ROUTING_KEY;
        this.rowBudgetMs = 2 * publisher.confirmTimeout().toMillis();
        if (rowBudgetMs + LEASE_SAFETY_MS > this.leaseSeconds * 1000L) {
            throw new IllegalArgumentException("app.outbox.relay.lease-seconds (" + this.leaseSeconds
                    + ") must exceed 2 x app.outbox.publish-confirm-timeout-ms + " + LEASE_SAFETY_MS + " ms");
        }
    }

    @Scheduled(fixedDelayString = "${app.outbox.relay.poll-interval-ms:500}")
    public void pollAndPublish() {
        long claimedAt = System.nanoTime();
        List<ClaimedOutboxRow> claimed = claimBatch();
        // Latest moment a row may start and still finish (send + confirm) before the lease runs out.
        long latestStart = claimedAt + TimeUnit.MILLISECONDS.toNanos(
                leaseSeconds * 1000L - LEASE_SAFETY_MS - rowBudgetMs);
        for (int i = 0; i < claimed.size(); i++) {
            if (i > 0 && System.nanoTime() - latestStart > 0) {
                release(claimed.subList(i, claimed.size()));
                return;
            }
            if (!processRow(claimed.get(i))) {
                // The broker is unreachable or refusing: do not spend the rest of the lease on it.
                release(claimed.subList(i + 1, claimed.size()));
                return;
            }
        }
    }

    List<ClaimedOutboxRow> claimBatch() {
        return transactionTemplate.execute(status -> jdbc.query("""
                WITH locked AS (
                    SELECT id
                    FROM outbox_events
                    WHERE status = 'PENDING'
                      AND next_attempt_at <= now()
                    ORDER BY next_attempt_at, id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_events o
                SET next_attempt_at = now() + (? * interval '1 second')
                FROM locked
                WHERE o.id = locked.id
                RETURNING o.id, o.event_type, o.payload, o.attempts
                """,
                (rs, rowNum) -> new ClaimedOutboxRow(
                        rs.getLong("id"),
                        rs.getString("event_type"),
                        rs.getString("payload"),
                        rs.getInt("attempts")),
                batchSize, leaseSeconds));
    }

    /** @return false when the publish failed (the row was rescheduled), true otherwise. */
    boolean processRow(ClaimedOutboxRow row) {
        OutboxStoredPayload stored;
        try {
            stored = json.readValue(row.payload(), OutboxStoredPayload.class);
        } catch (RuntimeException parseError) {
            markDead(row.id(), parseError);
            return true;
        }
        VerificationEmailMessage event = new VerificationEmailMessage(
                row.id(),
                row.eventType(),
                stored.userId(),
                stored.email(),
                stored.expiresAt(),
                stored.sealedCode());
        byte[] body = json.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
        Message amqpMessage = MessageBuilder.withBody(body)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId("outbox-" + row.id())
                .build();
        try {
            publisher.publish(RabbitOutboxConfig.EXCHANGE, routingKey, amqpMessage);
        } catch (RuntimeException publishError) {
            recordPublishFailure(row.id(), publishError);
            return false;
        }
        markPublished(row.id());
        return true;
    }

    private void markPublished(Long id) {
        transactionTemplate.executeWithoutResult(status -> jdbc.update("""
                UPDATE outbox_events
                SET status = 'PUBLISHED',
                    published_at = now(),
                    last_error = NULL,
                    payload = '{}'
                WHERE id = ?
                """, id));
    }

    private void markDead(Long id, Throwable cause) {
        String errorName = safeErrorName(cause);
        log.warn("Outbox event malformed, marking DEAD: id={} cause={}", id, errorName);
        transactionTemplate.executeWithoutResult(status -> jdbc.update("""
                UPDATE outbox_events
                SET status = 'DEAD',
                    last_error = ?,
                    payload = '{}'
                WHERE id = ?
                """, errorName, id));
    }

    /** Hands rows this batch claimed but did not attempt back to the queue without counting an attempt. */
    private void release(List<ClaimedOutboxRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(rows.size(), "?"));
        Object[] ids = rows.stream().map(ClaimedOutboxRow::id).toArray();
        transactionTemplate.executeWithoutResult(status -> jdbc.update(
                "UPDATE outbox_events SET next_attempt_at = now() WHERE status = 'PENDING' AND id IN ("
                        + placeholders + ")", ids));
    }

    /**
     * Counts the failed attempt in SQL ({@code attempts + 1}), so concurrent relays never lose an
     * increment, and either schedules the next attempt (2, 4, 8, 16, then 30 s) or marks the row DEAD.
     * The payload is kept either way.
     */
    private void recordPublishFailure(Long id, Throwable cause) {
        String errorName = safeErrorName(cause);
        List<Object[]> updated = transactionTemplate.execute(status -> jdbc.query("""
                UPDATE outbox_events
                SET attempts = attempts + 1,
                    status = CASE WHEN attempts + 1 >= ? THEN 'DEAD' ELSE status END,
                    next_attempt_at = now() + (LEAST(30, 1 << LEAST(attempts + 1, 5)) * interval '1 second'),
                    last_error = ?
                WHERE id = ? AND status = 'PENDING'
                RETURNING attempts, status
                """,
                (rs, rowNum) -> new Object[] {rs.getInt("attempts"), rs.getString("status")},
                maxAttempts, errorName, id));
        if (updated == null || updated.isEmpty()) {
            log.warn("Outbox relay publish failed for a row that is no longer pending: id={} cause={}", id, errorName);
            return;
        }
        int attempts = (Integer) updated.get(0)[0];
        if ("DEAD".equals(updated.get(0)[1])) {
            log.warn("Outbox relay exhausted retries, marking DEAD: id={} attempts={} cause={}",
                    id, attempts, errorName);
        } else {
            log.warn("Outbox relay deferred: id={} attempt={} backoffSeconds={} cause={}",
                    id, attempts, Math.min(30L, 1L << Math.min(attempts, 5)), errorName);
        }
    }

    private static String safeErrorName(Throwable cause) {
        if (cause == null) {
            return "unknown";
        }
        String name = cause.getClass().getSimpleName();
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    record ClaimedOutboxRow(Long id, String eventType, String payload, int attempts) {
    }
}
