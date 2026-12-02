package com.example.busbooking.cache;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class AppCacheCircuitBreakerTest {

    @Test
    void tripsOpenAfterThresholdLimitsHalfOpenToOneProbeAndRecovers() {
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        List<String> warns = new ArrayList<>();
        List<String> infos = new ArrayList<>();

        AppCacheCircuitBreaker breaker = new AppCacheCircuitBreaker(
                2,
                Duration.ofSeconds(10),
                Duration.ofSeconds(10),
                nowNanos::get,
                warns::add,
                infos::add);

        assertThat(breaker.allowCall()).isTrue();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.CLOSED);

        breaker.recordFailure("trips.search", new RuntimeException("conn refused"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.CLOSED);
        assertThat(breaker.allowCall()).isTrue();

        breaker.recordFailure("trips.search", new RuntimeException("conn refused"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        assertThat(breaker.allowCall()).isFalse();
        assertThat(warns).hasSize(2);
        assertThat(warns.get(0)).contains("state=CLOSED");
        assertThat(warns.get(1)).contains("state=OPEN").contains("tripped=true").contains("cause=RuntimeException");

        // Before 10s elapses, calls remain fast-skipped.
        nowNanos.addAndGet(Duration.ofSeconds(9).toNanos());
        assertThat(breaker.allowCall()).isFalse();

        // After 10s elapses, exactly one caller gets the HALF_OPEN probe; concurrent callers skip.
        nowNanos.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(breaker.allowCall()).isTrue();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.allowCall()).isFalse();

        // Probe failure re-opens the circuit.
        breaker.recordFailure("trips.search", new RuntimeException("still down"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        assertThat(breaker.allowCall()).isFalse();

        // After another 10s, probe succeeds and recovers to CLOSED.
        nowNanos.addAndGet(Duration.ofSeconds(10).toNanos());
        assertThat(breaker.allowCall()).isTrue();
        breaker.recordSuccess();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.CLOSED);
        assertThat(breaker.allowCall()).isTrue();
        assertThat(infos).hasSize(1);
        assertThat(infos.getFirst()).contains("App cache Redis recovered");
    }
}
