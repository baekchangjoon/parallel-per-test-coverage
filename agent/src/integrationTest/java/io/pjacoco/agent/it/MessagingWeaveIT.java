package io.pjacoco.agent.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.inbound.messaging.MessagingInboundActivator;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sample.messaging.MessagingListeners;
import sample.messaging.MessagingListeners.AmqpListener;
import sample.messaging.MessagingListeners.JmsListener;
import sample.messaging.MessagingListeners.KafkaListener;

/**
 * Issue #5: the messaging weave on real library types. Each listener records the {@link CoverageContext}
 * it sees inside {@code onMessage}; the woven advice must have selected the store named by the
 * {@code X-Test-Id} header and restored the thread's previous context afterwards. The listeners live in an
 * application package ({@code sample.messaging}) because the activator never weaves {@code io.pjacoco.*}.
 */
class MessagingWeaveIT {

    static final String HEADER = "X-Test-Id";
    static TestStoreRegistry registry;
    static final AtomicReference<String> seen = MessagingListeners.SEEN;

    @BeforeAll
    static void install() throws Exception {
        Path dir = Files.createTempDirectory("messaging-weave-it");
        registry = new TestStoreRegistry(dir, new ExecWriter(), new Metrics(), new AgentLog(),
                false, 100, System::currentTimeMillis, /*traceKeyAutoCreate*/ true);
        new MessagingInboundActivator(registry, new Metrics(), new AgentLog(), HEADER)
                .install(ByteBuddyAgent.install());
    }

    @AfterEach
    void clear() {
        CoverageContext.clear();
        seen.set(null);
    }

    private static javax.jms.Message jmsMessage(final String testId) {
        return (javax.jms.Message) Proxy.newProxyInstance(MessagingWeaveIT.class.getClassLoader(),
                new Class<?>[] {javax.jms.Message.class},
                (proxy, method, args) -> "getStringProperty".equals(method.getName()) && HEADER.equals(args[0])
                        ? testId : null);
    }

    @Test
    void jmsListenerRunsUnderTheHeaderTest() {
        registry.start("JmsIT#order", null, null);
        new JmsListener().onMessage(jmsMessage("JmsIT#order"));
        assertEquals("JmsIT#order", seen.get());
        assertNull(CoverageContext.get(), "consumer thread context restored");
    }

    @Test
    void kafkaListenerRunsUnderTheHeaderTestAndRestoresPrevious() {
        registry.start("KafkaIT#order", null, null);
        TestStore previous = registry.forCoverageKey("poller-trace");
        CoverageContext.set(previous);
        ConsumerRecord<String, String> rec = new ConsumerRecord<String, String>("orders", 0, 0L, "k", "v");
        rec.headers().add(HEADER, "KafkaIT#order".getBytes(StandardCharsets.UTF_8));
        new KafkaListener().onMessage(rec);
        assertEquals("KafkaIT#order", seen.get());
        assertSame(previous, CoverageContext.get());
    }

    @Test
    void amqpListenerRunsUnderTheHeaderTest() {
        registry.start("AmqpIT#order", null, null);
        org.springframework.amqp.core.MessageProperties props = new org.springframework.amqp.core.MessageProperties();
        props.setHeader(HEADER, "AmqpIT#order");
        new AmqpListener().onMessage(new org.springframework.amqp.core.Message(new byte[0], props));
        assertEquals("AmqpIT#order", seen.get());
    }

    @Test
    void messageWithoutTheHeaderKeepsTheCurrentContext() {
        TestStore previous = registry.forCoverageKey("trace-1");
        CoverageContext.set(previous);
        new KafkaListener().onMessage(new ConsumerRecord<String, String>("orders", 0, 1L, "k", "v"));
        assertEquals("trace-1", seen.get());
    }

    @Test
    void sessionAwareJmsListenerTwoArgsIsWoven() {
        registry.start("JmsIT#session", null, null);
        new MessagingListeners.SessionAwareJmsListener().onMessage(jmsMessage("JmsIT#session"), null);
        assertEquals("JmsIT#session", seen.get());
        assertNull(CoverageContext.get());
    }

    @Test
    void channelAwareAmqpListenerTwoArgsIsWoven() {
        registry.start("AmqpIT#channel", null, null);
        org.springframework.amqp.core.MessageProperties props = new org.springframework.amqp.core.MessageProperties();
        props.setHeader(HEADER, "AmqpIT#channel");
        new MessagingListeners.ChannelAwareAmqpListener()
                .onMessage(new org.springframework.amqp.core.Message(new byte[0], props), null);
        assertEquals("AmqpIT#channel", seen.get());
    }

    @Test
    void acknowledgingConsumerAwareKafkaListenerThreeArgsIsWoven() {
        registry.start("KafkaIT#ack", null, null);
        ConsumerRecord<String, String> rec = new ConsumerRecord<String, String>("orders", 0, 2L, "k", "v");
        rec.headers().add(HEADER, "KafkaIT#ack".getBytes(StandardCharsets.UTF_8));
        new MessagingListeners.AckConsumerKafkaListener().onMessage(rec, null, null);
        assertEquals("KafkaIT#ack", seen.get());
    }

    @Test
    void refusedHeaderKeyDoesNotRunUnderTheConsumerTraceAndIsRestored() {
        // strict registry: the message names a test that was never started (review of PR #6)
        TestStore previous = registry.forCoverageKey("consumer-trace");
        CoverageContext.set(previous);
        ConsumerRecord<String, String> rec = new ConsumerRecord<String, String>("orders", 0, 3L, "k", "v");
        rec.headers().add(HEADER, "NeverStartedIT#x".getBytes(StandardCharsets.UTF_8));
        new KafkaListener().onMessage(rec);
        assertNull(seen.get(), "no store inside the listener: not the consumer's trace store");
        assertSame(previous, CoverageContext.get(), "consumer thread context restored");
        assertNull(registry.peek("NeverStartedIT#x"));
    }

