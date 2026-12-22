package com.posthog.server.internal

import com.posthog.internal.FeatureFlag

/**
 * LRU cache with TTL support for feature flag responses
 */
internal class PostHogFeatureFlagCache(
    private val maxSize: Int,
    private val maxAgeMs: Int,
) {
    private val cache =
        object : LinkedHashMap<FeatureFlagCacheKey, FeatureFlagCacheEntry>(
            16,
            0.75f,
            true,
        ) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FeatureFlagCacheKey, FeatureFlagCacheEntry>?): Boolean {
                return size > maxSize
            }
        }

    /**
     * Get feature flags from cache if present and not expired
     */
    @Synchronized
    fun get(key: FeatureFlagCacheKey): Map<String, FeatureFlag>? = getValidEntry(key)?.flags

    /**
     * Get full cache entry (including requestId and evaluatedAt) if present and not expired
     */
    @Synchronized
    fun getEntry(key: FeatureFlagCacheKey): FeatureFlagCacheEntry? = getValidEntry(key)

    private fun getValidEntry(key: FeatureFlagCacheKey): FeatureFlagCacheEntry? {
        val entry = cache[key] ?: return null

        if (entry.isExpired()) {
            cache.remove(key)
            return null
        }

        return entry
    }

    /**
     * Put feature flags into cache with current timestamp
     */
    @Synchronized
    fun put(
        key: FeatureFlagCacheKey,
        flags: Map<String, FeatureFlag>?,
        requestId: String? = null,
        evaluatedAt: Long? = null,
        error: String? = null,
        minimalFlagCalledEvents: Boolean = false,
    ): FeatureFlagCacheEntry {
        val currentTime = System.currentTimeMillis()
        val entry =
            FeatureFlagCacheEntry(
                flags = flags,
                timestamp = currentTime,
                expiresAt = currentTime + maxAgeMs,
                requestId = requestId,
                evaluatedAt = evaluatedAt,
                error = error,
                minimalFlagCalledEvents = minimalFlagCalledEvents,
            )

        cache[key] = entry
        return entry
    }

    /**
     * Clear all cached entries
     */
    @Synchronized
    fun clear() {
        cache.clear()
    }

    /**
     * Get current cache size
     */
    @Synchronized
    fun size(): Int = cache.size
}
