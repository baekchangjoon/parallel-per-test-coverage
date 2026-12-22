package io.pjacoco.agent.output;

import io.pjacoco.agent.mapping.TestIdMappingRegistry;
import io.pjacoco.agent.mapping.TraceMapping;
import io.pjacoco.agent.observability.Metrics;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CLI entrypoint for the distributed-merge step (REQ-015).
 *
 * <p>Usage:
 * <pre>
 *   java -cp ... io.pjacoco.agent.output.TraceMergeMain \
 *       --map &lt;trace-map.properties&gt; \
 *       --report &lt;report-dir&gt; \
 *       [--drain-wait-ms &lt;ms&gt;]         # default 15000
 *       (--shared &lt;shared-volume-dir&gt; | --service-dir name=path [--service-dir ...])
 *       [--test-windows &lt;file-or-dir&gt;]  # start&lt;TAB&gt;end&lt;TAB&gt;testId lines; merges scheduled runs (BSA)
 *       [--schedule-slack-ms &lt;ms&gt;]      # widen each test window; default 0
 * </pre>
 *
 * <p>With {@code --test-windows}, after the trace merge each service's scheduled-run coverage
 * ({@code <serviceDir>/_scheduled/}) is merged into the tests whose window it overlaps; see
 * {@link ScheduledWindowMerger}.
 *
 * <p>Exit codes: 0 = success, 2 = argument/usage error, 1 = execution error.
 */
public final class TraceMergeMain {

    private TraceMergeMain() {}

    /**
     * Standard main: delegates to {@link #run}, then calls {@code System.exit} with the result code.
     */
    public static void main(String[] args) {
        System.exit(run(args));
    }

