package com.posthog.internal

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import com.posthog.FeatureFlagResult
import com.posthog.PostHogConfig
import com.posthog.PostHogFeatureFlagsCallback
import com.posthog.PostHogFeatureFlagsLoaded
import com.posthog.PostHogInternal
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.DEVICE_ID
import com.posthog.internal.PostHogPreferences.Companion.ERRORS_WHILE_COMPUTING_FLAGS
import com.posthog.internal.PostHogPreferences.Companion.ERROR_TRACKING
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS_PAYLOAD
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAG_EVALUATED_AT
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAG_REQUEST_ID
import com.posthog.internal.PostHogPreferences.Companion.FLAGS
import com.posthog.internal.PostHogPreferences.Companion.MINIMAL_FLAG_CALLED_EVENTS
import com.posthog.internal.PostHogPreferences.Companion.PUSH
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogPreferences.Companion.SURVEYS
import com.posthog.internal.replay.PostHogTriggerGroupsConfig
import com.posthog.internal.replay.PostHogTriggerGroupsEvaluator
import com.posthog.internal.replay.normalizeTriggerGroupNullSampleRates
import com.posthog.internal.replay.parseTriggerGroupsConfig
import com.posthog.surveys.Survey
import java.io.StringReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The class responsible for calling and caching the feature flags
 * @property config the Config
 * @property api the API
 * @property executor the Executor
 * @property defaultPersonPropertiesProvider the provider for default person properties
 * @property featureFlagCalledProvider kept for compatibility, no longer called for session replay flags
 * @property onRemoteConfigLoaded the remote config callback
 */
