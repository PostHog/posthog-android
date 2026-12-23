package com.posthog.spring.boot;

import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.TaskUtils;
import org.springframework.util.ErrorHandler;

/** Captures in front of the error handler each scheduler has, or of Spring's default when it has none. */
final class TaskSchedulerPostProcessor implements BeanPostProcessor, SmartInitializingSingleton {

    private static final Log logger = LogFactory.getLog(TaskSchedulerPostProcessor.class);

    private final ReporterLookup reporter;

    TaskSchedulerPostProcessor(ReporterLookup reporter) {
        this.reporter = reporter;
    }

    @Override
    public void afterSingletonsInstantiated() {
        reporter.get();
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        // The fields of a proxy are empty. One without a fixed target, such as the proxy of a scoped bean, leads
        // to other beans, which come by here themselves.
        Object target = bean;
        while (AopUtils.isAopProxy(target)) {
            target = AopProxyUtils.getSingletonTarget(target);
        }
        if (target instanceof ThreadPoolTaskScheduler scheduler) {
            captureErrors(scheduler, scheduler::setErrorHandler, null, null);
        } else if (target instanceof SimpleAsyncTaskScheduler scheduler) {
            captureErrors(scheduler, scheduler::setErrorHandler, null, "triggerExecutor");
        } else if (target instanceof ConcurrentTaskScheduler scheduler) {
            captureErrors(scheduler, scheduler::setErrorHandler, "scheduledExecutor", null);
        }
        return bean;
    }

    /**
     * @param foreignExecutor the field with an executor the application may have brought, or null
     * @param ownExecutor the field with the executor whose shutdown makes Spring ignore errors, or null
     */
    private void captureErrors(
            Object scheduler, Consumer<ErrorHandler> setErrorHandler, String foreignExecutor, String ownExecutor) {
        try {
            // The schedulers have no getter, and replacing the application's handler unseen would lose it.
            DirectFieldAccessor fields = new DirectFieldAccessor(scheduler);
            ErrorHandler current = (ErrorHandler) fields.getPropertyValue("errorHandler");
            if (current instanceof Capturing) {
                return;
            }
            if (current == null
                    && foreignExecutor != null
                    && !runsFutureTasks(fields.getPropertyValue(foreignExecutor))) {
                logger.warn("PostHog can't capture the errors of " + scheduler.getClass().getName()
                        + " with an executor of its own. Set an error handler on it to change that.");
                return;
            }
            ExecutorService executor =
                    ownExecutor == null ? null : (ExecutorService) fields.getPropertyValue(ownExecutor);
            setErrorHandler.accept(new Capturing(reporter, current, executor, LogFactory.getLog(scheduler.getClass())));
        } catch (RuntimeException e) {
            // Such as when the module path keeps the field closed.
            logger.warn("PostHog can't capture the errors of " + scheduler.getClass().getName() + ": " + e.getMessage());
        }
    }

    /** Whether the stack tells what kind of task runs, see {@link Run}. Null stands for the JDK's own executor. */
    private static boolean runsFutureTasks(Object executor) {
        return executor == null
                || executor instanceof ScheduledThreadPoolExecutor
                || executor.getClass().getName().startsWith("java.util.concurrent.Executors$");
    }

    /**
     * @param handler the application's handler, or null when it has none
     * @param executor the executor whose shutdown makes Spring ignore errors, or null
     */
    private record Capturing(ReporterLookup reporter, ErrorHandler handler, ExecutorService executor, Log schedulerLog)
            implements ErrorHandler {

        @Override
        public void handleError(Throwable exception) {
            Run run = Run.current();
            if (handler == null && run == Run.UNTIL_SHUTDOWN && executor != null && executor.isShutdown()) {
                schedulerLog.debug("Ignoring scheduled task exception after shutdown", exception);
                return;
            }
            boolean repeats = run == Run.REPEATED || run == Run.UNTIL_SHUTDOWN;
            ErrorHandler next = handler != null ? handler : TaskUtils.getDefaultErrorHandler(repeats);
            if (run == Run.DIRECT) {
                // What this throws reaches the caller, or ends the thread and with that the JVM's handler captures it.
                next.handleError(exception);
                report(exception);
            } else {
                report(exception);
                next.handleError(exception);
            }
        }

        private void report(Throwable exception) {
            ExceptionReporter found = reporter.get();
            if (found != null) {
                found.report(exception, Boundary.SCHEDULED);
            }
        }
    }

    /**
     * How a task runs. Without a handler, Spring logs the error of a repeating task and also rethrows the one of
     * any other, for its Future, its thread or its caller. A handler isn't told which it serves, but the stack is.
     */
    private enum Run {
        REPEATED,
        /** Repeated, and Spring ignores the errors that come after the scheduler shut down. */
        UNTIL_SHUTDOWN,
        IN_A_FUTURE,
        DIRECT;

        static Run current() {
            return StackWalker.getInstance()
                    .walk(frames -> frames.map(Run::of).filter(Objects::nonNull).findFirst().orElse(DIRECT));
        }

        private static Run of(StackWalker.StackFrame frame) {
            String type = frame.getClassName();
            return switch (frame.getMethodName()) {
                case "runAndReset" -> type.equals("java.util.concurrent.FutureTask") ? REPEATED : null;
                // ReschedulingRunnable runs the tasks with a trigger, such as cron.
                case "run" -> type.equals("java.util.concurrent.FutureTask")
                        ? IN_A_FUTURE
                        : type.endsWith(".ReschedulingRunnable") ? REPEATED : null;
                // SimpleAsyncTaskScheduler passes the errors of scheduled tasks, but of no others, through this one.
                case "shutdownAwareErrorHandler" -> UNTIL_SHUTDOWN;
                // An executor can run the task on the caller's thread, whose own frames say nothing about it.
                case "execute" -> type.endsWith("TaskScheduler") ? DIRECT : null;
                default -> null;
            };
        }
    }
}
