package com.posthog.internal.replay

import com.posthog.PostHogEvent
import com.posthog.PostHogInternal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The snapshots queued during one snapshot capture, with those its hooks queue on the same thread.
 * Runs a callback once each of them was written to disk, discarded or refused. Holds no snapshot.
 */
internal class PostHogReplayWrites {
    /** Whether the capture still runs. Used on its thread only. */
    var capturing: Boolean = true

    // Starts at one for the callback that isn't set yet.
    private val waiting = AtomicInteger(1)

    @Volatile
    private var callback: (() -> Unit)? = null

    /** Counts one more snapshot. Call the returned function once it was written to disk, discarded or refused. */
    fun expect(): () -> Unit {
        waiting.incrementAndGet()
        val left = AtomicBoolean(false)
        return { if (left.compareAndSet(false, true)) countDown() }
    }

    /** Call once, after the last [expect]. */
    fun whenAllLeft(callback: () -> Unit) {
        this.callback = callback
        countDown()
    }

    private fun countDown() {
        if (waiting.decrementAndGet() == 0) callback?.invoke()
    }
}

/**
 * Reports that this event was written to disk, discarded or refused by the queue it was added to.
 * The task that wrote it still references it while it uploads.
 */
@PostHogInternal
public fun PostHogEvent.notifyLeftMemory() {
    leftMemoryCallback?.invoke()
}
