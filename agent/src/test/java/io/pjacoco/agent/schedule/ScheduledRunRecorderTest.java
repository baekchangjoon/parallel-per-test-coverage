package io.pjacoco.agent.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BSA: capturing scheduled executions — context rules, shapes, the interval index, limits, races. */
class ScheduledRunRecorderTest {

    private static final long CLASS_ID = 77L;
    private static final String CLASS_NAME = "com/example/Job";
    private static final String JOB = "com.example.Job#tick";

    @TempDir Path out;
    private final AtomicLong now = new AtomicLong(1000L);
    private Metrics metrics;
    private TestStoreRegistry registry;

    @BeforeEach
    void wire() {
        metrics = new Metrics();
        registry = new TestStoreRegistry(out, new ExecWriter(), metrics, new AgentLog(),
                false, 100, now::get, true);
    }

    @AfterEach
    void reset() {
        CoverageContext.clear();
    }

    private ScheduledRunRecorder recorder() {
        return recorder(1000L, 1024, 65536, 125000, 8);
    }

    private ScheduledRunRecorder recorder(long gap, int maxShapes, int maxIntervals, int segmentLines,
                                          int maxSegments) {
        return new ScheduledRunRecorder(out, new ExecWriter(), metrics, new AgentLog(), now::get, gap,
                false, registry, "jvm1", maxShapes, maxIntervals, segmentLines, maxSegments);
    }

    /** One execution of {@code job} from {@code start} to {@code end} that hits {@code probes}. */
    private void run(ScheduledRunRecorder r, String job, long start, long end, int... probes) {
        now.set(start);
        ScheduledRunRecorder.Run run = r.begin(job);
        assertNotNull(run);
        for (int probe : probes) CoverageContext.get().record(CLASS_ID, CLASS_NAME, probe, 8);
        now.set(end);
        r.end(run);
    }

