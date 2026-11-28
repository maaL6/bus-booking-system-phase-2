package com.example.busbooking.gateway.ratelimit;

import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Lettuce options for the rate-limit Redis.
 *
 * <p>By default Lettuce queues every command issued while a connection it had is lost (until the
 * reconnect succeeds or the command times out, in an unbounded buffer). During a Redis outage each
 * rate-limited request would then wait the full {@code spring.data.redis.timeout} before failing
 * open, and the queue would grow with the load. With {@code REJECT_COMMANDS} a command fails at once
 * while the client knows it is disconnected, so the request fails open immediately; Lettuce still
 * reconnects in the background.
 *
 * <p>A {@link LettuceClientOptionsBuilderCustomizer} and not a
 * {@code LettuceClientConfigurationBuilderCustomizer}: Spring Boot builds the {@code ClientOptions}
 * itself (connect timeout from {@code spring.data.redis.connect-timeout}, command timeouts enabled)
 * and hands that builder to this customizer; setting whole new options on the configuration builder
 * would drop those settings.
 */
@Configuration(proxyBeanMethods = false)
public class EdgeRedisClientConfig {

    @Bean
    public LettuceClientOptionsBuilderCustomizer rejectCommandsWhileDisconnected() {
        return options -> options.disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS).autoReconnect(true);
    }
}
