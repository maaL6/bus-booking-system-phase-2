package com.example.busbooking.outbox;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RabbitOutboxConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RabbitOutboxConfig.class)
            .withBean(RabbitTemplate.class, RabbitOutboxConfigTest::confirmingTemplate);

    @Test
    void declaresTopologyWhenOnlyTheRelayRuns() {
        runner.withPropertyValues("app.outbox.relay.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(Declarables.class));
    }

    @Test
    void declaresTopologyWhenOnlyTheWorkerRuns() {
        runner.withPropertyValues("app.worker.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(Declarables.class));
    }

    @Test
    void declaresNothingOnAWebReplicaWithoutRelayOrWorker() {
        runner.run(context -> assertThat(context).doesNotHaveBean(Declarables.class));
        runner.withPropertyValues("app.outbox.relay.enabled=false", "app.worker.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(Declarables.class));
    }

    @Test
    void existingQueuesKeepTheirArgumentsSoABrokerAcceptsTheRedeclaration() {
        runner.withPropertyValues("app.worker.enabled=true").run(context -> {
            Map<String, Queue> queues = queues(context.getBean(Declarables.class));
            assertThat(queues.get(RabbitOutboxConfig.QUEUE).getArguments()).isEqualTo(Map.of(
                    "x-dead-letter-exchange", RabbitOutboxConfig.DLX_EXCHANGE,
                    "x-dead-letter-routing-key", RabbitOutboxConfig.DLQ_ROUTING_KEY));
            assertThat(queues.get(RabbitOutboxConfig.RETRY_QUEUE).getArguments()).isEqualTo(Map.of(
                    "x-dead-letter-exchange", RabbitOutboxConfig.EXCHANGE,
                    "x-dead-letter-routing-key", RabbitOutboxConfig.ROUTING_KEY));
            assertThat(queues.get(RabbitOutboxConfig.DLQ_QUEUE).getArguments()).isEmpty();
        });
    }

    @Test
    void slowRetryQueueIsANewQueueThatDeadLettersBackToTheMainQueue() {
        runner.withPropertyValues("app.worker.enabled=true").run(context -> {
            Declarables declarables = context.getBean(Declarables.class);
            Queue slow = queues(declarables).get(RabbitOutboxConfig.SLOW_RETRY_QUEUE);
            assertThat(slow.isDurable()).isTrue();
            assertThat(slow.getArguments()).isEqualTo(Map.of(
                    "x-dead-letter-exchange", RabbitOutboxConfig.EXCHANGE,
                    "x-dead-letter-routing-key", RabbitOutboxConfig.ROUTING_KEY));
            assertThat(declarables.getDeclarablesByType(org.springframework.amqp.core.Binding.class))
                    .anySatisfy(binding -> {
                        assertThat(binding.getDestination()).isEqualTo(RabbitOutboxConfig.SLOW_RETRY_QUEUE);
                        assertThat(binding.getExchange()).isEqualTo(RabbitOutboxConfig.EXCHANGE);
                        assertThat(binding.getRoutingKey()).isEqualTo(RabbitOutboxConfig.SLOW_RETRY_ROUTING_KEY);
                    });
        });
    }

    @Test
    void refusesToStartTheRelayWithoutPublisherConfirms() {
        new ApplicationContextRunner()
                .withUserConfiguration(RabbitOutboxConfig.class)
                .withBean(RabbitTemplate.class, () -> {
                    RabbitTemplate template = mock(RabbitTemplate.class);
                    when(template.getConnectionFactory()).thenReturn(mock(ConnectionFactory.class));
                    return template;
                })
                .withPropertyValues("app.outbox.relay.enabled=true")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("publisher-confirm-type"));
    }

    @Test
    void webReplicaCreatesNoPublisher() {
        runner.run(context -> assertThat(context).doesNotHaveBean(ConfirmedRabbitPublisher.class));
    }

    @Test
    void declaresQuorumQueuesWhenQuorumModeIsEnabled() {
        runner.withPropertyValues("app.worker.enabled=true", "app.rabbitmq.quorum-queues=true").run(context -> {
            Map<String, Queue> queues = queues(context.getBean(Declarables.class));
            assertThat(queues.keySet()).containsExactlyInAnyOrder(
                    RabbitOutboxConfig.QUORUM_QUEUE,
                    RabbitOutboxConfig.QUORUM_RETRY_QUEUE,
                    RabbitOutboxConfig.QUORUM_SLOW_RETRY_QUEUE,
                    RabbitOutboxConfig.QUORUM_DLQ_QUEUE);
            assertThat(queues.get(RabbitOutboxConfig.QUORUM_QUEUE).getArguments()).containsAllEntriesOf(Map.of(
                    "x-queue-type", "quorum",
                    "x-dead-letter-exchange", RabbitOutboxConfig.DLX_EXCHANGE,
                    "x-dead-letter-routing-key", RabbitOutboxConfig.QUORUM_DLQ_ROUTING_KEY,
                    "x-dead-letter-strategy", "at-least-once"));
            assertThat(queues.get(RabbitOutboxConfig.QUORUM_DLQ_QUEUE).getArguments())
                    .containsEntry("x-queue-type", "quorum");
        });
    }

    private static Map<String, Queue> queues(Declarables declarables) {
        return declarables.getDeclarablesByType(Queue.class).stream()
                .collect(java.util.stream.Collectors.toMap(Queue::getName, q -> q));
    }

    static RabbitTemplate confirmingTemplate() {
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        when(connectionFactory.isPublisherConfirms()).thenReturn(true);
        when(connectionFactory.isPublisherReturns()).thenReturn(true);
        RabbitTemplate template = mock(RabbitTemplate.class);
        when(template.getConnectionFactory()).thenReturn(connectionFactory);
        when(template.isMandatoryFor(any(Message.class))).thenReturn(true);
        return template;
    }
}
