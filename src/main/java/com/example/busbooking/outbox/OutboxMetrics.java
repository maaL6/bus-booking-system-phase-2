package com.example.busbooking.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Backlog gauges for the transactional outbox, exported where the relay runs (the worker):
 * <ul>
 *   <li>{@code busbooking_outbox_pending}: rows still waiting to be published;</li>
 *   <li>{@code busbooking_outbox_oldest_pending_age_seconds}: how long the oldest of them has waited,
 *       the signal behind the "verification email delayed" alert;</li>
 *   <li>{@code busbooking_outbox_dead}: rows the relay gave up on (need a human).</li>
 * </ul>
 * One query serves all three and its result is reused for {@code cache-ttl}, so a scrape every few
 * seconds costs at most one small indexed query per interval. A failed query keeps the last values
 * (and logs once per interval) instead of failing the scrape.
 */
@Component
@ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
public class OutboxMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);
    private static final String SNAPSHOT_SQL = """
            SELECT (SELECT count(*) FROM outbox_events WHERE status = 'PENDING') AS pending,
                   (SELECT COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0)
                      FROM outbox_events WHERE status = 'PENDING') AS oldest_age,
                   (SELECT count(*) FROM outbox_events WHERE status = 'DEAD') AS dead
            """;

    private final JdbcTemplate jdbc;
    private final long cacheTtlNanos;
    private final LongSupplier nanoTime;

    private long loadedAtNanos;
    private boolean loaded;
    private Snapshot snapshot = new Snapshot(0, 0, 0);

    @Autowired
    public OutboxMetrics(JdbcTemplate jdbc) {
        this(jdbc, Duration.ofSeconds(5), System::nanoTime);
    }

    OutboxMetrics(JdbcTemplate jdbc, Duration cacheTtl, LongSupplier nanoTime) {
        this.jdbc = jdbc;
        this.cacheTtlNanos = cacheTtl.toNanos();
        this.nanoTime = nanoTime;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("busbooking.outbox.pending", this, m -> m.current().pending())
                .description("Outbox rows waiting to be published")
                .register(registry);
        Gauge.builder("busbooking.outbox.oldest.pending.age", this, m -> m.current().oldestAgeSeconds())
                .description("Age of the oldest pending outbox row")
                .baseUnit("seconds")
                .register(registry);
        Gauge.builder("busbooking.outbox.dead", this, m -> m.current().dead())
                .description("Outbox rows the relay gave up on")
                .register(registry);
    }

    synchronized Snapshot current() {
        long now = nanoTime.getAsLong();
        if (loaded && now - loadedAtNanos < cacheTtlNanos) {
            return snapshot;
        }
        loadedAtNanos = now;
        loaded = true;
        try {
            snapshot = jdbc.queryForObject(SNAPSHOT_SQL, (rs, row) -> new Snapshot(
                    rs.getLong("pending"), rs.getDouble("oldest_age"), rs.getLong("dead")));
        } catch (RuntimeException e) {
            log.warn("Outbox metrics query failed, keeping last values: {}", e.getClass().getSimpleName());
        }
        return snapshot;
    }

    record Snapshot(long pending, double oldestAgeSeconds, long dead) {
    }
}
