package com.example.busbooking.outbox;

import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.domain.exception.EmailDeliveryException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Objects;

/**
 * Consumes sealed verification events from RabbitMQ, unseals OTPs using {@link OutboxOtpSealer},
 * sends emails via SMTP, routes transient SMTP failures through a non-blocking TTL retry queue, and
 * sends exhausted or corrupt messages to the dead-letter queue ({@value RabbitOutboxConfig#DLQ_QUEUE}).
 */
@Component
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true")
public class VerificationEmailWorkerConsumer {

    static final String RETRY_HEADER = "x-verification-retry";
    private static final Logger log = LoggerFactory.getLogger(VerificationEmailWorkerConsumer.class);

    private final OutboxOtpSealer sealer;
    private final EmailVerificationSender sender;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper json;
    private final Clock clock;
    private final int maxDeliveryRetries;
    private final long retryDelayMs;

    @Autowired
    public VerificationEmailWorkerConsumer(
            OutboxOtpSealer sealer,
            EmailVerificationSender sender,
            RabbitTemplate rabbitTemplate,
            ObjectMapper json,
            Clock clock,
            @Value("${app.worker.max-delivery-retries:15}") int maxDeliveryRetries,
            @Value("${app.worker.retry-delay-ms:2000}") long retryDelayMs) {
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.rabbitTemplate = Objects.requireNonNull(rabbitTemplate, "rabbitTemplate");
        this.json = Objects.requireNonNull(json, "json");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxDeliveryRetries = Math.max(0, maxDeliveryRetries);
        this.retryDelayMs = Math.max(100L, retryDelayMs);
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
            if (retryCount >= maxDeliveryRetries) {
                log.warn("Verification email delivery exhausted retries, routing to DLQ: outboxId={} retries={}",
                        event.outboxId(), retryCount);
                throw new AmqpRejectAndDontRequeueException("SMTP delivery retries exhausted", transientFailure);
            }
            int nextRetry = retryCount + 1;
            log.warn("SMTP unavailable for verification email, scheduling retry: outboxId={} retry={}/{} delayMs={}",
                    event.outboxId(), nextRetry, maxDeliveryRetries, retryDelayMs);
            Message retryMessage = MessageBuilder.withBody(message.getBody())
                    .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                    .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                    .setExpiration(Long.toString(retryDelayMs))
                    .setHeader(RETRY_HEADER, nextRetry)
                    .build();
            rabbitTemplate.send(RabbitOutboxConfig.EXCHANGE, RabbitOutboxConfig.RETRY_ROUTING_KEY, retryMessage);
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
}
