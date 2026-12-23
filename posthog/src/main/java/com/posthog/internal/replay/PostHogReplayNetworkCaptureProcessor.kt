package com.posthog.internal.replay

import com.posthog.PostHogInternal
import com.posthog.PostHogVisibleForTesting
import com.posthog.internal.PostHogThreadFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val MAX_PENDING_NETWORK_CAPTURE_RECORDS: Int = 32
internal const val MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES: Long = 16_000_000L

@PostHogInternal
public class PostHogReplayNetworkCaptureProcessor {
    private class PendingTask(
        val bytes: Long,
        val task: () -> Unit,
    )

    private val queueLock = ReentrantLock()
    private val idleCondition = queueLock.newCondition()
    private val queue = ArrayDeque<PendingTask>()
    private var activePlusQueuedRecords: Int = 0
    private var activePlusQueuedBodyBytes: Long = 0L
    private var workerScheduled: Boolean = false
    private var shutdown: Boolean = false
    private var executor: ScheduledExecutorService? = null

    @Volatile
    private var workerThread: Thread? = null

    internal fun enqueue(
        copiedBodyBytes: Long,
        task: () -> Unit,
    ): Boolean {
        queueLock.withLock {
            if (shutdown) {
                return false
            }
            val bytes = maxOf(0L, copiedBodyBytes)
            if (activePlusQueuedRecords + 1 > MAX_PENDING_NETWORK_CAPTURE_RECORDS ||
                activePlusQueuedBodyBytes + bytes > MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES
            ) {
                return false
            }
            queue.addLast(PendingTask(bytes, task))
            activePlusQueuedRecords++
            activePlusQueuedBodyBytes += bytes

            val exec =
                executor ?: Executors.newSingleThreadScheduledExecutor(
                    PostHogThreadFactory("PostHogReplayNetworkCaptureThread"),
                ).also { executor = it }

            if (!workerScheduled) {
                workerScheduled = true
                val scheduled =
                    try {
                        exec.execute { drainLoop(exec) }
                        true
                    } catch (_: Throwable) {
                        false
                    }
                if (!scheduled) {
                    queue.removeLast()
                    activePlusQueuedRecords = maxOf(0, activePlusQueuedRecords - 1)
                    activePlusQueuedBodyBytes = maxOf(0L, activePlusQueuedBodyBytes - bytes)
                    workerScheduled = false
                    idleCondition.signalAll()
                    return false
                }
            }
            return true
        }
    }

    private fun drainLoop(ownerExecutor: ScheduledExecutorService) {
        workerThread = Thread.currentThread()
        try {
            while (true) {
                val next =
                    queueLock.withLock {
                        if (executor !== ownerExecutor) {
                            return
                        }
                        val item = queue.removeFirstOrNull()
                        if (item == null) {
                            workerScheduled = false
                            idleCondition.signalAll()
                            return
                        }
                        item
                    }
                try {
                    next.task()
                } catch (_: Throwable) {
                } finally {
                    queueLock.withLock {
                        activePlusQueuedRecords = maxOf(0, activePlusQueuedRecords - 1)
                        activePlusQueuedBodyBytes = maxOf(0L, activePlusQueuedBodyBytes - next.bytes)
                        idleCondition.signalAll()
                    }
                }
            }
        } finally {
            if (workerThread === Thread.currentThread()) {
                workerThread = null
            }
        }
    }

    public fun clearPending() {
        queueLock.withLock {
            while (queue.isNotEmpty()) {
                val removed = queue.removeFirst()
                activePlusQueuedRecords = maxOf(0, activePlusQueuedRecords - 1)
                activePlusQueuedBodyBytes = maxOf(0L, activePlusQueuedBodyBytes - removed.bytes)
            }
            if (activePlusQueuedRecords == 0) {
                idleCondition.signalAll()
            }
        }
    }

    internal fun prepareForSetup() {
        queueLock.withLock {
            shutdown = false
        }
    }

    internal fun shutdown() {
        val exec =
            queueLock.withLock {
                while (queue.isNotEmpty()) {
                    val removed = queue.removeFirst()
                    activePlusQueuedRecords = maxOf(0, activePlusQueuedRecords - 1)
                    activePlusQueuedBodyBytes = maxOf(0L, activePlusQueuedBodyBytes - removed.bytes)
                }
                shutdown = true
                val current = executor
                executor = null
                workerScheduled = false
                idleCondition.signalAll()
                current
            }
        runCatching { exec?.shutdown() }
    }

    @PostHogVisibleForTesting
    public fun awaitIdle(timeoutMs: Long = 5_000L): Boolean {
        if (Thread.currentThread() === workerThread) {
            return false
        }
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(maxOf(0L, timeoutMs))
        queueLock.withLock {
            while (activePlusQueuedRecords > 0 || workerScheduled) {
                if (Thread.currentThread() === workerThread || remainingNanos <= 0L) {
                    return false
                }
                remainingNanos =
                    try {
                        idleCondition.awaitNanos(remainingNanos)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
            }
            return true
        }
    }

    @get:PostHogVisibleForTesting
    public val pendingRecordCount: Int
        get() = queueLock.withLock { activePlusQueuedRecords }

    @get:PostHogVisibleForTesting
    public val pendingBodyBytes: Long
        get() = queueLock.withLock { activePlusQueuedBodyBytes }
}
