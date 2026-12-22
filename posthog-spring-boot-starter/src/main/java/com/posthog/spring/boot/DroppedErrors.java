package com.posthog.spring.boot;

import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.DisposableBean;
import reactor.core.Exceptions;
import reactor.core.publisher.Hooks;

/**
 * Captures the errors that arrive when nobody listens any more, such as those of a {@code subscribe()}
 * without an error consumer. Reactor's hooks are global to the JVM and can't be removed one by one, so
 * there is one hook that serves the application context that runs now.
 */
final class DroppedErrors implements DisposableBean {

    private static final Log logger = LogFactory.getLog("reactor.core.publisher.Operators");
    private static final AtomicBoolean installed = new AtomicBoolean();
    private static final AtomicReference<ExceptionReporter> current = new AtomicReference<>();

    private final ExceptionReporter reporter;

    DroppedErrors(ExceptionReporter reporter) {
        this.reporter = reporter;
        current.set(reporter);
        if (installed.compareAndSet(false, true)) {
            Hooks.onErrorDropped(DroppedErrors::onErrorDropped);
        }
    }

    private static void onErrorDropped(Throwable error) {
        ExceptionReporter reporter = current.get();
        Throwable exception =
                Exceptions.isErrorCallbackNotImplemented(error) && error.getCause() != null ? error.getCause() : error;
        if (reporter != null && !ClientDisconnect.caused(exception)) {
            reporter.report(exception, Boundary.ERROR_DROPPED);
        }
        // Reactor only writes this line when there is no hook.
        logger.error("Operator called default onErrorDropped", error);
    }

    @Override
    public void destroy() {
        current.compareAndSet(reporter, null);
    }
}
