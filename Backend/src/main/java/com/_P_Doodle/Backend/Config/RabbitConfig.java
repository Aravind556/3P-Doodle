package com._P_Doodle.Backend.Config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Topology for asynchronous whiteboard snapshot persistence.
 * Active only when app.rabbitmq.enabled=true; otherwise the in-process
 * snapshot writer saves directly to PostgreSQL.
 *
 * Messages that still fail after the listener's retries are dead-lettered to
 * whiteboard.snapshots.dlq instead of being lost or blocking the queue.
 */
@Configuration
@ConditionalOnProperty(prefix = "app.rabbitmq", name = "enabled", havingValue = "true")
public class RabbitConfig {

    public static final String EXCHANGE = "whiteboard.snapshots.exchange";
    public static final String QUEUE = "whiteboard.snapshots";
    public static final String ROUTING_KEY = "snapshot.save";
    public static final String DLX = "whiteboard.snapshots.dlx";
    public static final String DLQ = "whiteboard.snapshots.dlq";

    @Bean
    DirectExchange snapshotExchange() {
        return new DirectExchange(EXCHANGE, true, false);
    }

    @Bean
    DirectExchange snapshotDeadLetterExchange() {
        return new DirectExchange(DLX, true, false);
    }

    @Bean
    Queue snapshotQueue() {
        return QueueBuilder.durable(QUEUE)
                .withArgument("x-dead-letter-exchange", DLX)
                .withArgument("x-dead-letter-routing-key", DLQ)
                .build();
    }

    @Bean
    Queue snapshotDeadLetterQueue() {
        return QueueBuilder.durable(DLQ).build();
    }

    @Bean
    Binding snapshotBinding(Queue snapshotQueue, DirectExchange snapshotExchange) {
        return BindingBuilder.bind(snapshotQueue).to(snapshotExchange).with(ROUTING_KEY);
    }

    @Bean
    Binding snapshotDeadLetterBinding(Queue snapshotDeadLetterQueue, DirectExchange snapshotDeadLetterExchange) {
        return BindingBuilder.bind(snapshotDeadLetterQueue).to(snapshotDeadLetterExchange).with(DLQ);
    }
}
