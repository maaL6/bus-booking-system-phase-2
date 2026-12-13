package com.example.busbooking.config;

import com.example.busbooking.business.admission.AdmissionTripId;
import com.example.busbooking.business.admission.TripAdmission;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.exception.ServiceBusyException;
import com.example.busbooking.domain.model.Booking;
import org.junit.jupiter.api.Test;
import org.springframework.aop.Advisor;
import org.springframework.aop.MethodMatcher;
import org.springframework.aop.PointcutAdvisor;
import org.springframework.aop.framework.ProxyFactory;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BookingAdmissionConfigTest {

    @Test
    void serializesSameTripRejectsOverflowAndAllowsDifferentTripsConcurrently() throws Exception {
        BookingService target = mock(BookingService.class);
        AtomicInteger sameTripActive = new AtomicInteger();
        AtomicInteger sameTripMaxActive = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch otherEntered = new CountDownLatch(1);

        when(target.create(anyLong(), anyLong(), any(), any(), anyInt(), any())).thenAnswer(inv -> {
            long tripId = inv.getArgument(1);
            if (tripId == 42L) {
                int current = sameTripActive.incrementAndGet();
                sameTripMaxActive.accumulateAndGet(current, Math::max);
                firstEntered.countDown();
                releaseFirst.await(5, TimeUnit.SECONDS);
                sameTripActive.decrementAndGet();
            } else {
                otherEntered.countDown();
            }
            return mock(Booking.class);
        });

        var gates = new BookingAdmissionConfig.TripGates(150, 2, 100);
        BookingService proxy = proxy(target, BookingAdmissionConfig.advisor(true, gates));

        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            Future<?> first = pool.submit(() -> proxy.create(1L, 42L, "A", "0900000001", 1, null));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // Trip 42 + 1024 shared a gate with trip 42 under the old 1024-stripe scheme; now it runs at once.
            Future<?> other = pool.submit(() -> proxy.create(2L, 42L + 1024, "B", "0900000002", 1, null));
            assertThat(otherEntered.await(2, TimeUnit.SECONDS)).isTrue();
            other.get(2, TimeUnit.SECONDS);

            // Waiter 2 queues on trip 42; waiter 3 overflows maxQueuedPerTrip=2 immediately.
            Future<?> waiter = pool.submit(() -> proxy.create(3L, 42L, "C", "0900000003", 1, null));
            Thread.sleep(30);
            assertThatThrownBy(() -> proxy.create(4L, 42L, "D", "0900000004", 1, null))
                    .isInstanceOf(ServiceBusyException.class)
                    .extracting(e -> ((ServiceBusyException) e).getBulkhead())
                    .isEqualTo("seat-admission");

            // Waiter 2 times out after 150ms if first hasn't released yet.
            assertThatThrownBy(() -> waiter.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ServiceBusyException.class);

            releaseFirst.countDown();
            first.get(2, TimeUnit.SECONDS);
            assertThat(sameTripMaxActive.get()).isEqualTo(1);
        }
        // Every gate is dropped once its callers are gone, including the rejected and timed-out ones.
        assertThat(gates.trackedTrips()).isZero();
    }

    @Test
    void gateIsDroppedAfterAFailingCall() {
        BookingService target = mock(BookingService.class);
        when(target.create(anyLong(), anyLong(), any(), any(), anyInt(), any()))
                .thenThrow(new IllegalStateException("boom"));
        var gates = new BookingAdmissionConfig.TripGates(100, 4, 100);
        BookingService proxy = proxy(target, BookingAdmissionConfig.advisor(true, gates));

        assertThatThrownBy(() -> proxy.create(1L, 7L, "A", "0900000001", 1, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(gates.trackedTrips()).isZero();
    }

    @Test
    void refusesNewTripsBeyondTheTrackedTripBoundButNotTripsAlreadyInFlight() throws Throwable {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var gates = new BookingAdmissionConfig.TripGates(1_000, 4, 1);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<?> holder = pool.submit(() -> {
                try {
                    return gates.execute(1L, () -> {
                        inside.countDown();
                        release.await(5, TimeUnit.SECONDS);
                        return null;
                    });
                } catch (Throwable t) {
                    throw new IllegalStateException(t);
                }
            });
            assertThat(inside.await(2, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> gates.execute(2L, () -> null))
                    .isInstanceOf(ServiceBusyException.class);

            release.countDown();
            holder.get(2, TimeUnit.SECONDS);
        }
        assertThat(gates.trackedTrips()).isZero();
        assertThat(gates.execute(2L, () -> "ok")).isEqualTo("ok");
    }

    @Test
    void selectsMethodsByAnnotationNotByName() throws Exception {
        Advisor advisor = BookingAdmissionConfig.advisor(true, new BookingAdmissionConfig.TripGates(100, 4, 100));
        MethodMatcher matcher = ((PointcutAdvisor) advisor).getPointcut().getMethodMatcher();

        Method create = BookingService.class.getMethod("create",
                Long.class, Long.class, String.class, String.class, int.class, String.class);
        assertThat(matcher.matches(create, BookingService.class)).isTrue();
        assertThat(BookingAdmissionConfig.tripIdIndex(create)).isEqualTo(1);

        assertThat(matcher.matches(Renamed.class.getMethod("reserve", Long.class, Long.class), Renamed.class))
                .isTrue();
        assertThat(matcher.matches(Renamed.class.getMethod("create", Long.class, Long.class), Renamed.class))
                .isFalse();
    }

    @Test
    void gatesOnTheAnnotatedParameterWhereverItIs() throws Exception {
        var gates = new BookingAdmissionConfig.TripGates(1_000, 1, 100);
        Renamed proxy = proxy(new Renamed(gates), BookingAdmissionConfig.advisor(true, gates));
        // Inside the call the gate is keyed by the second argument (the trip), not the first.
        assertThat(proxy.reserve(99L, 5L)).isEqualTo(5L);
    }

    @Test
    void aBrokenAnnotationFailsWhenTheProxyIsBuiltNotSilentlyAtRuntime() throws Exception {
        MethodMatcher matcher = ((PointcutAdvisor) BookingAdmissionConfig.advisor(
                true, new BookingAdmissionConfig.TripGates(100, 4, 100))).getPointcut().getMethodMatcher();

        assertThatThrownBy(() -> matcher.matches(Broken.class.getMethod("noKey", Long.class), Broken.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("needs exactly one @AdmissionTripId");
        assertThatThrownBy(() -> matcher.matches(Broken.class.getMethod("twoKeys", Long.class, Long.class),
                Broken.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("more than one");
        assertThatThrownBy(() -> matcher.matches(Broken.class.getMethod("wrongType", String.class), Broken.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be a Long");
    }

    @Test
    void disabledAdmissionCallsThroughWithoutGates() throws Exception {
        var gates = new BookingAdmissionConfig.TripGates(100, 1, 100);
        Renamed proxy = proxy(new Renamed(gates), BookingAdmissionConfig.advisor(false, gates));
        assertThat(proxy.reserve(99L, 5L)).isNull();
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(T target, Advisor advisor) {
        ProxyFactory pf = new ProxyFactory(target);
        pf.setProxyTargetClass(true);
        pf.addAdvisor(advisor);
        return (T) pf.getProxy();
    }

    public static class Renamed {
        private final BookingAdmissionConfig.TripGates gates;

        public Renamed() {
            this(null);
        }

        Renamed(BookingAdmissionConfig.TripGates gates) {
            this.gates = gates;
        }

        /** Returns the only trip holding a gate while the call runs, or null when none does. */
        @TripAdmission
        public Long reserve(Long userId, @AdmissionTripId Long tripId) {
            if (gates.trackedTrips() != 1) return null;
            return gates.isTracked(tripId) ? tripId : gates.isTracked(userId) ? userId : -1L;
        }

        public int create(Long userId, Long tripId) {
            return gates.trackedTrips();
        }
    }

    public static class Broken {
        @TripAdmission
        public void noKey(Long tripId) {
        }

        @TripAdmission
        public void twoKeys(@AdmissionTripId Long a, @AdmissionTripId Long b) {
        }

        @TripAdmission
        public void wrongType(@AdmissionTripId String tripId) {
        }
    }
}
