package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.Arrays;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Captures the exception that stopped the application from starting. Spring Boot logs it and keeps it from
 * the JVM's uncaught exception handler, so nothing else sees it. Registered in spring.factories, because it
 * has to work when no bean does.
 */
class StartupFailureListener implements ApplicationListener<ApplicationFailedEvent> {

    private static final Log logger = LogFactory.getLog(StartupFailureListener.class);
    private static final String CONFIG = StartupFailureListener.class.getName() + ".config";

    @Override
    public void onApplicationEvent(ApplicationFailedEvent event) {
        ConfigurableApplicationContext context = event.getApplicationContext();
        try {
            // Without a reporter it failed before the auto-configuration was read, or error tracking is off.
            if (context == null
                    || context.getBeanFactory().getBeanNamesForType(ExceptionReporter.class, true, false).length == 0) {
                return;
            }
            if (context.isActive()) {
                ExceptionReporter reporter = context.getBean(ExceptionReporter.class);
                reporter.report(event.getException(), Boundary.APPLICATION_FAILED);
                reporter.client().flush();
                return;
            }
            // A context that failed to refresh has closed its client already, so send with another one.
            PostHogConfig config = configOfClosedClient(context);
            if (config != null) {
                sendOnce(event.getException(), config);
            }
        } catch (RuntimeException ignored) {
            // Spring Boot goes on to log the failure that matters.
        }
    }

    private static void sendOnce(Throwable exception, PostHogConfig config) {
        // The client that closed did all of this already, and here only the exception is left to send.
        config.setCaptureUncaughtExceptions(false);
        config.setLocalEvaluation(false);
        config.setPreloadFeatureFlags(false);
        config.setOnFeatureFlags(null);
        config.setFlagDefinitionCacheProvider(null);
        PostHogInterface postHog = PostHog.with(config);
        try {
            new ExceptionReporter(postHog).report(exception, Boundary.APPLICATION_FAILED);
        } finally {
            postHog.close();
        }
    }

    /**
     * The configuration the client had, with what the application's customizers did to it. When the start
     * failed before the client was made, the settings are enough, unless the application configures more
     * than those: a hook that removes sensitive data must not be left out, so then nothing is sent.
     */
    private static PostHogConfig configOfClosedClient(ConfigurableApplicationContext context) {
        ConfigurableListableBeanFactory beans = context.getBeanFactory();
        String[] clients = beans.getBeanNamesForType(PostHogInterface.class, true, false);
        boolean ownClient = Arrays.stream(clients).anyMatch(name -> !isAutoConfigured(beans, name));
        for (String client : clients) {
            if (isAutoConfigured(beans, client)
                    && beans.getBeanDefinition(client).getAttribute(CONFIG) instanceof PostHogConfig config) {
                return config;
            }
        }
        PostHogConfig settings = PostHogClientFactory.config(
                PostHogClientFactory.bind(context.getEnvironment()),
                context.getEnvironment(),
                PostHogAutoConfiguration.applicationPackages(beans));
        boolean customized = beans.getBeanNamesForType(PostHogConfigCustomizer.class, true, false).length > 0;
        if (!ownClient && !customized) {
            return settings;
        }
        if (ownClient || settings != null) {
            logger.warn("PostHog doesn't capture why the application failed to start, because "
                    + (ownClient ? "its PostHogInterface bean is closed" : "its PostHogConfigCustomizer beans never ran"));
        }
        return null;
    }

    private static boolean isAutoConfigured(ConfigurableListableBeanFactory beans, String name) {
        return beans.containsBeanDefinition(name)
                && PostHogAutoConfiguration.class.getName().equals(beans.getBeanDefinition(name).getFactoryBeanName());
    }

    /** Keeps the customized configuration on the client's bean definition, which outlives the client. */
    static void remember(BeanDefinition client, PostHogConfig config) {
        client.setAttribute(CONFIG, config);
    }
}
