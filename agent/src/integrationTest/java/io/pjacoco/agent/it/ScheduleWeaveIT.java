package io.pjacoco.agent.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.context.CoverageContext;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.output.ExecWriter;
import io.pjacoco.agent.schedule.ScheduleAdvice;
import io.pjacoco.agent.schedule.ScheduleInboundActivator;
import io.pjacoco.agent.schedule.ScheduleNames;
import io.pjacoco.agent.schedule.ScheduledRunRecorder;
import io.pjacoco.agent.store.TestStore;
import io.pjacoco.agent.store.TestStoreRegistry;
import io.pjacoco.agent.trace.CoverageKeyResolver;
import io.pjacoco.agent.trace.TestIdSource;
import io.pjacoco.agent.trace.TraceScopeBridge;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import sample.schedule.ScheduleFixtures;

/**
 * BSA-REQ-010/011: the schedule weave on the real library types. Each job body records the store it
 * runs under; the woven advice must have given the execution its own store, named after the job, and
 * restored the thread afterwards.
 */
class ScheduleWeaveIT {

    static final String BEAN_JOB = "sample.schedule.ScheduleFixtures$Bean#tick";

    Path dir;
    Metrics metrics;
    TestStoreRegistry registry;
    ScheduledRunRecorder recorder;
    TraceScopeBridge tracer;

    @BeforeAll
    static void weave() {
        new ScheduleInboundActivator(new AgentLog()).install(ByteBuddyAgent.install());
    }

    @BeforeEach
    void wire() throws Exception {
        dir = Files.createTempDirectory("schedule-weave-it");
        metrics = new Metrics();
        registry = new TestStoreRegistry(dir, new ExecWriter(), metrics, new AgentLog(),
                false, 100, System::currentTimeMillis, /*traceKeyAutoCreate*/ true);
        recorder = new ScheduledRunRecorder(dir, new ExecWriter(), metrics, new AgentLog(),
                System::currentTimeMillis, 1000L, false, registry);
        registry.setScheduleAttribution(recorder);
        ScheduleAdvice.recorder = recorder;
        tracer = new TraceScopeBridge(registry, new CoverageKeyResolver(Collections.<TestIdSource>emptyList()));
    }

    @AfterEach
    void clear() {
        ScheduleAdvice.recorder = null;
        ScheduleFixtures.SEEN.set(null);
        ScheduleFixtures.INSIDE.set(null);
        CoverageContext.clear();
    }

    private static ScheduledMethodRunnable beanRunnable() throws Exception {
        return new ScheduledMethodRunnable(new ScheduleFixtures.Bean(), "tick");
    }

    private static JobExecutionContext quartzContext(Class<? extends org.quartz.Job> jobClass, String name) {
        final JobDetail detail = JobBuilder.newJob(jobClass).withIdentity(name, "reports").build();
        return (JobExecutionContext) Proxy.newProxyInstance(ScheduleWeaveIT.class.getClassLoader(),
                new Class<?>[] {JobExecutionContext.class},
                (proxy, method, args) -> "getJobDetail".equals(method.getName()) ? detail : null);
    }

