package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.example.shop.ShopApplication;
import com.google.gson.JsonObject;
import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogFlagDefinitionCacheProvider;
import com.posthog.server.PostHogInterface;
import com.posthog.server.PostHogRequestContext;
import com.posthog.server.PostHogRequestContextData;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

public class ClientConfigurationTest {

    @Test
    public void withoutATokenTheClientDoesNothing() throws Exception {
        for (String off : new String[] {"posthog.project-token=", "posthog.enabled=false"}) {
            try (TestApp app = TestApp.start(WebApplicationType.SERVLET, Web.class, off)) {
                assertNull(((PostHog) app.client()).getProjectToken());
                app.client().capture("user", "event");
                assertEquals(500, app.get("/fail").statusCode());
                assertEquals(List.of(), app.postHog.exceptions("", 0));
                assertEquals(List.of(), app.postHog.events("event"));
            }
        }
    }

    @Test
    public void readsTheVariablesOfAnImportedEnvFile() throws Exception {
        try (TestApp app = TestApp.start(
                WebApplicationType.SERVLET, Web.class, "posthog.project-token=", "POSTHOG_PROJECT_TOKEN= phc_from_file ")) {
            assertEquals("phc_from_file", ((PostHog) app.client()).getProjectToken());
        }
    }

    @Test
    public void errorTrackingCanBeOffWhileTheRestRuns() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.SERVLET, Web.class, "posthog.error-tracking.enabled=false")) {
            assertEquals(500, app.get("/fail").statusCode());
            app.get("/event", "X-POSTHOG-DISTINCT-ID", "user-1");

            assertEquals(List.of(), app.postHog.exceptions("", 0));
            assertEquals("user-1", app.postHog.events("event").get(0).get("distinct_id").getAsString());
        }
    }

    @Test
    public void marksTheFramesOfTheApplication() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.SERVLET, ShopApplication.class)) {
            app.get("/checkout");
            assertInApp("com.example.shop.", app.postHog.exception("checkout failed"));
        }
        try (TestApp app = TestApp.start(
                WebApplicationType.SERVLET, ShopApplication.class, "posthog.error-tracking.in-app-includes=com.example.payments.")) {
            app.get("/checkout");
            assertInApp("com.example.payments.", app.postHog.exception("checkout failed"));
        }
    }

    private static void assertInApp(String prefix, CapturedException exception) {
        List<String> modules = exception.inAppModules();
        assertFalse(modules.isEmpty());
        assertTrue(modules.toString(), modules.stream().allMatch(name -> name.startsWith(prefix)));
    }

    @Test
    public void startsWithoutTheAutoConfiguredClient() throws Exception {
        for (WebApplicationType type : List.of(WebApplicationType.SERVLET, WebApplicationType.REACTIVE)) {
            try (TestApp app = TestApp.start(type, ExcludedClient.class)) {
                assertEquals(0, app.context.getBeanNamesForType(PostHogInterface.class).length);
                assertEquals(500, app.get("/plain-failure").statusCode());
            }
            try (TestApp app = TestApp.start(type, ExcludedForOwnClient.class)) {
                assertEquals(500, app.get("/fail").statusCode());
                app.postHog.exception("controller failed");
            }
        }
    }

    @Test
    public void staysOutWhenThereAreTwoClients() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.SERVLET, TwoClients.class)) {
            assertEquals(500, app.get("/plain-failure").statusCode());
            assertEquals(List.of(), app.postHog.exceptions("", 0));
        }
    }

    @Test
    public void usesTheApplicationsOwnClient() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.SERVLET, OwnClient.class)) {
            assertSame(app.context.getBean("analytics"), app.client());
            assertEquals(500, app.get("/fail").statusCode());

            assertEquals("spring.servlet_filter", app.postHog.exception("controller failed").get("$exception_source"));
        }
    }

    @Test
    public void capturesARunnerThatStopsTheApplication() throws Exception {
        assertStartupFailureIsCaptured(FailingRunner.class, "runner failed");
    }

    @Test
    public void capturesABeanThatStopsTheApplication() throws Exception {
        assertStartupFailureIsCaptured(FailingBean.class, "bean failed");
    }

    @Test
    public void aFailedStartGoesThroughTheApplicationsHooks() throws Exception {
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(RuntimeException.class, () -> TestApp.run(WebApplicationType.NONE, List.of(FailsAfterClient.class), postHog));

            assertEquals("yes", postHog.exception("bean failed").get("redacted"));
        }
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(RuntimeException.class, () -> TestApp.run(
                    WebApplicationType.NONE, List.of(FailsAfterClient.class, DropAll.class), postHog));

            assertEquals(List.of(), postHog.exceptions("", 0));
        }
    }

    @Test
    public void aFailedStartDoesNotPollForFeatureFlags() throws Exception {
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(RuntimeException.class, () -> TestApp.run(
                    WebApplicationType.NONE, List.of(FailingBean.class), postHog, "posthog.personal-api-key=phx_test"));

            postHog.exception("bean failed");
            assertEquals(List.of("/batch"), postHog.requests);
        }
    }

    @Test
    public void aFailedStartCallsTheFlagHooksOnlyOnce() throws Exception {
        FlagHooks.loaded.set(0);
        FlagHooks.shutDown.set(0);
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(RuntimeException.class, () -> TestApp.run(
                    WebApplicationType.NONE, List.of(FailsAfterClient.class, FlagHooks.class), postHog));

            postHog.exception("bean failed");
            assertEquals(1, FlagHooks.loaded.get());
            assertEquals(1, FlagHooks.shutDown.get());
        }
    }

    @Test
    public void aFailedStartIsNotSentPastHooksThatNeverRan() throws Exception {
        for (Class<?> application :
                List.of(FailsBeforeClient.class, FailsBeforeOwnClient.class, FailsAfterOwnClient.class, FailsWithoutClient.class)) {
            try (FakePostHog postHog = new FakePostHog()) {
                assertThrows(RuntimeException.class, () -> TestApp.run(WebApplicationType.NONE, List.of(application), postHog));
                assertEquals(application.getSimpleName(), List.of(), postHog.exceptions("", 0));
            }
        }
    }

    @Test
    public void respectsAnOptOutBehindAWrappedClient() throws Exception {
        String optedOut = "__ph_opt_in_out_" + TestApp.TOKEN + "=0";
        for (WebApplicationType type : List.of(WebApplicationType.SERVLET, WebApplicationType.REACTIVE)) {
            try (TestApp app = TestApp.start(type, WrappedClient.class)) {
                app.get("/fail", "X-POSTHOG-DISTINCT-ID", "user-1", "Cookie", optedOut, "User-Agent", "secret-browser");
                CapturedException exception = app.postHog.exception("controller failed");
                assertFalse(type + " " + exception, exception.event().toString().contains("user-1"));
                assertFalse(type + " " + exception, exception.event().toString().contains("secret-browser"));
            }
            try (TestApp app = TestApp.start(type, WrappedClient.class)) {
                app.get("/fail", "X-POSTHOG-DISTINCT-ID", "user-1");
                assertEquals("user-1", app.postHog.exception("controller failed").distinctId());
            }
        }
    }

    @Test
    public void respectsAnOptOutWhenTheRequestContextIsOff() throws Exception {
        for (WebApplicationType type : List.of(WebApplicationType.SERVLET, WebApplicationType.REACTIVE)) {
            try (TestApp app = TestApp.start(type, Web.class, "posthog.request-context.enabled=false")) {
                app.get("/fail", "Cookie", "__ph_opt_in_out_" + TestApp.TOKEN + "=0", "User-Agent", "secret-browser");
                CapturedException optedOut = app.postHog.exception("controller failed");
                assertFalse(type + " " + optedOut, optedOut.event().toString().contains("secret-browser"));
            }
            try (TestApp app = TestApp.start(type, Web.class, "posthog.request-context.enabled=false")) {
                app.get("/fail", "X-POSTHOG-DISTINCT-ID", "user-1", "User-Agent", "some-browser");
                CapturedException exception = app.postHog.exception("controller failed");
                assertEquals("some-browser", exception.get("$user_agent"));
                assertFalse(type + " " + exception, exception.event().toString().contains("user-1"));
            }
        }
    }

    @Test
    public void leavesTheRequestContextToTheApplicationWhenItIsOff() throws Exception {
        for (String errorTracking : new String[] {"true", "false"}) {
            try (TestApp app = TestApp.start(
                    WebApplicationType.SERVLET,
                    OwnRequestContext.class,
                    "posthog.request-context.enabled=false",
                    "posthog.error-tracking.enabled=" + errorTracking)) {
                app.get("/event", "X-POSTHOG-DISTINCT-ID", "from-header");
                JsonObject event = app.postHog.event("event");
                assertEquals("signed-in", event.get("distinct_id").getAsString());
                assertEquals("own-session", event.getAsJsonObject("properties").get("$session_id").getAsString());
                assertEquals("acme", event.getAsJsonObject("properties").get("tenant").getAsString());

                app.get("/callable-event", "X-POSTHOG-DISTINCT-ID", "from-header");
                assertFalse(app.postHog.event("callable-event").toString().contains("from-header"));

                assertEquals(500, app.get("/fail").statusCode());
                if (errorTracking.equals("true")) {
                    assertEquals("signed-in", app.postHog.exception("controller failed").distinctId());
                }
            }
        }
    }

    @Test
    public void anOptedOutVisitorDoesNotGetTheContextOfTheApplication() throws Exception {
        String optedOut = "__ph_opt_in_out_" + TestApp.TOKEN + "=0";
        try (TestApp app = TestApp.start(WebApplicationType.SERVLET, OwnRequestContext.class)) {
            app.get("/event", "Cookie", optedOut);
            assertFalse(app.postHog.event("event").toString().contains("signed-in"));

            for (String path : List.of("/fail", "/unavailable")) {
                app.get(path, "Cookie", optedOut);
            }
            for (String message : List.of("controller failed", "unavailable")) {
                String exception = app.postHog.exception(message).event().toString();
                assertFalse(exception, exception.contains("signed-in"));
                assertFalse(exception, exception.contains("own-session"));
                assertFalse(exception, exception.contains("acme"));
            }
        }
    }

    @Test
    public void aFailedStartOfAChildContextGoesThroughTheClientOfItsParent() throws Exception {
        assertChildFailure(List.of(ParentContext.class, Redaction.class), FailingBean.class, 1);
        assertChildFailure(List.of(ParentContext.class, DropAll.class), FailingBean.class, 0);
        assertChildFailure(List.of(ParentContext.class, SilentClient.class), FailingBean.class, 0);
        // This customizer never ran, because the parent has the client.
        assertChildFailure(List.of(ParentContext.class), FailsBeforeClient.class, 0);
        // An active context passes the event on to its parent, which has a listener too.
        assertChildFailure(List.of(ParentContext.class, Redaction.class), FailingRunner.class, 1);
    }

    private static void assertChildFailure(List<Class<?>> parents, Class<?> child, int count) throws Exception {
        try (FakePostHog postHog = new FakePostHog();
                ConfigurableApplicationContext parent = TestApp.run(WebApplicationType.NONE, parents, postHog)) {
            assertThrows(RuntimeException.class, () -> TestApp.builder(WebApplicationType.NONE, List.of(child))
                    .parent(parent)
                    .run(TestApp.arguments(postHog)));

            List<CapturedException> found = postHog.exceptions("failed", count);
            assertEquals(parents + " " + child, count, found.size());
            for (CapturedException exception : found) {
                assertEquals("spring.application_failed", exception.get("$exception_source"));
                assertEquals("yes", exception.get("redacted"));
            }
        }
    }

    @Test
    public void aFailedStartIsNotCapturedWhenErrorTrackingIsOff() throws Exception {
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(RuntimeException.class, () -> TestApp.run(WebApplicationType.NONE, List.of(FailingRunner.class), postHog, "posthog.error-tracking.enabled=false"));
            assertEquals(List.of(), postHog.exceptions("", 0));
        }
    }

    private static void assertStartupFailureIsCaptured(Class<?> application, String message) throws Exception {
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(
                    RuntimeException.class,
                    () -> TestApp.run(WebApplicationType.NONE, List.of(application), postHog));

            CapturedException exception = postHog.exception(message);
            assertEquals("fatal", exception.get("$exception_level"));
            assertEquals("onuncaughtexception unhandled", exception.mechanism());
            assertEquals("spring.application_failed", exception.get("$exception_source"));
        }
    }

    @RestController
    static class Failing {

        private final PostHogInterface postHog;

        Failing(PostHogInterface postHog) {
            this.postHog = postHog;
        }

        @GetMapping("/fail")
        String fail() {
            throw new IllegalStateException("controller failed");
        }

        @GetMapping("/event")
        String event() {
            postHog.capture("event");
            return "ok";
        }

        /** Spring answers this one itself, so it doesn't leave the filter chain. */
        @GetMapping("/unavailable")
        String unavailable() {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
        }

        @GetMapping("/callable-event")
        Callable<String> callableEvent() {
            return () -> {
                postHog.capture("callable-event");
                return "ok";
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Failing.class)
    static class Web {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({Failing.class, OwnBean.class})
    static class OwnClient {}

    @Configuration(proxyBeanMethods = false)
    static class OwnBean {

        @Bean(destroyMethod = "close")
        PostHogInterface analytics(Environment environment) {
            return PostHog.with(PostHogConfig.builder("phc_own")
                    .host(environment.getRequiredProperty("posthog.host"))
                    .flushAt(1)
                    .build());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Failing.class)
    static class OwnRequestContext {

        @Bean
        SignedInUser signedInUser(PostHogInterface postHog) {
            return new SignedInUser(postHog);
        }
    }

    /** An application that opens the context itself, further out than the starter. */
    static class SignedInUser extends OncePerRequestFilter implements Ordered {

        private final PostHogInterface postHog;

        SignedInUser(PostHogInterface postHog) {
            this.postHog = postHog;
        }

        @Override
        public int getOrder() {
            return HIGHEST_PRECEDENCE;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            try (var ignored = PostHogRequestContext.beginScope(
                    postHog, new PostHogRequestContextData("signed-in", "own-session", Map.of("tenant", "acme")), true)) {
                chain.doFilter(request, response);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class ParentContext {}

    @Configuration(proxyBeanMethods = false)
    static class SilentClient {

        @Bean
        PostHogInterface silent() {
            return new PostHog();
        }
    }

    @RestController
    static class PlainFailure {

        @GetMapping("/plain-failure")
        String fail() {
            throw new IllegalStateException("plain failure");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = PostHogAutoConfiguration.class)
    @Import(PlainFailure.class)
    static class ExcludedClient {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = PostHogAutoConfiguration.class)
    @Import({Failing.class, OwnBean.class})
    static class ExcludedForOwnClient {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({PlainFailure.class, OwnBean.class})
    static class TwoClients {

        @Bean(destroyMethod = "close")
        PostHogInterface second(Environment environment) {
            return new OwnBean().analytics(environment);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class FailingRunner {

        @Bean
        ApplicationRunner failingRunner() {
            return arguments -> {
                throw new IllegalStateException("runner failed");
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Failure.class)
    static class FailingBean {}

    @Configuration(proxyBeanMethods = false)
    static class Failure {

        @Bean
        Object failing() {
            throw new IllegalStateException("bean failed");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Redaction {

        @Bean
        PostHogConfigCustomizer redaction() {
            return config -> config.addBeforeSend(event -> {
                event.getProperties().put("redacted", "yes");
                return event;
            });
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FlagHooks {

        static final AtomicInteger loaded = new AtomicInteger();
        static final AtomicInteger shutDown = new AtomicInteger();

        @Bean
        PostHogConfigCustomizer flagHooks() {
            return config -> {
                config.setOnFeatureFlags(loaded::incrementAndGet);
                config.setFlagDefinitionCacheProvider(new PostHogFlagDefinitionCacheProvider() {
                    @Override
                    public CompletionStage<Map<String, Object>> getFlagDefinitions() {
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public CompletionStage<Boolean> shouldFetchFlagDefinitions() {
                        return CompletableFuture.completedFuture(false);
                    }

                    @Override
                    public CompletionStage<Void> onFlagDefinitionsReceived(Map<String, ?> data) {
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public CompletionStage<Void> shutdown() {
                        shutDown.incrementAndGet();
                        return CompletableFuture.completedFuture(null);
                    }
                });
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DropAll {

        @Bean
        PostHogConfigCustomizer dropAll() {
            return config -> config.addBeforeSend(event -> null);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(OwnBean.class)
    static class FailsAfterOwnClient {

        @Bean
        Object failing(PostHogInterface postHog) {
            throw new IllegalStateException("bean failed");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = PostHogAutoConfiguration.class)
    @Import(Failure.class)
    static class FailsWithoutClient {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Redaction.class)
    static class FailsAfterClient {

        @Bean
        Object failing(PostHogInterface postHog) {
            throw new IllegalStateException("bean failed");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({FailingBean.class, Redaction.class})
    static class FailsBeforeClient {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({FailingBean.class, OwnClient.class})
    static class FailsBeforeOwnClient {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Failing.class)
    static class WrappedClient {

        @Bean(destroyMethod = "close")
        PostHogInterface wrapped(Environment environment) {
            PostHogInterface client = PostHog.with(PostHogConfig.builder(TestApp.TOKEN)
                    .host(environment.getRequiredProperty("posthog.host"))
                    .flushAt(1)
                    .build());
            return (PostHogInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {PostHogInterface.class}, (proxy, method, arguments) -> {
                        try {
                            return method.invoke(client, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }
}
