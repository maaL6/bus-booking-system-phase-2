package com.example.busbooking.outbox;

import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.domain.exception.EmailDeliveryException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class VerificationEmailWorkerConsumerTest {

    private static final String SECRET = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private final ObjectMapper json = JsonMapper.builder().build();
    private final OutboxOtpSealer sealer = new OutboxOtpSealer(SECRET);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void unsealsOtpAndDeliversViaSmtp() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        VerificationEmailWorkerConsumer consumer = new VerificationEmailWorkerConsumer(
                sealer, sender, rabbit, json, clock, 3, 2000L);

        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");
        Message message = amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", null);

        consumer.handle(message);

        verify(sender).send("a@example.com", "123456", expiresAt);
        verifyNoInteractions(rabbit);
    }

    @Test
    void retriesViaDelayQueueThenRejectsToDlqWhenExhausted() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        doThrow(new EmailDeliveryException()).when(sender).send(any(), any(), any());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        VerificationEmailWorkerConsumer consumer = new VerificationEmailWorkerConsumer(
                sealer, sender, rabbit, json, clock, 2, 1500L);

        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");
        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 0));

        ArgumentCaptor<Message> retryCaptor = ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq(RabbitOutboxConfig.EXCHANGE), eq(RabbitOutboxConfig.RETRY_ROUTING_KEY), retryCaptor.capture());
        assertThat(retryCaptor.getValue().getMessageProperties().getHeaders().get(VerificationEmailWorkerConsumer.RETRY_HEADER))
                .isEqualTo(1);
        assertThat(retryCaptor.getValue().getMessageProperties().getExpiration()).isEqualTo("1500");

        Message exhausted = amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 2);
        assertThatThrownBy(() -> consumer.handle(exhausted))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    @Test
    void skipsExpiredEventAndRoutesMalformedPayloadToDlq() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        VerificationEmailWorkerConsumer consumer = new VerificationEmailWorkerConsumer(
                sealer, sender, rabbit, json, clock, 2, 2000L);

        Instant expired = Instant.parse("2026-12-03T09:59:00Z");
        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expired, "123456", 0));
        verifyNoInteractions(sender, rabbit);

        Message invalid = MessageBuilder.withBody("{bad-json".getBytes(StandardCharsets.UTF_8)).build();
        assertThatThrownBy(() -> consumer.handle(invalid))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    private Message amqpMessage(
            String eventType, Long userId, String email, Instant expiresAt, String code, Integer retryHeader) {
        String sealed = sealer.seal(eventType, userId, email, expiresAt, code);
        byte[] body = json.writeValueAsString(
                new VerificationEmailMessage(1L, eventType, userId, email, expiresAt, sealed))
                .getBytes(StandardCharsets.UTF_8);
        var builder = MessageBuilder.withBody(body)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON);
        if (retryHeader != null) {
            builder.setHeader(VerificationEmailWorkerConsumer.RETRY_HEADER, retryHeader);
        }
        return builder.build();
    }
}
