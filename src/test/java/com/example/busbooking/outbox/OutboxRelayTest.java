package com.example.busbooking.outbox;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxRelayTest {

    private final ObjectMapper json = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void publishesClaimedOutboxEventAndRedactsStoredPayload() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        RabbitTemplate rabbit = mock(RabbitTemplate.class);

        OutboxStoredPayload stored = new OutboxStoredPayload(
                9L, "u@example.com", Instant.parse("2026-12-03T10:10:00Z"), "sealed-ciphertext");
        OutboxRelay.ClaimedOutboxRow claimed = new OutboxRelay.ClaimedOutboxRow(
                77L, "UserRegistered", json.writeValueAsString(stored), 0);

        when(jdbc.query(anyString(), any(RowMapper.class), anyInt(), anyInt())).thenReturn(List.of(claimed));

        OutboxRelay relay = new OutboxRelay(jdbc, txManager, rabbit, json, 20, 30, 5);
        relay.pollAndPublish();

        ArgumentCaptor<Message> msgCaptor = ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq(RabbitOutboxConfig.EXCHANGE), eq(RabbitOutboxConfig.ROUTING_KEY), msgCaptor.capture());
        String sentJson = new String(msgCaptor.getValue().getBody(), StandardCharsets.UTF_8);
        assertThat(sentJson).contains("\"outboxId\":77").contains("sealed-ciphertext");
        verify(jdbc).update(contains("status = 'PUBLISHED'"), eq(77L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void backsOffWhenBrokerUnavailableAndMarksDeadAfterMaxAttempts() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        RabbitTemplate rabbit = mock(RabbitTemplate.class);

        OutboxStoredPayload stored = new OutboxStoredPayload(
                9L, "u@example.com", Instant.parse("2026-12-03T10:10:00Z"), "sealed");
        String payloadJson = json.writeValueAsString(stored);

        when(jdbc.query(anyString(), any(RowMapper.class), anyInt(), anyInt()))
                .thenReturn(List.of(new OutboxRelay.ClaimedOutboxRow(10L, "UserRegistered", payloadJson, 0)))
                .thenReturn(List.of(new OutboxRelay.ClaimedOutboxRow(11L, "UserRegistered", payloadJson, 2)));
        doThrow(new AmqpConnectException(new RuntimeException("broker down")))
                .when(rabbit).send(anyString(), anyString(), any(Message.class));

        OutboxRelay relay = new OutboxRelay(jdbc, txManager, rabbit, json, 20, 30, 3);
        relay.pollAndPublish();
        verify(jdbc).update(contains("next_attempt_at = now()"), eq(1), anyLong(), eq("AmqpConnectException"), eq(10L));

        relay.pollAndPublish();
        verify(jdbc).update(contains("status = 'DEAD'"), eq(3), eq("AmqpConnectException"), eq(11L));
    }
}
