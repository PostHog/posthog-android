package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Captures the exception that stopped the application from starting. Spring Boot logs it and keeps it from
 * the JVM's uncaught exception handler, so nothing else sees it.
 */
class StartupFailureListener implements ApplicationListener<ApplicationFailedEvent> {

    @Override
    public void onApplicationEvent(ApplicationFailedEvent event) {
        ConfigurableApplicationContext context = event.getApplicationContext();
        try {
            if (context == null || context.getBeanFactory().getBeanNamesForType(PostHogProperties.class, false, false).length == 0) {
                // It failed before the auto-configuration was read, or the application excluded it.
                return;
            }
            PostHogProperties properties = PostHogClientFactory.bind(context.getEnvironment());
            if (!properties.isEnabled() || !properties.getErrorTracking().isEnabled()) {
                return;
            }
            if (context.isActive()) {
                PostHogInterface postHog = context.getBean(PostHogInterface.class);
                new ExceptionReporter(postHog).report(event.getException(), Boundary.APPLICATION_FAILED);
                postHog.flush();
                return;
            }
            // A context that failed to refresh has closed its client already.
            PostHogConfig config = PostHogClientFactory.config(
                    properties,
                    context.getEnvironment(),
                    PostHogAutoConfiguration.applicationPackages(context.getBeanFactory()));
            if (config != null) {
                config.setCaptureUncaughtExceptions(false);
                PostHogInterface postHog = PostHog.with(config);
                new ExceptionReporter(postHog).report(event.getException(), Boundary.APPLICATION_FAILED);
                postHog.close();
            }
        } catch (RuntimeException ignored) {
            // Spring Boot goes on to log the failure that matters.
        }
    }
}
