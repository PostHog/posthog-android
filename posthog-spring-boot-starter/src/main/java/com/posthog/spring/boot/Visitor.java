package com.posthog.spring.boot;

import com.posthog.server.PostHogRequestContextData;

/**
 * Who sent a request, as far as PostHog's headers or cookie tell.
 *
 * @param identified whether the ID may be used for every event of the request. An anonymous ID only goes on
 *     exceptions, which are sent without creating a person.
 * @param optedOut whether the visitor declined tracking, or may have, so nothing about them may be sent
 */
record Visitor(String distinctId, String sessionId, boolean identified, boolean optedOut) {

    static final Visitor UNKNOWN = new Visitor(null, null, false, false);
    static final Visitor OPTED_OUT = new Visitor(null, null, false, true);

    PostHogRequestContextData asContext() {
        return new PostHogRequestContextData(identified ? distinctId : null, sessionId, null);
    }
}
