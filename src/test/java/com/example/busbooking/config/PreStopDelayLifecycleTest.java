package com.example.busbooking.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PreStopDelayLifecycleTest {

    @Test
    void stopsInTheShutdownPhaseRightBeforeTheWebServerGracefulShutdown() {
        PreStopDelayLifecycle lifecycle = new PreStopDelayLifecycle(availability(ReadinessState.REFUSING_TRAFFIC), 0, "20s");

        // DefaultLifecycleProcessor stops higher phases first.
        assertThat(lifecycle.getPhase()).isGreaterThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
        assertThat(lifecycle.getPhase()).isLessThan(Integer.MAX_VALUE);
        assertThat(lifecycle.isAutoStartup()).isTrue();
        assertThat(lifecycle.isPauseable()).isFalse();
    }

    @Test
    void delaysTheStopCallbackWhileReadinessRefusesTraffic() throws Exception {
        PreStopDelayLifecycle lifecycle = new PreStopDelayLifecycle(availability(ReadinessState.REFUSING_TRAFFIC), 300, "20s");
        lifecycle.start();
        CountDownLatch stopped = new CountDownLatch(1);

        long started = System.nanoTime();
        lifecycle.stop(stopped::countDown);

        // stop() returns at once; the lifecycle processor waits on the callback (bounded by the phase timeout).
        assertThat(stopped.getCount()).isEqualTo(1);
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat((System.nanoTime() - started) / 1_000_000).isGreaterThanOrEqualTo(290);
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void zeroDelayOrAPlainStopDoesNotWait() {
        CountDownLatch done = new CountDownLatch(2);

        new PreStopDelayLifecycle(availability(ReadinessState.REFUSING_TRAFFIC), 0, "20s").stop(done::countDown);
        // context.stop() (no close) leaves readiness ACCEPTING_TRAFFIC: no reason to wait.
        new PreStopDelayLifecycle(availability(ReadinessState.ACCEPTING_TRAFFIC), 5_000, "20s").stop(done::countDown);

        assertThat(done.getCount()).isZero();
    }

    @Test
    void rejectsADelayThatDoesNotFitInTheShutdownPhaseTimeout() {
        ApplicationAvailability availability = availability(ReadinessState.ACCEPTING_TRAFFIC);
        assertThatThrownBy(() -> new PreStopDelayLifecycle(availability, 20_000, "20s"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout-per-shutdown-phase");
        assertThatThrownBy(() -> new PreStopDelayLifecycle(availability, -1, "20s"))
                .isInstanceOf(IllegalArgumentException.class);
        new PreStopDelayLifecycle(availability, 4_000, "20s");
        new PreStopDelayLifecycle(availability, 4_000, "20000");
    }

    private static ApplicationAvailability availability(ReadinessState state) {
        ApplicationAvailability availability = mock(ApplicationAvailability.class);
        when(availability.getReadinessState()).thenReturn(state);
        return availability;
    }
}
