package com.example.busbooking.security.ratelimit;

import java.time.*;
import java.util.*;

/**
 * In-memory {@link AuthRateLimiter}: counts per JVM, so with N replicas the effective limit is N times
 * the quota. Used on its own when the application cache is disabled, and as the per-replica fallback of
 * {@link RedisAuthRateLimiter} while {@code redis-app} is unreachable.
 */
public final class AuthRequestRateLimiter implements AuthRateLimiter {
    private final AuthRateLimitProperties properties;
    private final Clock clock;
    // Insertion order is creation order: an expired window is removed before its key is put back.
    private final LinkedHashMap<Key, Window> windows = new LinkedHashMap<>();
    private Instant nextCleanup = Instant.MIN;

    public AuthRequestRateLimiter(AuthRateLimitProperties properties, Clock clock) {
        properties.validate();
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public synchronized Decision consume(String remoteAddress, String path) {
        int quota = properties.quota(path);
        if (quota == 0) { return new Decision(true, 0); }
        Instant now = clock.instant();
        if (!now.isBefore(nextCleanup)) {
            windows.values().removeIf(window -> !now.isBefore(window.endsAt));
            nextCleanup = now.plusSeconds(properties.getWindowSeconds());
        }
        Key key = new Key(Objects.requireNonNullElse(remoteAddress, "unknown"), path);
        Window window = windows.get(key);
        if (window != null && !now.isBefore(window.endsAt)) {
            windows.remove(key);
            window = null;
        }
        if (window == null) {
            if (windows.size() >= properties.getMaxKeys()) {
                windows.pollFirstEntry();
            }
            windows.put(key, new Window(now.plusSeconds(properties.getWindowSeconds())));
            return new Decision(true, 0);
        }
        if (window.count >= quota) { return new Decision(false, retryAfter(now, window.endsAt)); }
        window.count++;
        return new Decision(true, 0);
    }

    synchronized int trackedKeys() { return windows.size(); }

    private long retryAfter(Instant now, Instant end) {
        return Math.max(1, (Duration.between(now, end).toMillis() + 999) / 1000);
    }

    private record Key(String address, String path) { }
    private static final class Window {
        private final Instant endsAt;
        private int count = 1;
        private Window(Instant endsAt) { this.endsAt = endsAt; }
    }
}
