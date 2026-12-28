package com.posthog.spring.boot;

import com.posthog.spring.boot.ExceptionReporter.Boundary;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.lang.reflect.Method;
import java.lang.reflect.UndeclaredThrowableException;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.support.DefaultScheduledTaskObservationConvention;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;
import org.springframework.scheduling.support.ScheduledTaskObservationDocumentation;
import org.springframework.util.ClassUtils;

/**
 * Captures what {@code @Scheduled} methods throw, which Spring only logs. Spring reports each of their runs as an
 * observation, so the schedulers and their error handlers stay as they are.
 */
final class ScheduledMethodErrors implements SchedulingConfigurer {

    private final ExceptionReporter reporter;
    private final ConfigurableApplicationContext application;

    ScheduledMethodErrors(ExceptionReporter reporter, ConfigurableApplicationContext application) {
        this.reporter = reporter;
        this.application = application;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        Handler handler = new Handler();
        ObservationRegistry registry = registrar.getObservationRegistry();
        if (registry != null) {
            registry.observationConfig().observationHandler(handler);
        }
        if (registry == null || leavesOutScheduledMethods(registry)) {
            // Nobody else listens to this one, so the application still observes nothing.
            ObservationRegistry own = ObservationRegistry.create();
            own.observationConfig().observationHandler(handler);
            registrar.setObservationRegistry(own);
        }
    }

    /** An application can turn these observations off, such as with management.observations.enable. */
    private static boolean leavesOutScheduledMethods(ObservationRegistry registry) {
        Method anyMethod = ClassUtils.getMethod(SchedulingConfigurer.class, "configureTasks", ScheduledTaskRegistrar.class);
        Observation observation = ScheduledTaskObservationDocumentation.TASKS_SCHEDULED_EXECUTION.observation(
                null,
                new DefaultScheduledTaskObservationConvention(),
                () -> new ScheduledTaskObservationContext(registry, anyMethod),
                registry);
        return observation.isNoop();
    }

    /** Not a bean, because Spring Boot adds every handler bean to the registry of the application itself. */
    private final class Handler implements ObservationHandler<ScheduledTaskObservationContext> {

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ScheduledTaskObservationContext;
        }

        @Override
        public void onError(ScheduledTaskObservationContext context) {
            // A method that still runs while the application shuts down can fail just because of that.
            if (!application.isClosed()) {
                reporter.report(cause(context.getError()), Boundary.SCHEDULED);
            }
        }
    }

    /** Spring wraps a checked exception. */
    private static Throwable cause(Throwable error) {
        return error instanceof UndeclaredThrowableException && error.getCause() != null ? error.getCause() : error;
    }
}
