package com.posthog.server

import com.google.gson.Gson
import com.posthog.internal.FeatureFlag
import com.posthog.server.internal.EvaluationsHost
import com.posthog.server.internal.FeatureFlagError
import java.util.Collections

/**
 * A snapshot of feature flag evaluations for one [distinctId], produced by
 * [PostHogInterface.evaluateFlags]. The snapshot lets callers introspect every flag once without
 * issuing additional `/flags` requests, and tracks which flags were accessed so that follow-up
 * `capture(flags = …)` calls can attach only the relevant subset.
 *
 * Accessor side-effects:
 *   - [isEnabled] / [getFlag] fire `$feature_flag_called` (deduped by the same per-distinct-id LRU
 *     used by [PostHogInterface.getFeatureFlag]). Empty/blank distinctId short-circuits the event.
 *     Reads for unknown keys still fire a `$feature_flag_called` event with
 *     `$feature_flag_error: flag_missing` so dashboards see the lookup attempt. Reads for keys in
 *     [unresolvedFlags] report `local_evaluation_inconclusive` instead.
 *   - [getFlagPayload] does not fire any event.
 *
 * Filtered clones from [onlyAccessed] / [only] are independent of the parent — accessing flags on
 * the clone does not back-propagate into the parent's "accessed" set. Clones do not carry
 * [unresolvedFlags]; inspect them on the original snapshot.
 *
 * @property distinctId The distinct ID the snapshot was evaluated for, or null for an empty snapshot.
 * @property requestId Request ID returned by the `/flags` API, when available.
 * @property evaluatedAt Server evaluation timestamp, when available.
 * @property definitionsLoadedAt Local evaluation definitions timestamp, when available.
 */
