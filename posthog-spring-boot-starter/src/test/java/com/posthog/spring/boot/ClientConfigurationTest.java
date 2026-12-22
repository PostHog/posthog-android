package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import org.junit.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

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
            assertThrows(RuntimeException.class, () -> TestApp.builder(
                    WebApplicationType.NONE, FailsAfterClient.class, postHog).run());

            assertEquals("yes", postHog.exception("bean failed").get("redacted"));
        }
    }

    @Test
    public void aFailedStartIsNotSentPastHooksThatNeverRan() throws Exception {
        for (Class<?> application : List.of(FailsBeforeClient.class, FailsBeforeOwnClient.class)) {
            try (FakePostHog postHog = new FakePostHog()) {
                assertThrows(RuntimeException.class, () -> TestApp.builder(
                        WebApplicationType.NONE, application, postHog).run());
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
    public void aFailedStartIsNotCapturedWhenErrorTrackingIsOff() throws Exception {
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(RuntimeException.class, () -> TestApp.builder(
                    WebApplicationType.NONE, FailingRunner.class, postHog, "posthog.error-tracking.enabled=false").run());
            assertEquals(List.of(), postHog.exceptions("", 0));
        }
    }

    private static void assertStartupFailureIsCaptured(Class<?> application, String message) throws Exception {
        try (FakePostHog postHog = new FakePostHog()) {
            assertThrows(
                    RuntimeException.class,
                    () -> TestApp.builder(WebApplicationType.NONE, application, postHog).run());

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
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Failing.class)
    static class Web {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Failing.class)
    static class OwnClient {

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
    static class FailingBean {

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
