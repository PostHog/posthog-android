package com.posthog.android.internal.errortracking

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Debug
import com.posthog.android.internal.getActivityManager
import com.posthog.internal.formatISO8601Date
import java.util.Date

/**
 * Records the app's memory state whenever the system reports memory pressure,
 * so a later low memory kill shows how close the app got. The property names
 * match the iOS SDK's.
 *
 * Android 14 stopped sending the running-app trim levels, so on newer devices
 * only [ComponentCallbacks2.onLowMemory] and the background levels arrive.
 *
 * The callbacks arrive on the main thread, right when memory is short, so they
 * only fix the level, count and time. [onChange] gets a function that takes the
 * full sample, to call on a background thread: reading the footprint walks the
 * process's memory maps.
 */
internal class MemoryPressureMonitor(
    private val context: Context,
    private val onChange: (sample: () -> Map<String, Any>) -> Unit,
    private val now: () -> Date,
) : ComponentCallbacks2 {
    private val lock = Any()
    private var events = 0

    fun start() {
        context.registerComponentCallbacks(this)
    }

    fun stop() {
        context.unregisterComponentCallbacks(this)
    }

    // The levels are deprecated in API 35 because 34+ stops sending most of them, not replaced.
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        val pressure =
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "critical"
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "critical"
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "warning"
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "warning"
                // UI_HIDDEN and BACKGROUND are routine on every backgrounding, not pressure
                else -> return
            }
        record(pressure)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() {
        record("critical")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    // Runs on the main thread inside a system callback, so nothing may escape, not even an OutOfMemoryError.
    internal fun record(pressure: String) {
        try {
            recordUnsafe(pressure)
        } catch (_: Throwable) {
            // best effort: a lost sample only loses context on a later report
        }
    }

    // Held from counting through hand-off, so samples are queued in the order they happened.
    private fun recordUnsafe(pressure: String) {
        synchronized(lock) {
            events++
            val count = events
            val at = formatISO8601Date(now())
            onChange {
                val memory =
                    mutableMapOf<String, Any>(
                        PRESSURE_KEY to pressure,
                        PRESSURE_EVENTS_KEY to count,
                        PRESSURE_AT_KEY to at,
                    )
                footprintBytes()?.let { memory[FOOTPRINT_KEY] = it }
                availableBytes()?.let { memory[AVAILABLE_KEY] = it }
                memory
            }
        }
    }

    // Total PSS of this process: what Android weighs when it picks a process to kill.
    private fun footprintBytes(): Long? =
        runCatching {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            info.totalPss.toLong() * 1024
        }.getOrNull()?.takeIf { it > 0 }

    // Memory still available on the device. Android kills on device-wide pressure, not a per-app limit.
    private fun availableBytes(): Long? =
        runCatching {
            val info = ActivityManager.MemoryInfo()
            getActivityManager(context)?.getMemoryInfo(info) ?: return null
            info.availMem
        }.getOrNull()?.takeIf { it > 0 }

    companion object {
        const val FOOTPRINT_KEY = "\$memory_footprint_bytes"
        const val AVAILABLE_KEY = "\$memory_available_bytes"
        const val PRESSURE_KEY = "\$memory_pressure"
        const val PRESSURE_EVENTS_KEY = "\$memory_pressure_events"
        const val PRESSURE_AT_KEY = "\$memory_pressure_at"
    }
}
