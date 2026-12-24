package com.posthog.android.internal.errortracking

import android.annotation.SuppressLint
import android.content.Context

/**
 * Persists the timestamp of the newest exit record of one reason already captured.
 *
 * Deliberately in the native-crash preferences file rather than the shared
 * [com.posthog.internal.PostHogPreferences] store: that store doubles as the
 * registered-properties store (any non-internal key rides along on events) and
 * is cleared by `reset()`, while this watermark is device-level dedup state
 * that must never appear on events and must survive identity changes.
 */
internal class NativeCrashWatermarkStore(context: Context, private val key: String = NATIVE_CRASH_KEY) {
    private val preferences = context.nativeCrashPreferences()

    fun get(): Long = preferences.getLong(key, 0L)

    fun getOrNull(): Long? = if (preferences.contains(key)) get() else null

    // A missing watermark is set to [initial], so records from before the first scan are never captured.
    @SuppressLint("ApplySharedPref")
    fun getOrInitialize(initial: Long): Long {
        synchronized(lock) {
            if (preferences.contains(key)) {
                return get()
            }
            preferences.edit().putLong(key, initial).commit()
            return initial
        }
    }

    // commit() rather than apply(): advancing the watermark acknowledges a crash
    // record as reported forever, so the write must be on disk before the record
    // is skipped on the next scan. apply() writes asynchronously and a process
    // death could lose the acknowledgement.
    // Never moves backwards: a scan that outlived uninstall can resume after a newer scan advanced past it.
    @SuppressLint("ApplySharedPref")
    fun advance(timestamp: Long) {
        synchronized(lock) {
            if (preferences.contains(key) && timestamp <= get()) {
                return
            }
            preferences.edit().putLong(key, timestamp).commit()
        }
    }

    companion object {
        // every instance shares one SharedPreferences file, so the lock is shared too
        private val lock = Any()

        const val NATIVE_CRASH_KEY = "lastCapturedTimestamp"
        const val LOW_MEMORY_KILL_KEY = "lastCapturedLowMemoryKillTimestamp"
    }
}
