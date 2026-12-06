package com.example.busbooking.security.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * {@link AuthRateLimiter} whose counters live in {@code redis-app}, so all backend replicas share one
 * quota per client and endpoint. Same fixed-window semantics as {@link AuthRequestRateLimiter}; the
 * window is timed by Redis ({@code PX}), not by the replica clocks.
 *
 * <p>Fail-safe, never fail-open: any Redis error, timeout ({@code spring.data.redis.timeout}) or odd
 * reply makes this request, and every request for the next {@code skipDuration}, use the in-memory
 * limiter of this replica. The limit therefore always holds, but per replica while Redis is out; the
 * in-memory counts start from zero when the fallback begins. Only one Redis call per skip window can
 * pay the timeout, so a dead Redis does not add latency to every auth request.
 *
 * <p>{@code redis-app} runs with {@code allkeys-lru} and 128 MB: under memory pressure Redis may evict a
 * counter before its window ends, which gives that client a fresh quota. Acceptable for this layer,
 * which is defence in depth behind the gateway limiter.
 */
public final class RedisAuthRateLimiter implements AuthRateLimiter {
    private static final Logger log = LoggerFactory.getLogger(RedisAuthRateLimiter.class);
    static final String KEY_PREFIX = "ratelimit:auth:v1:";

    /**
     * KEYS[1] counter, ARGV[1] quota, ARGV[2] window in ms. Returns {allowed (1/0), remaining window ms}.
     * Check, count and expiry run atomically, so two replicas cannot both admit the last request, and
     * every write leaves the key with a TTL (a key found without one is given the window).
     */
    static final RedisScript<List> SCRIPT = RedisScript.of("""
            local count = tonumber(redis.call('GET', KEYS[1]) or '0') or 0
            local quota = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            if count < 1 then
              redis.call('SET', KEYS[1], 1, 'PX', window)
              return {1, window}
            end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl < 0 then
              redis.call('PEXPIRE', KEYS[1], window)
              ttl = window
            end
            if count >= quota then
              return {0, ttl}
            end
            redis.call('INCR', KEYS[1])
            return {1, ttl}
            """, List.class);

    private final StringRedisTemplate redis;
    private final AuthRateLimitProperties properties;
    private final AuthRequestRateLimiter fallback;
    private final long skipNanos;
    private final LongSupplier nanoTime;
    private volatile boolean degraded;
    private volatile long skipUntilNanos;

    public RedisAuthRateLimiter(StringRedisTemplate redis, AuthRateLimitProperties properties,
            AuthRequestRateLimiter fallback, Duration skipDuration, LongSupplier nanoTime) {
        properties.validate();
        this.redis = Objects.requireNonNull(redis, "redis");
        this.properties = properties;
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.skipNanos = skipDuration.toNanos();
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    @Override
    public Decision consume(String remoteAddress, String path) {
        int quota = properties.quota(path);
        if (quota == 0) { return new Decision(true, 0); }
        long now = nanoTime.getAsLong();
        if (degraded && now - skipUntilNanos < 0) {
            return fallback.consume(remoteAddress, path);
        }
        try {
            Decision decision = consumeInRedis(key(remoteAddress, path), quota);
            if (degraded) {
                degraded = false;
                log.info("Auth rate limiter Redis recovered: counting shared across replicas again");
            }
            return decision;
        } catch (RuntimeException error) {
            skipUntilNanos = now + skipNanos;
            degraded = true;
            // Never log the key or the address: only the exception class names.
            log.warn("Auth rate limiter Redis unavailable, counting in memory per replica: cause={}", describe(error));
            return fallback.consume(remoteAddress, path);
        }
    }

    private Decision consumeInRedis(String key, int quota) {
        long windowMs = properties.getWindowSeconds() * 1000;
        List<?> reply = redis.execute(SCRIPT, List.of(key), Integer.toString(quota), Long.toString(windowMs));
        if (reply == null || reply.size() != 2
                || !(reply.get(0) instanceof Number allowed) || !(reply.get(1) instanceof Number ttlMs)) {
            throw new IllegalStateException("Unexpected rate limit script reply");
        }
        if (allowed.longValue() == 1) { return new Decision(true, 0); }
        return new Decision(false, Math.max(1, (ttlMs.longValue() + 999) / 1000));
    }

    /** Endpoint name plus SHA-256 of the client address: no raw IP in Redis, bounded key length. */
    static String key(String remoteAddress, String path) {
        String address = Objects.requireNonNullElse(remoteAddress, "unknown");
        String endpoint = path.substring(path.lastIndexOf('/') + 1);
        return KEY_PREFIX + endpoint + ":" + sha256(address);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String describe(Throwable cause) {
        Throwable root = cause;
        while (root.getCause() != null && root.getCause() != root) { root = root.getCause(); }
        String outer = cause.getClass().getSimpleName();
        return root == cause ? outer : outer + "/" + root.getClass().getSimpleName();
    }
}
