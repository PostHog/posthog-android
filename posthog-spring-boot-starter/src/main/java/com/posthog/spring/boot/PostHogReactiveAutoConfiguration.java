package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/** Captures the exceptions of WebFlux requests, and the errors Reactor drops. */
@AutoConfiguration(after = {PostHogAutoConfiguration.class, PostHogErrorTrackingAutoConfiguration.class})
@ConditionalOnWebApplication(type = Type.REACTIVE)
@ConditionalOnBean(ExceptionReporter.class)
@EnableConfigurationProperties(PostHogProperties.class)
public class PostHogReactiveAutoConfiguration {

    @Bean
    PostHogWebFilter postHogWebFilter(
            PostHogInterface postHog,
            PostHogProperties properties,
            Environment environment,
            ExceptionReporter reporter) {
        VisitorResolver visitors = new VisitorResolver(
                properties.getRequestContext(),
                () -> PostHogClientFactory.projectToken(postHog, properties, environment),
                Clock.systemUTC());
        return new PostHogWebFilter(visitors, reporter);
    }

    @Bean
    DroppedErrors postHogDroppedErrors(
            PostHogInterface postHog, PostHogProperties properties, Environment environment, ExceptionReporter reporter) {
        return new DroppedErrors(reporter, PostHogClientFactory.projectToken(postHog, properties, environment));
    }
}
