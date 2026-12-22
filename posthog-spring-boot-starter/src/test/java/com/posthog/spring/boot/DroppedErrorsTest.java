package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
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
        try (TestApp first = TestApp.start(WebApplicationType.REACTIVE, Reactive.class);
                TestApp second = TestApp.start(WebApplicationType.REACTIVE, Reactive.class)) {
            drop("whose is it");

            assertEquals(List.of(), first.postHog.exceptions("whose is it", 0));
            assertEquals(List.of(), second.postHog.exceptions("whose is it", 0));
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
