package com.posthog.internal

import com.posthog.FeatureFlagResult
import com.posthog.PostHogInternal

@PostHogInternal
public interface PostHogFeatureFlagsInterface {
    public fun getFeatureFlagResult(
        key: String,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): FeatureFlagResult?

    public fun getFeatureFlags(
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Map<String, Any>?

    public fun clear()

    public fun shutDown() {
        // no-op by default
    }

    public fun getRequestId(
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): String?

    public fun getEvaluatedAt(
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Long?

    public fun getFeatureFlagError(
        key: String,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): String? {
        return null
    }

    /**
     * Returns the rich [FeatureFlag] (with id/version/payload metadata and reason) cached for the
     * given identity tuple, or null when no cached value is available. Default implementation
     * returns null so older implementations stay binary-compatible.
     */
    public fun getFeatureFlagDetails(
        key: String,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): FeatureFlag? {
        return null
    }

    /**
     * Whether the server enabled minimal `$feature_flag_called` events for this team, from the
     * top-level `minimalFlagCalledEvents` field of the v2 `/flags` response. Default false so
     * implementations without the signal keep sending the full event shape (fail-safe).
     */
    public fun isMinimalFlagCalledEventsEnabled(): Boolean {
        return false
    }

    /**
     * Whether the `$feature_flag_called` event for the cached [key] of this identity should be
     * minimal, from the gate of the evaluation that produced the cached value. Defaults to
     * [isMinimalFlagCalledEventsEnabled].
     */
    public fun isMinimalFlagCalledEventsEnabled(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Boolean {
        return isMinimalFlagCalledEventsEnabled()
    }
}
