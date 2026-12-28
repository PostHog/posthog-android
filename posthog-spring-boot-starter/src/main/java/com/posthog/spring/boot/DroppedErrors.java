package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.util.ReflectionUtils;
import reactor.core.Exceptions;
import reactor.core.publisher.Hooks;

/**
 * Captures the errors that arrive when nobody listens any more, such as those of a {@code subscribe()}
 * without an error consumer. Reactor's hooks are global to the JVM and can't be removed one by one, so
 * all application contexts share one hook.
 */
final class DroppedErrors implements DisposableBean {

    private static final Log logger = LogFactory.getLog("reactor.core.publisher.Operators");
    private static final List<ExceptionReporter> reporters = new CopyOnWriteArrayList<>();
    private static final Field reactorsHook = reactorsHook();
    private static volatile Hook hook;
    private static Object installed;

    private final ExceptionReporter reporter;

    DroppedErrors(ExceptionReporter reporter) {
        this.reporter = reporter;
        // A client without a project token sends nothing, so there is nothing to capture for.
        if (!(reporter.client() instanceof PostHog postHog) || postHog.getProjectToken() != null) {
            reporters.add(reporter);
            install();
        }
    }

    /**
     * What Reactor calls. The application can add its own hooks before and after this one, and can remove all of
     * them. So a new one is added whenever it isn't sure that the last one is still there, and only the newest
     * does anything.
     */
    private static final class Hook implements Consumer<Throwable> {

        @Override
        public void accept(Throwable error) {
            if (this == hook) {
                onErrorDropped(error);
            }
        }
    }

    private static synchronized void install() {
        if (hook == null || reactorsHook == null || ReflectionUtils.getField(reactorsHook, null) != installed) {
            Hook next = new Hook();
            Hooks.onErrorDropped(next);
            installed = reactorsHook == null ? null : ReflectionUtils.getField(reactorsHook, null);
            hook = next;
        }
    }

    private static void onErrorDropped(Throwable error) {
        Throwable exception =
                Exceptions.isErrorCallbackNotImplemented(error) && error.getCause() != null ? error.getCause() : error;
        List<ExceptionReporter> running = List.copyOf(reporters);
        if (shareOneClient(running) && !ClientDisconnect.caused(exception)) {
            running.get(0).report(exception, Boundary.ERROR_DROPPED);
        }
        if (isOnlyHook()) {
            // What Reactor does itself when there is no hook. A hook of the application decides for itself.
            logger.error("Operator called default onErrorDropped", error);
        }
    }

    /**
     * Nothing tells which of several applications the error belongs to. That doesn't matter for child contexts,
     * which use the client of their parent. But two clients can have different hooks that remove sensitive data,
     * even with the same project.
     */
    private static boolean shareOneClient(List<ExceptionReporter> running) {
        return !running.isEmpty()
                && running.stream().allMatch(reporter -> reporter.client() == running.get(0).client());
    }

    private static boolean isOnlyHook() {
        return reactorsHook == null || ReflectionUtils.getField(reactorsHook, null) == hook;
    }

    /** Reactor has no getter for the hook. Without this field, the error is logged once more than needed. */
    private static Field reactorsHook() {
        try {
            Field field = ReflectionUtils.findField(Hooks.class, "onErrorDroppedHook");
            if (field != null) {
                ReflectionUtils.makeAccessible(field);
            }
            return field;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static synchronized void uninstall() {
        if (reporters.isEmpty() && reactorsHook != null) {
            // Resetting removes every hook, so only when there is no other.
            if (isOnlyHook()) {
                Hooks.resetOnErrorDropped();
            }
            hook = null;
            installed = null;
        }
    }

    @Override
    public void destroy() {
        if (reporters.remove(reporter)) {
            uninstall();
        }
    }
}
