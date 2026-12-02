package com.example.busbooking.security;

import com.example.busbooking.domain.exception.InvalidAuthInputException;
import com.example.busbooking.domain.exception.ServiceBusyException;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BCryptBulkheadTest {

    private static final String VALID_BCRYPT_HASH =
            "$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5E2I1N2b0vQ5t0P3R3xY2e0H6m5K6";

    @Test
    void capsConcurrentOperationsAndFailsFastWithServiceBusyWhenSaturated() throws Exception {
        CountDownLatch twoInside = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();

        PasswordEncoder blockingEncoder = new PasswordEncoder() {
            @Override
            public String encode(CharSequence rawPassword) {
                int current = active.incrementAndGet();
                maxActive.accumulateAndGet(current, Math::max);
                twoInside.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Test barrier timed out");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    active.decrementAndGet();
                }
                return VALID_BCRYPT_HASH;
            }

            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return true;
            }
        };

        BCryptPasswordHasher hasher = new BCryptPasswordHasher(blockingEncoder, 2, 50L, true);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<String> first = pool.submit(() -> hasher.hash("Password!1"));
            Future<String> second = pool.submit(() -> hasher.hash("Password!2"));
            assertThat(twoInside.await(2, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> hasher.matches("Password!3", VALID_BCRYPT_HASH))
                    .isInstanceOf(ServiceBusyException.class)
                    .hasMessage("Service is busy; retry shortly");

            // Invalid inputs fail before taking a permit, even while all permits are occupied.
            assertThatThrownBy(() -> hasher.hash(""))
                    .isInstanceOf(InvalidAuthInputException.class);
            assertThat(hasher.matches("Password!3", "not-bcrypt")).isFalse();

            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(VALID_BCRYPT_HASH);
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(VALID_BCRYPT_HASH);
            assertThat(maxActive.get()).isEqualTo(2);

            // Permits are released after completion, so subsequent work succeeds immediately.
            assertThat(hasher.matches("Password!3", VALID_BCRYPT_HASH)).isTrue();
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void releasesPermitWhenEncoderThrows() {
        PasswordEncoder failingEncoder = new PasswordEncoder() {
            @Override
            public String encode(CharSequence rawPassword) {
                throw new IllegalStateException("boom");
            }

            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return true;
            }
        };
        BCryptPasswordHasher hasher = new BCryptPasswordHasher(failingEncoder, 1, 50L, true);

        assertThatThrownBy(() -> hasher.hash("Password!1")).isInstanceOf(IllegalStateException.class);
        assertThat(hasher.matches("Password!1", VALID_BCRYPT_HASH)).isTrue();
    }
}
