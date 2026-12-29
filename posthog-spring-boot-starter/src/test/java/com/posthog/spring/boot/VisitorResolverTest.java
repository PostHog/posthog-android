package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.Test;

public class VisitorResolverTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long MINUTE = 60_000L;
    private static final String TOKEN = "phc_a+b/c=";
    private static final String COOKIE = "ph_phc_aPLbSLcEQ_posthog";
    private static final String CONSENT = "__ph_opt_in_out_" + TOKEN;

    private final VisitorResolver resolver = new VisitorResolver(
            settings(true, true), () -> TOKEN, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));

    @Test
    public void headersWinOverTheCookie() {
        Visitor visitor = resolve(
                Map.of("X-PostHog-Distinct-Id", " from-header ", "X-PostHog-Session-Id", "session-h"),
                Map.of(COOKIE, state("from-cookie", "identified", NOW, NOW)));

        assertEquals(new Visitor("from-header", "session-h", true, false), visitor);
    }

    @Test
    public void theCookieTellsWhoLoadsAPage() {
        assertEquals(
                new Visitor("user+1@example.com", "session-c", true, false),
                resolve(Map.of(), Map.of(COOKIE, state("user+1@example.com", "identified", NOW, NOW))));
        assertEquals(
                new Visitor("anonymous-1", "session-c", false, false),
                resolve(Map.of(), Map.of(COOKIE, state("anonymous-1", "anonymous", NOW, NOW))));
    }

    @Test
    public void anEndedSessionIsLeftOut() {
        String idle = state("user", "identified", NOW - 31 * MINUTE, NOW - 40 * MINUTE);
        String tooLong = state("user", "identified", NOW, NOW - 25 * 60 * MINUTE);

        assertEquals(new Visitor("user", null, true, false), resolve(Map.of(), Map.of(COOKIE, idle)));
        assertEquals(new Visitor("user", null, true, false), resolve(Map.of(), Map.of(COOKIE, tooLong)));
    }

    @Test
    public void aClockThatRunsAheadDoesNotKeepASessionAlive() {
        String idle = state("user", "identified", NOW + 31 * MINUTE, NOW);
        String tooLong = state("user", "identified", NOW, NOW + 25 * 60 * MINUTE);

        assertEquals(new Visitor("user", null, true, false), resolve(Map.of(), Map.of(COOKIE, idle)));
        assertEquals(new Visitor("user", null, true, false), resolve(Map.of(), Map.of(COOKIE, tooLong)));
    }

    @Test
    public void aSessionWithoutAStartBeginsAtItsLastActivity() {
        String live = encode("{\"distinct_id\":\"user\",\"$sesid\":[" + (NOW - 5 * MINUTE) + ",\"session-2\"]}");
        String idle = encode("{\"distinct_id\":\"user\",\"$sesid\":[" + (NOW - 31 * MINUTE) + ",\"session-2\"]}");

        assertEquals("session-2", resolve(Map.of(), Map.of(COOKIE, live)).sessionId());
        assertNull(resolve(Map.of(), Map.of(COOKIE, idle)).sessionId());
    }

    @Test
    public void anIdThatIsNotAStringIsIgnored() {
        String odd = encode("{\"distinct_id\":false,\"$sesid\":[" + NOW + ",123," + NOW + "]}");

        assertEquals(Visitor.UNKNOWN, resolve(Map.of(), Map.of(COOKIE, odd)));
    }

    @Test
    public void anOptedOutVisitorStaysUnknown() {
        for (String value : new String[] {"0", "false", "No"}) {
            Visitor visitor = resolve(
                    Map.of("X-PostHog-Distinct-Id", "user"),
                    Map.of(CONSENT, value, COOKIE, state("user", "identified", NOW, NOW)));
            assertEquals(Visitor.OPTED_OUT, visitor);
        }
        assertEquals("user", resolve(Map.of("X-PostHog-Distinct-Id", "user"), Map.of(CONSENT, "1")).distinctId());
    }

    @Test
    public void anotherProjectsCookieIsIgnored() {
        assertEquals(
                Visitor.UNKNOWN,
                resolve(Map.of(), Map.of("ph_phc_other_posthog", state("user", "identified", NOW, NOW))));
    }

    @Test
    public void aBrokenCookieIsIgnored() {
        for (String value : new String[] {"", "%", "%7B", "null", "[]", "12", "{\"distinct_id\":{}}", "{\"$sesid\":[1,2]}"}) {
            assertEquals(value, Visitor.UNKNOWN, resolve(Map.of(), Map.of(COOKIE, value)));
        }
        String oddSession = encode("{\"distinct_id\":\"user\",\"$sesid\":[\"x\",\"session\",null]}");
        assertEquals(new Visitor("user", null, false, false), resolve(Map.of(), Map.of(COOKIE, oddSession)));
    }

    @Test
    public void nothingIsReadWhenTheRequestContextIsOff() {
        VisitorResolver off = new VisitorResolver(settings(false, true), () -> TOKEN, Clock.systemUTC());
        assertEquals(Visitor.UNKNOWN, off.resolve(name -> "user", name -> "user"));
    }

    @Test
    public void consentStillCountsWhenTheRequestContextIsOff() {
        VisitorResolver off = new VisitorResolver(settings(false, false), () -> TOKEN, Clock.systemUTC());
        assertEquals(Visitor.OPTED_OUT, off.resolve(name -> "user", Map.of(CONSENT, "0")::get));

        VisitorResolver unsure = new VisitorResolver(settings(false, false), () -> null, Clock.systemUTC());
        assertEquals(Visitor.OPTED_OUT, unsure.resolve(name -> "user", name -> null));
    }

    @Test
    public void theCookieIsOnlyReadWhenTheApplicationAllowsIt() {
        VisitorResolver byDefault = new VisitorResolver(
                new PostHogProperties.RequestContext(), () -> TOKEN, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        Map<String, String> cookies = Map.of(COOKIE, state("user", "identified", NOW, NOW));

        assertEquals(Visitor.UNKNOWN, byDefault.resolve(name -> null, cookies::get));
        // Consent also counts for the headers.
        assertEquals(Visitor.OPTED_OUT, byDefault.resolve(name -> "user", Map.of(CONSENT, "0")::get));
    }

    @Test
    public void withoutATokenTheVisitorCountsAsOptedOut() {
        VisitorResolver unsure = new VisitorResolver(settings(true, true), () -> null, Clock.systemUTC());
        assertEquals(Visitor.OPTED_OUT, unsure.resolve(name -> "user", name -> "0"));
    }

    private static PostHogProperties.RequestContext settings(boolean enabled, boolean readPosthogCookie) {
        PostHogProperties.RequestContext settings = new PostHogProperties.RequestContext();
        settings.setEnabled(enabled);
        settings.setReadPosthogCookie(readPosthogCookie);
        return settings;
    }

    private Visitor resolve(Map<String, String> headers, Map<String, String> cookies) {
        return resolver.resolve(headers::get, cookies::get);
    }

    static String state(String distinctId, String userState, long lastActivity, long start) {
        return encode("{\"distinct_id\":\"" + distinctId + "\",\"$user_state\":\"" + userState + "\",\"$sesid\":["
                + lastActivity + ",\"session-c\"," + start + "]}");
    }

    private static String encode(String json) {
        return URLEncoder.encode(json, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
