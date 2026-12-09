package com.example.busbooking.config;

import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.exception.ServiceBusyException;
import com.example.busbooking.domain.model.Booking;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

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

        ProxyFactory pf = new ProxyFactory(target);
        pf.addAdvisor(BookingAdmissionConfig.advisor(true, 150, 2));
        BookingService proxy = (BookingService) pf.getProxy();

        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            Future<?> first = pool.submit(() -> proxy.create(1L, 42L, "A", "0900000001", 1, null));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // Different trip runs immediately without waiting for trip 42.
            Future<?> other = pool.submit(() -> proxy.create(2L, 99L, "B", "0900000002", 1, null));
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
    }
}
