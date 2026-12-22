package io.pjacoco.agent.output;

import io.pjacoco.agent.mapping.TestIdNormalizer;
import io.pjacoco.agent.schedule.ScheduledRunRecorder;
import io.pjacoco.agent.store.TestKeys;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfo;
import org.jacoco.core.data.SessionInfoStore;
import org.jacoco.core.tools.ExecFileLoader;

/**
 * Report-time attribution of scheduled runs (BSA-REQ-030): for each test window, the shape execs of
 * the scheduled-run intervals that overlap it are OR-merged into that test's exec.
 *
 * <p>Input per service is what the agent's {@code ScheduledRunRecorder} wrote under
 * {@code <serviceDir>/_scheduled/}: the index segments ({@code runs-*.tsv}, one
 * {@code start<TAB>end<TAB>exec} line per interval) and the shape execs. Test windows come from the
 * test runner as {@code start<TAB>end<TAB>testId} lines. This is the path for runs where the agent
 * does not see test boundaries (tracer mode, several services); with the control plane the agent
 * merges at test stop and this step is not needed.
 *
 * <p>Both the testId and the exec name in an index line become file names, so both must be plain
 * file names ({@link TestKeys#isSafeExternalKey}); anything else is skipped and counted (BSA-REQ-031).
 */
public final class ScheduledWindowMerger {

    /** A test's time window, in epoch milliseconds. */
    public static final class Window {
        final String testId;
        final long start;
        final long end;

        public Window(String testId, long start, long end) {
            this.testId = testId;
            this.start = start;
            this.end = end;
        }

        public String testId() { return testId; }
    }

    /** What happened, for the caller's log line and for tests. */
    public static final class Result {
        /** Test execs written (created or extended) with scheduled coverage. */
        public int testsMerged;
        /** Window or index lines that could not be parsed. */
        public int malformedLines;
        /** testIds or exec names that are not plain file names. */
        public int unsafeNames;
        /** Shape execs named by the index that are missing or unreadable. */
        public int unreadableExecs;
        /** Windows that reach behind what an index still covers ({@code #dropped-before}). */
        public int truncatedWindows;
    }

    private static final class Span {
        final long start;
        final long end;
        final String stem;

        Span(long start, long end, String stem) {
            this.start = start;
            this.end = end;
            this.stem = stem;
        }
    }

