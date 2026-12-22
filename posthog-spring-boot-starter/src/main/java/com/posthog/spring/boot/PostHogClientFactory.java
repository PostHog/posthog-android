package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import java.util.List;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

/** Turns the application's settings into a client configuration. */
final class PostHogClientFactory {

    static final String TOKEN_VARIABLE = "POSTHOG_PROJECT_TOKEN";
    private static final String HOST_VARIABLE = "POSTHOG_HOST";

    private PostHogClientFactory() {}

    static PostHogProperties bind(Environment environment) {
        return Binder.get(environment).bindOrCreate("posthog", PostHogProperties.class);
    }

    /** The client configuration, or null when PostHog is off or has no project token. */
    static PostHogConfig config(PostHogProperties properties, Environment environment, List<String> packages) {
        String token = projectToken(properties, environment);
        if (!properties.isEnabled() || token == null) {
            return null;
        }
        PostHogConfig.Builder builder = PostHogConfig.builder(token);
        String host = firstText(properties.getHost(), environment.getProperty(HOST_VARIABLE));
        if (host != null) {
            builder.host(host.trim());
        }
        if (StringUtils.hasText(properties.getPersonalApiKey())) {
            builder.personalApiKey(properties.getPersonalApiKey().trim());
        }
        List<String> inApp = properties.getErrorTracking().getInAppIncludes();
        return builder
                .captureUncaughtExceptions(properties.getErrorTracking().isEnabled())
                .inAppIncludes(inApp.isEmpty() ? packages : inApp)
                .build();
    }

    /** The project token of the client the application uses, or null when it can't be known. */
    static String projectToken(PostHogInterface client, PostHogProperties properties, Environment environment) {
        return client instanceof PostHog postHog ? postHog.getProjectToken() : projectToken(properties, environment);
    }

    private static String projectToken(PostHogProperties properties, Environment environment) {
        // The variables also arrive as plain properties when a .env file is imported as one, and Spring
        // binds those names only when they come from the real environment.
        String token = firstText(properties.getProjectToken(), environment.getProperty(TOKEN_VARIABLE));
        return token == null ? null : token.trim();
    }

    private static String firstText(String first, String second) {
        return StringUtils.hasText(first) ? first : StringUtils.hasText(second) ? second : null;
    }
}
