package com.example.busbooking.config;

import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.exception.ServiceBusyException;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.lang.reflect.Method;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-trip fair admission bulkhead around {@link BookingService#create} outside {@code @Transactional}.
 *
 * <p>Serializes concurrent booking attempts targeting the same {@code tripId} before a Hikari JDBC
 * connection is borrowed, so a surge on one hot trip never exhausts the DB pool for unrelated trips
 * or piles threads onto PostgreSQL row locks. Excess waiters beyond {@code maxQueuedPerTrip} or
 * {@code acquireTimeoutMs} fail fast with {@link ServiceBusyException} (503 {@code SERVICE_BUSY}).
 */
@Configuration
public class BookingAdmissionConfig {

    static final int STRIPE_COUNT = 1024;

    @Bean
    public Advisor bookingAdmissionAdvisor(
            @Value("${booking.admission.enabled:true}") boolean enabled,
            @Value("${booking.admission.acquire-timeout-ms:500}") long acquireTimeoutMs,
            @Value("${booking.admission.max-queued-per-trip:128}") int maxQueuedPerTrip) {
        return advisor(enabled, acquireTimeoutMs, maxQueuedPerTrip);
    }

    static Advisor advisor(boolean enabled, long acquireTimeoutMs, int maxQueuedPerTrip) {
        if (acquireTimeoutMs < 0) {
            throw new IllegalArgumentException("booking.admission.acquire-timeout-ms must not be negative");
        }
        if (maxQueuedPerTrip < 1) {
            throw new IllegalArgumentException("booking.admission.max-queued-per-trip must be at least 1");
        }
        TripGate[] stripes = new TripGate[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            stripes[i] = new TripGate();
        }
        var pointcut = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                return BookingService.class.isAssignableFrom(targetClass)
                        && "create".equals(method.getName());
            }
        };
        MethodInterceptor interceptor = invocation -> {
            if (!enabled) {
                return invocation.proceed();
            }
            Object[] args = invocation.getArguments();
            // BookingService.create(Long userId, Long tripId, ...)
            if (args.length < 2 || !(args[1] instanceof Long tripId)) {
                return invocation.proceed();
            }
            TripGate gate = stripes[stripeIndex(tripId)];
            return gate.execute(acquireTimeoutMs, maxQueuedPerTrip, invocation::proceed);
        };
        var advisor = new DefaultPointcutAdvisor(pointcut, interceptor);
        // Wrap outside TransactionInterceptor (LOWEST_PRECEDENCE) and inside TransientDatabaseRetryConfig
        // so threads never hold a Hikari connection while waiting for a trip's admission permit.
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return advisor;
    }

    static int stripeIndex(long tripId) {
        long mixed = tripId ^ (tripId >>> 32);
        return (int) (mixed & (STRIPE_COUNT - 1));
    }

    @FunctionalInterface
    interface CheckedWork {
        Object run() throws Throwable;
    }

    static final class TripGate {
        private final Semaphore semaphore = new Semaphore(1, true);
        private final AtomicInteger queued = new AtomicInteger();

        Object execute(long acquireTimeoutMs, int maxQueuedPerTrip, CheckedWork work) throws Throwable {
            if (queued.incrementAndGet() > maxQueuedPerTrip) {
                queued.decrementAndGet();
                throw new ServiceBusyException("seat-admission");
            }
            boolean acquired = false;
            try {
                acquired = semaphore.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
                if (!acquired) {
                    throw new ServiceBusyException("seat-admission");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ServiceBusyException("seat-admission");
            } finally {
                queued.decrementAndGet();
            }
            try {
                return work.run();
            } finally {
                semaphore.release();
            }
        }
    }
}
