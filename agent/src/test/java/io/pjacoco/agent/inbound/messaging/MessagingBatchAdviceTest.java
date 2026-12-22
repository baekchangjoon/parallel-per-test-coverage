package io.pjacoco.agent.inbound.messaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.inbound.messaging.MessagingAdviceTest.Record;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BSA: the test key of a batch listener call is decided from the headers of its records. */
class MessagingBatchAdviceTest {

    private static final long CLASS_ID = 42L;
    private static final String CLASS_NAME = "com/example/Listener";

    @TempDir Path dir;
    private Metrics metrics;
    private TestStoreRegistry registry;

    @BeforeEach
    void wire() {
        metrics = new Metrics();
        registry = new TestStoreRegistry(dir, new ExecWriter(), metrics, new AgentLog(),
                false, 100, () -> 0L, false);
        MessagingAdvice.registry = registry;
        MessagingAdvice.metrics = metrics;
        MessagingAdvice.testKeyHeader = "X-Test-Id";
    }

    @AfterEach
    void reset() {
        MessagingAdvice.registry = null;
        MessagingAdvice.metrics = null;
        MessagingAdvice.testKeyHeader = null;
        MessagingAdvice.deactivateBatch(null);
        CoverageContext.clear();
    }

    private static Record rec(String testId) {
        return new MessagingAdviceTest.Record().with("X-Test-Id", testId);
    }

    private static Record plain() {
        return new MessagingAdviceTest.Record();
    }

    /** What an instrumented listener body does: record a probe into the thread's active store. */
    private static void probe(int probeId) {
        TestStore store = CoverageContext.get();
        if (store != null) store.record(CLASS_ID, CLASS_NAME, probeId, 4);
    }

    private static boolean hit(TestStore store, int probeId) {
        return store.snapshot().containsKey(CLASS_ID) && store.snapshot().get(CLASS_ID).probes()[probeId];
    }