    /**
     * Reads test windows from a file, or from every {@code *.tsv} of a directory (the testkit writes
     * one file per test JVM). Blank lines and lines starting with {@code #} are ignored.
     *
     * @throws IOException if {@code fileOrDir} does not exist or cannot be read
     */
    public static List<Window> readWindows(Path fileOrDir, Result result) throws IOException {
        List<Path> files = new ArrayList<Path>();
        if (Files.isDirectory(fileOrDir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(fileOrDir, "*.tsv")) {
                for (Path p : ds) {
                    if (Files.isRegularFile(p)) files.add(p);
                }
            }
        } else if (Files.isRegularFile(fileOrDir)) {
            files.add(fileOrDir);
        } else {
            throw new IOException("no such test-windows file or directory: " + fileOrDir);
        }
        List<Window> windows = new ArrayList<Window>();
        for (Path file : files) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.trim().isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", 3);
                long start = parts.length == 3 ? parseMillis(parts[0]) : -1L;
                long end = parts.length == 3 ? parseMillis(parts[1]) : -1L;
                String testId = parts.length == 3 ? TestIdNormalizer.normalize(parts[2]) : null;
                if (start < 0L || end < start || testId == null) {
                    result.malformedLines++;
                    continue;
                }
                if (!TestKeys.isSafeExternalKey(testId)) {
                    result.unsafeNames++;
                    continue;
                }
                windows.add(new Window(testId, start, end));
            }
        }
        return windows;
    }

    /**
     * Merges, for each window, the scheduled-run shapes of {@code serviceDir} that overlap it into
     * {@code reportServiceDir/<testId>.exec} (created if absent). A window overlaps an interval when
     * the interval starts at or before the window's end and ends at or after its start, both widened
     * by {@code slackMillis} (clock difference between the test runner and the service).
     * No-op when the service has no {@code _scheduled/} directory.
     */
    public void merge(Path serviceDir, List<Window> windows, long slackMillis, Path reportServiceDir,
                      Result result) throws IOException {
        Path scheduled = serviceDir.resolve(ScheduledRunRecorder.DIR);
        if (!Files.isDirectory(scheduled) || windows.isEmpty()) return;

        List<Span> spans = new ArrayList<Span>();
        long droppedBefore = 0L;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(scheduled,
                ScheduledRunRecorder.INDEX_PREFIX + "*" + ScheduledRunRecorder.INDEX_SUFFIX)) {
            for (Path index : ds) {
                if (!Files.isRegularFile(index)) continue;
                for (String line : Files.readAllLines(index, StandardCharsets.UTF_8)) {
                    if (line.isEmpty()) continue;
                    String[] parts = line.split("\t", 3);
                    if (line.startsWith("#")) {
                        if (parts.length >= 2 && ScheduledRunRecorder.DROPPED_BEFORE.equals(parts[0])) {
                            droppedBefore = Math.max(droppedBefore, parseMillis(parts[1]));
                        }
                        continue;
                    }
                    long start = parts.length == 3 ? parseMillis(parts[0]) : -1L;
                    long end = parts.length == 3 ? parseMillis(parts[1]) : -1L;
                    if (start < 0L || end < start) {
                        result.malformedLines++;
                        continue;
                    }
                    if (!TestKeys.isSafeExternalKey(parts[2])) {
                        result.unsafeNames++;
                        continue;
                    }
                    spans.add(new Span(start, end, parts[2]));
                }
            }
        }

        // testId -> exec names of the shapes that ran in any of its windows
        Map<String, Set<String>> byTest = new LinkedHashMap<String, Set<String>>();
        for (Window window : windows) {
            long from = window.start - slackMillis;
            long to = window.end + slackMillis;
            if (droppedBefore > 0L && from <= droppedBefore) result.truncatedWindows++;
            for (Span span : spans) {
                if (span.start <= to && span.end >= from) {
                    Set<String> stems = byTest.get(window.testId);
                    if (stems == null) {
                        stems = new LinkedHashSet<String>();
                        byTest.put(window.testId, stems);
                    }
                    stems.add(span.stem);
                }
            }
        }

        for (Map.Entry<String, Set<String>> e : byTest.entrySet()) {
            String testId = e.getKey();
            Path target = ExecWriter.target(reportServiceDir, testId, ".exec");
            ExecFileLoader merged = new ExecFileLoader();
            if (Files.isRegularFile(target) && !load(merged, target)) {
                merged = new ExecFileLoader();          // an unreadable report exec is replaced
                result.unreadableExecs++;
            }
            boolean added = false;
            for (String stem : e.getValue()) {
                Path shape = scheduled.resolve(stem + ".exec");
                if (Files.isRegularFile(shape) && load(merged, shape)) {
                    added = true;
                } else {
                    result.unreadableExecs++;
                }
            }
            if (!added) continue;
            write(target, testId, merged);
            result.testsMerged++;
        }
    }

    /** Loads {@code exec} into {@code into} (OR-merging same-class probes); false if it cannot be read
     *  or does not fit what is already loaded (same class id with another probe count). */
    private static boolean load(ExecFileLoader into, Path exec) {
        try {
            into.load(exec.toFile());
            return true;
        } catch (IOException | RuntimeException e) {
            System.err.println("[pjacoco][WARN] skipping unreadable exec " + exec + ": " + e);
            return false;
        }
    }

    private static void write(Path target, String testId, ExecFileLoader merged) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling("." + Long.toHexString(System.nanoTime()) + ".sched.tmp");
        try {
            try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                ExecutionDataWriter w = new ExecutionDataWriter(os);
                SessionInfoStore sessions = new SessionInfoStore();
                sessions.visitSessionInfo(new SessionInfo(testId, 0L, 0L));
                sessions.accept(w);
                merged.getExecutionDataStore().accept(w);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** @return the value, or -1 if {@code text} is not a non-negative number */
    private static long parseMillis(String text) {
        try {
            long v = Long.parseLong(text.trim());
            return v < 0L ? -1L : v;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
