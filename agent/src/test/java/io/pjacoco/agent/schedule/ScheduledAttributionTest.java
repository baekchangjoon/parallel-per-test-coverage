package io.pjacoco.agent.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BSA: a closing test takes the coverage of the scheduled runs that overlap its window. */
class ScheduledAttributionTest {

    private static final long JOB_CLASS = 77L;
    private static final long TEST_CLASS = 11L;
    private static final String JOB = "com.example.Job#tick";

    @TempDir Path out;
    private final AtomicLong now = new AtomicLong(1000L);
    private Metrics metrics;
    private TestStoreRegistry registry;
    private ScheduledRunRecorder recorder;

    @BeforeEach
    void wire() {
        wire(false, true);
    }

    private void wire(boolean attributeAll, boolean traceKeyAutoCreate) {
        metrics = new Metrics();
        registry = new TestStoreRegistry(out, new ExecWriter(), metrics, new AgentLog(),
                false, 100, now::get, traceKeyAutoCreate);
        recorder = new ScheduledRunRecorder(out, new ExecWriter(), metrics, new AgentLog(), now::get, 1000L,
                attributeAll, registry, "jvm1", 1024, 4, 125000, 8);
        registry.setScheduleAttribution(recorder);
    }

    @AfterEach
    void reset() {
        CoverageContext.clear();
    }

    /** One scheduled execution from {@code start} to {@code end} that hits {@code probes}. */
    private void scheduledRun(String job, long start, long end, int... probes) {
        CoverageContext.clear();
        now.set(start);
        ScheduledRunRecorder.Run run = recorder.begin(job);
        assertNotNull(run);
        for (int probe : probes) run.store().record(JOB_CLASS, "com/example/Job", probe, 8);
        now.set(end);
        recorder.end(run);
    }

    private void startTest(String testId, long at, boolean claims) {
        now.set(at);
        registry.start(testId, null, null);
        if (claims) assertTrue(registry.claimScheduled(testId));
    }

    private void stopTest(String testId, long at) {
        now.set(at);
        registry.stop(testId, "passed");
    }

    private boolean[] jobProbes(String testId) throws Exception {
        Path exec = out.resolve(testId + ".exec");
        if (!Files.isRegularFile(exec)) return null;
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(exec.toFile());
        ExecutionData data = loader.getExecutionDataStore().get(JOB_CLASS);
        return data == null ? null : data.getProbes();
    }

    private String sidecar(String testId) throws Exception {
        return new String(Files.readAllBytes(out.resolve(testId + ".json")), "UTF-8");
    }

    @Test
    @DisplayName("BSA-REQ-020: a test that claimed scheduled coverage gets the runs in its window")
    void claimingTestGetsOverlappingRuns() throws Exception {
        startTest("T", 2000, true);
        registry.peek("T").record(TEST_CLASS, "com/example/TestedCode", 0, 2);
        scheduledRun(JOB, 2100, 2110, 0);
        scheduledRun(JOB, 4000, 4010, 0, 3);
        stopTest("T", 5000);

        boolean[] probes = jobProbes("T");
        assertNotNull(probes, "the job's class is in the test's exec");
        assertTrue(probes[0] && probes[3]);
        String json = sidecar("T");
        assertTrue(json.contains("\"scheduledRuns\":2"), json);
        assertTrue(json.contains("\"scheduledShapes\":2"), json);
        assertFalse(json.contains("scheduledRunsTruncated"), json);
        assertEquals(2L, metrics.scheduledRunsMerged.get());
    }

    @Test
    @DisplayName("BSA-REQ-021: by default a test that did not claim gets nothing")
    void nonClaimingTestGetsNothingByDefault() throws Exception {
        startTest("T", 2000, false);
        registry.peek("T").record(TEST_CLASS, "com/example/TestedCode", 0, 2);
        scheduledRun(JOB, 2100, 2110, 0);
        stopTest("T", 5000);

        assertNull(jobProbes("T"));
        assertFalse(sidecar("T").contains("scheduledRuns"));
    }

    @Test
    @DisplayName("BSA-REQ-021: scheduleAttribution=all gives every stopped test the runs in its window")
    void attributeAllCoversEveryStoppedTest() throws Exception {
        wire(true, true);
        startTest("T", 2000, false);
        scheduledRun(JOB, 2100, 2110, 0);
        stopTest("T", 5000);
        assertNotNull(jobProbes("T"));
    }

