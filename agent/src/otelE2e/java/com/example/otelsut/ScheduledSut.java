package com.example.otelsut;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.ScheduledMethodRunnable;

/**
 * SUT for {@code ScheduledRunOtelE2E}: a real Spring scheduler running a scheduled method every
 * 100 ms, under BOTH the OpenTelemetry javaagent and pjacoco ({@code scheduleCapture=true}).
 *
 * <p>With the OpenTelemetry agent attached two things happen to the scheduled run that pjacoco has to
 * cope with: the agent's Spring-scheduling instrumentation opens a root span around
 * {@code ScheduledMethodRunnable.run()}, and its executor instrumentation adds a run-time generated
 * interface to every {@code Runnable}, {@code ScheduledMethodRunnable} included.
 *
 * <p>Prints {@code SCHEDULER_STARTED}, then {@code TICK=<n>} after each execution, and runs until killed.
 */
public final class ScheduledSut {

    /** The scheduled bean. Its coverage is what the test looks for. */
    public static final class ReportJob {
        private final AtomicInteger ticks = new AtomicInteger();

        public void tick() {
            System.out.println("TICK=" + ticks.incrementAndGet());
        }
    }

    private ScheduledSut() {}

    public static void main(String[] args) throws Exception {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("scheduling-");
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(new ScheduledMethodRunnable(new ReportJob(), "tick"), 100L);
        System.out.println("SCHEDULER_STARTED");
        Thread.sleep(Long.MAX_VALUE);
    }
}
