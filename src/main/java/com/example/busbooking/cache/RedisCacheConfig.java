package com.example.busbooking.cache;

import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Configures the fail-open {@code redis-app} client: rejects commands immediately while disconnected
 * so requests bypass to PostgreSQL instead of queueing, and returns a no-op client when caching is disabled.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AppCacheProperties.class)
public class RedisCacheConfig {

    @Bean
    public LettuceClientOptionsBuilderCustomizer rejectAppCacheCommandsWhileDisconnected() {
        return options -> options.disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS).autoReconnect(true);
    }

    @Bean
    public AppCacheClient appCacheClient(
            AppCacheProperties properties,
            ObjectProvider<StringRedisTemplate> redisProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        if (!properties.isEnabled()) {
            return AppCacheClient.noop();
        }
        return new RedisAppCacheClient(
                redisProvider.getObject(),
                objectMapperProvider.getObject(),
                properties);
    }

    @Bean
    public MeterBinder appCacheMetrics(AppCacheClient client) {
        return registry -> Gauge.builder("busbooking.cache.circuit.state", client,
                        c -> c instanceof RedisAppCacheClient redisClient ? switch (redisClient.circuitState()) {
                            case CLOSED -> 0;
                            case HALF_OPEN -> 1;
                            case OPEN -> 2;
                        } : 0)
                .description("redis-app circuit breaker state: 0 closed, 1 half-open, 2 open")
                .register(registry);
    }
}
