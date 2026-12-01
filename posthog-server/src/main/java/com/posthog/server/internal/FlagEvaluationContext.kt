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
     * The shallowest depth at which a flag ran out of depth or budget below it. Only a shallower path
     * evaluates it again, so the work stays linear.
     */
    val depthFailures: MutableMap<String, Int> = mutableMapOf()
}
