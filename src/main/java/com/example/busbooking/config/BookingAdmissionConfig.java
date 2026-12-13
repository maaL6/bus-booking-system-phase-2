package com.example.busbooking.config;

import com.example.busbooking.business.admission.AdmissionTripId;
import com.example.busbooking.business.admission.TripAdmission;
import com.example.busbooking.domain.exception.ServiceBusyException;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-trip fair admission bulkhead around every {@link TripAdmission} method, outside {@code @Transactional}.
 *
 * <p>Serializes concurrent calls targeting the same trip before a Hikari JDBC connection is borrowed, so a
 * surge on one hot trip never exhausts the DB pool for unrelated trips or piles threads onto PostgreSQL row
 * locks. Every trip with a call in flight has its own gate, so two trips never wait for each other; a gate
 * is dropped as soon as its last caller leaves. Excess waiters beyond {@code maxQueuedPerTrip} or
 * {@code acquireTimeoutMs}, and new trips beyond {@code maxTrackedTrips} gates in flight, fail fast with
 * {@link ServiceBusyException} (503 {@code SERVICE_BUSY}).
 */
@Configuration
public class BookingAdmissionConfig {

    static final String BULKHEAD = "seat-admission";

    @Bean
    public Advisor bookingAdmissionAdvisor(
            @Value("${booking.admission.enabled:true}") boolean enabled,
            @Value("${booking.admission.acquire-timeout-ms:500}") long acquireTimeoutMs,
            @Value("${booking.admission.max-queued-per-trip:128}") int maxQueuedPerTrip,
            @Value("${booking.admission.max-tracked-trips:10000}") int maxTrackedTrips) {
        return advisor(enabled, new TripGates(acquireTimeoutMs, maxQueuedPerTrip, maxTrackedTrips));
    }

    static Advisor advisor(boolean enabled, TripGates gates) {
        Map<Method, Integer> tripIdIndexes = new ConcurrentHashMap<>();
        var pointcut = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                Method specific = AopUtils.getMostSpecificMethod(method, targetClass);
                if (!specific.isAnnotationPresent(TripAdmission.class)) {
                    return false;
                }
                // Evaluated while the proxy is created: a broken annotation fails start-up.
                tripIdIndexes.put(method, tripIdIndex(specific));
                return true;
            }
        };
        MethodInterceptor interceptor = invocation -> {
            if (!enabled) {
                return invocation.proceed();
            }
            Method method = invocation.getMethod();
            Integer index = tripIdIndexes.get(method);
            if (index == null) {
                Class<?> targetClass = invocation.getThis() == null ? method.getDeclaringClass()
                        : AopUtils.getTargetClass(invocation.getThis());
                index = tripIdIndex(AopUtils.getMostSpecificMethod(method, targetClass));
                tripIdIndexes.put(method, index);
            }
            Long tripId = (Long) invocation.getArguments()[index];
            if (tripId == null) {
                // Nothing to serialize on; the use case rejects the request itself.
                return invocation.proceed();
            }
            return gates.execute(tripId, invocation::proceed);
        };
        var advisor = new DefaultPointcutAdvisor(pointcut, interceptor);
        // Wrap outside TransactionInterceptor (LOWEST_PRECEDENCE) and inside TransientDatabaseRetryConfig
        // so threads never hold a Hikari connection while waiting for a trip's admission permit.
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return advisor;
    }

    /** Index of the single {@code Long} parameter marked {@link AdmissionTripId}. */
    static int tripIdIndex(Method method) {
        Parameter[] parameters = method.getParameters();
        int found = -1;
        for (int i = 0; i < parameters.length; i++) {
            if (parameters[i].isAnnotationPresent(AdmissionTripId.class)) {
                if (found >= 0) {
                    throw new IllegalStateException("@TripAdmission method " + method
                            + " has more than one @AdmissionTripId parameter");
                }
                found = i;
            }
        }
        if (found < 0) {
            throw new IllegalStateException("@TripAdmission method " + method
                    + " needs exactly one @AdmissionTripId parameter");
        }
        if (parameters[found].getType() != Long.class) {
            throw new IllegalStateException("@AdmissionTripId parameter of " + method + " must be a Long");
        }
        return found;
    }

    @FunctionalInterface
    interface CheckedWork {
        Object run() throws Throwable;
    }

    /** One gate per trip with a call in flight; a gate is removed when its last caller leaves. */
    static final class TripGates {
        private final ConcurrentHashMap<Long, TripGate> gates = new ConcurrentHashMap<>();
        private final long acquireTimeoutMs;
        private final int maxQueuedPerTrip;
        private final int maxTrackedTrips;

        TripGates(long acquireTimeoutMs, int maxQueuedPerTrip, int maxTrackedTrips) {
            if (acquireTimeoutMs < 0) {
                throw new IllegalArgumentException("booking.admission.acquire-timeout-ms must not be negative");
            }
            if (maxQueuedPerTrip < 1) {
                throw new IllegalArgumentException("booking.admission.max-queued-per-trip must be at least 1");
            }
            if (maxTrackedTrips < 1) {
                throw new IllegalArgumentException("booking.admission.max-tracked-trips must be at least 1");
            }
            this.acquireTimeoutMs = acquireTimeoutMs;
            this.maxQueuedPerTrip = maxQueuedPerTrip;
            this.maxTrackedTrips = maxTrackedTrips;
        }

        Object execute(long tripId, CheckedWork work) throws Throwable {
            TripGate gate = enter(tripId);
            try {
                return gate.execute(acquireTimeoutMs, maxQueuedPerTrip, work);
            } finally {
                leave(tripId);
            }
        }

        /** Number of trips that currently have a gate; used by tests. */
        int trackedTrips() {
            return gates.size();
        }

        /** Whether this trip currently has a gate; used by tests. */
        boolean isTracked(long tripId) {
            return gates.containsKey(tripId);
        }

        private TripGate enter(long tripId) {
            // The size check is approximate under races; it bounds memory, not admission.
            if (gates.size() >= maxTrackedTrips && !gates.containsKey(tripId)) {
                throw new ServiceBusyException(BULKHEAD);
            }
            return gates.compute(tripId, (id, gate) -> {
                TripGate result = gate == null ? new TripGate() : gate;
                result.users++;
                return result;
            });
        }

        private void leave(long tripId) {
            gates.computeIfPresent(tripId, (id, gate) -> --gate.users == 0 ? null : gate);
        }
    }

    static final class TripGate {
        private final Semaphore semaphore = new Semaphore(1, true);
        private final AtomicInteger queued = new AtomicInteger();
        /** Callers between enter and leave; changed only inside the map's per-key compute. */
        private int users;

        Object execute(long acquireTimeoutMs, int maxQueuedPerTrip, CheckedWork work) throws Throwable {
            if (queued.incrementAndGet() > maxQueuedPerTrip) {
                queued.decrementAndGet();
                throw new ServiceBusyException(BULKHEAD);
            }
            boolean acquired = false;
            try {
                acquired = semaphore.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
                if (!acquired) {
                    throw new ServiceBusyException(BULKHEAD);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ServiceBusyException(BULKHEAD);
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
