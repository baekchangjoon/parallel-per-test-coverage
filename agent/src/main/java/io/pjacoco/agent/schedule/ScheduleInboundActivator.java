package io.pjacoco.agent.schedule;

import static net.bytebuddy.matcher.ElementMatchers.declaresMethod;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDefinition;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.scaffold.MethodGraph;
import net.bytebuddy.dynamic.scaffold.TypeValidation;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.utility.JavaModule;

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
                .and(new HasSuperTypeNamed(QUARTZ_JOB));
    }

    /**
     * Whether a type has a supertype of the given name, tolerating supertypes that cannot be resolved.
     *
     * <p>{@code failSafe(hasSuperType(..))} gives up on the whole type as soon as one supertype cannot
     * be resolved. That is what happens to a class another agent has given an interface generated at
     * run time (no class file): if that interface is visited before {@code org.quartz.Job}, the job is
     * not matched. Here the name of each supertype is checked first (a name needs no resolution), and
     * a branch that cannot be resolved is skipped instead of ending the search.
     */
    static final class HasSuperTypeNamed extends ElementMatcher.Junction.AbstractBase<TypeDescription> {
        private static final int MAX_DEPTH = 32;
        private final String name;

        HasSuperTypeNamed(String name) {
            this.name = name;
        }

        @Override
        public boolean matches(TypeDescription target) {
            try {
                return target != null && search(target, new java.util.HashSet<String>(), 0);
            } catch (Throwable t) {
                return false;
            }
        }

        private boolean search(TypeDefinition type, Set<String> seen, int depth) {
            if (depth > MAX_DEPTH) return false;
            java.util.List<TypeDefinition> next = new java.util.ArrayList<TypeDefinition>();
            try {
                for (TypeDefinition iface : type.getInterfaces()) next.add(iface);
            } catch (Throwable unresolvable) {
                // this type's interfaces cannot be listed: go on with its superclass
            }
            try {
                TypeDefinition superClass = type.getSuperClass();
                if (superClass != null) next.add(superClass);
            } catch (Throwable unresolvable) {
                // no readable superclass
            }
            for (TypeDefinition candidate : next) {
                String candidateName;
                try {
                    candidateName = candidate.asErasure().getName();
                } catch (Throwable unresolvable) {
                    continue;
                }
                if (name.equals(candidateName)) return true;
                if (!seen.add(candidateName)) continue;
                try {
                    if (search(candidate, seen, depth + 1)) return true;
                } catch (Throwable unresolvable) {
                    // cannot look into this supertype: the others may still lead to the name
                }
            }
            return false;
        }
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

    /**
     * Reports a class that matched but could not be woven. Without it such a failure is silent and the
     * only symptom is that no scheduled run is ever captured. One line per class, at most
     * {@value #MAX_REPORTED} classes.
     */
    private final class WeaveFailures extends AgentBuilder.Listener.Adapter {
        private final Set<String> reported = ConcurrentHashMap.newKeySet();

        @Override
        public void onError(String typeName, ClassLoader classLoader, JavaModule module, boolean loaded,
                            Throwable throwable) {
            if (reported.size() >= MAX_REPORTED || !reported.add(typeName)) return;
            String msg = "schedule weave failed for " + typeName + "; its runs are not captured: " + throwable;
            if (log != null) log.warn("schedule-weave:" + typeName, msg);
            else System.err.println("[pjacoco][WARN] " + msg);
        }
    }

    static final int MAX_REPORTED = 20;

    /**
     * Never fails the agent start-up: schedule capture is optional, the application is not.
     *
     * <p>The builder is set up so that the weave does not depend on resolving the instrumented
     * type's hierarchy from class files. Another agent can add an interface it generates at run time,
     * which has no class file: the OpenTelemetry javaagent adds {@code VirtualFieldAccessor$...} to
     * every {@code Runnable}, {@code ScheduledMethodRunnable} included. With the defaults Byte Buddy
     * compiles the full method graph, fails on that interface, and skips the class.
     * {@code MethodGraph.Compiler.ForDeclaredMethods} needs only the declared methods, which is all it
     * takes to put advice on one of them, so the supertypes are not resolved at all. The Quartz type
     * match tolerates such an interface too, see {@link HasSuperTypeNamed}.
     */
    @Override
    public void install(Instrumentation inst) {
        try {
            new AgentBuilder.Default(new ByteBuddy()
                            .with(TypeValidation.DISABLED)
                            .with(MethodGraph.Compiler.ForDeclaredMethods.INSTANCE))
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .with(new WeaveFailures())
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
