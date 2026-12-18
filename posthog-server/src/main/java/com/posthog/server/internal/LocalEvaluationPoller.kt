package com.posthog.server.internal

import com.posthog.PostHogConfig
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Poller for periodically fetching feature flag definitions for local evaluation.
 * A [pollIntervalSeconds] of 0 runs the initial load once without scheduling recurring polls;
 * other values below [MIN_POLL_INTERVAL_SECONDS] are raised to it.
 */
internal class LocalEvaluationPoller(
    private val config: PostHogConfig,
    private val pollIntervalSeconds: Int,
    private val execute: () -> Unit,
) {
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "PostHog-LocalEvaluationPoller").apply {
                isDaemon = true
            }
        }

    private var isStarted = false

    fun start() {
        if (isStarted) {
            config.logger.log("LocalEvaluationPoller already started")
            return
        }

        isStarted = true
        val task =
            Runnable {
                try {
                    execute()
                } catch (e: Throwable) {
                    config.logger.log("Error in LocalEvaluationPoller: ${e.message}")
                }
            }

        if (pollIntervalSeconds == 0) {
            config.logger.logWarning(
                "Automatic flag definition polling is disabled (pollIntervalSeconds = 0). " +
                    "Flag definitions load once at startup and refresh only through reloadFeatureFlags().",
            )
            executor.execute(task)
            // Nothing else is scheduled, so the thread ends once the initial load completes.
            executor.shutdown()
            return
        }

        val effectiveIntervalSeconds =
            if (pollIntervalSeconds < MIN_POLL_INTERVAL_SECONDS) {
                config.logger.logWarning(
                    "pollIntervalSeconds ($pollIntervalSeconds) is below the minimum, " +
                        "raised to ${MIN_POLL_INTERVAL_SECONDS}s. Use 0 to disable polling.",
                )
                MIN_POLL_INTERVAL_SECONDS
            } else {
                pollIntervalSeconds
            }
        config.logger.log("Starting LocalEvaluationPoller with interval ${effectiveIntervalSeconds}s")

        executor.scheduleAtFixedRate(task, 0, effectiveIntervalSeconds.toLong(), TimeUnit.SECONDS)
    }

    fun stop() {
        if (!isStarted) {
            return
        }

        config.logger.log("Stopping LocalEvaluationPoller")
        isStarted = false

        executor.shutdown()
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow()
            }
        } catch (e: InterruptedException) {
            executor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    internal companion object {
        internal const val MIN_POLL_INTERVAL_SECONDS: Int = 5
    }
}