    private List<String> index() throws Exception {
        recorder.flushIndex();
        List<String> lines = new ArrayList<String>();
        Path scheduled = dir.resolve(ScheduledRunRecorder.DIR);
        if (!Files.isDirectory(scheduled)) return lines;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(scheduled, "runs-*.tsv")) {
            for (Path p : ds) lines.addAll(Files.readAllLines(p, StandardCharsets.UTF_8));
        }
        return lines;
    }

    @Test
    @DisplayName("BSA-REQ-010: a Spring @Scheduled execution runs in its own store named after the method")
    void springScheduledMethodRunsInItsOwnStore() throws Exception {
        beanRunnable().run();

        assertEquals(ScheduleNames.stem(BEAN_JOB), ScheduleFixtures.SEEN.get());
        assertNull(CoverageContext.get(), "the scheduler thread is left clean");
        assertFalse(CoverageContext.isPinned());
        List<String> lines = index();
        assertEquals(1, lines.size(), lines.toString());
        String stem = lines.get(0).split("\t")[2];
        assertTrue(stem.startsWith(ScheduleNames.stem(BEAN_JOB) + "-"), stem);
        assertTrue(Files.isRegularFile(dir.resolve(ScheduledRunRecorder.DIR).resolve(stem + ".exec")));
        assertTrue(registry.activeSnapshot().isEmpty(), "BSA-REQ-012: not an active test");
    }

    @Test
    @DisplayName("BSA-REQ-010: a Quartz job under an abstract class with a final execute() is captured once")
    void quartzJobBeanShapeIsCapturedOnce() throws Exception {
        new ScheduleFixtures.NightlyReportJob().execute(quartzContext(ScheduleFixtures.NightlyReportJob.class, "nightly"));

        assertEquals(ScheduleNames.stem("quartz-reports.nightly"), ScheduleFixtures.SEEN.get());
        assertEquals(1, index().size());
        assertEquals(1L, metrics.scheduledRuns.get());
        assertNull(CoverageContext.get());
    }

    @Test
    @DisplayName("BSA-REQ-010: a class that implements Job directly is captured")
    void directQuartzJobIsCaptured() throws Exception {
        new ScheduleFixtures.DirectJob().execute(quartzContext(ScheduleFixtures.DirectJob.class, "direct"));
        assertEquals(ScheduleNames.stem("quartz-reports.direct"), ScheduleFixtures.SEEN.get());
    }

    @Test
    @DisplayName("BSA-REQ-010: without a readable job detail the job's class names the run")
    void quartzJobWithoutAContextIsNamedAfterItsClass() throws Exception {
        new ScheduleFixtures.DirectJob().execute(null);
        assertEquals(ScheduleNames.stem("sample.schedule.ScheduleFixtures$DirectJob"), ScheduleFixtures.SEEN.get());
    }

    @Test
    @DisplayName("BSA-REQ-011: a job run inside another job's execution stays in the outer run")
    void nestedJobStaysInTheOuterRun() throws Exception {
        new ScheduleFixtures.OuterJob().execute(quartzContext(ScheduleFixtures.OuterJob.class, "outer"));
        assertEquals(ScheduleNames.stem("quartz-reports.outer"), ScheduleFixtures.SEEN.get());
        assertEquals(1L, metrics.scheduledRuns.get());
    }

    @Test
    @DisplayName("BSA-REQ-011: a job called on a test's own thread stays attributed to the test")
    void jobCalledOnATestThreadStaysWithTheTest() throws Exception {
        registry.start("ScheduleIT#direct", null, null);
        TestStore test = registry.peek("ScheduleIT#direct");
        CoverageContext.set(test);

        beanRunnable().run();

        assertEquals("ScheduleIT#direct", ScheduleFixtures.SEEN.get());
        assertSame(test, CoverageContext.get());
        assertTrue(test.snapshot().get(ScheduleFixtures.CLASS_ID).probes()[1]);
        assertEquals(0L, metrics.scheduledRuns.get());
    }

    @Test
    @DisplayName("BSA-REQ-011: a tracer scope opened inside the run does not take the execution away")
    void tracerScopeInsideTheRunDoesNotReplaceTheRunStore() throws Exception {
        ScheduleFixtures.INSIDE.set(new Runnable() {
            public void run() {
                // what the woven tracer advice does when Spring's observation opens a span inside run()
                tracer.onScopeEnter("inner-trace-0001", new Object());
            }
        });

        beanRunnable().run();

        assertEquals(ScheduleNames.stem(BEAN_JOB), ScheduleFixtures.SEEN.get());
        assertNull(registry.peek("inner-trace-0001"), "no trace store was opened for the pinned thread");
    }

    @Test
    @DisplayName("BSA-REQ-011/012: a tracer scope opened around the run is taken over and its empty store dropped")
    void tracerScopeAroundTheRunIsTakenOver() throws Exception {
        // what the OpenTelemetry agent's scheduling instrumentation does: a root span outside run()
        Object outer = new Object();
        tracer.onScopeEnter("outer-trace-0002", outer);
        assertEquals("outer-trace-0002", CoverageContext.get().testId());

        beanRunnable().run();

        assertEquals(ScheduleNames.stem(BEAN_JOB), ScheduleFixtures.SEEN.get());
        assertNull(registry.peek("outer-trace-0002"), "the empty trace store does not linger");
        tracer.onScopeExit(outer);
        assertNull(CoverageContext.get());
        assertEquals(1, index().size());
    }

    @Test
    @DisplayName("BSA-REQ-020: a claiming test gets a woven scheduled run that fell into its window")
    void claimingTestGetsTheWovenRun() throws Exception {
        registry.start("ScheduleIT#window", null, null);
        registry.claimScheduled("ScheduleIT#window");

        Thread scheduler = new Thread(new Runnable() {
            public void run() {
                try {
                    beanRunnable().run();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }, "scheduling-1");
        scheduler.start();
        scheduler.join(10000);
        TestStore test = registry.peek("ScheduleIT#window");
        registry.stop("ScheduleIT#window", "passed");

        assertTrue(test.snapshot().get(ScheduleFixtures.CLASS_ID).probes()[1]);
        assertEquals(1, test.scheduledRuns());
    }

    @Test
    @DisplayName("BSA-REQ-010: with capture off the woven code does nothing")
    void captureOffDoesNothing() throws Exception {
        ScheduleAdvice.recorder = null;
        beanRunnable().run();
        assertNull(ScheduleFixtures.SEEN.get());
        assertFalse(Files.exists(dir.resolve(ScheduledRunRecorder.DIR)));
    }

    /**
     * Found by running against a real service with the OpenTelemetry javaagent attached: that agent
     * adds an interface it generates at run time ({@code VirtualFieldAccessor$...}) to every
     * {@code Runnable}, {@code ScheduledMethodRunnable} included. Such an interface has no class file,
     * so a weave that resolves the instrumented type's hierarchy from class files fails on it, and
     * the failure used to be silent: no scheduled run was captured at all.
     */
    @Test
    @DisplayName("BSA-REQ-010: a job whose class has an interface without a class file is still woven")
    void jobWithAnInterfaceThatHasNoClassFileIsWoven() throws Exception {
        // WRAPPER loads into a class loader that does not serve the bytes as a resource
        Class<?> ghost = new net.bytebuddy.ByteBuddy().makeInterface()
                .name("sample.schedule.generated.GhostAccessor")
                .make()
                .load(ScheduleFixtures.class.getClassLoader(),
                        net.bytebuddy.dynamic.loading.ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
        assertNull(ghost.getClassLoader().getResource("sample/schedule/generated/GhostAccessor.class"),
                "precondition: the interface cannot be found as a class file");
        Class<?> jobClass = new net.bytebuddy.ByteBuddy().subclass(Object.class)
                .name("sample.schedule.generated.GhostJob")
                .implement(ghost, org.quartz.Job.class)          // the unresolvable interface comes first
                .defineMethod("execute", void.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
                .withParameters(JobExecutionContext.class)
                .intercept(net.bytebuddy.implementation.MethodCall.invoke(
                        ScheduleFixtures.class.getMethod("generatedJobWork")))
                .make()
                .load(ghost.getClassLoader(), net.bytebuddy.dynamic.loading.ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();

        ((org.quartz.Job) jobClass.getConstructor().newInstance())
                .execute(quartzContext(ScheduleFixtures.DirectJob.class, "ghost"));

        assertEquals(ScheduleNames.stem("quartz-reports.ghost"), ScheduleFixtures.SEEN.get());
        assertEquals(1L, metrics.scheduledRuns.get());
    }
}
