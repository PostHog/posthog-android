package com.posthog.spring.boot;

import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.function.Consumer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.TaskUtils;
import org.springframework.util.ErrorHandler;

/** Captures in front of the error handler each scheduler has, or of Spring's default when it has none. */
final class TaskSchedulerPostProcessor implements BeanPostProcessor {

    private static final Log logger = LogFactory.getLog(TaskSchedulerPostProcessor.class);

    private final ObjectProvider<ExceptionReporter> reporter;

    TaskSchedulerPostProcessor(ObjectProvider<ExceptionReporter> reporter) {
        this.reporter = reporter;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof ThreadPoolTaskScheduler scheduler) {
            captureErrors(scheduler, scheduler::setErrorHandler);
        } else if (bean instanceof SimpleAsyncTaskScheduler scheduler) {
            captureErrors(scheduler, scheduler::setErrorHandler);
        } else if (bean instanceof ConcurrentTaskScheduler scheduler) {
            captureErrors(scheduler, scheduler::setErrorHandler);
        }
        return bean;
    }

    private void captureErrors(Object scheduler, Consumer<ErrorHandler> setErrorHandler) {
        ErrorHandler current;
        try {
            // The schedulers have no getter, and replacing the application's handler unseen would lose it.
            current = (ErrorHandler) new DirectFieldAccessor(scheduler).getPropertyValue("errorHandler");
        } catch (BeansException | ClassCastException e) {
            logger.warn("PostHog can't capture the errors of " + scheduler.getClass().getName() + ": " + e.getMessage());
            return;
        }
        setErrorHandler.accept(exception -> {
            reporter.getObject().report(exception, Boundary.SCHEDULED);
            (current != null ? current : TaskUtils.getDefaultErrorHandler(!runsOnce())).handleError(exception);
        });
    }

    /**
     * Without a handler, Spring logs the error of a repeating task and also rethrows the one of a one-time
     * task, for whoever holds its Future. A handler isn't told which of the two it serves, but the stack
     * is: FutureTask runs a one-time task with run(), a periodic one with runAndReset(), and
     * ReschedulingRunnable runs the ones with a trigger, such as cron.
     */
    private static boolean runsOnce() {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(frame -> frame.getClassName().equals("java.util.concurrent.FutureTask")
                        || frame.getClassName().endsWith(".ReschedulingRunnable"))
                .findFirst()
                .map(frame -> frame.getMethodName().equals("run") && !frame.getClassName().endsWith(".ReschedulingRunnable"))
                .orElse(false));
    }
}
