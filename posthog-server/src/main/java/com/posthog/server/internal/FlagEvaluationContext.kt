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
     * Values of flags computed while the depth limit or the budget cut off a dependency below them, by flag key
     * and the depth that reached the flag. Such a value depends on that depth, so it's kept out of the evaluation
     * cache and reused only at the same depth.
     */
    val depthLimitedValues: MutableMap<Pair<String, Int>, DepthLimitedValue> = mutableMapOf()

    /**
     * Failures of flags that were inconclusive while the depth limit or the budget cut off a dependency below
     * them, by flag key, with the shallowest depth that failed. They're kept out of the evaluation cache.
     */
    val depthLimitedFailures: MutableMap<String, DepthLimitedFailure> = mutableMapOf()

    /**
     * Flags the depth limit or the budget cut off, or with a result in [depthLimitedValues] or
     * [depthLimitedFailures]. Caching one of
     * them, a value or a failure, bumps [resolutionVersion].
     */
    val depthLimitedKeys: MutableSet<String> = mutableSetOf()

    /**
     * Bumped when a flag in [depthLimitedKeys] is cached, so a depth-limited result computed before can
     * now resolve further. Caching any other flag doesn't change a depth-limited result.
     */
    var resolutionVersion: Int = 0
}

/**
 * A flag value computed at one depth while the depth limit or the budget cut off a dependency below it. It's
 * reused only at that depth and while [resolutionVersion], read before the flag was evaluated, is current:
 * deeper, it can become inconclusive, and shallower, it can change.
 */
internal class DepthLimitedValue(
    val resolutionVersion: Int,
    val value: Any?,
)

/**
 * A flag [failure] at [entryDepth] while the depth limit or the budget cut off a dependency below it. It's
 * reused from [entryDepth] or deeper, where more of the chain is cut off, while [resolutionVersion], read
 * before the flag was evaluated, is current.
 */
internal class DepthLimitedFailure(
    val entryDepth: Int,
    val resolutionVersion: Int,
    val failure: InconclusiveMatchException,
)
