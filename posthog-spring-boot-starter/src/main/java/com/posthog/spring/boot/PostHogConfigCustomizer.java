package com.posthog.spring.boot;

import com.posthog.server.PostHogConfig;

/**
 * Changes the configuration of the PostHog client before it starts. Declare a bean of this type for
 * the options that have no {@code posthog.*} property.
 */
@FunctionalInterface
public interface PostHogConfigCustomizer {

    void customize(PostHogConfig config);
}
