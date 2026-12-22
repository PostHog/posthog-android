package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.boot.context.event.SpringApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Captures the exception that stopped the application from starting. Spring Boot logs it and keeps it from
 * the JVM's uncaught exception handler, so nothing else sees it. Registered in spring.factories, because it
 * has to work when no bean does.
 */
class StartupFailureListener implements ApplicationListener<SpringApplicationEvent> {

    /** The customized configuration by context, because a failed context has destroyed its beans. */
    private static final Map<BeanFactory, PostHogConfig> configs = Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public void onApplicationEvent(SpringApplicationEvent event) {
        if (event instanceof ApplicationStartedEvent started) {
            // From here on the client bean is alive, also when a runner fails.
            configs.remove(started.getApplicationContext().getBeanFactory());
        } else if (event instanceof ApplicationFailedEvent failed) {
            onFailure(failed);
        }
    }

    private static void onFailure(ApplicationFailedEvent event) {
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
            // A context that failed to refresh has closed its client already, so send with another one.
            PostHogConfig config = configOfClosedClient(context, properties);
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

    /**
     * The configuration the client had, with what the application's customizers did to it. When the start
     * failed before the client was made, the settings are enough, unless the application configures more
     * than those: a hook that removes sensitive data must not be left out, so then nothing is sent.
     */
    private static PostHogConfig configOfClosedClient(ConfigurableApplicationContext context, PostHogProperties properties) {
        ConfigurableListableBeanFactory beans = context.getBeanFactory();
        PostHogConfig used = configs.remove(beans);
        if (used != null) {
            return used;
        }
        boolean configuresMore = beans.getBeanNamesForType(PostHogConfigCustomizer.class, true, false).length > 0
                || Arrays.stream(beans.getBeanNamesForType(PostHogInterface.class, true, false))
                        .anyMatch(name -> !isAutoConfigured(beans, name));
        return configuresMore
                ? null
                : PostHogClientFactory.config(
                        properties, context.getEnvironment(), PostHogAutoConfiguration.applicationPackages(beans));
    }

    private static boolean isAutoConfigured(ConfigurableListableBeanFactory beans, String name) {
        return beans.containsBeanDefinition(name)
                && PostHogAutoConfiguration.class.getName().equals(beans.getBeanDefinition(name).getFactoryBeanName());
    }

    static void remember(BeanFactory beans, PostHogConfig config) {
        configs.put(beans, config);
    }
}
