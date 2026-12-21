package com.posthog.android.internal

import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS_PAYLOAD
import com.posthog.internal.PostHogPreferences.Companion.FLAGS

/**
 * Keeps the feature flag details and payloads in their own store, so the main store, which `setup()`
 * reads on the caller's thread, stays small. Payloads are customer-defined and unbounded, and Android
 * parses a whole SharedPreferences file on its first read.
 *
 * Values that earlier SDK versions wrote to the main store move to the flag cache on first read, and win
 * over the flag cache, which may be older after a downgrade and upgrade.
 */
internal class PostHogSplitPreferences(
    private val main: PostHogPreferences,
    private val flagCache: PostHogPreferences,
) : PostHogPreferences {
    // Serializes the move of a legacy value against writes, so a stale value can't overwrite a fresh one.
    private val lock = Any()

    // The flag cache buffers writes made while the device is locked (Direct Boot) until it is next
    // accessed. Replay them once storage is available, or a reset could leave the previous user's flags
    // on disk when the process exits before the next flag read.
    @Volatile
    private var flagCacheHasPendingOps = false

    private fun noteFlagCacheOp() {
        if (!flagCache.isAvailable()) {
            flagCacheHasPendingOps = true
        }
    }

    private fun replayFlagCacheIfPending() {
        if (flagCacheHasPendingOps && main.isAvailable() && flagCache.isAvailable()) {
            flagCacheHasPendingOps = false
        }
    }

    override fun getValue(
        key: String,
        defaultValue: Any?,
    ): Any? {
        if (key !in FLAG_CACHE_KEYS) {
            replayFlagCacheIfPending()
            return main.getValue(key, defaultValue)
        }
        synchronized(lock) {
            // Only an earlier SDK version (also after a downgrade) or a failed flag cache write leaves a
            // value in the main store, so it is the newer one.
            val legacy = main.getValue(key) ?: return flagCache.getValue(key) ?: defaultValue
            flagCache.setValue(key, legacy)
            main.remove(key)
            return legacy
        }
    }

    override fun setValue(
        key: String,
        value: Any,
    ) {
        if (key !in FLAG_CACHE_KEYS) {
            replayFlagCacheIfPending()
            main.setValue(key, value)
            return
        }
        synchronized(lock) {
            flagCache.setValue(key, value)
            main.remove(key)
            noteFlagCacheOp()
        }
    }

    override fun clear(except: List<String>) {
        synchronized(lock) {
            main.clear(except)
            flagCache.clear(except)
            noteFlagCacheOp()
        }
    }

    override fun remove(key: String) {
        if (key !in FLAG_CACHE_KEYS) {
            replayFlagCacheIfPending()
            main.remove(key)
            return
        }
        synchronized(lock) {
            flagCache.remove(key)
            main.remove(key)
            noteFlagCacheOp()
        }
    }

    // The flag cache only holds internal keys, which getAll() leaves out.
    override fun getAll(): Map<String, Any> {
        replayFlagCacheIfPending()
        return main.getAll()
    }

    // Both stores live in the same credential encrypted storage.
    override fun isAvailable(): Boolean {
        replayFlagCacheIfPending()
        return main.isAvailable()
    }

    private companion object {
        private val FLAG_CACHE_KEYS = setOf(FLAGS, FEATURE_FLAGS_PAYLOAD)
    }
}
