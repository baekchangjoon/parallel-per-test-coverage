package io.pjacoco.agent.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BSA with the REAL shaded agent in a child JVM ({@code sample.schedule.BsaChild}): a Spring
 * {@code @Scheduled} job running on the scheduler's own thread is attributed to the test that covers
 * scheduled work, and a Kafka batch listener call is attributed to the tests named in its records.
 * The second test runs the same child without the options: the same coverage then reaches no test,
 * which is what these features change.
 */
@Tag("e2e")
class BatchAndScheduleForkedE2E {

    private static final String P = "sample/schedule/BsaChild$";

    private static Set<String> classes(Path exec) throws Exception {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(exec.toFile());
        Set<String> names = new HashSet<String>();
        for (ExecutionData d : loader.getExecutionDataStore().getContents()) {
            if (d.hasHits()) names.add(d.getName());
        }
        return names;
    }

    /** Library jars and the fixtures; the agent's own classes come only from the -javaagent jar. */
    private static String childClasspath() {
        StringBuilder cp = new StringBuilder();
        for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String n = e.replace('\\', '/');
            boolean agentOwn = n.contains("/agent/build/classes/java/main") || n.contains("/agent/build/classes/java/test")
                    || n.contains("/agent/build/resources/") || n.endsWith("pjacoco-agent.jar");
            if (agentOwn) continue;
            if (cp.length() > 0) cp.append(File.pathSeparator);
            cp.append(e);
        }
        return cp.toString();
    }

    /** Runs the child with {@code extraOptions} appended to the agent options; returns its log. */
    private static String runChild(Path out, Path tmp, String extraOptions) throws Exception {
        String agentJar = System.getProperty("pjacoco.shadedJar");
        assertTrue(agentJar != null && new File(agentJar).isFile(),
                "pjacoco.shadedJar must point at the built agent jar, got: " + agentJar);
        File log = tmp.resolve("child-" + out.getFileName() + ".log").toFile();
        List<String> cmd = new ArrayList<String>();
        cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        cmd.add("-javaagent:" + agentJar + "=port=0,destfile=" + out
                + ",includes=sample.schedule.BsaChild*,unattributedExec=true" + extraOptions);
        cmd.add("-cp");
        cmd.add(childClasspath());
        cmd.add("sample.schedule.BsaChild");
        Process child = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).start();
        boolean exited;
        try {
            exited = child.waitFor(90, TimeUnit.SECONDS);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        String text = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        assertTrue(exited && child.exitValue() == 0 && text.contains("CHILD_DONE"), text);
        return text;
    }

    private static String sidecar(Path out, String testId) throws Exception {
        return new String(Files.readAllBytes(out.resolve(testId + ".json")), StandardCharsets.UTF_8);
    }

    private static List<Path> list(Path dir, String glob) throws Exception {
        List<Path> found = new ArrayList<Path>();
        if (!Files.isDirectory(dir)) return found;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) found.add(p);
        }
        return found;
    }

    @Test
    @DisplayName("BSA-REQ-002/003/020: scheduled runs and Kafka batches reach the right per-test exec")
    void scheduledRunsAndBatchesAreAttributed(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("cov");
        String log = runChild(out, tmp, ",testKeyHeader=X-Test-Id,scheduleCapture=true");

        // (1) serial: the job ran on the scheduler thread, the test that covers scheduled work has it
        Set<String> serial = classes(out.resolve("SchedIT#serial.exec"));
        assertTrue(serial.contains(P + "SerialTestWork"), serial + "\n" + log);
        assertTrue(serial.contains(P + "SerialSchedWork"), "scheduled run merged into the test: " + serial + "\n" + log);
        assertTrue(sidecar(out, "SchedIT#serial").contains("\"scheduledRuns\":"), sidecar(out, "SchedIT#serial"));

        // (2) parallel: only the test that asked for scheduled coverage gets it
        assertTrue(classes(out.resolve("SchedIT#claims.exec")).contains(P + "ParSchedWork"), log);
        Path plain = out.resolve("SchedIT#plain.exec");
        assertFalse(Files.exists(plain) && classes(plain).contains(P + "ParSchedWork"),
                "a test that did not ask for scheduled coverage is not given any");

        // (3) a batch whose records all name test a, delivered while a and b are both active
        Set<String> a = classes(out.resolve("KafkaIT#a.exec"));
        Set<String> b = classes(out.resolve("KafkaIT#b.exec"));
        assertTrue(a.contains(P + "BatchSingleWork"), a + "\n" + log);
        assertFalse(b.contains(P + "BatchSingleWork"), b.toString());

        // (4) a batch with records of both tests is shared by both, and says so
        assertTrue(a.contains(P + "BatchMixedWork"), a.toString());
        assertTrue(b.contains(P + "BatchMixedWork"), b.toString());
        assertTrue(sidecar(out, "KafkaIT#a").contains("\"sharedBatches\":1"), sidecar(out, "KafkaIT#a"));
        assertTrue(sidecar(out, "KafkaIT#b").contains("\"sharedBatches\":1"), sidecar(out, "KafkaIT#b"));

        // the scheduled runs themselves live under _scheduled/, never among the per-test execs
        Path scheduled = out.resolve("_scheduled");
        assertFalse(list(scheduled, "*.exec").isEmpty(), "shape execs: " + log);
        List<String> index = new ArrayList<String>();
        for (Path segment : list(scheduled, "runs-*.tsv")) index.addAll(Files.readAllLines(segment, StandardCharsets.UTF_8));
        assertFalse(index.isEmpty(), "the index was flushed at shutdown");
        for (String line : index) {
            String stem = line.split("\t")[2];
            assertTrue(Files.isRegularFile(scheduled.resolve(stem + ".exec")), "index names an exec that exists: " + line);
        }
        Set<String> topLevel = new TreeSet<String>();
        for (Path p : list(out, "*.exec")) topLevel.add(p.getFileName().toString());
        topLevel.remove("SchedIT#plain.exec");          // present only if that test recorded anything
        assertEquals(new TreeSet<String>(java.util.Arrays.asList("KafkaIT#a.exec", "KafkaIT#b.exec",
                "SchedIT#claims.exec", "SchedIT#serial.exec", "aggregate.exec")), topLevel);

        // nothing of it was left as a context-less drop
        for (Path diagnostic : list(out.resolve("_diagnostics"), "*.exec")) {
            Set<String> dropped = classes(diagnostic);
            for (String work : new String[] {"SerialSchedWork", "ParSchedWork", "BatchSingleWork", "BatchMixedWork"}) {
                assertFalse(dropped.contains(P + work), diagnostic.getFileName() + " still holds " + work);
            }
        }
        assertTrue(log.contains("mixedBatches=1"), log);
    }

    @Test
    @DisplayName("BSA-REQ-040: without the options the same coverage reaches no test (what the features change)")
    void withoutTheOptionsTheSameCoverageReachesNoTest(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("cov-off");
        String log = runChild(out, tmp, "");

        assertFalse(classes(out.resolve("SchedIT#serial.exec")).contains(P + "SerialSchedWork"), log);
        Path claims = out.resolve("SchedIT#claims.exec");
        assertFalse(Files.exists(claims) && classes(claims).contains(P + "ParSchedWork"));
        for (String test : new String[] {"KafkaIT#a", "KafkaIT#b"}) {
            Path exec = out.resolve(test + ".exec");
            if (!Files.exists(exec)) continue;
            assertFalse(classes(exec).contains(P + "BatchSingleWork"), test);
            assertFalse(classes(exec).contains(P + "BatchMixedWork"), test);
        }
        assertFalse(Files.exists(out.resolve("_scheduled")), "nothing is captured when scheduleCapture is off");
        assertTrue(classes(out.resolve("aggregate.exec")).contains(P + "SerialSchedWork"), "the code did run");
    }
}
