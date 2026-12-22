package io.pjacoco.agent.schedule;

import io.pjacoco.agent.store.TestStore;

/**
 * Called by the registry when a test store is closing, before it is judged empty and written, so the
 * coverage of scheduled runs that overlap the test's window can be merged into it (BSA-REQ-020).
 * The registry knows only this interface; the implementation is {@link ScheduledRunRecorder}.
 */
public interface ScheduleAttribution {
    /**
     * @param explicitStop true for a control-plane stop or an in-process deactivate; false for the
     *                     shutdown dump of stores nobody stopped
     */
    void onTestClosing(TestStore store, long nowMillis, boolean explicitStop);
}