    /**
     * Parses {@code args}, loads the trace mapping, and invokes the appropriate merge mode.
     *
     * @return 0 on success; 2 on argument/usage error; 1 on execution error.
     */
    public static int run(String[] args) {
        // ---- Argument parsing ----
        String mapArg = null;
        String reportArg = null;
        long drainWaitMs = 15_000L;
        String sharedArg = null;
        List<String> serviceDirArgs = new ArrayList<String>();
        String windowsArg = null;
        long scheduleSlackMs = 0L;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--map".equals(a)) {
                if (i + 1 >= args.length) return usage("--map requires a value");
                mapArg = args[++i];
            } else if ("--report".equals(a)) {
                if (i + 1 >= args.length) return usage("--report requires a value");
                reportArg = args[++i];
            } else if ("--drain-wait-ms".equals(a)) {
                if (i + 1 >= args.length) return usage("--drain-wait-ms requires a value");
                try {
                    drainWaitMs = Long.parseLong(args[++i]);
                } catch (NumberFormatException e) {
                    return usage("--drain-wait-ms must be a number: " + args[i]);
                }
            } else if ("--shared".equals(a)) {
                if (i + 1 >= args.length) return usage("--shared requires a value");
                sharedArg = args[++i];
            } else if ("--test-windows".equals(a)) {
                if (i + 1 >= args.length) return usage("--test-windows requires a value");
                windowsArg = args[++i];
            } else if ("--schedule-slack-ms".equals(a)) {
                if (i + 1 >= args.length) return usage("--schedule-slack-ms requires a value");
                try {
                    scheduleSlackMs = Long.parseLong(args[++i]);
                } catch (NumberFormatException e) {
                    return usage("--schedule-slack-ms must be a number: " + args[i]);
                }
                if (scheduleSlackMs < 0L) return usage("--schedule-slack-ms must not be negative: " + args[i]);
            } else if ("--service-dir".equals(a)) {
                if (i + 1 >= args.length) return usage("--service-dir requires a value");
                serviceDirArgs.add(args[++i]);
            } else {
                return usage("Unknown argument: " + a);
            }
        }

        // Required args
        if (mapArg == null) return usage("--map is required");
        if (reportArg == null) return usage("--report is required");

        // Exactly one input mode
        boolean hasShared = sharedArg != null;
        boolean hasServiceDirs = !serviceDirArgs.isEmpty();

        if (hasShared && hasServiceDirs) {
            return usage("--shared and --service-dir are mutually exclusive; specify exactly one");
        }
        if (!hasShared && !hasServiceDirs) {
            return usage("Specify exactly one input mode: --shared <dir> or --service-dir name=path");
        }

        // ---- Load trace mapping ----
        TraceMapping mapping;
        try {
            mapping = TestIdMappingRegistry.loadFrom(Paths.get(mapArg));
        } catch (Exception e) {
            System.err.println("[pjacoco] failed to load trace map '" + mapArg + "': " + e);
            return 1;
        }

        Metrics metrics = new Metrics();

        // ---- Load test windows (optional) ----
        List<ScheduledWindowMerger.Window> windows = null;
        ScheduledWindowMerger.Result scheduled = new ScheduledWindowMerger.Result();
        if (windowsArg != null) {
            try {
                windows = ScheduledWindowMerger.readWindows(Paths.get(windowsArg), scheduled);
            } catch (Exception e) {
                System.err.println("[pjacoco] failed to load test windows '" + windowsArg + "': " + e);
                return 1;
            }
        }

        // Service directories for the scheduled-run merge, resolved the way each mode resolves them.
        Map<String, java.nio.file.Path> scheduleServiceDirs = new LinkedHashMap<String, java.nio.file.Path>();

        // ---- Dispatch to the appropriate merge mode ----
        try {
            if (hasShared) {
                new DistributedCollector().collectAfterDrain(
                    Paths.get(sharedArg),
                    mapping,
                    Paths.get(reportArg),
                    drainWaitMs,
                    DistributedCollector.THREAD_SLEEP,
                    metrics);
                if (windows != null) discoverServiceDirs(Paths.get(sharedArg), scheduleServiceDirs);
            } else {
                // Build service map from repeated --service-dir name=path
                Map<String, java.nio.file.Path> serviceDirs =
                    new LinkedHashMap<String, java.nio.file.Path>();
                for (String spec : serviceDirArgs) {
                    int eq = spec.indexOf('=');
                    if (eq < 1) return usage("--service-dir value must be name=path; got: " + spec);
                    String name = spec.substring(0, eq);
                    String path = spec.substring(eq + 1);
                    serviceDirs.put(name, Paths.get(path));
                }
                new DistributedCoverageMerger().merge(serviceDirs, mapping, Paths.get(reportArg), metrics);
                scheduleServiceDirs.putAll(serviceDirs);
            }
            if (windows != null) {
                mergeScheduledRuns(scheduleServiceDirs, windows, scheduleSlackMs, Paths.get(reportArg), scheduled);
            }
        } catch (Exception e) {
            System.err.println("[pjacoco] merge failed: " + e);
            return 1;
        }

        return 0;
    }

    /** Sub-directories of the shared volume, as {@link DistributedCollector} discovers them. */
    private static void discoverServiceDirs(java.nio.file.Path shared, Map<String, java.nio.file.Path> out) {
        if (!java.nio.file.Files.isDirectory(shared)) return;
        try (java.nio.file.DirectoryStream<java.nio.file.Path> stream = java.nio.file.Files.newDirectoryStream(shared)) {
            for (java.nio.file.Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || !java.nio.file.Files.isDirectory(entry)) continue;
                out.put(name, entry);
            }
        } catch (Exception e) {
            System.err.println("[pjacoco] failed to list shared volume '" + shared + "': " + e);
        }
    }

    /** Best-effort per service, like the trace merge: one broken service does not stop the others. */
    private static void mergeScheduledRuns(Map<String, java.nio.file.Path> serviceDirs,
            List<ScheduledWindowMerger.Window> windows, long slackMillis, java.nio.file.Path reportDir,
            ScheduledWindowMerger.Result result) {
        ScheduledWindowMerger merger = new ScheduledWindowMerger();
        for (Map.Entry<String, java.nio.file.Path> e : serviceDirs.entrySet()) {
            try {
                merger.merge(e.getValue(), windows, slackMillis, reportDir.resolve(e.getKey()), result);
            } catch (Throwable t) {
                System.err.println("[pjacoco] scheduled-run merge failed for service '" + e.getKey() + "': " + t);
            }
        }
        System.err.println("[pjacoco] scheduled runs: merged into " + result.testsMerged + " test exec(s)"
                + (result.malformedLines > 0 ? ", " + result.malformedLines + " malformed line(s) skipped" : "")
                + (result.unsafeNames > 0 ? ", " + result.unsafeNames + " unsafe name(s) skipped" : "")
                + (result.unreadableExecs > 0 ? ", " + result.unreadableExecs + " unreadable exec(s) skipped" : "")
                + (result.truncatedWindows > 0 ? ", " + result.truncatedWindows
                        + " window(s) start before the retained index (#dropped-before): may be incomplete" : ""));
    }

    /** Prints a usage message to stderr and returns exit code 2. */
    private static int usage(String message) {
        System.err.println("[pjacoco] " + message);
        System.err.println("Usage: TraceMergeMain --map <props> --report <dir> [--drain-wait-ms <ms>]");
        System.err.println("       (--shared <dir> | --service-dir name=path [--service-dir ...])");
        System.err.println("       [--test-windows <file-or-dir>] [--schedule-slack-ms <ms>]");
        return 2;
    }
}
