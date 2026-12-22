package com.posthog.spring.boot;

import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.Objects;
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
        boolean startsThreads = scheduler instanceof SimpleAsyncTaskScheduler;
        setErrorHandler.accept(exception -> {
            Run run = current != null ? Run.REPEATED : currentRun(startsThreads);
            // Spring rethrows this one, it ends the thread, and the uncaught exception handler captures it.
            if (run != Run.ONCE_ON_ITS_OWN_THREAD) {
                reporter.getObject().report(exception, Boundary.SCHEDULED);
            }
            (current != null ? current : TaskUtils.getDefaultErrorHandler(run == Run.REPEATED)).handleError(exception);
        });
    }

    private enum Run {
        REPEATED,
        ONCE_IN_A_FUTURE,
        ONCE_ON_ITS_OWN_THREAD
    }

    /**
     * Without a handler, Spring logs the error of a repeating task and also rethrows the one of a one-time
     * task, for its Future or its thread. A handler isn't told which it serves, but the stack is:
     * FutureTask runs a one-time task with run() and a periodic one with runAndReset(), ReschedulingRunnable
     * runs the ones with a trigger, such as cron, and SimpleAsyncTaskScheduler has a method of its own
     * between a scheduled task and the handler.
     *
     * @param startsThreads whether the scheduler runs a task that isn't scheduled on a new thread, without a
     *     Future
     */
    private static Run currentRun(boolean startsThreads) {
        return StackWalker.getInstance().walk(frames -> frames
                .map(TaskSchedulerPostProcessor::runOf)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(startsThreads ? Run.ONCE_ON_ITS_OWN_THREAD : Run.REPEATED));
    }

    private static Run runOf(StackWalker.StackFrame frame) {
        String type = frame.getClassName();
        if (type.equals("java.util.concurrent.FutureTask")) {
            return frame.getMethodName().equals("run") ? Run.ONCE_IN_A_FUTURE : Run.REPEATED;
        }
        boolean scheduled = type.endsWith(".ReschedulingRunnable")
                || type.endsWith(".SimpleAsyncTaskScheduler") && frame.getMethodName().equals("shutdownAwareErrorHandler");
        return scheduled ? Run.REPEATED : null;
    }
}
