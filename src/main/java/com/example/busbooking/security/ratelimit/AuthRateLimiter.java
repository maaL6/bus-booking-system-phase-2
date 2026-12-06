package com.example.busbooking.security.ratelimit;

/**
 * Fixed-window limiter for the auth endpoints, keyed on client address and endpoint path. A window
 * starts with the first request of a key and lasts {@code auth.rate-limit.window-seconds}; once the
 * endpoint's quota is used, requests are denied until it ends. Denied requests are not counted.
 */
public interface AuthRateLimiter {
    Decision consume(String remoteAddress, String path);

    record Decision(boolean allowed, long retryAfterSeconds) { }
}