public class PostHogFeatureFlagEvaluations internal constructor(
    public val distinctId: String?,
    flagMap: Map<String, FeatureFlag>,
    locallyEvaluated: Map<String, Boolean>,
    public val requestId: String?,
    public val evaluatedAt: Long?,
    public val definitionsLoadedAt: Long?,
    private val responseError: String?,
    private val host: EvaluationsHost,
    initialAccessed: Set<String> = emptySet(),
    groups: Map<String, String>? = null,
    unresolvedFlags: Map<String, PostHogUnresolvedFlagReason> = emptyMap(),
    private val localMinimalFlagCalledEvents: Boolean = false,
    private val remoteMinimalFlagCalledEvents: Boolean = false,
) {
    private val flagMap: Map<String, FeatureFlag> = Collections.unmodifiableMap(LinkedHashMap(flagMap))
    private val locallyEvaluated: Map<String, Boolean> = Collections.unmodifiableMap(HashMap(locallyEvaluated))
    private val groups: Map<String, String>? = groups?.let { Collections.unmodifiableMap(HashMap(it)) }

    /**
     * Flags in the requested scope that have a local definition but no value in this snapshot,
     * because local evaluation could not resolve them and no `/flags` fallback filled them. This
     * happens with local-only evaluation, or when the fallback fails or does not return the flag.
     * The flags stay absent from [keys] and read as missing. Reading this map does not fire any
     * event and does not record an access. When several causes apply to a flag, the reason is the
     * first one in the order of [PostHogUnresolvedFlagReason]. Always empty on snapshots returned by
     * [only] and [onlyAccessed].
     */
    public val unresolvedFlags: Map<String, PostHogUnresolvedFlagReason> =
        Collections.unmodifiableMap(LinkedHashMap(unresolvedFlags))

    private val accessLock = Any()
    private val accessed: MutableSet<String> = HashSet(initialAccessed)

    /**
     * Returns the snapshotted flag keys in iteration order of the underlying map.
     *
     * @return Feature flag keys included in this snapshot.
     */
    public val keys: List<String>
        get() = flagMap.keys.toList()

    /**
     * Internal access to the rich [FeatureFlag] map. Not exposed publicly because [FeatureFlag]
     * lives in `com.posthog.internal` and shouldn't leak through the public API. Same-package
     * code (the server `PostHog` class) reads this when building `$feature/<key>` properties for
     * `capture(flags = …)`.
     */
    internal val flags: Map<String, FeatureFlag>
        get() = flagMap

    /**
     * Returns whether the flag is enabled. Unknown flags return false. Records access; fires a
     * deduped `$feature_flag_called` event (with `$feature_flag_error: flag_missing` for unknown
     * keys), except when this snapshot has no resolvable distinctId.
     *
     * @param key Feature flag key.
     * @return true when the flag is enabled or has a non-empty variant; false otherwise.
     */
    public fun isEnabled(key: String): Boolean {
        val flag = flagMap[key]
        recordAccess(key, flag)
        if (flag == null) return false
        return flag.variant?.isNotEmpty() ?: flag.enabled
    }

    /**
     * Returns the flag value: the variant string, the boolean enabled flag, or null when the flag
     * is unknown. Records access; fires a deduped `$feature_flag_called` event (with
     * `$feature_flag_error: flag_missing` for unknown keys), except when this snapshot has no
     * resolvable distinctId.
     *
     * @param key Feature flag key.
     * @return The variant string, boolean enabled value, or null when unknown.
     */
    public fun getFlag(key: String): Any? {
        val flag = flagMap[key]
        recordAccess(key, flag)
        if (flag == null) return null
        return flag.variant ?: flag.enabled
    }

    /**
     * Returns the raw payload string for the flag, or null when the flag is unknown or has no
     * payload. The server returns payloads as JSON-encoded strings; use [getFlagPayloadAs] when
     * you want the deserialized value. Does not fire any event and does not record the access.
     *
     * A remote config flag with an encrypted payload is not available here. Use
     * [PostHogInterface.getRemoteConfigPayload].
     *
     * @param key Feature flag key.
     * @return The raw JSON payload string, or null when absent.
     */
    public fun getFlagPayload(key: String): String? {
        return flagMap[key]?.metadata?.payload
    }

    /**
     * Returns the flag payload deserialized from JSON to type [T], or null when the flag is
     * unknown, has no payload, or deserialization fails.
     *
     * @param key Feature flag key.
     * @return The deserialized payload, or null when absent or invalid.
     */
    public inline fun <reified T> getFlagPayloadAs(key: String): T? = getFlagPayloadAs(key, T::class.java)

    /**
     * Returns the flag payload deserialized from JSON to [clazz], or null when the flag is
     * unknown, has no payload, or deserialization fails. The server returns payloads as
     * JSON-encoded strings, so this parses the raw string with Gson.
     *
     * @param key Feature flag key.
     * @param clazz Class to deserialize the payload into.
     * @return The deserialized payload, or null when absent or invalid.
     */
    public fun <T> getFlagPayloadAs(
        key: String,
        clazz: Class<T>,
    ): T? {
        val raw = flagMap[key]?.metadata?.payload ?: return null
        // Always Gson-parse: a raw JSON string like `"\"hello\""` should deserialize to `hello`,
        // not pass through as the quoted form. Same intent for primitives, lists, maps, etc.
        return try {
            PAYLOAD_GSON.fromJson(raw, clazz)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Returns a filtered snapshot containing only the flags accessed on this instance via
     * [isEnabled] or [getFlag]. Returns an empty snapshot when no flag has been accessed yet.
     *
     * @return A new snapshot containing only accessed flags.
     */
    public fun onlyAccessed(): PostHogFeatureFlagEvaluations {
        val accessedKeys =
            synchronized(accessLock) { accessed.toSet() }
        return cloneWith(accessedKeys)
    }

    /**
     * Returns a filtered snapshot containing only the named flags. Unknown keys are dropped and
     * each one logs a warning so callers notice typos.
     *
     * @param keys Feature flag keys to keep.
     * @return A new snapshot containing only the requested known flags.
     */
    public fun only(keys: Collection<String>): PostHogFeatureFlagEvaluations = only(PostHogFeatureFlagFilter(keys = keys))

    /**
     * Java-friendly varargs alias of [only].
     *
     * @param keys Feature flag keys to keep.
     * @return A new snapshot containing only the requested known flags.
     */
    public fun only(vararg keys: String): PostHogFeatureFlagEvaluations = only(keys.toList())

    /**
     * Returns a filtered snapshot containing only the flags that satisfy every criterion set on
     * [filter]. Use it to pick the flags to forward to a client, for example:
     *
     * ```kotlin
     * val forBrowser = snapshot.only(PostHogFeatureFlagFilter(evaluationRuntimes = setOf("client", "all")))
     * ```
     *
     * A flag whose evaluation runtime is unknown does not satisfy a runtime criterion. Filtering
     * is in memory: it does not evaluate flags, fire any event, or record access.
     *
     * @param filter Criteria a flag must satisfy to be kept.
     * @return A new snapshot containing only the matching flags.
     */
    public fun only(filter: PostHogFeatureFlagFilter): PostHogFeatureFlagEvaluations {
        val resolved = LinkedHashSet<String>()
        val candidates = filter.keys ?: flagMap.keys
        for (key in candidates) {
            val flag = flagMap[key]
            if (flag == null) {
                host.logWarning(
                    "PostHogFeatureFlagEvaluations.only(...) called with unknown flag key '$key'; " +
                        "dropping it from the filtered snapshot.",
                )
                continue
            }
            val runtimes = filter.evaluationRuntimes
            // Checked before the lookup: a JDK immutable collection throws on `contains(null)`.
            val runtime = flag.metadata?.evaluationRuntime
            if (runtimes != null && (runtime == null || runtime !in runtimes)) continue
            resolved.add(key)
        }
        return cloneWith(resolved)
    }

    private fun cloneWith(keep: Collection<String>): PostHogFeatureFlagEvaluations {
        val filtered = LinkedHashMap<String, FeatureFlag>()
        for (key in keep) {
            flagMap[key]?.let { filtered[key] = it }
        }
        return PostHogFeatureFlagEvaluations(
            distinctId = distinctId,
            flagMap = filtered,
            locallyEvaluated = locallyEvaluated.filterKeys { filtered.containsKey(it) },
            requestId = requestId,
            evaluatedAt = evaluatedAt,
            definitionsLoadedAt = definitionsLoadedAt,
            responseError = responseError,
            host = host,
            initialAccessed = emptySet(),
            groups = groups,
            localMinimalFlagCalledEvents = localMinimalFlagCalledEvents,
            remoteMinimalFlagCalledEvents = remoteMinimalFlagCalledEvents,
        )
    }

    private fun recordAccess(
        key: String,
        flag: FeatureFlag?,
    ) {
        synchronized(accessLock) { accessed.add(key) }
        if (distinctId.isNullOrBlank()) return

        val value: Any = flag?.let { it.variant ?: it.enabled } ?: false
        val props = mutableMapOf<String, Any>()
        if (flag != null) {
            // Gson leaves absent metadata null.
            flag.metadata?.let {
                props["\$feature_flag_id"] = it.id
                props["\$feature_flag_version"] = it.version
            }
            flag.reason?.description?.let { props["\$feature_flag_reason"] = it }
            if (locallyEvaluated[key] == true) {
                props["locally_evaluated"] = true
            }
        }
        flag?.metadata?.hasExperiment?.let { props["\$feature_flag_has_experiment"] = it }
        requestId?.let { props["\$feature_flag_request_id"] = it }
        evaluatedAt?.let { props["\$feature_flag_evaluated_at"] = it }
        definitionsLoadedAt?.let { props["\$feature_flag_definitions_loaded_at"] = it }

        val error =
            buildList<String> {
                responseError?.let { add(it) }
                if (flag == null) {
                    add(
                        if (key in unresolvedFlags) {
                            FeatureFlagError.LOCAL_EVALUATION_INCONCLUSIVE
                        } else {
                            FeatureFlagError.FLAG_MISSING
                        },
                    )
                } else if (flag.isUnreadable()) {
                    add(FeatureFlagError.UNKNOWN_ERROR)
                }
            }
        if (error.isNotEmpty()) {
            props["\$feature_flag_error"] = error.joinToString(",")
        }

        // The gate of the source that evaluated the flag, captured at evaluation time.
        val minimalFlagCalledEvents =
            if (locallyEvaluated[key] == true) localMinimalFlagCalledEvents else remoteMinimalFlagCalledEvents
        host.captureFeatureFlagCalled(distinctId, key, value, props, groups, minimalFlagCalledEvents)
    }

    public companion object {
        private val PAYLOAD_GSON: Gson = Gson()

        /**
         * Builds an empty snapshot. Used internally for the empty-distinctId short-circuit; any
         * accessor invocation on an empty snapshot is a no-op.
         */
        @JvmSynthetic
        internal fun empty(host: EvaluationsHost): PostHogFeatureFlagEvaluations {
            return PostHogFeatureFlagEvaluations(
                distinctId = null,
                flagMap = emptyMap(),
                locallyEvaluated = emptyMap(),
                requestId = null,
                evaluatedAt = null,
                definitionsLoadedAt = null,
                responseError = null,
                host = host,
            )
        }
    }
}