    private List<Path> files(String glob) throws Exception {
        List<Path> found = new ArrayList<Path>();
        Path dir = out.resolve(ScheduledRunRecorder.DIR);
        if (!Files.isDirectory(dir)) return found;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) found.add(p);
        }
        Collections.sort(found);
        return found;
    }

    private List<String> indexLines() throws Exception {
        List<String> lines = new ArrayList<String>();
        for (Path p : files("runs-*.tsv")) lines.addAll(Files.readAllLines(p, StandardCharsets.UTF_8));
        return lines;
    }

    private static boolean[] probesOf(Path exec) throws Exception {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(exec.toFile());
        ExecutionData data = loader.getExecutionDataStore().get(CLASS_ID);
        return data == null ? null : data.getProbes();
    }

    // ---- context rules (BSA-REQ-011, 012) ------------------------------------------------------

    @Test
    @DisplayName("BSA-REQ-011: with no context the run gets its own pinned store and clears it at the end")
    void noContextPinsARunStoreAndClearsIt() {
        ScheduledRunRecorder r = recorder();
        ScheduledRunRecorder.Run run = r.begin(JOB);
        assertNotNull(run);
        assertSame(run.store(), CoverageContext.get());
        assertTrue(CoverageContext.isPinned());
        assertEquals(1, r.inFlightCount());
        r.end(run);
        assertNull(CoverageContext.get());
        assertFalse(CoverageContext.isPinned());
        assertEquals(0, r.inFlightCount());
    }

    @Test
    @DisplayName("BSA-REQ-011: a test's own context is left alone")
    void aTestContextIsNotTakenOver() {
        registry.start("T", null, null);
        TestStore test = registry.peek("T");
        CoverageContext.set(test);
        ScheduledRunRecorder r = recorder();
        assertNull(r.begin(JOB));
        assertSame(test, CoverageContext.get());
        assertEquals(0, r.inFlightCount());
    }

    @Test
    @DisplayName("BSA-REQ-011: a pinned or blocked context is left alone")
    void pinnedAndBlockedContextsAreNotTakenOver() {
        registry.start("T", null, null);
        ScheduledRunRecorder r = recorder();
        CoverageContext.setPinned(registry.peek("T"));
        assertNull(r.begin(JOB));
        CoverageContext.setBlocked();
        assertNull(r.begin(JOB));
        assertTrue(CoverageContext.isPinned());
    }

    @Test
    @DisplayName("BSA-REQ-011: a tracer store that already has coverage is taken over and restored")
    void aTracerStoreWithCoverageIsTakenOverAndRestored() {
        TestStore trace = registry.forCoverageKey("trace-1", "trace");
        trace.record(1L, "org/framework/Wrapper", 0, 1);
        CoverageContext.set(trace);
        ScheduledRunRecorder r = recorder();

        ScheduledRunRecorder.Run run = r.begin(JOB);

        assertNotNull(run);
        assertSame(run.store(), CoverageContext.get());
        r.end(run);
        assertSame(trace, CoverageContext.get(), "the tracer scope gets its store back");
        assertFalse(CoverageContext.isPinned());
        assertSame(trace, registry.peek("trace-1"), "a store with coverage stays registered");
    }

    @Test
    @DisplayName("BSA-REQ-012: an empty tracer store is removed from the registry when a run takes over")
    void anEmptyTracerStoreIsDiscarded() {
        TestStore trace = registry.forCoverageKey("trace-2", "trace");
        CoverageContext.set(trace);
        ScheduledRunRecorder r = recorder();

        ScheduledRunRecorder.Run run = r.begin(JOB);

        assertNotNull(run);
        assertNull(registry.peek("trace-2"), "no empty store left to idle for 40 s");
        r.end(run);
        assertNull(CoverageContext.get());
    }

    @Test
    @DisplayName("BSA-REQ-011: a request's tracer store (another key source too) is not taken over")
    void aRequestTraceStoreIsNotTakenOver() {
        TestStore request = registry.forCoverageKey("trace-3", "otel");
        registry.forCoverageKey("trace-3", "trace");
        CoverageContext.set(request);
        assertNull(recorder().begin(JOB));
        assertSame(request, CoverageContext.get());
    }

    @Test
    @DisplayName("BSA-REQ-012: a run store never counts as an active test")
    void runStoresAreNotInTheRegistry() {
        ScheduledRunRecorder r = recorder();
        ScheduledRunRecorder.Run run = r.begin(JOB);
        CoverageContext.get().record(CLASS_ID, CLASS_NAME, 0, 8);
        assertTrue(registry.activeSnapshot().isEmpty());
        assertFalse(registry.hasActive());
        r.end(run);
        assertTrue(registry.activeSnapshot().isEmpty());
    }

    // ---- shapes (BSA-REQ-013) ------------------------------------------------------------------

    @Test
    @DisplayName("BSA-REQ-013: runs with the same coverage share one exec, different coverage gets its own")
    void oneExecPerShape() throws Exception {
        ScheduledRunRecorder r = recorder();
        run(r, JOB, 1000, 1010, 0);
        run(r, JOB, 5000, 5010, 0);
        run(r, JOB, 9000, 9010, 0, 3);

        List<Path> execs = files("*.exec");
        assertEquals(2, execs.size(), execs.toString());
        assertEquals(2, r.shapeCount());
        assertEquals(3L, metrics.scheduledRuns.get());
        assertEquals(2L, metrics.scheduledShapes.get());
        for (Path exec : execs) {
            assertTrue(exec.getFileName().toString().startsWith(ScheduleNames.stem(JOB) + "-"), exec.toString());
            assertTrue(probesOf(exec)[0]);
        }
        assertEquals(0, files("*.json").size(), "shapes have no sidecar");
    }

    @Test
    @DisplayName("BSA-REQ-013: a run that executed no instrumented code leaves nothing")
    void emptyRunLeavesNothing() throws Exception {
        ScheduledRunRecorder r = recorder();
        run(r, JOB, 1000, 1010);
        r.flushIndex();
        assertEquals(0, r.intervalCount());
        assertEquals(0, files("*").size());
        assertEquals(0L, metrics.scheduledRuns.get());
    }

    @Test
    @DisplayName("BSA-REQ-013: a shape whose first write failed is written by a later flush")
    void failedShapeWriteIsRetried() throws Exception {
        Path blocked = out.resolve(ScheduledRunRecorder.DIR);
        Files.write(blocked, new byte[] {1});            // a file where the directory must be
        ScheduledRunRecorder r = recorder();

        run(r, JOB, 1000, 1010, 0);                       // write fails, must not throw
        assertEquals(1, r.unsavedCount());
        assertEquals(1, r.intervalCount(), "the interval is still known in memory");

        Files.delete(blocked);
        r.flushIndex();

        assertEquals(0, r.unsavedCount());
        assertEquals(1, files("*.exec").size());
        assertEquals(1, indexLines().size());
    }

    // ---- intervals (BSA-REQ-014) ---------------------------------------------------------------

    @Test
    @DisplayName("BSA-REQ-014: the same job and shape within the gap is one interval")
    void adjacentRunsOfOneShapeAreOneInterval() throws Exception {
        ScheduledRunRecorder r = recorder(1000L, 1024, 65536, 125000, 8);
        run(r, JOB, 1000, 1010, 0);
        run(r, JOB, 1500, 1510, 0);
        run(r, JOB, 2510, 2520, 0);          // exactly gap after the previous end
        assertEquals(1, r.intervalCount());
        r.flushIndex();
        List<String> lines = indexLines();
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).startsWith("1000\t2520\t"), lines.get(0));
    }

    @Test
    @DisplayName("BSA-REQ-014: beyond the gap, or with another shape, a new interval starts")
    void gapOrShapeChangeStartsANewInterval() {
        ScheduledRunRecorder r = recorder(1000L, 1024, 65536, 125000, 8);
        run(r, JOB, 1000, 1010, 0);
        run(r, JOB, 2011, 2020, 0);          // 1 ms beyond the gap
        assertEquals(2, r.intervalCount());
        run(r, JOB, 2030, 2040, 0, 1);       // within the gap but another shape
        assertEquals(3, r.intervalCount());
        run(r, "com.example.Other#tick", 2041, 2045, 0);   // another job never joins
        assertEquals(4, r.intervalCount());
    }

    @Test
    @DisplayName("BSA-REQ-014: overlapping runs that end out of order keep the whole range")
    void outOfOrderEndsKeepMinAndMax() throws Exception {
        ScheduledRunRecorder r = recorder();
        // run1 [100,300] and run2 [150,200] of the same job on two threads; run2 ends first
        now.set(100);
        final ScheduledRunRecorder.Run run1 = r.begin(JOB);
        run1.store().record(CLASS_ID, CLASS_NAME, 0, 8);
        CoverageContext.clear();
        now.set(150);
        ScheduledRunRecorder.Run run2 = r.begin(JOB);
        run2.store().record(CLASS_ID, CLASS_NAME, 0, 8);
        now.set(200);
        r.end(run2);
        now.set(300);
        r.end(run1);

        assertEquals(1, r.intervalCount());
        r.flushIndex();
        List<String> lines = indexLines();
        assertTrue(lines.get(lines.size() - 1).startsWith("100\t300\t"), lines.toString());
    }

    @Test
    @DisplayName("BSA-REQ-014: a widened interval is written again with its new end")
    void widenedIntervalIsRewritten() throws Exception {
        ScheduledRunRecorder r = recorder();
        run(r, JOB, 1000, 1010, 0);
        r.flushIndex();
        run(r, JOB, 1500, 1510, 0);
        r.flushIndex();
        r.flushIndex();                                   // nothing new: no extra line
        List<String> lines = indexLines();
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("1000\t1010\t"));
        assertTrue(lines.get(1).startsWith("1000\t1510\t"));
        String stem = lines.get(0).split("\t")[2];
        assertTrue(Files.isRegularFile(out.resolve(ScheduledRunRecorder.DIR).resolve(stem + ".exec")));
    }

    @Test
    @DisplayName("BSA-REQ-014: an interval that keeps growing is not evicted, and truncation only moves forward")
    void growingIntervalSurvivesTheIntervalCap() {
        ScheduledRunRecorder r = recorder(1000L, 1024, 3, 125000, 8);
        run(r, "busy", 1000, 1010, 0);                    // the interval that keeps growing
        run(r, "a", 1100, 1110, 1);
        run(r, "b", 1200, 1210, 2);
        run(r, "busy", 1300, 1310, 0);                    // widened: moves to the tail
        assertEquals(0L, r.truncatedBefore());
        run(r, "c", 1400, 1410, 3);                       // 4th interval: evicts the oldest, which is "a"
        assertEquals(3, r.intervalCount());
        assertEquals(1110L, r.truncatedBefore());

        TestStore test = new TestStore("T", 1250L, null);
        r.mergeInto(test, 1250L, 1500L);
        assertTrue(test.snapshot().get(CLASS_ID).probes()[0], "the busy job's interval is still there");

        run(r, "a", 1500, 1510, 1);                       // "a" was forgotten: a fresh interval, evicts "b"
        assertEquals(1210L, r.truncatedBefore());
        run(r, "busy", 1600, 1610, 0);
        run(r, "d", 1700, 1710, 4);                       // evicts "c"
        assertEquals(1410L, r.truncatedBefore(), "never goes back");
    }

    // ---- index segments (BSA-REQ-017) ----------------------------------------------------------

    @Test
    @DisplayName("BSA-REQ-017: the index rolls into segments and records what it dropped")
    void indexSegmentsRollAndDropTheOldest() throws Exception {
        ScheduledRunRecorder r = recorder(0L, 1024, 65536, 2, 2);     // 2 lines per segment, keep 2
        for (int i = 0; i < 5; i++) {
            run(r, "job" + i, 1000 + i * 100, 1010 + i * 100, i);
            r.flushIndex();
        }
        List<Path> segs = files("runs-*.tsv");
        assertEquals(2, segs.size(), segs.toString());
        assertEquals("runs-jvm1-000001.tsv", segs.get(0).getFileName().toString());
        assertEquals("runs-jvm1-000002.tsv", segs.get(1).getFileName().toString());
        List<String> newest = Files.readAllLines(segs.get(1), StandardCharsets.UTF_8);
        // segment 0 held the runs ending at 1010 and 1110 and was deleted when segment 2 opened
        assertEquals(ScheduledRunRecorder.DROPPED_BEFORE + "\t1110", newest.get(0));
        assertTrue(newest.get(1).startsWith("1400\t1410\t"));
        assertFalse(Files.readAllLines(segs.get(0), StandardCharsets.UTF_8).get(0).startsWith("#"));
    }

    // ---- shape cap (BSA-REQ-015) ---------------------------------------------------------------

    @Test
    @DisplayName("BSA-REQ-015: beyond the shape cap new shapes fold into one overflow exec per JVM")
    void overflowShapeHoldsTheUnion() throws Exception {
        ScheduledRunRecorder r = recorder(0L, 2, 65536, 125000, 8);
        run(r, "a", 1000, 1010, 0);
        run(r, "b", 1100, 1110, 1);
        run(r, "c", 1200, 1210, 2);          // 3rd shape: overflow
        run(r, "d", 1300, 1310, 3);          // 4th shape, another job: same overflow
        run(r, "c", 1400, 1410, 2);          // already contained: no change
        assertEquals(2, r.shapeCount());
        assertEquals(3L, metrics.scheduledShapeOverflow.get());

        r.flushIndex();

        Path overflow = out.resolve(ScheduledRunRecorder.DIR).resolve("overflow-jvm1.exec");
        boolean[] probes = probesOf(overflow);
        assertTrue(probes[2] && probes[3], "union of both overflowed shapes");
        assertFalse(probes[0] || probes[1]);
        assertEquals(3, files("*.exec").size());
        int overflowLines = 0;
        for (String line : indexLines()) if (line.endsWith("\toverflow-jvm1")) overflowLines++;
        assertEquals(3, overflowLines);

        TestStore test = new TestStore("T", 1250L, null);
        r.mergeInto(test, 1250L, 1350L);     // only run "d" overlaps, but it takes the whole overflow
        assertTrue(test.snapshot().get(CLASS_ID).probes()[2]);
        assertTrue(test.snapshot().get(CLASS_ID).probes()[3]);
    }

    // ---- races (BSA-REQ-016) -------------------------------------------------------------------

    @Test
    @DisplayName("BSA-REQ-016: a run ending while a test closes is seen exactly once")
    void endAndMergeNeverLoseOrDoubleARun() throws Exception {
        final CountDownLatch inEnd = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicLong clockCalls = new AtomicLong();
        LongSupplier blockingClock = new LongSupplier() {
            public long getAsLong() {
                // call 1 = begin, call 2 = end (after its snapshot, before it takes the lock)
                if (clockCalls.incrementAndGet() == 2) {
                    inEnd.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return 2000L;
            }
        };
        final ScheduledRunRecorder r = new ScheduledRunRecorder(out, new ExecWriter(), metrics, new AgentLog(),
                blockingClock, 1000L, false, null, "jvm1", 1024, 65536, 125000, 8);
        Thread job = new Thread(new Runnable() {
            public void run() {
                ScheduledRunRecorder.Run run = r.begin(JOB);
                CoverageContext.get().record(CLASS_ID, CLASS_NAME, 5, 8);
                r.end(run);
            }
        });
        job.start();
        assertTrue(inEnd.await(10, TimeUnit.SECONDS));

        TestStore during = new TestStore("during", 1000L, null);
        r.mergeInto(during, 1000L, 3000L);                // the run is between its snapshot and its publish
        release.countDown();
        job.join(10000);
        TestStore after = new TestStore("after", 1000L, null);
        r.mergeInto(after, 1000L, 3000L);

        assertEquals(1, during.scheduledRuns(), "still in flight, with its full coverage");
        assertTrue(during.snapshot().get(CLASS_ID).probes()[5]);
        assertEquals(1, after.scheduledRuns(), "published as one interval");
        assertEquals(1, r.intervalCount());
        assertEquals(0, r.inFlightCount());
    }

    @Test
    @DisplayName("BSA-REQ-016: close publishes a running run once; its later end changes nothing")
    void closeThenEndPublishesOnce() throws Exception {
        ScheduledRunRecorder r = recorder();
        now.set(1000);
        ScheduledRunRecorder.Run run = r.begin(JOB);
        CoverageContext.get().record(CLASS_ID, CLASS_NAME, 0, 8);
        now.set(1500);

        r.close();
        r.close();
        now.set(1600);
        r.end(run);

        assertEquals(1, r.intervalCount());
        assertEquals(1L, metrics.scheduledRuns.get());
        List<String> lines = indexLines();
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).startsWith("1000\t1500\t"), lines.get(0));
        assertNull(CoverageContext.get(), "end still restores the thread");
        assertNull(r.begin(JOB), "nothing is captured after close");
    }

    @Test
    @DisplayName("BSA-REQ-041: an unusable output directory never reaches the job")
    void unwritableOutputDoesNotThrow() throws Exception {
        Files.write(out.resolve(ScheduledRunRecorder.DIR), new byte[] {1});
        ScheduledRunRecorder r = recorder();
        run(r, JOB, 1000, 1010, 0);
        r.flushIndex();
        r.close();
        TestStore test = new TestStore("T", 900L, null);
        r.mergeInto(test, 900L, 1100L);
        assertTrue(test.snapshot().get(CLASS_ID).probes()[0], "in-agent attribution works from memory");
        assertTrue(metrics.swallowedExceptions.get() > 0);
    }

    @Test
    void concurrentRunsKeepTheBooksStraight() throws Exception {
        final ScheduledRunRecorder r = recorder(0L, 1024, 65536, 125000, 8);
        final int threads = 8;
        final int perThread = 200;
        final AtomicLong tick = new AtomicLong(10000L);
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            workers[t] = new Thread(new Runnable() {
                public void run() {
                    for (int i = 0; i < perThread; i++) {
                        ScheduledRunRecorder.Run run = r.begin("job" + id);
                        CoverageContext.get().record(CLASS_ID, CLASS_NAME, id, 8);
                        tick.addAndGet(5);
                        r.end(run);
                    }
                }
            });
        }
        for (Thread w : workers) w.start();
        for (Thread w : workers) w.join(30000);
        r.close();

        assertEquals(threads, r.shapeCount(), "one shape per job");
        assertEquals((long) threads * perThread, metrics.scheduledRuns.get());
        assertEquals(0, r.inFlightCount());
        try (Stream<Path> execs = Files.list(out.resolve(ScheduledRunRecorder.DIR))) {
            assertEquals(threads, execs.filter(p -> p.toString().endsWith(".exec")).count());
        }
    }
}
