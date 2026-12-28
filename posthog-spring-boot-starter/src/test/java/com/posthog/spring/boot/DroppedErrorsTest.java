package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ReflectionUtils;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Operators;
import reactor.util.context.Context;

public class DroppedErrorsTest {

    private final ListAppender<ILoggingEvent> log = new ListAppender<>();

    @Before
    public void readLog() {
        // Leaves no hook of another test behind, and checks that the starter adds its own again.
        Hooks.resetOnErrorDropped();
        log.start();
    }

    @After
    public void resetHooks() {
        reactorLogger().detachAppender(log);
        Hooks.resetOnErrorDropped();
    }

    @Test
    public void logsWhatReactorWouldLog() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            drop("no other hook");

            app.postHog.exception("no other hook");
            assertEquals(1, log.list.size());
        }
    }

    @Test
    public void leavesLoggingToTheApplicationsHook() throws Exception {
        List<String> handled = new CopyOnWriteArrayList<>();
        Hooks.onErrorDropped(error -> handled.add(error.getMessage()));
        try (TestApp app = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            drop("application handles it");

            app.postHog.exception("application handles it");
            assertEquals(List.of("application handles it"), handled);
            assertEquals(List.of(), log.list);
        }
    }

    @Test
    public void sendsNothingWhenItCouldBelongToAnotherApplication() throws Exception {
        try (TestApp first = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            // The same project, but the hooks that remove sensitive data can differ.
            try (TestApp second = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
                drop("whose is it");

                assertEquals(List.of(), first.postHog.exceptions("whose is it", 0));
                assertEquals(List.of(), second.postHog.exceptions("whose is it", 0));
            }
            drop("the other one closed");

            first.postHog.exception("the other one closed");
        }
    }

    @Test
    public void capturesOnceForApplicationsThatShareAClient() throws Exception {
        try (FakePostHog postHog = new FakePostHog();
                ConfigurableApplicationContext parent = TestApp.run(WebApplicationType.NONE, List.of(Reactive.class), postHog);
                ConfigurableApplicationContext first = child(parent, postHog);
                ConfigurableApplicationContext second = child(parent, postHog)) {
            drop("shared client");

            postHog.exception("shared client");
        }
    }

    private static ConfigurableApplicationContext child(ConfigurableApplicationContext parent, FakePostHog postHog) {
        return TestApp.builder(WebApplicationType.REACTIVE, List.of(Reactive.class))
                .parent(parent)
                .run(TestApp.arguments(postHog));
    }

    @Test
    public void comesBackAfterTheApplicationReplacedTheHooks() throws Exception {
        Hooks.onErrorDropped(error -> {});
        try (TestApp first = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            drop("first application");
            first.postHog.exception("first application");
        }
        Hooks.resetOnErrorDropped();
        Hooks.onErrorDropped(error -> {});
        try (TestApp second = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            drop("second application");
            second.postHog.exception("second application");
        }
    }

    @Test
    public void capturesOnceWhenAnOlderHookIsStillThere() throws Exception {
        List<String> handled = new CopyOnWriteArrayList<>();
        try (TestApp first = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            // Can't be told from a reset, so the next application adds a hook although the first one is there.
            Hooks.onErrorDropped(error -> handled.add(error.getMessage()));
        }
        try (TestApp second = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            drop("older hook");

            second.postHog.exception("older hook");
            assertEquals(List.of("older hook"), handled);
            assertEquals(List.of(), log.list);
        }
    }

    @Test
    public void anApplicationWithoutAProjectTokenDoesNotCount() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.REACTIVE, Reactive.class);
                TestApp off = TestApp.start(WebApplicationType.REACTIVE, Reactive.class, "posthog.project-token=")) {
            drop("only one can send");

            app.postHog.exception("only one can send");
            assertEquals(List.of(), off.postHog.exceptions("", 0));
        }
    }

    @Test
    public void leavesReactorAloneWithoutAProjectToken() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.REACTIVE, Reactive.class, "posthog.project-token=")) {
            Field hook = ReflectionUtils.findField(Hooks.class, "onErrorDroppedHook");
            ReflectionUtils.makeAccessible(hook);

            assertNull(ReflectionUtils.getField(hook, null));
        }
    }

    private void drop(String message) {
        reactorLogger().addAppender(log);
        Operators.onErrorDropped(new IllegalStateException(message), Context.empty());
    }

    private static Logger reactorLogger() {
        return (Logger) LoggerFactory.getLogger("reactor.core.publisher.Operators");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Reactive {}
}
