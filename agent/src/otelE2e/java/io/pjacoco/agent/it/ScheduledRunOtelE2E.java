package io.pjacoco.agent.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BSA-REQ-010/011/020 with the REAL OpenTelemetry javaagent: a Spring scheduled method, run by a real
 * Spring scheduler in a forked JVM that carries both agents, reaches the exec of the test that covers
 * scheduled work.
 *
 * <p>This is the regression test for a defect found by running against real services: with the
 * OpenTelemetry agent attached, the schedule weave failed on {@code ScheduledMethodRunnable} (the
 * agent gives every {@code Runnable} an interface generated at run time, which has no class file)
 * and the failure was silent, so no scheduled run was captured at all.
 *
 * <p>Skipped, like {@code OtelWeaveE2E}, when {@code pjacoco.otelAgent} does not name the agent jar.
 */
@Tag("otelE2e")
class ScheduledRunOtelE2E {

    private static final String JOB = "com/example/otelsut/ScheduledSut$ReportJob";
    private static final int CONTROL_PORT = 6315;

    @Test
    @DisplayName("BSA-REQ-020: a Spring scheduled run under the OTel javaagent reaches the claiming test")
    void scheduledRunUnderTheOtelAgentReachesTheClaimingTest(@TempDir Path tmp) throws Exception {
        String otelJar = System.getProperty("pjacoco.otelAgent");
        assumeTrue(otelJar != null && !otelJar.isEmpty() && new File(otelJar).isFile(),
                "pjacoco.otelAgent does not name the OTel agent jar — skipping (normal without it)");
        String shadedJar = System.getProperty("pjacoco.shadedJar");
        assertTrue(shadedJar != null && new File(shadedJar).isFile(), "pjacoco.shadedJar: " + shadedJar);
        Path out = tmp.resolve("cov");

        List<String> cmd = new ArrayList<String>();
        cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        cmd.add("-javaagent:" + otelJar);                 // OTel first, as documented
        cmd.add("-Dotel.traces.exporter=none");
        cmd.add("-Dotel.metrics.exporter=none");
        cmd.add("-Dotel.logs.exporter=none");
        cmd.add("-javaagent:" + shadedJar + "=destfile=" + out.toAbsolutePath()
                + ",traceKeyAutoCreate=true,scheduleCapture=true,port=" + CONTROL_PORT
                + ",includes=com.example.otelsut.*");
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add("com.example.otelsut.ScheduledSut");
        Process sut = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuffer log = new StringBuffer();
        drain(sut.getInputStream(), log);
        try {
            assertTrue(await(log, "SCHEDULER_STARTED", 0, 60000), "SUT did not start:\n" + log);

            assertEquals(200, post("start?testId=OtelSchedIT%23claims&scheduled=true"), log.toString());
            assertEquals(200, post("start?testId=OtelSchedIT%23plain"), log.toString());
            int ticksAtStart = ticks(log);
            assertTrue(await(log, null, ticksAtStart + 3, 30000), "no scheduled run during the test:\n" + log);
            assertEquals(200, post("stop?testId=OtelSchedIT%23claims&result=passed"), log.toString());
            post("stop?testId=OtelSchedIT%23plain&result=passed");
        } finally {
            sut.destroyForcibly();
            sut.waitFor(10, TimeUnit.SECONDS);
        }

        assertFalse(log.toString().contains("schedule weave failed"), log.toString());
        Path claims = out.resolve("OtelSchedIT#claims.exec");
        assertTrue(Files.isRegularFile(claims), "the claiming test has an exec. Files: " + list(out) + "\n" + log);
        assertTrue(classes(claims).contains(JOB),
                "the scheduled method's class is in the claiming test's exec: " + classes(claims) + "\n" + log);
        Path plain = out.resolve("OtelSchedIT#plain.exec");
        assertFalse(Files.exists(plain) && classes(plain).contains(JOB),
                "a test that did not claim scheduled coverage is given none");
        List<Path> shapes = list(out.resolve("_scheduled"));
        assertNotNull(shapes);
        boolean shapeWithJob = false;
        for (Path p : shapes) {
            if (p.toString().endsWith(".exec")) shapeWithJob |= classes(p).contains(JOB);
        }
        assertTrue(shapeWithJob, "the run was captured under _scheduled/: " + shapes);
    }

    private static int post(String pathAndQuery) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + CONTROL_PORT + "/__coverage__/test/" + pathAndQuery).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        try {
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    /** Highest {@code TICK=<n>} printed so far. */
    private static int ticks(StringBuffer log) {
        int max = 0;
        for (String line : log.toString().split("\n")) {
            if (line.startsWith("TICK=")) {
                try {
                    max = Math.max(max, Integer.parseInt(line.substring(5).trim()));
                } catch (NumberFormatException ignored) { }
            }
        }
        return max;
    }

    /** Waits for {@code text} in the log (if not null) and for at least {@code minTicks} ticks. */
    private static boolean await(StringBuffer log, String text, int minTicks, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if ((text == null || log.toString().contains(text)) && ticks(log) >= minTicks) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private static void drain(final InputStream in, final StringBuffer sink) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
                    String line;
                    while ((line = r.readLine()) != null) sink.append(line).append('\n');
                } catch (Exception ignored) { }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static Set<String> classes(Path exec) throws Exception {
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(exec.toFile());
        Set<String> names = new HashSet<String>();
        for (ExecutionData d : loader.getExecutionDataStore().getContents()) {
            if (d.hasHits()) names.add(d.getName());
        }
        return names;
    }

    private static List<Path> list(Path dir) throws Exception {
        List<Path> found = new ArrayList<Path>();
        if (!Files.isDirectory(dir)) return found;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) found.add(p);
        }
        return found;
    }
}
