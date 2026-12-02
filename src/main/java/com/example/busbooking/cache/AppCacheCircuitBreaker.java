package com.example.busbooking.cache;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Lightweight fail-open circuit breaker and throttled logger for {@code redis-app}.
 *
 * <p>Prevents every request from waiting on Redis timeouts when {@code redis-app} is down or hung,
 * probes once per open window in HALF_OPEN, and logs only operation names and exception class names
 * (never keys, hosts, or credentials).
 */
final class AppCacheCircuitBreaker {

    enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openDurationNanos;
    private final long logIntervalNanos;
    private final LongSupplier nanoTime;
    private final Consumer<String> warnSink;
    private final Consumer<String> infoSink;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private long openUntilNanos;
    private boolean halfOpenProbeInFlight;
    private long lastWarnNanos;
    private boolean warnedOnce;
    private boolean announcedOutage;
    private long suppressedWarnings;
    private long failedCallsDuringOutage;
    private long skippedCallsDuringOutage;

    AppCacheCircuitBreaker(
            int failureThreshold,
            Duration openDuration,
            Duration logInterval,
            LongSupplier nanoTime,
            Consumer<String> warnSink,
            Consumer<String> infoSink) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be at least 1");
        }
        this.failureThreshold = failureThreshold;
        this.openDurationNanos = Objects.requireNonNull(openDuration, "openDuration").toNanos();
        this.logIntervalNanos = Objects.requireNonNull(logInterval, "logInterval").toNanos();
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.warnSink = Objects.requireNonNull(warnSink, "warnSink");
        this.infoSink = Objects.requireNonNull(infoSink, "infoSink");
    }

    boolean allowCall() {
        synchronized (this) {
            if (state == State.CLOSED) {
                return true;
            }
            if (state == State.OPEN) {
                long now = nanoTime.getAsLong();
                if (now - openUntilNanos >= 0 && !halfOpenProbeInFlight) {
                    state = State.HALF_OPEN;
                    halfOpenProbeInFlight = true;
                    return true;
                }
                skippedCallsDuringOutage++;
                return false;
            }
            // Another thread is already running the single HALF_OPEN probe.
            skippedCallsDuringOutage++;
            return false;
        }
    }

    void recordSuccess() {
        String recoveryLine = null;
        synchronized (this) {
            if (state == State.CLOSED && consecutiveFailures == 0) {
                return;
            }
            if (announcedOutage) {
                recoveryLine = "App cache Redis recovered: failedCalls=" + failedCallsDuringOutage
                        + " skippedCalls=" + skippedCallsDuringOutage;
            }
            state = State.CLOSED;
            consecutiveFailures = 0;
            halfOpenProbeInFlight = false;
            announcedOutage = false;
            failedCallsDuringOutage = 0;
            skippedCallsDuringOutage = 0;
        }
        if (recoveryLine != null) {
            infoSink.accept(recoveryLine);
        }
    }

    void recordFailure(String operation, Throwable cause) {
        String warnLine = null;
        synchronized (this) {
            failedCallsDuringOutage++;
            long now = nanoTime.getAsLong();
            boolean tripped = false;
            if (state == State.HALF_OPEN) {
                state = State.OPEN;
                openUntilNanos = now + openDurationNanos;
                halfOpenProbeInFlight = false;
                consecutiveFailures = 0;
                tripped = true;
            } else if (state == State.CLOSED) {
                consecutiveFailures++;
                if (consecutiveFailures >= failureThreshold) {
                    state = State.OPEN;
                    openUntilNanos = now + openDurationNanos;
                    consecutiveFailures = 0;
                    tripped = true;
                }
            }
            if (tripped || !warnedOnce || now - lastWarnNanos >= logIntervalNanos) {
                warnedOnce = true;
                announcedOutage = true;
                lastWarnNanos = now;
                warnLine = "App cache unavailable, failing open to DB: op=" + operation
                        + " state=" + state + (tripped ? " tripped=true" : "")
                        + " cause=" + describe(cause) + " suppressed=" + suppressedWarnings;
                suppressedWarnings = 0;
            } else {
                suppressedWarnings++;
            }
        }
        if (warnLine != null) {
            warnSink.accept(warnLine);
        }
    }

    synchronized State state() {
        return state;
    }

    private static String describe(Throwable cause) {
        if (cause == null) {
            return "unknown";
        }
        Throwable root = cause;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String outer = cause.getClass().getSimpleName();
        return root == cause ? outer : outer + "/" + root.getClass().getSimpleName();
    }
}
