package com.example.busbooking.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;

/**
 * Keeps the web server accepting and serving requests for {@code app.shutdown.pre-stop-delay-ms}
 * after shutdown starts, while readiness already reports {@code REFUSING_TRAFFIC} (HTTP 503 on
 * {@code /actuator/health/readiness}). A load balancer that probes readiness every few seconds then
 * stops routing to this replica before Tomcat pauses its connector; without the delay, requests it sends
 * in between are refused or dropped, and only GETs are failed over.
 *
 * <p>Order on context close (checked in Spring Boot 4.2 / Spring Framework 7.1):
 * {@code ServletWebServerApplicationContext.doClose()} publishes {@code ReadinessState.REFUSING_TRAFFIC}
 * first, then {@code DefaultLifecycleProcessor} stops lifecycle beans from the highest phase down.
 * This bean's phase is one above {@link WebServerApplicationContext#GRACEFUL_SHUTDOWN_PHASE}, so its
 * delay ends before the web server's graceful shutdown (connector pause, in-flight drain) starts.
 * The delay runs within this phase's {@code spring.lifecycle.timeout-per-shutdown-phase}, so it must be
 * shorter than that timeout; the total stop time is the delay plus the graceful-shutdown phase.
 *
 * <p>A delay of 0 (the default) changes nothing.
 */
@Component
public class PreStopDelayLifecycle implements SmartLifecycle {

    public static final int PHASE = WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE + 1;

    private static final Logger log = LoggerFactory.getLogger(PreStopDelayLifecycle.class);

    private final ApplicationAvailability availability;
    private final long delayMs;
    private volatile boolean running;

    public PreStopDelayLifecycle(
            ApplicationAvailability availability,
            @Value("${app.shutdown.pre-stop-delay-ms:0}") long delayMs,
            @Value("${spring.lifecycle.timeout-per-shutdown-phase:30s}") String timeoutPerShutdownPhase) {
        this.availability = Objects.requireNonNull(availability, "availability");
        if (delayMs < 0) {
            throw new IllegalArgumentException("app.shutdown.pre-stop-delay-ms must not be negative");
        }
        Duration phaseTimeout = DurationStyle.detectAndParse(timeoutPerShutdownPhase);
        if (delayMs > 0 && delayMs >= phaseTimeout.toMillis()) {
            throw new IllegalArgumentException("app.shutdown.pre-stop-delay-ms (" + delayMs
                    + ") must be shorter than spring.lifecycle.timeout-per-shutdown-phase (" + phaseTimeout + ")");
        }
        this.delayMs = delayMs;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    @Override
    public void stop(Runnable callback) {
        running = false;
        // Only on close: Boot publishes REFUSING_TRAFFIC before stopping lifecycle beans. A plain
        // context.stop() does not, and waiting would then only slow it down.
        if (delayMs == 0 || availability.getReadinessState() != ReadinessState.REFUSING_TRAFFIC) {
            callback.run();
            return;
        }
        log.info("Readiness is REFUSING_TRAFFIC; still serving requests for {} ms before graceful shutdown", delayMs);
        // On its own thread so the lifecycle processor's phase timeout still bounds the wait.
        Thread.ofPlatform().daemon().name("pre-stop-delay").start(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                callback.run();
            }
        });
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /** Pausing the context is not a shutdown, so it must not wait. */
    @Override
    public boolean isPauseable() {
        return false;
    }
}
