package com.posthog.server

import com.posthog.FeatureFlagResult
import com.posthog.PostHogInternal
import com.posthog.PostHogStateless
import com.posthog.errortracking.PostHogErrorTrackingAutoCaptureIntegration
import com.posthog.internal.FeatureFlag
import com.posthog.internal.PostHogLogger
import com.posthog.internal.errortracking.PostHogThrowable
import com.posthog.server.internal.EvaluationsHost
import com.posthog.server.internal.KnownAbsentPropertyKeys
import com.posthog.server.internal.POSTHOG_META_PROPERTIES_FILE
import com.posthog.server.internal.PostHogFeatureFlags
import com.posthog.server.internal.PostHogMemoryQueue
import com.posthog.server.internal.PostHogUncaughtExceptionCapture
import com.posthog.server.internal.ReportedExceptions
import com.posthog.server.internal.addExitFlushHook
import com.posthog.server.internal.loadBuildMetaFromClasspath
import com.posthog.server.internal.removeExitFlushHook
import com.posthog.server.internal.withActiveTraceContext

@Suppress("DEPRECATION")
public class PostHog : PostHogStateless(), PostHogInterface {
    private val evaluationsHost: EvaluationsHost =
        object : EvaluationsHost {
            override fun captureFeatureFlagCalled(
                distinctId: String,
                key: String,
                value: Any?,
                properties: Map<String, Any>,
                groups: Map<String, String>?,
                minimalFlagCalledEvents: Boolean,
            ) {
                if (getConfig<com.posthog.PostHogConfig>()?.sendFeatureFlagEvent == false) return
                this@PostHog.captureFeatureFlagCalledEvent(distinctId, key, value, properties, groups, minimalFlagCalledEvents)
            }

            override fun logWarning(message: String) {
                getConfig<com.posthog.PostHogConfig>()?.logger?.log(message)
            }
        }

    /**
     * Uncaught-exception integration installed when [PostHogConfig.captureUncaughtExceptions] is
     * enabled, retained so it can be uninstalled on [close].
     */
    private var uncaughtExceptionIntegration: PostHogErrorTrackingAutoCaptureIntegration? = null

    private var exitFlushHook: Thread? = null

    /**
     * The release id the build wrote into posthog-meta.properties, sent as `$release_id` on
     * exception events. Null when the file holds none, or when [PostHogConfig.releaseIdentifier] is
     * set and the file is not read. Volatile because exception captures read it without setupLock.
     */
    @Volatile
    private var buildReleaseId: String? = null

    private val reported = ReportedExceptions()

    /**
     * The project token of the running client, or null before setup and after [close].
     *
     * Not part of the public API; visible only because of the multi-module architecture.
     */
    @PostHogInternal
    public val projectToken: String?
        get() = if (isEnabled()) getConfig<com.posthog.PostHogConfig>()?.projectToken else null

    /**
     * Whether the app passed [exception] to [captureException] itself, or an integration called
     * [markReported] with it, on any thread. An integration asks before it captures an exception that
     * reached it, so an app that captures and rethrows sends one event. The answer is given once: an
     * exception instance the app reuses is reported again the next time it is thrown.
     *
     * Not part of the public API; visible only because of the multi-module architecture.
     */
    @PostHogInternal
    public fun consumeReported(exception: Throwable): Boolean = reported.remove(exception)

    /**
     * For an integration that captured [exception] and passes it on, so that it can reach another one.
     *
     * Not part of the public API; visible only because of the multi-module architecture.
     */
    @PostHogInternal
    public fun markReported(exception: Throwable) {
        reported.add(exception)
    }

    private fun markReportedByApp(exception: Throwable) {
        // A PostHogThrowable comes from an SDK integration, and most of those keep the exception.
        if (exception !is PostHogThrowable) {
            markReported(exception)
        }
    }

