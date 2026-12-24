package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import java.util.List;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

/** Creates the PostHog client from the {@code posthog.*} settings, unless the application has its own. */
@AutoConfiguration
@EnableConfigurationProperties(PostHogProperties.class)
public class PostHogAutoConfiguration {

    private static final Log logger = LogFactory.getLog(PostHogAutoConfiguration.class);
    private static final String CLIENT = "postHog";

    @Bean(name = CLIENT, destroyMethod = "close")
    @ConditionalOnMissingBean(PostHogInterface.class)
    PostHogInterface postHog(
            PostHogProperties properties,
            Environment environment,
            ConfigurableListableBeanFactory beanFactory,
            ObjectProvider<PostHogConfigCustomizer> customizers) {
        PostHogConfig config = PostHogClientFactory.config(properties, environment, applicationPackages(beanFactory));
        if (config == null) {
            if (properties.isEnabled()) {
                logger.warn("PostHog is off: set posthog.project-token or " + PostHogClientFactory.TOKEN_VARIABLE);
            }
            // A client that was never set up ignores every call, so the app can inject it either way.
            return new PostHog();
        }
        customizers.orderedStream().forEach(customizer -> customizer.customize(config));
        StartupFailureListener.remember(beanFactory.getBeanDefinition(CLIENT), config);
        return PostHog.with(config);
    }

    /** The packages Spring Boot scans hold the application's own code. */
    static List<String> applicationPackages(BeanFactory beanFactory) {
        if (!AutoConfigurationPackages.has(beanFactory)) {
            return List.of();
        }
        return AutoConfigurationPackages.get(beanFactory).stream()
                .filter(StringUtils::hasText)
                .map(name -> name + ".")
                .toList();
    }
}
