package com.example.busbooking.cache;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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

    @Test
    void bypassCallsNeverChangeOpenOrHalfOpenStateButFailuresAreStillLogged() {
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        List<String> warns = new ArrayList<>();
        List<String> infos = new ArrayList<>();
        AppCacheCircuitBreaker breaker = new AppCacheCircuitBreaker(
                2, Duration.ofSeconds(10), Duration.ofSeconds(10), nowNanos::get, warns::add, infos::add);
        breaker.recordFailure("trips.search", new RuntimeException("down"));
        breaker.recordFailure("trips.search", new RuntimeException("down"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);

        // OPEN: a bypass success does not close it; a bypass failure does not extend the open window.
        breaker.recordBypassSuccess();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        nowNanos.addAndGet(Duration.ofSeconds(9).toNanos());
        breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        nowNanos.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
        // The window ended 10s after the trip, not 10s after the bypass failure.
        assertThat(breaker.allowCall()).isTrue();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.HALF_OPEN);

        // HALF_OPEN: bypass outcomes neither complete nor release the in-flight probe.
        breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.allowCall()).isFalse();
        breaker.recordBypassSuccess();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.allowCall()).isFalse();
        assertThat(infos).isEmpty();

        // The real probe still decides the outcome.
        breaker.recordSuccess();
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.CLOSED);
    }

    @Test
    void bypassFailuresAreLoggedAtMostOncePerLogInterval() {
        AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
        List<String> warns = new ArrayList<>();
        AppCacheCircuitBreaker breaker = new AppCacheCircuitBreaker(
                2, Duration.ofSeconds(10), Duration.ofSeconds(10), nowNanos::get, warns::add, msg -> { });
        breaker.recordFailure("trips.search", new RuntimeException("down"));
        breaker.recordFailure("trips.search", new RuntimeException("down"));
        warns.clear();

        for (int i = 0; i < 50; i++) {
            breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        }
        assertThat(warns).isEmpty(); // already warned within the interval

        nowNanos.addAndGet(Duration.ofSeconds(11).toNanos());
        breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        assertThat(warns).hasSize(1);
        assertThat(warns.getFirst()).contains("op=trip.invalidate").contains("state=OPEN").contains("suppressed=50");
    }

    @Test
    void bypassOutcomesCountLikeNormalCallsWhileClosed() {
        AppCacheCircuitBreaker breaker = new AppCacheCircuitBreaker(
                2, Duration.ofSeconds(10), Duration.ofSeconds(10), () -> 0L, msg -> { }, msg -> { });

        breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        breaker.recordBypassSuccess(); // Redis answered: resets the consecutive-failure count
        breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.CLOSED);

        breaker.recordBypassFailure("trip.invalidate", new RuntimeException("down"));
        assertThat(breaker.state()).isEqualTo(AppCacheCircuitBreaker.State.OPEN);
    }

    /**
     * A bypass success racing with the failure that trips the breaker must be ordered entirely before
     * or entirely after it. Before: the failure count is reset, then the trip failure counts as the
     * first one (CLOSED, one more failure opens it). After: the breaker is OPEN and stays OPEN. It must
     * never observe CLOSED, let the trip happen, and then reset the freshly opened breaker to CLOSED
     * with a zero failure count.
     *
     * <p>The interleaving cannot be forced from outside the class, so the race is run many times on two
     * threads released together; a broken check-then-act showed up within the first thousand rounds
     * in every run.
     */
    @Test
    void bypassSuccessNeverReclosesABreakerThatTrippedConcurrently() throws Exception {
        int rounds = 20_000;
        CyclicBarrier start = new CyclicBarrier(2);
        CyclicBarrier done = new CyclicBarrier(2);
        AtomicReference<AppCacheCircuitBreaker> current = new AtomicReference<>();
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<?> tripper = other.submit(() -> {
                for (int i = 0; i < rounds; i++) {
                    start.await();
                    current.get().recordFailure("trips.search", new RuntimeException("down"));
                    done.await();
                }
                return null;
            });
            for (int i = 0; i < rounds; i++) {
                AppCacheCircuitBreaker breaker = new AppCacheCircuitBreaker(
                        2, Duration.ofSeconds(10), Duration.ofSeconds(10), () -> 0L, msg -> { }, msg -> { });
                breaker.recordFailure("trips.search", new RuntimeException("down"));
                current.set(breaker);
                start.await(5, TimeUnit.SECONDS);
                breaker.recordBypassSuccess();
                done.await(5, TimeUnit.SECONDS);

                if (breaker.state() == AppCacheCircuitBreaker.State.CLOSED) {
                    // The success was ordered first, so exactly one failure is pending: one more trips it.
                    breaker.recordFailure("trips.search", new RuntimeException("down"));
                    assertThat(breaker.state())
                            .as("round %d: a bypass success re-closed a breaker that had just tripped", i)
                            .isEqualTo(AppCacheCircuitBreaker.State.OPEN);
                }
            }
            tripper.get(5, TimeUnit.SECONDS);
        } finally {
            other.shutdownNow();
        }
    }
}
