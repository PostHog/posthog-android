package com.posthog.internal.replay

import com.posthog.PostHogEvent
import com.posthog.PostHogInternal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The snapshots queued on one thread between two body byte releases. Runs a callback once all of
 * them have left memory. Holds no snapshot.
 */
internal class PostHogReplayWrites {
    // Starts at one for the callback that isn't set yet.
    private val waiting = AtomicInteger(1)

    @Volatile
    private var callback: (() -> Unit)? = null

    /** Counts one more snapshot. The returned function reports that it left memory. */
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

/** Sets what runs when a replay queue no longer holds this event in memory. */
@PostHogInternal
public fun PostHogEvent.onLeftMemory(callback: () -> Unit) {
    leftMemoryCallback = callback
}

/** Reports that this event was written, discarded or refused by the queue it was added to. */
@PostHogInternal
public fun PostHogEvent.notifyLeftMemory() {
    leftMemoryCallback?.invoke()
}
