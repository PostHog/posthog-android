package com.posthog.spring.boot;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** The {@code posthog.*} settings of the application. */
@ConfigurationProperties("posthog")
public class PostHogProperties {

    /** Whether PostHog runs. When false, the client bean stays injectable and does nothing. */
    private boolean enabled = true;

    /** Project token, which starts with phc_. Also read from POSTHOG_PROJECT_TOKEN. */
    private String projectToken;

    /** Ingestion host of your PostHog region. Also read from POSTHOG_HOST. */
    private String host;

    /** Personal API key, only needed to evaluate feature flags locally. */
    private String personalApiKey;

    private final ErrorTracking errorTracking = new ErrorTracking();

    private final RequestContext requestContext = new RequestContext();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getProjectToken() {
        return projectToken;
    }

    public void setProjectToken(String projectToken) {
        this.projectToken = projectToken;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public String getPersonalApiKey() {
        return personalApiKey;
    }

    public void setPersonalApiKey(String personalApiKey) {
        this.personalApiKey = personalApiKey;
    }

    public ErrorTracking getErrorTracking() {
        return errorTracking;
    }

    public RequestContext getRequestContext() {
        return requestContext;
    }

    public static class ErrorTracking {

        /** Whether exceptions the application does not handle are captured. */
        private boolean enabled = true;

        /** Package prefixes of your own code. Defaults to the packages Spring Boot scans. */
        private List<String> inAppIncludes = new ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getInAppIncludes() {
            return inAppIncludes;
        }

        public void setInAppIncludes(List<String> inAppIncludes) {
            this.inAppIncludes = inAppIncludes;
        }
    }

    public static class RequestContext {

        /**
         * Whether events carry the person and session that the tracing headers of a request name. The visitor
         * can set these to anything, so pass the ID of the signed-in user when a flag decides about access.
         */
        private boolean enabled = true;

        /**
         * Whether the posthog-js cookie names them when a request has no tracing headers, as on page loads. Leave
         * it off when visitors can opt out, unless posthog-js keeps their choice in a cookie.
         */
        private boolean readPosthogCookie = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isReadPosthogCookie() {
            return readPosthogCookie;
        }

        public void setReadPosthogCookie(boolean readPosthogCookie) {
            this.readPosthogCookie = readPosthogCookie;
        }
    }
}
