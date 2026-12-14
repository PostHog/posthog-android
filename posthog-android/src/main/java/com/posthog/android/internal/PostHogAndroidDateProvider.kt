package com.posthog.android.internal

import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogThreadFactory
import java.time.Clock
import java.util.Date
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Provides the current time, corrected to network time when available.
 *
 * [Clock.millis] on the clock returned by [SystemClock.currentNetworkTimeClock] reads an OS-cached
 * network-time sample; it does not make an NTP or other network request. Retrieving that cached
 * sample uses Binder on Android 13-15, while Android 16 can use shared memory with a Binder fallback.
 * We intentionally accept at most one synchronous IPC per [refreshIntervalMs] to keep this cache
 * simple. Subsequent timestamps are derived from the monotonic
 * [android.os.SystemClock.elapsedRealtime] delta since that anchor.
 *
 * Once a sample has succeeded, later sampling failures extend the existing anchor rather than
 * falling back to the system wall clock: the platform's network clock derives time the same way,
 * and the anchor stays immune to user changes of the device clock.
 *
 * The main thread never makes the IPC: when a sample is due there, it is taken on [refreshExecutor]
 * and the call returns the current anchor, or the system wall clock until the first sample lands.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class PostHogAndroidDateProvider(
    private val networkClock: Clock? =
        runCatching { SystemClock.currentNetworkTimeClock() }.getOrNull(),
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val refreshIntervalMs: Long = REFRESH_INTERVAL_MS,
    private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
    private val refreshExecutor: Executor = defaultRefreshExecutor(),
) : PostHogDateProvider {
    // A network-time sample and the elapsedRealtime at which it was taken, published together as a
    // single immutable value so readers never observe a mixed (torn) anchor.
    private class Anchor(val networkMs: Long, val elapsedMs: Long)

    @Volatile
    private var anchor: Anchor? = null

    // elapsedRealtime of the last IPC attempt (success or failure), throttling attempts to at most
    // one per refreshIntervalMs even when network time is unavailable, so a failing clock does not
    // re-run the Binder IPC on every call.
    @Volatile
    private var lastAttemptElapsedMs: Long? = null

    @Volatile
    private var sampleQueued = false

    override fun currentDate(): Date {
        return Date(currentTimeMillis())
    }

    override fun addSecondsToCurrentDate(seconds: Int): Date {
        return Date(currentTimeMillis() + seconds * 1000L)
    }

    override fun currentTimeMillis(): Long {
        val clock = networkClock ?: return System.currentTimeMillis()
        val elapsed = elapsedRealtimeMs()
        val current = anchor
        val anchorStale = current == null || elapsed - current.elapsedMs >= refreshIntervalMs
        val lastAttempt = lastAttemptElapsedMs
        val mayAttempt = lastAttempt == null || elapsed - lastAttempt >= refreshIntervalMs
        val onMainThread = isMainThread()
        if (anchorStale && mayAttempt) {
            lastAttemptElapsedMs = elapsed
            if (onMainThread) {
                sampleQueued = true
                // a rejected or failed submit is retried after refreshIntervalMs, like a failed sample
                runCatching {
                    refreshExecutor.execute {
                        try {
                            sampleNetworkTime(clock)
                        } finally {
                            sampleQueued = false
                        }
                    }
                }.onFailure { sampleQueued = false }
            } else {
                sampleNetworkTime(clock)?.let { return it }
            }
        } else if (!onMainThread && current == null && sampleQueued) {
            // Background callers may persist the time (e.g. the native crash clock offset), so they
            // take the first sample themselves rather than get the device clock while it is queued.
            sampleNetworkTime(clock)?.let { return it }
        }
        val latest = anchor
        return if (latest != null) latest.networkMs + (elapsed - latest.elapsedMs) else System.currentTimeMillis()
    }

    private fun sampleNetworkTime(clock: Clock): Long? {
        val networkNow = runCatching { clock.millis() }.getOrNull()
        if (networkNow != null) {
            // re-read the monotonic clock: the sample corresponds to the moment millis()
            // returned, and the IPC itself may have blocked long enough to skew the anchor
            anchor = Anchor(networkNow, elapsedRealtimeMs())
        }
        return networkNow
    }

    override fun nanoTime(): Long {
        return System.nanoTime()
    }

    private companion object {
        private const val REFRESH_INTERVAL_MS = 60_000L

        // At most one thread, which exits when idle: a sample is due at most once per refreshIntervalMs.
        private fun defaultRefreshExecutor(): Executor =
            ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue(), PostHogThreadFactory("PostHogNetworkTimeThread"))
    }
}
