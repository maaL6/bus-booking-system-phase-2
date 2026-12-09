package com.example.busbooking.config;

import com.example.busbooking.business.service.BookingService;
import org.aopalliance.intercept.MethodInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Retries {@link BookingService} write operations outside {@code @Transactional} when PostgreSQL
 * aborts a transaction immediately due to a transient concurrency conflict (deadlock {@code 40P01}
 * or serialization failure {@code 40001}). Timeouts ({@code 55P03}, {@code 57014}) and exhausted
 * connection pools are never retried so they continue to fail fast with 503.
 *
 * <p>Retries are bounded in time as well as in number: no new attempt starts later than
 * {@code booking.transient-retry.max-elapsed-ms} after the first one began (the backoff delay counts),
 * so create/cancel take at most that window plus one attempt. The gateway's {@code booking-create} and
 * {@code booking-read-cancel} response timeouts are sized on this (gateway RouteTimeoutBudgetTest,
 * docs/09-api-gateway.md section 9.2); raising the window means raising them too.
 */
@Configuration
public class TransientDatabaseRetryConfig {

    private static final Logger log = LoggerFactory.getLogger(TransientDatabaseRetryConfig.class);
    private static final Set<String> RETRYABLE_SQL_STATES = Set.of("40P01", "40001");
    private static final Set<String> BOOKING_WRITE_METHODS = Set.of("create", "cancel");

    @Bean
    public Advisor bookingTransientDatabaseRetryAdvisor(
            @Value("${booking.transient-retry.max-retries:2}") int maxRetries,
            @Value("${booking.transient-retry.backoff-ms:50}") long backoffMs,
            @Value("${booking.transient-retry.max-elapsed-ms:2000}") long maxElapsedMs) {
        return advisor(maxRetries, backoffMs, maxElapsedMs, System::nanoTime);
    }

    static Advisor advisor(int maxRetries, long backoffMs, long maxElapsedMs, LongSupplier nanoTime) {
        if (maxRetries < 0) {
            throw new IllegalArgumentException("booking.transient-retry.max-retries must not be negative");
        }
        if (backoffMs < 0) {
            throw new IllegalArgumentException("booking.transient-retry.backoff-ms must not be negative");
        }
        if (maxElapsedMs < 0) {
            throw new IllegalArgumentException("booking.transient-retry.max-elapsed-ms must not be negative");
        }
        var pointcut = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                return BookingService.class.isAssignableFrom(targetClass)
                        && BOOKING_WRITE_METHODS.contains(method.getName());
            }
        };
        MethodInterceptor interceptor = invocation -> {
            long started = nanoTime.getAsLong();
            int attempt = 0;
            while (true) {
                try {
                    return invocation.proceed();
                } catch (Throwable error) {
                    String reason = transientConcurrencyReason(error);
                    if (reason == null || attempt >= maxRetries) {
                        throw error;
                    }
                    long delayMs = backoffMs * (attempt + 1);
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - started);
                    if (elapsedMs + delayMs > maxElapsedMs) {
                        log.warn("Transient database conflict on BookingService.{} not retried: {} ms elapsed, "
                                        + "retry window {} ms: {}",
                                invocation.getMethod().getName(), elapsedMs, maxElapsedMs, reason);
                        throw error;
                    }
                    attempt++;
                    io.micrometer.core.instrument.Metrics.counter(
                                    "busbooking.db.transient.retry",
                                    "method", invocation.getMethod().getName(),
                                    "sqlstate", reason)
                            .increment();
                    log.warn("Transient database conflict on BookingService.{} (attempt {}/{}), retrying in {} ms: {}",
                            invocation.getMethod().getName(), attempt, maxRetries, delayMs, reason);
                    if (delayMs > 0) {
                        try {
                            Thread.sleep(delayMs);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw error;
                        }
                    }
                }
            }
        };
        var advisor = new DefaultPointcutAdvisor(pointcut, interceptor);
        // Must wrap outside Spring's TransactionInterceptor so every retry opens a fresh transaction.
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return advisor;
    }

    static String transientConcurrencyReason(Throwable error) {
        Throwable prev = null;
        for (Throwable cause = error; cause != null && cause != prev; prev = cause, cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException) {
                String state = sqlException.getSQLState();
                if (state != null && RETRYABLE_SQL_STATES.contains(state)) {
                    return "SQLState=" + state;
                }
            }
        }
        return null;
    }
}
