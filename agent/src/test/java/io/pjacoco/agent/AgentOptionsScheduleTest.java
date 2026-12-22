package io.pjacoco.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** BSA: the three schedule options, their defaults, and how a bad value is reported. */
class AgentOptionsScheduleTest {

    @Test
    @DisplayName("BSA-REQ-010: schedule capture is off unless asked for")
    void defaults() {
        AgentOptions o = AgentOptions.empty();
        assertFalse(o.scheduleCapture());
        assertFalse(o.scheduleAttributionAll());
        assertEquals(1000L, o.scheduleCoalesceGapMillis());
        assertTrue(o.parseWarnings().isEmpty());
    }

    @Test
    void explicitValues() {
        AgentOptions o = AgentOptions.parse(
                "scheduleCapture=true,scheduleAttribution=all,scheduleCoalesceGapMillis=250");
        assertTrue(o.scheduleCapture());
        assertTrue(o.scheduleAttributionAll());
        assertEquals(250L, o.scheduleCoalesceGapMillis());
        assertTrue(o.parseWarnings().isEmpty(), o.parseWarnings().toString());
    }

    @Test
    void optinIsAcceptedWithoutAWarning() {
        AgentOptions o = AgentOptions.parse("scheduleAttribution=optin,scheduleCoalesceGapMillis=0");
        assertFalse(o.scheduleAttributionAll());
        assertEquals(0L, o.scheduleCoalesceGapMillis());
        assertTrue(o.parseWarnings().isEmpty());
    }

    @Test
    @DisplayName("BSA-REQ-021: an unknown attribution mode is reported at parse time and means optin")
    void unknownAttributionFallsBackWithAWarning() {
        AgentOptions o = AgentOptions.parse("scheduleAttribution=everything");
        assertFalse(o.scheduleAttributionAll());
        assertEquals(1, o.parseWarnings().size());
        assertTrue(o.parseWarnings().get(0).contains("scheduleAttribution"), o.parseWarnings().toString());
    }

    @Test
    @DisplayName("BSA-REQ-014: a bad coalesce gap is reported at parse time and means the default")
    void badGapFallsBackWithAWarning() {
        AgentOptions notANumber = AgentOptions.parse("scheduleCoalesceGapMillis=soon");
        assertEquals(1000L, notANumber.scheduleCoalesceGapMillis());
        assertEquals(1, notANumber.parseWarnings().size());

        AgentOptions negative = AgentOptions.parse("scheduleCoalesceGapMillis=-5");
        assertEquals(1000L, negative.scheduleCoalesceGapMillis());
        assertEquals(1, negative.parseWarnings().size());
        assertTrue(negative.parseWarnings().get(0).contains("scheduleCoalesceGapMillis"));
    }
}