    override fun <T : PostHogConfig> setup(config: T) {
        // Hold setupLock across the whole lifecycle so the enabled-transition check and the handler
        // install stay atomic with the base's own setup. The monitor is reentrant, so super.setup
        // re-acquires it harmlessly. Without this, two concurrent setup() calls could both observe
        // alreadySetUp as false and the rejected one would install a handler bound to a config the
        // base discarded; and a concurrent close() could read uncaughtExceptionIntegration before it
        // was assigned and leak the process-wide handler after the client closed.
        synchronized(setupLock) {
            // The base keeps its original state when it rejects a setup (already set up, or an invalid
            // config), so only wire anything on top when THIS call is the one that enabled the client —
            // otherwise a second setup() could install a handler bound to a config the base discarded.
            val alreadySetUp = isEnabled()
            val coreConfig = config.asCoreConfig()
            // Fall back to the ids the build wrote. An explicitly configured releaseIdentifier
            // always wins, and then the file is not read at all, so its release id cannot describe
            // another build than the configured map id. The ids are in place before super.setup
            // publishes the config, because a thread that captures an exception reads them without
            // setupLock. The debug logger only exists after super.setup, so the lookup's messages
            // wait until then.
            val buildMetaMessages = mutableListOf<String>()
            if (!alreadySetUp) {
                val buildMeta =
                    if (coreConfig.releaseIdentifier.isNullOrEmpty()) {
                        loadBuildMetaFromClasspath(MessageCollector(buildMetaMessages))
                    } else {
                        buildMetaMessages.add(
                            "releaseIdentifier is set, so $POSTHOG_META_PROPERTIES_FILE is not read and " +
                                "exceptions carry no \$release_id from it.",
                        )
                        null
                    }
                buildMeta?.mapId?.let { coreConfig.releaseIdentifier = it }
                buildReleaseId = buildMeta?.releaseId
            }
            super.setup(coreConfig)
            if (alreadySetUp || !isEnabled()) {
                return
            }
            buildMetaMessages.forEach { coreConfig.logger.log(it) }
            exitFlushHook = queue?.let { addExitFlushHook(it, coreConfig) }

            // Core setup never installs integrations for the stateless base, so wire the uncaught
            // handler explicitly (all mechanics live in PostHogUncaughtExceptionCapture).
            // Single-owner by design: the handler is process-wide, so only the first client that opts in
            // installs it. With several live clients all opting in, closing the owner restores the
            // previous handler and the remaining clients do not take over — capture stops until a client
            // is set up again. Server apps use one client per process, so we don't ref-count here.
            if (config.captureUncaughtExceptions) {
                getConfig<com.posthog.PostHogConfig>()?.let { coreConfig ->
                    uncaughtExceptionIntegration = PostHogUncaughtExceptionCapture.install(this, coreConfig)
                }
            }
        }
    }

    override fun close() {
        // Same lock as setup so the uninstall + field clear cannot race a concurrent setup() that is
        // still assigning uncaughtExceptionIntegration; super.close re-acquires the reentrant lock.
        synchronized(setupLock) {
            uncaughtExceptionIntegration?.uninstall()
            uncaughtExceptionIntegration = null
            reported.clear()
            // The hook stays registered until close's own flush ends, so an exit during close() still flushes.
            super.close()
            // An interrupt can cut close's flush short, so the hook then stays to send the rest at exit.
            val keepHook = (queue as? PostHogMemoryQueue)?.shutdownFlushCutShort == true
            exitFlushHook?.let { if (!keepHook) removeExitFlushHook(it) }
            exitFlushHook = null
        }
    }

