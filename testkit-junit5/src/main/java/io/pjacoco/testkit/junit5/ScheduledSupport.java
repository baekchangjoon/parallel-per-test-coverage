package io.pjacoco.testkit.junit5;

import org.junit.jupiter.api.extension.ExtensionContext;

/** Whether a test is marked {@link CoversScheduled}: on the method, its class, or an enclosing class. */
final class ScheduledSupport {

    private ScheduledSupport() {}

    static boolean coversScheduled(ExtensionContext context) {
        try {
            if (context.getRequiredTestMethod().isAnnotationPresent(CoversScheduled.class)) {
                return true;
            }
            for (Class<?> c = context.getRequiredTestClass(); c != null; c = c.getEnclosingClass()) {
                if (c.isAnnotationPresent(CoversScheduled.class)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;   // routing must never break a test
        }
    }
}
