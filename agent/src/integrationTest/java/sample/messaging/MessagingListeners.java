package sample.messaging;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.store.TestStore;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/** Listener fixtures written the way an application writes them (issue #5 weave IT). */
public final class MessagingListeners {
    public static final AtomicReference<String> SEEN = new AtomicReference<String>();

    private MessagingListeners() {}

    static void capture() {
        TestStore s = CoverageContext.get();
        SEEN.set(s == null ? null : s.testId());
    }

    public static final class JmsListener implements javax.jms.MessageListener {
        @Override public void onMessage(javax.jms.Message message) { capture(); }
    }

    public static final class KafkaListener implements org.springframework.kafka.listener.MessageListener<String, String> {
        @Override public void onMessage(ConsumerRecord<String, String> data) { capture(); }
    }

    public static final class AmqpListener implements org.springframework.amqp.core.MessageListener {
        @Override public void onMessage(org.springframework.amqp.core.Message message) { capture(); }
    }

    // --- two- and three-argument listener shapes (review of PR #6) ---

    public static final class SessionAwareJmsListener
            implements org.springframework.jms.listener.SessionAwareMessageListener<javax.jms.Message> {
        @Override public void onMessage(javax.jms.Message message, javax.jms.Session session) { capture(); }
    }

    public static final class ChannelAwareAmqpListener
            implements org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener {
        @Override public void onMessage(org.springframework.amqp.core.Message message,
                                        com.rabbitmq.client.Channel channel) { capture(); }
    }

    public static final class AckConsumerKafkaListener
            implements org.springframework.kafka.listener.AcknowledgingConsumerAwareMessageListener<String, String> {
        @Override public void onMessage(ConsumerRecord<String, String> data,
                                        org.springframework.kafka.support.Acknowledgment ack,
                                        org.apache.kafka.clients.consumer.Consumer<?, ?> consumer) { capture(); }
    }

    // --- batch listener shapes (BSA-REQ-001) ---

    public static final class KafkaBatchListener
            implements org.springframework.kafka.listener.BatchMessageListener<String, String> {
        @Override public void onMessage(java.util.List<ConsumerRecord<String, String>> data) { capture(); }
    }

    public static final class KafkaBatchAckListener
            implements org.springframework.kafka.listener.BatchAcknowledgingMessageListener<String, String> {
        @Override public void onMessage(java.util.List<ConsumerRecord<String, String>> data,
                                        org.springframework.kafka.support.Acknowledgment ack) { capture(); }
    }

    public static final class KafkaBatchConsumerAwareListener
            implements org.springframework.kafka.listener.BatchConsumerAwareMessageListener<String, String> {
        @Override public void onMessage(java.util.List<ConsumerRecord<String, String>> data,
                                        org.apache.kafka.clients.consumer.Consumer<?, ?> consumer) { capture(); }
    }

    public static final class KafkaBatchAckConsumerAwareListener implements
            org.springframework.kafka.listener.BatchAcknowledgingConsumerAwareMessageListener<String, String> {
        @Override public void onMessage(java.util.List<ConsumerRecord<String, String>> data,
                                        org.springframework.kafka.support.Acknowledgment ack,
                                        org.apache.kafka.clients.consumer.Consumer<?, ?> consumer) { capture(); }
    }

    /** A batch listener that asks for the whole poll result ({@code wantsPollResult()}). */
    public static final class KafkaPollResultListener
            implements org.springframework.kafka.listener.BatchMessageListener<String, String> {
        @Override public void onMessage(java.util.List<ConsumerRecord<String, String>> data) { }
        @Override public boolean wantsPollResult() { return true; }
        @Override public void onMessage(org.apache.kafka.clients.consumer.ConsumerRecords<String, String> records,
                                        org.springframework.kafka.support.Acknowledgment ack,
                                        org.apache.kafka.clients.consumer.Consumer<String, String> consumer) {
            capture();
        }
    }

    public static final class AmqpBatchListener implements org.springframework.amqp.core.BatchMessageListener {
        @Override public void onMessageBatch(java.util.List<org.springframework.amqp.core.Message> messages) {
            capture();
        }
    }

    public static final class ChannelAwareAmqpBatchListener
            implements org.springframework.amqp.rabbit.listener.api.ChannelAwareBatchMessageListener {
        @Override public void onMessageBatch(java.util.List<org.springframework.amqp.core.Message> messages,
                                             com.rabbitmq.client.Channel channel) { capture(); }
    }

    /** Not a batch listener of any library: its {@code List} argument must not be treated as a batch. */
    public static final class JmsListenerWithListOverload implements javax.jms.MessageListener {
        @Override public void onMessage(javax.jms.Message message) { }
        public void onMessage(java.util.List<ConsumerRecord<String, String>> data) { capture(); }
    }
}
