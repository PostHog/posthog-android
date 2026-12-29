package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.posthog.server.PostHogInterface;
import com.posthog.server.PostHogRequestContext;
import com.posthog.server.PostHogRequestContextData;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.OneTimeTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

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

            assertEquals("IllegalStateException", exception.type());
            assertEquals("task unhandled", exception.mechanism());
            assertEquals("spring.scheduled", exception.get("$exception_source"));
            assertTrue(app.context.getBean(Scheduling.class).runs.get() >= 2);
            // The starter doesn't keep Spring Boot from creating its own.
            assertNotNull(app.context.getBean(ThreadPoolTaskScheduler.class));
        }
    }

    @Test
    public void capturesEveryKindOfScheduledMethod() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, EveryKind.class)) {
            assertEquals("IOException", app.postHog.exceptions("fixed rate", 2).get(0).type());
            assertTrue(app.postHog.exceptions("by cron", 1).size() >= 1);
            app.postHog.exception("only once");
        }
    }

    @Test
    public void keepsTheSchedulerAndItsErrorHandler() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, OwnScheduler.class)) {
            app.postHog.exception("own scheduler");
            assertEquals(List.of("own scheduler"), app.context.getBean(OwnScheduler.class).handled);
        }
    }

    @Test
    public void sendsOneEventWhenTheScheduledMethodCapturedItItself() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, CapturesItself.class)) {
            assertNull(app.postHog.exception("captured by the method").get("$exception_source"));
        }
    }

    @Test
    public void capturesOnlyWhatItsOwnApplicationSchedules() throws Exception {
        // They share the registry that observes scheduled methods, as child contexts do with Actuator in the parent.
        try (TestApp idle = TestApp.start(WebApplicationType.NONE, Idle.class, "posthog.project-token=phc_other");
                TestApp failing = TestApp.start(WebApplicationType.NONE, Failing.class)) {
            failing.postHog.exception("of the failing application");

            assertEquals(List.of(), idle.postHog.exceptions("", 0));
            assertEquals(List.of("of the failing application"), Idle.observed);
        }
    }

    @Test
    public void capturesTasksOfASchedulingConfigurerOnTheChosenScheduler() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, OwnConfigurer.class)) {
            assertEquals("spring.scheduled", app.postHog.exception("on configured-1").get("$exception_source"));
            app.postHog.exception("on reports-1");
        }
    }

    @Test
    public void capturesOnTheSchedulerThatAConfigurerSets() throws Exception {
        try (TestApp app = TestApp.start(WebApplicationType.NONE, SetsScheduler.class)) {
            assertEquals("spring.scheduled", app.postHog.exception("on own-executor").get("$exception_source"));
        }
    }

    @Test
    public void ignoresWhatFailsBecauseTheApplicationShutsDown() throws Exception {
        TestApp app = TestApp.start(WebApplicationType.NONE, FailsOnShutdown.class);
        FailsOnShutdown job = app.context.getBean(FailsOnShutdown.class);
        assertTrue(job.started.await(5, TimeUnit.SECONDS));
        app.context.close();

        assertTrue(job.failedBeforeTheClientClosed);
        assertEquals(List.of(), app.postHog.exceptions("shutting down", 0));
        app.close();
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

    /** On the scheduler that Spring Boot uses with virtual threads. */
    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class EveryKind {

        @Bean
        SimpleAsyncTaskScheduler taskScheduler() {
            return new SimpleAsyncTaskScheduler();
        }

        @Scheduled(fixedRate = 200)
        void runAtAFixedRate() throws IOException {
            throw new IOException("fixed rate");
        }

        @Scheduled(cron = "* * * * * *")
        void runByCron() {
            throw new IllegalStateException("by cron");
        }

        @Scheduled(initialDelay = 1)
        void runOnce() {
            throw new IllegalStateException("only once");
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class OwnScheduler {

        final List<String> handled = new CopyOnWriteArrayList<>();

        @Bean
        ThreadPoolTaskScheduler taskScheduler() {
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setErrorHandler(exception -> handled.add(exception.getMessage()));
            return scheduler;
        }

        @Scheduled(initialDelay = 1)
        void run() {
            throw new IllegalStateException("own scheduler");
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class CapturesItself {

        @Autowired
        private PostHogInterface postHog;

        @Scheduled(initialDelay = 1)
        void run() {
            IllegalStateException exception = new IllegalStateException("captured by the method");
            postHog.captureException(exception);
            throw exception;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class Idle implements SchedulingConfigurer {

        static final List<String> observed = new CopyOnWriteArrayList<>();
        private static final ObservationRegistry registry = ObservationRegistry.create();

        static {
            registry.observationConfig().observationHandler(new ObservationHandler<>() {
                @Override
                public void onError(Observation.Context context) {
                    observed.add(context.getError().getMessage());
                }

                @Override
                public boolean supportsContext(Observation.Context context) {
                    return true;
                }
            });
        }

        @Override
        public void configureTasks(ScheduledTaskRegistrar registrar) {
            registrar.setObservationRegistry(registry);
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class Failing extends Idle {

        @Scheduled(initialDelay = 1)
        void run() {
            throw new IllegalStateException("of the failing application");
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class OwnConfigurer implements SchedulingConfigurer {

        @Bean
        ThreadPoolTaskScheduler configured() {
            return scheduler("configured-");
        }

        @Bean
        ThreadPoolTaskScheduler reports() {
            return scheduler("reports-");
        }

        private static ThreadPoolTaskScheduler scheduler(String threads) {
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setThreadNamePrefix(threads);
            return scheduler;
        }

        @Override
        public void configureTasks(ScheduledTaskRegistrar registrar) {
            registrar.addOneTimeTask(new OneTimeTask(OwnConfigurer::fail, Duration.ofMillis(1)));
        }

        /** For what doesn't name a scheduler. */
        @Bean
        ThreadPoolTaskScheduler taskScheduler() {
            return configured();
        }

        @Scheduled(initialDelay = 1, scheduler = "reports")
        void run() {
            fail();
        }

        private static void fail() {
            throw new IllegalStateException("on " + Thread.currentThread().getName());
        }
    }

    /** Replaces the scheduler, so the starter has to come after it. */
    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class SetsScheduler implements SchedulingConfigurer {

        @Bean(destroyMethod = "shutdownNow")
        ScheduledExecutorService executor() {
            return Executors.newSingleThreadScheduledExecutor(task -> new Thread(task, "own-executor"));
        }

        @Override
        public void configureTasks(ScheduledTaskRegistrar registrar) {
            registrar.setScheduler(executor());
        }

        @Scheduled(initialDelay = 1)
        void run() {
            throw new IllegalStateException("on " + Thread.currentThread().getName());
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableScheduling
    static class FailsOnShutdown implements SmartLifecycle {

        final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch stopping = new CountDownLatch(1);
        private final CountDownLatch failed = new CountDownLatch(1);
        volatile boolean failedBeforeTheClientClosed;

        @Scheduled(initialDelay = 1)
        void run() {
            started.countDown();
            awaitUninterruptibly(stopping);
            failed.countDown();
            throw new IllegalStateException("shutting down");
        }

        @Override
        public void start() {}

        /** Runs before any bean is destroyed, so while the client could still send. */
        @Override
        public void stop() {
            stopping.countDown();
            awaitUninterruptibly(failed);
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            failedBeforeTheClientClosed = failed.getCount() == 0;
        }

        @Override
        public boolean isRunning() {
            return stopping.getCount() > 0;
        }
    }
}
