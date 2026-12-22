package sample.schedule;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.store.TestStore;
import java.util.concurrent.atomic.AtomicReference;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;

/**
 * Scheduled entry points written the way an application writes them (BSA schedule weave IT). They
 * live in an application package because the activator never weaves {@code io.pjacoco.*}.
 */
public final class ScheduleFixtures {
    /** The id of the store that was active inside the last job body. */
    public static final AtomicReference<String> SEEN = new AtomicReference<String>();
    /** Runs inside the job body, e.g. to open a tracer scope there. */
    public static final AtomicReference<Runnable> INSIDE = new AtomicReference<Runnable>();

    public static final long CLASS_ID = 4242L;
    public static final String CLASS_NAME = "sample/schedule/Work";

    private ScheduleFixtures() {}

    /** What an instrumented job body does: record a probe into the thread's active store. */
    static void work(int probe) {
        Runnable inside = INSIDE.get();
        if (inside != null) inside.run();
        TestStore store = CoverageContext.get();
        SEEN.set(store == null ? null : store.testId());
        if (store != null) store.record(CLASS_ID, CLASS_NAME, probe, 8);
    }

    /** The body of a job class generated at run time (see the weave IT). */
    public static void generatedJobWork() { work(4); }

    /** A bean with a {@code @Scheduled}-style method; run through Spring's ScheduledMethodRunnable. */
    public static final class Bean {
        public void tick() { work(1); }
    }

    /** The shape of Spring's QuartzJobBean: an abstract class whose final execute() runs the subclass. */
    public abstract static class TemplateJob implements Job {
        @Override
        public final void execute(JobExecutionContext context) throws JobExecutionException {
            executeInternal(context);
        }

        protected abstract void executeInternal(JobExecutionContext context) throws JobExecutionException;
    }

    public static final class NightlyReportJob extends TemplateJob {
        @Override
        protected void executeInternal(JobExecutionContext context) { work(2); }
    }

    /** A job that implements Job directly. */
    public static final class DirectJob implements Job {
        @Override
        public void execute(JobExecutionContext context) { work(3); }
    }

    /** A job that runs another job inside its own execution. */
    public static final class OuterJob implements Job {
        @Override
        public void execute(JobExecutionContext context) throws JobExecutionException {
            new DirectJob().execute(context);
        }
    }
}
