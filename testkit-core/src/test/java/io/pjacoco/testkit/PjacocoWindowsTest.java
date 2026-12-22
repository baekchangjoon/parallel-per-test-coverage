package io.pjacoco.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BSA-REQ-021/032: a test that covers scheduled work says so at start and leaves its time window. */
class PjacocoWindowsTest {

    @TempDir Path tmp;
    HttpServer server;
    final List<String> queries = new CopyOnWriteArrayList<String>();

    private void startControlEndpoint() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/__coverage__/test/", new HttpHandler() {
            public void handle(HttpExchange ex) throws java.io.IOException {
                queries.add(ex.getRequestURI().getPath() + "?" + ex.getRequestURI().getRawQuery());
                ex.sendResponseHeaders(200, -1);
                ex.close();
            }
        });
        server.start();
        System.setProperty(Pjacoco.CONTROL_URL_PROPERTY, "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(Pjacoco.CONTROL_URL_PROPERTY);
        System.clearProperty(Pjacoco.TEST_WINDOWS_PROPERTY);
        if (server != null) server.stop(0);
    }

    private List<String> windowLines(Path dir) throws Exception {
        List<String> lines = new ArrayList<String>();
        if (!Files.isDirectory(dir)) return lines;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "windows-*.tsv")) {
            for (Path p : ds) lines.addAll(Files.readAllLines(p, StandardCharsets.UTF_8));
        }
        return lines;
    }

    @Test
    @DisplayName("BSA-REQ-021: a scheduled test sends scheduled=true and its window is written")
    void scheduledTestSendsTheFlagAndWritesItsWindow() throws Exception {
        startControlEndpoint();
        Path dir = tmp.resolve("not/yet/there");
        System.setProperty(Pjacoco.TEST_WINDOWS_PROPERTY, dir.toString());
        long before = System.currentTimeMillis();

        Pjacoco.start("com.x.JobIT#cancels", "s1", true);
        Pjacoco.stop("com.x.JobIT#cancels", "passed");

        long after = System.currentTimeMillis();
        assertEquals("/__coverage__/test/start?testId=com.x.JobIT%23cancels&shardId=s1&scheduled=true", queries.get(0));
        assertEquals("/__coverage__/test/stop?testId=com.x.JobIT%23cancels&result=passed", queries.get(1));
        List<String> lines = windowLines(dir);
        assertEquals(1, lines.size(), "the directory was created and holds one line");
        String[] parts = lines.get(0).split("\t");
        assertEquals(3, parts.length);
        long start = Long.parseLong(parts[0]);
        long end = Long.parseLong(parts[1]);
        assertTrue(before <= start && start <= end && end <= after, lines.get(0));
        assertEquals("com.x.JobIT#cancels", parts[2]);
    }

    @Test
    @DisplayName("BSA-REQ-021: a test that is not marked changes nothing")
    void plainTestSendsNoFlagAndWritesNoWindow() throws Exception {
        startControlEndpoint();
        System.setProperty(Pjacoco.TEST_WINDOWS_PROPERTY, tmp.toString());

        Pjacoco.start("com.x.PlainIT#m", null);
        Pjacoco.stop("com.x.PlainIT#m", "passed");
        Pjacoco.start("com.x.PlainIT#n", null, false);
        Pjacoco.stop("com.x.PlainIT#n", "passed");

        assertEquals("/__coverage__/test/start?testId=com.x.PlainIT%23m", queries.get(0));
        assertEquals("/__coverage__/test/start?testId=com.x.PlainIT%23n", queries.get(2));
        assertTrue(windowLines(tmp).isEmpty());
    }

    @Test
    @DisplayName("BSA-REQ-032: the window is written with no control endpoint (tracer mode)")
    void windowIsWrittenWithoutAControlUrl() throws Exception {
        System.setProperty(Pjacoco.TEST_WINDOWS_PROPERTY, tmp.toString());
        assertFalse(Pjacoco.enabled());

        Pjacoco.start("com.x.TraceIT#m", null, true);
        Pjacoco.stop("com.x.TraceIT#m", "passed");

        assertEquals(1, windowLines(tmp).size());
    }

    @Test
    void withoutThePropertyNoWindowIsWritten() throws Exception {
        Pjacoco.start("com.x.T#m", null, true);
        Pjacoco.stop("com.x.T#m", "passed");
        assertTrue(windowLines(tmp).isEmpty());
    }

    @Test
    void stopWithoutAScheduledStartWritesNothingAndASecondStopWritesNothingMore() throws Exception {
        System.setProperty(Pjacoco.TEST_WINDOWS_PROPERTY, tmp.toString());
        Pjacoco.stop("com.x.Never#started", "passed");
        Pjacoco.start("com.x.T#m", null, true);
        Pjacoco.stop("com.x.T#m", "passed");
        Pjacoco.stop("com.x.T#m", "passed");
        assertEquals(1, windowLines(tmp).size());
    }

    @Test
    @DisplayName("BSA-REQ-032: a testId that would break the line format is not written")
    void testIdWithATabOrNewlineIsNotWritten() throws Exception {
        System.setProperty(Pjacoco.TEST_WINDOWS_PROPERTY, tmp.toString());
        Pjacoco.start("bad\tid", null, true);
        Pjacoco.stop("bad\tid", "passed");
        Pjacoco.start("bad\nid", null, true);
        Pjacoco.stop("bad\nid", "passed");
        assertTrue(windowLines(tmp).isEmpty());
    }

    @Test
    @DisplayName("BSA-REQ-032: parallel tests each get one well-formed line with their own start and end")
    void parallelTestsWriteWholeLinesWithMatchingPairs() throws Exception {
        System.setProperty(Pjacoco.TEST_WINDOWS_PROPERTY, tmp.toString());
        final int threads = 8;
        final int perThread = 50;
        final CountDownLatch go = new CountDownLatch(1);
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            workers[t] = new Thread(new Runnable() {
                public void run() {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    for (int i = 0; i < perThread; i++) {
                        String testId = "com.x.ParallelIT#t" + id + "[" + i + "]";
                        Pjacoco.start(testId, null, true);
                        Pjacoco.stop(testId, "passed");
                    }
                }
            });
            workers[t].start();
        }
        go.countDown();
        for (Thread w : workers) w.join(30000);

        List<String> lines = windowLines(tmp);
        assertEquals(threads * perThread, lines.size());
        Set<String> ids = new HashSet<String>();
        for (String line : lines) {
            String[] parts = line.split("\t");
            assertEquals(3, parts.length, line);
            assertTrue(Long.parseLong(parts[0]) <= Long.parseLong(parts[1]), line);
            assertTrue(parts[2].startsWith("com.x.ParallelIT#t"), line);
            ids.add(parts[2]);
        }
        assertEquals(threads * perThread, ids.size(), "one line per test, none lost or merged");
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(tmp, "windows-*.tsv")) {
            int files = 0;
            for (Path ignored : ds) files++;
            assertEquals(1, files, "one file per JVM");
        }
    }
}
