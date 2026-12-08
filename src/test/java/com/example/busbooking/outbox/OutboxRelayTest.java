package com.example.busbooking.outbox;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Relay logic with a mocked JdbcTemplate and broker; the SQL itself runs in OutboxRelayPostgresIntegrationTest. */
class OutboxRelayTest {

    private static final Duration CONFIRM_TIMEOUT = Duration.ofMillis(200);

    private final ObjectMapper json = JsonMapper.builder().build();

    @Test
    void publishesClaimedOutboxEventAndRedactsStoredPayloadAfterTheBrokerConfirms() {
        Fixture f = new Fixture();
        f.claims(row(77L));
        doAnswer(confirm(true, null)).when(f.rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        f.relay().pollAndPublish();

        ArgumentCaptor<Message> msgCaptor = ArgumentCaptor.forClass(Message.class);
        verify(f.rabbit).send(eq(RabbitOutboxConfig.EXCHANGE), eq(RabbitOutboxConfig.ROUTING_KEY),
                msgCaptor.capture(), any(CorrelationData.class));
        String sentJson = new String(msgCaptor.getValue().getBody(), StandardCharsets.UTF_8);
        assertThat(sentJson).contains("\"outboxId\":77").contains("sealed-77");
        verify(f.jdbc).update(contains("status = 'PUBLISHED'"), eq(77L));
    }

    @Test
    void recordsTheFailureWithAnSqlIncrementWhenTheBrokerIsUnreachable() {
        Fixture f = new Fixture();
        f.claims(row(10L));
        doThrow(new AmqpConnectException(new RuntimeException("broker down")))
                .when(f.rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        f.relay().pollAndPublish();

        verify(f.jdbc).query(contains("attempts = attempts + 1"), any(RowMapper.class),
                eq(5), eq("AmqpConnectException"), eq(10L));
        verify(f.jdbc, never()).update(contains("'PUBLISHED'"), anyLong());
    }

    @Test
    void keepsRowPendingWhenBrokerNacksThePublish() {
        Fixture f = new Fixture();
        f.claims(row(80L));
        doAnswer(confirm(false, null)).when(f.rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        f.relay().pollAndPublish();

        verify(f.jdbc, never()).update(contains("'PUBLISHED'"), anyLong());
        verify(f.jdbc).query(contains("attempts = attempts + 1"), any(RowMapper.class),
                eq(5), eq("PublishNotConfirmedException"), eq(80L));
    }

    @Test
    void keepsRowPendingWhenMessageIsReturnedAsUnroutable() {
        Fixture f = new Fixture();
        f.claims(row(81L));
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            Message sent = invocation.getArgument(2);
            // Spring AMQP sets the returned message before completing the (positive) confirm.
            correlation.setReturned(new ReturnedMessage(sent, 312, "NO_ROUTE",
                    RabbitOutboxConfig.EXCHANGE, RabbitOutboxConfig.ROUTING_KEY));
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(f.rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        f.relay().pollAndPublish();

        verify(f.jdbc, never()).update(contains("'PUBLISHED'"), anyLong());
        verify(f.jdbc).query(contains("attempts = attempts + 1"), any(RowMapper.class),
                eq(5), eq("PublishNotConfirmedException"), eq(81L));
    }

    @Test
    void keepsRowPendingWhenNoConfirmArrivesWithinTheTimeout() {
        Fixture f = new Fixture();
        f.claims(row(82L));
        // send() returns but the broker never confirms (crash before persisting, blocked connection...).

        long started = System.nanoTime();
        f.relay().pollAndPublish();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        verify(f.jdbc, never()).update(contains("'PUBLISHED'"), anyLong());
        verify(f.jdbc).query(contains("attempts = attempts + 1"), any(RowMapper.class),
                eq(5), eq("PublishNotConfirmedException"), eq(82L));
        assertThat(elapsedMs).isBetween(CONFIRM_TIMEOUT.toMillis() - 20, 5_000L);
    }

    @Test
    void stopsTheBatchAtTheFirstPublishFailureAndReleasesTheRest() {
        Fixture f = new Fixture();
        f.claims(row(90L), row(91L), row(92L));
        doAnswer(confirm(false, "nack")).when(f.rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        f.relay().pollAndPublish();

        verify(f.rabbit, times(1)).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        verify(f.jdbc, never()).update(contains("'PUBLISHED'"), anyLong());
        verify(f.jdbc).update(contains("SET next_attempt_at = now() WHERE status = 'PENDING' AND id IN (?,?)"),
                eq(91L), eq(92L));
    }

    @Test
    void refusesAConfirmTimeoutThatDoesNotFitInTheClaimLease() {
        Fixture f = new Fixture();
        ConfirmedRabbitPublisher slow = new ConfirmedRabbitPublisher(f.rabbit, Duration.ofSeconds(15));
        assertThatThrownBy(() -> new OutboxRelay(f.jdbc, f.txManager, slow, json, 20, 30, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lease-seconds");
    }

    private static org.mockito.stubbing.Answer<Void> confirm(boolean ack, String reason) {
        return invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(ack, reason));
            return null;
        };
    }

    private OutboxRelay.ClaimedOutboxRow row(long id) {
        OutboxStoredPayload stored = new OutboxStoredPayload(
                9L, "u@example.com", Instant.parse("2026-12-03T10:10:00Z"), "sealed-" + id);
        return new OutboxRelay.ClaimedOutboxRow(id, "UserRegistered", json.writeValueAsString(stored), 0);
    }

    private final class Fixture {
        final JdbcTemplate jdbc = mock(JdbcTemplate.class);
        final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        final RabbitTemplate rabbit = mock(RabbitTemplate.class);

        Fixture() {
            when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        }

        @SuppressWarnings("unchecked")
        void claims(OutboxRelay.ClaimedOutboxRow... rows) {
            when(jdbc.query(anyString(), any(RowMapper.class), anyInt(), anyInt())).thenReturn(List.of(rows));
        }

        OutboxRelay relay() {
            return new OutboxRelay(jdbc, txManager, new ConfirmedRabbitPublisher(rabbit, CONFIRM_TIMEOUT),
                    json, 20, 30, 5);
        }
    }
}
