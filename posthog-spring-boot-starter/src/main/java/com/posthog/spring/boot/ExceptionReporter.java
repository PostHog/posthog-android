package com.posthog.spring.boot;

import com.posthog.internal.errortracking.PostHogThrowable;
import com.posthog.server.PostHog;
import com.posthog.server.PostHogInterface;
import java.util.HashMap;
import java.util.Map;

/** Sends the exceptions that reach a Spring boundary. Reporting never throws into the application. */
final class ExceptionReporter {

    /** Where an exception was caught, named as sdk-specs' exception-event-metadata asks. */
    enum Boundary {
        /** Left the servlet filter chain, so the container answers with a 500. */
        SERVLET_FILTER("spring.servlet_filter", "middleware", false),
        /** An exception handler turned it into a 5xx response. */
        EXCEPTION_RESOLVER("spring.handler_exception_resolver", "middleware", true),
        WEB_FILTER("spring.web_filter", "middleware", false),
        ASYNC("spring.async", "task", false),
        SCHEDULED("spring.scheduled", "task", false),
        APPLICATION_FAILED("spring.application_failed", "onuncaughtexception", false),
        ERROR_DROPPED("reactor.on_error_dropped", "onunhandledrejection", false);

        private final String source;
        private final String mechanism;
        private final boolean handled;

        Boundary(String source, String mechanism, boolean handled) {
            this.source = source;
            this.mechanism = mechanism;
            this.handled = handled;
        }
    }

    private final PostHogInterface client;

    ExceptionReporter(PostHogInterface client) {
        this.client = client;
    }

    PostHogInterface client() {
        return client;
    }

    void report(Throwable exception, Boundary boundary) {
        report(exception, boundary, null, Map.of());
    }

    /** Reports an exception that goes on to the caller or ends the thread, where nothing should report it again. */
    void reportAndPassOn(Throwable exception, Boundary boundary) {
        report(exception, boundary);
        if (client instanceof PostHog postHog) {
            postHog.markReported(exception);
        }
    }

    /** Whether the exception was sent before it got here. The answer is given once. */
    boolean consumeReported(Throwable exception) {
        return client instanceof PostHog postHog && postHog.consumeReported(exception);
    }

    /** Reports with the given visitor, or with the request context of this thread when it is null. */
    void report(Throwable exception, Boundary boundary, Visitor visitor, Map<String, Object> properties) {
        try {
            if (consumeReported(exception)) {
                return;
            }
            Map<String, Object> all = new HashMap<>(properties);
            all.put("$exception_source", boundary.source);
            // Without this, PostHog would place the error where the server runs.
            all.put("$geoip_disable", true);
            if (visitor != null && visitor.sessionId() != null) {
                all.put("$session_id", visitor.sessionId());
            }
            if (visitor != null && visitor.distinctId() != null && !visitor.identified()) {
                all.put("$process_person_profile", false);
            }
            client.captureException(wrap(exception, boundary), visitor == null ? null : visitor.distinctId(), all);
        } catch (RuntimeException ignored) {
            // The application's own error handling goes on.
        }
    }

    private Throwable wrap(Throwable exception, Boundary boundary) {
        // Only the SDK's own client unwraps it. An application's own implementation gets the exception itself.
        return client instanceof PostHog
                ? new PostHogThrowable(
                        exception,
                        Thread.currentThread(),
                        boundary == Boundary.APPLICATION_FAILED,
                        boundary.handled,
                        boundary.mechanism)
                : exception;
    }
}
