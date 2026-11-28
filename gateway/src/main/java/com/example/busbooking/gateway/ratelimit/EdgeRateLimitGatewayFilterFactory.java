package com.example.busbooking.gateway.ratelimit;

import com.example.busbooking.gateway.error.GatewayErrorWriter;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.support.HasRouteId;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * {@code EdgeRateLimit=<key>, <replenishRate>, <burstCapacity>, <requestedTokens>}: a token bucket per
 * route and per key ({@code ip} or {@code user}, see {@link EdgeKeyResolvers}) kept in Redis.
 *
 * <p>The bucket is Spring Cloud Gateway's own: its {@code request_rate_limiter.lua} script (the
 * {@value RedisRateLimiter#REDIS_SCRIPT_NAME} bean), called with the same keys and arguments as
 * {@link RedisRateLimiter}. The filter calls the script itself instead of going through
 * {@code RedisRateLimiter.isAllowed}, because that method swallows every Redis error into an
 * ERROR log with a stack trace per request and cannot bound the wait.
 *
 * <ul>
 * <li>Allowed: the request continues; no {@code X-RateLimit-*} header is ever added.
 * <li>Refused: {@code 429 RATE_LIMITED} with {@code Retry-After: ceil(requestedTokens / replenishRate)}
 * through {@link GatewayErrorWriter}; the backend is not contacted.
 * <li>No key (no verified subject, no client address): refused, never counted in a shared bucket.
 * <li>Redis fails or does not answer within {@code spring.data.redis.timeout}: the request is allowed
 * (fail-open) and a WARN without key material or credentials is logged, at most once per
 * {@code gateway.rate-limit.failure-log-interval}.
 * <li>{@code gateway.rate-limit.enabled=false}: every request passes and Redis is never used.
 * </ul>
 */
@Component
public class EdgeRateLimitGatewayFilterFactory
        extends AbstractGatewayFilterFactory<EdgeRateLimitGatewayFilterFactory.Config> {

    public static final String ERROR = "RATE_LIMITED";
    public static final String MESSAGE = "Too many requests; please try again later";

    /** Which client a bucket belongs to. */
    public enum KeyType {
        /** The TCP peer address of the client connection. */
        IP,
        /** The subject verified by {@code RequireJwt}; the filter must come after it. */
        USER
    }

    private static final Logger log = LoggerFactory.getLogger(EdgeRateLimitGatewayFilterFactory.class);

    private final GatewayErrorWriter errors;
    private final boolean enabled;
    private final Duration timeout;
    private final ReactiveStringRedisTemplate redis;
    private final RedisScript<List<Long>> script;
    private final FailOpenWarning failOpen;

    @Autowired
    public EdgeRateLimitGatewayFilterFactory(GatewayErrorWriter errors,
            @Value("${gateway.rate-limit.enabled:true}") boolean enabled,
            @Value("${spring.data.redis.timeout:50ms}") Duration timeout,
            @Value("${gateway.rate-limit.failure-log-interval:10s}") Duration failureLogInterval,
            ObjectProvider<ReactiveStringRedisTemplate> redis,
            @Qualifier(RedisRateLimiter.REDIS_SCRIPT_NAME) ObjectProvider<RedisScript<List<Long>>> script) {
        super(Config.class);
        if (timeout.isZero() || timeout.isNegative()) {
            // A zero timeout would make every Redis call fail, silently turning the limiter off.
            throw new IllegalArgumentException(
                    "REDIS_EDGE_TIMEOUT_MS (spring.data.redis.timeout) must be a positive duration");
        }
        this.errors = errors;
        this.enabled = enabled;
        this.timeout = timeout;
        // Looked up only when enabled; creating the template never opens a connection.
        this.redis = enabled ? redis.getObject() : null;
        this.script = enabled ? script.getObject() : null;
        this.failOpen = new FailOpenWarning(failureLogInterval, System::nanoTime, log::warn, log::info);
    }

    @Override
    public List<String> shortcutFieldOrder() {
        return List.of("key", "replenishRate", "burstCapacity", "requestedTokens");
    }

    @Override
    public GatewayFilter apply(Config config) {
        config.validate();
        if (!enabled) {
            return (exchange, chain) -> chain.filter(exchange);
        }
        String routeId = config.getRouteId();
        KeyResolver resolver = config.getKey() == KeyType.IP ? EdgeKeyResolvers.IP : EdgeKeyResolvers.USER;
        // Script arguments as RedisRateLimiter passes them; the empty "now" makes the script use Redis TIME.
        List<String> args = List.of(String.valueOf(config.getReplenishRate()),
                String.valueOf(config.getBurstCapacity()), "", String.valueOf(config.getRequestedTokens()));
        String retryAfter = String.valueOf(config.retryAfterSeconds());

        return (exchange, chain) -> resolver.resolve(exchange)
                .flatMap(key -> isAllowed(routeId, key, args))
                .flatMap(allowed -> allowed ? chain.filter(exchange).thenReturn(true)
                        : tooManyRequests(exchange, retryAfter).thenReturn(false))
                // Empty only when no key could be resolved.
                .switchIfEmpty(Mono.defer(() -> refuseWithoutKey(exchange, config.getKey()).thenReturn(false)))
                .then();
    }

    /**
     * The key names of {@link RedisRateLimiter} (its {@code getKeys} is package-private): one pair per
     * route and key, hash-tagged so both land on the same Redis Cluster slot.
     */
    static List<String> redisKeys(String routeId, String key) {
        String prefix = "request_rate_limiter.{" + routeId + "." + key + "}.";
        return List.of(prefix + "tokens", prefix + "timestamp");
    }

    private Mono<Boolean> isAllowed(String routeId, String key, List<String> args) {
        // Spring Data Redis opens its shared Lettuce connection synchronously, under a lock, on the
        // subscribing thread. With Redis down or hung that would block the Netty event loop (and
        // serialize every request) for up to the connect timeout, out of reach of timeout() below.
        // Subscribing on boundedElastic keeps that wait off the event loop; once connected the call is
        // non-blocking and this is a single thread hop.
        return Mono.defer(() -> redis.execute(script, redisKeys(routeId, key), args).collectList())
                .subscribeOn(Schedulers.boundedElastic())
                .map(EdgeRateLimitGatewayFilterFactory::allowed)
                .doOnNext(allowed -> failOpen.recordSuccess())
                .timeout(timeout)
                .onErrorResume(ex -> {
                    failOpen.record(routeId, ex);
                    return Mono.just(true);
                });
    }

    /** The script answers {@code [allowed (1 or 0), tokens left]}. */
    private static boolean allowed(List<List<Long>> replies) {
        List<Long> reply = replies.stream().flatMap(List::stream).toList();
        if (reply.size() != 2) {
            throw new IllegalStateException("unexpected rate limiter reply");
        }
        return reply.getFirst() == 1L;
    }

    private Mono<Void> tooManyRequests(ServerWebExchange exchange, String retryAfter) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, retryAfter);
        return errors.write(exchange, 429, ERROR, MESSAGE, headers);
    }

    /** Fail closed: a request without a key is never counted in a shared bucket nor let through unlimited. */
    private Mono<Void> refuseWithoutKey(ServerWebExchange exchange, KeyType key) {
        if (key == KeyType.USER) {
            HttpHeaders challenge = new HttpHeaders();
            challenge.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return errors.write(exchange, 401, "UNAUTHORIZED", "Authentication is required", challenge);
        }
        return errors.write(exchange, 400, "INVALID_REQUEST", "Request cannot be processed");
    }

    /** Arguments of one {@code EdgeRateLimit} use; the route ID is set by Spring Cloud Gateway. */
    public static class Config implements HasRouteId {

        private static final Pattern ROUTE_ID = Pattern.compile("[a-z0-9-]{1,64}");

        private String routeId;
        private KeyType key;
        private int replenishRate;
        private long burstCapacity;
        private int requestedTokens = 1;

        @Override
        public void setRouteId(String routeId) {
            this.routeId = routeId;
        }

        @Override
        public String getRouteId() {
            return routeId;
        }

        public KeyType getKey() {
            return key;
        }

        public void setKey(KeyType key) {
            this.key = key;
        }

        public int getReplenishRate() {
            return replenishRate;
        }

        public void setReplenishRate(int replenishRate) {
            this.replenishRate = replenishRate;
        }

        public long getBurstCapacity() {
            return burstCapacity;
        }

        public void setBurstCapacity(long burstCapacity) {
            this.burstCapacity = burstCapacity;
        }

        public int getRequestedTokens() {
            return requestedTokens;
        }

        public void setRequestedTokens(int requestedTokens) {
            this.requestedTokens = requestedTokens;
        }

        /** {@code ceil(requestedTokens / replenishRate)}: seconds until a refused request can succeed. */
        public long retryAfterSeconds() {
            return (requestedTokens + (long) replenishRate - 1) / replenishRate;
        }

        void validate() {
            require(routeId != null && ROUTE_ID.matcher(routeId).matches(),
                    "EdgeRateLimit needs a route ID of lowercase letters, digits and '-'");
            require(key != null, "EdgeRateLimit needs a key: ip or user");
            require(replenishRate >= 1, "EdgeRateLimit replenishRate must be at least 1");
            require(burstCapacity >= replenishRate, "EdgeRateLimit burstCapacity must be at least replenishRate");
            require(requestedTokens >= 1 && requestedTokens <= burstCapacity,
                    "EdgeRateLimit requestedTokens must be between 1 and burstCapacity");
        }

        private void require(boolean condition, String message) {
            if (!condition) {
                throw new IllegalArgumentException(message + " (route " + routeId + ")");
            }
        }
    }

    /**
     * The fail-open warning, throttled: when Redis is down every request fails, and one line per
     * request would flood the log. Logs at most once per interval, with the number of failures
     * suppressed since the previous line; the end of an announced outage is logged once at INFO. Only
     * the route ID and exception class names are logged:
     * never the key (client address or user ID), Redis key names, host, or credentials.
     */
    static final class FailOpenWarning {

        private final long intervalNanos;
        private final LongSupplier nanoTime;
        private final Consumer<String> warnSink;
        private final Consumer<String> infoSink;
        /** Set by any failure, cleared by the next success: the only field a healthy call reads. */
        private volatile boolean failing;
        private boolean loggedOnce;
        private long lastLogged;
        private long suppressed;
        /** Fail-open decisions since the current outage began (the first failure after a success). */
        private long failOpenDecisions;
        /** A warning was logged for the current outage, so its end is logged too. */
        private boolean announced;

        FailOpenWarning(Duration interval, LongSupplier nanoTime, Consumer<String> warnSink,
                        Consumer<String> infoSink) {
            this.intervalNanos = interval.toNanos();
            this.nanoTime = nanoTime;
            this.warnSink = warnSink;
            this.infoSink = infoSink;
        }

        /**
         * Records a successful Redis call. Ends the current outage; if a warning announced it, logs one
         * INFO line with the number of requests let through without limit meanwhile. A Redis that
         * flaps faster than the warning interval therefore logs at most a warning and a recovery line
         * per interval.
         */
        void recordSuccess() {
            if (!failing) {
                return;
            }
            String line = null;
            synchronized (this) {
                if (!failing) {
                    return;
                }
                if (announced) {
                    line = "Rate limiter Redis recovered: failOpenDecisions=" + failOpenDecisions;
                }
                failing = false;
                announced = false;
                failOpenDecisions = 0;
            }
            if (line != null) {
                infoSink.accept(line);
            }
        }

        /** Records one failure; returns whether a line was logged for it. */
        boolean record(String routeId, Throwable cause) {
            String line;
            synchronized (this) {
                failing = true;
                failOpenDecisions++;
                long now = nanoTime.getAsLong();
                if (loggedOnce && now - lastLogged < intervalNanos) {
                    suppressed++;
                    return false;
                }
                loggedOnce = true;
                announced = true;
                lastLogged = now;
                line = "Rate limiter unavailable, request allowed without limit (fail-open): route=" + routeId
                        + " cause=" + describe(cause) + " suppressed=" + suppressed;
                suppressed = 0;
            }
            warnSink.accept(line);
            return true;
        }

        /** Class names only: exception messages may carry addresses or key names. */
        private static String describe(Throwable cause) {
            Throwable root = cause;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            String outer = cause.getClass().getSimpleName();
            return root == cause ? outer : outer + "/" + root.getClass().getSimpleName();
        }
    }
}
