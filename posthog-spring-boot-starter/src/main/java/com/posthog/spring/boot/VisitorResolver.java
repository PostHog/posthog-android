package com.posthog.spring.boot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.posthog.server.PostHogRequestContext;
import com.posthog.server.PostHogRequestContextData;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Reads the visitor of a request: the tracing headers posthog-js adds to fetches, else, when the
 * application allows it, the cookie posthog-js sets, which is all a page load carries. A visitor whose
 * consent cookie says they opted out stays unknown.
 */
final class VisitorResolver {

    private static final Duration SESSION_IDLE_LIMIT = Duration.ofMinutes(30);
    private static final Duration SESSION_LENGTH_LIMIT = Duration.ofHours(24);
    private static final Set<String> OPTED_OUT_VALUES = Set.of("0", "false", "no");

    private final PostHogProperties.RequestContext settings;
    private final Supplier<String> projectToken;
    private final Clock clock;

    VisitorResolver(PostHogProperties.RequestContext settings, Supplier<String> projectToken, Clock clock) {
        this.settings = settings;
        this.projectToken = projectToken;
        this.clock = clock;
    }

    /** Resolves with the given lookups for a header and a cookie, which return null when it is absent. */
    Visitor resolve(UnaryOperator<String> header, UnaryOperator<String> cookie) {
        String token = projectToken.get();
        if (token == null) {
            // The cookies are named after the project, because several projects can share a parent domain. So
            // without the token there is no telling whether the visitor opted out.
            return Visitor.OPTED_OUT;
        }
        String consent = cookie.apply("__ph_opt_in_out_" + token);
        if (consent != null && OPTED_OUT_VALUES.contains(consent.trim().toLowerCase(Locale.ROOT))) {
            return Visitor.OPTED_OUT;
        }
        // Only now, because consent also decides about what else a request tells, such as the browser.
        if (!settings.isEnabled()) {
            return Visitor.UNKNOWN;
        }
        Visitor fromHeaders = visitor(
                header.apply(PostHogRequestContext.DISTINCT_ID_HEADER),
                header.apply(PostHogRequestContext.SESSION_ID_HEADER),
                true);
        if (fromHeaders != Visitor.UNKNOWN || !settings.isReadPosthogCookie()) {
            return fromHeaders;
        }
        String state = cookie.apply(cookieName(token));
        return state == null ? Visitor.UNKNOWN : fromCookie(state);
    }

    private static String cookieName(String projectToken) {
        return "ph_" + projectToken.replace("+", "PL").replace("/", "SL").replace("=", "EQ") + "_posthog";
    }

    private Visitor fromCookie(String value) {
        try {
            // encodeURIComponent wrote the value, and it never writes a space as "+".
            String json = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
            JsonObject state = JsonParser.parseString(json).getAsJsonObject();
            boolean identified = "identified".equals(text(state.get("$user_state")));
            return visitor(text(state.get("distinct_id")), liveSession(state.get("$sesid")), identified);
        } catch (RuntimeException e) {
            // The visitor controls the cookie, so it can hold anything.
            return Visitor.UNKNOWN;
        }
    }

    /**
     * posthog-js keeps [last activity, ID, start] and starts a new session once one of the limits passes. Its
     * older versions leave out the start, which then counts as the last activity.
     */
    private String liveSession(JsonElement session) {
        if (session == null || !session.isJsonArray()) {
            return null;
        }
        JsonArray parts = session.getAsJsonArray();
        if (parts.size() != 2 && parts.size() != 3) {
            return null;
        }
        JsonElement lastActivity = parts.get(0);
        JsonElement start = parts.size() == 3 ? parts.get(2) : lastActivity;
        return isWithin(SESSION_IDLE_LIMIT, lastActivity) && isWithin(SESSION_LENGTH_LIMIT, start)
                ? text(parts.get(1))
                : null;
    }

    /** Counts in both directions, so that a browser clock that runs ahead can't keep a session alive. */
    private boolean isWithin(Duration limit, JsonElement time) {
        return time.isJsonPrimitive()
                && time.getAsJsonPrimitive().isNumber()
                && Math.abs(clock.millis() - time.getAsDouble()) <= limit.toMillis();
    }

    private static String text(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString()
                : null;
    }

    /** The SDK trims, cleans and caps header values. Cookie values are as untrusted, so they take the same way. */
    private static Visitor visitor(String distinctId, String sessionId, boolean identified) {
        Map<String, String> headers = new HashMap<>();
        headers.put(PostHogRequestContext.DISTINCT_ID_HEADER, distinctId);
        headers.put(PostHogRequestContext.SESSION_ID_HEADER, sessionId);
        PostHogRequestContextData clean = PostHogRequestContext.fromHeaders(headers);
        return clean.getDistinctId() == null && clean.getSessionId() == null
                ? Visitor.UNKNOWN
                : new Visitor(clean.getDistinctId(), clean.getSessionId(), identified, false);
    }
}
