package com.example.busbooking.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.example.busbooking.gateway.error.GatewayErrorWriter;
import com.example.busbooking.gateway.jwt.RequireJwtGatewayFilterFactory;
import com.example.busbooking.gateway.ratelimit.EdgeRateLimitGatewayFilterFactory.Config;
import com.example.busbooking.gateway.ratelimit.EdgeRateLimitGatewayFilterFactory.FailOpenWarning;
import com.example.busbooking.gateway.ratelimit.EdgeRateLimitGatewayFilterFactory.KeyType;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class EdgeRateLimitGatewayFilterFactoryTest {

    static final GatewayErrorWriter ERRORS = new GatewayErrorWriter(JsonMapper.builder().build(), Clock.systemUTC());

    /** Records script calls and answers with {@link #reply}; its connection factory is never started. */
    static final class FakeRedis extends ReactiveStringRedisTemplate {
        final List<List<?>> keys = new ArrayList<>();
        final List<List<?>> args = new ArrayList<>();
        Flux<?> reply = Flux.error(new AssertionError("no reply scripted"));

        FakeRedis() {
            super(new LettuceConnectionFactory());
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Flux<T> execute(RedisScript<T> script, List<String> keys, List<?> args) {
            this.keys.add(keys);
            this.args.add(args);
            return (Flux<T>) reply;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    final RedisScript<List<Long>> script = (RedisScript) RedisScript.of("return {1, 0}", List.class);
    final FakeRedis redis = new FakeRedis();

    EdgeRateLimitGatewayFilterFactory factory(boolean enabled, Duration timeout) {
        return new EdgeRateLimitGatewayFilterFactory(ERRORS, enabled, timeout, Duration.ofSeconds(10),
                provider(redis), provider(script));
    }

    static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }

            @Override
            public T getObject() {
                return value;
            }
        };
    }

    static <T> ObjectProvider<T> unusable() {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                throw new AssertionError("Redis must not be used");
            }

            @Override
            public T getIfAvailable() {
                throw new AssertionError("Redis must not be used");
            }

            @Override
            public T getIfUnique() {
                throw new AssertionError("Redis must not be used");
            }

            @Override
            public T getObject() {
                throw new AssertionError("Redis must not be used");
            }
        };
    }

    static Config config(String routeId, KeyType key, int replenishRate, long burstCapacity, int requestedTokens) {
        Config config = new Config();
        config.setRouteId(routeId);
        config.setKey(key);
        config.setReplenishRate(replenishRate);
        config.setBurstCapacity(burstCapacity);
        config.setRequestedTokens(requestedTokens);
        return config;
    }

    static MockServerWebExchange exchange(String subject) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/bookings")
                .remoteAddress(new InetSocketAddress("203.0.113.7", 54321)));
        if (subject != null) {
            exchange.getAttributes().put(RequireJwtGatewayFilterFactory.SUBJECT_ATTRIBUTE, subject);
        }
        return exchange;
    }

    /** Runs the filter; returns whether the rest of the chain (the backend) was reached. */
    static boolean run(GatewayFilter filter, MockServerWebExchange exchange) {
        AtomicBoolean forwarded = new AtomicBoolean();
        GatewayFilterChain chain = ex -> Mono.fromRunnable(() -> forwarded.set(true));
        filter.filter(exchange, chain).block(Duration.ofSeconds(5));
        return forwarded.get();
    }

    void redisAnswers(long allowed, long tokensLeft) {
        redis.reply = Flux.just(List.of(allowed, tokensLeft));
    }

    @Test
    void userRouteWithoutSubjectFailsClosedWith401() {
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("booking-create", KeyType.USER, 1, 10, 2));
        MockServerWebExchange exchange = exchange(null);

        assertThat(run(filter, exchange)).isFalse();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(401);
        assertThat(exchange.getResponse().getHeaders().get("WWW-Authenticate")).containsExactly("Bearer");
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("\"error\":\"UNAUTHORIZED\"");
        assertThat(redis.keys).isEmpty();
    }

    @Test
    void ipRouteWithoutConnectionAddressFailsClosed() {
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("catalog-read", KeyType.IP, 20, 40, 1));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/trips"));

        assertThat(run(filter, exchange)).isFalse();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(400);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("\"error\":\"INVALID_REQUEST\"");
        assertThat(redis.keys).isEmpty();
    }

    @Test
    void disabledFilterNeverTouchesRedis() {
        EdgeRateLimitGatewayFilterFactory disabled = new EdgeRateLimitGatewayFilterFactory(ERRORS, false,
                Duration.ofMillis(50), Duration.ofSeconds(10), unusable(), unusable());
        GatewayFilter filter = disabled.apply(config("booking-create", KeyType.USER, 1, 10, 2));

        // Even a request without a subject passes: the switch turns the filter into a no-op.
        assertThat(run(filter, exchange(null))).isTrue();
        assertThat(run(filter, exchange("42"))).isTrue();
    }

    @Test
    void usesTheGatewayScriptWithPerRouteAndPerKeyRedisKeys() {
        redisAnswers(1, 8);
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("booking-create", KeyType.USER, 1, 10, 2));
        MockServerWebExchange exchange = exchange("42");

        assertThat(run(filter, exchange)).isTrue();
        // Same key layout as Spring Cloud Gateway's RedisRateLimiter; args: rate, capacity, now (Redis TIME), requested.
        assertThat(redis.keys).singleElement().isEqualTo(List.of("request_rate_limiter.{booking-create.42}.tokens",
                "request_rate_limiter.{booking-create.42}.timestamp"));
        assertThat(redis.args).singleElement().isEqualTo(List.of("1", "10", "", "2"));
        assertThat(exchange.getResponse().getHeaders().headerNames()).noneMatch(name -> name.startsWith("X-RateLimit"));
    }

    @Test
    void rejectionIs429WithRetryAfterAndNoBackendCall() {
        redisAnswers(0, 1);
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("booking-create", KeyType.USER, 1, 10, 2));
        MockServerWebExchange exchange = exchange("42");

        assertThat(run(filter, exchange)).isFalse();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(429);
        assertThat(exchange.getResponse().getHeaders().get("Retry-After")).containsExactly("2");
        assertThat(exchange.getResponse().getBodyAsString().block())
                .contains("\"error\":\"RATE_LIMITED\"", "\"message\":\"Too many requests; please try again later\"");
        assertThat(exchange.getResponse().getHeaders().headerNames()).noneMatch(name -> name.startsWith("X-RateLimit"));
    }

    @Test
    void retryAfterIsRequestedTokensOverReplenishRateRoundedUp() {
        assertThat(config("r", KeyType.IP, 20, 40, 1).retryAfterSeconds()).isEqualTo(1);
        assertThat(config("r", KeyType.IP, 1, 60, 12).retryAfterSeconds()).isEqualTo(12);
        assertThat(config("r", KeyType.IP, 2, 60, 3).retryAfterSeconds()).isEqualTo(2);
    }

    @Test
    void redisErrorFailsOpen(CapturedOutput output) {
        redis.reply = Flux.error(new IllegalStateException("boom secret-password 203.0.113.7"));
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("auth-login", KeyType.IP, 1, 60, 6));

        assertThat(run(filter, exchange(null))).isTrue();
        assertThat(output).contains("WARN").contains("route=auth-login").contains("IllegalStateException")
                .doesNotContain("secret-password").doesNotContain("203.0.113.7");
    }

    @Test
    void redisTimeoutFailsOpen() {
        redis.reply = Flux.never();
        GatewayFilter filter = factory(true, Duration.ofMillis(50)).apply(config("auth-login", KeyType.IP, 1, 60, 6));

        long started = System.nanoTime();
        assertThat(run(filter, exchange(null))).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
    }

    @Test
    void unexpectedRedisReplyUsesDegradedDecisionWithoutLeakingDetails(CapturedOutput output) {
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("booking-create", KeyType.USER, 1, 10, 2));
        redis.reply = Flux.just(List.of(1L));
        boolean degradedForwarded = run(filter, exchange("42"));
        assertThat(degradedForwarded).isTrue();
        assertThat(output).contains("fail-open", "route=booking-create", "IllegalStateException")
                .doesNotContain("request_rate_limiter", "unexpected rate limiter reply");

        redisAnswers(2, 8);
        var unknownDecision = exchange("42");
        assertThat(run(filter, unknownDecision)).isFalse();
        int unknownStatus = unknownDecision.getResponse().getStatusCode().value();
        assertThat(unknownStatus).isEqualTo(429);
        System.out.println("CLASSROOM_EVIDENCE redis_reply degraded_forwarded=%b unknown_decision_status=%d".formatted(
                degradedForwarded, unknownStatus));
    }

    @Test
    void invalidConfigurationIsRefused() {
        EdgeRateLimitGatewayFilterFactory factory = factory(true, Duration.ofSeconds(2));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config("r", null, 1, 10, 1)));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config("r", KeyType.IP, 0, 10, 1)));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config("r", KeyType.IP, 5, 4, 1)));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config("r", KeyType.IP, 1, 10, 0)));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config("r", KeyType.IP, 1, 10, 11)));
        assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config(null, KeyType.IP, 1, 10, 1)));
    }

    @Test
    void failOpenWarningIsLoggedAtMostOncePerIntervalWithASuppressedCount() {
        AtomicLong nanos = new AtomicLong(1_000);
        List<String> lines = new ArrayList<>();
        Consumer<String> sink = lines::add;
        FailOpenWarning warning = new FailOpenWarning(Duration.ofSeconds(10), nanos::get, sink, line -> { });

        for (int i = 0; i < 15; i++) {
            warning.record("auth-login", new IllegalStateException());
            nanos.addAndGet(Duration.ofMillis(100).toNanos());
        }
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst()).contains("route=auth-login", "cause=IllegalStateException", "suppressed=0");

        nanos.addAndGet(Duration.ofSeconds(10).toNanos());
        warning.record("catalog-read", new IllegalStateException());
        assertThat(lines).hasSize(2);
        assertThat(lines.get(1)).contains("route=catalog-read", "suppressed=14");
    }

    @Test
    void recoveryAfterAFailurePeriodIsLoggedOnceWithTheNumberOfFailOpenDecisions() {
        AtomicLong nanos = new AtomicLong(1_000);
        List<String> warnings = new ArrayList<>();
        List<String> infos = new ArrayList<>();
        FailOpenWarning warning = new FailOpenWarning(Duration.ofSeconds(10), nanos::get, warnings::add, infos::add);

        // Healthy calls before any failure log nothing.
        warning.recordSuccess();
        assertThat(infos).isEmpty();

        for (int i = 0; i < 7; i++) {
            warning.record("auth-login", new IllegalStateException());
        }
        warning.recordSuccess();
        warning.recordSuccess();
        assertThat(infos).singleElement().satisfies(line -> assertThat(line)
                .contains("Rate limiter Redis recovered", "failOpenDecisions=7"));

        // Flapping within the warning interval: the failure is suppressed and its end is not logged.
        nanos.addAndGet(Duration.ofSeconds(1).toNanos());
        warning.record("catalog-read", new IllegalStateException());
        warning.recordSuccess();
        assertThat(warnings).hasSize(1);
        assertThat(infos).hasSize(1);

        // A new outage after the interval is counted from zero and announced again.
        nanos.addAndGet(Duration.ofSeconds(10).toNanos());
        warning.record("catalog-read", new IllegalStateException());
        warning.record("catalog-read", new IllegalStateException());
        warning.recordSuccess();
        assertThat(warnings).hasSize(2);
        assertThat(infos).hasSize(2);
        assertThat(infos.get(1)).contains("failOpenDecisions=2");
    }

    @Test
    void successfulRedisCallAfterFailuresLogsRecovery(CapturedOutput output) {
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("auth-login", KeyType.IP, 1, 60, 6));
        redis.reply = Flux.error(new IllegalStateException("down"));
        run(filter, exchange(null));
        run(filter, exchange(null));
        redis.reply = Flux.just(List.of(1L, 50L));
        assertThat(run(filter, exchange(null))).isTrue();

        assertThat(output.getOut().lines().filter(line -> line.contains("Rate limiter Redis recovered")))
                .singleElement().satisfies(line -> assertThat(line).contains("INFO", "failOpenDecisions=2"));
    }

    @Test
    void nonPositiveRedisTimeoutIsRefusedAtStartup() {
        for (Duration timeout : List.of(Duration.ZERO, Duration.ofMillis(-5))) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> factory(true, timeout))
                    .withMessage("REDIS_EDGE_TIMEOUT_MS (spring.data.redis.timeout) must be a positive duration");
        }
    }

    @Test
    void ipv6ClientsAreKeyedByTheirSlash64() {
        redisAnswers(1, 50);
        GatewayFilter filter = factory(true, Duration.ofSeconds(2)).apply(config("auth-login", KeyType.IP, 1, 60, 6));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/auth/login")
                .remoteAddress(new InetSocketAddress("2001:db8:1:2:aaaa:bbbb:cccc:dddd", 54321)));

        assertThat(run(filter, exchange)).isTrue();
        assertThat(redis.keys).singleElement().isEqualTo(List.of(
                "request_rate_limiter.{auth-login.2001:db8:1:2::/64}.tokens",
                "request_rate_limiter.{auth-login.2001:db8:1:2::/64}.timestamp"));
    }
}
