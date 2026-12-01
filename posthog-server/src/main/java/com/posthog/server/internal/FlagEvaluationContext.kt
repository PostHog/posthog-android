package com.posthog.server.internal

/**
 * The top-level inputs of one local flag evaluation. A flag dependency is evaluated from them like
 * a standalone flag, with its own aggregation, bucketing identifier and properties.
 */
internal class FlagEvaluationContext(
    val distinctId: String,
    val groups: Map<String, String>?,
    val personProperties: Map<String, Any?>,
    val groupProperties: Map<String, Map<String, Any?>>?,
    val knownAbsent: KnownAbsentPropertyKeys?,
    val groupTypeMapping: Map<String, String>?,
    /** Non-blank device ID for device-bucketed flags, or null when the call supplied none. */
    val deviceId: String? = null,
) {
    /** How many flag dependencies are being evaluated above the current flag. */
    var dependencyDepth: Int = 0

    /** The flags being evaluated on the current path, the top-level flag included, so a cycle can't re-enter one. */
    val inProgressFlags: MutableSet<String> = mutableSetOf()

    /** How many flag dependencies this evaluation has computed, bounded since path-dependent results aren't cached. */
    var dependencyEvaluations: Int = 0

    /** How many times a cycle cut off a dependency. A result computed while this grew isn't cached. */
    var cycleHits: Int = 0

    /** How many times the depth limit or the evaluation budget cut off a dependency. */
    var depthLimitHits: Int = 0

    /**
     * Results of flags computed while the depth limit or the budget cut off a dependency below them. Such
     * a result, a value or a failure, holds only on paths like the one that reached it, so it's kept out
     * of the evaluation cache.
     */
    val depthLimitedResults: MutableMap<String, DepthLimitedResult> = mutableMapOf()
}

/**
 * A flag result computed while the depth limit or the budget cut off a dependency below it: [value], or
 * [failure] when the flag was inconclusive. It's reused only from [entryDepth] or deeper, while the
 * evaluation cache still has [cacheSize] entries: a shallower path or a newly cached flag can change it.
 */
internal class DepthLimitedResult(
    val entryDepth: Int,
    val cacheSize: Int,
    val value: Any?,
    val failure: InconclusiveMatchException?,
)