    // ---- batch listeners (BSA-REQ-001) ----------------------------------------------------------

    private static ConsumerRecord<String, String> kafkaRecord(String testId) {
        ConsumerRecord<String, String> rec = new ConsumerRecord<String, String>("orders", 0, 9L, "k", "v");
        if (testId != null) rec.headers().add(HEADER, testId.getBytes(StandardCharsets.UTF_8));
        return rec;
    }

    private static java.util.List<ConsumerRecord<String, String>> kafkaBatch(String... testIds) {
        java.util.List<ConsumerRecord<String, String>> batch =
                new java.util.ArrayList<ConsumerRecord<String, String>>();
        for (String id : testIds) batch.add(kafkaRecord(id));
        return batch;
    }

    private static java.util.List<org.springframework.amqp.core.Message> amqpBatch(String... testIds) {
        java.util.List<org.springframework.amqp.core.Message> batch =
                new java.util.ArrayList<org.springframework.amqp.core.Message>();
        for (String id : testIds) {
            org.springframework.amqp.core.MessageProperties props =
                    new org.springframework.amqp.core.MessageProperties();
            props.setHeader(HEADER, id);
            batch.add(new org.springframework.amqp.core.Message(new byte[0], props));
        }
        return batch;
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BSA-REQ-001: Kafka batch listener runs under the header test and restores")
    void kafkaBatchListenerRunsUnderTheHeaderTestAndRestoresPrevious() {
        registry.start("KafkaIT#batch", null, null);
        TestStore previous = registry.forCoverageKey("batch-poller-trace");
        CoverageContext.set(previous);
        new MessagingListeners.KafkaBatchListener().onMessage(kafkaBatch("KafkaIT#batch", "KafkaIT#batch"));
        assertEquals("KafkaIT#batch", seen.get());
        assertSame(previous, CoverageContext.get());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BSA-REQ-001: 2- and 3-argument Kafka batch listeners are woven")
    void kafkaBatchListenersWithAckAndConsumerAreWoven() {
        registry.start("KafkaIT#batch-ack", null, null);
        new MessagingListeners.KafkaBatchAckListener().onMessage(kafkaBatch("KafkaIT#batch-ack"),
                (org.springframework.kafka.support.Acknowledgment) null);
        assertEquals("KafkaIT#batch-ack", seen.get());
        seen.set(null);
        new MessagingListeners.KafkaBatchConsumerAwareListener()
                .onMessage(kafkaBatch("KafkaIT#batch-ack"), (org.apache.kafka.clients.consumer.Consumer<?, ?>) null);
        assertEquals("KafkaIT#batch-ack", seen.get());
        seen.set(null);
        new MessagingListeners.KafkaBatchAckConsumerAwareListener()
                .onMessage(kafkaBatch("KafkaIT#batch-ack"), null, null);
        assertEquals("KafkaIT#batch-ack", seen.get());
        assertNull(CoverageContext.get());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BSA-REQ-001: a Kafka listener taking ConsumerRecords is woven")
    void kafkaPollResultListenerIsWoven() {
        registry.start("KafkaIT#poll", null, null);
        java.util.Map<org.apache.kafka.common.TopicPartition, java.util.List<ConsumerRecord<String, String>>> byPartition =
                new java.util.HashMap<org.apache.kafka.common.TopicPartition, java.util.List<ConsumerRecord<String, String>>>();
        byPartition.put(new org.apache.kafka.common.TopicPartition("orders", 0), kafkaBatch("KafkaIT#poll"));
        new MessagingListeners.KafkaPollResultListener().onMessage(
                new org.apache.kafka.clients.consumer.ConsumerRecords<String, String>(byPartition), null, null);
        assertEquals("KafkaIT#poll", seen.get());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BSA-REQ-003: a Kafka batch naming two tests runs in a shared store merged into both")
    void kafkaMixedBatchIsSharedByBothTests() {
        registry.start("KafkaIT#mixA", null, null);
        registry.start("KafkaIT#mixB", null, null);
        new MessagingListeners.KafkaBatchListener().onMessage(kafkaBatch("KafkaIT#mixA", "KafkaIT#mixB"));
        assertEquals("_batch", seen.get(), "the call ran in the temporary shared store");
        assertEquals(1, registry.peek("KafkaIT#mixA").sharedBatches());
        assertEquals(1, registry.peek("KafkaIT#mixB").sharedBatches());
        assertNull(CoverageContext.get());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BSA-REQ-001: Spring AMQP batch listeners are woven")
    void amqpBatchListenersAreWoven() {
        registry.start("AmqpIT#batch", null, null);
        new MessagingListeners.AmqpBatchListener().onMessageBatch(amqpBatch("AmqpIT#batch", "AmqpIT#batch"));
        assertEquals("AmqpIT#batch", seen.get());
        seen.set(null);
        new MessagingListeners.ChannelAwareAmqpBatchListener().onMessageBatch(amqpBatch("AmqpIT#batch"), null);
        assertEquals("AmqpIT#batch", seen.get());
        assertNull(CoverageContext.get());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BSA-REQ-001: a List argument on a non-batch listener type is not a batch")
    void listArgumentOnANonBatchListenerIsNotWoven() {
        registry.start("KafkaIT#notbatch", null, null);
        new MessagingListeners.JmsListenerWithListOverload().onMessage(kafkaBatch("KafkaIT#notbatch"));
        assertNull(seen.get(), "no context was set for it");
    }
}
