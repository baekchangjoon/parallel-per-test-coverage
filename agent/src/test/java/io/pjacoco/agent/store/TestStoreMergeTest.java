package io.pjacoco.agent.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** BSA: merging coverage collected elsewhere into a test store (mixed batches, scheduled runs). */
class TestStoreMergeTest {

    private static Map<Long, ClassProbes> snapshot(long classId, String name, boolean... probes) {
        Map<Long, ClassProbes> m = new LinkedHashMap<Long, ClassProbes>();
        m.put(classId, new ClassProbes(name, probes));
        return m;
    }

    @Test
    @DisplayName("BSA-REQ-003: merging into an empty store yields the snapshot")
    void mergeIntoEmptyStore() {
        TestStore store = new TestStore("T", 1L, null);
        store.mergeFrom(snapshot(7L, "com/example/A", true, false, true));
        Map<Long, ClassProbes> out = store.snapshot();
        assertEquals(1, out.size());
        assertEquals("com/example/A", out.get(7L).className());
        assertArrayEquals(new boolean[] {true, false, true}, out.get(7L).probes());
    }

    @Test
    @DisplayName("BSA-REQ-003: probes of a class the store already has are OR-ed")
    void overlappingClassIsOred() {
        TestStore store = new TestStore("T", 1L, null);
        store.record(7L, "com/example/A", 0, 3);
        store.mergeFrom(snapshot(7L, "com/example/A", false, false, true));
        assertArrayEquals(new boolean[] {true, false, true}, store.snapshot().get(7L).probes());
    }

    @Test
    void sameClassIdWithAnotherProbeCountIsSkipped() {
        TestStore store = new TestStore("T", 1L, null);
        store.record(7L, "com/example/A", 0, 3);
        store.mergeFrom(snapshot(7L, "com/example/A", true, true));
        assertArrayEquals(new boolean[] {true, false, false}, store.snapshot().get(7L).probes());
    }

    @Test
    void mergeCountsAsActivityAndStampsTheFirstProbe() {
        TestStore store = new TestStore("T", 1L, null);
        long before = store.writes();
        store.mergeFrom(snapshot(7L, "com/example/A", true));
        assertTrue(store.writes() > before, "the reaper must see a merge as activity");
        assertTrue(store.firstProbeAtMillis() > 0L);
        assertEquals(1, store.classCount());
    }

    @Test
    void emptyOrNullSnapshotChangesNothing() {
        TestStore store = new TestStore("T", 1L, null);
        store.mergeFrom(null);
        store.mergeFrom(Collections.<Long, ClassProbes>emptyMap());
        assertEquals(0, store.classCount());
        assertEquals(0L, store.writes());
        assertEquals(0L, store.firstProbeAtMillis());
    }

    @Test
    void mergedArraysAreCopiedNotShared() {
        boolean[] source = {true, false};
        TestStore store = new TestStore("T", 1L, null);
        store.mergeFrom(snapshot(7L, "com/example/A", source));
        source[1] = true;
        assertArrayEquals(new boolean[] {true, false}, store.snapshot().get(7L).probes());
    }

    @Test
    @DisplayName("BSA-REQ-005: a closing test absorbs a batch in progress exactly once")
    void absorbThenDetachDoesNotCountTwice() {
        TestStore test = new TestStore("T", 1L, null);
        TestStore batch = new TestStore("batch", 1L, null);
        test.attachLiveSource(batch);
        batch.record(7L, "com/example/A", 1, 2);

        test.absorbLiveSources();

        assertArrayEquals(new boolean[] {false, true}, test.snapshot().get(7L).probes());
        assertEquals(1, test.sharedBatches());
        assertFalse(test.detachLiveSource(batch), "already absorbed: the listener exit must not merge again");
        assertEquals(1, test.sharedBatches());
    }

    @Test
    void detachBeforeCloseHandsTheMergeToTheCaller() {
        TestStore test = new TestStore("T", 1L, null);
        TestStore batch = new TestStore("batch", 1L, null);
        test.attachLiveSource(batch);
        assertTrue(test.detachLiveSource(batch));
        assertFalse(test.detachLiveSource(batch), "detached once only");
        test.absorbLiveSources();
        assertEquals(0, test.sharedBatches());
        assertEquals(0, test.classCount());
    }

    @Test
    void attachAfterCloseIsIgnored() {
        TestStore test = new TestStore("T", 1L, null);
        test.absorbLiveSources();
        TestStore batch = new TestStore("batch", 1L, null);
        test.attachLiveSource(batch);
        assertFalse(test.detachLiveSource(batch));
    }

    @Test
    void scheduledFieldsDefaultToNothingMerged() {
        TestStore store = new TestStore("T", 1L, null);
        assertFalse(store.claimsScheduled());
        assertEquals(0, store.scheduledRuns());
        assertEquals(0, store.scheduledShapes());
        assertFalse(store.scheduledRunsTruncated());
        store.claimScheduled();
        store.scheduledMerge(3, 2, true);
        assertTrue(store.claimsScheduled());
        assertEquals(3, store.scheduledRuns());
        assertEquals(2, store.scheduledShapes());
        assertTrue(store.scheduledRunsTruncated());
    }
}
