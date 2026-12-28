package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Gives servlet requests a PostHog context and captures the exceptions that end in a 5xx response. */
@AutoConfiguration(after = {PostHogAutoConfiguration.class, PostHogErrorTrackingAutoConfiguration.class})
@ConditionalOnWebApplication(type = Type.SERVLET)
@ConditionalOnSingleCandidate(PostHogInterface.class)
@ConditionalOnProperty(prefix = "posthog", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(PostHogProperties.class)
public class PostHogServletAutoConfiguration {

    @Bean
    PostHogServletFilter postHogServletFilter(
            PostHogInterface postHog,
            PostHogProperties properties,
            Environment environment,
            ObjectProvider<ExceptionReporter> reporter) {
        VisitorResolver visitors = new VisitorResolver(
                properties.getRequestContext(),
                () -> PostHogClientFactory.projectToken(postHog, properties, environment),
                Clock.systemUTC());
        return new PostHogServletFilter(
                postHog, properties.getRequestContext().isEnabled(), visitors, reporter.getIfAvailable());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(ExceptionReporter.class)
    @ConditionalOnClass(name = "org.springframework.web.servlet.HandlerExceptionResolver")
    static class Mvc {

        @Bean
        ExceptionRecorder postHogExceptionRecorder() {
            return new ExceptionRecorder();
        }
    }
}
