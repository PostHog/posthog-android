package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ApplicationContext;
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
    private static final String SEEN = StartupFailureListener.class.getName() + ".seen";

    @Override
    public void onApplicationEvent(ApplicationFailedEvent event) {
        ConfigurableApplicationContext context = event.getApplicationContext();
        try {
            // Without a reporter it failed before the auto-configuration was read, or error tracking is off.
            if (context != null && isFirstToSee(context.getBeanFactory())) {
                report(event.getException(), context);
            }
        } catch (RuntimeException ignored) {
            // Spring Boot goes on to log the failure that matters.
        }
    }

    /** A context passes its events on to its parent, which has a listener of its own. */
    private static boolean isFirstToSee(ConfigurableListableBeanFactory beans) {
        String[] reporters = localNames(beans, ExceptionReporter.class);
        if (reporters.length == 0 || beans.getBeanDefinition(reporters[0]).hasAttribute(SEEN)) {
            return false;
        }
        beans.getBeanDefinition(reporters[0]).setAttribute(SEEN, true);
        return true;
    }

    /**
     * Reports with the client the context would have used, which can be the one of a parent. When a hook that
     * removes sensitive data could be left out, nothing is sent.
     */
    private static void report(Throwable exception, ConfigurableApplicationContext context) {
        ConfigurableApplicationContext owner = context;
        while (localNames(owner.getBeanFactory(), PostHogInterface.class).length == 0) {
            if (hasCustomizer(owner)) {
                // The client was made in the parent, so these don't apply to it.
                warn("its PostHogConfigCustomizer beans never ran");
                return;
            }
            if (!(owner.getParent() instanceof ConfigurableApplicationContext parent)) {
                return;
            }
            owner = parent;
        }
        if (owner.isActive()) {
            PostHogInterface client = owner.getBean(PostHogInterface.class);
            new ExceptionReporter(client).report(exception, Boundary.APPLICATION_FAILED);
            client.flush();
            return;
        }
        // A context that failed to refresh has closed its client already, so send with another one.
        PostHogConfig config = configOfClosedClient(owner);
        if (config != null) {
            sendOnce(exception, config);
        }
    }

    /**
     * The configuration the client had, with what the application's customizers did to it. When the start failed
     * before the client was made, the settings are enough, unless there are customizers.
     */
    private static PostHogConfig configOfClosedClient(ConfigurableApplicationContext context) {
        ConfigurableListableBeanFactory beans = context.getBeanFactory();
        String client = localNames(beans, PostHogInterface.class)[0];
        if (!beans.containsBeanDefinition(client)
                || !PostHogAutoConfiguration.class.getName().equals(beans.getBeanDefinition(client).getFactoryBeanName())) {
            warn("its PostHogInterface bean is closed");
            return null;
        }
        if (beans.getBeanDefinition(client).getAttribute(CONFIG) instanceof PostHogConfig used) {
            return used;
        }
        PostHogConfig settings = PostHogClientFactory.config(
                PostHogClientFactory.bind(context.getEnvironment()),
                context.getEnvironment(),
                PostHogAutoConfiguration.applicationPackages(beans));
        for (ApplicationContext current = context; current != null && settings != null; current = current.getParent()) {
            // The client also gets those of the parents.
            if (hasCustomizer(current)) {
                warn("its PostHogConfigCustomizer beans never ran");
                return null;
            }
        }
        return settings;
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

    private static boolean hasCustomizer(ApplicationContext context) {
        // A closed context doesn't answer itself.
        ListableBeanFactory beans =
                context instanceof ConfigurableApplicationContext own ? own.getBeanFactory() : context;
        return localNames(beans, PostHogConfigCustomizer.class).length > 0;
    }

    /** Leaves out the beans of the parents, and creates none. */
    private static String[] localNames(ListableBeanFactory beans, Class<?> type) {
        return beans.getBeanNamesForType(type, true, false);
    }

    private static void warn(String reason) {
        logger.warn("PostHog doesn't capture why the application failed to start, because " + reason);
    }

    /** Keeps the customized configuration on the client's bean definition, which outlives the client. */
    static void remember(BeanDefinition client, PostHogConfig config) {
        client.setAttribute(CONFIG, config);
    }
}
