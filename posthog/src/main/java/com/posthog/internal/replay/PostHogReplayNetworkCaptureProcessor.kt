package com.posthog.internal.replay

import com.posthog.PostHogInternal
import com.posthog.PostHogVisibleForTesting
import com.posthog.internal.PostHogThreadFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val MAX_PENDING_NETWORK_CAPTURE_RECORDS: Int = 32
internal const val MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS: Int = 1_024
internal const val MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES: Long = 16_000_000L

@PostHogInternal
public class PostHogReplayNetworkCaptureProcessor {
    internal class BudgetLease(
        private val bytes: Long,
        private val countsTowardRecordCap: Boolean,
        private val releaseCallback: (Long, Boolean) -> Unit,
    ) {
        private val deferred = AtomicBoolean(false)
        private val released = AtomicBoolean(false)

        internal fun deferRelease(): () -> Unit {
            deferred.set(true)
            return { release() }
        }

        internal fun releaseIfNotDeferred() {
            if (!deferred.get()) {
                release()
            }
        }

        internal fun release() {
            if (released.compareAndSet(false, true)) {
                releaseCallback(bytes, countsTowardRecordCap)
            }
        }
    }

    private class PendingTask(
        val bytes: Long,
        val dropOnNonExplicitStop: Boolean,
        val countsTowardRecordCap: Boolean,
        val task: (BudgetLease) -> Unit,
    )

    private val queueLock = ReentrantLock()
    private val idleCondition = queueLock.newCondition()
    private val queue = ArrayDeque<PendingTask>()
    private var processorActivePlusQueuedTasks: Int = 0
    private var retainedPayloadRecords: Int = 0
    private var retainedTimingRecords: Int = 0
    private var retainedBodyBytes: Long = 0L
    private var workerScheduled: Boolean = false
    private var shutdown: Boolean = false
    private var executor: ScheduledExecutorService? = null

    @Volatile
    private var workerThread: Thread? = null

    internal fun enqueue(
        copiedBodyBytes: Long,
        dropOnNonExplicitStop: Boolean = true,
        countsTowardRecordCap: Boolean = true,
        task: () -> Unit,
    ): Boolean = enqueueWithLease(copiedBodyBytes, dropOnNonExplicitStop, countsTowardRecordCap) { task() }

    internal fun enqueueWithLease(
        copiedBodyBytes: Long,
        dropOnNonExplicitStop: Boolean = true,
        countsTowardRecordCap: Boolean = true,
        task: (BudgetLease) -> Unit,
    ): Boolean {
        queueLock.withLock {
            val bytes = maxOf(0L, copiedBodyBytes)
            if (!reserveRetainedBudgetLocked(bytes, countsTowardRecordCap)) {
                return false
            }
            queue.addLast(PendingTask(bytes, dropOnNonExplicitStop, countsTowardRecordCap, task))
            processorActivePlusQueuedTasks++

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
                    processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
                    if (countsTowardRecordCap) {
                        retainedPayloadRecords = maxOf(0, retainedPayloadRecords - 1)
                    } else {
                        retainedTimingRecords = maxOf(0, retainedTimingRecords - 1)
                    }
                    retainedBodyBytes = maxOf(0L, retainedBodyBytes - bytes)
                    workerScheduled = false
                    idleCondition.signalAll()
                    return false
                }
            }
            return true
        }
    }

    internal fun tryReserve(
        bodyBytes: Long,
        countsTowardRecordCap: Boolean,
    ): BudgetLease? {
        val bytes = maxOf(0L, bodyBytes)
        val reserved = queueLock.withLock { reserveRetainedBudgetLocked(bytes, countsTowardRecordCap) }
        return if (reserved) BudgetLease(bytes, countsTowardRecordCap, ::releaseRetainedBudget) else null
    }

    private fun reserveRetainedBudgetLocked(
        bytes: Long,
        countsTowardRecordCap: Boolean,
    ): Boolean {
        if (shutdown) {
            return false
        }
        val exceedsRecordCap =
            if (countsTowardRecordCap) {
                retainedPayloadRecords + 1 > MAX_PENDING_NETWORK_CAPTURE_RECORDS
            } else {
                retainedTimingRecords + 1 > MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS
            }
        if (exceedsRecordCap ||
            retainedBodyBytes + bytes > MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES
        ) {
            return false
        }
        if (countsTowardRecordCap) {
            retainedPayloadRecords++
        } else {
            retainedTimingRecords++
        }
        retainedBodyBytes += bytes
        return true
    }

    private fun releaseRetainedBudget(
        bytes: Long,
        countsTowardRecordCap: Boolean,
    ) {
        queueLock.withLock {
            if (countsTowardRecordCap) {
                retainedPayloadRecords = maxOf(0, retainedPayloadRecords - 1)
            } else {
                retainedTimingRecords = maxOf(0, retainedTimingRecords - 1)
            }
            retainedBodyBytes = maxOf(0L, retainedBodyBytes - bytes)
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
                val lease = BudgetLease(next.bytes, next.countsTowardRecordCap, ::releaseRetainedBudget)
                try {
                    next.task(lease)
                } catch (_: Throwable) {
                    lease.release()
                } finally {
                    lease.releaseIfNotDeferred()
                    queueLock.withLock {
                        processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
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

    private fun clearQueueLocked(onlyNonExplicitStopScoped: Boolean) {
        if (!onlyNonExplicitStopScoped) {
            while (queue.isNotEmpty()) {
                val removed = queue.removeFirst()
                processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
                if (removed.countsTowardRecordCap) {
                    retainedPayloadRecords = maxOf(0, retainedPayloadRecords - 1)
                } else {
                    retainedTimingRecords = maxOf(0, retainedTimingRecords - 1)
                }
                retainedBodyBytes = maxOf(0L, retainedBodyBytes - removed.bytes)
            }
            return
        }
        val remainingCount = queue.size
        repeat(remainingCount) {
            val task = queue.removeFirst()
            if (task.dropOnNonExplicitStop) {
                processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
                if (task.countsTowardRecordCap) {
                    retainedPayloadRecords = maxOf(0, retainedPayloadRecords - 1)
                } else {
                    retainedTimingRecords = maxOf(0, retainedTimingRecords - 1)
                }
                retainedBodyBytes = maxOf(0L, retainedBodyBytes - task.bytes)
            } else {
                queue.addLast(task)
            }
        }
    }

    @JvmOverloads
    public fun clearPending(onlyNonExplicitStopScoped: Boolean = false) {
        queueLock.withLock {
            clearQueueLocked(onlyNonExplicitStopScoped)
            if (processorActivePlusQueuedTasks == 0) {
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
                clearQueueLocked(onlyNonExplicitStopScoped = false)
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
            while (processorActivePlusQueuedTasks > 0 || workerScheduled) {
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
        get() = queueLock.withLock { retainedPayloadRecords + retainedTimingRecords }

    @get:PostHogVisibleForTesting
    public val pendingBodyBytes: Long
        get() = queueLock.withLock { retainedBodyBytes }
}
