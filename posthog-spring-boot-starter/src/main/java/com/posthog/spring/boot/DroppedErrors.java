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
    private static final Consumer<Throwable> HOOK = DroppedErrors::onErrorDropped;
    private static final List<ExceptionReporter> reporters = new CopyOnWriteArrayList<>();
    private static final Field installedHook = installedHook();
    private static boolean installed;

    private final ExceptionReporter reporter;

    DroppedErrors(ExceptionReporter reporter) {
        this.reporter = reporter;
        // A client without a project token sends nothing, so there is nothing to capture for.
        if (!(reporter.client() instanceof PostHog postHog) || postHog.getProjectToken() != null) {
            reporters.add(reporter);
            install();
        }
    }

    private static synchronized void install() {
        // The application can reset Reactor's hooks, which removes this one too.
        if (!installed || installedHook != null && ReflectionUtils.getField(installedHook, null) == null) {
            Hooks.onErrorDropped(HOOK);
            installed = true;
        }
    }

    private static void onErrorDropped(Throwable error) {
        Throwable exception =
                Exceptions.isErrorCallbackNotImplemented(error) && error.getCause() != null ? error.getCause() : error;
        // Nothing tells which of two applications the error belongs to. Even with the same project, only the
        // client of the right one runs the hooks that remove its sensitive data.
        if (reporters.size() == 1 && !ClientDisconnect.caused(exception)) {
            reporters.forEach(reporter -> reporter.report(exception, Boundary.ERROR_DROPPED));
        }
        if (isOnlyHook()) {
            // What Reactor does itself when there is no hook. A hook of the application decides for itself.
            logger.error("Operator called default onErrorDropped", error);
        }
    }

    private static boolean isOnlyHook() {
        return installedHook == null || ReflectionUtils.getField(installedHook, null) == HOOK;
    }

    /** Reactor has no getter for the hook. Without this field, the error is logged once more than needed. */
    private static Field installedHook() {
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
        // Resetting removes every hook, so only when there is no other.
        if (reporters.isEmpty() && installedHook != null && isOnlyHook()) {
            Hooks.resetOnErrorDropped();
            installed = false;
        }
    }

    @Override
    public void destroy() {
        if (reporters.remove(reporter)) {
            uninstall();
        }
    }
}
