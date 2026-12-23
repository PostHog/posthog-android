package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.posthog.server.PostHogRequestContext;
import com.posthog.server.PostHogRequestContextData;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.Test;
import org.springframework.aop.framework.autoproxy.DefaultAdvisorAutoProxyCreator;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.NameMatchMethodPointcut;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Scope;
import org.springframework.context.annotation.ScopedProxyMode;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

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
    public void anAsyncMethodStillRunsAfterTheContextClosed() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        TestApp app = TestApp.start(WebApplicationType.NONE, OwnAsync.class);
        try {
            OwnAsync own = app.context.getBean(OwnAsync.class);
            app.context.getBean("jobExecutor", ExecutorService.class).execute(() -> awaitUninterruptibly(release));
            try (var ignored = PostHogRequestContext.beginScope(
                    app.client(), new PostHogRequestContextData("user-1", "session-1", null), true)) {
                app.context.getBean(Jobs.class).run("after close");
            }
            app.context.close();
            release.countDown();

            assertTrue(own.executor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(List.of("async after close"), own.handled);
        } finally {
            release.countDown();
            app.close();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        while (true) {
            try {
                latch.await(10, TimeUnit.SECONDS);
                return;
            } catch (InterruptedException e) {
                // The scheduler or executor under test shuts down.
            }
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
    public void keepsTheErrorHandlerOfAProxiedScheduler() throws Exception {
        for (Class<?> application : List.of(ProxiedScheduler.class, ScopedScheduler.class)) {
            try (TestApp app = TestApp.start(WebApplicationType.NONE, application)) {
                ThreadPoolTaskScheduler scheduler = app.context.getBean(ThreadPoolTaskScheduler.class);
                assertTrue(AopUtils.isCglibProxy(scheduler));
                scheduler.schedule(() -> {
                    throw new IllegalStateException("proxied scheduler");
                }, Instant.now()).get();

                app.postHog.exception("proxied scheduler");
                assertEquals(List.of("proxied scheduler"), app.context.getBean(OwnScheduler.class).handled);
            }
        }
    }

    @Test
    public void aTaskOnTheCallersThreadStillFailsItsCaller() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, CallersThread.class)) {
            ConcurrentTaskScheduler scheduler = app.context.getBean(ConcurrentTaskScheduler.class);
            assertThrows(IllegalStateException.class, () -> scheduler.execute(() -> {
                throw new IllegalStateException("on the caller's thread");
            }));
            app.postHog.exception("on the caller's thread");

            // Also when that caller is a repeating task itself, which can handle the exception.
            CountDownLatch caught = new CountDownLatch(2);
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    scheduler.execute(() -> {
                        throw new IllegalStateException("inside a repeating task");
                    });
                } catch (IllegalStateException e) {
                    caught.countDown();
                }
            }, Duration.ofMillis(20));
            assertTrue(caught.await(5, TimeUnit.SECONDS));

            scheduler.scheduleWithFixedDelay(() -> {
                throw new IllegalStateException("repeating");
            }, Duration.ofMillis(20));
            assertTrue(app.postHog.exceptions("repeating", 2).size() >= 2);
        }
    }

    @Test
    public void aTaskOnTheThreadOfARequestIsReportedOnce() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.SERVLET, CallersThread.class)) {
            assertEquals(500, app.get("/task").statusCode());

            assertEquals("spring.scheduled", app.postHog.exception("task of a request").get("$exception_source"));
        }
    }

    @Test
    public void leavesASchedulerAloneWhoseTasksItCannotTellApart() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, ForeignExecutor.class)) {
            Object scheduler = app.context.getBean(ConcurrentTaskScheduler.class);

            assertNull(new DirectFieldAccessor(scheduler).getPropertyValue("errorHandler"));
        }
    }

    @Test
    public void ignoresWhatFailsBecauseTheSchedulerShutDown() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (TestApp app = TestApp.start(WebApplicationType.NONE, SimpleScheduler.class)) {
            SimpleAsyncTaskScheduler scheduler = app.context.getBean(SimpleAsyncTaskScheduler.class);
            scheduler.schedule(() -> {
                started.countDown();
                awaitUninterruptibly(release);
                throw new IllegalStateException("after shutdown");
            }, Instant.now());
            assertTrue(started.await(5, TimeUnit.SECONDS));
            scheduler.close();
            release.countDown();

            assertEquals(List.of(), app.postHog.exceptions("after shutdown", 0));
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
            assertTrue(app.postHog.exceptions("simple delayed run", 2).size() >= 2);
            assertTrue(app.postHog.exceptions("simple cron run", 1).size() >= 1);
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

            assertEquals("spring.scheduled", app.postHog.exception("task on its own thread").get("$exception_source"));
            assertTrue(ended.contains("task on its own thread"));
            assertFalse(ended.contains("simple run"));
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original);
        }
    }

    @Test
    public void capturesATaskOnAThreadOfItsOwnWithoutTheJvmsHandler() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, OwnThreadHandler.class)) {
            app.context.getBean(SimpleAsyncTaskScheduler.class).execute(() -> {
                throw new IllegalStateException("thread with a handler");
            });

            assertEquals("spring.scheduled", app.postHog.exception("thread with a handler").get("$exception_source"));
            assertEquals(List.of("thread with a handler"), app.context.getBean(OwnThreadHandler.class).ended);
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
        final ExecutorService executor = Executors.newSingleThreadExecutor();

        @Bean(destroyMethod = "shutdown")
        ExecutorService jobExecutor() {
            return executor;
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

        @Scheduled(fixedDelay = 200)
        void runDelayed() {
            throw new IllegalStateException("simple delayed run");
        }

        @Scheduled(cron = "* * * * * *")
        void runByCron() {
            throw new IllegalStateException("simple cron run");
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class ProxiedScheduler extends OwnScheduler {

        @Bean
        static DefaultAdvisorAutoProxyCreator proxyCreator() {
            DefaultAdvisorAutoProxyCreator creator = new DefaultAdvisorAutoProxyCreator();
            creator.setProxyTargetClass(true);
            return creator;
        }

        @Bean
        static DefaultPointcutAdvisor advisor() {
            NameMatchMethodPointcut schedule = new NameMatchMethodPointcut();
            schedule.setMappedName("schedule");
            schedule.setClassFilter(ThreadPoolTaskScheduler.class::isAssignableFrom);
            return new DefaultPointcutAdvisor(schedule, (MethodInterceptor) MethodInvocation::proceed);
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class ScopedScheduler extends OwnScheduler {

        @Bean
        @Scope(scopeName = "prototype", proxyMode = ScopedProxyMode.TARGET_CLASS)
        @Override
        ThreadPoolTaskScheduler taskScheduler() {
            return super.taskScheduler();
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class OwnThreadHandler {

        final List<String> ended = new CopyOnWriteArrayList<>();

        @Bean
        PostHogConfigCustomizer withoutTheJvmsHandler() {
            return config -> config.setCaptureUncaughtExceptions(false);
        }

        @Bean
        SimpleAsyncTaskScheduler taskScheduler() {
            SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
            scheduler.setThreadFactory(task -> {
                Thread thread = new Thread(task);
                thread.setUncaughtExceptionHandler((ignored, exception) -> ended.add(exception.getMessage()));
                return thread;
            });
            return scheduler;
        }
    }

    @RestController
    static class TaskController {

        private final ConcurrentTaskScheduler scheduler;

        TaskController(ConcurrentTaskScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @GetMapping("/task")
        String task() {
            scheduler.execute(() -> {
                throw new IllegalStateException("task of a request");
            });
            return "done";
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @Import(TaskController.class)
    static class CallersThread {

        @Bean(destroyMethod = "shutdownNow")
        ScheduledExecutorService timer() {
            return Executors.newSingleThreadScheduledExecutor();
        }

        @Bean
        ConcurrentTaskScheduler taskScheduler() {
            return new ConcurrentTaskScheduler(Runnable::run, timer());
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class ForeignExecutor {

        @Bean
        ConcurrentTaskScheduler taskScheduler() {
            return new ConcurrentTaskScheduler(Runnable::run, (ScheduledExecutorService) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ScheduledExecutorService.class}, (proxy, method, arguments) -> null));
        }
    }
}
