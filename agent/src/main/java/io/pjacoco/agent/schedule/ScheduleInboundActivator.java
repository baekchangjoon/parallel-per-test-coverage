package io.pjacoco.agent.schedule;

import static net.bytebuddy.matcher.ElementMatchers.declaresMethod;
import static net.bytebuddy.matcher.ElementMatchers.failSafe;
import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import io.pjacoco.agent.inbound.InboundActivator;
import io.pjacoco.agent.observability.AgentLog;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Weaves {@link ScheduleAdvice} into scheduled entry points. Installed only with
 * {@code scheduleCapture=true}; each target is woven only if its library is on the application's
 * classpath.
 */
public final class ScheduleInboundActivator implements InboundActivator {

    static final String SPRING_RUNNABLE = "org.springframework.scheduling.support.ScheduledMethodRunnable";
    static final String QUARTZ_JOB = "org.quartz.Job";
    static final String QUARTZ_CONTEXT = "org.quartz.JobExecutionContext";

    private final AgentLog log;

    public ScheduleInboundActivator(AgentLog log) {
        this.log = log;
    }

    /**
     * Every class under {@code org.quartz.Job} that declares {@code execute}. Abstract classes are
     * kept on purpose: Spring's {@code QuartzJobBean} is abstract and declares the (final)
     * {@code execute} its subclasses run through, and advice is woven into the declaring class.
     */
    static ElementMatcher.Junction<TypeDescription> quartzJobTypes() {
        return not(isInterface())
                .and(not(isSynthetic()))
                .and(not(nameStartsWith("java.")))
                .and(not(nameStartsWith("jdk.")))
                .and(not(nameStartsWith("sun.")))
                .and(not(nameStartsWith("com.sun.")))
                .and(not(nameStartsWith("io.pjacoco.")))
                .and(not(nameStartsWith("net.bytebuddy.")))
                .and(not(nameStartsWith("org.jacoco.")))
                .and(not(nameStartsWith("org.objectweb.asm.")))
                .and(declaresMethod(named("execute")))
                .and(failSafe(hasSuperType(named(QUARTZ_JOB))));
    }

    static ElementMatcher.Junction<MethodDescription> quartzExecute() {
        return named("execute")
                .and(takesArguments(1))
                .and(takesArgument(0, named(QUARTZ_CONTEXT)))
                .and(not(isAbstract()))
                .and(not(isBridge()));
    }

    static ElementMatcher.Junction<MethodDescription> springRun() {
        return named("run").and(takesNoArguments()).and(not(isAbstract()));
    }

    /** Never fails the agent start-up: schedule capture is optional, the application is not. */
    @Override
    public void install(Instrumentation inst) {
        try {
            new AgentBuilder.Default()
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .type(named(SPRING_RUNNABLE))
                    .transform((builder, type, classLoader, module, pd) -> builder.visit(
                            Advice.to(ScheduleAdvice.Spring.class).on(springRun())))
                    .type(quartzJobTypes())
                    .transform((builder, type, classLoader, module, pd) -> builder.visit(
                            Advice.to(ScheduleAdvice.Quartz.class).on(quartzExecute())))
                    .installOn(inst);
        } catch (Throwable t) {
            String msg = "schedule weave not installed; scheduled runs are not captured: " + t;
            if (log != null) log.warn("schedule-weave", msg);
            else System.err.println("[pjacoco][WARN] " + msg);
        }
    }
}
