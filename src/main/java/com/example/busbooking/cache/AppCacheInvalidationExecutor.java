package com.example.busbooking.cache;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Small bounded executor for invalidations that must not hold the calling request thread: used while
 * the circuit breaker is not CLOSED, so a hung {@code redis-app} cannot keep every committed write (and
 * its still checked-out JDBC connection) waiting on Redis.
 *
 * <p>When the queue is full the invalidation is dropped and counted; the drops are reported at WARN at
 * most once per log interval. {@link #submit} never throws.
 */
final class AppCacheInvalidationExecutor implements AutoCloseable {

    static final int DEFAULT_THREADS = 2;
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(1);

    private final Executor executor;
    private final long logIntervalNanos;
    private final LongSupplier nanoTime;
    private final Consumer<String> warnSink;

    private long droppedSinceLastWarn;
    private long lastWarnNanos;
    private boolean warnedOnce;

    AppCacheInvalidationExecutor(
            Executor executor, Duration logInterval, LongSupplier nanoTime, Consumer<String> warnSink) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.logIntervalNanos = Objects.requireNonNull(logInterval, "logInterval").toNanos();
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.warnSink = Objects.requireNonNull(warnSink, "warnSink");
    }

    /**
     * A thread pool of {@code threads} daemon threads, created on demand and released after a minute
     * idle, in front of a queue of {@code queueCapacity} pending invalidations.
     */
    static ExecutorService boundedDaemonPool(int threads, int queueCapacity) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                daemonThreads(),
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** Hands the task to the executor; returns false (and counts a drop) if it was not accepted. */
    boolean submit(String op, Runnable task) {
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException ignored) {
                    // The task reports its own outcome; nothing may escape into the pool thread.
                }
            });
            return true;
        } catch (RuntimeException rejected) { // normally RejectedExecutionException: queue full or shut down
            recordDrop(op, rejected);
            return false;
        }
    }

    private void recordDrop(String op, RuntimeException rejected) {
        String warnLine = null;
        synchronized (this) {
            droppedSinceLastWarn++;
            long now = nanoTime.getAsLong();
            if (!warnedOnce || now - lastWarnNanos >= logIntervalNanos) {
                warnedOnce = true;
                lastWarnNanos = now;
                warnLine = "App cache invalidation dropped, background queue full or stopped: op=" + op
                        + " dropped=" + droppedSinceLastWarn
                        + " cause=" + rejected.getClass().getSimpleName();
                droppedSinceLastWarn = 0;
            }
        }
        if (warnLine != null) {
            warnSink.accept(warnLine);
        }
    }

    boolean isShutdown() {
        return executor instanceof ExecutorService service && service.isShutdown();
    }

    /** Stops accepting work, gives queued invalidations a short grace period, then interrupts the rest. */
    @Override
    public void close() {
        if (!(executor instanceof ExecutorService service)) {
            return;
        }
        service.shutdown();
        try {
            if (!service.awaitTermination(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                service.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            service.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static ThreadFactory daemonThreads() {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "app-cache-invalidation-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
