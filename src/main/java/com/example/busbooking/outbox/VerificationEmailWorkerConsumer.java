package com.example.busbooking.outbox;

import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.domain.exception.EmailDeliveryException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * Consumes sealed verification events from RabbitMQ, unseals OTPs using {@link OutboxOtpSealer},
 * sends emails via SMTP, routes transient SMTP failures through non-blocking TTL retry queues, and
 * sends corrupt messages, or messages that hit the retry cap, to the dead-letter queue
 * ({@value RabbitOutboxConfig#DLQ_QUEUE}).
 *
 * <p>SMTP failures are retried until the code expires: the first {@code app.worker.fast-retries}
 * retries wait {@code app.worker.retry-delay-ms} in the fast retry queue, later ones wait
 * {@code app.worker.slow-retry-delay-ms} in the slow retry queue (or the fast one when less than a slow
 * delay is left before expiry). An expired event is dropped with a log line, since its code is useless.
 * {@code app.worker.max-delivery-retries} is only a safety cap; its default covers the 10-minute code
 * lifetime with room to spare.
 *
 * <p>The original delivery is acknowledged only after the broker confirmed the retry copy. If the
 * re-publish fails, the listener waits one fast retry delay and throws, so the container requeues the
 * delivery (default {@code requeue-rejected}) at most once per delay instead of in a hot loop.
 */
@Component
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true")
public class VerificationEmailWorkerConsumer {

    static final String RETRY_HEADER = "x-verification-retry";
    private static final Logger log = LoggerFactory.getLogger(VerificationEmailWorkerConsumer.class);

    private final OutboxOtpSealer sealer;
    private final EmailVerificationSender sender;
    private final ConfirmedRabbitPublisher publisher;
    private final ObjectMapper json;
    private final Clock clock;
    private final int maxDeliveryRetries;
    private final int fastRetries;
    private final long retryDelayMs;
    private final long slowRetryDelayMs;

    @Autowired
    public VerificationEmailWorkerConsumer(
            OutboxOtpSealer sealer,
            EmailVerificationSender sender,
            ConfirmedRabbitPublisher publisher,
            ObjectMapper json,
            Clock clock,
            @Value("${app.worker.max-delivery-retries:60}") int maxDeliveryRetries,
            @Value("${app.worker.fast-retries:5}") int fastRetries,
            @Value("${app.worker.retry-delay-ms:2000}") long retryDelayMs,
            @Value("${app.worker.slow-retry-delay-ms:15000}") long slowRetryDelayMs) {
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.json = Objects.requireNonNull(json, "json");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxDeliveryRetries = Math.max(0, maxDeliveryRetries);
        this.fastRetries = Math.max(0, fastRetries);
        this.retryDelayMs = Math.max(100L, retryDelayMs);
        this.slowRetryDelayMs = Math.max(this.retryDelayMs, slowRetryDelayMs);
    }

    @RabbitListener(queues = RabbitOutboxConfig.QUEUE)
    public void handle(Message message) {
        VerificationEmailMessage event;
        String code;
        try {
            event = json.readValue(message.getBody(), VerificationEmailMessage.class);
            if (event == null || event.expiresAt() == null || event.email() == null) {
                throw new IllegalArgumentException("Incomplete verification message");
            }
            if (clock.instant().isAfter(event.expiresAt())) {
                log.info("Skipping expired verification email event: outboxId={}", event.outboxId());
                return;
            }
            code = sealer.unseal(event.eventType(), event.userId(), event.email(), event.expiresAt(), event.sealedCode());
        } catch (RuntimeException fatal) {
            log.warn("Rejecting malformed verification message to DLQ: cause={}", fatal.getClass().getSimpleName());
            throw new AmqpRejectAndDontRequeueException("Malformed verification message", fatal);
        }

        int retryCount = retryCount(message.getMessageProperties());
        try {
            sender.send(event.email(), code, event.expiresAt());
        } catch (EmailDeliveryException transientFailure) {
            scheduleRetry(message, event, retryCount, transientFailure);
        }
    }

    private void scheduleRetry(Message message, VerificationEmailMessage event, int retryCount,
                               EmailDeliveryException transientFailure) {
        long remainingMs = Duration.between(clock.instant(), event.expiresAt()).toMillis();
        if (remainingMs <= 0) {
            log.info("Dropping verification email event, code expired during SMTP outage: outboxId={} retries={}",
                    event.outboxId(), retryCount);
            return;
        }
        if (retryCount >= maxDeliveryRetries) {
            log.warn("Verification email delivery exhausted retries, routing to DLQ: outboxId={} retries={}",
                    event.outboxId(), retryCount);
            throw new AmqpRejectAndDontRequeueException("SMTP delivery retries exhausted", transientFailure);
        }
        int nextRetry = retryCount + 1;
        boolean slow = retryCount >= fastRetries && remainingMs > slowRetryDelayMs;
        long delayMs = slow ? slowRetryDelayMs : retryDelayMs;
        String routingKey = slow ? RabbitOutboxConfig.SLOW_RETRY_ROUTING_KEY : RabbitOutboxConfig.RETRY_ROUTING_KEY;
        log.warn("SMTP unavailable for verification email, scheduling retry: outboxId={} retry={}/{} tier={} delayMs={}",
                event.outboxId(), nextRetry, maxDeliveryRetries, slow ? "slow" : "fast", delayMs);
        Message retryMessage = MessageBuilder.withBody(message.getBody())
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setExpiration(Long.toString(delayMs))
                .setHeader(RETRY_HEADER, nextRetry)
                .build();
        try {
            publisher.publish(RabbitOutboxConfig.EXCHANGE, routingKey, retryMessage);
        } catch (RuntimeException publishFailure) {
            log.warn("Retry copy not confirmed by the broker, requeueing the delivery after {} ms: outboxId={} cause={}",
                    retryDelayMs, event.outboxId(), publishFailure.getClass().getSimpleName());
            pauseBeforeRequeue();
            // Not an AmqpRejectAndDontRequeueException: the container requeues the original delivery.
            throw new RetryNotScheduledException(publishFailure);
        }
    }

    private void pauseBeforeRequeue() {
        try {
            Thread.sleep(retryDelayMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static int retryCount(MessageProperties props) {
        Object header = props == null ? null : props.getHeaders().get(RETRY_HEADER);
        if (header instanceof Number n) {
            return n.intValue();
        }
        if (header instanceof String s) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** The retry copy was not confirmed, so the original delivery must not be acknowledged. */
    static final class RetryNotScheduledException extends AmqpException {
        RetryNotScheduledException(Throwable cause) {
            super("Verification email retry was not confirmed by the broker", cause);
        }
    }
}
