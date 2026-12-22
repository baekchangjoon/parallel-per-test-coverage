package io.pjacoco.agent.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.store.TestKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** BSA: job names become file-name stems that are safe, stable and never shared by two jobs. */
class ScheduleNamesTest {

    @Test
    void readableNameIsKeptAndAHashIsAppended() {
        String stem = ScheduleNames.stem("com.example.billing.InvoiceJob#run");
        assertTrue(stem.startsWith("com.example.billing.InvoiceJob#run-"), stem);
        assertEquals("com.example.billing.InvoiceJob#run-".length() + 8, stem.length());
        assertEquals(stem, ScheduleNames.stem("com.example.billing.InvoiceJob#run"), "stable");
    }

    @Test
    @DisplayName("BSA-REQ-013: two long names with the same first 80 characters get different stems")
    void truncationDoesNotMergeTwoJobs() {
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < 12; i++) prefix.append("verylongpackage.");
        String a = ScheduleNames.stem(prefix + "JobA#run");
        String b = ScheduleNames.stem(prefix + "JobB#run");
        assertNotEquals(a, b);
        assertEquals(a.substring(0, 80), b.substring(0, 80), "the readable part is the same");
        assertTrue(a.length() <= 89 && b.length() <= 89);
    }

    @Test
    @DisplayName("BSA-REQ-013: replaced characters do not merge two jobs")
    void replacementDoesNotMergeTwoJobs() {
        assertNotEquals(ScheduleNames.stem("quartz-reports.daily job"), ScheduleNames.stem("quartz-reports.daily/job"));
    }

    @Test
    void generatedProxySuffixIsDroppedSoTheStemIsStableAcrossRuns() {
        String plain = ScheduleNames.stem("com.example.Job#tick");
        assertEquals(plain, ScheduleNames.stem("com.example.Job$$SpringCGLIB$$0#tick"));
        assertEquals(plain, ScheduleNames.stem("com.example.Job$$EnhancerBySpringCGLIB$$3f2a1b9c#tick"));
    }

    @Test
    void noLeadingDotAndNoDoubleDot() {
        String stem = ScheduleNames.stem("..weird...name");
        assertFalse(stem.contains(".."), stem);
        assertFalse(stem.startsWith("."), stem);
    }

    @Test
    void nullAndBlankBecomeUnknown() {
        assertTrue(ScheduleNames.stem(null).startsWith("unknown-"));
        assertEquals(ScheduleNames.stem(null), ScheduleNames.stem("   "));
    }

    @Test
    @DisplayName("BSA-REQ-013: every stem is a plain file name")
    void stemsAreSafeFileNames() {
        String[] names = {
                "com.example.Job#tick", "quartz-DEFAULT.job/../../etc", "a\\b", "한글잡#실행", "x\ny\tz",
                "/absolute/path", "..", "C:\\Windows\\job", "job with spaces", ""};
        for (String name : names) {
            String stem = ScheduleNames.stem(name);
            assertTrue(TestKeys.isSafeExternalKey(stem), name + " -> " + stem);
            assertTrue(TestKeys.isSafeExternalKey(stem + "-0123456789ab"), "with the shape suffix");
            for (int i = 0; i < stem.length(); i++) assertTrue(stem.charAt(i) < 0x7f, stem);
        }
    }
}
