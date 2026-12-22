package io.pjacoco.agent.schedule;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.probe.DropAttributor;
import io.pjacoco.agent.store.ClassProbes;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Captures the coverage of scheduled executions (Spring {@code @Scheduled}, Quartz jobs) and hands
 * it to the tests whose window they overlap (BSA).
 *
 * <p>A scheduled execution has no carrier for a test id: the clock starts it. So each execution
 * records into its own store, outside the registry (it is not a test: it must not count as an active
 * test, towards {@code maxStores}, or for the reaper). When the execution ends its coverage is reduced
 * to a <em>shape</em> (a hash of its probe bits). A job repeats a few shapes ("nothing to do", "did
 * the work"), so each shape is written once as {@code _scheduled/<job>-<shape>.exec} and an index
 * records when each shape ran: {@code start, end, exec}. A test takes the shapes of the intervals that
 * overlap its window, either here when it closes ({@link #onTestClosing}) or at report time from the
 * index files ({@code ScheduledWindowMerger}).
 *
 * <p><b>Threading.</b> {@link #begin}, {@link #end}, {@link #close} and the merge share one lock (this
 * object). {@code end} removes the run from the in-flight set and publishes its interval in the same
 * critical section, so a concurrent merge sees the run in exactly one of the two places. The lock is
 * never taken on the probe path, and no file is written while it is held.
 *
 * <p>Every public method swallows all throwables: capturing coverage must never disturb the job.
 */
public final class ScheduledRunRecorder implements ScheduleAttribution {

    /** Sub-directory of the agent output directory that holds the shape execs and the index. */
    public static final String DIR = "_scheduled";
    /** Index segment files are {@code runs-<jvm>-<seq>.tsv}. */
    public static final String INDEX_PREFIX = "runs-";
    public static final String INDEX_SUFFIX = ".tsv";
    /** First line of a segment written after older segments were deleted: {@code #dropped-before<TAB>millis}. */
    public static final String DROPPED_BEFORE = "#dropped-before";

    static final int MAX_SHAPES = 1024;
    static final int MAX_INTERVALS = 65536;
    static final int SEGMENT_LINES = 125000;
    static final int MAX_SEGMENTS = 8;

    /** One scheduled execution in progress. */
    public static final class Run {
        final String jobStem;
        final TestStore store;
        final long startMillis;
        /** The tracer-created store that was active at entry and is restored at exit; null if none. */
        final TestStore previous;

        Run(String jobStem, TestStore store, long startMillis, TestStore previous) {
            this.jobStem = jobStem;
            this.store = store;
            this.startMillis = startMillis;
            this.previous = previous;
        }

        /** The store this execution records into (for tests). */
        public TestStore store() { return store; }
        public String jobStem() { return jobStem; }
    }

    /** The coverage of one or more executions; the exec file is named after {@link #stem}. */
    private static final class Shape {
        final String stem;
        final long firstStart;
        final long firstEnd;
        /** Immutable once assigned; the overflow shape replaces the whole map (copy-on-write). */
        volatile Map<Long, ClassProbes> snapshot;
        /** Guarded by the recorder lock. */
        boolean writeAttempted;

        Shape(String stem, Map<Long, ClassProbes> snapshot, long firstStart, long firstEnd) {
            this.stem = stem;
            this.snapshot = snapshot;
            this.firstStart = firstStart;
            this.firstEnd = firstEnd;
        }
    }

    /** When a shape ran. Mutable (coalescing widens it); guarded by the recorder lock. */
    private static final class Interval {
        final String jobStem;
        final Shape shape;
        long start;
        long end;

        Interval(String jobStem, Shape shape, long start, long end) {
            this.jobStem = jobStem;
            this.shape = shape;
            this.start = start;
            this.end = end;
        }
    }

    private static final class Segment {
        final Path path;
        long maxEnd;
        int lines;

        Segment(Path path) { this.path = path; }
    }

    private final Path dir;
    private final ExecWriter writer;
    private final Metrics metrics;
    private final AgentLog log;
    private final LongSupplier clock;
    private final long coalesceGapMillis;
    private final boolean attributeAll;
    private final TestStoreRegistry registry;       // nullable
    private final String jvmToken;
    private final int maxShapes;
    private final int maxIntervals;
    private final int segmentLines;
    private final int maxSegments;

    // ---- guarded by this ----
    private final Set<Run> inFlight = Collections.newSetFromMap(new IdentityHashMap<Run, Boolean>());
    private final LinkedHashMap<String, Shape> shapes = new LinkedHashMap<String, Shape>();
    private Shape overflow;
    /** Shapes whose exec is not on disk yet (new, changed, or a write that failed). */
    private final LinkedHashSet<Shape> unsaved = new LinkedHashSet<Shape>();
    /** Insertion-ordered, oldest first. A widened interval is moved to the tail. Identity semantics. */
    private final LinkedHashSet<Interval> intervals = new LinkedHashSet<Interval>();
    private final HashMap<String, Interval> lastByJob = new HashMap<String, Interval>();
    /** Intervals created or widened since the last index flush. */
    private final LinkedHashSet<Interval> dirty = new LinkedHashSet<Interval>();
    /** Largest end of an interval evicted from memory; a test starting at or before it may miss runs. */
    private long truncatedBefore;
    private boolean closed;

    // ---- guarded by ioLock ----
    private final Object ioLock = new Object();
    private final ArrayDeque<Segment> segments = new ArrayDeque<Segment>();
    private int segmentSeq;
    private long droppedBefore;
    private boolean writeFailureWarned;

    public ScheduledRunRecorder(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                                LongSupplier clock, long coalesceGapMillis, boolean attributeAll,
                                TestStoreRegistry registryOrNull) {
        this(outputDir, writer, metrics, log, clock, coalesceGapMillis, attributeAll, registryOrNull,
                DropAttributor.jvmToken(), MAX_SHAPES, MAX_INTERVALS, SEGMENT_LINES, MAX_SEGMENTS);
    }

    /** For tests: the JVM token and the limits are injected. */
    ScheduledRunRecorder(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                         LongSupplier clock, long coalesceGapMillis, boolean attributeAll,
                         TestStoreRegistry registryOrNull, String jvmToken,
                         int maxShapes, int maxIntervals, int segmentLines, int maxSegments) {
        this.dir = outputDir.resolve(DIR);
        this.writer = writer;
        this.metrics = metrics;
        this.log = log;
        this.clock = clock;
        this.coalesceGapMillis = Math.max(0L, coalesceGapMillis);
        this.attributeAll = attributeAll;
        this.registry = registryOrNull;
        this.jvmToken = jvmToken;
        this.maxShapes = maxShapes;
        this.maxIntervals = maxIntervals;
        this.segmentLines = segmentLines;
        this.maxSegments = maxSegments;
    }

    // ---- execution life cycle -------------------------------------------------------------------

    /**
     * A scheduled execution starts on this thread.
     *
     * <p>Nothing is changed (null is returned) when the thread already belongs to a test or a request:
     * a pinned or blocked context, or a store that did not come from a tracer scope alone. A store
     * whose only key source is {@code trace} is one a tracer just opened around the scheduled run (the
     * OpenTelemetry agent opens a root span outside {@code run()}); the execution takes over from it,
     * and if it is still empty it is removed from the registry so it does not linger there.
     *
     * @return the run to pass to {@link #end}, or null when the execution is not captured
     */
    public Run begin(String jobName) {
        try {
            if (CoverageContext.isPinned()) return null;
            TestStore previous = CoverageContext.get();
            if (previous != null) {
                if (!"trace".equals(previous.keySource())) return null;
                if (registry != null && registry.discardIfEmpty(previous)) previous = null;
            }
            long now = clock.getAsLong();
            String jobStem = ScheduleNames.stem(jobName);
            Run run = new Run(jobStem, new TestStore(jobStem, now, null), now, previous);
            synchronized (this) {
                if (closed) return null;
                inFlight.add(run);
            }
            CoverageContext.setPinned(run.store);   // a tracer scope opened inside the run must not replace it
            return run;
        } catch (Throwable t) {
            swallowed();
            return null;
        }
    }

    /** The execution ended (normally or not). Restores the thread's context and publishes the run. */
    public void end(Run run) {
        if (run == null) return;
        try {
            CoverageContext.restore(run.previous, false);
        } catch (Throwable t) {
            swallowed();
        }
        try {
            // Only this thread recorded into the store, so the snapshot is final here. Until the lock
            // below is taken a concurrent merge still finds the run in flight, with this same content.
            Map<Long, ClassProbes> snapshot = run.store.snapshot();
            String shapeId = snapshot.isEmpty() ? null : ShapeHasher.hash(snapshot);
            long now = clock.getAsLong();
            synchronized (this) {
                if (!inFlight.remove(run)) return;              // close() already published it
                if (shapeId != null) publish(run.jobStem, snapshot, shapeId, run.startMillis, now);
            }
            saveShapes(false);
        } catch (Throwable t) {
            swallowed();
        }
    }

    /** Publishes what is still running as of now, then writes everything out. Idempotent. */
    public void close() {
        try {
            long now = clock.getAsLong();
            synchronized (this) {
                if (closed) return;
                closed = true;
                for (Run run : new ArrayList<Run>(inFlight)) {
                    inFlight.remove(run);
                    Map<Long, ClassProbes> snapshot = run.store.snapshot();
                    if (!snapshot.isEmpty()) {
                        publish(run.jobStem, snapshot, ShapeHasher.hash(snapshot), run.startMillis, now);
                    }
                }
            }
            flushIndex();
            int left;
            synchronized (this) {
                left = unsaved.size();
            }
            if (left > 0) {
                log.warn("schedule", left + " scheduled-run exec(s) could not be written to " + dir);
            }
        } catch (Throwable t) {
            swallowed();
        }
    }

    /** Guarded by this. */
    private void publish(String jobStem, Map<Long, ClassProbes> snapshot, String shapeId,
                         long start, long end) {
        metrics.scheduledRuns.incrementAndGet();
        String stem = jobStem + "-" + shapeId;
        Shape shape = shapes.get(stem);
        if (shape == null) {
            if (shapes.size() < maxShapes) {
                shape = new Shape(stem, snapshot, start, end);
                shapes.put(stem, shape);
                unsaved.add(shape);
                metrics.scheduledShapes.incrementAndGet();
            } else {
                // Shape cap reached: fold into the one overflow shape of this JVM. Over-attributes (a
                // test gets the union) but never loses the coverage.
                metrics.scheduledShapeOverflow.incrementAndGet();
                if (overflow == null) {
                    overflow = new Shape("overflow-" + jvmToken, snapshot, start, end);
                    unsaved.add(overflow);
                } else {
                    Map<Long, ClassProbes> union = union(overflow.snapshot, snapshot);
                    if (union != overflow.snapshot) {
                        overflow.snapshot = union;
                        unsaved.add(overflow);
                    }
                }
                shape = overflow;
            }
        }
        addInterval(jobStem, shape, start, end);
    }

    /** Guarded by this. */
    private void addInterval(String jobStem, Shape shape, long start, long end) {
        Interval last = lastByJob.get(jobStem);
        if (last != null && last.shape == shape
                && start <= last.end + coalesceGapMillis && end >= last.start - coalesceGapMillis) {
            // Same job, same coverage, adjacent in time: one interval. min/max keeps the whole range
            // when overlapping runs of a job end out of order.
            long newStart = Math.min(last.start, start);
            long newEnd = Math.max(last.end, end);
            if (newStart != last.start || newEnd != last.end) {
                last.start = newStart;
                last.end = newEnd;
                dirty.add(last);
            }
            intervals.remove(last);     // to the tail: an interval that keeps growing is not the oldest
            intervals.add(last);
            return;
        }
        Interval created = new Interval(jobStem, shape, start, end);
        intervals.add(created);
        lastByJob.put(jobStem, created);
        dirty.add(created);
        while (intervals.size() > maxIntervals) {
            Iterator<Interval> oldest = intervals.iterator();
            Interval evicted = oldest.next();
            oldest.remove();
            truncatedBefore = Math.max(truncatedBefore, evicted.end);
            if (lastByJob.get(evicted.jobStem) == evicted) lastByJob.remove(evicted.jobStem);
        }
    }

    /** {@code base} OR {@code add}; returns {@code base} itself when {@code add} brings nothing new. */
    private static Map<Long, ClassProbes> union(Map<Long, ClassProbes> base, Map<Long, ClassProbes> add) {
        boolean changes = false;
        for (Map.Entry<Long, ClassProbes> e : add.entrySet()) {
            ClassProbes mine = base.get(e.getKey());
            boolean[] theirs = e.getValue().probes();
            if (mine == null) {
                changes = true;
                break;
            }
            boolean[] have = mine.probes();
            if (have.length != theirs.length) continue;
            for (int i = 0; i < theirs.length && !changes; i++) {
                if (theirs[i] && !have[i]) changes = true;
            }
            if (changes) break;
        }
        if (!changes) return base;
        Map<Long, ClassProbes> out = new LinkedHashMap<Long, ClassProbes>();
        for (Map.Entry<Long, ClassProbes> e : base.entrySet()) {
            out.put(e.getKey(), new ClassProbes(e.getValue().className(), e.getValue().probes().clone()));
        }
        for (Map.Entry<Long, ClassProbes> e : add.entrySet()) {
            boolean[] theirs = e.getValue().probes();
            ClassProbes mine = out.get(e.getKey());
            if (mine == null) {
                out.put(e.getKey(), new ClassProbes(e.getValue().className(), theirs.clone()));
                continue;
            }
            boolean[] have = mine.probes();
            if (have.length != theirs.length) continue;
            for (int i = 0; i < theirs.length; i++) {
                if (theirs[i]) have[i] = true;
            }
        }
        return out;
    }

    // ---- writing --------------------------------------------------------------------------------

    /**
     * Writes shape execs that are not on disk yet. After an execution only new shapes are tried once;
     * retries of a failed write and rewrites of the overflow shape wait for the periodic flush, so a
     * broken output directory does not turn every execution into a failed write.
     */
    private void saveShapes(boolean retryAndOverflow) {
        List<Shape> todo = new ArrayList<Shape>();
        List<Map<Long, ClassProbes>> contents = new ArrayList<Map<Long, ClassProbes>>();
        synchronized (this) {
            for (Shape shape : unsaved) {
                if (!retryAndOverflow && (shape.writeAttempted || shape == overflow)) continue;
                shape.writeAttempted = true;
                todo.add(shape);
                contents.add(shape.snapshot);
            }
        }
        for (int i = 0; i < todo.size(); i++) {
            Shape shape = todo.get(i);
            Map<Long, ClassProbes> content = contents.get(i);
            try {
                writer.writeSnapshot(dir, shape.stem, content, shape.firstStart, shape.firstEnd);
                synchronized (this) {
                    if (shape.snapshot == content) unsaved.remove(shape);   // else it changed meanwhile
                }
            } catch (Throwable t) {
                writeFailed("exec " + shape.stem, t);
            }
        }
    }

    /**
     * Appends the intervals created or widened since the last call to the index, and retries shape
     * execs that are not on disk. Called every second by the agent's flush daemon and by {@link #close}.
     */
    public void flushIndex() {
        try {
            saveShapes(true);
            List<long[]> spans = new ArrayList<long[]>();
            List<String> stems = new ArrayList<String>();
            synchronized (this) {
                for (Interval interval : dirty) {
                    spans.add(new long[] {interval.start, interval.end});
                    stems.add(interval.shape.stem);
                }
                dirty.clear();
            }
            if (!spans.isEmpty()) appendIndex(spans, stems);
        } catch (Throwable t) {
            swallowed();
        }
    }

    private void appendIndex(List<long[]> spans, List<String> stems) {
        synchronized (ioLock) {
            try {
                Files.createDirectories(dir);
                int i = 0;
                while (i < spans.size()) {
                    Segment segment = segments.peekLast();
                    if (segment == null || segment.lines >= segmentLines) segment = rollSegment();
                    BufferedWriter out = Files.newBufferedWriter(segment.path, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    try {
                        while (i < spans.size() && segment.lines < segmentLines) {
                            long[] span = spans.get(i);
                            out.write(span[0] + "\t" + span[1] + "\t" + stems.get(i) + "\n");
                            segment.lines++;
                            segment.maxEnd = Math.max(segment.maxEnd, span[1]);
                            i++;
                        }
                    } finally {
                        out.close();
                    }
                }
            } catch (Throwable t) {
                writeFailed("index", t);
            }
        }
    }

    /** Guarded by ioLock. Opens the next segment; beyond {@code maxSegments} the oldest is deleted and
     *  the range it covered is recorded at the top of the new one. */
    private Segment rollSegment() throws IOException {
        Segment next = new Segment(dir.resolve(
                INDEX_PREFIX + jvmToken + "-" + String.format("%06d", Integer.valueOf(segmentSeq++)) + INDEX_SUFFIX));
        segments.addLast(next);
        while (segments.size() > maxSegments) {
            Segment oldest = segments.removeFirst();
            droppedBefore = Math.max(droppedBefore, oldest.maxEnd);
            Files.deleteIfExists(oldest.path);
        }
        if (droppedBefore > 0L) {
            Files.write(next.path, (DROPPED_BEFORE + "\t" + droppedBefore + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        return next;
    }

    private void writeFailed(String what, Throwable t) {
        metrics.swallowedExceptions.incrementAndGet();
        boolean warn;
        synchronized (ioLock) {
            warn = !writeFailureWarned;
            writeFailureWarned = true;
        }
        if (warn) {
            log.warn("schedule", "could not write scheduled-run " + what + " under " + dir + ": " + t
                    + " (in-agent attribution still works from memory; logged once)");
        }
    }

    private void swallowed() {
        try {
            metrics.swallowedExceptions.incrementAndGet();
        } catch (Throwable ignored) { }
    }

    // ---- attribution to a closing test ----------------------------------------------------------

    /**
     * A test is closing: if it takes scheduled coverage, merge the shapes of the intervals that
     * overlap {@code [store start, now]} and what executions still running have recorded so far.
     *
     * <p>A test takes scheduled coverage if it claimed it, or with {@code scheduleAttribution=all} if
     * it was stopped explicitly or was started through the control plane. A tracer store left over at
     * shutdown is not a test and takes nothing.
     */
    @Override
    public void onTestClosing(TestStore store, long nowMillis, boolean explicitStop) {
        try {
            if (store == null) return;
            boolean takes = store.claimsScheduled()
                    || (attributeAll && (explicitStop || hasSource(store.keySource(), "control")));
            if (takes) mergeInto(store, store.startedAtMillis(), nowMillis);
        } catch (Throwable t) {
            swallowed();
        }
    }

    private static boolean hasSource(String keySource, String wanted) {
        if (keySource == null) return false;
        for (String source : keySource.split(",")) {
            if (wanted.equals(source)) return true;
        }
        return false;
    }

    /**
     * Merges into {@code target} every shape that ran in {@code [fromMillis, toMillis]} (an interval
     * overlaps when it starts at or before the end and ends at or after the start) and the current
     * coverage of executions still running.
     */
    void mergeInto(TestStore target, long fromMillis, long toMillis) {
        synchronized (this) {
            Set<Shape> hit = Collections.newSetFromMap(new IdentityHashMap<Shape, Boolean>());
            int runs = 0;
            for (Interval interval : intervals) {
                if (interval.start <= toMillis && interval.end >= fromMillis) {
                    runs++;
                    hit.add(interval.shape);
                }
            }
            for (Shape shape : hit) target.mergeFrom(shape.snapshot);
            for (Run run : inFlight) {
                if (run.startMillis > toMillis) continue;
                Map<Long, ClassProbes> soFar = run.store.snapshot();
                if (soFar.isEmpty()) continue;
                target.mergeFrom(soFar);
                runs++;
            }
            boolean truncated = truncatedBefore > 0L && fromMillis <= truncatedBefore;
            if (runs > 0 || truncated) {
                target.scheduledMerge(runs, hit.size(), truncated);
                metrics.scheduledRunsMerged.addAndGet(runs);
            }
        }
    }

    // ---- for tests ------------------------------------------------------------------------------

    synchronized int intervalCount() { return intervals.size(); }
    synchronized int shapeCount() { return shapes.size(); }
    synchronized int inFlightCount() { return inFlight.size(); }
    synchronized long truncatedBefore() { return truncatedBefore; }
    synchronized int unsavedCount() { return unsaved.size(); }
    Path dir() { return dir; }
}
