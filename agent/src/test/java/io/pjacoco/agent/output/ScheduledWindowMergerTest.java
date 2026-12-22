package io.pjacoco.agent.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.output.ScheduledWindowMerger.Result;
import io.pjacoco.agent.output.ScheduledWindowMerger.Window;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfo;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BSA-REQ-030/031: report-time merge of scheduled-run shapes into test execs by window overlap. */
class ScheduledWindowMergerTest {

    private static final long JOB_CLASS = 77L;

    @TempDir Path tmp;

    /** A shape exec with the given probes of the job class set. */
    private static void shape(Path serviceDir, String stem, int... probes) throws Exception {
        exec(serviceDir.resolve("_scheduled").resolve(stem + ".exec"), stem, JOB_CLASS, "com/example/Job", probes);
    }

    private static void exec(Path file, String session, long classId, String name, int... probes) throws Exception {
        Files.createDirectories(file.getParent());
        boolean[] p = new boolean[8];
        for (int probe : probes) p[probe] = true;
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(file))) {
            ExecutionDataWriter w = new ExecutionDataWriter(os);
            w.visitSessionInfo(new SessionInfo(session, 0L, 0L));
            w.visitClassExecution(new ExecutionData(classId, name, p));
        }
    }

    private static void index(Path serviceDir, String file, String... lines) throws Exception {
        Path dir = serviceDir.resolve("_scheduled");
        Files.createDirectories(dir);
        Files.write(dir.resolve(file), Arrays.asList(lines), StandardCharsets.UTF_8);
    }

    private static boolean[] probes(Path exec, long classId) throws Exception {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(exec.toFile());
        ExecutionData data = loader.getExecutionDataStore().get(classId);
        return data == null ? null : data.getProbes();
    }

    private Result merge(Path serviceDir, long slack, Path report, Window... windows) throws Exception {
        Result result = new Result();
        new ScheduledWindowMerger().merge(serviceDir, Arrays.asList(windows), slack, report, result);
        return result;
    }

    @Test
    @DisplayName("BSA-REQ-030: only the shapes whose interval overlaps the window are merged")
    void onlyOverlappingShapesAreMerged() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-idle", 0);
        shape(svc, "job-work", 0, 3);
        shape(svc, "job-later", 5);
        index(svc, "runs-1-a-000000.tsv",
                "1000\t1900\tjob-idle", "2100\t2110\tjob-work", "9000\t9010\tjob-later");
        Path report = tmp.resolve("report/svc");

        Result r = merge(svc, 0L, report, new Window("com.x.T#m", 2000L, 3000L));

        boolean[] p = probes(report.resolve("com.x.T#m.exec"), JOB_CLASS);
        assertTrue(p[0] && p[3], "the run inside the window");
        assertFalse(p[5], "a run after the window is not merged");
        assertEquals(1, r.testsMerged);
        assertEquals(0, r.unreadableExecs + r.malformedLines + r.unsafeNames + r.truncatedWindows);
    }

    @Test
    @DisplayName("BSA-REQ-030: an existing report exec is extended, not replaced")
    void existingReportExecIsExtended() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-work", 3);
        index(svc, "runs-1-a-000000.tsv", "2100\t2110\tjob-work");
        Path report = tmp.resolve("report/svc");
        exec(report.resolve("com.x.T#m.exec"), "com.x.T#m", 11L, "com/example/Tested", 1);
        exec(report.resolve("com.x.Other#m.exec"), "com.x.Other#m", 11L, "com/example/Tested", 2);

        merge(svc, 0L, report, new Window("com.x.T#m", 2000L, 3000L));

        assertTrue(probes(report.resolve("com.x.T#m.exec"), 11L)[1], "what the trace merge wrote is kept");
        assertTrue(probes(report.resolve("com.x.T#m.exec"), JOB_CLASS)[3]);
        assertNull(probes(report.resolve("com.x.Other#m.exec"), JOB_CLASS), "a test without a window is untouched");
    }

    @Test
    @DisplayName("BSA-REQ-030: touching boundaries overlap, and slack widens the window")
    void boundariesAndSlack() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-touch", 1);
        shape(svc, "job-near", 2);
        index(svc, "runs-1-a-000000.tsv", "1500\t2000\tjob-touch", "3050\t3060\tjob-near");
        Path noSlack = tmp.resolve("r0/svc");
        Path withSlack = tmp.resolve("r1/svc");

        merge(svc, 0L, noSlack, new Window("T", 2000L, 3000L));
        merge(svc, 50L, withSlack, new Window("T", 2000L, 3000L));

        boolean[] exact = probes(noSlack.resolve("T.exec"), JOB_CLASS);
        assertTrue(exact[1], "an interval ending exactly at the window start overlaps");
        assertFalse(exact[2]);
        assertTrue(probes(withSlack.resolve("T.exec"), JOB_CLASS)[2], "50 ms of slack reaches it");
    }

    @Test
    @DisplayName("BSA-REQ-030: several windows of one test are a union; every index segment is read")
    void windowsOfOneTestAreAUnionAcrossSegments() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-a", 1);
        shape(svc, "job-b", 2);
        index(svc, "runs-1-a-000000.tsv", "1000\t1010\tjob-a");
        index(svc, "runs-2-b-000003.tsv", "5000\t5010\tjob-b");
        Path report = tmp.resolve("report/svc");

        Result r = merge(svc, 0L, report, new Window("T", 900L, 1100L), new Window("T", 4900L, 5100L));

        boolean[] p = probes(report.resolve("T.exec"), JOB_CLASS);
        assertTrue(p[1] && p[2]);
        assertEquals(1, r.testsMerged);
    }

    @Test
    @DisplayName("BSA-REQ-031: an exec name that leaves the directory is skipped")
    void unsafeExecNameInTheIndexIsSkipped() throws Exception {
        Path svc = tmp.resolve("svc");
        exec(tmp.resolve("secret.exec"), "secret", JOB_CLASS, "com/example/Job", 7);
        shape(svc, "job-ok", 1);
        index(svc, "runs-1-a-000000.tsv",
                "2100\t2110\t../../secret", "2100\t2110\t/etc/passwd", "2100\t2110\tjob-ok", "2100\t2110\ta\\b");
        Path report = tmp.resolve("report/svc");

        Result r = merge(svc, 0L, report, new Window("T", 2000L, 3000L));

        boolean[] p = probes(report.resolve("T.exec"), JOB_CLASS);
        assertTrue(p[1]);
        assertFalse(p[7], "the exec outside _scheduled/ was not read");
        assertEquals(3, r.unsafeNames);
    }

    @Test
    @DisplayName("BSA-REQ-031: a testId that is not a plain file name never becomes a path")
    void unsafeTestIdsAreRejectedWhenReadingWindows() throws Exception {
        StringBuilder longId = new StringBuilder();
        for (int i = 0; i < 201; i++) longId.append('x');
        Path windows = tmp.resolve("windows.tsv");
        Files.write(windows, Arrays.asList(
                "2000\t3000\t../../outside",
                "2000\t3000\t/abs/olute",
                "2000\t3000\tbad\u0001id",
                "2000\t3000\t" + longId,
                "2000\t3000\tcom.x.T#ok"), StandardCharsets.UTF_8);
        Result result = new Result();

        List<Window> read = ScheduledWindowMerger.readWindows(windows, result);

        assertEquals(1, read.size());
        assertEquals("com.x.T#ok", read.get(0).testId());
        assertEquals(4, result.unsafeNames);

        // and a Window built by hand with such an id is refused at write time, not written elsewhere
        Path svc = tmp.resolve("svc");
        shape(svc, "job-ok", 1);
        index(svc, "runs-1-a-000000.tsv", "2100\t2110\tjob-ok");
        assertThrows(IOException.class, () -> merge(svc, 0L, tmp.resolve("report/svc"),
                new Window("../../outside", 2000L, 3000L)));
        assertFalse(Files.exists(tmp.resolve("outside.exec")));
        try (Stream<Path> files = Files.walk(tmp)) {
            assertEquals(0L, files.filter(p -> p.getFileName().toString().startsWith("outside")).count());
        }
    }

    @Test
    @DisplayName("BSA-REQ-030: malformed window lines are skipped and counted; comments and blanks are ignored")
    void malformedWindowLines() throws Exception {
        Path dir = tmp.resolve("windows");
        Files.createDirectories(dir);
        Files.write(dir.resolve("windows-1-a.tsv"), Arrays.asList(
                "# written by the testkit", "", "2000\t3000\t com.x.T # m ", "abc\t3000\tT1", "3000\t2000\tT2",
                "2000\t3000", "-5\t3000\tT3"), StandardCharsets.UTF_8);
        Files.write(dir.resolve("windows-2-b.tsv"), Collections.singletonList("10\t20\tcom.x.U#n"),
                StandardCharsets.UTF_8);
        Files.write(dir.resolve("notes.txt"), Collections.singletonList("1\t2\tIgnored"), StandardCharsets.UTF_8);
        Result result = new Result();

        List<Window> read = ScheduledWindowMerger.readWindows(dir, result);

        assertEquals(2, read.size(), "one per valid line, from every *.tsv of the directory");
        assertEquals(4, result.malformedLines);
        boolean normalized = false;
        for (Window w : read) normalized |= "com.x.T#m".equals(w.testId());
        assertTrue(normalized, "testIds are normalized like trace-map values");
    }

    @Test
    void missingWindowsPathIsAnError() {
        assertThrows(IOException.class,
                () -> ScheduledWindowMerger.readWindows(tmp.resolve("nope.tsv"), new Result()));
    }

    @Test
    @DisplayName("BSA-REQ-030: a missing or corrupt shape exec is skipped and the rest is merged")
    void missingOrCorruptShapeExecIsSkipped() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-ok", 1);
        Files.write(svc.resolve("_scheduled/job-corrupt.exec"), new byte[] {1, 2, 3});
        index(svc, "runs-1-a-000000.tsv",
                "2100\t2110\tjob-gone", "2100\t2110\tjob-corrupt", "2100\t2110\tjob-ok", "garbage line", "5\t1\tjob-ok");
        Path report = tmp.resolve("report/svc");

        Result r = merge(svc, 0L, report, new Window("T", 2000L, 3000L));

        assertTrue(probes(report.resolve("T.exec"), JOB_CLASS)[1]);
        assertEquals(2, r.unreadableExecs);
        assertEquals(2, r.malformedLines);
        assertEquals(1, r.testsMerged);
    }

    @Test
    @DisplayName("BSA-REQ-030: a window that reaches behind the retained index is reported")
    void windowBehindTheRetainedIndexIsReported() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-ok", 1);
        index(svc, "runs-1-a-000004.tsv", "#dropped-before\t1500", "2100\t2110\tjob-ok");
        Path report = tmp.resolve("report/svc");

        Result r = merge(svc, 0L, report, new Window("Early", 1400L, 3000L), new Window("Late", 1501L, 3000L));

        assertEquals(1, r.truncatedWindows);
        assertEquals(2, r.testsMerged, "what is still indexed is merged all the same");
    }

    @Test
    @DisplayName("BSA-REQ-030: a service without _scheduled/ and a test without overlap produce nothing")
    void nothingToDo() throws Exception {
        Path plain = tmp.resolve("plain");
        Files.createDirectories(plain);
        Path report = tmp.resolve("report/plain");
        assertEquals(0, merge(plain, 0L, report, new Window("T", 2000L, 3000L)).testsMerged);
        assertFalse(Files.exists(report));

        Path svc = tmp.resolve("svc");
        shape(svc, "job-ok", 1);
        index(svc, "runs-1-a-000000.tsv", "9000\t9010\tjob-ok");
        Path report2 = tmp.resolve("report/svc");
        assertEquals(0, merge(svc, 0L, report2, new Window("T", 2000L, 3000L)).testsMerged);
        assertFalse(Files.exists(report2.resolve("T.exec")));
    }

    @Test
    void reportDirectoryIsCreated() throws Exception {
        Path svc = tmp.resolve("svc");
        shape(svc, "job-ok", 1);
        index(svc, "runs-1-a-000000.tsv", "2100\t2110\tjob-ok");
        Path report = tmp.resolve("deep/er/report/svc");
        merge(svc, 0L, report, new Window("T", 2000L, 3000L));
        assertNotNull(probes(report.resolve("T.exec"), JOB_CLASS));
    }
}
