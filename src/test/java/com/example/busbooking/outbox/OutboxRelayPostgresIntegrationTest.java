package com.example.busbooking.outbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Runs the relay's SQL against the PostgreSQL test database with a mocked broker. Rows are tagged
 * with their own aggregate_type and dated in the past so the claim query picks only this test's rows.
 */
@SpringBootTest
@ActiveProfiles("test")
class OutboxRelayPostgresIntegrationTest {

    private static final String AGGREGATE = "RELAY_TEST";

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);

    @BeforeEach
    @AfterEach
    void removeTestRows() {
        jdbc.update("DELETE FROM outbox_events WHERE aggregate_type = ?", AGGREGATE);
    }

    @Test
    void confirmedPublishMarksPublishedAndErasesPayload() {
        long id = insertRow(0);
        brokerConfirms(true);

        relay(3).processRow(claimed(id, 0));

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("PUBLISHED");
        assertThat(row.get("payload")).isEqualTo("{}");
    }

    @Test
    void nackKeepsPayloadAndIncrementsAttemptsInTheDatabase() {
        long id = insertRow(0);
        // Another relay recorded failures after this one claimed the row (lease expired meanwhile).
        jdbc.update("UPDATE outbox_events SET attempts = 5 WHERE id = ?", id);
        brokerConfirms(false);

        relay(20).processRow(claimed(id, 0));

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat((String) row.get("payload")).contains("sealedCode");
        assertThat(row.get("attempts")).isEqualTo(6);
    }

    @Test
    void lastAllowedFailureMarksDeadButKeepsThePayload() {
        long id = insertRow(0);
        jdbc.update("UPDATE outbox_events SET attempts = 2 WHERE id = ?", id);
        brokerConfirms(false);

        relay(3).processRow(claimed(id, 2));

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("DEAD");
        assertThat(row.get("attempts")).isEqualTo(3);
        assertThat((String) row.get("payload")).contains("sealedCode");
    }

    @Test
    void failureSchedulesTheNextAttemptWithExponentialBackoff() {
        long id = insertRow(0);
        jdbc.update("UPDATE outbox_events SET attempts = 2 WHERE id = ?", id);
        brokerConfirms(false);

        relay(20).processRow(claimed(id, 2));

        // Third failure: 2^3 = 8 s.
        Double delaySeconds = jdbc.queryForObject(
                "SELECT EXTRACT(EPOCH FROM (next_attempt_at - now())) FROM outbox_events WHERE id = ?",
                Double.class, id);
        assertThat(delaySeconds).isBetween(6.0, 8.5);
    }

    @Test
    void stopsAtTheFirstFailureAndReleasesTheRestOfTheBatch() {
        long first = insertRow(0);
        long second = insertRow(0);
        long third = insertRow(0);
        brokerConfirms(false);

        relay(20).pollAndPublish();

        assertThat(row(first).get("attempts")).isEqualTo(1);
        for (long untouched : List.of(second, third)) {
            Map<String, Object> row = row(untouched);
            assertThat(row.get("status")).isEqualTo("PENDING");
            assertThat(row.get("attempts")).isEqualTo(0);
            assertThat(jdbc.queryForObject(
                    "SELECT next_attempt_at <= now() FROM outbox_events WHERE id = ?", Boolean.class, untouched))
                    .as("unattempted rows go back to the queue instead of waiting for the lease")
                    .isTrue();
        }
    }

    private void brokerConfirms(boolean ack) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "nack"));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    private OutboxRelay relay(int maxAttempts) {
        // Batch size 3 = this test's rows, which are dated in the past so they sort first.
        return new OutboxRelay(jdbc, transactionManager, new ConfirmedRabbitPublisher(rabbit, Duration.ofMillis(500)),
                json, 3, 30, maxAttempts);
    }

    private long insertRow(int attempts) {
        String payload = json.writeValueAsString(new OutboxStoredPayload(
                1L, "relay.test@example.com", Instant.parse("2030-01-01T00:00:00Z"), "c2VhbGVk"));
        return jdbc.queryForObject("""
                INSERT INTO outbox_events (event_type, aggregate_type, aggregate_id, payload, attempts, next_attempt_at)
                VALUES ('UserRegistered', ?, 1, ?, ?, TIMESTAMPTZ '2000-01-01 00:00:00+00')
                RETURNING id
                """, Long.class, AGGREGATE, payload, attempts);
    }

    private OutboxRelay.ClaimedOutboxRow claimed(long id, int attempts) {
        String payload = jdbc.queryForObject("SELECT payload FROM outbox_events WHERE id = ?", String.class, id);
        return new OutboxRelay.ClaimedOutboxRow(id, "UserRegistered", payload, attempts);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT status, payload, attempts FROM outbox_events WHERE id = ?", id);
    }
}
