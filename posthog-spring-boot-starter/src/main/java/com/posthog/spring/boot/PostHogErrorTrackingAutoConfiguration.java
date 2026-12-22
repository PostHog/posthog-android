package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/** Captures the exceptions of {@code @Async} and {@code @Scheduled} methods, which Spring only logs. */
@AutoConfiguration(after = PostHogAutoConfiguration.class)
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
    static AsyncMethodPostProcessor postHogAsyncMethodPostProcessor(
            ObjectProvider<PostHogInterface> postHog, ObjectProvider<ExceptionReporter> reporter) {
        return new AsyncMethodPostProcessor(postHog, reporter);
    }

    @Bean
    static TaskSchedulerPostProcessor postHogTaskSchedulerPostProcessor(ObjectProvider<ExceptionReporter> reporter) {
        return new TaskSchedulerPostProcessor(reporter);
    }
}