    @Test
    @DisplayName("BSA-REQ-002: a batch that names one test runs pinned to that test and restores after")
    void singleKeyBatchIsPinnedAndRestored() {
        registry.start("A", null, null);
        TestStore before = new TestStore("consumer", 0L, null);
        CoverageContext.set(before);

        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("A"), rec("A"), rec("A")));

        assertNotNull(state);
        assertSame(registry.peek("A"), CoverageContext.get());
        assertTrue(CoverageContext.isPinned());
        MessagingAdvice.deactivateBatch(state);
        assertSame(before, CoverageContext.get());
        assertFalse(CoverageContext.isPinned());
        assertEquals(0L, metrics.mixedBatches.get());
        assertEquals(0, registry.peek("A").sharedBatches());
    }

    @Test
    @DisplayName("BSA-REQ-003: a batch that names two tests is merged into both")
    void mixedBatchIsSharedByEveryNamedTest() {
        registry.start("A", null, null);
        registry.start("B", null, null);
        TestStore a = registry.peek("A");
        TestStore b = registry.peek("B");

        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("A"), rec("B"), rec("A")));

        assertNotNull(state);
        assertNotSame(a, CoverageContext.get());
        assertNotSame(b, CoverageContext.get());
        assertTrue(CoverageContext.isPinned(), "a tracer scope must not replace the shared store");
        probe(1);
        assertFalse(hit(a, 1), "merged when the call ends, not while it runs");
        MessagingAdvice.deactivateBatch(state);

        assertTrue(hit(a, 1));
        assertTrue(hit(b, 1));
        assertEquals(1, a.sharedBatches());
        assertEquals(1, b.sharedBatches());
        assertEquals(1L, metrics.mixedBatches.get());
        assertNull(CoverageContext.get());
        assertFalse(CoverageContext.isPinned());
    }

    @Test
    @DisplayName("BSA-REQ-004: a batch without the header leaves the consumer thread alone")
    void batchWithoutHeaderChangesNothing() {
        TestStore before = new TestStore("consumer", 0L, null);
        CoverageContext.set(before);
        assertNull(MessagingAdvice.activateBatch(Arrays.asList(plain(), plain())));
        assertSame(before, CoverageContext.get());
        assertFalse(CoverageContext.isPinned());
    }

    @Test
    @DisplayName("BSA-REQ-002: records without the header do not take part in the decision")
    void recordsWithoutHeaderAreIgnoredForTheDecision() {
        registry.start("A", null, null);
        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(plain(), rec("A"), plain()));
        assertSame(registry.peek("A"), CoverageContext.get());
        MessagingAdvice.deactivateBatch(state);
        assertEquals(0L, metrics.mixedBatches.get());
    }

    @Test
    @DisplayName("BSA-REQ-004: a batch naming only tests the registry refuses is blocked")
    void onlyUnregisteredKeysBlockTheCall() {
        TestStore before = new TestStore("consumer", 0L, null);
        CoverageContext.set(before);

        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("NeverStarted"), rec("AlsoNot")));

        assertNotNull(state);
        assertNull(CoverageContext.get());
        assertTrue(CoverageContext.isPinned(), "blocked: no store and no tracer override");
        MessagingAdvice.deactivateBatch(state);
        assertSame(before, CoverageContext.get());
        assertEquals(0L, metrics.mixedBatches.get());
    }

    @Test
    @DisplayName("BSA-REQ-003: a registered test shares a batch with an unregistered key")
    void registeredAndUnregisteredKeysShareTheBatchWithTheRegisteredTest() {
        registry.start("A", null, null);
        TestStore a = registry.peek("A");

        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("A"), rec("Finished")));
        assertNotSame(a, CoverageContext.get(), "two keys: a shared store, not A directly");
        probe(2);
        MessagingAdvice.deactivateBatch(state);

        assertTrue(hit(a, 2));
        assertEquals(1, a.sharedBatches());
        assertEquals(1L, metrics.mixedBatches.get());
        assertNull(registry.peek("Finished"), "strict mode: the unregistered key gets no store");
    }

    @Test
    @DisplayName("BSA-REQ-004: one unsafe key blocks the whole batch, registered tests included")
    void unsafeKeyBlocksTheWholeBatch() {
        registry.start("A", null, null);
        TestStore a = registry.peek("A");

        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("A"), rec("../escape")));

        assertNotNull(state);
        assertNull(CoverageContext.get());
        assertTrue(CoverageContext.isPinned());
        probe(1);
        MessagingAdvice.deactivateBatch(state);
        assertEquals(0, a.classCount(), "nothing of the call reaches the registered test");
        assertEquals(0, a.sharedBatches());
        assertEquals(1L, metrics.unsafeTestKeys.get());
        assertEquals(0L, metrics.mixedBatches.get());
    }

    @Test
    @DisplayName("BSA-REQ-005: a test stopped during a shared batch keeps what was recorded so far, once")
    void testStoppedDuringASharedBatch() throws Exception {
        registry.start("A", null, null);
        registry.start("B", null, null);
        TestStore a = registry.peek("A");
        TestStore b = registry.peek("B");

        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("A"), rec("B")));
        probe(0);                           // A's record is processed
        registry.stop("A", "passed");       // test A ends while the listener is still in the batch
        probe(3);                           // B's record is processed
        MessagingAdvice.deactivateBatch(state);

        ExecFileLoader onDisk = new ExecFileLoader();
        onDisk.load(dir.resolve("A.exec").toFile());
        boolean[] written = onDisk.getExecutionDataStore().get(CLASS_ID).getProbes();
        assertTrue(written[0], "A's exec has the coverage recorded before its stop");
        assertFalse(written[3]);
        assertTrue(new String(Files.readAllBytes(dir.resolve("A.json")), "UTF-8").contains("\"sharedBatches\":1"));
        assertEquals(1, a.sharedBatches(), "the listener exit does not count A again");
        assertFalse(hit(a, 3), "and does not merge into the closed store");
        assertTrue(hit(b, 0));
        assertTrue(hit(b, 3));
        assertEquals(1, b.sharedBatches());
    }

    @Test
    @DisplayName("BSA-REQ-006: a batch listener nested in a shared call changes nothing")
    void nestedBatchCallInsideASharedCallIsANoOp() {
        registry.start("A", null, null);
        registry.start("B", null, null);
        List<Record> batch = Arrays.asList(rec("A"), rec("B"));

        Object[] outer = MessagingAdvice.activateBatch(batch);
        TestStore shared = CoverageContext.get();
        Object[] inner = MessagingAdvice.activateBatch(batch);      // filtering adapter -> real adapter

        assertNull(inner);
        assertSame(shared, CoverageContext.get());
        MessagingAdvice.deactivateBatch(inner);
        assertSame(shared, CoverageContext.get());
        MessagingAdvice.deactivateBatch(outer);
        assertEquals(1L, metrics.mixedBatches.get());
        assertEquals(1, registry.peek("A").sharedBatches());

        // the marker is cleared: a later mixed batch on the same thread is shared again
        Object[] next = MessagingAdvice.activateBatch(batch);
        assertNotNull(next);
        MessagingAdvice.deactivateBatch(next);
        assertEquals(2L, metrics.mixedBatches.get());
    }

    @Test
    @DisplayName("BSA-REQ-003: the shared store is merged even when the listener throws")
    void exitAfterAListenerFailureStillMergesAndRestores() {
        registry.start("A", null, null);
        registry.start("B", null, null);
        Object[] state = MessagingAdvice.activateBatch(Arrays.asList(rec("A"), rec("B")));
        try {
            probe(1);
            throw new IllegalStateException("listener failed");
        } catch (IllegalStateException expected) {
            MessagingAdvice.deactivateBatch(state);     // what the exit advice does on a throwable
        }
        assertTrue(hit(registry.peek("A"), 1));
        assertTrue(hit(registry.peek("B"), 1));
        assertNull(CoverageContext.get());
    }

    @Test
    void emptyNullAndNonIterableBatchesChangeNothing() {
        assertNull(MessagingAdvice.activateBatch(Collections.emptyList()));
        assertNull(MessagingAdvice.activateBatch(null));
        assertNull(MessagingAdvice.activateBatch("not a batch"));
        List<Object> withNull = new ArrayList<Object>();
        withNull.add(null);
        assertNull(MessagingAdvice.activateBatch(withNull));
        assertNull(CoverageContext.get());
    }

    @Test
    void optionOffChangesNothing() {
        registry.start("A", null, null);
        MessagingAdvice.testKeyHeader = null;
        assertNull(MessagingAdvice.activateBatch(Arrays.asList(rec("A"))));
        assertNull(CoverageContext.get());
    }
}
