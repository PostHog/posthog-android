package com.posthog.android.replay

import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.executeSafely
import com.posthog.internal.replay.notifyLeftMemory
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A replay queue that wraps an inner queue (for actual API sends) and a
 * [PostHogReplayBufferQueue] (for buffering snapshots until minimum session
 * duration is met).
 *
 * The queue is passive — it delegates all buffering decisions to a
 * [PostHogReplayBufferDelegate]. When [PostHogReplayBufferDelegate.isBuffering]
 * is true, snapshots are routed to the buffer and `flush()` calls are suppressed.
 */
internal class PostHogReplayQueue internal constructor(
    private val config: PostHogConfig,
    private val innerQueue: PostHogQueueInterface<PostHogEvent>,
    replayStoragePrefix: String?,
    private val executor: ExecutorService,
    beforeBufferMigrateForTesting: (() -> Unit)? = null,
) : PostHogQueueInterface<PostHogEvent> {
    private val replayDir = replayStoragePrefix?.let { File(it, config.projectToken) }

    private val bufferQueue: PostHogReplayBufferQueue =
        PostHogReplayBufferQueue(
            config,
            if (replayStoragePrefix != null) {
                File("$replayStoragePrefix-buffer", config.projectToken)
            } else {
                File(System.getProperty("java.io.tmpdir"), "posthog-replay-buffer/${config.projectToken}")
            },
            beforeBufferMigrateForTesting,
        )

    // The masking generation of the oldest buffered snapshot. Guarded by [bufferedMaskingLock].
    private var bufferedMaskingGeneration: Int? = null
    private val bufferedMaskingLock = Any()

    init {
        // Queue cleanup before any writes, without doing disk IO on the setup caller's thread.
        executor.executeSafely {
            bufferQueue.clear()
        }
    }

    internal var bufferDelegate: PostHogReplayBufferDelegate? = null
        set(value) {
            field = value
            // A generation only means something to the delegate that issued it.
            synchronized(bufferedMaskingLock) { bufferedMaskingGeneration = null }
        }

    /**
     * The time span (in millis) of buffered snapshots (oldest to newest).
     */
    internal val bufferDurationMs: Long?
        get() = bufferQueue.bufferDurationMs

    /**
     * Number of events currently in the buffer.
     */
    internal val bufferDepth: Int
        get() = bufferQueue.depth

    private val pendingBufferClears = AtomicInteger(0)

    private val currentBufferEpoch = AtomicLong(nextBufferEpoch())

    /**
     * Changed by every buffer clear, so replay records taken before a discard can tell. Drawn from
     * one process-wide counter: a batch held across close() and a setup() for another project can't
     * match the new queue's epoch, even when the session ID is kept.
     */
    internal val bufferEpoch: Long
        get() = currentBufferEpoch.get()

    internal val isBufferClearPending: Boolean
        get() = pendingBufferClears.get() > 0

    /**
     * Approximate number of events currently in the inner replay queue directory.
     */
    internal val depth: Int
        get() = replayDir?.listFiles()?.size ?: 0

    override val size: Int
        get() = innerQueue.size

    override fun add(record: PostHogEvent) = notifyLeftMemoryUnlessPassedOn(record) { route(record) }

    // Runs [add], which returns whether it passed [record] on to a queue or task that reports it later.
    private inline fun notifyLeftMemoryUnlessPassedOn(
        record: PostHogEvent,
        add: () -> Boolean,
    ) {
        var passedOn = false
        try {
            passedOn = add()
        } finally {
            if (!passedOn) record.notifyLeftMemory()
        }
    }

    private fun route(record: PostHogEvent): Boolean {
        val maskingGeneration = bufferDelegate?.currentCaptureMaskingGeneration()
        // Read on the add() caller's thread: it is marked there only.
        val markingDelegate = bufferDelegate
        val finalizingStopEpoch = markingDelegate?.finalizingStopEpoch
        if (isStaleStopBatch(finalizingStopEpoch, markingDelegate)) return false
        if (bufferDelegate?.shouldBufferSnapshot() != true) {
            return persist(record, maskingGeneration)
        }

        bufferDelegate?.willBufferSnapshot()
        return try {
            executor.execute {
                notifyLeftMemoryUnlessPassedOn(record) {
                    // Checked again on the executor: a rotation's clear may have run first, and the batch
                    // would then sit in the next session's buffer; an opt-out may have uninstalled replay.
                    if (isStaleStopBatch(finalizingStopEpoch, markingDelegate)) return@notifyLeftMemoryUnlessPassedOn false
                    val delegate = bufferDelegate
                    if (finalizingStopEpoch != null && delegate != null) {
                        var passedOn = false
                        delegate.finalizingStop(finalizingStopEpoch) { passedOn = addOnExecutor(record, maskingGeneration) }
                        passedOn
                    } else {
                        addOnExecutor(record, maskingGeneration)
                    }
                }
            }
            true
        } catch (_: Throwable) {
            // RejectedExecutionException once the executor is shut down
            false
        }
    }

    private fun persist(
        record: PostHogEvent,
        maskingGeneration: Int?,
    ): Boolean {
        if (!shouldPersist() || isMaskingStale(record, maskingGeneration)) return false
        innerQueue.add(record)
        return true
    }

    // A stop's batch whose buffer was discarded (a session rotation), or whose replay was uninstalled
    // or opted out of, since it was sent. Without its delegate it would skip the minimum-duration hold.
    private fun isStaleStopBatch(
        finalizingStopEpoch: Long?,
        markingDelegate: PostHogReplayBufferDelegate?,
    ): Boolean {
        if (finalizingStopEpoch == null) return false
        if (finalizingStopEpoch == bufferEpoch && bufferDelegate === markingDelegate && !config.optOut) return false
        config.logger.log("Dropped a stopped recording's replay batch: its replay buffer was discarded.")
        return true
    }

    private fun addOnExecutor(
        record: PostHogEvent,
        maskingGeneration: Int?,
    ): Boolean {
        if (bufferDelegate?.shouldBufferSnapshot() == true) {
            // Checked on the executor: a masking drop bumps the generation before scheduling
            // its clear here, so a stale frame lands before the clear or is discarded now.
            if (isMaskingStale(record, maskingGeneration)) return false
            val label = maskingGeneration ?: bufferDelegate?.currentMaskingGeneration()
            bufferQueue.add(record)
            // The frame's own stamp, not the live value: a flag turning on after the stale check
            // must still keep this window from migrating.
            synchronized(bufferedMaskingLock) {
                bufferedMaskingGeneration = bufferedMaskingGeneration ?: label
            }
            config.logger.log("Buffered replay event '${record.event}'. Buffer depth: ${bufferQueue.depth}")
            bufferDelegate?.onReplayBufferSnapshot(this)
            return false
        }
        return persist(record, maskingGeneration)
    }

    private fun isMaskingStale(
        record: PostHogEvent,
        maskingGeneration: Int?,
    ): Boolean {
        if (maskingGeneration == null || bufferDelegate?.isMaskingGenerationStale(maskingGeneration) != true) {
            return false
        }
        config.logger.log("Dropped replay event '${record.event}' captured before stricter masking applied.")
        return true
    }

    // A delegate that reports recording inactive means a snapshot slipped through after recording
    // stopped (e.g. a fresh-false remote config); drop it rather than persist/send it. With no
    // delegate (recording not yet wired) the queue persists as before. The delegate reports active
    // for a batch that finalizes an explicit stop (a thread-local set around that capture).
    private fun shouldPersist(): Boolean = bufferDelegate?.isActive != false

    override fun flush() {
        if (bufferDelegate?.isBuffering == true) {
            config.logger.log("Replay queue flush suppressed — still buffering")
            return
        }
        innerQueue.flush()
    }

    override fun start() {
        innerQueue.start()
    }

    override fun stop() {
        innerQueue.stop()
    }

    override fun clear() {
        innerQueue.clear()
        clearBuffer()
    }

    /**
     * Migrates all currently buffered items to the inner replay queue.
     *
     * This is called by the buffer delegate after a buffered write completes.
     * It should be scheduled off the caller/UI thread because migration does disk IO.
     *
     * Returns false when skipped because a mask flag turned on after the buffered snapshots were
     * captured; the buffer is left for the clear that turn-on scheduled.
     */
    internal fun migrateBufferToQueue(): Boolean {
        if (isBufferClearPending) {
            config.logger.log("Replay buffer migration skipped: a buffer clear is pending")
            return true
        }
        val bufferedCount = bufferQueue.depth
        if (bufferedCount == 0) {
            config.logger.log("No buffered replay events to migrate")
            return true
        }

        var maskingStale = false
        val migrated =
            bufferQueue.migrateAllTo(innerQueue) {
                maskingStale = !claimBufferedMaskingGeneration()
                maskingStale || isBufferClearPending
            }
        if (maskingStale) {
            config.logger.log("Replay buffer migration skipped: a mask flag turned on and the buffer is about to be cleared")
            return false
        }
        config.logger.log(
            "Migrated $migrated/$bufferedCount buffered replay events to replay queue.",
        )
        return true
    }

    // Runs under the buffer IO lock right before the items are taken. Reading the delegate's
    // generation also applies a mask flag that turned on since the last read.
    private fun claimBufferedMaskingGeneration(): Boolean {
        val current = bufferDelegate?.currentMaskingGeneration()
        synchronized(bufferedMaskingLock) {
            val buffered = bufferedMaskingGeneration
            if (buffered != null && current != null && buffered != current) {
                return false
            }
            bufferedMaskingGeneration = null
            return true
        }
    }

    /** Changes [bufferEpoch] ahead of a [clearBuffer] that the caller schedules itself. */
    internal fun advanceBufferEpoch(): Pair<Long, Long> {
        val next = nextBufferEpoch()
        val previous = currentBufferEpoch.getAndSet(next)
        return previous to next
    }

    /**
     * Discards all buffered replay events.
     *
     * Scheduled fire-and-forget on the replay executor rather than blocking on the result. This is
     * called from [onSessionIdChanged] on the caller's thread — the main thread on an identify() at
     * login — and a blocking wait there stalls the UI long enough to ANR when the single-threaded
     * executor is busy with snapshot disk IO. The executor is single-threaded and FIFO, so the clear
     * still runs before any subsequently-scheduled add()/migrate; only the caller's wait is dropped.
     */
    internal fun clearBuffer(advanceEpoch: Boolean = true) {
        if (advanceEpoch) advanceBufferEpoch()
        // Counted before scheduling: a migrate running on another executor must not persist
        // frames this clear is about to discard.
        pendingBufferClears.incrementAndGet()
        try {
            executor.execute {
                try {
                    bufferQueue.clear()
                    synchronized(bufferedMaskingLock) { bufferedMaskingGeneration = null }
                    config.logger.log("Replay buffer cleared")
                } finally {
                    pendingBufferClears.decrementAndGet()
                }
            }
        } catch (e: Throwable) {
            pendingBufferClears.decrementAndGet()
            config.logger.log("Replay buffer clear could not be scheduled: $e.")
        }
    }

    /**
     * Notifies the buffer delegate about snapshots that are already buffered, as a buffered write would.
     *
     * A buffered write is otherwise the only thing that makes the delegate reconsider the buffer, and
     * none arrives once [PostHogReplayBufferDelegate.isBuffering] turns false. Scheduled on the same
     * FIFO executor as [clearBuffer], so a session rotation's pending clear runs first and the
     * delegate is never offered the previous session's window.
     */
    internal fun recheckBuffer() {
        executor.executeSafely {
            if (bufferQueue.depth > 0) {
                bufferDelegate?.onReplayBufferSnapshot(this)
            }
        }
    }

    private companion object {
        private val bufferEpochs = AtomicLong(0)

        fun nextBufferEpoch(): Long = bufferEpochs.incrementAndGet()
    }
}
