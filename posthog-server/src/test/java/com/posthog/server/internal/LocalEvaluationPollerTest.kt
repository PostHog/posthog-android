package com.posthog.server.internal

import com.posthog.server.TestLogger
import com.posthog.server.createLocalEvaluationResponse
import com.posthog.server.createMockHttp
import com.posthog.server.createTestConfig
import com.posthog.server.jsonResponse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class LocalEvaluationPollerTest {
    private class Run(val logger: TestLogger, val executions: AtomicInteger)

    private fun startPoller(pollIntervalSeconds: Int): Run {
        val logger = TestLogger()
        val executions = AtomicInteger()
        val firstExecution = CountDownLatch(1)
        val poller =
            LocalEvaluationPoller(
                config = createTestConfig(logger),
                pollIntervalSeconds = pollIntervalSeconds,
                execute = {
                    executions.incrementAndGet()
                    firstExecution.countDown()
                },
            )
        try {
            poller.start()
            assertTrue(firstExecution.await(5, TimeUnit.SECONDS), "initial load must run")
            // Longer than a 1s period, shorter than the 5s minimum.
            Thread.sleep(1500)
        } finally {
            poller.stop()
        }
        return Run(logger, executions)
    }

    @Test
    fun `interval below minimum is raised to 5 seconds with a warning`() {
        val run = startPoller(pollIntervalSeconds = 1)

        assertEquals(1, run.executions.get())
        assertEquals(1, run.logger.warnings.size)
        assertTrue(run.logger.warnings.single().contains("raised to 5s"))
        assertTrue(run.logger.containsLog("Starting LocalEvaluationPoller with interval 5s"))
    }

    @Test
    fun `negative interval is raised to 5 seconds with a warning`() {
        val run = startPoller(pollIntervalSeconds = -10)

        assertEquals(1, run.executions.get())
        assertEquals(1, run.logger.warnings.size)
        assertTrue(run.logger.warnings.single().contains("pollIntervalSeconds (-10)"))
        assertTrue(run.logger.containsLog("Starting LocalEvaluationPoller with interval 5s"))
    }

    @Test
    fun `interval at or above minimum is kept without a warning`() {
        val run = startPoller(pollIntervalSeconds = 30)

        assertEquals(1, run.executions.get())
        assertTrue(run.logger.warnings.isEmpty())
        assertTrue(run.logger.containsLog("Starting LocalEvaluationPoller with interval 30s"))
    }

    @Test
    fun `zero interval runs the initial load once without recurring polls`() {
        val run = startPoller(pollIntervalSeconds = 0)

        assertEquals(1, run.executions.get())
        // A warning, so it shows without debug logging.
        val warning = run.logger.warnings.single()
        assertTrue(warning.contains("polling is disabled"))
        assertTrue(warning.contains("reloadFeatureFlags()"))
    }

    @Test
    fun `zero interval releases the poller thread after the initial load`() {
        val poller = LocalEvaluationPoller(config = createTestConfig(TestLogger()), pollIntervalSeconds = 0, execute = {})
        try {
            poller.start()
            val executor =
                LocalEvaluationPoller::class.java
                    .getDeclaredField("executor")
                    .apply { isAccessible = true }
                    .get(poller) as ExecutorService
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "no thread may stay parked when polling is disabled")
        } finally {
            poller.stop()
        }
    }

    @Test
    fun `interval of 4 seconds is raised to 5 seconds with a warning`() {
        val run = startPoller(pollIntervalSeconds = 4)

        assertEquals(1, run.logger.warnings.size)
        assertTrue(run.logger.warnings.single().contains("pollIntervalSeconds (4)"))
        assertTrue(run.logger.containsLog("Starting LocalEvaluationPoller with interval 5s"))
    }

    @Test
    fun `interval of exactly 5 seconds is kept without a warning`() {
        val run = startPoller(pollIntervalSeconds = 5)

        assertTrue(run.logger.warnings.isEmpty())
        assertTrue(run.logger.containsLog("Starting LocalEvaluationPoller with interval 5s"))
    }

    @Test
    fun `zero interval loads definitions once and manual reload still fetches`() {
        val logger = TestLogger()
        val response = jsonResponse(createLocalEvaluationResponse(flagKey = "test-flag", aggregationGroupTypeIndex = null))
        val mockServer = createMockHttp(response, response)
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val loaded = CountDownLatch(1)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                com.posthog.internal.PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 0,
                onFeatureFlags = { loaded.countDown() },
            )
        try {
            assertTrue(loaded.await(5, TimeUnit.SECONDS), "initial load must run when polling is disabled")
            Thread.sleep(1500)
            assertEquals(1, mockServer.requestCount, "no recurring fetch when polling is disabled")

            featureFlags.loadFeatureFlagDefinitions()
            assertEquals(2, mockServer.requestCount, "manual reload must still fetch")
        } finally {
            featureFlags.shutDown()
            mockServer.shutdown()
        }
    }
}
