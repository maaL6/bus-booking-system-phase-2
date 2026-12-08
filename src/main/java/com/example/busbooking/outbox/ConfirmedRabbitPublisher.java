package com.example.busbooking.outbox;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes a message and waits until the broker has taken responsibility for it: a positive
 * publisher confirm and no {@code basic.return}. Anything else (nack, unroutable message, missing
 * exchange, confirm timeout, connection failure) is thrown, so callers never treat a message that may
 * have been dropped as delivered.
 *
 * <p>Requires {@code spring.rabbitmq.publisher-confirm-type=correlated},
 * {@code spring.rabbitmq.publisher-returns=true} and {@code spring.rabbitmq.template.mandatory=true};
 * {@link #requireConfirmsAndReturns(RabbitTemplate)} checks them at startup.
 */
public class ConfirmedRabbitPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final long confirmTimeoutMs;

    public ConfirmedRabbitPublisher(RabbitTemplate rabbitTemplate, Duration confirmTimeout) {
        this.rabbitTemplate = Objects.requireNonNull(rabbitTemplate, "rabbitTemplate");
        Objects.requireNonNull(confirmTimeout, "confirmTimeout");
        if (confirmTimeout.isNegative() || confirmTimeout.isZero()) {
            throw new IllegalArgumentException("confirmTimeout must be positive");
        }
        this.confirmTimeoutMs = confirmTimeout.toMillis();
    }

    /** The longest a single {@link #publish} waits for the broker's confirm. */
    public Duration confirmTimeout() {
        return Duration.ofMillis(confirmTimeoutMs);
    }

    /**
     * Sends {@code message} and returns only once the broker confirmed it and did not return it.
     *
     * @throws PublishNotConfirmedException on nack, return, confirm timeout or interruption
     * @throws AmqpException when the send itself fails (connection refused, channel closed...)
     */
    public void publish(String exchange, String routingKey, Message message) {
        // A fresh random id: the template uses it to attach a basic.return to this publish.
        CorrelationData correlation = new CorrelationData();
        rabbitTemplate.send(exchange, routingKey, message, correlation);
        CorrelationData.Confirm confirm;
        try {
            confirm = correlation.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            throw new PublishNotConfirmedException("No publisher confirm within " + confirmTimeoutMs + " ms");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new PublishNotConfirmedException("Interrupted while waiting for publisher confirm");
        } catch (java.util.concurrent.ExecutionException unexpected) {
            throw new PublishNotConfirmedException("Publisher confirm failed");
        }
        if (!confirm.ack()) {
            // The reason is a broker/channel text (e.g. "channel closed: NOT_FOUND - no exchange"); no payload.
            throw new PublishNotConfirmedException("Broker nacked publish: " + confirm.reason());
        }
        // Spring AMQP populates the returned message before completing the confirm future.
        ReturnedMessage returned = correlation.getReturned();
        if (returned != null) {
            throw new PublishNotConfirmedException("Message returned as unroutable: replyCode="
                    + returned.getReplyCode() + " replyText=" + returned.getReplyText());
        }
    }

    /**
     * Fails fast when the template cannot report confirms or returns; without them every publish would
     * time out (no confirm) or an unroutable message would be confirmed and silently dropped.
     */
    static void requireConfirmsAndReturns(RabbitTemplate rabbitTemplate) {
        ConnectionFactory connectionFactory = rabbitTemplate.getConnectionFactory();
        boolean confirms = connectionFactory != null && connectionFactory.isPublisherConfirms();
        boolean returns = connectionFactory != null && connectionFactory.isPublisherReturns();
        boolean mandatory = Boolean.TRUE.equals(rabbitTemplate.isMandatoryFor(new Message(new byte[0])));
        if (!confirms || !returns || !mandatory) {
            throw new IllegalStateException("The outbox relay and worker need spring.rabbitmq.publisher-confirm-type="
                    + "correlated, spring.rabbitmq.publisher-returns=true and spring.rabbitmq.template.mandatory=true"
                    + " (confirms=" + confirms + ", returns=" + returns + ", mandatory=" + mandatory + ")");
        }
    }

    /** The broker did not take responsibility for a message; the caller must keep its own copy. */
    public static class PublishNotConfirmedException extends AmqpException {
        public PublishNotConfirmedException(String message) {
            super(message);
        }
    }
}
