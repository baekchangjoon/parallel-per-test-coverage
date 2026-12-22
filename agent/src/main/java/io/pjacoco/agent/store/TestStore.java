package io.pjacoco.agent.store;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Per-testId accumulated coverage: classId -&gt; ClassProbes (jacoco probe scheme). */
public final class TestStore {
    private final String testId;
    private final long startedAtMillis;
    private final String shardId;            // nullable
    private volatile int retryCount;
    // classId -> ClassProbes. boolean[] writes are benign races (same property JaCoCo relies on).
    private final ConcurrentHashMap<Long, ClassProbes> byClass = new ConcurrentHashMap<Long, ClassProbes>();
    private long writes;                      // plain long: clock-free hot-path activity signal
    private volatile long lastActivityMillis; // reaper-written, enforceCap-read; init = startedAtMillis
    private final AtomicLong droppedProbes = new AtomicLong();   // probes lost on no-context threads, attributed here

    // ---- diagnostics carried into the sidecar (issue #4). None of these is touched per probe except
    // firstProbeAtMillis, which is stamped only on the already-slow "first probe of a new class" branch.
    /** How many times this key's store was evicted (reaper / cap / stop) and then recreated in this JVM.
     *  0 = first store for the key. A store with generation &gt; 0 merges into the existing exec (issue #1). */
    private volatile int generation;
    /** Exec flushes for this key, cumulative across generations (seeded from the evicted predecessor). */
    private final AtomicInteger flushCount = new AtomicInteger();
    /** Wall-clock time of the first recorded probe (0 = none yet). Exact: stamped on the first-class branch. */
    private volatile long firstProbeAtMillis;
    /** Best-effort upper bound of the last recorded probe (0 = none observed): the time at which new
     *  writes were last observed by the reaper or a flush. Resolution = reaper tick / flush time. */
    private volatile long lastProbeAtMillis;
    private long lastObservedWrites;
    /** How the key reached the agent (control, header, otel, brave, baggage, trace, auto ...), in
     *  first-seen order. Written on activation (per request), never per probe. */
    private final java.util.Set<String> keySources =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    public TestStore(String testId, long startedAtMillis, String shardId) {
        this.testId = testId;
        this.startedAtMillis = startedAtMillis;
        this.shardId = shardId;
        this.lastActivityMillis = startedAtMillis;
    }

    public void record(long classId, String className, int probeId, int probeCount) {
        ClassProbes cp = byClass.get(classId);
        if (cp == null) {
            if (firstProbeAtMillis == 0L) firstProbeAtMillis = System.currentTimeMillis();
            ClassProbes created = new ClassProbes(className, new boolean[probeCount]);
            ClassProbes prev = byClass.putIfAbsent(classId, created);
            cp = (prev != null) ? prev : created;
        }
        boolean[] p = cp.probes();
        if (probeId >= 0 && probeId < p.length) {
            p[probeId] = true;
        }
        writes++;
    }

    /** Deep copy so a late write during flush cannot corrupt serialization. */
    public Map<Long, ClassProbes> snapshot() {
        Map<Long, ClassProbes> out = new LinkedHashMap<Long, ClassProbes>();
        for (Map.Entry<Long, ClassProbes> e : byClass.entrySet()) {
            boolean[] src = e.getValue().probes();
            out.put(e.getKey(), new ClassProbes(e.getValue().className(), src.clone()));
        }
        return out;
    }

    public int classCount() { return byClass.size(); }
    public String testId() { return testId; }
    public long startedAtMillis() { return startedAtMillis; }
    public String shardId() { return shardId; }
    public int retryCount() { return retryCount; }
    public void incrementRetry() { retryCount++; }
    public long writes() { return writes; }
    public long lastActivityMillis() { return lastActivityMillis; }
    public void lastActivityMillis(long millis) { this.lastActivityMillis = millis; }

    /** Called by DropAttributor when a no-context probe is attributed to this active store (exact path only). */
    public void recordDrop() { droppedProbes.incrementAndGet(); }
    public long droppedProbes() { return droppedProbes.get(); }

    // ---- diagnostics (issue #4) -----------------------------------------------------------------

    public int generation() { return generation; }
    public int flushCount() { return flushCount.get(); }
    public long firstProbeAtMillis() { return firstProbeAtMillis; }
    public long lastProbeAtMillis() { return lastProbeAtMillis; }

    /** Comma-joined key sources in first-seen order, or null if none was recorded. */
    public String keySource() {
        synchronized (keySources) {
            if (keySources.isEmpty()) return null;
            StringBuilder b = new StringBuilder();
            for (String s : keySources) {
                if (b.length() > 0) b.append(',');
                b.append(s);
            }
            return b.toString();
        }
    }

    /** Record how this store was reached (no-op for null). Called on activation, not per probe. */
    public void addKeySource(String source) {
        if (source != null) keySources.add(source);
    }

