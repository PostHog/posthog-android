package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

/** Captures the exceptions of {@code @Async} and {@code @Scheduled} methods, which Spring only logs. */
@AutoConfiguration(
        after = PostHogAutoConfiguration.class,
        // In Spring Boot 3 and 4, these give the scheduled methods the ObservationRegistry of the application.
        afterName = {
            "org.springframework.boot.actuate.autoconfigure.scheduling.ScheduledTasksObservabilityAutoConfiguration",
            "org.springframework.boot.micrometer.observation.autoconfigure.ScheduledTasksObservationAutoConfiguration"
        })
@ConditionalOnSingleCandidate(PostHogInterface.class)
@ConditionalOnProperty(
        prefix = "posthog",
        name = {"enabled", "error-tracking.enabled"},
        havingValue = "true",
        matchIfMissing = true)
public class PostHogErrorTrackingAutoConfiguration {

    @Bean
    ExceptionReporter postHogExceptionReporter(PostHogInterface postHog) {
        return new ExceptionReporter(postHog);
    }

    @Bean
    static AsyncMethodPostProcessor postHogAsyncMethodPostProcessor(ObjectProvider<ExceptionReporter> reporter) {
        return new AsyncMethodPostProcessor(new ReporterLookup(reporter));
    }

    @Bean
    ScheduledMethodErrors postHogScheduledMethodErrors(
            ExceptionReporter reporter, ConfigurableApplicationContext application) {
        return new ScheduledMethodErrors(reporter, application);
    }
}