@PostHogInternal
public class PostHogRemoteConfig(
    private val config: PostHogConfig,
    private val api: PostHogApi,
    private val executor: ExecutorService,
    private val defaultPersonPropertiesProvider: PostHogDefaultPersonPropertiesProvider =
        PostHogDefaultPersonPropertiesProvider { emptyMap() },
    private val featureFlagCalledProvider: PostHogFeatureFlagCalledProvider =
        PostHogFeatureFlagCalledProvider { _, _ -> },
    private val onRemoteConfigLoaded: PostHogOnRemoteConfigLoaded? = null,
) : PostHogFeatureFlagsInterface {
    // guarded by pendingFeatureFlagsLock
    private var isLoadingFeatureFlags = false
    private var isLoadingRemoteConfig = AtomicBoolean(false)

    // True once the live remote config has been resolved for the current identity, via either the
    // /config or the /flags path (whichever fires onRemoteConfigLoaded). Reset by clear() so a
    // post-reset identity re-arms. Lets the replay integration distinguish a cold start still
    // serving the cached session-replay flag from one whose flag the server has confirmed.
    private val remoteConfigHasFetched = AtomicBoolean(false)

    // Retry state for a /config request that failed (e.g. a first launch without network). Unlike
    // [remoteConfigHasFetched], none of it is reset by clear(). All guarded by remoteConfigRetryLock.
    private val remoteConfigRetryLock = Any()
    private var remoteConfigLoadedSinceSetup = false
    private var remoteConfigRetryPending = false

    // Track if an additional reload was requested while a request was in flight
    // This prevents dropping reload requests (e.g., from identify()) when preload is in progress
    private val pendingFeatureFlagsLock = Any()

    // Stores the parameters for the pending feature flags reload. Not a data class: a generated hashCode
    // over an Int field calls Integer.hashCode(int), which needs API 24.
    private class PendingFeatureFlagsRequest(
        val distinctId: String,
        val anonymousId: String?,
        val groups: Map<String, String>?,
        val internalOnFeatureFlags: List<(errorsLoading: Boolean) -> Unit>,
        val onFeatureFlags: List<PostHogFeatureFlagsCallback>,
        val generation: Int,
    )

    private var pendingFeatureFlagsRequest: PendingFeatureFlagsRequest? = null

    private val featureFlagsLock = Any()
    private val remoteConfigLock = Any()

    private val personPropertiesForFlagsLock = Any()
    private var personPropertiesForFlags: MutableMap<String, Any> = mutableMapOf()

    private val groupPropertiesForFlagsLock = Any()
    private var groupPropertiesForFlags: MutableMap<String, MutableMap<String, Any>> = mutableMapOf()

    private var featureFlags: Map<String, Any>? = null
    private var featureFlagPayloads: Map<String, Any?>? = null

    // The served, enabled-only bootstrap flags, kept for $feature_flag_called enrichment. Only enabled
    // values are retained (see enabledBootstrapFlags); payloads are kept only for served flags.
    // Sanitized so a non-serializable host value can't fail the whole flags-cache write; copied to
    // avoid CME. @Volatile so the clear()-time swap to empty is visible to unlocked reads.
    @Volatile
    private var bootstrappedFlags: Map<String, Any> =
        enabledBootstrapFlags(sanitizeBootstrapValues(config.bootstrap?.featureFlags))

    @Volatile
    private var bootstrappedPayloads: Map<String, Any?> =
        sanitizeBootstrapValues(config.bootstrap?.featureFlagPayloads).filterKeys { it in bootstrappedFlags }

    // Flag/payload keys the server has evaluated at least once this session. A bootstrap-only key the
    // server never resolved never enters these, so it's excluded from the durable cache, while a
    // server-confirmed key is persisted even when its value equals the bootstrap value. Provenance,
    // not value inequality, decides what persists. Guarded by featureFlagsLock; reset by clear().
    private var serverEvaluatedFlagKeys: Set<String> = emptySet()
    private var serverEvaluatedPayloadKeys: Set<String> = emptySet()

    // Flags v2 flags. These will later supersede featureFlags and featureFlagPayloads
    // But for now, we need to support both for back compatibility
    private var flags: Map<String, Any>? = null
    private var requestId: String? = null
    private var evaluatedAt: Long? = null
    private var errorsWhileComputingFlags: Boolean = false

    // Server-controlled gate for minimal $feature_flag_called events (top-level
    // minimalFlagCalledEvents of the v2 /flags response). Absent means full events, so it is
    // overwritten from every /flags response rather than merged. Guarded by featureFlagsLock.
    private var minimalFlagCalledEvents: Boolean = false

    private var surveys: List<Survey>? = null

    @Volatile
    private var isFeatureFlagsLoaded = false

    // Bumped by clear(), so a cache hydration or a /flags request started for the previous identity
    // doesn't commit its flags after a reset. Written under featureFlagsLock.
    @Volatile
    private var featureFlagsGeneration = 0

    // Whether a /flags response has been received this session. In-memory and reset each launch
    // (matching posthog-js), so a returning user still reports $used_bootstrap_value true while served
    // bootstrap values until this session's own /flags. Distinct from isFeatureFlagsLoaded, which also
    // flips true on a cache load and so would flag bootstrap as "not used" before any network response.
    @Volatile
    private var flagsLoadedFromRemote: Boolean = false

    @Volatile
    private var sessionReplayFlagActive = false

    // Tracks linkedFlag presence separately: isSessionReplayFlagActive() alone can't tell "no
    // linkedFlag" from "linkedFlag set but not matched", which $sdk_debug_replay_linked_flag_trigger_status needs.
    @Volatile
    private var sessionReplayLinkedFlagConfigured = false

    @Volatile
    private var hasSurveys = false

    // Remote config values for error tracking, logs, and capture performance.
    // These represent the remote-enabled state (true = remote says enabled).
    // The effective state is: remoteEnabled AND localEnabled.
    @Volatile
    private var autoCaptureExceptions = false

    // The project's setting, null until a cached or live config is applied. Unlike [autoCaptureExceptions], kept
    // across clear(): it's project config, like the cached error tracking config it comes from.
    @Volatile
    private var autoCaptureExceptionsSetting: Boolean? = null

    // The app_ids this project accepts push registrations for, or null when we have never heard
    // from a server that sends the key. Null means "attempt the registration" — an SDK cannot tell an
    // unconfigured project from a server older than the key, so absent has to stay permissive.
    @Volatile private var pushAppIds: List<String>? = null

    // app_ids that became registerable on the last /config read, drained by the push manager.
    @Volatile private var newlyRegisterablePushAppIds: Set<String> = emptySet()

    // Set by preloadErrorTrackingConfig when a disk-cached error-tracking config exists at startup.
    // Survives clear()/reset(): it's project-level config, not user data, like the cached config.
    @Volatile
    private var errorTrackingConfigCached = false

    @Volatile
    private var consoleLogRecordingEnabled = true

    @Volatile
    private var captureNetworkTiming = false

    /**
     * The sample rate for session recording, a value between 0 and 1.
     * null means no sampling (record everything).
     */
    @Volatile
    private var sessionRecordingSampleRate: Double? = null

    @Volatile
    private var sessionRecordingMaskAllText = false

    @Volatile
    private var sessionRecordingMaskAllImages = false

    @Volatile
    private var sessionRecordingNetworkHeaders = false

    @Volatile
    private var sessionRecordingNetworkBody = false

    private val networkCaptureLock = Any()

    /**
     * Goes up each time header capture is turned off remotely, including by turning off network timing.
     */
    @Volatile
    internal var networkHeadersDisableGeneration = 0L
        private set

    /**
     * Goes up each time body capture is turned off remotely, including by turning off network timing.
     */
    @Volatile
    internal var networkBodyDisableGeneration = 0L
        private set

    /**
     * Event triggers for session recording.
     * When configured, session recording only starts after one of these events is captured.
     * null or empty means no event triggers (record immediately if other conditions are met).
     */
    @Volatile
    private var sessionRecordingEventTriggers: Set<String>? = null

    /**
     * The minimum recording duration in milliseconds.
     * When configured, session replay snapshots are buffered locally until
     * the session reaches this duration threshold.
     * null or 0 means no minimum duration (send immediately).
     */
    @Volatile
    private var sessionRecordingMinimumDurationMs: Long? = null

    // Null while version is missing or 1, so the v1 fields above decide.
    @Volatile
    private var sessionRecordingTriggerGroups: PostHogTriggerGroupsConfig? = null

    private val triggerGroupsEvaluator = PostHogTriggerGroupsEvaluator()

    // The last /config said replay is off (sessionRecording false, or mobile recordings quota limited).
    // Kept across clear(), like the cached session replay config.
    @Volatile
    private var sessionRecordingRemotelyDisabled = false

    init {
        preloadSessionRecordingConfig()
        preloadSurveys()
        preloadErrorTrackingConfig()
        preloadCapturePerformanceConfig()
        preloadPushConfig()
        loadCachedPropertiesForFlags()
        // Apply the bootstrap snapshot before any network load so reads serve it immediately.
        synchronized(featureFlagsLock) {
            applyBootstrapSnapshotLocked()
        }
    }

    private fun isRecordingActive(
        featureFlags: Map<String, Any>,
        sessionRecording: Map<String, Any?>,
    ): Boolean {
        var recordingActive = true

        // Check for boolean flags
        val linkedFlag = sessionRecording["linkedFlag"]
        if (linkedFlag is String) {
            val value = featureFlags[linkedFlag]
            recordingActive =
                when (value) {
                    is Boolean -> {
                        value
                    }
                    is String -> {
                        // if its a multi-variant flag linked to "any"
                        true
                    }
                    else -> {
                        // disable recording if the flag does not exist/quota limited
                        false
                    }
                }
        } else if (linkedFlag is Map<*, *>) {
            // Check for specific flag variant
            val flag = linkedFlag["flag"] as? String
            val variant = linkedFlag["variant"] as? String
            if (flag != null && variant != null) {
                val value = featureFlags[flag] as? String
                recordingActive = value == variant
            } else {
                // disable recording if the flag does not exist/quota limited
                recordingActive = false
            }
        }
        // check for multi flag variant (any)
        // val linkedFlag = sessionRecording["linkedFlag"] as? String,
        //    featureFlags[linkedFlag] != nil
        // is also a valid check but since we cannot check the value of the flag,
        // we consider session replay is active

        return recordingActive
    }

    @JvmName("asSingleInternalCallback")
    private fun List<(errorsLoading: Boolean) -> Unit>.asSingleCallback(): ((errorsLoading: Boolean) -> Unit)? =
        when (size) {
            0 -> null
            1 -> first()
            else -> { errorsLoading -> forEach { runSafely { it(errorsLoading) } } }
        }

    private fun List<PostHogFeatureFlagsCallback>.asSingleCallback(): PostHogFeatureFlagsCallback? =
        when (size) {
            0 -> null
            1 -> first()
            else -> PostHogFeatureFlagsCallback { result -> forEach { runSafely { it.loaded(result) } } }
        }

    private fun runSafely(callback: () -> Unit) {
        try {
            callback()
        } catch (e: Throwable) {
            try {
                config.logger.log("Executing the feature flags callback failed: $e")
            } catch (ignored: Throwable) {
                // a logger that throws must not escape and strand the in-flight claim below
            }
        }
    }

    private fun runOnFeatureFlagsCallbacks(
        internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)?,
        onFeatureFlags: PostHogFeatureFlagsCallback?,
        errorsLoading: Boolean,
    ) {
        // if we don't load the feature flags (because there are none), we need to call the callback
        // because the app might be waiting for it.
        if (internalOnFeatureFlags == null && onFeatureFlags == null) return
        // a failed first load still reports the persisted flags, so hydrate them before either callback
        runSafely { loadFeatureFlagsFromCacheIfNeeded() }
        internalOnFeatureFlags?.let { runSafely { it(errorsLoading) } }
        onFeatureFlags?.let { callback ->
            runSafely {
                callback.loaded(PostHogFeatureFlagsLoaded(getFeatureFlags() ?: emptyMap(), errorsLoading))
            }
        }
    }

    // Notifies that a remote config resolution attempt finished. Callers set
    // [remoteConfigHasFetched] before this only on success; on a terminal failure (offline/error)
    // it stays false, letting listeners fall back to the cached config instead of waiting forever.
    private fun notifyRemoteConfigResolved() {
        try {
            onRemoteConfigLoaded?.loaded()
        } catch (e: Throwable) {
            config.logger.log("Executing onRemoteConfigLoaded callback failed: $e")
        }
    }

    /**
     * Whether /config should be requested again: the last request failed and none has succeeded
     * since setup, for example a first launch that started without network. Claims the retry, so it
     * returns true once per failure and a retry is never sent while another is in flight.
     */
    internal fun shouldRetryRemoteConfig(): Boolean {
        synchronized(remoteConfigRetryLock) {
            if (!remoteConfigRetryPending) {
                return false
            }
            remoteConfigRetryPending = false
            return true
        }
    }

    internal fun currentFeatureFlagsGeneration(): Int = featureFlagsGeneration

    private fun resolveFailedRemoteConfig(requestGeneration: Int) {
        markRemoteConfigFailed()
        if (!remoteConfigHasFetched.get() && featureFlagsGeneration == requestGeneration) {
            notifyRemoteConfigResolved()
        }
    }

    private fun markRemoteConfigFailed() {
        synchronized(remoteConfigRetryLock) {
            if (!remoteConfigLoadedSinceSetup) {
                remoteConfigRetryPending = true
            }
        }
    }

    public fun loadRemoteConfig(
        distinctId: String,
        anonymousId: String?,
        groups: Map<String, String>?,
        internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)? = null,
        onFeatureFlags: PostHogFeatureFlagsCallback? = null,
    ) {
        loadRemoteConfig(distinctId, anonymousId, groups, internalOnFeatureFlags, onFeatureFlags, featureFlagsGeneration)
    }

    /** See the internal [loadFeatureFlags] overload for [requestGeneration]. */
    internal fun loadRemoteConfig(
        distinctId: String,
        anonymousId: String?,
        groups: Map<String, String>?,
        internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)?,
        onFeatureFlags: PostHogFeatureFlagsCallback?,
        requestGeneration: Int,
    ) {
        executor.executeSafely {
            if (config.networkStatus?.isConnected() == false) {
                config.logger.log("Network isn't connected.")
                runOnFeatureFlagsCallbacks(
                    internalOnFeatureFlags = internalOnFeatureFlags,
                    onFeatureFlags = onFeatureFlags,
                    errorsLoading = true,
                )
                resolveFailedRemoteConfig(requestGeneration)
                return@executeSafely
            }

            if (isLoadingRemoteConfig.getAndSet(true)) {
                config.logger.log("Remote Config is being loaded already.")
                return@executeSafely
            }

            try {
                val response = api.remoteConfig()

                var shouldNotifyRemoteConfigLoaded = false

                response?.let {
                    var shouldLoadFeatureFlags = false
                    synchronized(remoteConfigLock) {
                        // The server keeps sessionRecording enabled here because web recording is still allowed.
                        if (it.quotaLimited?.contains("mobile_recordings") == true) {
                            config.logger.log(
                                """Session replay is quota limited, recordings are disabled.
                                    Learn more about billing limits at https://posthog.com/docs/billing/limits-alerts""",
                            )
                            processSessionRecordingConfig(false)
                            sessionRecordingRemotelyDisabled = true
                        } else {
                            processSessionRecordingConfig(it.sessionRecording)
                            sessionRecordingRemotelyDisabled = it.sessionRecording == false
                        }
                        processSurveys(it.surveys)
                        processErrorTrackingConfig(it.errorTracking)
                        processCapturePerformanceConfig(it.capturePerformance)
                        newlyRegisterablePushAppIds = processPushConfig(it.push)

                        val hasFlags = it.hasFeatureFlags ?: false

                        if (hasFlags) {
                            if (config.preloadFeatureFlags) {
                                if (distinctId.isNotBlank()) {
                                    shouldLoadFeatureFlags = true
                                } else {
                                    config.logger.log("Feature flags not loaded, distinctId is invalid: $distinctId")
                                }
                            }
                        } else {
                            // clear cache since there are no active flags on the server side
                            synchronized(featureFlagsLock) {
                                // we didn't call the API but we should there are no active flags
                                // because remote config API returned hasFeatureFlags=false
                                isFeatureFlagsLoaded = true
                                clearFlags()
                                // No /flags response arrived (hasFeatureFlags is from /config), so
                                // re-apply the bootstrap snapshot; $used_bootstrap_value stays true.
                                applyBootstrapSnapshotLocked()
                            }
                        }
                    }

                    // Load flags and run the callbacks outside remoteConfigLock: the callbacks call back
                    // into PostHog, which takes setupLock, while optIn() holds setupLock and reads surveys
                    // under remoteConfigLock. Holding both here in the opposite order deadlocks.
                    if (shouldLoadFeatureFlags) {
                        // do not process session replay from flags API
                        // since its already cached via the remote config API
                        // do not notify onRemoteConfigLoaded since loadRemoteConfig does it
                        executeFeatureFlags(
                            distinctId,
                            anonymousId,
                            groups,
                            internalOnFeatureFlags = internalOnFeatureFlags,
                            onFeatureFlags = onFeatureFlags,
                            requestGeneration = requestGeneration,
                            notifyRemoteConfigLoaded = false,
                        )
                    } else if (it.hasFeatureFlags != true || config.preloadFeatureFlags) {
                        runOnFeatureFlagsCallbacks(
                            internalOnFeatureFlags = internalOnFeatureFlags,
                            onFeatureFlags = onFeatureFlags,
                            // the project has flags, but the distinctId was invalid so none were loaded
                            errorsLoading = it.hasFeatureFlags == true,
                        )
                    }

                    if (featureFlagsGeneration == requestGeneration) {
                        synchronized(remoteConfigRetryLock) {
                            remoteConfigLoadedSinceSetup = true
                            remoteConfigRetryPending = false
                        }
                        remoteConfigHasFetched.set(true)
                        shouldNotifyRemoteConfigLoaded = true
                    } else {
                        // A reset() during this load re-armed the gate for the new identity, whose own reload
                        // resolves it; keep /config pending so its settings still reach the integrations.
                        markRemoteConfigFailed()
                    }
                } ?: run {
                    runOnFeatureFlagsCallbacks(
                        internalOnFeatureFlags = internalOnFeatureFlags,
                        onFeatureFlags = onFeatureFlags,
                        errorsLoading = true,
                    )
                    resolveFailedRemoteConfig(requestGeneration)
                }

                if (shouldNotifyRemoteConfigLoaded) {
                    notifyRemoteConfigResolved()
                }
            } catch (e: Throwable) {
                runOnFeatureFlagsCallbacks(
                    internalOnFeatureFlags = internalOnFeatureFlags,
                    onFeatureFlags = onFeatureFlags,
                    errorsLoading = true,
                )
                config.logger.log("Loading remote config failed: $e")
                resolveFailedRemoteConfig(requestGeneration)
            } finally {
                isLoadingRemoteConfig.set(false)
            }
        }
    }

    private fun clearSurveys() {
        hasSurveys = false
        config.cachePreferences?.remove(SURVEYS)
        surveys = null
    }

    private fun processSurveys(surveys: Any?) {
        if (!config.surveys) {
            // if surveys is disabled, we clear the surveys
            clearSurveys()
            return
        }

        when (surveys) {
            is Boolean -> {
                // If surveys is a boolean, it's always false
                clearSurveys()
            }

            is Collection<*> -> {
                val surveysData = surveys as? List<*>

                if (surveysData.isNullOrEmpty()) {
                    clearSurveys()
                    return
                }

                try {
                    val deserialized = config.serializer.deserializeList<Survey>(surveysData)
                    if (deserialized.isNullOrEmpty()) {
                        clearSurveys()
                        return
                    }

                    this.surveys = deserialized
                    hasSurveys = true
                    config.cachePreferences?.setValue(SURVEYS, surveysData)
                } catch (e: Throwable) {
                    clearSurveys()
                    config.logger.log("Error deserializing surveys: $e")
                }
            }

            else -> {
                clearSurveys()
            }
        }
    }

    /**
     * Parses a sample rate value which may come as a String decimal (from the API)
     * or as a Number (from cache). Returns null if the value is absent, unparseable,
     * or outside the valid range of 0.0 to 1.0.
     */
    private fun parseSampleRate(raw: Any?): Double? {
        val value =
            when (raw) {
                is String -> raw.toDoubleOrNull()
                is Number -> raw.toDouble()
                else -> null
            }
        if (value != null && (value !in 0.0..1.0)) {
            config.logger.log("Sample rate must be between 0.0 and 1.0, got $value. Ignoring.")
            return null
        }
        return value
    }

    /**
     * Parses event triggers from the raw value which come as a List<String> (from the API or cache).
     * Returns null if the value is absent or empty.
     */
    private fun parseEventTriggers(eventTriggers: Any?): Set<String>? {
        @Suppress("UNCHECKED_CAST")
        val triggers = (eventTriggers as? List<String>) ?: return null
        return triggers.takeIf { it.isNotEmpty() }?.toSet()
    }

    /**
     * Parses and validates a minimum duration value which may come as a Number (from the API JSON)
     * or from cached storage. Returns null if the value is absent, unparseable, or negative.
     * The value is expected to be in milliseconds.
     */
    private fun parseMinimumDurationMs(raw: Any?): Long? {
        val milliseconds: Long? =
            when (raw) {
                is Number -> raw.toLong()
                is String -> raw.toLongOrNull()
                else -> null
            }
        if (milliseconds != null && milliseconds < 0) {
            config.logger.log("Remote config minimumDurationMilliseconds must be non-negative, got $milliseconds. Ignoring.")
            return null
        }
        return milliseconds
    }

    private fun applyTriggerGroupsConfig(
        sessionRecording: Map<String, Any?>,
        // False for a config that was read again from the cache: the groups are the ones already checked.
        groupsLoaded: Boolean,
    ): PostHogTriggerGroupsConfig? {
        val parsed =
            parseTriggerGroupsConfig(sessionRecording) { message ->
                config.logger.log(message)
            }
        // Push the groups before publishing them: a reader that sees v2 in effect must not evaluate
        // an evaluator that still holds no or stale groups.
        if (parsed != null) {
            triggerGroupsEvaluator.onConfig(parsed.groups)
            if (groupsLoaded) {
                triggerGroupsEvaluator.onGroupsLoaded()
            }
        }
        sessionRecordingTriggerGroups = parsed
        return parsed
    }

    private fun linkedFlagFreeConfig(
        sessionRecording: Map<String, Any?>,
        triggerGroups: PostHogTriggerGroupsConfig?,
    ): Map<String, Any?> = if (triggerGroups != null) sessionRecording - "linkedFlag" else sessionRecording

    // Restores the full recording config from cache (survives reset), re-evaluated against current flags.
    // recordingConfig is read from the cache by the caller (off featureFlagsLock, since that read can
    // hit disk); this only re-evaluates it in memory, so it is safe to call while holding the lock.
    private fun reevaluateSessionReplayFromCachedConfig(recordingConfig: Any?) {
        if (recordingConfig == null) {
            config.logger.log("No cached session replay config to re-evaluate; replay stays disabled.")
            return
        }
        processSessionRecordingConfig(recordingConfig, persist = false)
    }

    private fun parseMobileMasking(masking: Any?) {
        val mobile = (masking as? Map<*, *>)?.get("mobile") as? Map<*, *>
        sessionRecordingMaskAllText = mobile?.get("maskAllText") == true
        sessionRecordingMaskAllImages = mobile?.get("maskAllImages") == true
    }

    private fun parseNetworkPayloadCapture(networkPayloadCapture: Any?) {
        val payloadCapture = networkPayloadCapture as? Map<*, *>
        updateNetworkCapture(
            headers = payloadCapture?.get("recordHeaders") == true,
            body = payloadCapture?.get("recordBody") == true,
        )
    }

    private fun updateNetworkCapture(
        timing: Boolean? = null,
        headers: Boolean? = null,
        body: Boolean? = null,
    ) {
        synchronized(networkCaptureLock) {
            val headersWereOn = captureNetworkTiming && sessionRecordingNetworkHeaders
            val bodyWasOn = captureNetworkTiming && sessionRecordingNetworkBody
            timing?.let { captureNetworkTiming = it }
            headers?.let { sessionRecordingNetworkHeaders = it }
            body?.let { sessionRecordingNetworkBody = it }
            if (headersWereOn && !(captureNetworkTiming && sessionRecordingNetworkHeaders)) {
                networkHeadersDisableGeneration++
            }
            if (bodyWasOn && !(captureNetworkTiming && sessionRecordingNetworkBody)) {
                networkBodyDisableGeneration++
            }
        }
    }

    private fun applySessionRecordingSettings(sessionRecording: Map<String, Any?>) {
        // keeps the value from config.sessionReplay since having sessionRecording
        // means its enabled on the project settings, but its only enabled
        // when local config.sessionReplay is also enabled
        config.snapshotEndpoint = sessionRecording["endpoint"] as? String
            ?: config.snapshotEndpoint
        consoleLogRecordingEnabled = sessionRecording["consoleLogRecordingEnabled"] as? Boolean ?: false
        sessionRecordingSampleRate = parseSampleRate(sessionRecording["sampleRate"])
        sessionRecordingEventTriggers = parseEventTriggers(sessionRecording["eventTriggers"])
        sessionRecordingMinimumDurationMs = parseMinimumDurationMs(sessionRecording["minimumDurationMilliseconds"])
        parseMobileMasking(sessionRecording["masking"])
        parseNetworkPayloadCapture(sessionRecording["networkPayloadCapture"])
    }

    private fun processSessionRecordingConfig(
        sessionRecording: Any?,
        // persist=true writes the config to the cache (the /config path); false only evaluates it
        // in-memory (the /flags re-arm path, which just read it from that same cache).
        persist: Boolean = true,
    ) {
        when (sessionRecording) {
            is Boolean -> {
                // if sessionRecording is a Boolean, its always disabled
                // so we don't enable sessionReplayFlagActive here
                synchronized(featureFlagsLock) {
                    sessionReplayFlagActive = false
                    sessionReplayLinkedFlagConfigured = false
                }
                consoleLogRecordingEnabled = false
                sessionRecordingTriggerGroups = null
                parseNetworkPayloadCapture(null)

                if (persist) {
                    config.cachePreferences?.remove(SESSION_REPLAY)
                }
            }

            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (sessionRecording as? Map<String, Any?>)?.let {
                    val triggerGroups = applyTriggerGroupsConfig(it, groupsLoaded = persist)
                    val decisionConfig = linkedFlagFreeConfig(it, triggerGroups)

                    // The decision, the flags it reads, and both fields under featureFlagsLock so
                    // sessionReplayLinkedFlagSnapshot() never observes a torn pair. The /flags re-arm
                    // path already holds it (reentrant); the /config path holds only remoteConfigLock,
                    // so this is load-bearing there.
                    synchronized(featureFlagsLock) {
                        sessionReplayLinkedFlagConfigured = decisionConfig["linkedFlag"] != null
                        sessionReplayFlagActive = isRecordingActive(this.featureFlags ?: mapOf(), decisionConfig)
                    }

                    applySessionRecordingSettings(it)

                    if (persist) {
                        config.cachePreferences?.setValue(SESSION_REPLAY, normalizeTriggerGroupNullSampleRates(it))
                    }
                }
            }
            else -> {
                parseNetworkPayloadCapture(null)
                if (persist) {
                    config.cachePreferences?.remove(SESSION_REPLAY)
                }
            }
        }
    }

    private fun processErrorTrackingConfig(
        errorTracking: Any?,
        persist: Boolean = true,
    ) {
        when (errorTracking) {
            is Boolean -> {
                // A Boolean errorTracking means disabled; cache that stance so a future launch
                // skips the default first-launch install before /config responds. Persisted only
                // when actually disabled.
                autoCaptureExceptions = false
                autoCaptureExceptionsSetting = false
                if (persist && !errorTracking) {
                    config.cachePreferences?.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to false))
                }
            }
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (errorTracking as? Map<String, Any>)?.let {
                    val autocaptureExceptions = it["autocaptureExceptions"]
                    autoCaptureExceptions = autocaptureExceptions as? Boolean ?: false
                    autoCaptureExceptionsSetting = autoCaptureExceptions
                    if (persist) {
                        config.cachePreferences?.setValue(ERROR_TRACKING, it)
                    }
                }
            }
            else -> {
                // do nothing
            }
        }
    }

    private fun preloadErrorTrackingConfig() {
        synchronized(remoteConfigLock) {
            config.cachePreferences?.let { preferences ->
                @Suppress("UNCHECKED_CAST")
                val errorTracking = preferences.getValue(ERROR_TRACKING) as? Map<String, Any>
                if (errorTracking != null) {
                    errorTrackingConfigCached = true
                    val autocaptureExceptions = errorTracking["autocaptureExceptions"]
                    autoCaptureExceptions = autocaptureExceptions as? Boolean ?: false
                    autoCaptureExceptionsSetting = autoCaptureExceptions
                }
            }
        }
    }

    // Restores error tracking config from cache (survives reset); re-armed on a /flags reload.
    // errorTracking is read from the cache by the caller (off featureFlagsLock, since that read can
    // hit disk); this only re-evaluates it in memory.
    private fun reevaluateErrorTrackingFromCachedConfig(errorTracking: Any?) {
        if (errorTracking == null) {
            config.logger.log("No cached error tracking config to re-evaluate; autocapture stays disabled.")
            return
        }
        processErrorTrackingConfig(errorTracking, persist = false)
    }

    private fun isNetworkTimingOn(capturePerformance: Any?): Boolean =
        when (capturePerformance) {
            is Boolean -> capturePerformance
            is Map<*, *> -> capturePerformance["network_timing"] == true
            else -> false
        }

    private fun processCapturePerformanceConfig(capturePerformance: Any?) {
        updateNetworkCapture(timing = isNetworkTimingOn(capturePerformance))
        // A missing cache entry reads as off, so dropping an invalid value keeps it off after a relaunch.
        when (capturePerformance) {
            is Boolean, is Map<*, *> -> config.cachePreferences?.setValue(CAPTURE_PERFORMANCE, capturePerformance)
            else -> config.cachePreferences?.remove(CAPTURE_PERFORMANCE)
        }
    }

    private fun preloadCapturePerformanceConfig() {
        synchronized(remoteConfigLock) {
            updateNetworkCapture(timing = isNetworkTimingOn(config.cachePreferences?.getValue(CAPTURE_PERFORMANCE)))
        }
    }

    /**
     * Parses the `push` slice and returns the app_ids that became registerable since the last time
     * we looked, so the push manager can re-register a device that was stuck.
     *
     * A missing key clears the cache rather than keeping it: a server that stops sending the key is
     * treated as one that never sent it, which means "attempt the registration" and never silently
     * withholds a device from a project that has push.
     */
    private fun processPushConfig(
        push: Any?,
        persist: Boolean = true,
    ): Set<String> {
        // Absent for the comparison means the empty set, not unknown. The first launch that ever sees
        // the key therefore treats every configured app_id as new, which re-registers a device that
        // recorded a success while its project had no integration. That costs one request per device,
        // once, and it is the only way to reach a device whose project was configured before it
        // updated to an SDK that reads this key.
        val previous = pushAppIds?.toSet() ?: emptySet()

        val appIds =
            when (push) {
                is Map<*, *> -> (push["appIds"] as? List<*>)?.mapNotNull { it as? String }
                else -> null
            }

        pushAppIds = appIds
        val currentSet = appIds?.toSet().orEmpty()
        // Keep ids the push manager hasn't drained yet: a /config retry after reset() sees no transition
        // against the in-memory list, but those ids still need the marker cleared before the cache advances.
        val newlyRegisterable = (currentSet - previous) + (newlyRegisterablePushAppIds intersect currentSet)

        // When an app_id becomes registerable, the cached list must not advance until the delivered
        // marker is durably cleared. Otherwise a crash in that window leaves the next launch preloading
        // the new list, no longer detecting the transition, with a stale marker that permanently
        // suppresses registration. Defer the write to persistPushConfigCache(), called once the manager
        // has cleared the marker. With no transition there is nothing to clear, so persist immediately.
        if (persist && newlyRegisterable.isEmpty()) {
            writePushConfigCache(appIds)
        }

        return newlyRegisterable
    }

    private fun writePushConfigCache(appIds: List<String>?) {
        if (appIds != null) {
            config.cachePreferences?.setValue(PUSH, mapOf("appIds" to appIds))
        } else {
            config.cachePreferences?.remove(PUSH)
        }
    }

    /**
     * Advances the on-disk push app_id cache to the current in-memory list. Called by the push manager
     * once it has durably cleared the delivered marker for a transition, so a crash between the two can
     * never strand a device on a stale marker.
     */
    public fun persistPushConfigCache() {
        synchronized(remoteConfigLock) {
            writePushConfigCache(pushAppIds)
        }
    }

    private fun preloadPushConfig() {
        synchronized(remoteConfigLock) {
            config.cachePreferences?.let { preferences ->
                val push = preferences.getValue(PUSH) as? Map<*, *>
                if (push != null) {
                    pushAppIds = (push["appIds"] as? List<*>)?.mapNotNull { it as? String }
                }
            }
        }
    }

    /**
     * The app_ids this project accepts push registrations for, or null when no server has told us.
     * Null is not the empty list: it means attempt the registration.
     */
    public fun getPushAppIds(): List<String>? = pushAppIds

    /**
     * app_ids that became registerable on the most recent /config read, cleared by reading them.
     * Draining rather than peeking keeps a device from re-registering on every subsequent load.
     */
    public fun consumeNewlyRegisterablePushAppIds(): Set<String> {
        val newlyRegisterable = newlyRegisterablePushAppIds
        newlyRegisterablePushAppIds = emptySet()
        return newlyRegisterable
    }

    /**
     * Returns whether autocapture of exceptions is enabled.
     * Both remote config (errorTracking.autocaptureExceptions) AND local config
     * (PostHogConfig.errorTrackingConfig.autoCapture) must be enabled.
     */
    public fun isAutocaptureExceptionsEnabled(): Boolean = autoCaptureExceptions && config.errorTrackingConfig.autoCapture

    /**
     * Returns whether native (NDK) crash capture is enabled.
     * Both remote config (errorTracking.autocaptureExceptions) AND local config
     * (PostHogConfig.errorTrackingConfig.captureNativeCrashes) must be enabled.
     */
    public fun isNativeCrashCaptureEnabled(): Boolean = autoCaptureExceptions && config.errorTrackingConfig.captureNativeCrashes

    /**
     * The project's exception autocapture setting (errorTracking.autocaptureExceptions), regardless of local
     * config: null until a cached or live config is applied. Project config, so `reset()` keeps it.
     */
    public fun autocaptureExceptionsSetting(): Boolean? = autoCaptureExceptionsSetting

    /**
     * Whether a disk-cached error tracking config was present at SDK startup, before any live
     * `/config` fetch. Together with [hasRemoteConfigFetched] this tells the error-tracking
     * integration whether the server's autocapture stance is already known: when neither is true
     * (first launch, no cache) the integration installs by default so a crash in that first-launch
     * window — before `/flags` responds — isn't silently missed; a cached-or-fetched config that
     * disables autocapture blocks (or removes) it.
     */
    public fun hasCachedErrorTrackingConfig(): Boolean = errorTrackingConfigCached

    /**
     * Returns whether console log recording is enabled remotely.
     * Both remote config (sessionRecording.consoleLogRecordingEnabled) AND local config must be enabled.
     * The local config is platform-specific (e.g., PostHogAndroidConfig.sessionReplayConfig.captureLogcat).
     * This method only checks the remote side; callers should AND with their local config.
     */
    public fun isConsoleLogRecordingEnabled(): Boolean = consoleLogRecordingEnabled

    /**
     * Returns whether network timing capture is enabled.
     * Off until a remote config, cached or new, is loaded.
     * Both remote config (capturePerformance: true or capturePerformance.network_timing: true) AND local config must be enabled.
     * The local config is on PostHogOkHttpInterceptor.captureNetworkTelemetry.
     * This method only checks the remote side; callers should AND with their local config.
     */
    public fun isCaptureNetworkTimingEnabled(): Boolean = captureNetworkTiming

    /**
     * Returns whether network header capture is enabled remotely for session replay.
     * Off until a remote config, cached or new, enables `sessionRecording.networkPayloadCapture.recordHeaders`.
     * Both remote config AND local `PostHogSessionReplayConfig.captureNetworkHeaders` must be enabled.
     * This method only checks the remote side; callers should AND with their local config.
     */
    public fun isSessionRecordingNetworkHeadersEnabled(): Boolean = sessionRecordingNetworkHeaders

    /**
     * Returns whether network body capture is enabled remotely for session replay.
     * Off until a remote config, cached or new, enables `sessionRecording.networkPayloadCapture.recordBody`.
     * Both remote config AND local `PostHogSessionReplayConfig.captureNetworkBodies` must be enabled.
     * This method only checks the remote side; callers should AND with their local config.
     */
    public fun isSessionRecordingNetworkBodyEnabled(): Boolean = sessionRecordingNetworkBody

    private fun executeFeatureFlags(
        distinctId: String,
        anonymousId: String?,
        groups: Map<String, String>?,
        internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)?,
        onFeatureFlags: PostHogFeatureFlagsCallback?,
        requestGeneration: Int,
        notifyRemoteConfigLoaded: Boolean = true,
    ) {
        if (config.networkStatus?.isConnected() == false) {
            config.logger.log("Network isn't connected.")
            runOnFeatureFlagsCallbacks(
                internalOnFeatureFlags = internalOnFeatureFlags,
                onFeatureFlags = onFeatureFlags,
                errorsLoading = true,
            )
            if (notifyRemoteConfigLoaded && !remoteConfigHasFetched.get() && featureFlagsGeneration == requestGeneration) {
                notifyRemoteConfigResolved()
            }
            return
        }

        // Claiming the in-flight slot and queuing behind it must happen under one lock, or a reload can
        // observe "already loading" after the in-flight request has drained, and strand itself.
        val queued: Boolean
        var superseded: PendingFeatureFlagsRequest? = null
        synchronized(pendingFeatureFlagsLock) {
            queued = isLoadingFeatureFlags
            isLoadingFeatureFlags = true
            val displaced = pendingFeatureFlagsRequest
            if (queued && displaced != null && displaced.generation > requestGeneration) {
                // Only a multi-threaded executor can deliver a pre-reset request after a post-reset one;
                // it must not replace the newer reload, and its callers get an error like a skipped request.
                superseded =
                    PendingFeatureFlagsRequest(
                        distinctId = distinctId,
                        anonymousId = anonymousId,
                        groups = groups,
                        internalOnFeatureFlags = listOfNotNull(internalOnFeatureFlags),
                        onFeatureFlags = listOfNotNull(onFeatureFlags),
                        generation = requestGeneration,
                    )
            } else if (queued) {
                // Newest parameters win; displaced callers' callbacks are carried over so none is
                // lost. The internal callback can repeat here, so it must stay idempotent. Callbacks of
                // a displaced request from another generation are not carried onto this one.
                val carried = displaced?.takeIf { it.generation == requestGeneration }
                superseded = displaced?.takeIf { it.generation != requestGeneration }
                pendingFeatureFlagsRequest =
                    PendingFeatureFlagsRequest(
                        distinctId = distinctId,
                        anonymousId = anonymousId,
                        groups = groups,
                        // distinct(): the SDK's own listeners are singleton instances reused across reloads,
                        // so appending each queued reload would fire them once per coalesced reload
                        // instead of once per response.
                        internalOnFeatureFlags =
                            (carried?.internalOnFeatureFlags.orEmpty() + listOfNotNull(internalOnFeatureFlags))
                                .distinct(),
                        onFeatureFlags =
                            (carried?.onFeatureFlags.orEmpty() + listOfNotNull(onFeatureFlags)).distinct(),
                        generation = requestGeneration,
                    )
            }
        }
        if (queued) {
            // Queuing rather than dropping keeps identify()'s $anon_distinct_id request alive
            config.logger.log("Feature flags are being loaded already, queuing reload.")
            superseded?.let { request ->
                runOnFeatureFlagsCallbacks(
                    internalOnFeatureFlags = request.internalOnFeatureFlags.asSingleCallback(),
                    onFeatureFlags = request.onFeatureFlags.asSingleCallback(),
                    errorsLoading = true,
                )
            }
            return
        }

        var errorsLoading = true
        var stale = false
        try {
            // Only callbacks and the in-flight release run for a request that predates a reset().
            if (featureFlagsGeneration != requestGeneration) {
                config.logger.log("Skipping a feature flags request made before reset.")
                return
            }
            val deviceId = config.cachePreferences?.getValue(DEVICE_ID) as? String

            val response =
                api.flags(
                    distinctId,
                    anonymousId = anonymousId,
                    deviceId = deviceId,
                    groups = groups,
                    personProperties = getPersonPropertiesForFlags(),
                    groupProperties = getGroupPropertiesForFlags(),
                )

            var quotaLimited = false
            response?.let {
                // Read the cached /config values before taking featureFlagsLock: getValue can be slow
                // (per-read deserialization of stringified configs, contention on the preferences lock
                // with a serializing writer, or custom PostHogPreferences implementations that do real
                // I/O), and holding the lock across that read blocks a concurrent reset()/clear() on
                // the main thread long enough to ANR. The in-memory re-evaluation below still runs
                // under the lock, so its read of featureFlags stays consistent with the flag-map
                // updates.
                val cachedSessionReplay = config.cachePreferences?.getValue(SESSION_REPLAY)
                val cachedErrorTracking = config.cachePreferences?.getValue(ERROR_TRACKING)
                synchronized(featureFlagsLock) {
                    if (requestGeneration != featureFlagsGeneration) {
                        stale = true
                        return@synchronized
                    }
                    if (it.quotaLimited?.contains("feature_flags") == true) {
                        config.logger.log(
                            """Feature flags are quota limited, flags could not be updated.
                                    Learn more about billing limits at https://posthog.com/docs/billing/limits-alerts""",
                        )
                        // Flags are quota limited, but session replay / error tracking config come
                        // from /config (not flags), so still re-arm them from the cache against the
                        // flags we already have, instead of leaving them disabled.
                        reevaluateSessionReplayFromCachedConfig(cachedSessionReplay)
                        reevaluateErrorTrackingFromCachedConfig(cachedErrorTracking)
                        // The server responded and the cached config was re-armed, so this resolves the
                        // remote config for the current identity — mark fetched + notify (outside the
                        // lock) so the replay buffer-and-decide gate disarms instead of staying stuck.
                        quotaLimited = true
                        // like posthog-ios, a quota-limited response counts as loaded with the cached flags
                        errorsLoading = false
                        return@let
                    }

                    val normalizedResponse = normalizeFlagsResponse(it)
                    errorsWhileComputingFlags = normalizedResponse.errorsWhileComputingFlags

                    // A response without the gate (legacy shape or ungated team) disables it,
                    // so full events resume as soon as the server stops sending the field.
                    minimalFlagCalledEvents = it.minimalFlagCalledEvents == true

                    if (normalizedResponse.errorsWhileComputingFlags) {
                        // Partial/errored response: merge into the existing served flags (which may be
                        // the bootstrap snapshot) so un-recomputed values, including bootstrapped ones,
                        // are preserved. Filter out flags that failed evaluation.
                        val responseFlags = normalizedResponse.flags
                        if (responseFlags != null) {
                            // V4 response: filter out failed flags using the 'failed' field
                            val successfulFlags = responseFlags.filterValues { flag -> flag.failed != true }
                            val successfulKeys = successfulFlags.keys

                            // Keep failed details only when no served value supplies a successful fallback.
                            val diagnosticFlags =
                                responseFlags.filter { (key, flag) ->
                                    flag.failed != true || this.featureFlags?.containsKey(key) != true
                                }
                            this.flags = (this.flags ?: mapOf()) + diagnosticFlags

                            val newFeatureFlags =
                                normalizedResponse.featureFlags?.filterKeys { it in successfulKeys } ?: mapOf()
                            this.featureFlags = (this.featureFlags ?: mapOf()) + newFeatureFlags

                            val normalizedPayloads = normalizePayloads(normalizedResponse.featureFlagPayloads)
                            this.featureFlagPayloads =
                                (this.featureFlagPayloads ?: mapOf()) + normalizedPayloads.filterKeys { it in successfulKeys }

                            serverEvaluatedFlagKeys = serverEvaluatedFlagKeys + successfulKeys
                            serverEvaluatedPayloadKeys =
                                serverEvaluatedPayloadKeys + normalizedPayloads.keys.filter { it in successfulKeys }
                        } else {
                            // Legacy successes replace earlier detailed attribution for these keys only.
                            val newFeatureFlags = normalizedResponse.featureFlags.orEmpty()
                            this.flags = this.flags?.filterKeys { it !in newFeatureFlags }
                            this.featureFlags = (this.featureFlags ?: mapOf()) + newFeatureFlags

                            val normalizedPayloads = normalizePayloads(normalizedResponse.featureFlagPayloads)
                            this.featureFlagPayloads =
                                (this.featureFlagPayloads ?: mapOf()) + normalizedPayloads

                            serverEvaluatedFlagKeys =
                                serverEvaluatedFlagKeys + (normalizedResponse.featureFlags?.keys ?: emptySet())
                            serverEvaluatedPayloadKeys = serverEvaluatedPayloadKeys + normalizedPayloads.keys
                        }
                    } else {
                        // Complete response: replace served flags and payloads entirely so
                        // bootstrapped-only keys and stale bootstrapped payloads are dropped (spec).
                        this.flags = normalizedResponse.flags
                        this.featureFlags = normalizedResponse.featureFlags
                        val normalizedPayloads = normalizePayloads(normalizedResponse.featureFlagPayloads)
                        this.featureFlagPayloads = normalizedPayloads

                        serverEvaluatedFlagKeys =
                            serverEvaluatedFlagKeys + (normalizedResponse.featureFlags?.keys ?: emptySet())
                        serverEvaluatedPayloadKeys = serverEvaluatedPayloadKeys + normalizedPayloads.keys
                    }

                    // /flags carries flag evaluations only; session recording config comes from
                    // /config. Re-arm from the cached config, re-evaluated against the new flags.
                    reevaluateSessionReplayFromCachedConfig(cachedSessionReplay)

                    // TODO: surveys depends on remoteConfig for now
                    // otherwise surveysHandler?.onSurveysLoaded will be called multiple times
                    // processSurveys(it.surveys)

                    // error tracking config comes from /config, not /flags;
                    // re-arm from the cached config like session replay above.
                    reevaluateErrorTrackingFromCachedConfig(cachedErrorTracking)

                    // Under the same lock that wrote the flags, so a racing cache load (which
                    // re-checks this flag under featureFlagsLock) can't overwrite them afterwards.
                    isFeatureFlagsLoaded = true
                    flagsLoadedFromRemote = true
                }
                if (stale) {
                    config.logger.log("Dropping a feature flags response requested before reset.")
                    return@let
                }
                config.cachePreferences?.let { preferences ->
                    val flags = this.flags ?: mapOf()
                    preferences.setValue(FLAGS, flags)

                    // Bootstrap is a first-session-only base layer: only persist keys the server
                    // actually evaluated, or a partial /flags merge would leak bootstrap-only keys into
                    // the durable cache and a later launch (bootstrap dropped, no reset()) would serve
                    // them as genuine remote flags. Filtering by provenance rather than value inequality
                    // keeps a server-confirmed key whose value happens to equal its bootstrap value;
                    // with no bootstrap this session the map is persisted whole.
                    val featureFlags = this.featureFlags ?: mapOf()
                    val serverFeatureFlags =
                        if (bootstrappedFlags.isEmpty()) {
                            featureFlags
                        } else {
                            featureFlags.filterKeys { it in serverEvaluatedFlagKeys }
                        }
                    preferences.setValue(FEATURE_FLAGS, serverFeatureFlags)

                    val payloads = this.featureFlagPayloads ?: mapOf()
                    val serverPayloads =
                        if (bootstrappedPayloads.isEmpty()) {
                            payloads
                        } else {
                            payloads.filterKeys { it in serverEvaluatedPayloadKeys }
                        }
                    preferences.setValue(FEATURE_FLAGS_PAYLOAD, serverPayloads)

                    if (this.errorsWhileComputingFlags) {
                        preferences.setValue(ERRORS_WHILE_COMPUTING_FLAGS, true)
                    } else {
                        preferences.remove(ERRORS_WHILE_COMPUTING_FLAGS)
                    }

                    // Persist the gate alongside the cached flags so it survives restarts;
                    // an absent cache entry means full events (fail-safe).
                    if (this.minimalFlagCalledEvents) {
                        preferences.setValue(MINIMAL_FLAG_CALLED_EVENTS, true)
                    } else {
                        preferences.remove(MINIMAL_FLAG_CALLED_EVENTS)
                    }

                    // The writes run outside featureFlagsLock, so a reset() during them may already have
                    // cleared the cache; undo them, and drop whatever a flag read hydrated from them meanwhile.
                    synchronized(featureFlagsLock) {
                        if (requestGeneration != featureFlagsGeneration) {
                            clearFlags()
                            isFeatureFlagsLoaded = false
                            stale = true
                        }
                    }
                }
                if (stale) {
                    config.logger.log("Dropping a feature flags response requested before reset.")
                    return@let
                }
                errorsLoading = false

                if (notifyRemoteConfigLoaded) {
                    // The flags path also resolves the remote config for the current identity (it's
                    // how reset()/identify and a preloadFeatureFlags-only setup re-arm it after
                    // clear()), so mark it fetched here too — not only on the /config path.
                    remoteConfigHasFetched.set(true)
                    notifyRemoteConfigResolved()
                }
            } ?: run {
                stale =
                    synchronized(featureFlagsLock) {
                        (requestGeneration != featureFlagsGeneration).also { isStale ->
                            if (!isStale) isFeatureFlagsLoaded = false
                        }
                    }
                if (!stale && notifyRemoteConfigLoaded && !remoteConfigHasFetched.get()) {
                    notifyRemoteConfigResolved()
                }
            }

            if (quotaLimited) {
                if (notifyRemoteConfigLoaded) {
                    remoteConfigHasFetched.set(true)
                    notifyRemoteConfigResolved()
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Loading feature flags failed: $e")
            if (notifyRemoteConfigLoaded && !remoteConfigHasFetched.get() && featureFlagsGeneration == requestGeneration) {
                notifyRemoteConfigResolved()
            }
        } finally {
            try {
                runOnFeatureFlagsCallbacks(
                    internalOnFeatureFlags = internalOnFeatureFlags,
                    onFeatureFlags = onFeatureFlags,
                    errorsLoading = errorsLoading,
                )
            } catch (ignored: Throwable) {
                // never skip the release below: leaving the claim set stops all future flag loads
            }

            // Check if there's a pending reload request and execute it
            val pendingRequest: PendingFeatureFlagsRequest?
            synchronized(pendingFeatureFlagsLock) {
                pendingRequest = pendingFeatureFlagsRequest
                pendingFeatureFlagsRequest = null
                isLoadingFeatureFlags = false
            }

            pendingRequest?.let { request ->
                config.logger.log("Executing pending feature flags reload.")
                executeFeatureFlags(
                    distinctId = request.distinctId,
                    anonymousId = request.anonymousId,
                    groups = request.groups,
                    internalOnFeatureFlags = request.internalOnFeatureFlags.asSingleCallback(),
                    onFeatureFlags = request.onFeatureFlags.asSingleCallback(),
                    requestGeneration = request.generation,
                )
            }
        }
    }

    public fun loadFeatureFlags(
        distinctId: String,
        anonymousId: String?,
        groups: Map<String, String>?,
        internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)? = null,
        onFeatureFlags: PostHogFeatureFlagsCallback? = null,
    ) {
        loadFeatureFlags(distinctId, anonymousId, groups, internalOnFeatureFlags, onFeatureFlags, featureFlagsGeneration)
    }

    /**
     * Takes a [requestGeneration] read with [currentFeatureFlagsGeneration] before the caller read the
     * identity, so a reset() between those reads marks the request stale.
     */
    internal fun loadFeatureFlags(
        distinctId: String,
        anonymousId: String?,
        groups: Map<String, String>?,
        internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)?,
        onFeatureFlags: PostHogFeatureFlagsCallback?,
        requestGeneration: Int,
    ) {
        executor.executeSafely {
            executeFeatureFlags(
                distinctId,
                anonymousId,
                groups,
                internalOnFeatureFlags = internalOnFeatureFlags,
                onFeatureFlags = onFeatureFlags,
                requestGeneration = requestGeneration,
            )
        }
    }

    private fun preloadSurveys() {
        synchronized(remoteConfigLock) {
            if (!config.surveys) {
                clearSurveys()
                return
            }

            try {
                @Suppress("UNCHECKED_CAST")
                val surveysData = config.cachePreferences?.getValue(SURVEYS) as? List<Map<String, Any>>?
                if (surveysData.isNullOrEmpty()) {
                    clearSurveys()
                    return
                }

                val surveys = config.serializer.deserializeList<Survey>(surveysData)
                if (surveys.isNullOrEmpty()) {
                    clearSurveys()
                    return
                }

                this.surveys = surveys
                hasSurveys = true
            } catch (e: Throwable) {
                config.logger.log("Error deserializing surveys: $e")
                clearSurveys()
            }
        }
    }

    private fun preloadSessionRecordingConfig() {
        synchronized(featureFlagsLock) {
            config.cachePreferences?.let { preferences ->
                @Suppress("UNCHECKED_CAST")
                val sessionRecording = preferences.getValue(SESSION_REPLAY) as? Map<String, Any?>

                if (sessionRecording != null) {
                    val triggerGroups = applyTriggerGroupsConfig(sessionRecording, groupsLoaded = true)
                    val decisionConfig = linkedFlagFreeConfig(sessionRecording, triggerGroups)

                    sessionReplayLinkedFlagConfigured = decisionConfig["linkedFlag"] != null
                    // Only a linked flag needs the cached flags, and the flag details can be large: skip
                    // reading them on the setup thread otherwise.
                    sessionReplayFlagActive =
                        if (sessionReplayLinkedFlagConfigured) {
                            @Suppress("UNCHECKED_CAST")
                            val flags = preferences.getValue(FEATURE_FLAGS) as? Map<String, Any>
                            val details = preferences.getValue(FLAGS) as? Map<*, *>
                            val successfulFlags = flags?.filterKeys { !isFailedFlag(details?.get(it)) }.orEmpty()
                            isRecordingActive(successfulFlags, decisionConfig)
                        } else {
                            true
                        }

                    applySessionRecordingSettings(sessionRecording)
                }
            }
        }
    }

    private fun loadFeatureFlagsFromCache() {
        config.cachePreferences?.let { preferences ->
            // unreadable storage (e.g. Direct Boot) would read as empty: skip the reads and don't latch,
            // so a later read retries once it's readable
            if (!preferences.isAvailable()) {
                return
            }
            val generation = synchronized(featureFlagsLock) { featureFlagsGeneration }

            @Suppress("UNCHECKED_CAST")
            val flags =
                preferences.getValue(
                    FLAGS,
                    mapOf<String, Any>(),
                ) as? Map<String, Any> ?: mapOf()

            // absent stays null ("not loaded"), unlike a persisted empty map ("the server has no flags")
            @Suppress("UNCHECKED_CAST")
            val featureFlags = preferences.getValue(FEATURE_FLAGS) as? Map<String, Any>

            @Suppress("UNCHECKED_CAST")
            val cachedPayloads =
                preferences.getValue(
                    FEATURE_FLAGS_PAYLOAD,
                    mapOf<String, Any?>(),
                ) as? Map<String, Any?> ?: mapOf()
            val payloads = withPayloadsFromCachedFlags(cachedPayloads, flags)

            val cachedRequestId = preferences.getValue(FEATURE_FLAG_REQUEST_ID) as? String
            val cachedEvaluatedAt = preferences.getValue(FEATURE_FLAG_EVALUATED_AT) as? Long
            // Absent from the cache means full events (fail-safe).
            val cachedMinimalFlagCalledEvents = preferences.getValue(MINIMAL_FLAG_CALLED_EVENTS) as? Boolean ?: false

            val failedKeys = flags.filterValues { isFailedFlag(it) }.keys
            val cachedErrorsWhileComputingFlags = preferences.getValue(ERRORS_WHILE_COMPUTING_FLAGS) == true
            synchronized(featureFlagsLock) {
                if (generation != featureFlagsGeneration) {
                    return
                }
                // Re-check under the lock: a /flags response may have landed between the caller's
                // unlocked check and here, and stale cache values must not overwrite fresh flags.
                if (isFeatureFlagsLoaded) {
                    return
                }
                this.flags = flags
                this.featureFlags = featureFlags?.filterKeys { it !in failedKeys }
                this.featureFlagPayloads = payloads.filterKeys { it !in failedKeys }
                this.errorsWhileComputingFlags = cachedErrorsWhileComputingFlags
                this.requestId = cachedRequestId
                this.evaluatedAt = cachedEvaluatedAt
                this.minimalFlagCalledEvents = cachedMinimalFlagCalledEvents
                // Bootstrap is an initial snapshot that wins over persisted flags (spec precedence).
                applyBootstrapSnapshotLocked()
                isFeatureFlagsLoaded = true
            }
        }
    }

    // 3.x cached a malformed payload as its raw string, so after an upgrade the payload cache can hold
    // one. The cached flag details keep each payload as the server serialized it: decode those instead,
    // the same way a /flags response is decoded. Legacy caches without flag details are kept as they are.
    private fun withPayloadsFromCachedFlags(
        cachedPayloads: Map<String, Any?>,
        flags: Map<String, Any>,
    ): Map<String, Any?> {
        val serializedPayloads =
            flags.mapNotNull { (key, flag) ->
                when (flag) {
                    // Gson can hydrate retained failed records without the non-null metadata object.
                    is FeatureFlag -> flag.metadata?.let { key to it.payload }
                    is Map<*, *> -> (flag["metadata"] as? Map<*, *>)?.let { key to (it["payload"] as? String) }
                    else -> null
                }
            }.toMap()
        if (serializedPayloads.isEmpty()) {
            return cachedPayloads
        }
        val decoded =
            serializedPayloads.mapNotNull { (key, serialized) ->
                serialized?.let { decodePayload(key, it) }?.let { key to it }
            }.toMap()
        return cachedPayloads.filterKeys { it !in serializedPayloads } + decoded
    }

    private fun normalizePayloads(featureFlagPayloads: Map<String, Any?>?): Map<String, Any?> =
        (featureFlagPayloads ?: mapOf()).mapValues { (key, value) ->
            // payloads arrive as serialized JSON strings; other values are already decoded
            if (value is String) decodePayload(key, value) else value
        }

    // Strict JSON, so a malformed, empty or whitespace-only payload is no payload (null), never the raw string.
    private fun decodePayload(
        key: String,
        serialized: String,
    ): Any? =
        try {
            val reader = JsonReader(StringReader(serialized))
            val decoded = config.serializer.gson.getAdapter(Any::class.java).read(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw MalformedJsonException("Unexpected data after the JSON value")
            }
            decoded
        } catch (e: Throwable) {
            config.logger.log("Ignoring malformed payload for feature flag $key: $e")
            null
        }

    private fun normalizeFlagsResponse(flagsResponse: PostHogFlagsResponse): PostHogFlagsResponse {
        val flags = flagsResponse.flags
        if (flags != null) {
            // This is a v4 response. This means that `featureFlags` and `featureFlagPayloads`
            // are not populated. We need to populate them with the values from the flags property.
            val successfulFlags = flags.filterValues { it.failed != true }
            val newResponse =
                flagsResponse.copy(
                    featureFlags = successfulFlags.mapValues { (_, value) -> value.variant ?: value.enabled },
                    featureFlagPayloads = successfulFlags.mapValues { (_, value) -> value.metadata.payload },
                )
            synchronized(featureFlagsLock) {
                // Store the requestId in the cache.
                this.requestId = newResponse.requestId
                this.requestId?.let { requestId ->
                    config.cachePreferences?.setValue(FEATURE_FLAG_REQUEST_ID, requestId as Any)
                }
                // Store the evaluatedAt in the cache.
                this.evaluatedAt = newResponse.evaluatedAt
                this.evaluatedAt?.let { evaluatedAt ->
                    config.cachePreferences?.setValue(FEATURE_FLAG_EVALUATED_AT, evaluatedAt as Any)
                }
            }
            return newResponse
        }
        return flagsResponse
    }

    private fun loadFeatureFlagsFromCacheIfNeeded() {
        // after a remote load this session the in-memory flags are newest; a failed reload must not
        // hydrate over them, which would also reapply bootstrap
        if (!isFeatureFlagsLoaded && !flagsLoadedFromRemote) {
            loadFeatureFlagsFromCache()
        }
    }

    override fun getFeatureFlagResult(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): FeatureFlagResult? {
        loadFeatureFlagsFromCacheIfNeeded()

        synchronized(featureFlagsLock) {
            val value = featureFlags?.get(key) ?: return null
            val payload = featureFlagPayloads?.get(key)

            val (enabled, variant) =
                when (value) {
                    is Boolean -> value to null
                    is String -> value.isNotEmpty() to value
                    else -> return null
                }

            return FeatureFlagResult(key, enabled, variant, payload)
        }
    }

    public fun getFeatureFlag(
        key: String,
        defaultValue: Any? = null,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Any? {
        val result =
            getFeatureFlagResult(
                key,
                distinctId,
                groups,
                personProperties,
                groupProperties,
            )
        return result?.value ?: defaultValue
    }

    public fun getFeatureFlagPayload(
        key: String,
        defaultValue: Any? = null,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Any? {
        return getFeatureFlagResult(
            key,
            distinctId,
            groups,
            personProperties,
            groupProperties,
        )?.payload ?: defaultValue
    }

    override fun getFeatureFlags(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Map<String, Any>? {
        loadFeatureFlagsFromCacheIfNeeded()
        return getLoadedFeatureFlags()
    }

    // For the capture path, which must not open the flag cache file on the caller's thread: setup() loads
    // the cache on the remote config thread instead (preloadFeatureFlagsFromCache).
    internal fun getLoadedFeatureFlags(): Map<String, Any>? =
        synchronized(featureFlagsLock) {
            featureFlags?.toMap()
        }

    internal fun preloadFeatureFlagsFromCache() {
        try {
            loadFeatureFlagsFromCacheIfNeeded()
        } catch (e: Throwable) {
            try {
                config.logger.log("Loading the cached feature flags failed: $e")
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Returns the sorted keys of currently-active feature flags, or `null`
     * if flags haven't loaded. "Active" matches the events-side filter at
     * [com.posthog.PostHog.buildProperties]: boolean flags are active iff
     * `true`; non-boolean (multivariant) flags are always active.
     *
     * Faster than [getFeatureFlags] for callers that only need the key set
     * (e.g. log records) — filters inside the existing lock without copying
     * the value side of the map.
     */
    public fun getActiveFeatureFlagKeys(): List<String>? {
        val keys: MutableList<String> =
            synchronized(featureFlagsLock) {
                val flags = featureFlags ?: return null
                val acc = ArrayList<String>(flags.size)
                for ((key, value) in flags) {
                    val active = value as? Boolean ?: true
                    if (active) acc.add(key)
                }
                acc
            }
        keys.sort()
        return keys
    }

    public fun isSessionReplayFlagActive(): Boolean = sessionReplayFlagActive

    /**
     * Whether the session recording config has a `linkedFlag` entry ([configured]) and whether it
     * currently matches ([activated]), read together under one lock so a caller never observes one
     * field from an older config generation than the other.
     */
    public data class SessionReplayLinkedFlagSnapshot(val configured: Boolean, val activated: Boolean)

    public fun sessionReplayLinkedFlagSnapshot(): SessionReplayLinkedFlagSnapshot =
        synchronized(featureFlagsLock) {
            SessionReplayLinkedFlagSnapshot(
                configured = sessionReplayLinkedFlagConfigured,
                activated = sessionReplayFlagActive,
            )
        }

    /**
     * Whether the live remote config has been resolved (via /config or /flags) since setup or the
     * last [clear]. While this is false, [isSessionReplayFlagActive] still reflects the disk-cached
     * value, so the replay integration buffers snapshots until the server confirms the flag.
     */
    public fun hasRemoteConfigFetched(): Boolean = remoteConfigHasFetched.get()

    internal fun isSessionRecordingRemotelyDisabled(): Boolean = sessionRecordingRemotelyDisabled

    /**
     * Makes a sampling decision for session recording based on the sample rate
     * from remote config and the given session ID.
     *
     * If there is no sample rate configured (null), recording is always allowed.
     * While v2 trigger groups are in effect, their decision replaces the remote sample rate; the local
     * sample rate still applies on top of it.
     * The decision is deterministic based on the session ID hash, matching
     * the JS SDK's sampleOnProperty logic.
     *
     * @param sessionId the current session ID
     * @return true if this session should be recorded, false otherwise
     */
    public fun makeSamplingDecision(sessionId: String): Boolean {
        // A pending group defers the start in the integration instead.
        if (hasSessionRecordingTriggerGroups()) {
            val decision = decideTriggerGroups(sessionId)
            if (!decision.shouldRecord && !decision.hasPendingGroups) return false
        }

        // Local config takes precedence over remote config, and under v2 caps whatever the groups allow.
        // The per-group sampling replaces the remote rate; React Native samples the groups in JS, so only
        // its local rate still applies here.
        val localSampleRate = parseSampleRate(config.sampleRateProvider?.invoke())
        val remoteSampleRate = if (sessionRecordingTriggerGroups != null) null else sessionRecordingSampleRate
        val sampleRate = localSampleRate ?: remoteSampleRate ?: return true

        val shouldSample = sampleOnProperty(sessionId, sampleRate)

        if (!shouldSample) {
            config.logger.log(
                "Sample rate ($sampleRate) has determined that this sessionId ($sessionId) will not be sent to the server.",
            )
        }

        return shouldSample
    }

    /**
     * Returns the current session recording sample rate, or null if not set.
     */
    public fun getSessionRecordingSampleRate(): Double? = sessionRecordingSampleRate

    /**
     * True only when remote config sets sessionRecording.masking.mobile.maskAllText to true. A later
     * `sessionRecording: false` or mobile quota limit keeps it until the next sessionRecording config or app launch.
     */
    public fun isSessionRecordingMaskAllTextEnabled(): Boolean = sessionRecordingMaskAllText

    /**
     * True only when remote config sets sessionRecording.masking.mobile.maskAllImages to true. A later
     * `sessionRecording: false` or mobile quota limit keeps it until the next sessionRecording config or app launch.
     */
    public fun isSessionRecordingMaskAllImagesEnabled(): Boolean = sessionRecordingMaskAllImages

    /**
     * Returns the current event triggers for session recording, or null if not configured.
     * When event triggers are configured, session recording only starts after one of these events is captured.
     *
     * React Native evaluates event triggers in its JS layer; RN-captured events never reach the
     * native capture() pipeline, so the native gate can't be satisfied. Returns null for RN — the
     * JS layer owns them (linkedFlag and sampling gates still apply).
     *
     * Returns null while v2 trigger groups are in effect.
     */
    public fun getEventTriggers(): Set<String>? {
        if (PostHogSessionManager.isReactNative) return null
        if (sessionRecordingTriggerGroups != null) return null
        return sessionRecordingEventTriggers
    }

    /**
     * Returns the current minimum recording duration in milliseconds, or null if not set.
     * When set, session replay snapshots should be buffered until the session
     * reaches this duration.
     */
    public fun getRecordingMinimumDurationMs(): Long? = sessionRecordingMinimumDurationMs

    /**
     * While true, the v2 trigger groups replace the v1 recording gates.
     * Always false for React Native: the JS layer evaluates the groups and starts replay itself.
     */
    public fun hasSessionRecordingTriggerGroups(): Boolean = !PostHogSessionManager.isReactNative && sessionRecordingTriggerGroups != null

    /** Returns true when the event newly activated at least one trigger group. */
    public fun onSessionRecordingTriggerEvent(
        sessionId: String,
        eventName: String,
        properties: Map<String, Any?>?,
    ): Boolean =
        triggerGroupsEvaluator.onEvent(
            sessionId,
            eventName,
            properties,
            getPersonPropertiesForFlags(),
        )

    /** Records the screen of a `$screen` event for [checkSessionRecordingScreenOnNewSession]. Takes every captured event. */
    public fun rememberSessionRecordingScreen(
        sessionId: String?,
        eventName: String,
        properties: Map<String, Any?>?,
    ) {
        triggerGroupsEvaluator.rememberScreen(sessionId, eventName, properties)
    }

    /** Drops the remembered screen, for a time in which captured events do not reach session replay. */
    public fun forgetSessionRecordingScreen() {
        triggerGroupsEvaluator.forgetScreen()
    }

    /**
     * Checks the screen the app is already on against the trigger groups, once for a [sessionId] that has no
     * `$screen` event yet. Takes the current session id only. With [includeUnevaluatedScreen], also checks a
     * screen of [sessionId] that was only remembered, or that the last loaded trigger groups were not checked
     * against. Returns true when it activated at least one group.
     */
    public fun checkSessionRecordingScreenOnNewSession(
        sessionId: String,
        includeUnevaluatedScreen: Boolean = false,
    ): Boolean = triggerGroupsEvaluator.checkScreenOnNewSession(sessionId, getPersonPropertiesForFlags(), includeUnevaluatedScreen)

    /** For a [sessionId] that a `$screen` event opened: that event brings the screen, so the check is not due. */
    public fun skipSessionRecordingScreenCheck(sessionId: String) {
        triggerGroupsEvaluator.skipScreenCheck(sessionId)
    }

    /** True when some trigger group is activated and sampled in for [sessionId]. */
    public fun isSessionRecordingPermittedByTriggerGroups(sessionId: String): Boolean = decideTriggerGroups(sessionId).shouldRecord

    /** True when no trigger group records yet but some group is still pending. */
    public fun hasPendingSessionRecordingTriggerGroups(sessionId: String): Boolean =
        decideTriggerGroups(sessionId).let { !it.shouldRecord && it.hasPendingGroups }

    /** Lowest minDurationMs among the activated trigger groups for [sessionId]. */
    public fun getSessionRecordingTriggerGroupsMinimumDurationMs(sessionId: String): Long? = decideTriggerGroups(sessionId).minDurationMs

    /** While no group records yet and some group is pending, also lists the pending group conditions. */
    public fun sessionRecordingTriggerGroupsDebugProperties(sessionId: String): Map<String, Any> {
        val decision = decideTriggerGroups(sessionId)
        val pending =
            decision.pendingConditions
                .takeIf { !decision.shouldRecord && decision.hasPendingGroups && it.isNotEmpty() }
                ?.let { mapOf("\$sdk_debug_replay_pending_trigger_conditions" to it) }
                .orEmpty()
        return pending +
            mapOf(
                "\$sdk_debug_replay_remote_trigger_matching_config" to "v2_trigger_groups",
                "\$sdk_debug_replay_trigger_groups_count" to decision.groupsCount,
                "\$sdk_debug_replay_matched_recording_trigger_groups" to
                    decision.matchedGroups.map { group ->
                        mapOf(
                            "id" to group.id,
                            "name" to group.name,
                            "matched" to true,
                            "sampled" to group.sampled,
                        )
                    },
            )
    }

    private fun decideTriggerGroups(sessionId: String) =
        triggerGroupsEvaluator.evaluate(
            sessionId,
            // Snapshotted before the evaluator lock: processSessionRecordingConfig pushes config
            // to the evaluator while holding featureFlagsLock, so the reverse order deadlocks.
            currentFeatureFlags(),
        )

    // The flag map is only read from disk by the first flag getter, and a returning install can reach a
    // group decision before any getter runs (offline first request, no bootstrap), so load it here too.
    private fun currentFeatureFlags(): Map<String, Any?>? {
        loadFeatureFlagsFromCacheIfNeeded()
        return synchronized(featureFlagsLock) {
            featureFlags?.toMap()
        }
    }

    override fun getRequestId(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): String? {
        loadFeatureFlagsFromCacheIfNeeded()
        synchronized(featureFlagsLock) {
            return requestId
        }
    }

    override fun getEvaluatedAt(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Long? {
        loadFeatureFlagsFromCacheIfNeeded()
        synchronized(featureFlagsLock) {
            return evaluatedAt
        }
    }

    public fun getFlagDetails(key: String): FeatureFlag? {
        loadFeatureFlagsFromCacheIfNeeded()

        synchronized(featureFlagsLock) {
            return when (val details = flags?.get(key)) {
                is FeatureFlag -> details
                is Map<*, *> ->
                    try {
                        config.serializer.gson.fromJson(config.serializer.gson.toJsonTree(details), FeatureFlag::class.java)
                    } catch (e: Throwable) {
                        config.logger.log("Reading cached flag details failed: $e")
                        null
                    }
                else -> null
            }
        }
    }

    internal fun getFlagError(key: String): String? {
        loadFeatureFlagsFromCacheIfNeeded()
        synchronized(featureFlagsLock) {
            val errors = mutableListOf<String>()
            if (errorsWhileComputingFlags) errors.add("errors_while_computing_flags")
            if (featureFlags?.containsKey(key) != true && isFailedFlag(flags?.get(key))) {
                errors.add("evaluation_failed")
            }
            return errors.takeIf { it.isNotEmpty() }?.joinToString(",")
        }
    }

    override fun isMinimalFlagCalledEventsEnabled(): Boolean {
        loadFeatureFlagsFromCacheIfNeeded()
        synchronized(featureFlagsLock) {
            return minimalFlagCalledEvents
        }
    }

    public fun getSurveys(): List<Survey>? {
        synchronized(remoteConfigLock) {
            return surveys
        }
    }

    private fun clearFlags() {
        // call this method after synchronized(featureFlagsLock)
        this.featureFlags = null
        this.featureFlagPayloads = null
        this.flags = null
        this.requestId = null
        this.evaluatedAt = null
        this.errorsWhileComputingFlags = false
        this.minimalFlagCalledEvents = false

        config.cachePreferences?.let { removeCachedFlags(it) }
    }

    private fun removeCachedFlags(preferences: PostHogPreferences) {
        preferences.remove(FLAGS)
        preferences.remove(FEATURE_FLAGS)
        preferences.remove(FEATURE_FLAGS_PAYLOAD)
        preferences.remove(FEATURE_FLAG_REQUEST_ID)
        preferences.remove(FEATURE_FLAG_EVALUATED_AT)
        preferences.remove(ERRORS_WHILE_COMPUTING_FLAGS)
        preferences.remove(MINIMAL_FLAG_CALLED_EVENTS)
    }

    // Drops host-provided bootstrap entries Gson can't serialize (NaN/Infinity, non-JSON objects),
    // matching posthog-js/-ios. Without this a single bad value fails the entire FEATURE_FLAGS cache
    // write (serializeObject serializes via Any and throws), losing the whole first session's cache.
    // Runs from a property initializer, so it is fully self-guarded: any unexpected failure (a throwing
    // host logger, a concurrently-mutated input map) degrades to empty rather than aborting setup().
    private fun <V> sanitizeBootstrapValues(values: Map<String, V>?): Map<String, V> {
        if (values.isNullOrEmpty()) return emptyMap()
        return try {
            values.filter { (key, value) ->
                try {
                    config.serializer.gson.toJsonTree(value)
                    true
                } catch (e: Throwable) {
                    config.logger.log("Bootstrapped value for '$key' ('$value') isn't JSON-serializable; dropping it.")
                    false
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Sanitizing bootstrapped values failed: $e. All bootstrapped values for this call were dropped.")
            emptyMap()
        }
    }

    // Only enabled bootstrap flags are served (posthog-js `!!value`): a boolean `true` or a non-empty
    // variant string. A `false` or empty value is dropped so it isn't served or reported. Self-guarded
    // like sanitizeBootstrapValues: it runs in a property initializer, before init{}, so a throw here
    // (a concurrently-mutated input map) would otherwise escape into construction.
    private fun enabledBootstrapFlags(flags: Map<String, Any>): Map<String, Any> =
        try {
            flags.filterValues { it == true || (it is String && it.isNotEmpty()) }
        } catch (e: Throwable) {
            config.logger.log("Filtering bootstrapped flags failed: $e. All bootstrapped flags were dropped.")
            emptyMap()
        }

    // Applies the configured bootstrap as the served snapshot, replacing whatever is there. Bootstrap
    // is an initial snapshot served before the first /flags response and wins over persisted flags; a
    // complete /flags response replaces it (see executeFeatureFlags). The bootstrappedFlags/Payloads
    // copies are kept separately for $feature_flag_called reporting. Caller must hold featureFlagsLock.
    private fun applyBootstrapSnapshotLocked() {
        if (bootstrappedFlags.isEmpty()) return
        this.featureFlags = bootstrappedFlags
        this.featureFlagPayloads = bootstrappedPayloads
        // Bootstrap isn't a /flags response: drop any cached v4 flag details, requestId and
        // evaluatedAt so a bootstrap-served flag isn't reported with a prior session's request
        // metadata.
        this.flags = null
        this.requestId = null
        this.evaluatedAt = null
        this.errorsWhileComputingFlags = false
    }

    /**
     * Whether a bootstrap snapshot was applied at init. Lets setup fire the flags-loaded callbacks
     * immediately (matching posthog-js firing onFeatureFlags when bootstrap is applied) so listeners
     * aren't blocked on the first network response. Stays true after a load overlays the snapshot;
     * only read once at setup, before any load completes.
     */
    internal fun hasBootstrapFlags(): Boolean = bootstrappedFlags.isNotEmpty()

    /**
     * The originally-bootstrapped value for [key], if one was provided.
     * Used to enrich `$feature_flag_called` with `$feature_flag_bootstrapped_response`.
     */
    internal fun getBootstrappedFeatureFlag(key: String): Any? = bootstrappedFlags[key]

    /**
     * The originally-bootstrapped payload for [key], if one was provided.
     * Used to enrich `$feature_flag_called` with `$feature_flag_bootstrapped_payload`.
     */
    internal fun getBootstrappedFeatureFlagPayload(key: String): Any? = bootstrappedPayloads[key]

    /**
     * Whether a `/flags` response has been received this session (in-memory, reset each launch).
     * Drives `$used_bootstrap_value`: bootstrapped values are "used" until this becomes true.
     */
    internal fun hasLoadedFeatureFlagsFromRemote(): Boolean = flagsLoadedFromRemote

    // The bootstrap reporting state for one flag, snapshotted atomically for $feature_flag_called.
    internal data class BootstrapCalledValues(
        val response: Any,
        val payload: Any?,
        val usedBootstrapValue: Boolean,
    )

    /**
     * Atomically snapshots the bootstrap reporting state for [key] under featureFlagsLock, so a
     * concurrent clear() can't tear a `$feature_flag_called` event across the three bootstrap fields.
     * Returns null when [key] had no bootstrap value, preserving the per-key gating of the
     * `$feature_flag_bootstrapped_*` / `$used_bootstrap_value` properties.
     */
    internal fun getBootstrapCalledValues(key: String): BootstrapCalledValues? {
        synchronized(featureFlagsLock) {
            val response = bootstrappedFlags[key] ?: return null
            return BootstrapCalledValues(response, bootstrappedPayloads[key], !flagsLoadedFromRemote)
        }
    }

    public fun setPersonPropertiesForFlags(userProperties: Map<String, Any>) {
        synchronized(personPropertiesForFlagsLock) {
            personPropertiesForFlags.putAll(userProperties)
            config.cachePreferences?.setValue(
                PostHogPreferences.PERSON_PROPERTIES_FOR_FLAGS,
                personPropertiesForFlags,
            )
        }
    }

    public fun resetPersonPropertiesForFlags() {
        synchronized(personPropertiesForFlagsLock) {
            personPropertiesForFlags.clear()
            config.cachePreferences?.remove(PostHogPreferences.PERSON_PROPERTIES_FOR_FLAGS)
        }
    }

    public fun setGroupPropertiesForFlags(
        type: String,
        groupProperties: Map<String, Any>,
    ) {
        synchronized(groupPropertiesForFlagsLock) {
            val existing = groupPropertiesForFlags.getOrPut(type) { mutableMapOf() }
            existing.putAll(groupProperties)
            config.cachePreferences?.setValue(
                PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS,
                groupPropertiesForFlags,
            )
        }
    }

    public fun resetGroupPropertiesForFlags(type: String? = null) {
        synchronized(groupPropertiesForFlagsLock) {
            if (type != null) {
                groupPropertiesForFlags.remove(type)
                config.cachePreferences?.setValue(
                    PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS,
                    groupPropertiesForFlags,
                )
            } else {
                groupPropertiesForFlags.clear()
                config.cachePreferences?.remove(PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS)
            }
        }
    }

    @PostHogInternal
    public fun getPersonPropertiesForFlags(): Map<String, Any> {
        synchronized(personPropertiesForFlagsLock) {
            val properties = mutableMapOf<String, Any>()

            // Always include fresh default properties if enabled
            if (config.setDefaultPersonProperties) {
                val defaultProperties = defaultPersonPropertiesProvider.getDefaultPersonProperties()
                properties.putAll(defaultProperties)
            }

            // User-set properties override default properties
            properties.putAll(personPropertiesForFlags)

            return properties
        }
    }

    private fun getGroupPropertiesForFlags(): Map<String, Map<String, Any>> {
        synchronized(groupPropertiesForFlagsLock) {
            return groupPropertiesForFlags.toMap()
        }
    }

    private fun loadCachedPropertiesForFlags() {
        synchronized(personPropertiesForFlagsLock) {
            @Suppress("UNCHECKED_CAST")
            val cachedPersonProperties =
                config.cachePreferences?.getValue(
                    PostHogPreferences.PERSON_PROPERTIES_FOR_FLAGS,
                ) as? Map<String, Any>

            cachedPersonProperties?.let {
                personPropertiesForFlags.putAll(it)
            }
        }

        synchronized(groupPropertiesForFlagsLock) {
            @Suppress("UNCHECKED_CAST")
            val cachedGroupProperties =
                config.cachePreferences?.getValue(
                    PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS,
                ) as? Map<String, Map<String, Any>>

            cachedGroupProperties?.let {
                it.forEach { (key, cachedValue) ->
                    groupPropertiesForFlags[key] = cachedValue.toMutableMap()
                }
            }
        }
    }

    override fun clear() {
        synchronized(featureFlagsLock) {
            sessionReplayFlagActive = false
            sessionReplayLinkedFlagConfigured = false
            consoleLogRecordingEnabled = false
            isFeatureFlagsLoaded = false
            featureFlagsGeneration++
            // Bootstrap is first-session only: drop the retained base layer and the "loaded from
            // remote" signal so a later identity is never served the previous user's bootstrapped
            // values and $used_bootstrap_value reports true again until its own /flags response.
            bootstrappedFlags = emptyMap()
            bootstrappedPayloads = emptyMap()
            flagsLoadedFromRemote = false
            serverEvaluatedFlagKeys = emptySet()
            serverEvaluatedPayloadKeys = emptySet()
            clearFlags()
        }

        // Re-arm the buffer-and-decide gate so the next session waits for fresh remote config again.
        remoteConfigHasFetched.set(false)

        synchronized(remoteConfigLock) {
            // Zero error tracking in memory (cache kept so a reload re-arms it). Capture performance and
            // surveys are kept entirely: they are project config and don't depend on flags.
            autoCaptureExceptions = false
        }

        // Clear person and group properties for flags
        resetPersonPropertiesForFlags()
        resetGroupPropertiesForFlags()

        // SESSION_REPLAY, ERROR_TRACKING, CAPTURE_PERFORMANCE, and SURVEYS are intentionally kept
        // (project-level, not user data) so each survives a reset without an app restart.
    }
}

private fun isFailedFlag(details: Any?): Boolean =
    when (details) {
        is FeatureFlag -> details.failed == true
        is Map<*, *> -> details["failed"] == true
        else -> false
    }