    /** Seed a recreated store from its evicted predecessor (same key, same JVM). */
    void continueFrom(int generation, int priorFlushCount, long firstProbeAtMillis, long lastProbeAtMillis,
                      String priorKeySource) {
        this.generation = generation;
        this.flushCount.set(priorFlushCount);
        if (firstProbeAtMillis > 0L) this.firstProbeAtMillis = firstProbeAtMillis;
        if (lastProbeAtMillis > 0L) this.lastProbeAtMillis = lastProbeAtMillis;
        if (priorKeySource != null) {
            for (String s : priorKeySource.split(",")) addKeySource(s);
        }
    }

    /** Called by whoever observes the store with a clock (reaper tick, flush): if probes arrived
     *  since the last observation, stamp {@code lastProbeAtMillis = now}. {@code firstProbeAtMillis} is
     *  stamped from the wall clock on the hot path while {@code now} comes from the registry's clock;
     *  the stamp never goes below the first probe, so the sidecar never reports last &lt; first. */
    public synchronized void observeActivity(long now) {
        long w = writes;
        if (w != lastObservedWrites) {
            lastObservedWrites = w;
            lastProbeAtMillis = Math.max(now, firstProbeAtMillis);
        }
    }

    /** Count one exec flush; returns the new cumulative count. */
    public int markFlushed() { return flushCount.incrementAndGet(); }

    // ---- merging coverage collected elsewhere (BSA: mixed batches, scheduled runs) ------------------
    // None of this is on the probe hot path: record() above is unchanged.

    /** Temporary stores whose coverage will be merged into this one when their work ends. */
    private final java.util.ArrayList<TestStore> liveSources = new java.util.ArrayList<TestStore>(0);
    /** Set by {@link #absorbLiveSources()}: the test is closing, later attach/detach calls are no-ops. */
    private boolean liveSourcesClosed;
    private final AtomicInteger sharedBatches = new AtomicInteger();
    private volatile boolean claimsScheduled;
    private volatile int scheduledRuns;
    private volatile int scheduledShapes;
    private volatile boolean scheduledRunsTruncated;

    /**
     * OR-merges {@code snapshot} into this store. A class this store has not seen is copied; a class
     * with the same id but a different probe count (redefined class) is skipped.
     */
    public void mergeFrom(Map<Long, ClassProbes> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) return;
        boolean merged = false;
        for (Map.Entry<Long, ClassProbes> e : snapshot.entrySet()) {
            boolean[] src = e.getValue().probes();
            ClassProbes mine = byClass.get(e.getKey());
            if (mine == null) {
                ClassProbes created = new ClassProbes(e.getValue().className(), src.clone());
                mine = byClass.putIfAbsent(e.getKey(), created);
                if (mine == null) {
                    merged = true;
                    continue;
                }
            }
            boolean[] dst = mine.probes();
            if (dst.length != src.length) continue;
            for (int i = 0; i < src.length; i++) {
                if (src[i]) dst[i] = true;
            }
            merged = true;
        }
        if (merged) {
            if (firstProbeAtMillis == 0L) firstProbeAtMillis = System.currentTimeMillis();
            writes++;
        }
    }

    /** Registers a temporary store that will be merged into this one (a mixed batch in progress). */
    public void attachLiveSource(TestStore source) {
        if (source == null) return;
        synchronized (liveSources) {
            if (!liveSourcesClosed) liveSources.add(source);
        }
    }

    /** @return true if {@code source} was still attached, i.e. the caller must merge and count it. */
    public boolean detachLiveSource(TestStore source) {
        synchronized (liveSources) {
            if (liveSourcesClosed) return false;
            for (int i = 0; i < liveSources.size(); i++) {
                if (liveSources.get(i) == source) {
                    liveSources.remove(i);
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * The test is closing: merge what every attached source has recorded so far, count each as a
     * shared batch, and refuse later attach/detach calls so the same batch is not counted twice.
     */
    public void absorbLiveSources() {
        java.util.List<TestStore> sources;
        synchronized (liveSources) {
            liveSourcesClosed = true;
            if (liveSources.isEmpty()) return;
            sources = new java.util.ArrayList<TestStore>(liveSources);
            liveSources.clear();
        }
        for (TestStore source : sources) {
            mergeFrom(source.snapshot());
            sharedBatches.incrementAndGet();
        }
    }

    public void recordSharedBatch() { sharedBatches.incrementAndGet(); }
    /** Mixed batches (2+ test keys in one listener call) whose coverage was merged into this store. */
    public int sharedBatches() { return sharedBatches.get(); }

    /** The test asked for the coverage of scheduled runs that overlap its window. */
    public boolean claimsScheduled() { return claimsScheduled; }
    public void claimScheduled() { claimsScheduled = true; }

    /** Result of the scheduled-run merge at test close (sidecar fields; zero/false = nothing merged). */
    public void scheduledMerge(int runs, int shapes, boolean truncated) {
        this.scheduledRuns = runs;
        this.scheduledShapes = shapes;
        this.scheduledRunsTruncated = truncated;
    }
    public int scheduledRuns() { return scheduledRuns; }
    public int scheduledShapes() { return scheduledShapes; }
    public boolean scheduledRunsTruncated() { return scheduledRunsTruncated; }
}
