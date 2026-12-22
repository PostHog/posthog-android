package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.context.annotation.Bean;

/** Captures the exceptions of WebFlux requests, and the errors Reactor drops. */
@AutoConfiguration(after = PostHogErrorTrackingAutoConfiguration.class)
@ConditionalOnWebApplication(type = Type.REACTIVE)
@ConditionalOnBean(ExceptionReporter.class)
public class PostHogReactiveAutoConfiguration {

    @Bean
    PostHogWebFilter postHogWebFilter(
            PostHogInterface postHog, PostHogProperties properties, ExceptionReporter reporter) {
        VisitorResolver visitors = new VisitorResolver(properties.getRequestContext().isEnabled(), Clock.systemUTC());
        return new PostHogWebFilter(postHog, visitors, reporter);
    }

    @Bean
    DroppedErrors postHogDroppedErrors(ExceptionReporter reporter) {
        return new DroppedErrors(reporter);
    }
}
