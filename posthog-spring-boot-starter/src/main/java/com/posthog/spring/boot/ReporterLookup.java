package com.posthog.spring.boot;

import org.springframework.beans.factory.ObjectProvider;

/**
 * The reporter for code that can run before all beans exist and after the context closed, when the bean
 * factory gives out nothing. So the first one found is kept, and none is an answer too.
 */
final class ReporterLookup {

    private final ObjectProvider<ExceptionReporter> provider;
    private volatile ExceptionReporter reporter;

    ReporterLookup(ObjectProvider<ExceptionReporter> provider) {
        this.provider = provider;
    }

    /** The reporter, or null while there is none. */
    ExceptionReporter get() {
        if (reporter == null) {
            try {
                reporter = provider.getIfAvailable();
            } catch (RuntimeException e) {
                return null;
            }
        }
        return reporter;
    }
}
