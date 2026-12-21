package com.posthog.server.internal

import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogThreadFactory
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private const val EXIT_FLUSH_TIMEOUT_MS = 5_000L

private val exitFlushThreads = PostHogThreadFactory("PostHogExitFlushThread")

/**
 * Sends what is still queued when the JVM exits without close(). Returns the hook to remove on
 * close, or null when the JVM refuses it: it is already shutting down, or a SecurityManager forbids
 * hooks.
 */
internal fun addExitFlushHook(
    queue: PostHogQueueInterface<PostHogEvent>,
    config: PostHogConfig,
): Thread? {
    val hook = exitFlushThreads.newThread { flushOnExit(queue, config) }
    return try {
        Runtime.getRuntime().addShutdownHook(hook)
        hook
    } catch (e: Throwable) {
        config.logger.log("Could not add the flush on exit: $e.")
        null
    }
}

internal fun removeExitFlushHook(hook: Thread) {
    try {
        Runtime.getRuntime().removeShutdownHook(hook)
    } catch (ignored: Throwable) {
        // The JVM is already shutting down, so the hook runs next to close().
    }
}

private fun flushOnExit(
    queue: PostHogQueueInterface<PostHogEvent>,
    config: PostHogConfig,
) {
    if (config.optOut) {
        return
    }
    try {
        // A send can outlast the limit, so it runs on a daemon thread that the JVM does not wait for.
        val flush = FutureTask { queue.flushForShutdown() }
        exitFlushThreads.newThread(flush).start()
        flush.get(EXIT_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (e: Throwable) {
        config.logger.log("The flush on exit did not finish: $e.")
    }
}
