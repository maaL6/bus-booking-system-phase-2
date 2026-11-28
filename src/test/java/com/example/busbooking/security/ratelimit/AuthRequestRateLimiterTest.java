package com.example.busbooking.security.ratelimit;

import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class AuthRequestRateLimiterTest {
    private static final String LOGIN = "/api/auth/login";

    @Test
    void enforcesQuotaPerIpAndEndpointAndResetsAtWindowBoundary() {
        var clock = new MutableClock();
        var props = new AuthRateLimitProperties();
        props.setLoginLimit(2);
        var limiter = new AuthRequestRateLimiter(props, clock);
        assertThat(limiter.consume("192.0.2.1", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("192.0.2.1", LOGIN).allowed()).isTrue();
        var denied = limiter.consume("192.0.2.1", LOGIN);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);
        assertThat(limiter.consume("192.0.2.2", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("192.0.2.1", "/api/auth/register").allowed()).isTrue();
        clock.advance(Duration.ofSeconds(59));
        assertThat(limiter.consume("192.0.2.1", LOGIN).retryAfterSeconds()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.consume("192.0.2.1", LOGIN).allowed()).isTrue();
    }

    @Test
    void fullTableEvictsTheOldestWindowInsteadOfRejectingNewKeys() {
        var props = new AuthRateLimitProperties();
        props.setMaxKeys(2);
        props.setLoginLimit(2);
        var clock = new MutableClock();
        var limiter = new AuthRequestRateLimiter(props, clock);
        assertThat(limiter.consume("ipA", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipA", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipA", LOGIN).allowed()).isFalse();
        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.consume("ipB", LOGIN).allowed()).isTrue();

        assertThat(limiter.consume("ipC", LOGIN).allowed()).isTrue();

        assertThat(limiter.consume("ipB", LOGIN).allowed()).isTrue();
        var bDenied = limiter.consume("ipB", LOGIN);
        assertThat(bDenied.allowed()).isFalse();
        assertThat(bDenied.retryAfterSeconds()).isEqualTo(60);
        assertThat(limiter.consume("ipA", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipA", LOGIN).allowed()).isTrue();
        var aDenied = limiter.consume("ipA", LOGIN);
        assertThat(aDenied.allowed()).isFalse();
        assertThat(aDenied.retryAfterSeconds()).isEqualTo(60);
    }

    @Test
    void evictionKeepsTheTableAtMaxKeys() {
        var props = new AuthRateLimitProperties();
        props.setMaxKeys(3);
        var limiter = new AuthRequestRateLimiter(props, new MutableClock());
        for (int i = 0; i < 20; i++) {
            assertThat(limiter.consume("ip" + i, LOGIN).allowed()).isTrue();
            assertThat(limiter.trackedKeys()).isEqualTo(Math.min(i + 1, 3));
        }
        assertThat(limiter.consume("ip0", "/api/auth/me").allowed()).isTrue();
        assertThat(limiter.trackedKeys()).isEqualTo(3);
    }

    @Test
    void aKeyAtItsQuotaStaysBlockedWhileItsWindowIsNotEvicted() {
        var props = new AuthRateLimitProperties();
        props.setMaxKeys(2);
        props.setLoginLimit(2);
        var clock = new MutableClock();
        var limiter = new AuthRequestRateLimiter(props, clock);
        assertThat(limiter.consume("ipOld", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipBlocked", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipBlocked", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipBlocked", LOGIN).allowed()).isFalse();
        clock.advance(Duration.ofSeconds(20));

        assertThat(limiter.consume("ipNew", LOGIN).allowed()).isTrue();

        var denied = limiter.consume("ipBlocked", LOGIN);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(40);
        clock.advance(Duration.ofSeconds(40));
        assertThat(limiter.consume("ipBlocked", LOGIN).allowed()).isTrue();
    }

    @Test
    void expiredWindowIsRecreatedAsTheNewestNotTheNextEvicted() {
        var props = new AuthRateLimitProperties();
        props.setMaxKeys(2);
        props.setLoginLimit(2);
        var clock = new MutableClock();
        var limiter = new AuthRequestRateLimiter(props, clock);
        assertThat(limiter.consume("ipX", LOGIN).allowed()).isTrue();
        clock.advance(Duration.ofSeconds(10));
        assertThat(limiter.consume("ipY", LOGIN).allowed()).isTrue();
        clock.advance(Duration.ofSeconds(50));
        assertThat(limiter.consume("ipX", LOGIN).allowed()).isTrue();

        assertThat(limiter.consume("ipZ", LOGIN).allowed()).isTrue();

        assertThat(limiter.consume("ipX", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipX", LOGIN).allowed()).isFalse();
        assertThat(limiter.consume("ipY", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipY", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("ipY", LOGIN).allowed()).isFalse();
    }

    @Test
    void concurrentRequestsNeverExceedTheQuota() throws Exception {
        var props = new AuthRateLimitProperties();
        props.setLoginLimit(5);
        var limiter = new AuthRequestRateLimiter(props, new MutableClock());
        var executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> requests = new ArrayList<>();
            for (int i = 0; i < 40; i++) { requests.add(() -> limiter.consume("same-ip", LOGIN).allowed()); }
            long allowed = 0;
            for (var future : executor.invokeAll(requests, 5, TimeUnit.SECONDS)) {
                if (future.get(1, TimeUnit.SECONDS)) { allowed++; }
            }
            assertThat(allowed).isEqualTo(5);
        } finally { executor.shutdownNow(); executor.awaitTermination(5, TimeUnit.SECONDS); }
    }

    @Test
    void rejectsInvalidConfigurationInsteadOfDisablingProtection() {
        var props = new AuthRateLimitProperties(); props.setLoginLimit(0);
        assertThatThrownBy(() -> new AuthRequestRateLimiter(props, new MutableClock())).isInstanceOf(IllegalStateException.class);
        props.setLoginLimit(2); props.setMaxKeys(0);
        assertThatThrownBy(() -> new AuthRequestRateLimiter(props, new MutableClock())).isInstanceOf(IllegalStateException.class);
        props.setMaxKeys(10); props.setWindowSeconds(-1);
        assertThatThrownBy(() -> new AuthRequestRateLimiter(props, new MutableClock())).isInstanceOf(IllegalStateException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-10-22T00:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
        void advance(Duration amount) { now = now.plus(amount); }
    }
}
