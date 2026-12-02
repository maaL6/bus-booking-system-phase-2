package com.example.busbooking.outbox;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Declares durable RabbitMQ topology for verification emails: main queue, per-message-TTL retry
 * delay queue looping back to the main exchange, and dead-letter queue (DLQ).
 */
@Configuration(proxyBeanMethods = false)
public class RabbitOutboxConfig {

    public static final String EXCHANGE = "busbooking.verification.exchange";
    public static final String QUEUE = "busbooking.verification.queue";
    public static final String ROUTING_KEY = "verification.email";

    public static final String RETRY_QUEUE = "busbooking.verification.retry.queue";
    public static final String RETRY_ROUTING_KEY = "verification.retry";

    public static final String DLX_EXCHANGE = "busbooking.verification.dlx";
    public static final String DLQ_QUEUE = "busbooking.verification.dlq";
    public static final String DLQ_ROUTING_KEY = "verification.dlq";

    @Bean
    @ConditionalOnProperty(name = {"app.outbox.relay.enabled", "app.worker.enabled"}, matchIfMissing = false)
    public Declarables verificationRabbitDeclarables() {
        DirectExchange exchange = new DirectExchange(EXCHANGE, true, false);
        DirectExchange dlx = new DirectExchange(DLX_EXCHANGE, true, false);

        Queue mainQueue = QueueBuilder.durable(QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey(DLQ_ROUTING_KEY)
                .build();
        Queue retryQueue = QueueBuilder.durable(RETRY_QUEUE)
                .deadLetterExchange(EXCHANGE)
                .deadLetterRoutingKey(ROUTING_KEY)
                .build();
        Queue dlq = QueueBuilder.durable(DLQ_QUEUE).build();

        Binding mainBinding = BindingBuilder.bind(mainQueue).to(exchange).with(ROUTING_KEY);
        Binding retryBinding = BindingBuilder.bind(retryQueue).to(exchange).with(RETRY_ROUTING_KEY);
        Binding dlqBinding = BindingBuilder.bind(dlq).to(dlx).with(DLQ_ROUTING_KEY);

        return new Declarables(exchange, dlx, mainQueue, retryQueue, dlq, mainBinding, retryBinding, dlqBinding);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
    static class OutboxSchedulingConfig {
    }
}
