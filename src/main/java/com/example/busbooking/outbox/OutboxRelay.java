package com.example.busbooking.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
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
import java.util.List;
import java.util.Objects;

/**
 * Claims pending rows from {@code outbox_events} using {@code FOR UPDATE SKIP LOCKED}, publishes
 * sealed events to RabbitMQ without holding DB locks across I/O, and records completion or backoff.
 */
@Component
@ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper json;
    private final int batchSize;
    private final int leaseSeconds;
    private final int maxAttempts;

    @Autowired
    public OutboxRelay(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            RabbitTemplate rabbitTemplate,
            ObjectMapper json,
            @Value("${app.outbox.relay.batch-size:20}") int batchSize,
            @Value("${app.outbox.relay.lease-seconds:30}") int leaseSeconds,
            @Value("${app.outbox.relay.max-attempts:20}") int maxAttempts) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactionTemplate = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.rabbitTemplate = Objects.requireNonNull(rabbitTemplate, "rabbitTemplate");
        this.json = Objects.requireNonNull(json, "json");
        this.batchSize = Math.max(1, batchSize);
        this.leaseSeconds = Math.max(5, leaseSeconds);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    @Scheduled(fixedDelayString = "${app.outbox.relay.poll-interval-ms:500}")
    public void pollAndPublish() {
        List<ClaimedOutboxRow> claimed = claimBatch();
        for (ClaimedOutboxRow row : claimed) {
            processRow(row);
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

    void processRow(ClaimedOutboxRow row) {
        OutboxStoredPayload stored;
        try {
            stored = json.readValue(row.payload(), OutboxStoredPayload.class);
        } catch (RuntimeException parseError) {
            markDead(row.id(), parseError);
            return;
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
            rabbitTemplate.send(RabbitOutboxConfig.EXCHANGE, RabbitOutboxConfig.ROUTING_KEY, amqpMessage);
            markPublished(row.id());
        } catch (RuntimeException publishError) {
            recordPublishFailure(row.id(), row.attempts() + 1, publishError);
        }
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

    private void recordPublishFailure(Long id, int nextAttemptCount, Throwable cause) {
        String errorName = safeErrorName(cause);
        if (nextAttemptCount >= maxAttempts) {
            log.warn("Outbox relay exhausted retries, marking DEAD: id={} attempts={} cause={}",
                    id, nextAttemptCount, errorName);
            transactionTemplate.executeWithoutResult(status -> jdbc.update("""
                    UPDATE outbox_events
                    SET status = 'DEAD',
                        attempts = ?,
                        last_error = ?
                    WHERE id = ?
                    """, nextAttemptCount, errorName, id));
            return;
        }
        long backoffSeconds = Math.min(30L, 1L << Math.min(nextAttemptCount, 5));
        log.warn("Outbox relay deferred: id={} attempt={} backoffSeconds={} cause={}",
                id, nextAttemptCount, backoffSeconds, errorName);
        transactionTemplate.executeWithoutResult(status -> jdbc.update("""
                UPDATE outbox_events
                SET attempts = ?,
                    next_attempt_at = now() + (? * interval '1 second'),
                    last_error = ?
                WHERE id = ?
                """, nextAttemptCount, backoffSeconds, errorName, id));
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
