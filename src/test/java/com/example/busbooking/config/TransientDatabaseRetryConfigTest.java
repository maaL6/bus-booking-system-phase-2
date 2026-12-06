package com.example.busbooking.config;

import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.port.repository.BookingIdempotencyRepository;
import com.example.busbooking.business.port.repository.BookingRepository;
import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.business.service.BookingWindow;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.exception.BusinessException;
import com.example.busbooking.domain.model.Booking;
import org.junit.jupiter.api.Test;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.Ordered;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TransientDatabaseRetryConfigTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);

    @Test
    void retriesDeadlockAndSerializationFailuresOnCreateAndCancelOutsideTransaction() {
        Advisor advisor = new TransientDatabaseRetryConfig().bookingTransientDatabaseRetryAdvisor(2, 1, 2_000);
        assertThat(((Ordered) advisor).getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);

        AtomicInteger createAttempts = new AtomicInteger();
        AtomicInteger cancelAttempts = new AtomicInteger();
        AtomicInteger getAttempts = new AtomicInteger();

        Booking expected = new Booking(1L, "BK-1", 10L, 20L, "A", "0901234567",
                1, java.math.BigDecimal.TEN, java.math.BigDecimal.TEN, BookingStatus.CONFIRMED,
                LocalDateTime.of(2026, 10, 20, 8, 0));

        BookingService stubTarget = new BookingService(
                mock(BookingRepository.class),
                mock(TripRepository.class),
                mock(BookingIdempotencyRepository.class),
                new BookingWindow(CLOCK, ZoneOffset.UTC, Duration.ZERO)) {
            @Override
            public Booking create(Long userId, Long tripId, String passengerName,
                                  String passengerPhone, int quantity, String idempotencyKey) {
                if (createAttempts.incrementAndGet() < 3) {
                    throw new CannotAcquireLockException("deadlock", new SQLException("deadlock", "40P01"));
                }
                return expected;
            }

            @Override
            public Booking cancel(Long userId, boolean admin, Long bookingId) {
                if (cancelAttempts.incrementAndGet() == 1) {
                    throw new RuntimeException("wrapped", new SQLException("serialization failure", "40001"));
                }
                return expected;
            }

            @Override
            public Booking get(Long userId, boolean admin, Long bookingId) {
                getAttempts.incrementAndGet();
                throw new CannotAcquireLockException("read error", new SQLException("serialization failure", "40001"));
            }
        };

        ProxyFactory factory = new ProxyFactory(stubTarget);
        factory.addAdvisor(advisor);
        BookingService proxy = (BookingService) factory.getProxy();

        assertThat(proxy.create(10L, 20L, "A", "0901234567", 1, "k-1")).isSameAs(expected);
        assertThat(createAttempts.get()).isEqualTo(3);

        assertThat(proxy.cancel(10L, false, 1L)).isSameAs(expected);
        assertThat(cancelAttempts.get()).isEqualTo(2);

        // Read methods are not retried by the write advisor.
        assertThatThrownBy(() -> proxy.get(10L, false, 1L))
                .isInstanceOf(CannotAcquireLockException.class);
        assertThat(getAttempts.get()).isEqualTo(1);
    }

    @Test
    void doesNotRetryLockTimeoutPoolExhaustionOrBusinessErrors() {
        Advisor advisor = new TransientDatabaseRetryConfig().bookingTransientDatabaseRetryAdvisor(2, 1, 2_000);
        AtomicInteger attempts = new AtomicInteger();

        BookingService stubTarget = new BookingService(
                mock(BookingRepository.class),
                mock(TripRepository.class),
                mock(BookingIdempotencyRepository.class),
                new BookingWindow(CLOCK, ZoneOffset.UTC, Duration.ZERO)) {
            @Override
            public Booking create(Long userId, Long tripId, String passengerName,
                                  String passengerPhone, int quantity, String idempotencyKey) {
                int n = attempts.incrementAndGet();
                if (n == 1) {
                    throw new PessimisticLockingFailureException("lock timeout",
                            new SQLException("lock timeout", "55P03"));
                }
                if (n == 2) {
                    throw new jakarta.persistence.PessimisticLockException("lock timeout",
                            new SQLException("lock timeout", "55P03"), null);
                }
                if (n == 3) {
                    throw new BusinessException("Trip is not available");
                }
                throw new CannotAcquireLockException("always fails", new SQLException("serialization", "40001"));
            }
        };

        ProxyFactory factory = new ProxyFactory(stubTarget);
        factory.addAdvisor(advisor);
        BookingService proxy = (BookingService) factory.getProxy();

        assertThatThrownBy(() -> proxy.create(1L, 2L, "A", "0901234567", 1, null))
                .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(attempts.get()).isEqualTo(1);

        assertThatThrownBy(() -> proxy.create(1L, 2L, "A", "0901234567", 1, null))
                .isInstanceOf(jakarta.persistence.PessimisticLockException.class);
        assertThat(attempts.get()).isEqualTo(2);

        assertThatThrownBy(() -> proxy.create(1L, 2L, "A", "0901234567", 1, null))
                .isInstanceOf(BusinessException.class);
        assertThat(attempts.get()).isEqualTo(3);

        // Once maxRetries=2 is exhausted, the transient failure is rethrown after 3 total attempts.
        assertThatThrownBy(() -> proxy.create(1L, 2L, "A", "0901234567", 1, null))
                .isInstanceOf(CannotAcquireLockException.class);
        assertThat(attempts.get()).isEqualTo(6);
    }

    @Test
    void noRetryStartsAfterMaxElapsedSinceTheFirstAttempt() {
        // Each attempt takes 800 ms of (fake) time and always hits a deadlock; up to 10 retries are allowed.
        AtomicLong nanos = new AtomicLong();
        Advisor advisor = TransientDatabaseRetryConfig.advisor(10, 0, 2_000, nanos::get);
        AtomicInteger attempts = new AtomicInteger();

        BookingService proxy = proxy(advisor, () -> {
            attempts.incrementAndGet();
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(800));
            throw new CannotAcquireLockException("deadlock", new SQLException("deadlock", "40P01"));
        });

        // Failures at 800 and 1600 ms are retried; at 2400 ms the 2000 ms window is spent.
        assertThatThrownBy(() -> proxy.create(1L, 2L, "A", "0901234567", 1, null))
                .isInstanceOf(CannotAcquireLockException.class);
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void theBackoffDelayCountsAgainstMaxElapsed() {
        // 1900 ms spent + 200 ms backoff would start the retry after the 2000 ms window: no retry.
        AtomicLong nanos = new AtomicLong();
        Advisor advisor = TransientDatabaseRetryConfig.advisor(2, 200, 2_000, nanos::get);
        AtomicInteger attempts = new AtomicInteger();

        BookingService proxy = proxy(advisor, () -> {
            attempts.incrementAndGet();
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_900));
            throw new CannotAcquireLockException("deadlock", new SQLException("deadlock", "40P01"));
        });

        assertThatThrownBy(() -> proxy.create(1L, 2L, "A", "0901234567", 1, null))
                .isInstanceOf(CannotAcquireLockException.class);
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void rejectsNegativeMaxElapsed() {
        assertThatThrownBy(() -> new TransientDatabaseRetryConfig().bookingTransientDatabaseRetryAdvisor(2, 50, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-elapsed-ms");
    }

    private static BookingService proxy(Advisor advisor, Supplier<Booking> createBody) {
        BookingService stubTarget = new BookingService(
                mock(BookingRepository.class),
                mock(TripRepository.class),
                mock(BookingIdempotencyRepository.class),
                new BookingWindow(CLOCK, ZoneOffset.UTC, Duration.ZERO)) {
            @Override
            public Booking create(Long userId, Long tripId, String passengerName,
                                  String passengerPhone, int quantity, String idempotencyKey) {
                return createBody.get();
            }
        };
        ProxyFactory factory = new ProxyFactory(stubTarget);
        factory.addAdvisor(advisor);
        return (BookingService) factory.getProxy();
    }

    @Test
    void doesNotMatchHistoryMethod() {
        Advisor advisor = new TransientDatabaseRetryConfig().bookingTransientDatabaseRetryAdvisor(2, 1, 2_000);
        var pointcut = ((org.springframework.aop.PointcutAdvisor) advisor).getPointcut().getMethodMatcher();
        assertThat(pointcut.matches(
                findMethod("history", Long.class, PageQuery.class), BookingService.class)).isFalse();
        assertThat(pointcut.matches(
                findMethod("create", Long.class, Long.class, String.class, String.class, int.class, String.class),
                BookingService.class)).isTrue();
        assertThat(pointcut.matches(
                findMethod("cancel", Long.class, boolean.class, Long.class),
                BookingService.class)).isTrue();
    }

    private static java.lang.reflect.Method findMethod(String name, Class<?>... paramTypes) {
        try {
            return BookingService.class.getMethod(name, paramTypes);
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
