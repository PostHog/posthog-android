package com.posthog.internal.replay

import com.posthog.PostHogInternal
import com.posthog.PostHogVisibleForTesting
import com.posthog.internal.PostHogThreadFactory
import okio.utf8Size
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val MAX_PENDING_NETWORK_CAPTURE_RECORDS: Int = 32
internal const val MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS: Int = 1_024
internal const val MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES: Long = 16_000_000L

/** The UTF-8 size of [body], or 0 when it is exactly one of the SDK's own [placeholders], which hold no copied body. */
internal fun replayBodyByteCount(
    body: Any?,
    vararg placeholders: String?,
): Long = if (body == null || placeholders.any { it == body }) 0L else body.toString().utf8Size()

@PostHogInternal
public class PostHogReplayNetworkCaptureProcessor {
    internal inner class BudgetLease(
        private var bytes: Long,
        private val countsTowardRecordCap: Boolean,
    ) {
        private val deferred = AtomicBoolean(false)
        private val recordReleased = AtomicBoolean(false)
        private val bytesReleaseQueued = AtomicBoolean(false)

        // Guarded by queueLock, like bytes.
        private var bytesReleased = false

        /**
         * Changes the reserved body bytes to [newBytes]. Returns false, with nothing changed, when
         * they don't fit or the bytes were already freed.
         */
        internal fun resize(newBytes: Long): Boolean =
            queueLock.withLock {
                val resized = retainedBodyBytes - bytes + newBytes
                if (bytesReleased || resized > MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES) {
                    return false
                }
                retainedBodyBytes = resized
                bytes = newBytes
                true
            }

        /** [waitsForCapture] as in [releaseAfterReplayWrite]. */
        internal fun deferRelease(waitsForCapture: Boolean = true): () -> Unit {
            deferred.set(true)
            return { releaseAfterReplayWrite(waitsForCapture) }
        }

        internal fun releaseIfNotDeferred() {
            if (!deferred.get()) {
                release()
            }
        }

        internal fun release() {
            releaseRecord()
            releaseBytes()
        }

        /**
         * Frees the record slot now and the body bytes once the snapshots of the last capture on this
         * thread were written to disk, discarded or refused. Frees both now when no replay executor was
         * ever set. Pass [waitsForCapture] false when that capture may not be the record's only one:
         * the bytes then wait for the replay executor.
         */
        internal fun releaseAfterReplayWrite(waitsForCapture: Boolean = true) {
            val writes = takeEndedCapture().takeIf { waitsForCapture }
            val executor = replayExecutor
            if (executor == null) {
                release()
            } else {
                releaseAfterQueuedWrites(executor, writes)
            }
        }

        internal fun releaseAfterQueuedWrites(
            executor: Executor,
            writes: PostHogReplayWrites? = null,
        ) {
            releaseRecord()
            if (queueLock.withLock { bytes } == 0L || !bytesReleaseQueued.compareAndSet(false, true)) {
                return
            }
            writes?.whenAllLeft { releaseBytes() }
            // Fallback for a snapshot that beforeSend renamed, or that a custom queue or client holds.
            // Two hops: a snapshot waiting to be buffered queues its write one task later when buffering has ended by then.
            executeOrReleaseBytes(executor) {
                executeOrReleaseBytes(executor) { releaseBytes() }
            }
        }

        private fun executeOrReleaseBytes(
            executor: Executor,
            task: Runnable,
        ) {
            if (queueLock.withLock { bytesReleased }) return
            try {
                executor.execute(task)
            } catch (_: Throwable) {
                releaseBytes()
            }
        }

        private fun releaseRecord() {
            if (recordReleased.compareAndSet(false, true)) {
                releaseRetainedRecord(countsTowardRecordCap)
            }
        }

        private fun releaseBytes() {
            queueLock.withLock {
                if (!bytesReleased) {
                    bytesReleased = true
                    retainedBodyBytes = maxOf(0L, retainedBodyBytes - bytes)
                }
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

    // Kept after shutdown, so releases in flight still wait for their writes.
    @Volatile
    private var replayExecutor: Executor? = null

    // The last snapshot capture on this thread. A record is captured and its lease released on the
    // same thread, with no other capture in between.
    private val lastCapture = ThreadLocal<PostHogReplayWrites>()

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
                    undoReservationLocked(queue.removeLast())
                    processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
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
        return if (reserved) BudgetLease(bytes, countsTowardRecordCap) else null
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

    /**
     * Starts a snapshot capture on this thread. Set [PostHogReplayWrites.capturing] to false when it
     * ends. Returns null inside another one, for example in a beforeSend hook: that one counts its
     * snapshots too, as they can hold the same bodies.
     */
    internal fun startSnapshotCapture(): PostHogReplayWrites? {
        if (lastCapture.get()?.capturing == true) return null
        return PostHogReplayWrites().also { lastCapture.set(it) }
    }

    /**
     * Counts a snapshot that this thread's capture is about to queue. Call the returned function once
     * it left memory. Returns null when no capture runs on this thread.
     */
    internal fun expectSnapshotWrite(): (() -> Unit)? = lastCapture.get()?.takeIf { it.capturing }?.expect()

    // Null while a capture still runs: a hook inside it released another record.
    private fun takeEndedCapture(): PostHogReplayWrites? {
        val capture = lastCapture.get()?.takeUnless { it.capturing } ?: return null
        lastCapture.remove()
        return capture
    }

    // Must hold queueLock.
    private fun undoReservationLocked(task: PendingTask) {
        releaseRetainedRecord(task.countsTowardRecordCap)
        retainedBodyBytes = maxOf(0L, retainedBodyBytes - task.bytes)
    }

    private fun releaseRetainedRecord(countsTowardRecordCap: Boolean) {
        queueLock.withLock {
            if (countsTowardRecordCap) {
                retainedPayloadRecords = maxOf(0, retainedPayloadRecords - 1)
            } else {
                retainedTimingRecords = maxOf(0, retainedTimingRecords - 1)
            }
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
                val lease = BudgetLease(next.bytes, next.countsTowardRecordCap)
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
                undoReservationLocked(queue.removeFirst())
                processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
            }
            return
        }
        val remainingCount = queue.size
        repeat(remainingCount) {
            val task = queue.removeFirst()
            if (task.dropOnNonExplicitStop) {
                undoReservationLocked(task)
                processorActivePlusQueuedTasks = maxOf(0, processorActivePlusQueuedTasks - 1)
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

    internal fun prepareForSetup(replayExecutor: Executor? = null) {
        if (replayExecutor != null) {
            this.replayExecutor = replayExecutor
        }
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