    override fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
    ) {
        identify(distinctId, userProperties, userPropertiesSetOnce, null)
    }

    override fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        timestamp: java.util.Date?,
    ) {
        super.identifyStateless(
            distinctId,
            userProperties,
            userPropertiesSetOnce,
            timestamp,
        )
    }

    override fun flush() {
        super.flush()
    }

    override fun debug(enable: Boolean) {
        super.debug(enable)
    }

    override fun capture(
        distinctId: String?,
        event: String,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: java.util.Date?,
        appendFeatureFlags: Boolean,
        flags: PostHogFeatureFlagEvaluations?,
    ) {
        val captureContext = PostHogRequestContext.resolveCaptureContext(distinctId, properties)
        val mergedProperties =
            mergeCaptureProperties(
                distinctId = captureContext.distinctId,
                properties = captureContext.properties,
                userProperties = userProperties,
                groups = groups,
                appendFeatureFlags = appendFeatureFlags,
                flags = flags,
            )

        super.captureStateless(
            event,
            captureContext.distinctId,
            mergedProperties,
            userProperties,
            userPropertiesSetOnce,
            groups,
            timestamp,
        )
    }

    /**
     * Applies the shared capture-options merging semantics: a pre-evaluated [flags] snapshot wins,
     * otherwise [appendFeatureFlags] triggers a (deprecated) flag evaluation, otherwise
     * [properties] pass through unchanged.
     */
    private fun mergeCaptureProperties(
        distinctId: String,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        groups: Map<String, String>?,
        appendFeatureFlags: Boolean,
        flags: PostHogFeatureFlagEvaluations?,
    ): Map<String, Any>? =
        when {
            flags != null -> {
                if (appendFeatureFlags) {
                    getConfig<com.posthog.PostHogConfig>()?.logger?.log(
                        "capture() received both `flags` and `appendFeatureFlags=true`; " +
                            "using the supplied snapshot and skipping the redundant /flags fetch.",
                    )
                }
                mergeFeatureFlagPropertiesFromSnapshot(properties, flags)
            }
            appendFeatureFlags -> {
                getConfig<com.posthog.PostHogConfig>()?.logger?.log(
                    "DEPRECATION: capture(appendFeatureFlags = true) is deprecated and will be " +
                        "removed in the next major. Call evaluateFlags(distinctId) once and pass the " +
                        "snapshot via capture(flags = …) instead — that path attaches " +
                        "\$feature/<key> properties without a redundant /flags request and lets you " +
                        "scope which flags to attach via flags.onlyAccessed() or flags.only(...).",
                )
                mergeFeatureFlagProperties(
                    distinctId = distinctId,
                    groups = groups,
                    userProperties = userProperties,
                    groupProperties = null,
                    properties = properties,
                )
            }
            else -> properties
        }

    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).isEnabled(key). Will be removed in the next major.",
    )
    override fun isFeatureEnabled(
        distinctId: String,
        key: String,
        defaultValue: Boolean,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Boolean {
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId) ?: distinctId
        return super.isFeatureEnabledStateless(
            resolvedDistinctId,
            key,
            defaultValue,
            groups,
            personProperties,
            groupProperties,
        )
    }

    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlag(key). Will be removed in the next major.",
    )
    override fun getFeatureFlag(
        distinctId: String,
        key: String,
        defaultValue: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Any? {
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId) ?: distinctId
        return super.getFeatureFlagStateless(
            resolvedDistinctId,
            key,
            defaultValue,
            groups,
            personProperties,
            groupProperties,
        )
    }

    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlagPayload(key). Will be removed in the next major.",
    )
    override fun getFeatureFlagPayload(
        distinctId: String,
        key: String,
        defaultValue: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Any? {
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId) ?: distinctId
        return super.getFeatureFlagPayloadStateless(
            resolvedDistinctId,
            key,
            defaultValue,
            groups,
            personProperties,
            groupProperties,
        )
    }

    @Deprecated(
        message =
            "Prefer evaluateFlags(distinctId) and read flag values + payload from the snapshot. " +
                "Will be removed in the next major.",
    )
    override fun getFeatureFlagResult(
        distinctId: String,
        key: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        sendFeatureFlagEvent: Boolean?,
    ): FeatureFlagResult? {
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId) ?: distinctId
        return super.getFeatureFlagResultStateless(
            resolvedDistinctId,
            key,
            groups,
            personProperties,
            groupProperties,
            sendFeatureFlagEvent,
        )
    }

    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).isEnabled(key). Will be removed in the next major.",
    )
    override fun isFeatureEnabled(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
    ): Boolean {
        val value =
            getFeatureFlagWithLookupInputs(distinctId, key, options, options.defaultValue as? Boolean ?: false)
                ?: return super<PostHogInterface>.isFeatureEnabled(distinctId, key, options)
        return when (val flagValue = value.value) {
            is Boolean -> flagValue
            is String -> flagValue.isNotEmpty()
            else -> false
        }
    }

    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlag(key). Will be removed in the next major.",
    )
    override fun getFeatureFlag(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
    ): Any? {
        val lookupValue =
            getFeatureFlagWithLookupInputs(distinctId, key, options, options.defaultValue)
                ?: return super<PostHogInterface>.getFeatureFlag(distinctId, key, options)
        return lookupValue.value
    }

    @Deprecated(
        message = "Prefer evaluateFlags(distinctId).getFlagPayload(key). Will be removed in the next major.",
    )
    override fun getFeatureFlagPayload(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
    ): Any? {
        val lookup =
            resolveFlagLookupInputs(
                options.personPropertyKeysKnownAbsent,
                options.groupPropertyKeysKnownAbsent,
                options.deviceId,
            ) ?: return super<PostHogInterface>.getFeatureFlagPayload(distinctId, key, options)
        if (lookup.invalid || !isEnabled()) return options.defaultValue
        return getFeatureFlagResultWithLookupInputs(
            distinctId,
            key,
            options.groups,
            options.personProperties,
            options.groupProperties,
            lookup,
            sendFeatureFlagEvent = false,
        )?.payload ?: options.defaultValue
    }

    @Deprecated(
        message =
            "Prefer evaluateFlags(distinctId) and read flag values + payload from the snapshot. " +
                "Will be removed in the next major.",
    )
    override fun getFeatureFlagResult(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagResultOptions,
    ): FeatureFlagResult? {
        val lookup =
            resolveFlagLookupInputs(
                options.personPropertyKeysKnownAbsent,
                options.groupPropertyKeysKnownAbsent,
                options.deviceId,
            ) ?: return super<PostHogInterface>.getFeatureFlagResult(distinctId, key, options)
        if (lookup.invalid || !isEnabled()) return null
        return getFeatureFlagResultWithLookupInputs(
            distinctId,
            key,
            options.groups,
            options.personProperties,
            options.groupProperties,
            lookup,
            options.sendFeatureFlagEvent,
        )
    }

    /**
     * The server-only inputs of one evaluation: known-absent keys and a device ID. [invalid] is
     * true when a known-absent list is over the `/flags` limit or holds a null key, in which case
     * the caller returns its unavailable result.
     */
    private class FlagLookupInputs(
        val invalid: Boolean,
        val knownAbsent: KnownAbsentPropertyKeys?,
        val deviceId: String?,
    )

    /**
     * Returns null when nothing is listed and no device ID is given, so the call keeps the existing
     * path unchanged. Over the limit or with a null key this logs a warning and nothing is evaluated
     * or sent; lists are never truncated or filtered. A blank device ID counts as none.
     */
    private fun resolveFlagLookupInputs(
        personPropertyKeysKnownAbsent: List<String>?,
        groupPropertyKeysKnownAbsent: Map<String, List<String>>?,
        deviceId: String?,
    ): FlagLookupInputs? {
        val error = KnownAbsentPropertyKeys.inputError(personPropertyKeysKnownAbsent, groupPropertyKeysKnownAbsent)
        if (error != null) {
            getConfig<com.posthog.PostHogConfig>()?.logger?.logWarning(
                "PostHog: $error. No feature flags were evaluated and no request was sent.",
            )
            return FlagLookupInputs(invalid = true, knownAbsent = null, deviceId = null)
        }
        val knownAbsent = KnownAbsentPropertyKeys.of(personPropertyKeysKnownAbsent, groupPropertyKeysKnownAbsent)
        // A blank device id is dropped like the /flags request serializer drops it, so local and remote agree.
        val usableDeviceId = deviceId?.takeIf { it.isNotBlank() }
        if (knownAbsent == null && usableDeviceId == null) return null
        return FlagLookupInputs(invalid = false, knownAbsent = knownAbsent, deviceId = usableDeviceId)
    }

    /**
     * Mirrors the core flag getter for a lookup with known-absent keys. Returns null when nothing
     * is listed; otherwise wraps the value, which is [defaultValue] when the flag is unavailable.
     */
    private fun getFeatureFlagWithLookupInputs(
        distinctId: String,
        key: String,
        options: PostHogFeatureFlagOptions,
        defaultValue: Any?,
    ): FeatureFlagLookupValue? {
        val lookup =
            resolveFlagLookupInputs(
                options.personPropertyKeysKnownAbsent,
                options.groupPropertyKeysKnownAbsent,
                options.deviceId,
            ) ?: return null
        if (lookup.invalid || !isEnabled()) return FeatureFlagLookupValue(defaultValue)
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId) ?: distinctId
        val featureFlagsImpl = featureFlags as? PostHogFeatureFlags ?: return FeatureFlagLookupValue(defaultValue)
        val result =
            featureFlagsImpl.getFeatureFlagResult(
                key,
                resolvedDistinctId,
                options.groups,
                options.personProperties,
                options.groupProperties,
                lookup.knownAbsent,
                lookup.deviceId,
            )
        val flagValue = result?.value ?: defaultValue
        val failed =
            result == null &&
                featureFlagsImpl.getCacheEntry(
                    resolvedDistinctId,
                    options.groups,
                    options.personProperties,
                    options.groupProperties,
                    lookup.knownAbsent,
                    lookup.deviceId,
                )?.flags?.get(key)?.failed == true
        sendFeatureFlagCalledWithLookupInputs(
            resolvedDistinctId,
            key,
            if (failed) null else flagValue,
            options.groups,
            options.personProperties,
            options.groupProperties,
            lookup,
            sendFeatureFlagEvent = null,
        )
        return FeatureFlagLookupValue(flagValue)
    }

    private class FeatureFlagLookupValue(val value: Any?)

    private fun getFeatureFlagResultWithLookupInputs(
        distinctId: String,
        key: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        lookup: FlagLookupInputs,
        sendFeatureFlagEvent: Boolean?,
    ): FeatureFlagResult? {
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId) ?: distinctId
        val featureFlagsImpl = featureFlags as? PostHogFeatureFlags ?: return null
        val result =
            featureFlagsImpl.getFeatureFlagResult(
                key,
                resolvedDistinctId,
                groups,
                personProperties,
                groupProperties,
                lookup.knownAbsent,
                lookup.deviceId,
            )
        sendFeatureFlagCalledWithLookupInputs(
            resolvedDistinctId,
            key,
            result?.value,
            groups,
            personProperties,
            groupProperties,
            lookup,
            sendFeatureFlagEvent,
        )
        return result
    }

    override fun sendFeatureFlagCalled(
        distinctId: String,
        key: String,
        value: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        sendFeatureFlagEvent: Boolean?,
    ) {
        if (featureFlags !is PostHogFeatureFlags) {
            super.sendFeatureFlagCalled(distinctId, key, value, groups, personProperties, groupProperties, sendFeatureFlagEvent)
            return
        }
        sendFeatureFlagCalledWithLookupInputs(
            distinctId,
            key,
            value,
            groups,
            personProperties,
            groupProperties,
            FlagLookupInputs(invalid = false, knownAbsent = null, deviceId = null),
            sendFeatureFlagEvent,
        )
    }

    // Same properties as the core `$feature_flag_called` path. Every property and the minimal-event
    // gate come from one read of the cache entry of these lookup inputs, so they describe one response.
    private fun sendFeatureFlagCalledWithLookupInputs(
        distinctId: String,
        key: String,
        value: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        lookup: FlagLookupInputs,
        sendFeatureFlagEvent: Boolean?,
    ) {
        if (!(sendFeatureFlagEvent ?: getConfig<com.posthog.PostHogConfig>()?.sendFeatureFlagEvent ?: true)) return
        val featureFlagsImpl = featureFlags as? PostHogFeatureFlags ?: return
        val entry =
            featureFlagsImpl.getCacheEntry(distinctId, groups, personProperties, groupProperties, lookup.knownAbsent, lookup.deviceId)
        val props = mutableMapOf<String, Any>()
        entry?.requestId?.let { props["\$feature_flag_request_id"] = it }
        entry?.evaluatedAt?.let { props["\$feature_flag_evaluated_at"] = it }
        featureFlagsImpl.getFeatureFlagError(key, entry)?.let { props["\$feature_flag_error"] = it }
        entry?.flags?.get(key)?.let { details ->
            props["\$feature_flag_id"] = details.metadata.id
            props["\$feature_flag_version"] = details.metadata.version
            details.reason?.description?.let { props["\$feature_flag_reason"] = it }
            details.metadata.hasExperiment?.let { props["\$feature_flag_has_experiment"] = it }
        }
        captureFeatureFlagCalledEvent(distinctId, key, value, props, groups, entry?.minimalFlagCalledEvents == true)
    }

    override fun group(
        distinctId: String,
        type: String,
        key: String,
        groupProperties: Map<String, Any>?,
    ) {
        super.groupStateless(
            distinctId,
            type,
            key,
            groupProperties,
        )
    }

    override fun alias(
        distinctId: String,
        alias: String,
    ) {
        super.aliasStateless(
            distinctId,
            alias,
        )
    }

    override fun reloadFeatureFlags() {
        (featureFlags as? PostHogFeatureFlags)?.loadFeatureFlagDefinitions()
    }

    override fun getRemoteConfigPayload(key: String): Any? {
        if (!isEnabled()) return null
        return (featureFlags as? PostHogFeatureFlags)?.getRemoteConfigPayload(key)
    }

    override fun captureException(
        exception: Throwable,
        distinctId: String?,
        properties: Map<String, Any>?,
    ) {
        if (!enabled) {
            super.captureExceptionStateless(
                exception,
                distinctId = distinctId,
                properties = properties,
            )
            return
        }

        markReportedByApp(exception)
        val captureContext = PostHogRequestContext.resolveCaptureContext(distinctId, properties)
        super.captureExceptionStateless(
            exception,
            distinctId = captureContext.distinctId,
            properties = withBuildReleaseId(withActiveTraceContext(captureContext.properties)),
        )
    }

    override fun captureException(
        exception: Throwable,
        distinctId: String?,
        options: PostHogCaptureOptions,
    ) {
        if (!enabled) {
            return
        }

        try {
            markReportedByApp(exception)
            val captureContext = PostHogRequestContext.resolveCaptureContext(distinctId, options.properties)

            // captureExceptionStateless cannot carry groups/timestamp, so this overload takes the
            // shared core route instead: it runs the same enabled/opt-out and ignoredExceptionTypes
            // gates and merges the provided properties AFTER the coerced exception properties (so
            // options can still override reserved keys like $exception_level). The merge is passed
            // as a provider so `appendFeatureFlags` cannot fire a /flags request for an event the
            // gates then drop; options.userProperties feeds flag evaluation only — $exception
            // events do not perform person updates.
            super.captureExceptionEvent(
                exception,
                distinctId = captureContext.distinctId,
                groups = options.groups,
                timestamp = options.timestamp,
            ) {
                mergeCaptureProperties(
                    distinctId = captureContext.distinctId,
                    properties = withBuildReleaseId(withActiveTraceContext(captureContext.properties)),
                    userProperties = options.userProperties,
                    groups = options.groups,
                    appendFeatureFlags = options.appendFeatureFlags,
                    flags = options.flags,
                )
            }
        } catch (e: Throwable) {
            // error capture must never throw into user code (parity with captureExceptionStateless)
            getConfig<com.posthog.PostHogConfig>()?.logger?.log("captureException has thrown an exception: $e.")
        }
    }

    // Adds the build's release id as `$release_id`, which PostHog reports as the exception's
    // release. A `$release_id` the caller passes wins, also one on the request context: the core
    // applies the request context's properties before these, so an added one would replace it.
    private fun withBuildReleaseId(properties: Map<String, Any>?): Map<String, Any>? {
        val releaseId = buildReleaseId ?: return properties
        if (properties?.containsKey(RELEASE_ID_PROPERTY) == true ||
            PostHogRequestContext.current()?.properties?.containsKey(RELEASE_ID_PROPERTY) == true
        ) {
            return properties
        }
        return properties.orEmpty() + (RELEASE_ID_PROPERTY to releaseId)
    }

    private fun mergeFeatureFlagProperties(
        distinctId: String,
        groups: Map<String, String>?,
        userProperties: Map<String, Any>?,
        groupProperties: Map<String, Map<String, Any>>?,
        properties: Map<String, Any>?,
    ): Map<String, Any> {
        val flags =
            (featureFlags as? PostHogFeatureFlags)?.getFeatureFlags(
                distinctId = distinctId,
                groups = groups,
                groupProperties = groupProperties,
                personProperties = userProperties,
            )
        return appendFlagPropertiesFromMap(properties, flags)
    }

    private fun mergeFeatureFlagPropertiesFromSnapshot(
        properties: Map<String, Any>?,
        snapshot: PostHogFeatureFlagEvaluations,
    ): Map<String, Any> {
        return appendFlagPropertiesFromMap(properties, snapshot.flags)
    }

    private fun appendFlagPropertiesFromMap(
        properties: Map<String, Any>?,
        flags: Map<String, FeatureFlag>?,
    ): Map<String, Any> {
        val props = properties?.toMutableMap() ?: mutableMapOf()
        if (flags.isNullOrEmpty()) {
            return props
        }

        val activeFlags = mutableListOf<String>()
        for ((key, flag) in flags) {
            val flagValue: Any = flag.variant ?: flag.enabled
            // User-supplied `$feature/<key>` overrides generated value (matches Python behavior).
            props.putIfAbsent("\$feature/$key", flagValue)
            val isActive =
                when (flagValue) {
                    is Boolean -> flagValue
                    is String -> flagValue.isNotEmpty()
                    else -> true
                }
            if (isActive) {
                activeFlags.add(key)
            }
        }
        props.putIfAbsent("\$active_feature_flags", activeFlags)

        return props
    }

    override fun evaluateFlags(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        flagKeys: List<String>?,
        onlyEvaluateLocally: Boolean,
        disableGeoip: Boolean,
    ): PostHogFeatureFlagEvaluations =
        evaluateFlags(distinctId, groups, personProperties, groupProperties, flagKeys, onlyEvaluateLocally, disableGeoip, null, null)

    override fun evaluateFlags(
        distinctId: String?,
        options: PostHogEvaluateFlagsOptions,
    ): PostHogFeatureFlagEvaluations {
        val lookup =
            resolveFlagLookupInputs(
                options.personPropertyKeysKnownAbsent,
                options.groupPropertyKeysKnownAbsent,
                options.deviceId,
            ) ?: return super<PostHogInterface>.evaluateFlags(distinctId, options)
        if (lookup.invalid) return PostHogFeatureFlagEvaluations.empty(evaluationsHost)
        return evaluateFlags(
            distinctId,
            options.groups,
            options.personProperties,
            options.groupProperties,
            options.flagKeys,
            options.onlyEvaluateLocally,
            options.disableGeoip,
            lookup.knownAbsent,
            lookup.deviceId,
        )
    }

    private fun evaluateFlags(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        flagKeys: List<String>?,
        onlyEvaluateLocally: Boolean,
        disableGeoip: Boolean,
        knownAbsent: KnownAbsentPropertyKeys?,
        deviceId: String?,
    ): PostHogFeatureFlagEvaluations {
        val resolvedDistinctId = PostHogRequestContext.resolveDistinctId(distinctId)
        if (resolvedDistinctId.isNullOrBlank()) {
            return PostHogFeatureFlagEvaluations.empty(evaluationsHost)
        }

        val featureFlagsImpl =
            featureFlags as? PostHogFeatureFlags
                ?: return PostHogFeatureFlagEvaluations.empty(evaluationsHost)

        val result =
            featureFlagsImpl.evaluateFlags(
                distinctId = resolvedDistinctId,
                groups = groups,
                personProperties = personProperties,
                groupProperties = groupProperties,
                flagKeys = flagKeys,
                onlyEvaluateLocally = onlyEvaluateLocally,
                disableGeoip = disableGeoip,
                knownAbsent = knownAbsent,
                deviceId = deviceId,
            )

        return PostHogFeatureFlagEvaluations(
            distinctId = resolvedDistinctId,
            flagMap = result.flags,
            locallyEvaluated = result.locallyEvaluated,
            requestId = result.requestId,
            evaluatedAt = result.evaluatedAt,
            definitionsLoadedAt = result.definitionsLoadedAt,
            responseError = result.responseError,
            host = evaluationsHost,
            groups = groups,
            unresolvedFlags = result.unresolvedFlags,
            localMinimalFlagCalledEvents = result.localMinimalFlagCalledEvents,
            remoteMinimalFlagCalledEvents = result.remoteMinimalFlagCalledEvents,
        )
    }

    public companion object {
        /**
         * Sets up the SDK and returns an instance that you can hold and pass around.
         *
         * @param config Server SDK configuration.
         * @return The configured PostHog client instance.
         */
        @JvmStatic
        public fun <T : PostHogConfig> with(config: T): PostHogInterface {
            val instance = PostHog()
            instance.setup(config)
            return instance
        }
    }
}

private const val RELEASE_ID_PROPERTY = "\$release_id"

private class MessageCollector(private val messages: MutableList<String>) : PostHogLogger {
    override fun log(message: String) {
        messages.add(message)
    }

    override fun isEnabled(): Boolean = true
}
