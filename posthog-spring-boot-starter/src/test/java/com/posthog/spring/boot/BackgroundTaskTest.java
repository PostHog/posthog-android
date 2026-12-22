package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.posthog.server.PostHogRequestContext;
import com.posthog.server.PostHogRequestContextData;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

public class BackgroundTaskTest {

    @Test
    public void capturesAsyncMethodsWithTheVisitorWhoStartedThem() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, Plain.class)) {
            Jobs jobs = app.context.getBean(Jobs.class);
            try (var ignored = PostHogRequestContext.beginScope(
                    app.client(), new PostHogRequestContextData("user-1", "session-1", null), true)) {
                jobs.run("with visitor");
            }
            jobs.run("without visitor");

            CapturedException exception = app.postHog.exception("async with visitor");
            assertEquals("task unhandled", exception.mechanism());
            assertEquals("spring.async", exception.get("$exception_source"));
            assertEquals("user-1", exception.distinctId());
            assertEquals("session-1", exception.get("$session_id"));
            assertEquals("false", app.postHog.exception("async without visitor").get("$process_person_profile"));
        }
    }

    @Test
    public void leavesAFutureToItsCaller() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, Plain.class)) {
            CompletableFuture<String> result = app.context.getBean(Jobs.class).compute();

            assertThrows(ExecutionException.class, result::get);
            assertEquals(List.of(), app.postHog.exceptions("future failed", 0));
        }
    }

    @Test
    public void keepsTheApplicationsAsyncConfigurer() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, OwnAsync.class)) {
            app.context.getBean(Jobs.class).run("own configurer");

            app.postHog.exception("async own configurer");
            OwnAsync own = app.context.getBean(OwnAsync.class);
            assertEquals(List.of("async own configurer"), own.handled);
            // A @Bean method of the same class still works, which it wouldn't on a replaced bean.
            assertNotNull(app.context.getBean("jobExecutor", Executor.class));
        }
    }

    @Test
    public void capturesScheduledMethodsAndKeepsScheduling() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, Scheduling.class)) {
            CapturedException exception = app.postHog.exceptions("scheduled run", 2).get(0);

            assertEquals("task unhandled", exception.mechanism());
            assertEquals("spring.scheduled", exception.get("$exception_source"));
            assertTrue(app.context.getBean(Scheduling.class).runs.get() >= 2);
        }
    }

    @Test
    public void keepsTheErrorHandlerOfAScheduler() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, OwnScheduler.class)) {
            app.context.getBean(ThreadPoolTaskScheduler.class).schedule(() -> {
                throw new IllegalStateException("own scheduler");
            }, Instant.now()).get();

            app.postHog.exception("own scheduler");
            assertEquals(List.of("own scheduler"), app.context.getBean(OwnScheduler.class).handled);
        }
    }

    @Test
    public void aOneTimeTaskStillFailsItsFuture() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, Scheduling.class)) {
            ThreadPoolTaskScheduler scheduler = app.context.getBean(ThreadPoolTaskScheduler.class);
            Future<?> once = scheduler.schedule(() -> {
                throw new IllegalStateException("one-time task");
            }, Instant.now());
            Future<Object> submitted = scheduler.submit(() -> {
                throw new IllegalStateException("submitted task");
            });

            assertThrows(ExecutionException.class, once::get);
            assertThrows(ExecutionException.class, submitted::get);
            app.postHog.exception("one-time task");
            app.postHog.exception("submitted task");
        }
    }

    @Test
    public void capturesOnTheSchedulerOfVirtualThreads() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, SimpleScheduler.class)) {
            assertTrue(app.postHog.exceptions("simple run", 2).size() >= 2);
        }
    }

    @Test
    public void aTaskOnAThreadOfItsOwnStillEndsIt() throws Exception {
        Thread.UncaughtExceptionHandler original = Thread.getDefaultUncaughtExceptionHandler();
        List<String> ended = new CopyOnWriteArrayList<>();
        Thread.setDefaultUncaughtExceptionHandler((thread, exception) -> ended.add(exception.getMessage()));
        try (TestApp app = TestApp.start(WebApplicationType.NONE, SimpleScheduler.class)) {
            app.context.getBean(SimpleAsyncTaskScheduler.class).execute(() -> {
                throw new IllegalStateException("task on its own thread");
            });

            assertEquals("onuncaughtexception unhandled", app.postHog.exception("task on its own thread").mechanism());
            assertTrue(ended.contains("task on its own thread"));
            assertFalse(ended.contains("simple run"));
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original);
        }
    }

    @Test
    public void capturesAnExceptionThatEndsAThread() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, Plain.class)) {
            Thread thread = new Thread(() -> {
                throw new IllegalStateException("thread died");
            });
            thread.start();
            thread.join();

            assertEquals("onuncaughtexception unhandled", app.postHog.exception("thread died").mechanism());
        }
    }

    static class Jobs {

        @Async
        public void run(String name) {
            throw new IllegalStateException("async " + name);
        }

        @Async
        public CompletableFuture<String> compute() {
            throw new IllegalStateException("future failed");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableAsync
    @Import(Jobs.class)
    static class Plain {}

    @Configuration
    @EnableAutoConfiguration
    @EnableAsync
    @Import(Jobs.class)
    static class OwnAsync implements AsyncConfigurer {

        final List<String> handled = new CopyOnWriteArrayList<>();

        @Bean
        Executor jobExecutor() {
            return Executors.newSingleThreadExecutor();
        }

        @Override
        public Executor getAsyncExecutor() {
            return jobExecutor();
        }

        @Override
        public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
            return (exception, method, params) -> handled.add(exception.getMessage());
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class Scheduling {

        final AtomicInteger runs = new AtomicInteger();

        @Scheduled(fixedDelay = 100)
        void run() {
            if (runs.incrementAndGet() <= 2) {
                throw new IllegalStateException("scheduled run");
            }
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class OwnScheduler {

        final List<String> handled = new CopyOnWriteArrayList<>();

        @Bean
        ThreadPoolTaskScheduler taskScheduler() {
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setErrorHandler(exception -> handled.add(exception.getMessage()));
            return scheduler;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class SimpleScheduler {

        @Bean
        SimpleAsyncTaskScheduler taskScheduler() {
            return new SimpleAsyncTaskScheduler();
        }

        @Scheduled(fixedRate = 200)
        void run() {
            throw new IllegalStateException("simple run");
        }
    }
}
