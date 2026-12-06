package com.example.busbooking.security.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisAuthRateLimiterTest {
    private static final String LOGIN = "/api/auth/login";
    private static final Duration SKIP = Duration.ofSeconds(10);

    @Test
    void twoReplicasPointingAtOneRedisShareTheQuota() {
        var redis = new FakeRedis();
        var props = props(2);
        var replicaA = limiter(redis.template(), props, new AtomicLong());
        var replicaB = limiter(redis.template(), props, new AtomicLong());

        assertThat(replicaA.consume("192.0.2.1", LOGIN).allowed()).isTrue();
        assertThat(replicaB.consume("192.0.2.1", LOGIN).allowed()).isTrue();
        var denied = replicaA.consume("192.0.2.1", LOGIN);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);
        assertThat(replicaB.consume("192.0.2.1", LOGIN).allowed()).isFalse();
        // Separate keys per client and per endpoint, as in the in-memory limiter.
        assertThat(replicaB.consume("192.0.2.2", LOGIN).allowed()).isTrue();
        assertThat(replicaA.consume("192.0.2.1", "/api/auth/register").allowed()).isTrue();

        redis.advance(Duration.ofMillis(59_001));
        assertThat(replicaB.consume("192.0.2.1", LOGIN).retryAfterSeconds()).isEqualTo(1);
        redis.advance(Duration.ofMillis(999));
        assertThat(replicaA.consume("192.0.2.1", LOGIN).allowed()).isTrue();
    }

    @Test
    void everyCounterGetsTheWindowAsTtlAndTheKeyHoldsNoRawAddress() {
        var redis = new FakeRedis();
        var limiter = limiter(redis.template(), props(2), new AtomicLong());
        limiter.consume("192.0.2.77", LOGIN);
        limiter.consume("192.0.2.77", LOGIN);
        limiter.consume("192.0.2.77", LOGIN);

        assertThat(redis.expiresAt).hasSize(1);
        String key = redis.expiresAt.keySet().iterator().next();
        assertThat(key).startsWith("ratelimit:auth:v1:login:").doesNotContain("192.0.2.77");
        assertThat(key.substring("ratelimit:auth:v1:login:".length())).matches("[0-9a-f]{64}");
        assertThat(redis.expiresAt.get(key)).isEqualTo(60_000L);
        // The window and the quota are handed to the script, which sets the TTL atomically with the write.
        assertThat(redis.lastArgs).containsExactly("2", "60000");
        assertThat(RedisAuthRateLimiter.SCRIPT.getScriptAsString()).contains("'PX'").contains("PEXPIRE");
    }

    @Test
    void redisFailureFallsBackToTheInMemoryLimiterAndKeepsTheLimit() {
        var broken = brokenRedis();
        var nanos = new AtomicLong();
        var limiter = limiter(broken, props(2), nanos);

        assertThat(limiter.consume("192.0.2.9", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("192.0.2.9", LOGIN).allowed()).isTrue();
        var denied = limiter.consume("192.0.2.9", LOGIN);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);
        // One failed call is enough: Redis is skipped for the rest of the window, no 100 ms per request.
        verify(broken, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void redisIsRetriedAfterTheSkipWindowAndUsedAgainOnceItAnswers() {
        var redis = new FakeRedis();
        redis.failuresToInject = 1;
        var nanos = new AtomicLong();
        var limiter = limiter(redis.template(), props(2), nanos);

        assertThat(limiter.consume("192.0.2.5", LOGIN).allowed()).isTrue();
        assertThat(redis.expiresAt).isEmpty();
        nanos.addAndGet(SKIP.toNanos() - 1);
        assertThat(limiter.consume("192.0.2.5", LOGIN).allowed()).isTrue();
        assertThat(redis.expiresAt).isEmpty();
        nanos.addAndGet(1);
        assertThat(limiter.consume("192.0.2.5", LOGIN).allowed()).isTrue();
        assertThat(redis.expiresAt).hasSize(1);
    }

    @Test
    void malformedScriptReplyFallsBackInsteadOfAllowingEverything() {
        StringRedisTemplate odd = mock(StringRedisTemplate.class);
        when(odd.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(List.of());
        var limiter = limiter(odd, props(1), new AtomicLong());
        assertThat(limiter.consume("192.0.2.3", LOGIN).allowed()).isTrue();
        assertThat(limiter.consume("192.0.2.3", LOGIN).allowed()).isFalse();
    }

    @Test
    void unlimitedPathNeverTouchesRedis() {
        var broken = brokenRedis();
        var limiter = limiter(broken, props(1), new AtomicLong());
        assertThat(limiter.consume("192.0.2.3", "/api/auth/me").allowed()).isTrue();
        verifyNoInteractions(broken);
    }

    private static AuthRateLimitProperties props(int loginLimit) {
        var props = new AuthRateLimitProperties();
        props.setLoginLimit(loginLimit);
        return props;
    }

    private static RedisAuthRateLimiter limiter(StringRedisTemplate redis, AuthRateLimitProperties props,
            AtomicLong nanos) {
        var fallback = new AuthRequestRateLimiter(props, Clock.fixed(Instant.parse("2026-10-22T00:00:00Z"), ZoneOffset.UTC));
        return new RedisAuthRateLimiter(redis, props, fallback, SKIP, nanos::get);
    }

    private static StringRedisTemplate brokenRedis() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new QueryTimeoutException("Redis timed out"));
        return broken;
    }

    /** Java model of the Lua script over one shared keyspace with a controllable Redis clock. */
    private static final class FakeRedis {
        final Map<String, Long> counts = new HashMap<>();
        final Map<String, Long> deadlines = new HashMap<>();
        /** TTL in ms that the most recent write gave each key. */
        final Map<String, Long> expiresAt = new HashMap<>();
        List<String> lastArgs = List.of();
        int failuresToInject;
        long nowMs;

        void advance(Duration amount) { nowMs += amount.toMillis(); }

        StringRedisTemplate template() {
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            doAnswer(inv -> {
                if (failuresToInject > 0) {
                    failuresToInject--;
                    throw new QueryTimeoutException("Redis timed out");
                }
                List<String> keys = inv.getArgument(1);
                Object[] raw = Arrays.copyOfRange(inv.getArguments(), 2, inv.getArguments().length);
                if (raw.length == 1 && raw[0] instanceof Object[] nested) { raw = nested; }
                List<String> args = Arrays.stream(raw).map(String::valueOf).toList();
                lastArgs = args;
                return eval(keys.get(0), Long.parseLong(args.get(0)), Long.parseLong(args.get(1)));
            }).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
            return redis;
        }

        private synchronized List<Long> eval(String key, long quota, long windowMs) {
            Long deadline = deadlines.get(key);
            if (deadline != null && nowMs >= deadline) {
                counts.remove(key);
                deadlines.remove(key);
            }
            long count = counts.getOrDefault(key, 0L);
            if (count == 0) {
                counts.put(key, 1L);
                deadlines.put(key, nowMs + windowMs);
                expiresAt.put(key, windowMs);
                return List.of(1L, windowMs);
            }
            long ttl = deadlines.get(key) - nowMs;
            if (count >= quota) { return List.of(0L, ttl); }
            counts.put(key, count + 1);
            return List.of(1L, ttl);
        }
    }
}
