package io.pjacoco.agent.schedule;

import io.pjacoco.agent.inbound.messaging.MessagingAdvice;
import java.lang.reflect.Method;
import net.bytebuddy.asm.Advice;

/**
 * Woven around scheduled entry points so each execution is captured by the
 * {@link ScheduledRunRecorder} (BSA-REQ-010):
 * <ul>
 *   <li>Spring {@code ScheduledMethodRunnable.run()} — what {@code @Scheduled} methods run through;</li>
 *   <li>Quartz {@code Job.execute(JobExecutionContext)}.</li>
 * </ul>
 * The job name is read by reflection through the libraries' public API, so the agent depends on
 * neither Spring nor Quartz. Nothing here can throw into the job.
 */
public final class ScheduleAdvice {
    /** Bound once by Bootstrap when {@code scheduleCapture} is on; null = capture off. */
    public static volatile ScheduledRunRecorder recorder;

    private ScheduleAdvice() {}

    public static Object enterSpring(Object runnable) {
        try {
            ScheduledRunRecorder r = recorder;
            return r == null ? null : r.begin(springJobName(runnable));
        } catch (Throwable t) {
            return null;
        }
    }

    public static Object enterQuartz(Object job, Object context) {
        try {
            ScheduledRunRecorder r = recorder;
            return r == null ? null : r.begin(quartzJobName(job, context));
        } catch (Throwable t) {
            return null;
        }
    }

    public static void exit(Object run) {
        try {
            ScheduledRunRecorder r = recorder;
            if (r != null && run instanceof ScheduledRunRecorder.Run) r.end((ScheduledRunRecorder.Run) run);
        } catch (Throwable ignored) { }
    }

    /** {@code <declaring class>#<method>} of the scheduled method; the target's class if unreadable. */
    static String springJobName(Object runnable) {
        if (runnable == null) return null;
        Object method = call(runnable, "getMethod");
        if (method instanceof Method) {
            Method m = (Method) method;
            return m.getDeclaringClass().getName() + "#" + m.getName();
        }
        Object target = call(runnable, "getTarget");
        return target != null ? target.getClass().getName() : runnable.getClass().getName();
    }

    /** {@code quartz-<group>.<name>} from the job detail's key; the job's class if unreadable. */
    static String quartzJobName(Object job, Object context) {
        Object detail = context == null ? null : call(context, "getJobDetail");
        Object key = detail == null ? null : call(detail, "getKey");
        if (key != null) return "quartz-" + key;
        return job == null ? null : job.getClass().getName();
    }

    private static Object call(Object target, String method) {
        try {
            Method m = MessagingAdvice.find(target.getClass(), method);
            return m == null ? null : m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Advice for {@code ScheduledMethodRunnable.run()}. */
    public static final class Spring {
        private Spring() {}

        @Advice.OnMethodEnter(suppress = Throwable.class)
        static Object enter(@Advice.This Object self) { return enterSpring(self); }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        static void exit(@Advice.Enter Object run) { ScheduleAdvice.exit(run); }
    }

    /** Advice for {@code Job.execute(JobExecutionContext)}. */
    public static final class Quartz {
        private Quartz() {}

        @Advice.OnMethodEnter(suppress = Throwable.class)
        static Object enter(@Advice.This Object self, @Advice.Argument(0) Object context) {
            return enterQuartz(self, context);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        static void exit(@Advice.Enter Object run) { ScheduleAdvice.exit(run); }
    }
}
