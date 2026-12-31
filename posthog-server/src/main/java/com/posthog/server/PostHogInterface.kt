package com.posthog.server

import com.posthog.FeatureFlagResult
import java.util.Date

/**
 * Public server-side SDK client API.
 */
public sealed interface PostHogInterface {
    /**
     * Setup the SDK
     * @param config the SDK configuration
     */
    public fun <T : PostHogConfig> setup(config: T)

    /**
     * Sends the queued events and closes the SDK.
     *
     * If the JVM exits before [close] returns, the SDK still tries to send the queued events, for
     * up to 5 seconds. This includes System.exit, SIGTERM and SIGINT, but not SIGKILL.
     *
     * If the calling thread is already interrupted, [close] still sends the queued events and the
     * thread keeps its interrupt flag. An interrupt while [close] waits stops the wait, logs a
     * warning and keeps the flag set. The SDK then tries to send the remaining events when the JVM
     * exits.
     */
    public fun close()

    /**
     * Identifies the user
     * Docs https://posthog.com/docs/product-analytics/identify
     * @param distinctId the distinctId
     * @param userProperties the user properties, set as a "$set" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property, Docs https://posthog.com/docs/product-analytics/user-properties
     */
    public fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
    ) {
        identify(
            distinctId,
            userProperties,
            userPropertiesSetOnce,
            null,
        )
    }

    /**
     * Identifies the user
     * Docs https://posthog.com/docs/product-analytics/identify
     * @param distinctId the distinctId
     * @param userProperties the user properties, set as a "$set" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param timestamp the `$identify` event timestamp override. UTC is preferred; the equivalent instant is serialized in UTC. If null, the current time is used. Docs https://posthog.com/docs/data/timestamps
     */
    public fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        timestamp: Date?,
    )

    /**
     * Identifies the user
     * Docs https://posthog.com/docs/product-analytics/identify
     * @param distinctId the distinctId
     */
    public fun identify(distinctId: String) {
        identify(
            distinctId,
            null,
            null,
        )
    }

    /**
     * Identifies the user
     * Docs https://posthog.com/docs/product-analytics/identify
     * @param distinctId the distinctId
     * @param userProperties the user properties, set as a "$set" property, Docs https://posthog.com/docs/product-analytics/user-properties
     */
    public fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
    ) {
        identify(
            distinctId,
            userProperties,
            null,
        )
    }

    /**
     * Flushes all the events in the Queue right away
     */
    public fun flush()

    /**
     * Enables or disables the debug mode
     * @param enable true to enable SDK debug logging, false to disable it.
     */
    public fun debug(enable: Boolean)

    /**
     * Captures events
     * @param distinctId the distinctId of the user performing the event. When null or blank, the
     *   current [PostHogRequestContext] distinct ID is used; if none exists, a personless UUID is generated.
     * @param event the event name
     * @param properties the custom properties
     * @param userProperties the user properties, set as a "$set" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param groups the groups, set as a "$groups" property, Docs https://posthog.com/docs/product-analytics/group-analytics
     * @param timestamp the event timestamp override. UTC is preferred; the equivalent instant is serialized in UTC
     * @param appendFeatureFlags when true, enriches the event with feature flag properties
     * @param flags optional pre-resolved snapshot from [evaluateFlags]; when supplied, attaches
     *   `$feature/<key>` and `$active_feature_flags` from the snapshot without making another
     *   `/flags` request. Takes precedence over [appendFeatureFlags] when both are set.
     */
    @JvmSynthetic
    public fun capture(
        distinctId: String?,
        event: String,
        properties: Map<String, Any>? = null,
        userProperties: Map<String, Any>? = null,
        userPropertiesSetOnce: Map<String, Any>? = null,
        groups: Map<String, String>? = null,
        timestamp: Date? = null,
        appendFeatureFlags: Boolean = false,
        flags: PostHogFeatureFlagEvaluations? = null,
    )

    /**
     * Captures an event using the current [PostHogRequestContext] distinct ID, or as a personless
     * event when no request context identity is active.
     *
     * @param event the event name
     * @param properties the custom properties
     * @param userProperties the user properties, set as a "$set" property
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property
     * @param groups the groups, set as a "$groups" property
     * @param timestamp the event timestamp override. UTC is preferred; the equivalent instant is serialized in UTC
     * @param appendFeatureFlags when true, enriches the event with feature flag properties
     * @param flags optional pre-resolved snapshot from [evaluateFlags]
     */
    @JvmSynthetic
    public fun capture(
        event: String,
        properties: Map<String, Any>? = null,
        userProperties: Map<String, Any>? = null,
        userPropertiesSetOnce: Map<String, Any>? = null,
        groups: Map<String, String>? = null,
        timestamp: Date? = null,
        appendFeatureFlags: Boolean = false,
        flags: PostHogFeatureFlagEvaluations? = null,
    ) {
        capture(
            distinctId = null,
            event = event,
            properties = properties,
            userProperties = userProperties,
            userPropertiesSetOnce = userPropertiesSetOnce,
            groups = groups,
            timestamp = timestamp,
            appendFeatureFlags = appendFeatureFlags,
            flags = flags,
        )
    }

    /**
     * Captures events
     * @param distinctId the distinctId. When null or blank, the current [PostHogRequestContext]
     *   distinct ID is used; if none exists, a personless UUID is generated.
     * @param event the event name
     * @param options capture options containing properties, user properties, groups, timestamp,
     *   and feature flag snapshot settings
     */
    public fun capture(
        distinctId: String?,
        event: String,
        options: PostHogCaptureOptions,
    ) {
        capture(
            distinctId = distinctId,
            event = event,
            properties = options.properties,
            userProperties = options.userProperties,
            userPropertiesSetOnce = options.userPropertiesSetOnce,
            groups = options.groups,
            timestamp = options.timestamp,
            appendFeatureFlags = options.appendFeatureFlags,
            flags = options.flags,
        )
    }

    /**
     * Captures an event using the current [PostHogRequestContext] distinct ID, or as a personless
     * event when no request context identity is active.
     *
     * @param event the event name
     * @param options capture options containing properties, groups, timestamp, and feature flag snapshot settings
     */
    public fun capture(
        event: String,
        options: PostHogCaptureOptions,
    ) {
        capture(
            distinctId = null,
            event = event,
            options = options,
        )
    }

    /**
     * Captures events
     * @param event the event name
     * @param distinctId the distinctId. When null or blank, the current [PostHogRequestContext]
     *   distinct ID is used; if none exists, a personless UUID is generated.
     */
    public fun capture(
        distinctId: String?,
        event: String,
    ) {
        capture(
            distinctId = distinctId,
            event = event,
            properties = null,
            userProperties = null,
            userPropertiesSetOnce = null,
            groups = null,
            timestamp = null,
            appendFeatureFlags = false,
            flags = null,
        )
    }

    /**
     * Captures an event using the current [PostHogRequestContext] distinct ID, or as a personless
     * event when no request context identity is active.
     *
     * @param event the event name
     */
    public fun capture(event: String) {
        capture(
            distinctId = null,
            event = event,
        )
    }

    /**
     * Returns if a feature flag is enabled, the feature flag must be a Boolean
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param defaultValue the default value if not found, false if not given
     * @param groups groups for group-based flags
     * @param personProperties person properties for flag evaluation
     * @param groupProperties group properties for flag evaluation
     * @return Whether the feature flag is enabled.
     */
    @Deprecated(
        message =
            "Prefer evaluateFlags(distinctId).isEnabled(key) — fewer /flags requests when " +
                "the same identity is consulted multiple times. Will be removed in the next major.",
    )
    public fun isFeatureEnabled(
        distinctId: String,
        key: String,
        defaultValue: Boolean = false,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Boolean

    /**
     * Returns if a feature flag is enabled, the feature flag must be a Boolean
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @return Whether the feature flag is enabled.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).isEnabled(key). Will be removed in the next major.",
    )
    public fun isFeatureEnabled(
        distinctId: String,
        key: String,
    ): Boolean {
        @Suppress("DEPRECATION")
        return isFeatureEnabled(
            distinctId,
            key,
            defaultValue = false,
            groups = null,
            personProperties = null,
            groupProperties = null,
        )
    }

    /**
     * Returns if a feature flag is enabled, the feature flag must be a Boolean
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param defaultValue the default value if not found
     * @return Whether the feature flag is enabled.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).isEnabled(key). Will be removed in the next major.",
    )
    public fun isFeatureEnabled(
        distinctId: String,
        key: String,
        defaultValue: Boolean,
    ): Boolean {
        @Suppress("DEPRECATION")
        return isFeatureEnabled(
            distinctId,
            key,
            defaultValue = defaultValue,
            groups = null,
            personProperties = null,
            groupProperties = null,
        )
    }

    /**
     * Returns if a feature flag is enabled, the feature flag must be a Boolean
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param options the lookup options; see [PostHogFeatureFlagOptions] for every field, including known-absent property keys and the device ID
     * @return Whether the feature flag is enabled.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).isEnabled(key). Will be removed in the next major.",
    )
    public fun isFeatureEnabled(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
    ): Boolean {
        @Suppress("DEPRECATION")
        return isFeatureEnabled(
            distinctId,
            key,
            defaultValue = options.defaultValue as? Boolean ?: false,
            groups = options.groups,
            personProperties = options.personProperties,
            groupProperties = options.groupProperties,
        )
    }

    /**
     * Returns the feature flags variant if multi-variant, otherwise whether it is enabled or not
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param defaultValue the default value if not found
     * @param groups groups for group-based flags
     * @param personProperties person properties for flag evaluation
     * @param groupProperties group properties for flag evaluation
     * @return The feature flag value, or [defaultValue] if not found.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlag(key). Will be removed in the next major.",
    )
    public fun getFeatureFlag(
        distinctId: String,
        key: String,
        defaultValue: Any? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Any?

    /**
     * Returns the feature flags variant if multi-variant, otherwise whether it is enabled or not
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @return the feature flag value or null if not found
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlag(key). Will be removed in the next major.",
    )
    public fun getFeatureFlag(
        distinctId: String,
        key: String,
    ): Any? {
        @Suppress("DEPRECATION")
        return getFeatureFlag(
            distinctId,
            key,
            defaultValue = null,
            groups = null,
            personProperties = null,
            groupProperties = null,
        )
    }

    /**
     * Returns the feature flags variant if multi-variant, otherwise whether it is enabled or not
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param options the lookup options; see [PostHogFeatureFlagOptions] for every field, including known-absent property keys and the device ID
     * @return The feature flag value, or the options default value if not found.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlag(key). Will be removed in the next major.",
    )
    public fun getFeatureFlag(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
    ): Any? {
        @Suppress("DEPRECATION")
        return getFeatureFlag(
            distinctId,
            key,
            defaultValue = options.defaultValue,
            groups = options.groups,
            personProperties = options.personProperties,
            groupProperties = options.groupProperties,
        )
    }

    /**
     * Returns the feature flags variant if multi-variant, otherwise whether it is enabled or not
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param defaultValue the default value if not found
     * @return The feature flag value, or [defaultValue] if not found.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlag(key). Will be removed in the next major.",
    )
    public fun getFeatureFlag(
        distinctId: String,
        key: String,
        defaultValue: Any?,
    ): Any? {
        @Suppress("DEPRECATION")
        return getFeatureFlag(
            distinctId,
            key,
            defaultValue = defaultValue,
            groups = null,
            personProperties = null,
            groupProperties = null,
        )
    }

    /**
     * Returns the feature flag payload
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     *
     * A remote config flag with an encrypted payload is not available here. Use [getRemoteConfigPayload].
     * @param distinctId the distinctId
     * @param key the Key
     * @param defaultValue the default value if not found
     * @param groups groups for group-based flags
     * @param personProperties person properties for flag evaluation
     * @param groupProperties group properties for flag evaluation
     * @return The feature flag payload, or [defaultValue] if not found.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlagPayload(key). Will be removed in the next major.",
    )
    public fun getFeatureFlagPayload(
        distinctId: String,
        key: String,
        defaultValue: Any? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Any?

    /**
     * Returns the feature flag payload
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @return the feature flag payload or null if not found
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlagPayload(key). Will be removed in the next major.",
    )
    public fun getFeatureFlagPayload(
        distinctId: String,
        key: String,
    ): Any? {
        @Suppress("DEPRECATION")
        return getFeatureFlagPayload(
            distinctId,
            key,
            defaultValue = null,
            groups = null,
            personProperties = null,
            groupProperties = null,
        )
    }

    /**
     * Returns the feature flag payload
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param options the lookup options; see [PostHogFeatureFlagOptions] for every field, including known-absent property keys and the device ID
     * @return The feature flag payload, or the options default value if not found.
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlagPayload(key). Will be removed in the next major.",
    )
    public fun getFeatureFlagPayload(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
    ): Any? {
        @Suppress("DEPRECATION")
        return getFeatureFlagPayload(
            distinctId,
            key,
            defaultValue = options.defaultValue,
            groups = options.groups,
            personProperties = options.personProperties,
            groupProperties = options.groupProperties,
        )
    }

    /**
     * Returns the feature flag payload
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param defaultValue the default value if not found
     */
    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlagPayload(key). Will be removed in the next major.",
    )
    public fun getFeatureFlagPayload(
        distinctId: String,
        key: String,
        defaultValue: Any?,
    ): Any? {
        @Suppress("DEPRECATION")
        return getFeatureFlagPayload(
            distinctId,
            key,
            defaultValue = defaultValue,
            groups = null,
            personProperties = null,
            groupProperties = null,
        )
    }

    /**
     * Returns the feature flag result containing both value and payload.
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param groups groups for group-based flags
     * @param personProperties person properties for flag evaluation
     * @param groupProperties group properties for flag evaluation
     * @param sendFeatureFlagEvent whether to send the $feature_flag_called event, or null to use config default
     * @return FeatureFlagResult if the flag exists, null otherwise
     */
    @Deprecated(
        message =
            "Prefer evaluateFlags(distinctId) and read flag values + payload from the snapshot. " +
                "Will be removed in the next major.",
    )
    public fun getFeatureFlagResult(
        distinctId: String,
        key: String,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
        sendFeatureFlagEvent: Boolean? = null,
    ): FeatureFlagResult?

    /**
     * Returns the feature flag result containing both value and payload.
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @return FeatureFlagResult if the flag exists, null otherwise
     */
    @Deprecated(
        message =
            "Prefer evaluateFlags(distinctId) and read flag values + payload from the snapshot. " +
                "Will be removed in the next major.",
    )
    public fun getFeatureFlagResult(
        distinctId: String,
        key: String,
    ): FeatureFlagResult? {
        @Suppress("DEPRECATION")
        return getFeatureFlagResult(
            distinctId,
            key,
            groups = null,
            personProperties = null,
            groupProperties = null,
            sendFeatureFlagEvent = null,
        )
    }

    /**
     * Returns the feature flag result containing both value and payload.
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param distinctId the distinctId
     * @param key the Key
     * @param options the lookup options; see [PostHogFeatureFlagResultOptions] for every field, including known-absent property keys and the device ID
     * @return FeatureFlagResult if the flag exists, null otherwise
     */
    @Deprecated(
        message =
            "Prefer evaluateFlags(distinctId) and read flag values + payload from the snapshot. " +
                "Will be removed in the next major.",
    )
    public fun getFeatureFlagResult(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagResultOptions,
    ): FeatureFlagResult? {
        @Suppress("DEPRECATION")
        return getFeatureFlagResult(
            distinctId,
            key,
            groups = options.groups,
            personProperties = options.personProperties,
            groupProperties = options.groupProperties,
            sendFeatureFlagEvent = options.sendFeatureFlagEvent,
        )
    }

    /**
     * Creates a group
     * Docs https://posthog.com/docs/product-analytics/group-analytics
     * @param distinctId the distinctId
     * @param type the Group type
     * @param key the Group key
     * @param groupProperties the Group properties, set as a "$group_set" property, Docs https://posthog.com/docs/product-analytics/group-analytics
     */
    public fun group(
        distinctId: String,
        type: String,
        key: String,
        groupProperties: Map<String, Any>? = null,
    )

    /**
     * Creates a group
     * Docs https://posthog.com/docs/product-analytics/group-analytics
     * @param distinctId the distinctId
     * @param type the Group type
     * @param key the Group key
     */
    public fun group(
        distinctId: String,
        type: String,
        key: String,
    ) {
        group(distinctId, type, key, null)
    }

    /**
     * Creates an alias for the user
     * Docs https://posthog.com/docs/product-analytics/identify#alias-assigning-multiple-distinct-ids-to-the-same-user
     * The call is dropped with a logged warning when either identity is blank.
     * @param distinctId the distinctId
     * @param alias the alias
     */
    public fun alias(
        distinctId: String,
        alias: String,
    )

    /**
     * Evaluate every feature flag for [distinctId] and return a snapshot. With local evaluation
     * configured, flags resolvable from the definitions in memory are answered locally and keep
     * those values; a single `/flags` request fills in only the keys that stayed unresolved.
     * Repeat lookups against the snapshot do not make additional network requests, and
     * `is_enabled` / `getFlag` accesses still emit deduped `$feature_flag_called` events.
     *
     * @param distinctId the distinctId. When null or blank, the current [PostHogRequestContext]
     *   distinct ID is used; if none exists, an empty snapshot is returned.
     * @param groups groups for group-based flags
     * @param personProperties person properties for flag evaluation
     * @param groupProperties group properties for flag evaluation
     * @param flagKeys when null, evaluates all flags. An empty list returns an empty snapshot
     *   without consulting caches, local definitions, or `/flags`. Otherwise, restricts both local
     *   evaluation and the underlying request to the given keys, so a flag you did not ask for
     *   cannot force a request. Requested keys with no local definition are logged and included in
     *   the `/flags` fallback, so a flag created since
     *   the last definitions poll still resolves. After a clean response also omits a key, later
     *   calls suppress that key's fallback until the next successful definitions refresh. A deleted
     *   flag or typo therefore costs at most one clean probe per refresh interval. This is distinct
     *   from [PostHogFeatureFlagEvaluations.only] which filters in memory after the call
     * @param onlyEvaluateLocally when true, the snapshot holds exactly what local evaluation
     *   resolved: no `/flags` request is made, no cached remote values are served, and flags that
     *   could not be resolved locally are absent
     * @param disableGeoip when true, send `geoip_disable=true` to the server
     * @return A feature flag evaluation snapshot for the resolved distinct ID.
     *
     * To pass known-absent property keys or a device ID, use the overload that takes [PostHogEvaluateFlagsOptions].
     */
    @JvmSynthetic
    public fun evaluateFlags(
        distinctId: String?,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
        flagKeys: List<String>? = null,
        onlyEvaluateLocally: Boolean = false,
        disableGeoip: Boolean = false,
    ): PostHogFeatureFlagEvaluations

    /**
     * Evaluate every feature flag for [distinctId] using the supplied options object.
     * Java-friendly overload that mirrors the canonical [evaluateFlags] entry point.
     *
     * @param distinctId the distinctId. When null or blank, the current [PostHogRequestContext]
     *   distinct ID is used; if none exists, an empty snapshot is returned.
     * @param options Evaluation options; see [PostHogEvaluateFlagsOptions] for every field, including known-absent property keys and the device ID.
     * @return A feature flag evaluation snapshot for the resolved distinct ID.
     */
    public fun evaluateFlags(
        distinctId: String?,
        options: PostHogEvaluateFlagsOptions,
    ): PostHogFeatureFlagEvaluations {
        return evaluateFlags(
            distinctId = distinctId,
            groups = options.groups,
            personProperties = options.personProperties,
            groupProperties = options.groupProperties,
            flagKeys = options.flagKeys,
            onlyEvaluateLocally = options.onlyEvaluateLocally,
            disableGeoip = options.disableGeoip,
        )
    }

    /**
     * Evaluate every feature flag using the current [PostHogRequestContext] distinct ID and the
     * supplied options object. Returns an empty snapshot when no request context identity is active.
     *
     * @param options Evaluation options; see [PostHogEvaluateFlagsOptions] for every field, including known-absent property keys and the device ID.
     * @return A feature flag evaluation snapshot, or an empty snapshot when no identity is active.
     */
    public fun evaluateFlags(options: PostHogEvaluateFlagsOptions): PostHogFeatureFlagEvaluations {
        return evaluateFlags(
            distinctId = null,
            options = options,
        )
    }

    /**
     * Evaluate every feature flag for [distinctId] using default options.
     *
     * @param distinctId the distinctId. When null or blank, the current [PostHogRequestContext]
     *   distinct ID is used; if none exists, an empty snapshot is returned.
     * @return A feature flag evaluation snapshot for the resolved distinct ID.
     */
    public fun evaluateFlags(distinctId: String?): PostHogFeatureFlagEvaluations {
        return evaluateFlags(
            distinctId = distinctId,
            groups = null,
            personProperties = null,
            groupProperties = null,
            flagKeys = null,
            onlyEvaluateLocally = false,
            disableGeoip = false,
        )
    }

    /**
     * Evaluate every feature flag using the current [PostHogRequestContext] distinct ID. Returns an
     * empty snapshot when no request context identity is active.
     *
     * @return A feature flag evaluation snapshot, or an empty snapshot when no identity is active.
     */
    public fun evaluateFlags(): PostHogFeatureFlagEvaluations {
        return evaluateFlags(distinctId = null)
    }

    /**
     * Returns the payload of a remote config feature flag by key, parsed from JSON, with no
     * distinct ID. Use it for a remote config flag, and always when the payload is encrypted:
     * flag evaluation does not return such a flag, so `evaluateFlags(distinctId).getFlagPayload(key)`
     * and `getFeatureFlagPayload` cannot read it. Needs [PostHogConfig.personalApiKey]. A personal
     * API key returns an encrypted payload decrypted. A project secret API key returns it redacted.
     * Docs https://posthog.com/docs/feature-flags/remote-config
     *
     * Nothing is evaluated, no `$feature_flag_called` event is sent, and the result is not cached.
     * The call blocks the calling thread for the HTTP request.
     *
     * The server stores the payload as a JSON-encoded string. This method parses it, and parses
     * again when the result is still a string. If the second parse fails, the string is returned.
     * The result is a Map, List, String, Number, Boolean, or null.
     *
     * @param key the feature flag key
     * @return the parsed payload, or null when the client is disabled, no personal API key is set,
     * the flag key is invalid, the request fails, the response body is not valid JSON, or the
     * flag has no payload. An empty response means the flag has no payload, and is not a failure.
     * A failure is logged as a warning.
     */
    public fun getRemoteConfigPayload(key: String): Any?

    /**
     * Reloads feature flag definitions from the server for use with local evaluation.
     * Note that feature flag definitions are automatically fetched on initialization and
     * periodically refreshed, so this method only needs to be called if you want to force
     * an immediate refresh. When pollIntervalSeconds is 0, definitions are not refreshed
     * periodically, and this method is the only way to refresh them.
     * Docs https://posthog.com/docs/feature-flags/local-evaluation
     */
    public fun reloadFeatureFlags()

    /**
     * Captures an exception
     * Docs https://posthog.com/docs/error-tracking
     * @param exception the exception to capture
     * @param distinctId the distinctId
     * @param properties the exception properties to add to the event
     */
    public fun captureException(
        exception: Throwable,
        distinctId: String? = null,
        properties: Map<String, Any>? = null,
    )

    /**
     * Captures an exception
     * Docs https://posthog.com/docs/error-tracking
     * @param exception the exception to capture
     * @param distinctId the distinctId
     */
    public fun captureException(
        exception: Throwable,
        distinctId: String?,
    ) {
        captureException(
            exception,
            distinctId,
            null,
        )
    }

    /**
     * Captures an exception
     * Docs https://posthog.com/docs/error-tracking
     * @param exception the exception to capture
     * @param properties the exception properties to add to the event
     */
    public fun captureException(
        exception: Throwable,
        properties: Map<String, Any>,
    ) {
        captureException(
            exception,
            null,
            properties,
        )
    }

    /**
     * Captures an exception
     * Docs https://posthog.com/docs/error-tracking
     * @param exception the exception to capture
     */
    public fun captureException(exception: Throwable) {
        captureException(
            exception,
            null,
            null,
        )
    }

    /**
     * Captures an exception
     * Docs https://posthog.com/docs/error-tracking
     * @param exception the exception to capture
     * @param distinctId the distinctId. When null or blank, the current [PostHogRequestContext]
     *   distinct ID is used; if none exists, a personless UUID is generated.
     * @param options capture options containing properties, groups, timestamp, and feature flag
     *   snapshot settings. Reserved exception properties such as `$exception_level` can be
     *   overridden via the options properties.
     *
     * `$exception` events do not perform person updates: they are ingested by a separate
     * error-tracking pipeline with no ordering guarantee against the person pipeline, so
     * `$set`/`$set_once` are dropped server-side. The SDK therefore does not send them for an
     * exception: `options.userProperties` is honoured only as person-property input for
     * `appendFeatureFlags` flag evaluation, and `options.userPropertiesSetOnce` is ignored here.
     * Set person properties with `capture` or `identify` instead.
     *
     * Java callers passing an explicit untyped `null` third argument must cast it
     * (`captureException(e, id, (Map<String, Object>) null)`) since it now matches both this
     * overload and the properties one.
     */
    public fun captureException(
        exception: Throwable,
        distinctId: String?,
        options: PostHogCaptureOptions,
    )

    /**
     * Captures an exception using the current [PostHogRequestContext] distinct ID, or as a
     * personless event when no request context identity is active.
     * Docs https://posthog.com/docs/error-tracking
     * @param exception the exception to capture
     * @param options capture options containing properties, groups, timestamp, and feature flag
     *   snapshot settings
     *
     * `$exception` events do not perform person updates: they are ingested by a separate
     * error-tracking pipeline with no ordering guarantee against the person pipeline, so
     * `$set`/`$set_once` are dropped server-side. The SDK therefore does not send them for an
     * exception: `options.userProperties` is honoured only as person-property input for
     * `appendFeatureFlags` flag evaluation.
     */
    public fun captureException(
        exception: Throwable,
        options: PostHogCaptureOptions,
    ) {
        captureException(
            exception,
            null,
            options,
        )
    }
}
