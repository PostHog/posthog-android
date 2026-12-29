package com.posthog.spring.boot;

import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.SchedulingAwareRunnable;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Captures what {@code @Scheduled} methods throw, which Spring only logs. It surrounds the tasks on their way to the
 * scheduler and throws the exception on, so the scheduler and its error handler work as before.
 *
 * <p>Not ordered on purpose: Spring then runs it after the application's own configurers, which can set a scheduler.
 */
final class ScheduledTaskErrors implements SchedulingConfigurer {

    private final ExceptionReporter reporter;
    private final ConfigurableApplicationContext application;

    ScheduledTaskErrors(ExceptionReporter reporter, ConfigurableApplicationContext application) {
        this.reporter = reporter;
        this.application = application;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        TaskScheduler scheduler = registrar.getScheduler();
        if (scheduler != null) {
            registrar.setTaskScheduler(new Scheduler(scheduler));
        }
    }

    private void report(Throwable error) {
        // A task that still runs while the application shuts down can fail just because of that.
        if (!application.isClosed()) {
            // Spring wraps a checked exception.
            boolean wrapped = error instanceof UndeclaredThrowableException && error.getCause() != null;
            reporter.report(wrapped ? error.getCause() : error, Boundary.SCHEDULED);
        }
    }

    private final class Scheduler implements TaskScheduler {

        private final TaskScheduler scheduler;

        Scheduler(TaskScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @Override
        public Clock getClock() {
            return scheduler.getClock();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return scheduler.schedule(new Task(task), trigger);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            return scheduler.schedule(new Task(task), startTime);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return scheduler.scheduleAtFixedRate(new Task(task), startTime, period);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return scheduler.scheduleAtFixedRate(new Task(task), period);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return scheduler.scheduleWithFixedDelay(new Task(task), startTime, delay);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return scheduler.scheduleWithFixedDelay(new Task(task), delay);
        }
    }

    private final class Task implements SchedulingAwareRunnable {

        private final Runnable task;

        Task(Runnable task) {
            this.task = task;
        }

        @Override
        public void run() {
            try {
                task.run();
            } catch (Throwable error) {
                report(error);
                throw error;
            }
        }

        @Override
        public boolean isLongLived() {
            return task instanceof SchedulingAwareRunnable aware && aware.isLongLived();
        }

        /** Names the scheduler, when the application has several. */
        @Override
        public String getQualifier() {
            return task instanceof SchedulingAwareRunnable aware ? aware.getQualifier() : null;
        }

        @Override
        public String toString() {
            return task.toString();
        }
    }
}