    @Test
    @DisplayName("BSA-REQ-020: only runs that overlap the window count; touching boundaries overlap")
    void windowBoundaries() throws Exception {
        scheduledRun("before", 1000, 1999, 1);       // ended before the test started
        scheduledRun("touchStart", 1500, 2000, 2);   // ends exactly at the test start
        startTest("T", 2000, true);
        scheduledRun("touchEnd", 5000, 5010, 3);     // starts exactly at the stop
        stopTest("T", 5000);
        scheduledRun("after", 5001, 5010, 4);        // started after the stop

        boolean[] probes = jobProbes("T");
        assertFalse(probes[1]);
        assertTrue(probes[2]);
        assertTrue(probes[3]);
        assertFalse(probes[4]);
    }

    @Test
    @DisplayName("BSA-REQ-020: a run still executing at the stop contributes what it recorded so far")
    void inFlightRunIsMergedAsASnapshot() throws Exception {
        startTest("T", 2000, true);
        CoverageContext.clear();
        now.set(2100);
        ScheduledRunRecorder.Run running = recorder.begin(JOB);
        running.store().record(JOB_CLASS, "com/example/Job", 5, 8);
        ScheduledRunRecorder.Run idle = recorder.begin("com.example.Idle#tick");   // null: thread is pinned
        assertNull(idle);
        stopTest("T", 3000);

        assertTrue(jobProbes("T")[5]);
        String json = sidecar("T");
        assertTrue(json.contains("\"scheduledRuns\":1"), json);
        assertFalse(json.contains("scheduledShapes"), "an unfinished run has no shape yet: " + json);
        recorder.end(running);
    }

    @Test
    @DisplayName("BSA-REQ-020: a test with no coverage of its own is kept when a scheduled run falls in its window")
    void scheduledCoverageKeepsAnOtherwiseEmptyTest() throws Exception {
        startTest("T", 2000, true);
        scheduledRun(JOB, 2100, 2110, 0);
        now.set(3000);
        registry.stopUnlessEmpty("T", "passed");     // the in-process deactivate path
        assertTrue(jobProbes("T")[0]);
    }

    @Test
    @DisplayName("BSA-REQ-022: a window that reaches behind the in-memory index is flagged")
    void truncatedIndexIsFlagged() throws Exception {
        startTest("T", 1000, true);                  // window starts before the evicted intervals end
        for (int i = 0; i < 6; i++) {                // interval cap is 4: two are evicted
            scheduledRun("job" + i, 2000 + i * 100, 2010 + i * 100, i);
        }
        stopTest("T", 9000);
        String json = sidecar("T");
        assertTrue(json.contains("\"scheduledRunsTruncated\":true"), json);
        assertTrue(json.contains("\"scheduledRuns\":4"), json);

        startTest("Later", 2200, true);              // starts after the evicted range (ends 2010, 2110)
        stopTest("Later", 9100);
        assertFalse(sidecar("Later").contains("scheduledRunsTruncated"));
    }

    @Test
    @DisplayName("BSA-REQ-021: two claiming tests whose windows overlap both get the run")
    void overlappingClaimingTestsBothGetTheRun() throws Exception {
        startTest("A", 2000, true);
        startTest("B", 2050, true);
        scheduledRun(JOB, 2100, 2110, 0);
        stopTest("A", 3000);
        stopTest("B", 3100);
        assertTrue(jobProbes("A")[0]);
        assertTrue(jobProbes("B")[0]);
    }

    @Test
    @DisplayName("BSA-REQ-021: at shutdown a tracer store takes nothing even with scheduleAttribution=all")
    void shutdownDumpSkipsTracerStoresButCoversControlStartedTests() throws Exception {
        wire(true, true);
        now.set(2000);
        registry.forCoverageKey("0af7651916cd43dd", "trace").record(TEST_CLASS, "com/example/TestedCode", 0, 2);
        registry.start("NeverStopped", null, null);
        scheduledRun(JOB, 2100, 2110, 0);
        now.set(5000);

        registry.dumpRemainingAsPartial();

        assertNull(jobProbes("0af7651916cd43dd"), "a trace is not a test");
        assertNotNull(jobProbes("NeverStopped"), "a control-started test left running is");
    }

    @Test
    @DisplayName("BSA-REQ-040: without schedule capture a stop writes what it wrote before")
    void withoutAttributionStopIsUnchanged() throws Exception {
        registry.setScheduleAttribution(null);
        startTest("T", 2000, true);
        registry.peek("T").record(TEST_CLASS, "com/example/TestedCode", 0, 2);
        scheduledRun(JOB, 2100, 2110, 0);
        stopTest("T", 5000);
        assertNull(jobProbes("T"));
        assertFalse(sidecar("T").contains("scheduled"));
    }

    @Test
    void claimScheduledOnAnUnknownTestIsRefused() {
        assertFalse(registry.claimScheduled("nobody"));
        assertFalse(registry.claimScheduled(null));
    }
}
