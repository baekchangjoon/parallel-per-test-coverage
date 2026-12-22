package io.pjacoco.agent.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.store.ClassProbes;
import io.pjacoco.agent.store.TestStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BSA: sidecar fields for merged-in coverage, and the snapshot writer used for scheduled shapes. */
class ExecWriterAttributionFieldsTest {

    private static String sidecar(Path dir, TestStore store) throws Exception {
        new ExecWriter().write(dir, store, "passed", null, 2000L);
        return new String(Files.readAllBytes(dir.resolve(store.testId() + ".json")), "UTF-8");
    }

    @Test
    @DisplayName("BSA-REQ-022: a store with nothing merged keeps the sidecar as before")
    void noFieldsWhenNothingWasMerged(@TempDir Path dir) throws Exception {
        TestStore store = new TestStore("T", 1000L, null);
        store.record(1L, "com/example/C", 0, 1);
        String json = sidecar(dir, store);
        assertFalse(json.contains("sharedBatches"), json);
        assertFalse(json.contains("scheduledRuns"), json);
        assertFalse(json.contains("scheduledShapes"), json);
        assertFalse(json.contains("scheduledRunsTruncated"), json);
    }

    @Test
    @DisplayName("BSA-REQ-022: merged-in coverage is reported in the sidecar")
    void fieldsWhenCoverageWasMerged(@TempDir Path dir) throws Exception {
        TestStore store = new TestStore("T", 1000L, null);
        store.record(1L, "com/example/C", 0, 1);
        store.recordSharedBatch();
        store.scheduledMerge(4, 2, true);
        String json = sidecar(dir, store);
        assertTrue(json.contains("\"sharedBatches\":1"), json);
        assertTrue(json.contains("\"scheduledRuns\":4"), json);
        assertTrue(json.contains("\"scheduledShapes\":2"), json);
        assertTrue(json.contains("\"scheduledRunsTruncated\":true"), json);
    }

    @Test
    @DisplayName("BSA-REQ-013: writeSnapshot writes a readable exec under the given name")
    void writeSnapshotWritesAReadableExec(@TempDir Path dir) throws Exception {
        Map<Long, ClassProbes> snap = new LinkedHashMap<Long, ClassProbes>();
        snap.put(5L, new ClassProbes("com/example/Job", new boolean[] {true, false}));
        Path out = dir.resolve("_scheduled");

        new ExecWriter().writeSnapshot(out, "com.example.Job#tick-abc", snap, 10L, 20L);

        ExecFileLoader loader = new ExecFileLoader();
        loader.load(out.resolve("com.example.Job#tick-abc.exec").toFile());
        ExecutionData data = loader.getExecutionDataStore().get(5L);
        assertEquals("com/example/Job", data.getName());
        assertTrue(data.getProbes()[0]);
        assertFalse(data.getProbes()[1]);
        assertEquals("com.example.Job#tick-abc", loader.getSessionInfoStore().getInfos().get(0).getId());
        try (java.util.stream.Stream<Path> files = Files.list(out)) {
            assertEquals(1L, files.count(), "no temp file left behind");
        }
    }

    @Test
    @DisplayName("BSA-REQ-013: writeSnapshot refuses a name that leaves the directory")
    void writeSnapshotRefusesAPathEscape(@TempDir Path dir) {
        final Map<Long, ClassProbes> snap = new LinkedHashMap<Long, ClassProbes>();
        final Path out = dir.resolve("_scheduled");
        assertThrows(IOException.class,
                () -> new ExecWriter().writeSnapshot(out, "../escape", snap, 1L, 2L));
        assertFalse(Files.exists(dir.resolve("escape.exec")));
    }
}
