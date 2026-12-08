package com.example.busbooking.outbox;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Duration;

/**
 * Declares durable RabbitMQ topology for verification emails: main queue, two per-message-TTL retry
 * delay queues (fast and slow tier) looping back to the main exchange, and dead-letter queue (DLQ).
 *
 * <p>Everything here exists only where the relay or the worker runs: a web replica with neither never
 * creates a {@link ConfirmedRabbitPublisher} or declarables and so never opens a broker connection.
 * Each retry queue carries a single delay (set per message by the worker) because RabbitMQ only expires
 * messages at the head of a queue. Do not change the arguments of an existing queue: a broker that
 * already has it rejects the redeclaration (PRECONDITION_FAILED); add a new queue instead.
 */
@Configuration(proxyBeanMethods = false)
public class RabbitOutboxConfig {

    public static final String EXCHANGE = "busbooking.verification.exchange";
    public static final String QUEUE = "busbooking.verification.queue";
    public static final String ROUTING_KEY = "verification.email";

    public static final String RETRY_QUEUE = "busbooking.verification.retry.queue";
    public static final String RETRY_ROUTING_KEY = "verification.retry";

    public static final String SLOW_RETRY_QUEUE = "busbooking.verification.retry.slow.queue";
    public static final String SLOW_RETRY_ROUTING_KEY = "verification.retry.slow";

    public static final String DLX_EXCHANGE = "busbooking.verification.dlx";
    public static final String DLQ_QUEUE = "busbooking.verification.dlq";
    public static final String DLQ_ROUTING_KEY = "verification.dlq";

    static final String RELAY_OR_WORKER = "${app.outbox.relay.enabled:false} or ${app.worker.enabled:false}";

    @Bean
    @ConditionalOnExpression(RELAY_OR_WORKER)
    public ConfirmedRabbitPublisher confirmedRabbitPublisher(
            RabbitTemplate rabbitTemplate,
            @Value("${app.outbox.publish-confirm-timeout-ms:5000}") long confirmTimeoutMs) {
        ConfirmedRabbitPublisher.requireConfirmsAndReturns(rabbitTemplate);
        return new ConfirmedRabbitPublisher(rabbitTemplate, Duration.ofMillis(confirmTimeoutMs));
    }

    @Bean
    @ConditionalOnExpression(RELAY_OR_WORKER)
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
        // Slow tier, added after the first release: same shape as the fast retry queue.
        Queue slowRetryQueue = QueueBuilder.durable(SLOW_RETRY_QUEUE)
                .deadLetterExchange(EXCHANGE)
                .deadLetterRoutingKey(ROUTING_KEY)
                .build();
        Queue dlq = QueueBuilder.durable(DLQ_QUEUE).build();

        Binding mainBinding = BindingBuilder.bind(mainQueue).to(exchange).with(ROUTING_KEY);
        Binding retryBinding = BindingBuilder.bind(retryQueue).to(exchange).with(RETRY_ROUTING_KEY);
        Binding slowRetryBinding = BindingBuilder.bind(slowRetryQueue).to(exchange).with(SLOW_RETRY_ROUTING_KEY);
        Binding dlqBinding = BindingBuilder.bind(dlq).to(dlx).with(DLQ_ROUTING_KEY);

        return new Declarables(exchange, dlx, mainQueue, retryQueue, slowRetryQueue, dlq,
                mainBinding, retryBinding, slowRetryBinding, dlqBinding);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
    static class OutboxSchedulingConfig {
    }
}
