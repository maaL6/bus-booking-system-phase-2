package com.example.busbooking.outbox;

import com.example.busbooking.business.port.notification.EmailVerificationSender;
import com.example.busbooking.domain.exception.EmailDeliveryException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 3, 5, 2000L, 15000L);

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
        recordPublishes(rabbit);
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 2, 5, 1500L, 15000L);

        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");
        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 0));

        ArgumentCaptor<Message> retryCaptor = ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq(RabbitOutboxConfig.EXCHANGE), eq(RabbitOutboxConfig.RETRY_ROUTING_KEY),
                retryCaptor.capture(), any(CorrelationData.class));
        assertThat(retryCaptor.getValue().getMessageProperties().getHeaders().get(VerificationEmailWorkerConsumer.RETRY_HEADER))
                .isEqualTo(1);
        assertThat(retryCaptor.getValue().getMessageProperties().getExpiration()).isEqualTo("1500");

        Message exhausted = amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 2);
        assertThatThrownBy(() -> consumer.handle(exhausted))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    @Test
    void permanentSmtpFailureSkipsTheRetriesAndIsRejectedToTheDlq() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        doThrow(EmailDeliveryException.permanent("SMTPAddressFailedException", 550))
                .when(sender).send(any(), any(), any());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        recordPublishes(rabbit);
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 60, 5, 1500L, 15000L);

        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");
        Throwable rejected = catchThrowable(() -> consumer.handle(
                amqpMessage("UserRegistered", 5L, "gone@example.com", expiresAt, "123456", 0)));

        assertThat(rejected).isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verify(rabbit, never()).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        verify(rabbit, never()).send(anyString(), anyString(), any(Message.class));
    }

    @Test
    void permanentFailureLogsTheCauseAndSmtpCodeButNeitherTheAddressNorTheOtp() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(VerificationEmailWorkerConsumer.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            EmailVerificationSender sender = mock(EmailVerificationSender.class);
            doThrow(EmailDeliveryException.permanent("SMTPAddressFailedException", 550))
                    .when(sender).send(any(), any(), any());
            VerificationEmailWorkerConsumer consumer =
                    consumer(sender, mock(RabbitTemplate.class), clock, 60, 5, 1500L, 15000L);
            assertThatThrownBy(() -> consumer.handle(amqpMessage("UserRegistered", 5L, "gone@example.com",
                    Instant.parse("2026-12-03T10:10:00Z"), "654321", 0)))
                    .isInstanceOf(AmqpRejectAndDontRequeueException.class);

            String logged = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .collect(java.util.stream.Collectors.joining("\n"));
            assertThat(logged).contains("SMTPAddressFailedException", "550")
                    .doesNotContain("gone@example.com", "654321");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void transientSmtpFailureStillSchedulesARetry() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        doThrow(EmailDeliveryException.transientFailure("ConnectException", 0))
                .when(sender).send(any(), any(), any());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        recordPublishes(rabbit);
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 60, 5, 1500L, 15000L);

        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com",
                Instant.parse("2026-12-03T10:10:00Z"), "123456", 0));

        verify(rabbit).send(eq(RabbitOutboxConfig.EXCHANGE), eq(RabbitOutboxConfig.RETRY_ROUTING_KEY),
                any(Message.class), any(CorrelationData.class));
    }

    @Test
    void skipsExpiredEventAndRoutesMalformedPayloadToDlq() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 2, 5, 2000L, 15000L);

        Instant expired = Instant.parse("2026-12-03T09:59:00Z");
        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expired, "123456", 0));
        verifyNoInteractions(sender, rabbit);

        Message invalid = MessageBuilder.withBody("{bad-json".getBytes(StandardCharsets.UTF_8)).build();
        assertThatThrownBy(() -> consumer.handle(invalid))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    @Test
    void movesToTheSlowRetryQueueAfterTheFastRetriesAndBackNearExpiry() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        doThrow(new EmailDeliveryException()).when(sender).send(any(), any(), any());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        List<Message> published = recordPublishes(rabbit);
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 60, 5, 2000L, 15000L);
        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");

        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 4));
        consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 5));
        // 10 s left: a 15 s slow delay would only bring the message back after expiry.
        Instant nearExpiry = Instant.parse("2026-12-03T10:09:50Z");
        consumer(sender, rabbit, Clock.fixed(nearExpiry, ZoneOffset.UTC), 60, 5, 2000L, 15000L)
                .handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 30));

        ArgumentCaptor<String> routingKeys = ArgumentCaptor.forClass(String.class);
        verify(rabbit, org.mockito.Mockito.times(3)).send(eq(RabbitOutboxConfig.EXCHANGE), routingKeys.capture(),
                any(Message.class), any(CorrelationData.class));
        assertThat(routingKeys.getAllValues()).containsExactly(
                RabbitOutboxConfig.RETRY_ROUTING_KEY,
                RabbitOutboxConfig.SLOW_RETRY_ROUTING_KEY,
                RabbitOutboxConfig.RETRY_ROUTING_KEY);
        assertThat(published).extracting(m -> m.getMessageProperties().getExpiration())
                .containsExactly("2000", "15000", "2000");
        assertThat(published).extracting(m -> m.getMessageProperties().getHeaders().get(VerificationEmailWorkerConsumer.RETRY_HEADER))
                .containsExactly(5, 6, 31);
    }

    @Test
    void dropsTheEventWhenTheCodeExpiredWhileSmtpWasFailing() {
        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");
        MutableClock now = new MutableClock(Instant.parse("2026-12-03T10:09:58Z"));
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        doAnswer(invocation -> {
            now.advance(5_000); // SMTP timeout runs past the expiry
            throw new EmailDeliveryException();
        }).when(sender).send(any(), any(), any());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);

        consumer(sender, rabbit, now, 60, 5, 2000L, 15000L)
                .handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 3));

        verifyNoInteractions(rabbit);
    }

    @Test
    void doesNotAcknowledgeTheDeliveryWhenTheRetryRepublishIsNotConfirmed() {
        EmailVerificationSender sender = mock(EmailVerificationSender.class);
        doThrow(new EmailDeliveryException()).when(sender).send(any(), any(), any());
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(false, "nack"));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        VerificationEmailWorkerConsumer consumer = consumer(sender, rabbit, clock, 300L);

        Instant expiresAt = Instant.parse("2026-12-03T10:10:00Z");
        long started = System.nanoTime();
        Throwable thrown = catchThrowable(() ->
                consumer.handle(amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", 0)));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        // Not acknowledged (an exception reaches the container) and requeued, not dead-lettered ...
        assertThat(thrown).isInstanceOf(AmqpException.class)
                .isNotInstanceOf(AmqpRejectAndDontRequeueException.class);
        // ... and only after a pause, so a broker that refuses the re-publish cannot cause a hot redelivery loop.
        assertThat(elapsedMs).isGreaterThanOrEqualTo(250L);
    }

    @Test
    void smtpOutageShorterThanTheCodeLifetimeNeverDeadLettersWithDefaultSettings() {
        for (long smtpFailureCostMs : new long[] {0L, 5_000L}) {
            MutableClock now = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
            Instant expiresAt = now.instant().plus(java.time.Duration.ofMinutes(10));
            EmailVerificationSender sender = mock(EmailVerificationSender.class);
            doThrow(new EmailDeliveryException()).when(sender).send(any(), any(), any());
            RabbitTemplate rabbit = mock(RabbitTemplate.class);
            List<Message> published = recordPublishes(rabbit);
            VerificationEmailWorkerConsumer consumer = consumerWithDefaults(sender, rabbit, now);

            Message delivery = amqpMessage("UserRegistered", 5L, "a@example.com", expiresAt, "123456", null);
            for (int hop = 0; hop < 1_000; hop++) {
                int before = published.size();
                Instant attemptAt = now.instant();
                now.advance(smtpFailureCostMs);
                try {
                    consumer.handle(delivery);
                } catch (AmqpRejectAndDontRequeueException deadLettered) {
                    assertThat(attemptAt)
                            .as("dead-lettered while the code was still valid (cost %d ms)", smtpFailureCostMs)
                            .isAfterOrEqualTo(expiresAt);
                    break;
                }
                if (published.size() == before) {
                    // Acknowledged without a retry: only acceptable once the code has expired.
                    assertThat(now.instant()).isAfterOrEqualTo(expiresAt);
                    break;
                }
                delivery = published.get(published.size() - 1);
                now.advance(Long.parseLong(delivery.getMessageProperties().getExpiration()));
            }
            assertThat(now.instant()).isAfterOrEqualTo(expiresAt);
        }
    }

    private static List<Message> recordPublishes(RabbitTemplate rabbit) {
        List<Message> published = new ArrayList<>();
        doAnswer(invocation -> {
            published.add(invocation.getArgument(2));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class));
        doAnswer(invocation -> {
            published.add(invocation.getArgument(2));
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        return published;
    }

    private VerificationEmailWorkerConsumer consumer(
            EmailVerificationSender sender, RabbitTemplate rabbit, Clock clock, long retryDelayMs) {
        return consumer(sender, rabbit, clock, 3, 5, retryDelayMs, 15000L);
    }

    private VerificationEmailWorkerConsumer consumer(EmailVerificationSender sender, RabbitTemplate rabbit, Clock clock,
                                                     int maxRetries, int fastRetries, long fastDelayMs, long slowDelayMs) {
        return new VerificationEmailWorkerConsumer(sealer, sender,
                new ConfirmedRabbitPublisher(rabbit, Duration.ofMillis(200)), json, clock,
                maxRetries, fastRetries, fastDelayMs, slowDelayMs);
    }

    private VerificationEmailWorkerConsumer consumerWithDefaults(
            EmailVerificationSender sender, RabbitTemplate rabbit, Clock clock) {
        return consumer(sender, rabbit, clock,
                Integer.parseInt(defaultOf("app.worker.max-delivery-retries")),
                Integer.parseInt(defaultOf("app.worker.fast-retries")),
                Long.parseLong(defaultOf("app.worker.retry-delay-ms")),
                Long.parseLong(defaultOf("app.worker.slow-retry-delay-ms")));
    }

    /** The value application.properties gives a property when no environment variable is set. */
    private static String defaultOf(String key) {
        try {
            Properties file = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
            MutablePropertySources sources = new MutablePropertySources();
            sources.addFirst(new PropertiesPropertySource("application.properties", file));
            PropertySourcesPropertyResolver resolver = new PropertySourcesPropertyResolver(sources);
            resolver.setIgnoreUnresolvableNestedPlaceholders(true);
            return Objects.requireNonNull(resolver.getProperty(key), key);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(long millis) {
            now = now.plusMillis(millis);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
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
