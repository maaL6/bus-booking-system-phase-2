package com.example.busbooking.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxMetricsTest {

    @Test
    @SuppressWarnings("unchecked")
    void cachesSnapshotWithinTtlAndKeepsLastKnownValuesOnDbFailure() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        when(jdbc.queryForObject(anyString(), any(RowMapper.class)))
                .thenReturn(new OutboxMetrics.Snapshot(4, 12.5, 1))
                .thenThrow(new RuntimeException("db down"))
                .thenReturn(new OutboxMetrics.Snapshot(0, 0.0, 2));

        OutboxMetrics metrics = new OutboxMetrics(jdbc, Duration.ofSeconds(5), nowNanos::get);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        metrics.bindTo(registry);

        assertThat(registry.get("busbooking.outbox.pending").gauge().value()).isEqualTo(4.0);
        assertThat(registry.get("busbooking.outbox.oldest.pending.age").gauge().value()).isEqualTo(12.5);
        assertThat(registry.get("busbooking.outbox.dead").gauge().value()).isEqualTo(1.0);
        verify(jdbc, times(1)).queryForObject(anyString(), any(RowMapper.class));

        // After TTL expires, a DB failure preserves the previous snapshot rather than breaking the scrape.
        nowNanos.addAndGet(Duration.ofSeconds(6).toNanos());
        assertThat(registry.get("busbooking.outbox.pending").gauge().value()).isEqualTo(4.0);
        assertThat(registry.get("busbooking.outbox.dead").gauge().value()).isEqualTo(1.0);
        verify(jdbc, times(2)).queryForObject(anyString(), any(RowMapper.class));

        // Recovery after next TTL updates all gauges.
        nowNanos.addAndGet(Duration.ofSeconds(6).toNanos());
        assertThat(registry.get("busbooking.outbox.pending").gauge().value()).isEqualTo(0.0);
        assertThat(registry.get("busbooking.outbox.dead").gauge().value()).isEqualTo(2.0);
        verify(jdbc, times(3)).queryForObject(anyString(), any(RowMapper.class));
    }

    @Test
    void springCanInstantiateOutboxMetricsBeanWithMultipleConstructors() {
        new ApplicationContextRunner()
                .withUserConfiguration(OutboxMetrics.class)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withPropertyValues("app.outbox.relay.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(OutboxMetrics.class));
    }
}
