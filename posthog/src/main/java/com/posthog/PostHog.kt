package com.posthog

import com.posthog.errortracking.PostHogErrorTrackingAutoCaptureIntegration
import com.posthog.internal.AI_MAX_EVENT_BYTES_CEILING
import com.posthog.internal.AiEventLimit
import com.posthog.internal.EndpointSpec
import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogApiEndpoint
import com.posthog.internal.PostHogDefaultPersonPropertiesProvider
import com.posthog.internal.PostHogNoOpLogger
import com.posthog.internal.PostHogOnRemoteConfigLoaded
import com.posthog.internal.PostHogPreferences.Companion.AI_EVENT_CAP
import com.posthog.internal.PostHogPreferences.Companion.ALL_INTERNAL_KEYS
import com.posthog.internal.PostHogPreferences.Companion.ANONYMOUS_ID
import com.posthog.internal.PostHogPreferences.Companion.BUILD
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.DEVICE_ID
import com.posthog.internal.PostHogPreferences.Companion.DISTINCT_ID
import com.posthog.internal.PostHogPreferences.Companion.ERROR_TRACKING
import com.posthog.internal.PostHogPreferences.Companion.GROUPS
import com.posthog.internal.PostHogPreferences.Companion.IS_IDENTIFIED
import com.posthog.internal.PostHogPreferences.Companion.OPT_OUT
import com.posthog.internal.PostHogPreferences.Companion.PERSON_PROCESSING
import com.posthog.internal.PostHogPreferences.Companion.PUSH_OPENED_MESSAGE_IDS
import com.posthog.internal.PostHogPreferences.Companion.PUSH_SUBSCRIPTION_REJECTED
import com.posthog.internal.PostHogPreferences.Companion.REGISTERED_OPTIONS
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogPreferences.Companion.SURVEYS
import com.posthog.internal.PostHogPreferences.Companion.VERSION
import com.posthog.internal.PostHogPrintLogger
import com.posthog.internal.PostHogPushSubscriptionManager
import com.posthog.internal.PostHogPushSubscriptionReceiver
import com.posthog.internal.PostHogQueue
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogRemoteConfig
import com.posthog.internal.PostHogSendCachedEventsIntegration
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.errortracking.PostHogExceptionStepsBuffer
import com.posthog.internal.executeSafely
import com.posthog.internal.fillLibraryIdentity
import com.posthog.internal.fitAiEvent
import com.posthog.internal.logIntegrationFailure
import com.posthog.internal.personPropertiesContext
import com.posthog.internal.replay.BODY_TOO_LARGE_MARKER
import com.posthog.internal.replay.INACTIVE_REPLAY_NETWORK_MIRROR_STATE
import com.posthog.internal.replay.PostHogReplayCrashIntegration
import com.posthog.internal.replay.PostHogReplayNetworkMirrorState
import com.posthog.internal.replay.PostHogSessionReplayHandler
import com.posthog.internal.replay.PostHogWrapperNetworkStartState
import com.posthog.internal.replay.RREvent
import com.posthog.internal.replay.RRPluginEvent
import com.posthog.internal.replay.capture
import com.posthog.internal.replay.hostDenyListMarker
import com.posthog.internal.replay.replayBodyByteCount
import com.posthog.internal.sortMapRecursively
import com.posthog.internal.surveys.PostHogSurveysHandler
import com.posthog.logs.PostHogLogRecord
import com.posthog.logs.PostHogLogSeverity
import com.posthog.logs.PostHogLogger
import com.posthog.surveys.Survey
import com.posthog.vendor.uuid.TimeBasedEpochGenerator
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val PUSH_NOTIFICATION_OPENED_EVENT = "\$push_notification_opened"
private const val MAX_DEBUG_ERROR_LENGTH = 500
private const val APP_LANGUAGE = "\$app_language"

// Stands in for the hash of a person-properties update that cannot be serialized: such an update
// is always sent and never cached, as no real hash is empty.
private const val UNHASHABLE_PERSON_PROPERTIES = ""
private const val REPLAY_DEBUG_PROPERTIES_INTERVAL_MILLIS = 30_000L

// How long a crashing thread waits for the replay executor to send its pending batch: bounded, so a
// busy executor can't hold up the app's own crash handling.
private const val CRASH_REPLAY_SEND_TIMEOUT_MS = 300L
private const val CRASH_NETWORK_CAPTURE_WAIT_MS = 100L

// Kept on every event because the app reads them per event; the rest of the replay debug bundle is throttled.
private val REQUIRED_REPLAY_DEBUG_PROPERTY_KEYS =
    setOf(
        "\$recording_status",
        "\$sdk_debug_replay_event_trigger_status",
        "\$sdk_debug_replay_linked_flag_trigger_status",
        "\$sdk_debug_replay_internal_buffer_length",
    )

// On every event whether or not the bundle is claimed; the rest of the bundle needs the claim.
private val UNTHROTTLED_DEBUG_PROPERTY_KEYS =
    REQUIRED_REPLAY_DEBUG_PROPERTY_KEYS + setOf("\$sdk_debug_pending_queue_size", "\$sdk_debug_error_capturing_properties")

// Wrapper builds waiting for their send, and recent sends. A build the wrapper drops is evicted by
// newer ones; an evicted build can no longer be sent.
private const val MAX_TRACKED_WRAPPER_EVENTS = 1000

private fun requiresPersonProcessing(
    userProperties: Map<String, Any>?,
    userPropertiesSetOnce: Map<String, Any>?,
    groups: Map<String, String>?,
): Boolean = userProperties?.isEmpty() == false || userPropertiesSetOnce?.isEmpty() == false || groups?.isEmpty() == false

private fun isReplayDebugEvent(event: String): Boolean =
    event.startsWith("\$") &&
        event != PostHogEventName.FEATURE_FLAG_CALLED.event &&
        event != PostHogEventName.SNAPSHOT.event

// A duplicate report of one tap arrives within the same launch: milliseconds after a warm tap, seconds
// after a cold start while the host's JS/Dart handlers register. Finite so that a re-send carrying no
// delivery id to tell it apart still counts once the window has passed.
private const val PUSH_OPEN_DEDUPE_WINDOW_MILLIS = 5 * 60 * 1000L

// Only needs the opens of the last few minutes; the cap bounds memory for hosts that call this in bulk.
private const val MAX_RECENT_PUSH_OPENS = 20

// FCM stamps every message it delivers with its own id and puts it on the launch intent, so a payload
// built from that intent's extras identifies the delivery, not just the workflow step. `RemoteMessage.getData()`
// strips the `google.` prefix keys, so a foreground data message relayed by the host carries none — which is
// exactly the repeat this dedupe exists for.
private const val PUSH_DELIVERY_ID_KEY = "google.message_id"

public class PostHog private constructor(
    private val queueExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogQueueThread"),
        ),
    private val replayExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogReplayQueueThread"),
        ),
    private val logsExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogLogsQueueThread"),
        ),
    private val aiExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogAiQueueThread"),
        ),
    private val remoteConfigExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogRemoteConfigThread"),
        ),
    private val cachedEventsExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogSendCachedEventsThread"),
        ),
    private val pushExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogPushSubscriptionThread"),
        ),
    private val reloadFeatureFlags: Boolean = true,
) : PostHogInterface, PostHogStateless(), PostHogPushSubscriptionReceiver {
    private val anonymousLock = Any()
    private val deviceIdLock = Any()
    private val identifiedLock = Any()
    private val groupsLock = Any()
    private val registeredOptionsLock = Any()
    private val personProcessingLock: Any = Any()

    private val featureFlagsCalledLock = Any()
    private val cachedPersonPropertiesLock = Any()
    private val replayDebugPropertiesLock = Any()

    // Guarded by replayDebugPropertiesLock.
    private var lastReplayDebugPropertiesAt: Long? = null
    private var replayDebugClaimOutstanding = false

    // Keyed by event uuid in build order. Both guarded by pendingWrapperBuilds.
    private val pendingWrapperBuilds = LinkedHashMap<UUID, WrapperBuild>()
    private val sentWrapperEvents = LinkedHashSet<UUID>()

    // Incremented by reset(), so a send can tell the user changed since the build even when
    // reuseAnonymousId keeps the distinct id the same.
    @Volatile
    private var resetGeneration = 0L

    private var replayQueue: PostHogQueueInterface<PostHogEvent>? = null

    private var logsQueue: PostHogQueueInterface<PostHogLogRecord>? = null

    // The AI lane never shares a queue, executor or retry state with analytics events.
    @Volatile
    private var aiQueue: PostHogQueue<PostHogEvent>? = null

    @Volatile
    private var aiEventLimit: AiEventLimit? = null

    private var pushSubscriptionManager: PostHogPushSubscriptionManager? = null

    /**
     * Captures application log records into PostHog's logs product
     * (separate from product analytics events). Use the severity-specific
     * helpers (`trace`/`debug`/`info`/`warn`/`error`/`fatal`) or the
     * generic [PostHogLogger.log].
     *
     * ```kotlin
     * PostHog.logger.info("checkout opened")
     * PostHog.logger.error("payment failed", mapOf("code" to "PAY_3001"))
     * ```
     *
     * Not to be confused with the internal `config.logger` debug sink.
     */
    public override val logger: PostHogLogger =
        PostHogLogger { message, severity, attributes ->
            captureLogInternal(message, severity, attributes, traceId = null, spanId = null, traceFlags = null)
        }

    @Volatile
    private var lastScreenName: String? = null

    // Logs rate-cap state. Tumbling window: when wall-clock time advances
    // past windowStartMillis + window, the counter resets to 1.
    private val logsRateCapLock = Any()
    private var logsRateCapWindowStartMillis: Long = 0
    private var logsRateCapWindowCount: Int = 0

    // Recently captured PostHog push opens, keyed by `invocation_id/action_id`, oldest first. In memory
    // only: both reports of one tap happen in the same launch.
    private val recentPushOpens = LinkedHashMap<String, RecentPushOpen>()

    private class RecentPushOpen(
        val capturedAt: Long,
        val deliveryId: String?,
    )

    private val remoteConfig: PostHogRemoteConfig?
        get() = config?.remoteConfigHolder

    private val featureFlagsCalled = mutableMapOf<String, MutableList<Any?>>()

    // Used to deduplicate setPersonProperties calls
    private var cachedPersonPropertiesHash: String? = null

    @Volatile
    private var sessionReplayHandler: PostHogSessionReplayHandler? = null

    // Sends the replay's pending batch on a crash autocapture doesn't capture. Kept out of the
    // integrations list so it links into the handler chain after them and unlinks around them:
    // both handlers only unlink while on top of the chain.
    private var replayCrashIntegration: PostHogReplayCrashIntegration? = null

    // Whether the app wants session replay on, so optIn restarts it: the sessionReplay config at setup,
    // then the app's own start/stop calls made while opted in. Internal stops don't change it.
    @Volatile
    private var sessionReplayWanted = false

    private val mirrorNotifyLock = Any()
    private var mirrorNotifyInProgress: Boolean = false
    private var mirrorNotifyPending: Boolean = false
    private var lastDeliveredMirrorState: PostHogReplayNetworkMirrorState? = null
    private var replayNetworkMirrorListener: ((PostHogReplayNetworkMirrorState) -> Unit)? = null

    private inline fun <T> withSetupLock(block: () -> T): T {
        try {
            return synchronized(setupLock) { block() }
        } finally {
            if (!Thread.holdsLock(setupLock)) {
                flushPendingReplayNetworkMirrorNotifications()
            }
        }
    }

    private fun markReplayNetworkMirrorNotifyPending() {
        synchronized(mirrorNotifyLock) {
            mirrorNotifyPending = true
        }
    }

    private fun notifyReplayNetworkMirrorListener() {
        if (Thread.holdsLock(setupLock)) {
            markReplayNetworkMirrorNotifyPending()
            return
        }
        val runNow =
            synchronized(mirrorNotifyLock) {
                mirrorNotifyPending = true
                if (mirrorNotifyInProgress) {
                    false
                } else {
                    mirrorNotifyInProgress = true
                    true
                }
            }
        if (runNow) {
            drainReplayNetworkMirrorNotifications()
        }
    }

    private fun flushPendingReplayNetworkMirrorNotifications() {
        val runNow =
            synchronized(mirrorNotifyLock) {
                if (!mirrorNotifyPending || mirrorNotifyInProgress) {
                    false
                } else {
                    mirrorNotifyInProgress = true
                    true
                }
            }
        if (runNow) {
            drainReplayNetworkMirrorNotifications()
        }
    }

    private fun drainReplayNetworkMirrorNotifications() {
        var ownsNotify = true
        try {
            while (true) {
                val listener: ((PostHogReplayNetworkMirrorState) -> Unit)? =
                    synchronized(mirrorNotifyLock) {
                        if (!mirrorNotifyPending) {
                            mirrorNotifyInProgress = false
                            ownsNotify = false
                            return
                        }
                        mirrorNotifyPending = false
                        replayNetworkMirrorListener
                    }
                if (listener == null) {
                    continue
                }
                val state = synchronized(setupLock) { getReplayNetworkMirrorState(reconcile = false) }
                val shouldDeliver =
                    synchronized(mirrorNotifyLock) {
                        if (replayNetworkMirrorListener !== listener) {
                            mirrorNotifyPending = true
                            false
                        } else if (state == lastDeliveredMirrorState) {
                            false
                        } else {
                            lastDeliveredMirrorState = state
                            true
                        }
                    }
                if (shouldDeliver) {
                    runCatching { listener(state) }
                }
            }
        } finally {
            if (ownsNotify) {
                synchronized(mirrorNotifyLock) {
                    mirrorNotifyInProgress = false
                }
            }
        }
    }

    private val networkLifecycleGeneration = AtomicLong(0L)
    private var hasCompletedInitialSetup = false
    private var maxReplayActivationGeneration = 0L
    private var maxStopGeneration = 0L
    private var maxExplicitStopGeneration = 0L

    private fun bumpNetworkLifecycleGeneration(cfg: PostHogConfig? = config): Long {
        val next = networkLifecycleGeneration.incrementAndGet()
        cfg?.networkLifecycleGeneration?.set(next)
        return next
    }

    private var surveysHandler: PostHogSurveysHandler? = null

    @Volatile
    private var exceptionStepsBuffer: PostHogExceptionStepsBuffer? = null

    @Volatile
    private var sessionIdChangedListener: (() -> Unit)? = null

    private var isIdentifiedLoaded: Boolean = false
    private var isPersonProcessingLoaded: Boolean = false

    // Public onFeatureFlags listeners. Owned by this instance rather than the remote config, so
    // listeners registered before setup() (or across close()/setup()) keep receiving updates.
    private val featureFlagsListeners = CopyOnWriteArrayList<FeatureFlagsListener>()

    // The last update delivered to listeners, replayed to late subscribers. Null until flags load,
    // and cleared by reset() and close() so an update they superseded is dropped.
    @Volatile
    private var lastFeatureFlagsLoaded: PostHogFeatureFlagsLoaded? = null

    // Bumped by reset() and close(), so a flags load that started before them can't reach listeners.
    @Volatile
    private var featureFlagsGeneration = 0
    private val featureFlagsGenerationLock = Any()

    private class FeatureFlagsListener(val callback: PostHogFeatureFlagsCallback) {
        @Volatile
        var active = true

        // Only touched on the listener thread (see runFeatureFlagsListener), where every delivery and replay runs.
        var lastDelivered: PostHogFeatureFlagsLoaded? = null
    }

    // Runs on the remote config thread after every flags load, whether it succeeded or failed.
    // Create it when the load starts, so listeners skip a load that reset() or close() superseded.
    private fun internalOnFeatureFlagsLoaded(generation: Int = featureFlagsGeneration): (errorsLoading: Boolean) -> Unit {
        return { errorsLoading ->
            startSessionReplayOnFeatureFlagsLoaded()
            notifyFeatureFlagsListeners(errorsLoading, generation)
        }
    }

    private fun clearFeatureFlagsLoaded() {
        synchronized(featureFlagsGenerationLock) {
            featureFlagsGeneration++
            lastFeatureFlagsLoaded = null
        }
    }

    // this is called if the feature flags are loaded for the first time and recording isn't started yet
    private fun startSessionReplayOnFeatureFlagsLoaded() {
        // under setupLock so a concurrent optOut can't uninstall replay between the check and the start
        withSetupLock {
            val wasReplayActive =
                isSessionReplayActive() || config?.replayNetworkState?.isSessionRotationInProgress() == true
            sessionReplayHandler?.let {
                it.onFeatureFlagsLoaded()
                // an explicit stopSessionReplay holds until the app asks to start again;
                // an in-progress automatic session rotation already owns its main-thread restart,
                // and a recording that onFeatureFlagsLoaded() just stopped must not be reactivated here
                if (!wasReplayActive &&
                    isSessionReplayConfigEnabled() &&
                    sessionReplayWanted &&
                    config?.replayNetworkState?.isSessionRotationInProgress() != true
                ) {
                    // start will bail if session replay is already active anyway
                    startSessionReplayInternal(resumeCurrent = true)
                }
            }
            val observedEpoch = config?.replayNetworkState?.currentTransitionEpoch()
            val nowReplayActive = isSessionReplayActive()
            if (wasReplayActive && !nowReplayActive) {
                config?.replayNetworkState?.reconcileActiveState(
                    currentlyActiveFromInstance = false,
                    allowActivation = false,
                    observedTransitionEpoch = observedEpoch,
                )
            } else if (!wasReplayActive && nowReplayActive) {
                config?.replayNetworkState?.onReplayActivated()
            }
        }
    }

    private fun notifyFeatureFlagsListeners(
        errorsLoading: Boolean,
        generation: Int,
    ) {
        val loaded = PostHogFeatureFlagsLoaded(remoteConfig?.getFeatureFlags() ?: emptyMap(), errorsLoading)
        synchronized(featureFlagsGenerationLock) {
            if (featureFlagsGeneration != generation) return
            lastFeatureFlagsLoaded = loaded
        }
        featureFlagsListeners.forEach { listener -> runFeatureFlagsListener { deliverFeatureFlags(listener, loaded) } }
    }

    // Called on the remote config thread. Hands the block to the platform's listener executor (the main
    // thread on Android), or runs it right away when there's none.
    private fun runFeatureFlagsListener(block: () -> Unit) {
        val executor = config?.featureFlagsListenerExecutor ?: return block()
        executor.executeSafely(block)
    }

    private fun deliverFeatureFlags(
        listener: FeatureFlagsListener,
        loaded: PostHogFeatureFlagsLoaded,
    ) {
        // An earlier callback may have unsubscribed this one, or reset()/close() or a newer load
        // may have superseded this update. A replay queued next to the same update is skipped too.
        if (!listener.active || lastFeatureFlagsLoaded !== loaded || listener.lastDelivered === loaded) return
        listener.lastDelivered = loaded
        try {
            listener.callback.loaded(loaded)
        } catch (e: Throwable) {
            config?.logger?.log("Executing the feature flags listener failed: $e")
        }
    }

    public override fun <T : PostHogConfig> setup(config: T) {
        withSetupLock {
            try {
                if (enabled) {
                    config.logger.log("Setup called despite already being setup!")
                    return
                }
                config.logger =
                    if (config.logger is PostHogNoOpLogger) PostHogPrintLogger(config) else config.logger

                if (config.projectToken.isEmpty()) {
                    config.logger.logWarning(
                        "PostHog SDK is disabled because the project token is required and was empty after trimming whitespace.",
                    )
                    return
                }

                if (config.projectToken.startsWith("phx_")) {
                    config.logger.logWarning(
                        "PostHog SDK is disabled because the project token is a personal API key (phx_...), " +
                            "use your project token (phc_...).",
                    )
                    return
                }

                if (!projectTokens.add(config.projectToken)) {
                    config.logger.log("Project token: ${config.projectToken} already has a PostHog instance.")
                }

                val cachePreferences = config.cachePreferences ?: memoryPreferences
                config.cachePreferences = cachePreferences
                val api = PostHogApi(config)
                val queue =
                    config.queueProvider(
                        config,
                        api,
                        PostHogApiEndpoint.BATCH,
                        config.storagePrefix,
                        queueExecutor,
                    )
                val replayQueue =
                    config.queueProvider(
                        config,
                        api,
                        PostHogApiEndpoint.SNAPSHOT,
                        config.replayStoragePrefix,
                        replayExecutor,
                    )
                // The events/snapshot queueProvider is intentionally kept
                // PostHogEvent-typed; logs have a different record type and
                // no `wrap me` extension point analogous to replay, so the
                // queue is constructed directly here rather than threading a
                // second generic through PostHogConfig.
                val logsQueue =
                    PostHogQueue(
                        config,
                        EndpointSpec.logs(config, api, config.logsStoragePrefix),
                        logsExecutor,
                    )
                val aiEventBytesCeiling = AI_MAX_EVENT_BYTES_CEILING
                if (config.captureAiMaxEventBytes > aiEventBytesCeiling) {
                    config.logger.log(
                        "captureAiMaxEventBytes ${config.captureAiMaxEventBytes} is over the " +
                            "$aiEventBytesCeiling byte ceiling, using $aiEventBytesCeiling.",
                    )
                }
                val aiQueue =
                    PostHogQueue(
                        config,
                        EndpointSpec.ai(config, api, config.aiStoragePrefix),
                        aiExecutor,
                    )
                // the loader this setup builds below, so its replies can be told apart from a later
                // setup's even when the same config object is reused after close()
                var loader: PostHogRemoteConfig? = null
                val onRemoteConfigLoaded =
                    PostHogOnRemoteConfigLoaded {
                        // The callback fires whether the attempt succeeded or terminally failed;
                        // hasRemoteConfigFetched() tells them apart. On a failure no fresh values
                        // were applied, so integrations fall back to their cached state instead.
                        if (remoteConfig?.hasRemoteConfigFetched() == true) {
                            try {
                                val surveys = remoteConfig?.getSurveys() ?: emptyList()
                                surveysHandler?.onSurveysLoaded(surveys)
                            } catch (e: Throwable) {
                                config.logger.log("Failed to notify surveys loaded: $e.")
                            }

                            try {
                                // A device whose project had no push integration was answered 200 and
                                // stopped asking. This is the only signal that reaches it.
                                remoteConfig?.consumeNewlyRegisterablePushAppIds()?.let { newlyRegisterable ->
                                    if (newlyRegisterable.isNotEmpty()) {
                                        val manager = pushSubscriptionManager
                                        if (manager != null) {
                                            // Advance the cached list only after the marker clear is durable.
                                            manager.onPushAppIdsChanged(newlyRegisterable) {
                                                remoteConfig?.persistPushConfigCache()
                                            }
                                        } else {
                                            remoteConfig?.persistPushConfigCache()
                                        }
                                    }
                                }
                            } catch (e: Throwable) {
                                config.logger.log("Failed to re-register push subscription: $e.")
                            }

                            // Notify all integrations about remote config changes
                            notifyIntegrationsRemoteConfig(config, loader, loaded = true)
                        } else {
                            notifyIntegrationsRemoteConfig(config, loader, loaded = false)
                        }
                    }

                val featureFlags =
                    config.remoteConfigProvider(
                        config,
                        api,
                        remoteConfigExecutor,
                        PostHogDefaultPersonPropertiesProvider { getDefaultPersonProperties() },
                        onRemoteConfigLoaded,
                        // featureFlagCalledProvider: unused, kept for binary compatibility
                        null,
                    )

                // The persisted OPT_OUT is resolved lazily by isOptedOut(): at this point
                // this.config is not assigned yet (so getPreferences() would read the in-memory
                // fallback), and in Direct Boot the store is not readable yet either. The latch is
                // per config, so a re-setup after close() re-resolves against the new config.
                optOutLoaded = false

                val sendCachedEventsIntegration =
                    PostHogSendCachedEventsIntegration(
                        config,
                        api,
                        cachedEventsExecutor,
                    )

                this.config = config
                this.queue = queue
                this.replayQueue = replayQueue
                this.logsQueue = logsQueue
                this.aiQueue = aiQueue
                this.aiEventLimit = api.aiEventLimit
                this.pushSubscriptionManager =
                    PostHogPushSubscriptionManager(
                        config,
                        api,
                        pushExecutor,
                        { distinctId },
                        { remoteConfig?.getPushAppIds() },
                    )

                if (config.errorTrackingConfig.exceptionSteps.enabled) {
                    val maxBytes = config.errorTrackingConfig.exceptionSteps.maxBytes
                    if (maxBytes > 0) {
                        exceptionStepsBuffer =
                            PostHogExceptionStepsBuffer(
                                maxBytes = maxBytes,
                                serializer = config.serializer,
                                logger = config.logger,
                            )
                    } else {
                        config.logger.log("Exception steps disabled: maxBytes ($maxBytes) must be greater than 0.")
                    }
                }

                if (featureFlags is PostHogRemoteConfig) {
                    config.remoteConfigHolder = featureFlags
                    loader = featureFlags
                    // Queued before integrations install and the remote config request, so events
                    // captured soon after setup carry the cached flags.
                    remoteConfigExecutor.executeSafely { featureFlags.preloadFeatureFlagsFromCache() }
                }

                config.addIntegration(sendCachedEventsIntegration)
                val errorTrackingAutoCapture = PostHogErrorTrackingAutoCaptureIntegration(config)
                config.addIntegration(errorTrackingAutoCapture)
                replayCrashIntegration =
                    if (config.sessionReplay) {
                        PostHogReplayCrashIntegration(config, errorTrackingAutoCapture::capturesUncaughtExceptions)
                    } else {
                        null
                    }

                legacyPreferences(config, config.serializer)

                applyBootstrapIfNeeded(config)

                clearWrapperBuilds()
                val initialLifecycleGen =
                    if (hasCompletedInitialSetup) {
                        networkLifecycleGeneration.incrementAndGet()
                    } else {
                        hasCompletedInitialSetup = true
                        maxOf(networkLifecycleGeneration.get(), config.networkLifecycleGeneration.get()).also {
                            networkLifecycleGeneration.set(it)
                        }
                    }
                config.networkLifecycleGeneration.set(initialLifecycleGen)
                super.enabled = true

                // Captured before any user callout below (integrations, session hooks), any of
                // which may close() and so supersede setup's flags load.
                val generation = featureFlagsGeneration

                // Queued before integrations install, so a reload one starts there can't hold the
                // bootstrapped flags behind its network response. Listeners run on the remote config thread.
                if (reloadFeatureFlags && remoteConfig?.hasBootstrapFlags() == true) {
                    remoteConfigExecutor.executeSafely { notifyFeatureFlagsListeners(errorsLoading = false, generation) }
                }

                // Initialize device_id if not already set. getDeviceId() handles lazy init
                // by seeding from the anonymous ID, providing a stable identifier for
                // device-level feature flag bucketing that survives identify() and reset().
                getDeviceId()

                queue.start()
                logsQueue.start()
                aiQueue.start()
                config.networkStatus?.register { reloadRemoteConfigIfNotLoaded() }

                // Force the persisted OPT_OUT to hydrate before this passive push trigger: the
                // manager reads config.optOut directly, and it is otherwise resolved lazily on
                // first isOptedOut() call, which retryPending() here would race ahead of.
                isOptedOut()
                config.replayNetworkCaptureProcessor.prepareForSetup(replayExecutor)
                config.replayNetworkState.bindMirrorChangeHook { notifyReplayNetworkMirrorListener() }
                config.replayNetworkState.resetForSetup(
                    minReplayActivationGeneration = maxReplayActivationGeneration,
                    minStopGeneration = maxStopGeneration,
                    minExplicitStopGeneration = maxExplicitStopGeneration,
                )
                pushSubscriptionManager?.retryPending()

                val listener: () -> Unit = {
                    config.notifyIntegrationsChanged()
                    try {
                        sessionReplayHandler?.onSessionIdChanged()
                    } catch (e: Throwable) {
                        config.logger.log("onSessionIdChanged listener failed: $e.")
                    }
                }
                sessionIdChangedListener = listener
                PostHogSessionManager.addOnSessionIdChangedListener(listener)

                startSession()

                // integrations are installed on optIn instead
                sessionReplayWanted = isSessionReplayConfigEnabled()
                if (!isOptedOut()) {
                    installIntegrations(
                        resumeSessionReplay = true,
                        startSessionReplay = isSessionReplayConfigEnabled(),
                        surveys = cachedSurveys(),
                    )
                }

                // only because of testing in isolation, this flag is always enabled
                if (reloadFeatureFlags) {
                    // Bootstrap already seeded the flags in RemoteConfig's init, so replay can start
                    // without waiting for the first network response.
                    if (remoteConfig?.hasBootstrapFlags() == true) {
                        try {
                            startSessionReplayOnFeatureFlagsLoaded()
                        } catch (e: Throwable) {
                            config.logger.log("Executing the internal feature flags callback failed: $e")
                        }
                    }
                    loadRemoteConfigRequest(internalOnFeatureFlagsLoaded(generation))
                }

                // Reconcile a differing identified bootstrap after the setup reload is dispatched.
                // Kept here (not before integrations) so the identify()-triggered flags reload can't
                // resolve remote config ahead of setup's own /config load on the single-threaded
                // remote-config executor. The $identify merge links any setup-time events captured
                // under the prior anonymous id to the identified user server-side.
                reconcileBootstrapIdentityIfNeeded(config)
            } catch (e: Throwable) {
                config.logger.log("Setup failed: $e.")
            }
        }
    }

    private fun notifyIntegrationsRemoteConfig(
        config: PostHogConfig,
        loader: PostHogRemoteConfig?,
        loaded: Boolean,
    ) {
        // under setupLock so it can't interleave with close/optOut/optIn, where some integrations
        // would otherwise reinstall themselves on a closed or opted-out client, and a reply from
        // a closed setup can't re-arm its integrations once the client is set up again
        withSetupLock {
            if (!isEnabled() || isOptedOut() || config !== this.config || loader !== remoteConfig) {
                return
            }
            val wasReplayActive = isSessionReplayActive() || config.replayNetworkState.isSessionRotationInProgress()
            config.integrations.forEach { integration ->
                try {
                    integration.onRemoteConfig(loaded)
                } catch (e: Throwable) {
                    config.logger.log("Integration ${integration.javaClass.name} onRemoteConfig failed: $e.")
                }
            }
            val observedEpoch = config.replayNetworkState.currentTransitionEpoch()
            val nowReplayActive = isSessionReplayActive()
            if (wasReplayActive && !nowReplayActive) {
                config.replayNetworkState.reconcileActiveState(
                    currentlyActiveFromInstance = false,
                    allowActivation = false,
                    observedTransitionEpoch = observedEpoch,
                )
            } else if (!wasReplayActive && nowReplayActive) {
                config.replayNetworkState.onReplayActivated()
            }
            config.replayNetworkState.notifyMirrorListener()
        }
    }

    private fun installIntegrations(
        resumeSessionReplay: Boolean,
        startSessionReplay: Boolean,
        surveys: List<Survey>?,
    ) {
        val config = config ?: return
        config.integrations.forEach {
            try {
                it.install(this)

                if (it is PostHogSessionReplayHandler) {
                    sessionReplayHandler = it

                    if (startSessionReplay) {
                        // setup() resumes the current session and optIn() has already started a new one
                        startSessionReplayInternal(resumeCurrent = resumeSessionReplay, rotateSession = false)
                    }
                    if (isSessionReplayActive()) {
                        config.replayNetworkState.onReplayActivated()
                    }
                } else if (it is PostHogSurveysHandler) {
                    surveysHandler = it
                    try {
                        surveys?.let(it::onSurveysLoaded)
                    } catch (e: Throwable) {
                        config.logger.log("Pushing cached surveys to integration failed: $e.")
                    }
                }
            } catch (e: Throwable) {
                config.logIntegrationFailure(it.javaClass.name, e)
            }
        }
        replayCrashIntegration?.let {
            try {
                it.install(this)
            } catch (e: Throwable) {
                config.logIntegrationFailure(it.javaClass.name, e)
            }
        }
    }

    private fun cachedSurveys(): List<Survey>? =
        try {
            remoteConfig?.getSurveys()
        } catch (e: Throwable) {
            safeLog("Reading cached surveys failed: $e.")
            null
        }

    private fun uninstallIntegrations() {
        stopSessionReplay()
        val config = config ?: return
        uninstallReplayCrashIntegration(config)
        config.integrations.forEach {
            try {
                it.uninstall()

                if (it is PostHogSessionReplayHandler) {
                    sessionReplayHandler = null
                } else if (it is PostHogSurveysHandler) {
                    surveysHandler = null
                }
            } catch (e: Throwable) {
                config.logger.log("Integration ${it.javaClass.name} failed to uninstall: $e.")
            }
        }
        // Autocapture linked above it later (a remote config turning it on) kept it from unlinking;
        // autocapture has unlinked now, so it's back on top.
        uninstallReplayCrashIntegration(config)
    }

    private fun uninstallReplayCrashIntegration(config: PostHogConfig) {
        try {
            replayCrashIntegration?.uninstall()
        } catch (e: Throwable) {
            config.logger.log("Integration ${PostHogReplayCrashIntegration::class.java.name} failed to uninstall: $e.")
        }
    }

    private fun legacyPreferences(
        config: PostHogConfig,
        serializer: PostHogSerializer,
    ) {
        val cachedPrefs = getPreferences().getValue(config.projectToken) as? String
        cachedPrefs?.let {
            try {
                serializer.deserialize<Map<String, Any>?>(it.reader())?.let { props ->
                    val anonymousId = props["anonymousId"] as? String
                    val distinctId = props["distinctId"] as? String

                    if (!anonymousId.isNullOrBlank()) {
                        this.anonymousId = anonymousId
                    }
                    if (!distinctId.isNullOrBlank()) {
                        this.distinctId = distinctId
                    }

                    getPreferences().remove(config.projectToken)
                }
            } catch (e: Throwable) {
                config.logger.log("Legacy cached prefs: $cachedPrefs failed to parse: $e.")
            }
        }
    }

    /**
     * Seeds the bootstrap distinct id on first launch only. Skipped once any identity is persisted
     * so a returning user is never reassigned.
     */
    private fun applyBootstrapIfNeeded(config: PostHogConfig) {
        val bootstrap = config.bootstrap ?: return
        val bootstrapId = bootstrap.distinctId
        if (bootstrapId.isNullOrBlank()) {
            return
        }

        // Self-guard like legacyPreferences: a failure here must only skip bootstrap seeding,
        // not abort the rest of setup() (queue start, integrations, flag reload).
        try {
            val preferences = getPreferences()
            // Persisted identity wins — never overwrite an existing anonymous id, and never
            // re-link traffic across a previous anon→identified merge.
            val persistedAnonymousId = preferences.getValue(ANONYMOUS_ID) as? String
            val persistedDistinctId = preferences.getValue(DISTINCT_ID) as? String
            val alreadyIdentified = preferences.getValue(IS_IDENTIFIED) as? Boolean == true

            if (!persistedAnonymousId.isNullOrBlank() ||
                !persistedDistinctId.isNullOrBlank() ||
                alreadyIdentified
            ) {
                return
            }

            if (bootstrap.isIdentifiedId) {
                // Already-identified user: seed the distinct id and mark identified, but leave the
                // anonymous id to generate on its own so device_id isn't derived from a real user id
                // (device_id survives reset() and would otherwise leak onto later users).
                this.distinctId = bootstrapId
                this.isIdentified = true
            } else {
                this.anonymousId = bootstrapId
            }
        } catch (e: Throwable) {
            config.logger.log("Applying bootstrap identity failed: $e.")
        }
    }

    /**
     * Reconciles a differing identified bootstrap against the local identity — fresh installs are
     * already seeded by [applyBootstrapIfNeeded]. Runs at the end of setup, after the initial flag
     * reload: [identify] needs the SDK enabled and captures an event.
     */
    private fun reconcileBootstrapIdentityIfNeeded(config: PostHogConfig) {
        val bootstrap = config.bootstrap ?: return
        if (!bootstrap.isIdentifiedId) {
            return
        }
        val bootstrapId = bootstrap.distinctId
        if (bootstrapId.isNullOrBlank() || !isEnabled()) {
            return
        }

        // Self-guard like applyBootstrapIfNeeded: the identity reads and identify() (which captures
        // an event) must not abort setup.
        try {
            if (distinctId == bootstrapId) {
                // Matching id with an identified bootstrap: upgrade an anonymous user to identified
                // without a redundant $identify or re-link (spec). A fresh-install seed is already
                // identified, so this only fires for a returning anonymous user with the same id.
                if (!isIdentified) {
                    this.isIdentified = true
                }
                return
            }
            if (isIdentified) {
                config.logger.log(
                    "Bootstrap distinctId differs from an already-identified user. The existing identity " +
                        "is preserved. Call reset() before reinitializing to switch users.",
                )
            } else {
                identify(bootstrapId)
            }
        } catch (e: Throwable) {
            config.logger.log("Reconciling bootstrap identity failed: $e.")
        }
    }

    public override fun close() {
        if (isEnabled()) config.notifyIntegrationsChanged()
        withSetupLock {
            try {
                if (!isEnabled()) {
                    return
                }

                bumpNetworkLifecycleGeneration(config)

                // flush pending events before tearing down so queued data isn't lost
                flush()

                enabled = false
                bumpNetworkLifecycleGeneration(config)

                config?.let { config ->
                    projectTokens.remove(config.projectToken)
                    uninstallIntegrations()
                }
                config?.let { cfg ->
                    cfg.replayNetworkState.onReplayDeactivated()
                    maxReplayActivationGeneration =
                        maxOf(maxReplayActivationGeneration, cfg.replayNetworkState.getReplayActivationGeneration())
                    maxStopGeneration =
                        maxOf(maxStopGeneration, cfg.replayNetworkState.getStopGeneration())
                    maxExplicitStopGeneration =
                        maxOf(maxExplicitStopGeneration, cfg.replayNetworkState.getExplicitStopGeneration())
                    cfg.replayNetworkState.bindMirrorChangeHook(null)
                    markReplayNetworkMirrorNotifyPending()
                }
                config?.replayNetworkCaptureProcessor?.shutdown()

                queue?.stop()
                replayQueue?.stop()
                logsQueue?.stop()
                aiQueue?.stop()
                pushSubscriptionManager?.close()
                pushSubscriptionManager = null

                featureFlagsCalled.clear()
                clearFeatureFlagsLoaded()
                lastScreenName = null
                clearWrapperBuilds()
                synchronized(replayDebugPropertiesLock) {
                    lastReplayDebugPropertiesAt = null
                    replayDebugClaimOutstanding = false
                }

                sessionIdChangedListener?.let { PostHogSessionManager.removeOnSessionIdChangedListener(it) }
                sessionIdChangedListener = null

                exceptionStepsBuffer?.clear()
                exceptionStepsBuffer = null

                endSession()
            } catch (e: Throwable) {
                config?.logger?.log("Close failed: $e.")
            }
        }
    }

    // An anonymousId generated while the preferences store was unavailable (see
    // PostHogPreferences.isAvailable): kept in memory only, so it cannot overwrite a persisted
    // id that was merely unreadable at the time. Guarded by anonymousLock.
    private var transientAnonymousId: String? = null

    @get:JvmName("getAnonymousIdInternal")
    private var anonymousId: String
        get() {
            var anonymousId: String?
            synchronized(anonymousLock) {
                // read availability before the value: if the store becomes readable in between,
                // this call stays on the transient path and the persisted id is never overwritten
                val preferencesAvailable = getPreferences().isAvailable()
                anonymousId = getPreferences().getValue(ANONYMOUS_ID) as? String
                if (anonymousId.isNullOrBlank()) {
                    anonymousId = transientAnonymousId ?: run {
                        var uuid = TimeBasedEpochGenerator.generate()
                        // when getAnonymousId method is available, pass-through the value for modification
                        config?.getAnonymousId?.let { uuid = it(uuid) }
                        uuid.toString()
                    }
                    if (preferencesAvailable) {
                        this.anonymousId = anonymousId ?: ""
                        transientAnonymousId = null
                    } else {
                        // an absent value is indistinguishable from an unreadable one, so persisting
                        // now could overwrite a returning user's id once the store unlocks
                        transientAnonymousId = anonymousId
                    }
                }
            }
            return anonymousId ?: ""
        }
        set(value) {
            getPreferences().setValue(ANONYMOUS_ID, value)
        }

    private var distinctId: String
        get() {
            return getPreferences().getValue(
                DISTINCT_ID,
                defaultValue = anonymousId,
            ) as? String ?: ""
        }
        set(value) {
            getPreferences().setValue(DISTINCT_ID, value)
        }

    private var isIdentified: Boolean = false
        get() {
            synchronized(identifiedLock) {
                if (!isIdentifiedLoaded) {
                    // read availability before the value (see the anonymousId getter)
                    val preferencesAvailable = getPreferences().isAvailable()
                    val value =
                        getPreferences().getValue(IS_IDENTIFIED) as? Boolean
                            ?: (distinctId != anonymousId)
                    if (preferencesAvailable) {
                        isIdentified = value
                        isIdentifiedLoaded = true
                    } else {
                        // the fallback was computed against a transient identity; assigning through
                        // the setter would buffer it and clobber the persisted value on unlock, and
                        // caching it would hide the persisted value for the process lifetime
                        field = value
                    }
                }
            }
            return field
        }
        set(value) {
            synchronized(identifiedLock) {
                field = value
                getPreferences().setValue(IS_IDENTIFIED, value)
            }
        }

    @Volatile
    private var appLanguage: String? = null

    private fun buildProperties(
        distinctId: String,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        appendSharedProps: Boolean = true,
        appendGroups: Boolean = true,
        // false for an event about a previous run, which must not carry the current user's state
        appendCurrentUserState: Boolean = true,
        timestamp: Date? = null,
        isIdentityEvent: Boolean = false,
        claimReplayDebugBundle: () -> Boolean = { false },
        readReplayDebugProperties: () -> Map<String, Any> = ::readReplayDebugProperties,
    ): MutableMap<String, Any> {
        val props = mutableMapOf<String, Any>()

        // Values the SDK sets itself. Registered super properties and then the caller's properties
        // override them below, and beforeSend has the final say. `$lib` and `$lib_version` are the
        // exception: they're filled last, as a pair (see fillLibraryIdentity).
        if (appendSharedProps) {
            config?.context?.getStaticContext()?.let {
                props.putAll(it)
            }

            config?.context?.getDynamicContext()?.let {
                props.putAll(it)
            }

            appLanguage?.let {
                props[APP_LANGUAGE] = it
            }

            if (appendCurrentUserState && config?.sendFeatureFlagEvent == true) {
                remoteConfig?.getLoadedFeatureFlags()?.let {
                    if (it.isNotEmpty()) {
                        val keys = mutableListOf<String>()
                        for (entry in it.entries) {
                            props["\$feature/${entry.key}"] = entry.value

                            // only add active feature flags; an empty variant reads as disabled
                            val active = entry.value != false && entry.value != ""

                            if (active) {
                                keys.add(entry.key)
                            }
                        }
                        props["\$active_feature_flags"] = keys
                    }
                }
            }

            if (appendCurrentUserState) {
                stampCachedScreenName(props)
                props["\$is_identified"] = isIdentified
            }
            // No `$process_person_profile`: person processing is sent as the `process_person_profile`
            // option, only when it's off (see optionsForEvent). A registered or caller
            // `$process_person_profile` wins over it when the send hoists the property.
        }

        val isSessionReplayActive = isSessionReplayActive()

        // Skip the getter when caller pre-attached an id: getActiveSessionId() can
        // silently rotate, and the caller's value wins via putAll either way.
        val propSessionId = properties?.get("\$session_id") as? String
        val sessionIdString =
            propSessionId?.takeIf { it.isNotBlank() }
                // An event about a previous run keeps only the session it brought, and doesn't read the current
                // one: the read can rotate an expired session.
                ?: if (appendCurrentUserState) PostHogSessionManager.getActiveSessionId()?.toString() else null

        sessionIdString?.let { tempSessionId ->
            props["\$session_id"] = tempSessionId
            // only Session replay needs $window_id
            if (!appendSharedProps && isSessionReplayActive) {
                // Session replay requires $window_id, so we set as the same as $session_id.
                // the backend might fall back to $session_id if $window_id is not present next.
                props["\$window_id"] = tempSessionId
            }
        }

        if (appendSharedProps) {
            // After session resolution so the debug snapshot never precedes a rotation triggered by
            // getActiveSessionId() above.
            props.putAll(sdkDebugProperties(sessionIdString, timestamp, claimReplayDebugBundle, readReplayDebugProperties))

            // Registered super properties win over everything the SDK set above.
            val registeredPrefs = if (appendCurrentUserState) getPreferences().getAll() else emptyMap()
            if (registeredPrefs.isNotEmpty()) {
                props.putAll(registeredPrefs)
            }
            if (isIdentityEvent) {
                props.remove("\$process_person_profile")
            }

            // Per-call values win over registered ones.
            userProperties?.let {
                props["\$set"] = it
            }

            userPropertiesSetOnce?.let {
                props["\$set_once"] = it
            }

            if (appendGroups) {
                // merge groups
                mergeGroups(groups)?.let {
                    props["\$groups"] = it
                }
            }
        }

        // Caller-supplied properties win over registered super properties and SDK-set values.
        val currentGroups = props["\$groups"] as? Map<*, *>
        properties?.let {
            props.putAll(it)
        }
        if (appendSharedProps) {
            putTypedValuesOverCaller(
                props,
                properties,
                userProperties,
                userPropertiesSetOnce,
                groups.takeIf { appendGroups },
                currentGroups,
            )
            // After the caller merge so a caller value can't re-enable GeoIP.
            if (config?.disableGeoIp == true) {
                props["\$geoip_disable"] = true
            }
        }

        // only Session replay needs distinct_id also in the props
        // remove after https://github.com/PostHog/posthog/pull/18954 gets merged
        val propDistinctId = props["distinct_id"] as? String
        if (!appendSharedProps && isSessionReplayActive && propDistinctId.isNullOrBlank()) {
            // distinctId is already validated hence not empty or blank
            props["distinct_id"] = distinctId
        }

        // Last, so it fills only what every layer above left unset. Session replay needs it too.
        config?.context?.getSdkInfo()?.let { fillLibraryIdentity(props, it) }

        return props
    }

    private fun readReplayDebugProperties(): Map<String, Any> =
        sessionReplayHandler?.debugProperties() ?: mapOf("\$recording_status" to "disabled")

    private fun sdkDebugProperties(
        sessionId: String?,
        timestamp: Date?,
        claimReplayDebugBundle: () -> Boolean,
        readReplayDebugProperties: () -> Map<String, Any> = ::readReplayDebugProperties,
    ): Map<String, Any> {
        val props = mutableMapOf<String, Any>()
        val managerStart = PostHogSessionManager.getSessionStartedAt()
        // The keys describe the SDK state when the event occurred. An explicit timestamp from before
        // this session started (a previous-process crash reported on this launch) did not occur here.
        if (timestamp != null && managerStart > 0 && timestamp.time < managerStart) {
            return props
        }
        val replayOff = isSessionReplayIntentionallyOff()
        val claimed = !replayOff && claimReplayDebugBundle()
        // Guarded separately from the session and queue keys below: those come from the session
        // manager and the queue, not from replay, so a handler that throws must not suppress them.
        try {
            val replayProps = if (replayOff) mapOf("\$recording_status" to "disabled") else readReplayDebugProperties()
            if (claimed) {
                props.putAll(replayProps)
            } else {
                REQUIRED_REPLAY_DEBUG_PROPERTY_KEYS.forEach { key -> replayProps[key]?.let { props[key] = it } }
            }
        } catch (e: Throwable) {
            props["\$sdk_debug_error_capturing_properties"] = e.toString().take(MAX_DEBUG_ERROR_LENGTH)
        }
        try {
            if (claimed) {
                sessionStart(sessionId, managerStart)?.let { props["\$sdk_debug_session_start"] = it }
            }
            queue?.backedUpSize?.let { props["\$sdk_debug_pending_queue_size"] = it }
        } catch (e: Throwable) {
            props["\$sdk_debug_error_capturing_properties"] = e.toString().take(MAX_DEBUG_ERROR_LENGTH)
        }
        return props
    }

    private fun currentTimeMillis(): Long = config?.dateProvider?.currentTimeMillis() ?: System.currentTimeMillis()

    private fun isWithinReplayDebugInterval(
        since: Long?,
        now: Long,
    ): Boolean = since != null && now - since < REPLAY_DEBUG_PROPERTIES_INTERVAL_MILLIS

    /**
     * Single outstanding claim, so a capture inside `beforeSend` can't also take it. It never expires
     * by age: the claiming capture already carries the bundle however long `beforeSend` takes, and
     * always releases on exit. The window starts at commit, on wall clock so a future-dated capture
     * can't hold it shut.
     */
    private fun claimReplayDebugPropertiesWindow(): Boolean {
        synchronized(replayDebugPropertiesLock) {
            if (replayDebugClaimOutstanding ||
                isWithinReplayDebugInterval(lastReplayDebugPropertiesAt, currentTimeMillis())
            ) {
                return false
            }
            replayDebugClaimOutstanding = true
            return true
        }
    }

    private fun commitReplayDebugPropertiesWindow() {
        synchronized(replayDebugPropertiesLock) {
            lastReplayDebugPropertiesAt = currentTimeMillis()
        }
    }

    private fun releaseReplayDebugPropertiesClaim() {
        synchronized(replayDebugPropertiesLock) {
            replayDebugClaimOutstanding = false
        }
    }

    // The manager's clock for its own session. A caller-supplied id (the RN/Flutter bridges) carries
    // its start in the UUIDv7 timestamp, the derivation posthog-js applies to a bootstrapped id.
    private fun sessionStart(
        sessionId: String?,
        managerStart: Long,
    ): Long? {
        if (sessionId == null || sessionId == PostHogSessionManager.peekSessionId()?.toString()) {
            return managerStart.takeIf { it > 0 }
        }
        val uuid =
            try {
                UUID.fromString(sessionId)
            } catch (e: IllegalArgumentException) {
                return null
            }
        if (uuid.version() != 7) return null
        return uuid.mostSignificantBits ushr 16
    }

    /**
     * The event's [options] over the wrapper-registered ones, plus `process_person_profile: false`
     * when the SDK doesn't process person profiles for this event, unless an option or a non-null
     * legacy `$process_person_profile` property in [properties] (per call or registered) already
     * says otherwise. Nothing is added otherwise: PostHog processes person profiles by default.
     * [personProcessingPending] counts a person processing change a wrapper build defers to its
     * send. An [isIdentityEvent] skips the registered `process_person_profile`. Returns a copy, so
     * `beforeSend` edits never reach the caller's map.
     */
    private fun optionsForEvent(
        options: Map<String, Any?>?,
        properties: Map<String, Any>,
        personProcessingPending: Boolean = false,
        isIdentityEvent: Boolean = false,
        // The person processing of the run the event describes, used instead of the current state.
        personProcessingOverride: Boolean? = null,
    ): MutableMap<String, Any?>? {
        val registered = getRegisteredOptions().let { if (isIdentityEvent) it - "process_person_profile" else it }
        val eventOptions =
            if (registered.isEmpty()) {
                options?.toMutableMap()
            } else {
                registered.toMutableMap<String, Any?>().apply { options?.let { putAll(it) } }
            }
        if ((personProcessingPending && config?.personProfiles != PersonProfiles.NEVER) ||
            (personProcessingOverride ?: hasPersonProcessing()) ||
            properties["\$process_person_profile"] != null
        ) {
            return eventOptions
        }
        val result = eventOptions ?: mutableMapOf()
        if (result["process_person_profile"] == null) {
            result["process_person_profile"] = false
        }
        return result
    }

    /**
     * Whether a `$set` sent with [options] surely updates the person: the setting is missing or a
     * Boolean `true`. Any other value, including a false one, might not, so it never records a hash.
     * Registered values don't apply to identity events, so only [options] counts.
     */
    private fun surelyProcessesPersonProfile(options: Map<String, Any?>?): Boolean {
        val value = options?.get("process_person_profile")
        return value == null || value == true
    }

    /**
     * Stamps `$screen_name = lastScreenName` into [props]. Called inside
     * the `appendSharedProps` block in [buildProperties] BEFORE
     * `properties?.putAll`, so a caller-supplied `$screen_name` (incl.
     * posthog-flutter's passthrough, explicit empty for intentional
     * "unset") overwrites this stamp on merge.
     */
    private fun stampCachedScreenName(props: MutableMap<String, Any>) {
        val cached = lastScreenName
        if (!cached.isNullOrEmpty()) {
            props["\$screen_name"] = cached
        }
    }

    public override fun capture(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        options: Map<String, Any?>?,
    ) {
        captureInternal(
            event,
            distinctId,
            properties,
            userProperties,
            userPropertiesSetOnce,
            groups,
            timestamp,
            options,
            aiLane = false,
        )
    }

    public override fun captureAi(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        options: Map<String, Any?>?,
    ): UUID? {
        if (!event.startsWith("\$ai_")) {
            config?.logger?.log("captureAi event $event doesn't start with \$ai_, so PostHog will drop it. Use capture for non-AI events.")
        }
        return captureInternal(
            event,
            distinctId,
            properties,
            userProperties,
            userPropertiesSetOnce,
            groups,
            timestamp,
            options,
            aiLane = true,
        )
    }

    /**
     * Hands [event] to [aiQueue], without its AI content when it is over the AI event limit, unless
     * it is still over the limit then, or the queue is shut down. Sizes are measured serialized and
     * before [PostHogConfig.encryption]. Runs on the caller's thread so captureAi can return null;
     * writing stops at the limit, but the properties JSON tree is built in full first. Logs the name
     * and size only: AI properties can hold prompts and media.
     */
    private fun queueAiEvent(
        aiQueue: PostHogQueue<PostHogEvent>,
        event: PostHogEvent,
    ): Boolean {
        val config = config ?: return false
        val limit = aiEventLimit?.maxEventBytes ?: return false
        val (fitted, bytes) =
            config.fitAiEvent(event, limit) ?: run {
                config.logger.log("Dropping AI event ${event.event} of more than $limit bytes, over the limit.")
                return false
            }
        if (fitted !== event) {
            config.logger.log("AI event ${event.event} is over the $limit byte limit, sending it without its content.")
        }
        if (!aiQueue.addMeasured(fitted, bytes)) {
            config.logger.log("Dropping AI event ${event.event} of $bytes bytes, the AI queue is shut down.")
            return false
        }
        return true
    }

    /**
     * Enriches and queues one event. Returns its uuid once it's handed to the queue, or null when
     * it isn't. [aiLane] sends it through the AI queue instead of the analytics (or replay) queue.
     * [personPropertiesHash], when set, is recorded or cleared once the event is queued, from the
     * event as sent; see [updatePersonPropertiesHashForQueuedEvent].
     */
    private fun captureInternal(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        options: Map<String, Any?>?,
        aiLane: Boolean,
        personPropertiesHash: String? = null,
    ): UUID? {
        // Tracked on this call rather than derived from the event, so it survives beforeSend renaming
        // or replacing the event.
        var claimedReplayDebugBundle = false
        val replayWrites =
            if (!aiLane && event == PostHogEventName.SNAPSHOT.event) {
                config?.replayNetworkCaptureProcessor?.startSnapshotCapture()
            } else {
                null
            }
        try {
            val prepared =
                prepareEvent(
                    event,
                    distinctId,
                    properties,
                    userProperties,
                    userPropertiesSetOnce,
                    groups,
                    timestamp,
                    options,
                    aiLane,
                    claimReplayDebugBundle = { claimReplayDebugPropertiesWindow().also { claimedReplayDebugBundle = it } },
                ) ?: return null
            // An AI event is measured on this thread but written later, so it gets its own nested
            // values: the caller reusing a list can't grow it past the size check.
            val postHogEvent = runBeforeSend(prepared.event, prepared.event.uuid, copyNested = aiLane)
            if (postHogEvent == null) {
                logDroppedEvent(event)
                return null
            }
            return enqueueEvent(postHogEvent, event, prepared.mergedProperties, aiLane) {
                if (claimedReplayDebugBundle) {
                    commitReplayDebugPropertiesWindow()
                }
                if (personPropertiesHash != null) {
                    updatePersonPropertiesHashForQueuedEvent(event, postHogEvent, personPropertiesHash)
                }
            }
        } catch (e: Throwable) {
            config?.logger?.log("Capture failed: $e.")
            return null
        } finally {
            replayWrites?.capturing = false
            if (claimedReplayDebugBundle) {
                releaseReplayDebugPropertiesClaim()
            }
        }
    }

    /**
     * An event enriched for capture, before the `beforeSend` chain runs.
     *
     * @property mergedProperties the enriched properties before the `$feature_flag_called`
     *   minimization, which the surveys handler reads.
     */
    private class PreparedEvent(
        val event: PostHogEvent,
        val mergedProperties: Map<String, Any>,
    )

    /**
     * What [buildEventForWrapper] decided from the call, read back by [sendBuiltEventForWrapper]:
     * the wrapper's hook can rename the event, and a build changes no SDK state.
     * [deferredReplayDebug] holds the replay debug values from the build, sent only if the send
     * claims the window; null when the event can't carry them.
     * [builtAsScreen] is true for a `$screen` build: a plain event the wrapper names `$screen` doesn't
     * move the current screen.
     */
    private class WrapperBuild(
        val deferredReplayDebug: Map<String, Any>?,
        val requiresPersonProcessing: Boolean,
        val sdkDistinctId: String,
        val resetGeneration: Long,
        val builtAsScreen: Boolean,
    )

    /**
     * Checks and enriches one event without running `beforeSend` or queueing it. Returns null when
     * the SDK wouldn't capture it. [claimReplayDebugBundle] is called only for events that may carry
     * the replay debug bundle.
     */
    private fun prepareEvent(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        options: Map<String, Any?>?,
        aiLane: Boolean,
        claimReplayDebugBundle: () -> Boolean,
        readReplayDebugProperties: () -> Map<String, Any> = ::readReplayDebugProperties,
        setFlagPersonProperties: Boolean = true,
        deferPersonProcessing: Boolean = false,
    ): PreparedEvent? {
        if (!isEnabled()) {
            return null
        }
        if (isOptedOut()) {
            config?.logger?.log("PostHog is in OptOut state.")
            return null
        }

        // A blank distinct ID falls back to the current one, like null, instead of PostHog dropping the event.
        val newDistinctId = distinctId?.takeIf { it.isNotBlank() } ?: this.distinctId

        // if the user isn't identified but passed userProperties, userPropertiesSetOnce or groups,
        // we should still enable person processing since this is intentional
        val requiresPersonProcessing = requiresPersonProcessing(userProperties, userPropertiesSetOnce, groups)
        if (requiresPersonProcessing && !deferPersonProcessing) {
            requirePersonProcessing("capture", ignoreMessage = true)
        }

        // Automatically set person properties for feature flags during capture event
        if (setFlagPersonProperties) {
            setPersonPropertiesForFlagsIfNeeded(userProperties, userPropertiesSetOnce)
        }

        if (newDistinctId.isBlank()) {
            config?.logger?.log("capture call not allowed, distinctId is invalid: $newDistinctId.")
            return null
        }

        // The AI lane always uses its own queue.
        val isSnapshotEvent = !aiLane && event == PostHogEventName.SNAPSHOT.event
        var groupIdentify = false
        if (event == PostHogEventName.GROUP_IDENTIFY.event) {
            groupIdentify = true
        }
        val isIdentityEvent = event in IDENTITY_EVENTS

        // Externally-built $exception events (e.g. the Flutter/RN bridge) carry only
        // serialized class names, so they are matched by name instead of isInstance.
        val ignored = config?.errorTrackingConfig?.ignoredExceptionTypes
        if (!ignored.isNullOrEmpty() &&
            event == PostHogEventName.EXCEPTION.event &&
            hasIgnoredTypeInExceptionList(properties, ignored)
        ) {
            config?.logger?.log(
                "Skipping \$exception: an entry in \$exception_list matches ignoredExceptionTypes",
            )
            return null
        }

        // An event about a previous run (a crash or kill found on this launch) belongs to that run's
        // user, so none of the current user's steps, registered properties or groups are attached.
        // Even for the current user: this run's screen, flags and properties don't describe the dead run,
        // and comparing users here would race an identify() landing before the properties are read.
        val isPreviousRunEvent = properties?.get(PREVIOUS_RUN_EVENT_KEY) == true
        // that run's person processing, if it was saved; the current user's state doesn't describe it
        val previousRunPersonProcessing = if (isPreviousRunEvent) properties?.get(PREVIOUS_RUN_PERSON_PROCESSING_KEY) as? Boolean else null

        // Attach the buffered exception steps to any $exception event (unless the caller
        // already supplied them), so externally-built exceptions (e.g. from the Flutter/RN
        // bridge) carry steps too, not only those captured via captureException(throwable).
        val stepsBuffer = exceptionStepsBuffer
        val effectiveProperties =
            if (isPreviousRunEvent) {
                properties?.minus(setOf(PREVIOUS_RUN_EVENT_KEY, PREVIOUS_RUN_PERSON_PROCESSING_KEY))
            } else if (event == PostHogEventName.EXCEPTION.event && stepsBuffer != null) {
                val mutableProperties = properties?.toMutableMap() ?: mutableMapOf()
                stepsBuffer.attachTo(mutableProperties)
                mutableProperties
            } else {
                properties
            }

        val buildMergedProperties = {
            buildProperties(
                newDistinctId,
                properties = effectiveProperties,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                groups = groups,
                // only append shared props if not a snapshot event
                appendSharedProps = !isSnapshotEvent,
                // only append groups if not a group identify event and not a snapshot
                appendGroups = !groupIdentify && !isPreviousRunEvent,
                appendCurrentUserState = !isPreviousRunEvent,
                timestamp = timestamp,
                isIdentityEvent = isIdentityEvent,
                claimReplayDebugBundle = { isReplayDebugEvent(event) && claimReplayDebugBundle() },
                readReplayDebugProperties = readReplayDebugProperties,
            )
        }
        // buildProperties can rotate the session, and the session listener runs before the replay
        // handler sees this event.
        val mergedProperties =
            if (event == PostHogEventName.SCREEN.event) {
                PostHogSessionManager.withScreenCaptureInFlight(buildMergedProperties)
            } else {
                buildMergedProperties()
            }

        val eventProperties = minimizeIfFeatureFlagCalled(event, mergedProperties)

        // Snapshots don't carry the SDK's person-processing option.
        val eventOptions =
            if (isSnapshotEvent) {
                options?.toMutableMap()
            } else {
                optionsForEvent(
                    options,
                    mergedProperties,
                    deferPersonProcessing && requiresPersonProcessing,
                    isIdentityEvent,
                    personProcessingOverride = previousRunPersonProcessing,
                )
            }

        // This capture's identity, kept through beforeSend.
        val uuid = TimeBasedEpochGenerator.generate()
        return PreparedEvent(newEvent(event, newDistinctId, eventProperties, timestamp, eventOptions, uuid), mergedProperties)
    }

    private fun logDroppedEvent(event: String) {
        val originalMessage = "PostHog event $event was dropped"
        val message =
            if (PostHogEventName.isUnsafeEditable(event)) {
                "$originalMessage. This can cause unexpected behavior."
            } else {
                originalMessage
            }
        config?.logger?.log(message)
    }

    /**
     * Queues [postHogEvent], already through `beforeSend`, on its lane and notifies the surveys
     * handler with [event] and [mergedProperties] from before the hook, and the replay handler with
     * [postHogEvent] as queued. Returns the event's
     * uuid when it's queued. [onQueued] runs right after the event is added to the analytics or AI
     * queue.
     */
    private fun enqueueEvent(
        postHogEvent: PostHogEvent,
        event: String,
        mergedProperties: Map<String, Any>,
        aiLane: Boolean,
        onQueued: () -> Unit = {},
    ): UUID? {
        if (isEmptyNameDropped(postHogEvent)) {
            return null
        }
        // Reevaluate if this is a snapshot event because the event might have been updated by the beforeSend hook
        val isSnapshotEvent = !aiLane && postHogEvent.event == PostHogEventName.SNAPSHOT.event
        // if this is a $snapshot event and $session_id is missing, don't process then event
        if (isSnapshotEvent && postHogEvent.properties?.get("\$session_id") == null) {
            config?.logger?.log("${postHogEvent.event} event dropped, because the \$session_id property is missing")
            return null
        }
        if (isSnapshotEvent || (!aiLane && event == PostHogEventName.SNAPSHOT.event)) {
            val onLeftMemory = config?.replayNetworkCaptureProcessor?.expectSnapshotWrite()
            // A renamed snapshot skips the replay queue and is never reported, so only the executor
            // fallback in releaseAfterQueuedWrites frees its bytes.
            if (isSnapshotEvent && onLeftMemory != null) {
                postHogEvent.leftMemoryCallback = onLeftMemory
            }
        }
        // Replay has its own queue
        if (isSnapshotEvent) {
            replayQueue?.add(postHogEvent)
            return postHogEvent.uuid
        }
        val targetQueue = if (aiLane) aiQueue ?: return null else queue
        var queued = false
        // beforeSend may have opted out
        val optedOut = isOptedOut()
        if (optedOut) {
            config?.logger?.log("PostHog is in OptOut state.")
        } else if (targetQueue != null) {
            // AI events are measured and admitted here rather than in the queue, so captureAi returns null
            queued =
                if (aiLane) {
                    queueAiEvent(aiQueue ?: return null, postHogEvent)
                } else {
                    targetQueue.add(postHogEvent)
                    true
                }
            if (queued) {
                onQueued()
            }
        }
        // The event is already queued, so a handler failure can't change the result or skip the other handler.
        // Notify surveys integration about the event
        try {
            surveysHandler?.onEvent(event, mergedProperties)
        } catch (e: Throwable) {
            config?.logger?.log("Surveys onEvent failed: $e.")
        }
        // Replay trigger groups match property filters, so like posthog-js they see the event as queued:
        // after the beforeSend hooks changed it, and not at all if a hook dropped it.
        if (!optedOut) {
            try {
                sessionReplayHandler?.onEvent(postHogEvent.event, postHogEvent.properties)
            } catch (e: Throwable) {
                config?.logger?.log("Session replay onEvent failed: $e.")
            }
        }
        return if (queued) postHogEvent.uuid else null
    }

    @PostHogInternal
    override fun buildEventForWrapper(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        options: Map<String, Any?>?,
        ai: Boolean,
        timestamp: Date?,
    ): PostHogEvent? {
        try {
            if (!isEnabled()) {
                return null
            }
            // The wrapper may drop the event after this, so state changes wait for the send.
            val builtAsScreen = !ai && event == PostHogEventName.SCREEN.event
            val eventProperties =
                if (builtAsScreen) {
                    val screenTitle = properties?.get("\$screen_name") as? String ?: return null
                    screenProperties(screenTitle, properties, cacheScreenName = false) ?: return null
                } else {
                    properties
                }
            // Read before the event takes its distinct ID, so a reset() or identify() during the build
            // makes the send see a different identity instead of pairing the old event with the new one.
            val sdkDistinctId = this.distinctId
            val buildResetGeneration = resetGeneration
            // One replay read for the build's required keys and the deferred bundle, so a replay
            // transition between them can't pair keys from two different states.
            val replayDebugSnapshot by lazy { runCatching { readReplayDebugProperties() } }
            val readReplayDebugSnapshot = { replayDebugSnapshot.getOrThrow() }
            val built =
                prepareEvent(
                    event,
                    distinctId,
                    eventProperties,
                    userProperties,
                    userPropertiesSetOnce,
                    groups,
                    timestamp,
                    options,
                    ai,
                    claimReplayDebugBundle = { false },
                    readReplayDebugProperties = readReplayDebugSnapshot,
                    setFlagPersonProperties = false,
                    deferPersonProcessing = true,
                )?.event ?: return null
            built.uuid?.let { uuid ->
                // Snapshotted now, so a new session during the round trip doesn't change them.
                val deferredReplayDebug =
                    if (isReplayDebugEvent(event)) {
                        sdkDebugProperties(
                            built.properties?.get("\$session_id") as? String,
                            built.timestamp,
                            claimReplayDebugBundle = { true },
                            readReplayDebugProperties = readReplayDebugSnapshot,
                        )
                            .filterKeys { it !in UNTHROTTLED_DEBUG_PROPERTY_KEYS }
                            .takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                val build =
                    WrapperBuild(
                        deferredReplayDebug = deferredReplayDebug,
                        requiresPersonProcessing = requiresPersonProcessing(userProperties, userPropertiesSetOnce, groups),
                        sdkDistinctId = sdkDistinctId,
                        resetGeneration = buildResetGeneration,
                        builtAsScreen = builtAsScreen,
                    )
                synchronized(pendingWrapperBuilds) {
                    pendingWrapperBuilds[uuid] = build
                    if (pendingWrapperBuilds.size > MAX_TRACKED_WRAPPER_EVENTS) {
                        pendingWrapperBuilds.remove(pendingWrapperBuilds.keys.first())
                    }
                }
            }
            return built
        } catch (e: Throwable) {
            config?.logger?.log("Capture failed: $e.")
            return null
        }
    }

    private fun clearWrapperBuilds() {
        synchronized(pendingWrapperBuilds) {
            pendingWrapperBuilds.clear()
        }
    }

    @PostHogInternal
    override fun sendBuiltEventForWrapper(
        event: PostHogEvent,
        ai: Boolean,
    ): UUID? {
        var claimedReplayDebugBundle = false
        try {
            var alreadySent = false
            val build =
                event.uuid?.let { uuid ->
                    synchronized(pendingWrapperBuilds) {
                        // Checked and recorded together, so two concurrent sends can't both queue it.
                        alreadySent = !sentWrapperEvents.add(uuid)
                        if (sentWrapperEvents.size > MAX_TRACKED_WRAPPER_EVENTS) {
                            sentWrapperEvents.remove(sentWrapperEvents.first())
                        }
                        pendingWrapperBuilds.remove(uuid)
                    }
                }
            if (alreadySent) {
                config?.logger?.log("Event ${event.uuid} was already sent.")
                return null
            }
            // Builds are cleared on setup() and close() and kept per instance, so this also drops an
            // event built by another instance or before a reconfigure.
            if (build == null) {
                config?.logger?.log("Event ${event.event} wasn't built by buildEventForWrapper on this setup, so it was dropped.")
                return null
            }
            if (!isEnabled()) {
                return null
            }
            if (isOptedOut()) {
                config?.logger?.log("PostHog is in OptOut state.")
                return null
            }
            // Person processing and flag person properties apply only while the SDK still has the
            // identity the event was built for: after a reset() or identify(), it belongs to the previous one.
            // A wrapper that moves the event to another distinct id moves its \$set to that person too.
            val sameIdentity =
                build.sdkDistinctId == this.distinctId &&
                    event.distinctId == build.sdkDistinctId &&
                    build.resetGeneration == resetGeneration
            if (sameIdentity && build.requiresPersonProcessing) {
                requirePersonProcessing("capture", ignoreMessage = true)
            }
            val uuid = event.uuid
            val properties = event.properties ?: mutableMapOf()
            if (sameIdentity) {
                @Suppress("UNCHECKED_CAST")
                setPersonPropertiesForFlagsIfNeeded(
                    properties["\$set"] as? Map<String, Any>,
                    properties["\$set_once"] as? Map<String, Any>,
                )
            }
            // A reset() since the build cleared the screen name, so the old one isn't restored.
            if (!ai && build.builtAsScreen && build.resetGeneration == resetGeneration && event.event == PostHogEventName.SCREEN.event) {
                (properties["\$screen_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { cacheScreenName(it) }
            }
            // The build added only the required replay debug keys. The window is claimed here, so a
            // built event the wrapper drops never holds or starts it. Eligibility and values come from
            // the build, since the wrapper's hook can rename the event and the session can change.
            val deferredReplayDebug = build.deferredReplayDebug
            if (deferredReplayDebug != null && claimReplayDebugPropertiesWindow()) {
                claimedReplayDebugBundle = true
                // Only keys the event lacks, so the wrapper's values win.
                deferredReplayDebug.forEach { (key, value) ->
                    if (!properties.containsKey(key)) {
                        properties[key] = value
                    }
                }
            }
            val builtEvent = if (event.properties == null) event.copy(properties = properties) else event
            // Copied before the hooks run, which can change the map in place.
            val handlerProperties =
                if (surveysHandler != null || sessionReplayHandler != null) properties.toMap() else emptyMap()
            // As in captureInternal: an AI event is measured now but written later.
            val postHogEvent = runBeforeSend(builtEvent, uuid, copyNested = ai)
            if (postHogEvent == null) {
                logDroppedEvent(builtEvent.event)
                return null
            }
            return enqueueEvent(postHogEvent, builtEvent.event, handlerProperties, ai) {
                if (claimedReplayDebugBundle) {
                    commitReplayDebugPropertiesWindow()
                }
            }
        } catch (e: Throwable) {
            config?.logger?.log("Capture failed: $e.")
            return null
        } finally {
            if (claimedReplayDebugBundle) {
                releaseReplayDebugPropertiesClaim()
            }
        }
    }

    override fun captureException(
        throwable: Throwable,
        properties: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
        if (!isEnabled()) {
            return
        }

        try {
            if (isIgnoredThrowable(throwable)) {
                return
            }

            val exceptionProperties =
                throwableCoercer.fromThrowableToPostHogProperties(
                    throwable,
                    inAppIncludes = config?.errorTrackingConfig?.inAppIncludes ?: listOf(),
                    inAppExcludes = config?.errorTrackingConfig?.inAppExcludes ?: listOf(),
                    releaseIdentifier = config?.releaseIdentifier,
                )

            properties?.let {
                exceptionProperties.putAll(it)
            }

            // $exception_steps are attached in capture() for all $exception events,
            // so externally-built exceptions (e.g. the Flutter/RN bridge) get them too.
            capture(PostHogEventName.EXCEPTION.event, properties = exceptionProperties, options = options)
        } catch (e: Throwable) {
            // we swallow all exceptions that the SDK has thrown by trying to convert
            // a captured exception to a PostHog exception event
            config?.logger?.log("captureException has thrown an exception: $e.")
        }
    }

    private fun hasIgnoredTypeInExceptionList(
        properties: Map<String, Any>?,
        ignored: List<Class<out Throwable>>,
    ): Boolean {
        val exceptionList = properties?.get("\$exception_list") as? List<*> ?: return false
        val ignoredNames = ignored.map { it.name }
        return exceptionList.any { entry ->
            val exception = entry as? Map<*, *> ?: return@any false
            val type = exception["type"] as? String ?: return@any false
            val module = exception["module"] as? String
            // module + type rejoins the runtime class name ThrowableCoercer split apart
            val className = if (module.isNullOrEmpty()) type else "$module.$type"
            className in ignoredNames
        }
    }

    override fun addExceptionStep(
        message: String,
        properties: Map<String, Any>?,
    ) {
        try {
            if (!isEnabled()) {
                return
            }
            if (isOptedOut()) {
                return
            }
            val buffer = exceptionStepsBuffer ?: return
            // Record synchronously on the calling thread (no background dispatch): a step
            // recorded immediately before a crash must already be buffered when the
            // uncaught-exception handler captures it. The work is bounded and cheap.
            buffer.add(message, Date(), properties)
        } catch (e: Throwable) {
            // recording must never throw into the host app, even via a host-supplied logger
            safeLog("addExceptionStep has thrown an exception: $e.")
        }
    }

    public override fun captureLog(
        message: String,
        severity: PostHogLogSeverity,
        attributes: Map<String, Any>?,
        traceId: String?,
        spanId: String?,
        traceFlags: Int?,
    ) {
        captureLogInternal(message, severity, attributes, traceId, spanId, traceFlags)
    }

    /**
     * Shared implementation behind [captureLog] and the [logger] facade.
     * Builds a record from the call-site arguments + capture-time context
     * (distinctId, sessionId, screenName, app state, active feature flag
     * keys), runs the `beforeSend` chain, and enqueues to the logs queue.
     *
     * No-ops when the SDK is disabled or opted-out.
     */
    private fun captureLogInternal(
        message: String,
        severity: PostHogLogSeverity,
        attributes: Map<String, Any>?,
        traceId: String?,
        spanId: String?,
        traceFlags: Int?,
    ) {
        try {
            if (!isEnabled()) return
            val cfg = config ?: return
            if (isOptedOut()) return
            if (message.isBlank()) return

            // Filter + sort done inside PostHogRemoteConfig's existing lock
            // to avoid an unnecessary value-map copy on the hot capture path.
            val featureFlagKeys = remoteConfig?.getActiveFeatureFlagKeys() ?: emptyList()

            val record =
                PostHogLogRecord(
                    body = message,
                    level = severity,
                    // Defensive deep copy — caller may reuse the map (and any
                    // nested maps/lists inside it); the serializer reads it
                    // later on the logs executor thread.
                    attributes = attributes?.let { deepCopyAttributes(it) } ?: emptyMap(),
                    traceId = traceId,
                    spanId = spanId,
                    traceFlags = traceFlags,
                    distinctId = distinctId.takeIf { it.isNotBlank() },
                    sessionId = PostHogSessionManager.getActiveSessionId()?.toString(),
                    screenName = lastScreenName,
                    featureFlagKeys = featureFlagKeys,
                    appState = if (PostHogSessionManager.isAppInBackgroundSnapshot()) "background" else "foreground",
                    timeUnixNano = PostHogLogRecord.nanosNow(cfg.dateProvider),
                )

            val sendable =
                cfg.logs.runBeforeSend(record) { e ->
                    safeLog("Error in beforeSend function: ${e.javaClass.simpleName}")
                } ?: return

            // Rate cap fires after `beforeSend` so records dropped by the
            // caller don't consume the window budget — the cap reflects what
            // the SDK would actually send, not what the caller asked us to
            // try to send.
            if (!acquireLogsRateCap(cfg)) return

            logsQueue?.add(sendable)
        } catch (e: Throwable) {
            // Only the throwable class — a hook's exception message can embed
            // user log bodies / attributes (PII).
            safeLog("captureLog failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Recursive shallow-immutable copy of arbitrarily nested log attributes.
     * Maps, lists, sets, and arrays are duplicated so caller mutations after
     * `captureLog` returns can't race the serializer on the logs executor.
     * Leaves (strings, numbers, bools, opaque objects) are shared since they
     * are either immutable or treated as immutable by the wire format.
     */
    @Suppress("UNCHECKED_CAST")
    private fun deepCopyAttributes(map: Map<String, Any>): Map<String, Any> {
        val copy = LinkedHashMap<String, Any>(map.size)
        for ((k, v) in map) copy[k] = deepCopyValue(v)
        return copy
    }

    @Suppress("UNCHECKED_CAST")
    private fun deepCopyValue(value: Any): Any =
        when (value) {
            is Map<*, *> -> deepCopyAttributes(value as Map<String, Any>)
            is List<*> -> value.map { it?.let(::deepCopyValue) }
            is Set<*> -> value.map { it?.let(::deepCopyValue) }.toSet()
            is Array<*> -> value.map { it?.let(::deepCopyValue) }.toTypedArray()
            else -> value
        }

    /**
     * Invokes `config.logger.log` swallowing any throwable — guards against a
     * user-supplied logger that throws from inside a `catch` block (which
     * would otherwise escape `captureLog`/`captureLogs` and surface to the
     * caller). Guaranteed not to throw.
     */
    private fun safeLog(message: String) {
        try {
            config?.logger?.log(message)
        } catch (e: Throwable) {
            // The user-supplied logger threw. Fall back to the JVM's default
            // stack-trace stream (stderr on JVM, logcat on Android) so the
            // double-failure is at least visible if anyone goes looking.
            // `printStackTrace` itself can throw on a broken `Throwable` impl
            // or a closed stderr — the outer catch makes the contract above
            // ("guaranteed not to throw") actually hold.
            try {
                e.printStackTrace()
            } catch (_: Throwable) {
                // Nowhere left to write — give up silently rather than
                // crash the calling captureLog.
            }
        }
    }

    /**
     * Tumbling-window rate cap for log capture. Returns `true` if the call
     * is allowed, `false` if the window's budget is exhausted. Non-positive
     * `rateCapMaxLogs` or `rateCapWindowSeconds` disable the cap.
     */
    private fun acquireLogsRateCap(cfg: PostHogConfig): Boolean {
        synchronized(logsRateCapLock) {
            // Reads of the config knobs happen under the same lock that
            // protects the window state so a `(max, windowSeconds)` pair is
            // either entirely pre-update or entirely post-update, never a
            // torn mix if a caller mutates them concurrently.
            val max = cfg.logs.rateCapMaxLogs
            val windowSeconds = cfg.logs.rateCapWindowSeconds
            if (max <= 0 || windowSeconds <= 0) return true

            val now = cfg.dateProvider.currentTimeMillis()
            val windowMillis = windowSeconds * 1000L
            if (now - logsRateCapWindowStartMillis >= windowMillis) {
                logsRateCapWindowStartMillis = now
                logsRateCapWindowCount = 1
                return true
            }
            if (logsRateCapWindowCount >= max) return false
            logsRateCapWindowCount++
            return true
        }
    }

    // Whether the persisted OPT_OUT value has been resolved into config.optOut. Resolution is
    // deferred until the preferences store is readable (it is not in Direct Boot), gating on the
    // developer-supplied config.optOut default until then. Guarded by optOutLock.
    @Volatile
    private var optOutLoaded = false

    private fun isOptedOut(): Boolean {
        val config = this.config ?: return true
        // The host owns consent: config.optOut is the truth, and a value this SDK stored on an
        // earlier launch must not outrank it.
        if (!config.persistOptOut) {
            return config.optOut
        }
        if (!optOutLoaded) {
            synchronized(optOutLock) {
                if (!optOutLoaded && getPreferences().isAvailable()) {
                    (getPreferences().getValue(OPT_OUT, defaultValue = config.optOut) as? Boolean)?.let {
                        config.optOut = it
                    }
                    optOutLoaded = true
                }
            }
        }
        return config.optOut
    }

    public override fun optIn() {
        if (!isEnabled()) {
            return
        }

        // read before setupLock: getSurveys() takes remoteConfigLock, which the remote config
        // thread can hold while it waits on setupLock
        val surveys = cachedSurveys()

        // under setupLock so the consent write and its integration transition apply together:
        // a concurrent optOut can't land between them and leave integrations out of step
        withSetupLock {
            // close() may have run since the isEnabled() check above
            if (!isEnabled()) {
                return
            }
            val wasOptedOut = isOptedOut()
            synchronized(optOutLock) {
                config?.optOut = false
                if (config?.persistOptOut != false) {
                    getPreferences().setValue(OPT_OUT, false)
                }
                // an explicit runtime choice; the deferred read must not override it
                optOutLoaded = true
            }

            if (wasOptedOut) {
                bumpNetworkLifecycleGeneration(config)
                config?.replayNetworkCaptureProcessor?.clearPending()
                // rotate even if the linked flag or remote config then holds replay off, so a later start
                // doesn't resume the session that was active while opted out
                if (sessionReplayWanted) {
                    PostHogSessionManager.endSession()
                    PostHogSessionManager.startSession()
                }
                bumpNetworkLifecycleGeneration(config)
                installIntegrations(resumeSessionReplay = false, startSessionReplay = sessionReplayWanted, surveys = surveys)
                // the uninstall on optOut dropped the stop hold with the rest of the handler's state; put it
                // back before the remote config below, or any later automatic start, can restart replay the
                // app had stopped
                if (!sessionReplayWanted) {
                    sessionReplayHandler?.onStopRequested()
                }
                // install re-arms each integration from local config; re-apply the cached remote
                // config (e.g. exception autocapture turned off remotely) instead of waiting for a reload
                if (remoteConfig?.hasRemoteConfigFetched() == true) {
                    config?.let { notifyIntegrationsRemoteConfig(it, remoteConfig, loaded = true) }
                }
                config?.replayNetworkState?.notifyMirrorListener()
            }
        }

        // Re-arm integrations that stood down while opted out (e.g. push refetches the token and
        // re-registers, since a logout unregister cleared it and opt-in alone leaves it unsubscribed).
        // Gated on the opt-in capability interface so the public PostHogIntegration contract is unchanged.
        config?.integrations?.filterIsInstance<PostHogOptInReceiver>()?.forEach { receiver ->
            try {
                receiver.onOptIn()
            } catch (e: Throwable) {
                safeLog("Integration ${receiver.javaClass.name} failed to handle opt-in: $e.")
            }
        }
    }

    public override fun optOut() {
        if (!isEnabled()) {
            return
        }

        // under setupLock for the same reason as optIn
        withSetupLock {
            if (!isEnabled()) {
                return
            }
            bumpNetworkLifecycleGeneration(config)
            val wasOptedOut = isOptedOut()
            if (!wasOptedOut) config.notifyIntegrationsChanged()
            synchronized(optOutLock) {
                config?.optOut = true
                if (config?.persistOptOut != false) {
                    getPreferences().setValue(OPT_OUT, true)
                }
                optOutLoaded = true
                exceptionStepsBuffer?.clear()
            }
            bumpNetworkLifecycleGeneration(config)
            config?.replayNetworkState?.onReplayDeactivated()

            if (!wasOptedOut) {
                uninstallIntegrations()
            }
            config?.replayNetworkState?.notifyMirrorListener()
        }
        // Clear cached identity-token state so a stale token/401 flag isn't reused after
        // re-opting-in; the send guard in the manager already blocks sends while opted out.
        pushSubscriptionManager?.onOptOut()
    }

    /**
     * Is Opt Out
     */
    public override fun isOptOut(): Boolean {
        if (!isEnabled()) {
            return true
        }
        return isOptedOut()
    }

    /**
     * Records a screen view by capturing a `$screen` event with [screenTitle].
     *
     * The title is also cached and automatically attached as `$screen_name` to
     * every subsequent event (until [reset] or [close] clears it).
     *
     * To override the auto-attached value on a specific event, pass `$screen_name`
     * in that event's `properties` on the next [capture] call.
     *
     * @param screenTitle the screen name to record. It takes precedence over a `$screen_name`
     *   key in [properties].
     * @param properties additional properties to attach to this `$screen` event
     */
    public override fun screen(
        screenTitle: String,
        properties: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
        if (!isEnabled()) {
            return
        }

        val props = screenProperties(screenTitle, properties) ?: return

        capture(PostHogEventName.SCREEN.event, properties = props, options = options)
    }

    /**
     * Caches [screenTitle], trimmed, as the current screen and returns [properties] with it as
     * `$screen_name`. Returns null for a blank title.
     */
    private fun screenProperties(
        screenTitle: String,
        properties: Map<String, Any>?,
        cacheScreenName: Boolean = true,
    ): MutableMap<String, Any>? {
        val trimmedTitle = screenTitle.trim()
        if (trimmedTitle.isEmpty()) {
            return null
        }

        if (cacheScreenName) {
            cacheScreenName(trimmedTitle)
        }

        val props = mutableMapOf<String, Any>()
        properties?.let {
            props.putAll(it)
        }

        // The title wins over a caller-supplied $screen_name, matching the cached value.
        props["\$screen_name"] = trimmedTitle
        return props
    }

    // Cache for capture-time context snapshot on log records and for the
    // $screen_name auto-attach on subsequent events (see buildProperties).
    private fun cacheScreenName(screenName: String) {
        if (lastScreenName != screenName) config.notifyIntegrationsChanged()
        this.lastScreenName = screenName
    }

    public override fun alias(
        alias: String,
        options: Map<String, Any?>?,
    ) {
        if (!isEnabled()) {
            return
        }

        if (!requirePersonProcessing("alias")) {
            return
        }

        // Resolved once and passed to capture too, so the envelope and the property can't diverge
        // under a concurrent identify(). Guarded because a custom getAnonymousId may throw.
        val sourceDistinctId =
            try {
                distinctId
            } catch (e: Throwable) {
                config?.logger?.log("alias call failed to resolve distinctId: $e.")
                return
            }

        val props = mutableMapOf<String, Any>()
        props["alias"] = alias
        // The source identity is also duplicated into the properties so consumers that only
        // read the event properties can resolve both sides of the alias linkage.
        props["distinct_id"] = sourceDistinctId

        capture(PostHogEventName.CREATE_ALIAS.event, distinctId = sourceDistinctId, properties = props, options = options)
    }

    public override fun captureFeatureView(
        flag: String,
        flagVariant: String?,
    ) {
        if (!isEnabled()) {
            return
        }
        val props = mutableMapOf<String, Any>()
        props["feature_flag"] = flag

        val variant = flagVariant ?: getFeatureFlag(flag, sendFeatureFlagEvent = false) ?: true
        if (variant is String) {
            props["feature_flag_variant"] = variant
        }

        val userProperties = mapOf("\$feature_view/$flag" to variant)

        capture(
            event = PostHogEventName.FEATURE_VIEW.event,
            properties = props,
            userProperties = userProperties,
        )
    }

    public override fun captureFeatureInteraction(
        flag: String,
        flagVariant: String?,
    ) {
        if (!isEnabled()) {
            return
        }
        val props = mutableMapOf<String, Any>()
        props["feature_flag"] = flag

        val variant = flagVariant ?: getFeatureFlag(flag, sendFeatureFlagEvent = false) ?: true
        if (variant is String) {
            props["feature_flag_variant"] = variant
        }

        val userProperties = mapOf("\$feature_interaction/$flag" to variant)

        capture(
            PostHogEventName.FEATURE_INTERACTION.event,
            properties = props,
            userProperties = userProperties,
        )
    }

    /**
     * Returns fresh default device and app properties for feature flag evaluation.
     */
    private fun getDefaultPersonProperties(): Map<String, Any> {
        if (!isEnabled()) return emptyMap()
        if (config?.setDefaultPersonProperties != true) return emptyMap()

        return config?.context?.personPropertiesContext() ?: emptyMap()
    }

    private fun setPersonPropertiesForFlagsIfNeeded(
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>? = null,
    ) {
        if (userProperties.isNullOrEmpty() && userPropertiesSetOnce.isNullOrEmpty()) return

        val allProperties = mutableMapOf<String, Any>()
        userPropertiesSetOnce?.let {
            allProperties.putAll(userPropertiesSetOnce)
        }
        userProperties?.let {
            // User properties override setOnce properties
            allProperties.putAll(userProperties)
        }

        remoteConfig?.setPersonPropertiesForFlags(allProperties)
    }

    private fun setGroupPropertiesForFlagsIfNeeded(
        type: String,
        groupProperties: Map<String, Any>?,
    ) {
        if (groupProperties.isNullOrEmpty()) return

        remoteConfig?.setGroupPropertiesForFlags(type, groupProperties)
    }

    public override fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
    ) {
        identify(distinctId, userProperties, userPropertiesSetOnce, options = null)
    }

    public override fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
        if (!isEnabled()) {
            return
        }

        if (!requirePersonProcessing("identify")) {
            return
        }

        if (distinctId.isBlank()) {
            config?.logger?.log("identify call not allowed, distinctId is invalid: $distinctId.")
            return
        }

        val previousDistinctId = this.distinctId

        val props = mutableMapOf<String, Any>()

        if (config?.reuseAnonymousId != true) {
            val anonymousId = this.anonymousId
            if (anonymousId.isNotBlank()) {
                props["\$anon_distinct_id"] = anonymousId
            } else {
                config?.logger?.log("identify called with invalid anonymousId: $anonymousId.")
            }
        }

        val hasDifferentDistinctId = previousDistinctId != distinctId

        // Read isIdentified, decide the transition, and persist it atomically so two concurrent
        // identify() calls on an anonymous user can't both observe isIdentified == false and each
        // emit a person-processed event for the same identity transition. isIdentified must also be
        // set before capture() below, which reads it during event enrichment.
        val shouldIdentify: Boolean
        val shouldTransitionToIdentified: Boolean
        synchronized(identifiedLock) {
            val alreadyIdentified = isIdentified
            shouldIdentify = hasDifferentDistinctId && !alreadyIdentified
            shouldTransitionToIdentified = !hasDifferentDistinctId && !alreadyIdentified
            if (shouldIdentify || shouldTransitionToIdentified) {
                isIdentified = true
            }
        }

        if (shouldIdentify || shouldTransitionToIdentified) config.notifyIntegrationsChanged()

        if (shouldIdentify) {
            captureInternal(
                PostHogEventName.IDENTIFY.event,
                distinctId = distinctId,
                properties = props,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                groups = null,
                timestamp = null,
                options = options,
                aiLane = false,
                personPropertiesHash = personPropertiesHashToRecord(distinctId, userProperties, userPropertiesSetOnce, options),
            )

            if (config?.reuseAnonymousId != true) {
                // We keep the AnonymousId to be used by flags calls and identify to link the previousId
                if (previousDistinctId.isNotBlank()) {
                    this.anonymousId = previousDistinctId
                } else {
                    config?.logger?.log("identify called with invalid former distinctId: $previousDistinctId.")
                }
            }
            this.distinctId = distinctId
            // again now the new distinct id is stored: the call above ran before it was
            config.notifyIntegrationsChanged()

            // Automatically set person properties for feature flags during identify() call
            setPersonPropertiesForFlagsIfNeeded(userProperties, userPropertiesSetOnce)

            // See the setup() call site: hydrate opt-out before the manager reads the raw config field.
            isOptedOut()
            pushSubscriptionManager?.resendIfDistinctIdChanged()

            // only because of testing in isolation, this flag is always enabled
            if (reloadFeatureFlags) {
                reloadFeatureFlags()
            }
            // we need to make sure the user props update is for the same user
            // otherwise they have to reset and identify again
        } else if (shouldTransitionToIdentified) {
            // Matching id while still anonymous (e.g. a non-identified bootstrap seeded the same
            // id): upgrade to identified and emit one person-processed $set — there is no
            // anonymous id to merge, so no $identify (matches posthog-js).
            // isIdentified was already set above under identifiedLock.
            this.distinctId = distinctId
            config.notifyIntegrationsChanged()

            setPersonPropertiesForFlagsIfNeeded(userProperties, userPropertiesSetOnce)

            // The transition event must fire even when an identical property call was cached
            // earlier, so it skips the duplicate check and only records the hash once queued.
            captureInternal(
                PostHogEventName.SET.event,
                distinctId = distinctId,
                properties = null,
                userProperties = userProperties ?: emptyMap(),
                userPropertiesSetOnce = userPropertiesSetOnce ?: emptyMap(),
                groups = null,
                timestamp = null,
                options = options,
                aiLane = false,
                personPropertiesHash = personPropertiesHashToRecord(distinctId, userProperties, userPropertiesSetOnce, options),
            )

            // The identified state itself is not part of the flags request; reload only when the
            // caller supplied properties that can affect flag evaluation.
            if ((userProperties?.isNotEmpty() == true || userPropertiesSetOnce?.isNotEmpty() == true) && reloadFeatureFlags) {
                reloadFeatureFlags()
            }
        } else if (!hasDifferentDistinctId && (userProperties?.isNotEmpty() == true || userPropertiesSetOnce?.isNotEmpty() == true)) {
            val hash =
                personPropertiesHashIfChanged(
                    distinctId,
                    userProperties,
                    userPropertiesSetOnce,
                    options,
                    "A duplicate identify call was made with the same properties. The \$set event has been ignored.",
                )
            if (hash != null) {
                captureInternal(
                    PostHogEventName.SET.event,
                    distinctId = distinctId,
                    properties = null,
                    userProperties = userProperties,
                    userPropertiesSetOnce = userPropertiesSetOnce,
                    groups = null,
                    timestamp = null,
                    options = options,
                    aiLane = false,
                    personPropertiesHash = hash,
                )
            }
            // Note we don't reload flags on property changes as these get processed async
        } else {
            config?.logger?.log("already identified with id: $distinctId.")
        }
    }

    public override fun setPersonProperties(
        userPropertiesToSet: Map<String, Any>?,
        userPropertiesToSetOnce: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
        if (!isEnabled()) {
            return
        }

        if (userPropertiesToSet.isNullOrEmpty() && userPropertiesToSetOnce.isNullOrEmpty()) {
            return
        }

        if (!requirePersonProcessing("setPersonProperties")) {
            return
        }

        val currentDistinctId = this.distinctId

        val hash =
            personPropertiesHashIfChanged(
                currentDistinctId,
                userPropertiesToSet,
                userPropertiesToSetOnce,
                options,
                "A duplicate setPersonProperties call was made with the same properties. It has been ignored.",
            ) ?: return

        // Update person properties for flags (setOnce properties are applied first, then set properties override)
        val allProperties = mutableMapOf<String, Any>()
        userPropertiesToSetOnce?.let { allProperties.putAll(it) }
        userPropertiesToSet?.let { allProperties.putAll(it) }
        if (allProperties.isNotEmpty()) {
            setPersonPropertiesForFlags(allProperties, reloadFeatureFlags = false)
        }

        // Send the $set event
        captureInternal(
            PostHogEventName.SET.event,
            distinctId = currentDistinctId,
            properties = null,
            userProperties = userPropertiesToSet,
            userPropertiesSetOnce = userPropertiesToSetOnce,
            groups = null,
            timestamp = null,
            options = options,
            aiLane = false,
            personPropertiesHash = hash,
        )
    }

    /**
     * Computes a hash for deduplicating setPersonProperties calls.
     * Similar to the JS SDK, this creates a JSON string representation of the properties.
     * Keys are sorted recursively to ensure deterministic hashing regardless of map insertion order.
     */
    private fun getPersonPropertiesHash(
        distinctId: String,
        userPropertiesToSet: Map<String, Any>?,
        userPropertiesToSetOnce: Map<String, Any>?,
    ): String? {
        // Gson throws on values such as Double.NaN, and deeply nested properties can overflow the
        // recursive sort. A string fallback could equate different values (1 and "1"), so an update
        // that cannot be hashed has no hash and is never deduplicated.
        return try {
            // Sort keys recursively to ensure deterministic hashing regardless of map insertion order.
            // An empty map hashes like a missing one, as both send no properties.
            val sortedSet = userPropertiesToSet?.takeIf { it.isNotEmpty() }?.let { sortMapRecursively(it) }
            val sortedSetOnce = userPropertiesToSetOnce?.takeIf { it.isNotEmpty() }?.let { sortMapRecursively(it) }

            // Create a consistent JSON-like string representation similar to JS SDK's jsonStringify
            val hashData =
                sortedMapOf(
                    "distinct_id" to distinctId,
                    "userPropertiesToSet" to sortedSet,
                    "userPropertiesToSetOnce" to sortedSetOnce,
                )
            config?.serializer?.serializeObject(hashData)
        } catch (e: Throwable) {
            config?.logger?.log("Failed to hash person properties for deduplication: $e.")
            null
        }
    }

    /**
     * The hash to record once an update sent with [options] is queued, skipping the duplicate check.
     * An update that may not process the person (see [surelyProcessesPersonProfile]) gets
     * [UNHASHABLE_PERSON_PROPERTIES], so queueing it clears the stored hash.
     */
    private fun personPropertiesHashToRecord(
        distinctId: String,
        userPropertiesToSet: Map<String, Any>?,
        userPropertiesToSetOnce: Map<String, Any>?,
        options: Map<String, Any?>?,
    ): String {
        if (!surelyProcessesPersonProfile(options)) return UNHASHABLE_PERSON_PROPERTIES
        return getPersonPropertiesHash(distinctId, userPropertiesToSet, userPropertiesToSetOnce)
            ?: UNHASHABLE_PERSON_PROPERTIES
    }

    /**
     * Returns the hash of this person-properties update, or null when it matches the last update
     * that was queued (a duplicate call), logging the provided message. The hash is not stored here:
     * [updatePersonPropertiesHashForQueuedEvent] stores it once the event is queued. An update sent
     * with [options] that may not process the person is never a duplicate: it gets
     * [UNHASHABLE_PERSON_PROPERTIES], so queueing it clears the stored hash and a later update back
     * to the previous properties is sent too.
     */
    private fun personPropertiesHashIfChanged(
        distinctId: String,
        userPropertiesToSet: Map<String, Any>?,
        userPropertiesToSetOnce: Map<String, Any>?,
        options: Map<String, Any?>?,
        duplicateLogMessage: String,
    ): String? {
        if (!surelyProcessesPersonProfile(options)) return UNHASHABLE_PERSON_PROPERTIES
        val hash =
            getPersonPropertiesHash(distinctId, userPropertiesToSet, userPropertiesToSetOnce)
                ?: return UNHASHABLE_PERSON_PROPERTIES

        synchronized(cachedPersonPropertiesLock) {
            if (cachedPersonPropertiesHash == hash) {
                config?.logger?.log(duplicateLogMessage)
                return null
            }
        }
        return hash
    }

    /**
     * Runs once [queuedEvent] is queued; a dropped event leaves the hash alone. The event as sent,
     * after `beforeSend`, decides: an update that keeps its name, its distinct id and its `$set` and
     * `$set_once` payload, and whose `process_person_profile` option (or, when that is missing or null,
     * the legacy `$process_person_profile` property) is missing or the Boolean `true`, surely
     * processes the person, so its hash is recorded. Anything else may not have sent these properties
     * to the person, so the hash is cleared and a later identical update is sent.
     */
    private fun updatePersonPropertiesHashForQueuedEvent(
        capturedEvent: String,
        queuedEvent: PostHogEvent,
        hash: String,
    ) {
        // Mirrors captureV1Json: the legacy property fills the option only when it's missing or null.
        val processPersonProfile =
            queuedEvent.options?.get("process_person_profile")
                ?: queuedEvent.properties?.get("\$process_person_profile")
        val surelyProcessesPerson =
            hash != UNHASHABLE_PERSON_PROPERTIES &&
                queuedEvent.event == capturedEvent &&
                (processPersonProfile == null || processPersonProfile == true) &&
                sentPersonPropertiesHash(queuedEvent) == hash
        synchronized(cachedPersonPropertiesLock) {
            cachedPersonPropertiesHash = if (surelyProcessesPerson) hash else null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun sentPersonPropertiesHash(queuedEvent: PostHogEvent): String? {
        val properties = queuedEvent.properties
        val set = properties?.get("\$set")
        val setOnce = properties?.get("\$set_once")
        if ((set != null && set !is Map<*, *>) || (setOnce != null && setOnce !is Map<*, *>)) return null
        return getPersonPropertiesHash(queuedEvent.distinctId, set as Map<String, Any>?, setOnce as Map<String, Any>?)
    }

    private fun hasPersonProcessing(): Boolean {
        return !(
            config?.personProfiles == PersonProfiles.NEVER ||
                (
                    config?.personProfiles == PersonProfiles.IDENTIFIED_ONLY &&
                        !isIdentified &&
                        !isPersonProcessingEnabled
                )
        )
    }

    private fun requirePersonProcessing(
        functionName: String,
        ignoreMessage: Boolean = false,
    ): Boolean {
        if (config?.personProfiles == PersonProfiles.NEVER) {
            if (!ignoreMessage) {
                config?.logger?.log("$functionName was called, but `personProfiles` is set to `never`. This call will be ignored.")
            }
            return false
        }
        val wasEnabled = isPersonProcessingEnabled
        isPersonProcessingEnabled = true
        if (!wasEnabled) config.notifyIntegrationsChanged()
        return true
    }

    private var isPersonProcessingEnabled: Boolean = false
        get() {
            synchronized(personProcessingLock) {
                if (!isPersonProcessingLoaded) {
                    // read availability before the value (see the anonymousId getter)
                    val preferencesAvailable = getPreferences().isAvailable()
                    val value =
                        getPreferences().getValue(PERSON_PROCESSING) as? Boolean
                            ?: false
                    if (preferencesAvailable) {
                        isPersonProcessingEnabled = value
                        isPersonProcessingLoaded = true
                    } else {
                        // don't cache: the persisted value is unreadable, not absent, and must be
                        // re-resolved once the store unlocks (the setter's equality guard is what
                        // keeps this read-back from persisting)
                        field = value
                    }
                }
            }
            return field
        }
        set(value) {
            synchronized(personProcessingLock) {
                // only set if it's different to avoid IO since this is called more often
                if (field != value) {
                    field = value
                    getPreferences().setValue(PERSON_PROCESSING, value)
                }
            }
        }

    public override fun group(
        type: String,
        key: String,
        groupProperties: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
        if (!isEnabled()) {
            return
        }

        // gate here rather than relying on the stateless capture path, which reads the raw
        // config.optOut and would miss a persisted opt-out that isOptedOut() has not resolved yet
        if (isOptedOut()) {
            config?.logger?.log("PostHog is in OptOut state.")
            return
        }

        if (!requirePersonProcessing("group")) {
            return
        }

        val props = mutableMapOf<String, Any>()
        props["\$group_type"] = type
        props["\$group_key"] = key
        groupProperties?.let {
            props["\$group_set"] = it
        }

        val preferences = getPreferences()
        var reloadFeatureFlagsIfNewGroup = false

        synchronized(groupsLock) {
            @Suppress("UNCHECKED_CAST")
            val groups = preferences.getValue(GROUPS) as? Map<String, String>
            val newGroups = mutableMapOf<String, String>()

            groups?.let {
                val currentKey = it[type]

                if (key != currentKey) {
                    reloadFeatureFlagsIfNewGroup = true
                }

                newGroups.putAll(it)
            }
            newGroups[type] = key

            preferences.setValue(GROUPS, newGroups)
        }

        capture(PostHogEventName.GROUP_IDENTIFY.event, distinctId = this.distinctId, properties = props, options = options)

        // Automatically set group properties for feature flags
        setGroupPropertiesForFlagsIfNeeded(type, groupProperties)

        // only because of testing in isolation, this flag is always enabled
        if (reloadFeatureFlags && reloadFeatureFlagsIfNewGroup) {
            reloadFeatureFlags()
        }
    }

    // Invokes the feature flags callback, swallowing exceptions like runOnFeatureFlagsCallbacks.
    private fun notifyFeatureFlagsCallback(
        onFeatureFlags: PostHogFeatureFlagsCallback?,
        featureFlags: Map<String, Any>?,
        errorsLoading: Boolean,
    ) {
        try {
            onFeatureFlags?.loaded(PostHogFeatureFlagsLoaded(featureFlags ?: emptyMap(), errorsLoading))
        } catch (e: Throwable) {
            config?.logger?.log("Executing the feature flags callback failed: $e")
        }
    }

    public override fun reloadFeatureFlags(onFeatureFlags: PostHogFeatureFlagsCallback?) {
        if (!isEnabled()) {
            // Still invoke the callback so awaiting callers aren't left hanging.
            notifyFeatureFlagsCallback(onFeatureFlags, featureFlags = null, errorsLoading = true)
            return
        }
        loadFeatureFlagsRequest(
            internalOnFeatureFlags = internalOnFeatureFlagsLoaded(),
            onFeatureFlags = onFeatureFlags,
        )
    }

    public override fun onFeatureFlags(callback: PostHogFeatureFlagsCallback): PostHogFeatureFlagsSubscription {
        val listener = FeatureFlagsListener(callback)
        featureFlagsListeners.add(listener)

        // Read at delivery time so a delivery already queued can't be followed by an older value.
        val replay = { lastFeatureFlagsLoaded?.let { deliverFeatureFlags(listener, it) } }
        // Post straight to the listener executor (the main thread on Android), so the replay doesn't
        // wait behind a flags request in flight on the remote config thread. Without one, listeners
        // run on the remote config thread, so the replay queues there.
        val executor = config?.featureFlagsListenerExecutor
        if (executor != null) {
            executor.executeSafely { replay() }
        } else {
            remoteConfigExecutor.executeSafely { runFeatureFlagsListener { replay() } }
        }

        return PostHogFeatureFlagsSubscription {
            listener.active = false
            featureFlagsListeners.remove(listener)
        }
    }

    private fun loadFeatureFlagsRequest(
        internalOnFeatureFlags: (errorsLoading: Boolean) -> Unit,
        onFeatureFlags: PostHogFeatureFlagsCallback? = null,
    ) {
        // Before the identity reads: reset() clears them before bumping the generation.
        val requestGeneration = remoteConfig?.currentFeatureFlagsGeneration() ?: 0

        @Suppress("UNCHECKED_CAST")
        val groups = getPreferences().getValue(GROUPS) as? Map<String, String>

        val distinctId = this.distinctId
        var anonymousId: String? = null

        if (config?.reuseAnonymousId != true) {
            anonymousId = this.anonymousId
        }

        if (distinctId.isBlank()) {
            config?.logger?.log("Feature flags not loaded, distinctId is invalid: $distinctId")
            // Still invoke the callback so awaiting callers aren't left hanging.
            notifyFeatureFlagsCallback(onFeatureFlags, remoteConfig?.getFeatureFlags(), errorsLoading = true)
            return
        }

        remoteConfig?.loadFeatureFlags(
            distinctId,
            anonymousId = anonymousId,
            groups,
            internalOnFeatureFlags = internalOnFeatureFlags,
            onFeatureFlags = onFeatureFlags,
            requestGeneration = requestGeneration,
        )
    }

    private fun loadRemoteConfigRequest(internalOnFeatureFlags: ((errorsLoading: Boolean) -> Unit)?) {
        val requestGeneration = remoteConfig?.currentFeatureFlagsGeneration() ?: 0

        @Suppress("UNCHECKED_CAST")
        val groups = getPreferences().getValue(GROUPS) as? Map<String, String>

        val distinctId = this.distinctId
        var anonymousId: String? = null

        if (config?.reuseAnonymousId != true) {
            anonymousId = this.anonymousId
        }

        remoteConfig?.loadRemoteConfig(
            distinctId,
            anonymousId = anonymousId,
            groups,
            internalOnFeatureFlags,
            onFeatureFlags = null,
            requestGeneration = requestGeneration,
        )
    }

    public override fun isFeatureEnabled(
        key: String,
        defaultValue: Boolean,
        sendFeatureFlagEvent: Boolean?,
    ): Boolean {
        val value = getFeatureFlag(key, sendFeatureFlagEvent) ?: defaultValue

        if (value is Boolean) {
            return value
        }

        if (value is String) {
            return value.isNotEmpty()
        }

        return false
    }

    private fun sendFeatureFlagCalled(
        key: String,
        value: Any?,
        sendFeatureFlagEvent: Boolean? = null,
    ) {
        if (remoteConfig == null) {
            return
        }
        // capture() drops the event while disabled or opted out; marking it called would suppress the next exposure
        if (!enabled || isOptedOut()) {
            return
        }
        val effectiveSendFeatureFlagEvent =
            sendFeatureFlagEvent
                ?: config?.sendFeatureFlagEvent
                ?: false

        if (effectiveSendFeatureFlagEvent) {
            var shouldSendFeatureFlagEvent = true
            synchronized(featureFlagsCalledLock) {
                val values = featureFlagsCalled[key] ?: mutableListOf()
                if (values.contains(value)) {
                    shouldSendFeatureFlagEvent = false
                } else {
                    values.add(value)
                    featureFlagsCalled[key] = values
                }
            }

            if (shouldSendFeatureFlagEvent) {
                remoteConfig?.let {
                    val flagDetails = it.getFlagDetails(key)
                    val requestId = it.getRequestId()
                    val evaluatedAt = it.getEvaluatedAt()

                    val props = mutableMapOf<String, Any>()
                    props["\$feature_flag"] = key
                    // omit for a missing flag: "" means an empty variant
                    value?.let { props["\$feature_flag_response"] = it }
                    it.getFlagError(key)?.let { error -> props["\$feature_flag_error"] = error }
                    requestId?.let { props["\$feature_flag_request_id"] = it }
                    evaluatedAt?.let { props["\$feature_flag_evaluated_at"] = it }
                    flagDetails?.let {
                        // Gson can hydrate retained failed records without the non-null metadata object.
                        it.metadata?.let { metadata ->
                            props["\$feature_flag_id"] = metadata.id
                            props["\$feature_flag_version"] = metadata.version
                            metadata.hasExperiment?.let { hasExperiment ->
                                props["\$feature_flag_has_experiment"] = hasExperiment
                            }
                        }
                        props["\$feature_flag_reason"] = it.reason?.description ?: ""
                    }
                    // Snapshot the three bootstrap fields under one lock so a concurrent reset()
                    // can't tear this event (a response present but its payload dropped, or a
                    // $used_bootstrap_value from a different instant). Null when the key had no
                    // bootstrap value, preserving the per-key gating of these properties.
                    it.getBootstrapCalledValues(key)?.let { bootstrap ->
                        props["\$feature_flag_bootstrapped_response"] = bootstrap.response
                        bootstrap.payload?.let { payload ->
                            props["\$feature_flag_bootstrapped_payload"] = payload
                        }
                        props["\$used_bootstrap_value"] = bootstrap.usedBootstrapValue
                    }
                    capture(PostHogEventName.FEATURE_FLAG_CALLED.event, properties = props)
                }
            }
        }
    }

    override fun isMinimalFlagCalledEventsEnabled(): Boolean {
        return remoteConfig?.isMinimalFlagCalledEventsEnabled() == true
    }

    // The sessions table takes a session's initial browser, OS, device type, viewport and entry URL
    // from its first event, and its end URL from its last event. A flag call can be either event.
    // Ingestion copies $os_name into $os. $app_version is static platform identity, like the OS.
    override val minimalFlagCalledDeviceProperties: Set<String>
        get() = MINIMAL_FEATURE_FLAG_CALLED_DEVICE_PROPERTIES

    public override fun getFeatureFlag(
        key: String,
        sendFeatureFlagEvent: Boolean?,
    ): Any? {
        if (!isEnabled()) return null
        val flagValue = remoteConfig?.getFeatureFlagResult(key)?.value
        sendFeatureFlagCalled(key, flagValue, sendFeatureFlagEvent)
        return flagValue
    }

    public override fun getAllFeatureFlags(): List<FeatureFlagResult>? {
        if (!isEnabled()) return null
        val flags = remoteConfig?.getFeatureFlags()
        val results =
            flags?.mapNotNull { item ->
                val featureFlagResult = remoteConfig?.getFeatureFlagResult(item.key)
                featureFlagResult
            }
        return results
    }

    public override fun getFeatureFlagResult(
        key: String,
        sendFeatureFlagEvent: Boolean?,
    ): FeatureFlagResult? {
        if (!isEnabled()) {
            return null
        }
        val result = remoteConfig?.getFeatureFlagResult(key)

        sendFeatureFlagCalled(key, result?.value, sendFeatureFlagEvent)

        return result
    }

    public override fun flush() {
        if (!isEnabled()) {
            return
        }
        super.flush()
        replayQueue?.flush()
        logsQueue?.flush()
        aiQueue?.flush()
        // See the setup() call site: hydrate opt-out before the manager reads the raw config field.
        isOptedOut()
        pushSubscriptionManager?.retryPending()
    }

    public override fun setPersonPropertiesForFlags(
        userProperties: Map<String, Any>,
        reloadFeatureFlags: Boolean,
    ) {
        if (!isEnabled()) return
        if (userProperties.isEmpty()) return

        remoteConfig?.setPersonPropertiesForFlags(userProperties)

        if (reloadFeatureFlags && this.reloadFeatureFlags) {
            this.reloadFeatureFlags()
        }
    }

    public override fun resetPersonPropertiesForFlags(reloadFeatureFlags: Boolean) {
        if (!isEnabled()) return

        remoteConfig?.resetPersonPropertiesForFlags()

        if (reloadFeatureFlags && this.reloadFeatureFlags) {
            this.reloadFeatureFlags()
        }
    }

    public override fun setGroupPropertiesForFlags(
        type: String,
        groupProperties: Map<String, Any>,
        reloadFeatureFlags: Boolean,
    ) {
        if (!isEnabled()) return

        if (groupProperties.isEmpty()) return

        remoteConfig?.setGroupPropertiesForFlags(type, groupProperties)

        if (reloadFeatureFlags && this.reloadFeatureFlags) {
            this.reloadFeatureFlags()
        }
    }

    public override fun resetGroupPropertiesForFlags(
        type: String?,
        reloadFeatureFlags: Boolean,
    ) {
        if (!isEnabled()) return

        remoteConfig?.resetGroupPropertiesForFlags(type)

        if (reloadFeatureFlags && this.reloadFeatureFlags) {
            this.reloadFeatureFlags()
        }
    }

    public override fun reset() {
        if (!isEnabled()) {
            return
        }

        bumpNetworkLifecycleGeneration(config)
        config?.replayNetworkCaptureProcessor?.clearPending()
        config.notifyIntegrationsChanged()
        resetGeneration++
        // Capture the logging-out identity before preferences are cleared, so the push token can be
        // unregistered for it and re-registered under the new anonymous id (decision 5/6).
        val previousDistinctId = distinctId

        // Preserve BUILD and VERSION to prevent over-sending "Application Installed" events
        // and under-sending "Application Updated" events. Preserve DEVICE_ID to maintain
        // stable feature flag bucketing across identity changes.
        // Preserve SESSION_REPLAY, ERROR_TRACKING, CAPTURE_PERFORMANCE, and SURVEYS (project-level config
        // from /config, not user data) so each survives an identity change without an app restart.
        // Preserve PUSH_OPENED_MESSAGE_IDS for the same reason: it is device state that stops one
        // notification tap being counted twice, so clearing it would re-enable a duplicate.
        // Preserve PUSH_SUBSCRIPTION_REJECTED too: it records that the project API key names no
        // project, which a logout does not change, and clearing it restarts the registration loop.
        val except =
            mutableListOf(
                VERSION,
                BUILD,
                DEVICE_ID,
                SESSION_REPLAY,
                ERROR_TRACKING,
                CAPTURE_PERFORMANCE,
                SURVEYS,
                PUSH_OPENED_MESSAGE_IDS,
                PUSH_SUBSCRIPTION_REJECTED,
                AI_EVENT_CAP,
            )
        // preserve the ANONYMOUS_ID if reuseAnonymousId is enabled (for preserving a guest user
        // account on the device)
        if (config?.reuseAnonymousId == true) {
            except.add(ANONYMOUS_ID)
        }
        val surveysConfig = config?.surveysConfig
        if (surveysConfig != null) {
            synchronized(surveysConfig) {
                getPreferences().clear(except = except.toList())
                try {
                    surveysHandler?.onReset()
                } catch (error: Throwable) {
                    config?.logger?.log("Resetting survey presentation failed: $error")
                }
            }
        } else {
            getPreferences().clear(except = except.toList())
        }
        remoteConfig?.clear()
        clearFeatureFlagsLoaded()
        featureFlagsCalled.clear()
        lastScreenName = null
        synchronized(cachedPersonPropertiesLock) {
            cachedPersonPropertiesHash = null
        }
        synchronized(identifiedLock) {
            isIdentifiedLoaded = false
        }
        synchronized(personProcessingLock) {
            isPersonProcessingLoaded = false
        }
        synchronized(anonymousLock) {
            transientAnonymousId = null
        }

        endSession()
        bumpNetworkLifecycleGeneration(config)
        config?.replayNetworkState?.onReplayDeactivated()
        startSession()
        if (isSessionReplayActive()) {
            config?.replayNetworkState?.onReplayActivated()
        }
        config?.replayNetworkState?.notifyMirrorListener()
        // again now the new anonymous id and session exist: the call above ran before them
        config.notifyIntegrationsChanged()

        // See the setup() call site: hydrate opt-out before the manager reads the raw config field.
        isOptedOut()
        pushSubscriptionManager?.handleReset(previousDistinctId)

        // reload flags as anon user
        // only because of testing in isolation, this flag is always enabled
        if (reloadFeatureFlags) {
            reloadFeatureFlags()
        }
    }

    public override fun register(
        key: String,
        value: Any,
    ) {
        if (!isEnabled()) {
            return
        }
        if (ALL_INTERNAL_KEYS.contains(key)) {
            config?.logger?.log("Key: $key is reserved for internal use.")
            return
        }
        getPreferences().setValue(key, value)
    }

    public override fun unregister(key: String) {
        if (!isEnabled()) {
            return
        }
        getPreferences().remove(key)
    }

    @Suppress("UNCHECKED_CAST")
    private fun getRegisteredOptions(): Map<String, Any> = getPreferences().getValue(REGISTERED_OPTIONS) as? Map<String, Any> ?: emptyMap()

    @PostHogInternal
    override fun hasPersonProcessingForInternalUse(): Boolean = hasPersonProcessing()

    @PostHogInternal
    override fun registerOptionsForWrapper(options: Map<String, Any>) {
        if (!isEnabled()) {
            return
        }
        synchronized(registeredOptionsLock) {
            getPreferences().setValue(REGISTERED_OPTIONS, getRegisteredOptions() + options)
        }
    }

    @PostHogInternal
    override fun reloadRemoteConfigIfNotLoaded() {
        if (!isEnabled() || remoteConfig?.shouldRetryRemoteConfig() != true) {
            return
        }
        config?.logger?.log("Remote config hasn't loaded since setup, requesting it again.")
        loadRemoteConfigRequest(internalOnFeatureFlagsLoaded())
    }

    @PostHogInternal
    override fun unregisterOptionsForWrapper(key: String) {
        if (!isEnabled()) {
            return
        }
        synchronized(registeredOptionsLock) {
            val remaining = getRegisteredOptions() - key
            if (remaining.isEmpty()) {
                getPreferences().remove(REGISTERED_OPTIONS)
            } else {
                getPreferences().setValue(REGISTERED_OPTIONS, remaining)
            }
        }
    }

    public override fun setAppLanguage(language: String?) {
        appLanguage = language?.trim()?.replace('_', '-')?.ifEmpty { null }
    }

    override fun distinctId(): String {
        if (!isEnabled()) {
            return ""
        }
        return distinctId
    }

    override fun getAnonymousId(): String {
        if (!isEnabled()) {
            return ""
        }
        return anonymousId
    }

    override fun getDeviceId(): String {
        if (!isEnabled()) {
            return ""
        }
        synchronized(deviceIdLock) {
            // read availability before the value (see the anonymousId getter)
            val preferencesAvailable = getPreferences().isAvailable()
            val deviceId = getPreferences().getValue(DEVICE_ID) as? String
            if (deviceId.isNullOrBlank()) {
                // Lazy init for upgrades: existing installs won't have a device_id yet
                val anonId = anonymousId
                if (anonId.isNotBlank()) {
                    if (preferencesAvailable) {
                        getPreferences().setValue(DEVICE_ID, anonId)
                    }
                    return anonId
                }
                return ""
            }
            return deviceId
        }
    }

    override fun startSession() {
        if (!isEnabled()) {
            return
        }

        PostHogSessionManager.startSession()
    }

    override fun endSession() {
        if (!isEnabled()) {
            return
        }

        PostHogSessionManager.endSession()
    }

    override fun isSessionActive(): Boolean {
        if (!isEnabled()) {
            return false
        }

        return PostHogSessionManager.isSessionActive()
    }

    override fun registerPushNotificationToken(
        deviceToken: String,
        appId: String,
    ) {
        registerPushNotificationToken(deviceToken, appId, refresh = true)
    }

    @PostHogInternal
    override fun registerPushNotificationTokenIfNeeded(
        deviceToken: String,
        appId: String,
    ) {
        registerPushNotificationToken(deviceToken, appId, refresh = false)
    }

    private fun registerPushNotificationToken(
        deviceToken: String,
        appId: String,
        refresh: Boolean,
    ) {
        if (!isEnabled()) {
            return
        }
        if (isOptedOut()) {
            config?.logger?.log("PostHog is in OptOut state.")
            return
        }
        if (deviceToken.isBlank()) {
            config?.logger?.log("registerPushNotificationToken call not allowed, deviceToken is blank.")
            return
        }
        if (appId.isBlank()) {
            config?.logger?.log("registerPushNotificationToken call not allowed, appId is blank.")
            return
        }

        pushSubscriptionManager?.register(
            deviceToken = deviceToken,
            appId = appId,
            refresh = refresh,
        )
    }

    override fun unregisterPushNotificationToken() {
        if (!isEnabled()) {
            return
        }
        if (isOptedOut()) {
            config?.logger?.log("PostHog is in OptOut state.")
            return
        }

        pushSubscriptionManager?.unregisterCurrent()
    }

    override fun capturePushNotificationOpened(
        title: String?,
        body: String?,
        payload: Map<String, Any?>?,
        action: String?,
    ) {
        if (!isEnabled()) {
            return
        }
        if (isOptedOut()) {
            config?.logger?.log("PostHog is in OptOut state.")
            return
        }

        val posthogPayload = payload?.get("posthog")?.let { posthogPayloadMap(it) }
        if (!recordPushOpen(posthogPayload, payload?.get(PUSH_DELIVERY_ID_KEY) as? String)) {
            return
        }

        val props = mutableMapOf<String, Any>()
        title?.takeIf { it.isNotEmpty() }?.let { props["\$notification_title"] = it }
        body?.takeIf { it.isNotEmpty() }?.let { props["\$notification_body"] = it }
        action?.takeIf { it.isNotEmpty() }?.let { props["\$notification_action"] = it }

        posthogPayload?.forEach { (key, value) ->
            value?.let { props["\$notification_$key"] = it }
        }

        capture(PUSH_NOTIFICATION_OPENED_EVENT, properties = props)
    }

    private fun recordPushOpen(
        posthogPayload: Map<String, Any?>?,
        deliveryId: String?,
    ): Boolean {
        val invocationId = posthogPayload?.get("invocation_id") as? String
        if (invocationId.isNullOrEmpty()) {
            return true
        }
        // Every step of one workflow run shares the run's invocation_id, so action_id tells the steps apart.
        val key = "$invocationId/${posthogPayload?.get("action_id") as? String ?: ""}"
        val dateProvider = config?.dateProvider ?: return true

        synchronized(recentPushOpens) {
            // Sampled under the lock so two concurrent reports can't be admitted out of order and read
            // the inversion as a backwards clock.
            val now = dateProvider.currentTimeMillis()
            val previous = recentPushOpens[key]
            if (previous != null) {
                // A negative gap means the wall clock moved back; capture rather than risk dropping an open.
                val insideWindow = now - previous.capturedAt in 0 until PUSH_OPEN_DEDUPE_WINDOW_MILLIS
                // A re-send of the same workflow step reuses the key, so only delivery ids that are present
                // on both reports and disagree prove a second notification rather than a second report of
                // one tap.
                val resent = previous.deliveryId != null && deliveryId != null && previous.deliveryId != deliveryId
                if (insideWindow && !resent) {
                    config?.logger?.log("Skipped \$push_notification_opened: notification $key was already captured.")
                    return false
                }
                recentPushOpens.remove(key)
            }
            recentPushOpens[key] = RecentPushOpen(now, deliveryId)
            if (recentPushOpens.size > MAX_RECENT_PUSH_OPENS) {
                recentPushOpens.remove(recentPushOpens.keys.first())
            }
            return true
        }
    }

    /**
     * Coerces the `posthog` entry of a push payload into a map. FCM data maps are string→string,
     * so the value is accepted either as a nested [Map] or as a JSON string. Parse failures are
     * logged and swallowed so a malformed payload never drops the open event.
     */
    private fun posthogPayloadMap(raw: Any?): Map<String, Any?>? {
        return when (raw) {
            is Map<*, *> -> raw.entries.associate { (key, value) -> key.toString() to value }
            is String ->
                try {
                    config?.serializer?.deserialize<Map<String, Any?>?>(raw.reader())
                } catch (e: Throwable) {
                    config?.logger?.log("Failed to parse push notification posthog payload: $e.")
                    null
                }
            else -> null
        }
    }

    override fun <T : PostHogConfig> getConfig(): T? {
        @Suppress("UNCHECKED_CAST")
        return super<PostHogStateless>.config as? T
    }

    private fun isSessionReplayConfigEnabled(): Boolean {
        return config?.sessionReplay == true
    }

    // Not off while sampled out, awaiting remote config, or waiting on a trigger: those keys explain
    // why replay isn't recording. A running recorder is never off: a flags reload can restart it after
    // an explicit stop, and a remote off stops it only after the app's flags callback has run.
    private fun isSessionReplayIntentionallyOff(): Boolean {
        val handler = sessionReplayHandler ?: return true
        return !handler.isActive() &&
            (!sessionReplayWanted || remoteConfig?.isSessionRecordingRemotelyDisabled() == true)
    }

    // this is used in cases where we know the session is already active
    // so we spare another locker
    private fun isSessionReplayFlagEnabled(): Boolean {
        return remoteConfig?.isSessionReplayFlagActive() == true
    }

    override fun isSessionReplayActive(): Boolean {
        if (!isEnabled()) {
            return false
        }

        return sessionReplayHandler?.isActive() == true && isSessionActive()
    }

    // For the network interceptor: hands replay plugin records to the replay handler to send.
    @PostHogInternal
    public fun captureReplayEvents(events: List<RREvent>): Boolean = sessionReplayHandler?.captureReplayEvents(events) == true

    @PostHogInternal
    public fun captureReplayEvents(
        events: List<RREvent>,
        sessionId: String?,
        dropOnNonExplicitStop: Boolean = true,
        onConsumed: (() -> Unit)? = null,
        expectedStopGeneration: Long? = null,
        countsTowardRecordCap: Boolean = true,
    ): Boolean =
        sessionReplayHandler?.captureReplayEvents(
            events,
            sessionId,
            dropOnNonExplicitStop,
            onConsumed,
            expectedStopGeneration,
            countsTowardRecordCap,
        ) == true

    // For the uncaught exception handler, before its flush: the replay's pending batch would
    // otherwise die with the process.
    internal fun sendPendingReplayEventsBeforeCrash() {
        if (!isEnabled()) return
        val handler = sessionReplayHandler ?: return
        try {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CRASH_REPLAY_SEND_TIMEOUT_MS)
            val remainingBeforeProcessorMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            val networkWaitMs = minOf(CRASH_NETWORK_CAPTURE_WAIT_MS, remainingBeforeProcessorMs)
            if (networkWaitMs > 0) {
                config?.replayNetworkCaptureProcessor?.awaitIdle(networkWaitMs)
            }
            val remainingBeforeSendMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            handler.sendPendingReplayEvents(maxOf(1L, remainingBeforeSendMs))
            // The send only hands the batch to the replay queue, which writes it to disk on its own
            // executor: wait for that too, within the same budget.
            val remainingNanos = deadlineNs - System.nanoTime()
            if (remainingNanos > 0) {
                replayExecutor.submit {}.get(remainingNanos, TimeUnit.NANOSECONDS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Throwable) {
            // A busy queue times out; the write may still finish before the process exits.
            config?.logger?.log("Sending replay events before the crash failed: $e.")
        }
    }

    private fun shouldRecordSession(): Boolean {
        val sessionId = PostHogSessionManager.getActiveSessionId()?.toString()
        if (sessionId != null) {
            // sampling is deterministic so we can sample again for the same session id
            return remoteConfig?.makeSamplingDecision(sessionId) ?: true
        }
        // no session id
        return false
    }

    override fun startSessionReplay(resumeCurrent: Boolean) {
        if (!isEnabled()) {
            return
        }

        // under setupLock so the intent and the start apply together, against a concurrent
        // stopSessionReplay or optOut
        withSetupLock {
            // a start asked for while opted out is ignored, so it doesn't change the intent either
            if (!isOptedOut()) {
                sessionReplayWanted = true
                config?.replayNetworkState?.onStartRequested()
                // an explicit request must lift the stop hold even if the gates below refuse it,
                // but not while opted out
                sessionReplayHandler?.onStartRequested()
            }
            startSessionReplayInternal(resumeCurrent)
        }
    }

    private fun startSessionReplayInternal(
        resumeCurrent: Boolean,
        rotateSession: Boolean = !resumeCurrent,
    ) {
        if (!isEnabled()) {
            return
        }

        if (!isSessionReplayFlagEnabled()) {
            config?.logger?.log(
                "Could not start recording. Session replay is disabled, or remote config and feature flags are still being executed.",
            )
            return
        }

        sessionReplayHandler?.let {
            // already active
            if (it.isActive()) {
                return
            }

            if (resumeCurrent) {
                if (!shouldRecordSession()) {
                    return
                }

                it.start(true)
            } else {
                if (rotateSession) {
                    endSession()
                    startSession()
                }

                if (!shouldRecordSession()) {
                    return
                }

                it.start(false)
            }
            if (isSessionReplayActive()) {
                config?.replayNetworkState?.onReplayActivated()
            }
        } ?: run {
            config?.logger?.log("Could not start recording. Session replay isn't installed.")
        }
    }

    override fun stopSessionReplay() {
        if (!isEnabled()) {
            return
        }

        // under setupLock for the same reason as startSessionReplay
        withSetupLock {
            // also reached from optOut's uninstall, by which point consent is already opted out
            val optedOut = isOptedOut()
            if (!optedOut) {
                sessionReplayWanted = false
                sessionReplayHandler?.onStopRequested()
                config?.replayNetworkState?.onExplicitStop()
            }
            sessionReplayHandler?.stop() ?: run {
                config?.logger?.log("Session replay isn't installed.")
            }
        }
    }

    override fun getSessionId(): UUID? {
        if (!isEnabled()) {
            return null
        }

        return PostHogSessionManager.getActiveSessionId()
    }

    private fun getReplayNetworkMirrorState(reconcile: Boolean): PostHogReplayNetworkMirrorState {
        val cfg = config ?: return INACTIVE_REPLAY_NETWORK_MIRROR_STATE
        val remote = cfg.remoteConfigHolder
        val optedOut = !isEnabled() || isOptedOut()
        val enabledAndOptedIn = !optedOut
        val observedEpoch = cfg.replayNetworkState.currentTransitionEpoch()
        val currentlyActive = enabledAndOptedIn && isSessionReplayActive()
        return cfg.replayNetworkState.buildMirrorState(
            currentlyActiveFromInstance = currentlyActive,
            enabledAndOptedIn = enabledAndOptedIn,
            optedOut = optedOut,
            networkLifecycleGeneration = cfg.networkLifecycleGeneration.get(),
            captureNetworkTimingRemotely = enabledAndOptedIn && remote?.isCaptureNetworkTimingEnabled() == true,
            captureNetworkHeadersRemotely = enabledAndOptedIn && remote?.isSessionRecordingNetworkHeadersEnabled() == true,
            captureNetworkBodyRemotely = enabledAndOptedIn && remote?.isSessionRecordingNetworkBodyEnabled() == true,
            reconcile = reconcile,
            observedTransitionEpoch = observedEpoch,
            // Read after the switches above, so a switch-off in between is never missed.
            headersDisableGeneration = remote?.networkHeadersDisableGeneration ?: 0L,
            bodyDisableGeneration = remote?.networkBodyDisableGeneration ?: 0L,
        )
    }

    @PostHogInternal
    public fun getReplayNetworkMirrorState(): PostHogReplayNetworkMirrorState = getReplayNetworkMirrorState(reconcile = true)

    @PostHogInternal
    public fun setReplayNetworkMirrorStateListener(listener: ((PostHogReplayNetworkMirrorState) -> Unit)?) {
        val runNow =
            synchronized(mirrorNotifyLock) {
                replayNetworkMirrorListener = listener
                lastDeliveredMirrorState = null
                if (listener != null) {
                    mirrorNotifyPending = true
                    if (mirrorNotifyInProgress || Thread.holdsLock(setupLock)) {
                        false
                    } else {
                        mirrorNotifyInProgress = true
                        true
                    }
                } else {
                    false
                }
            }
        if (runNow) {
            drainReplayNetworkMirrorNotifications()
        }
    }

    @PostHogInternal
    public fun captureWrapperNetworkReplayRecord(
        requestItem: Map<String, Any>,
        eventTimestamp: Long,
        startState: PostHogWrapperNetworkStartState,
        replayActivationGenerationAtStart: Long? = null,
        stopGenerationAtStart: Long? = null,
        networkLifecycleGenerationAtStart: Long? = null,
        headersDisableGenerationAtStart: Long? = null,
        bodyDisableGenerationAtStart: Long? = null,
    ): Boolean {
        return try {
            if (!isEnabled() || isOptOut()) {
                return false
            }
            if (remoteConfig?.isCaptureNetworkTimingEnabled() != true) {
                return false
            }
            val cfg = config ?: return false
            if (networkLifecycleGenerationAtStart != null &&
                cfg.networkLifecycleGeneration.get() != networkLifecycleGenerationAtStart
            ) {
                return false
            }
            val capturedSessionId = getSessionId()?.toString() ?: return false
            val mirror = getReplayNetworkMirrorState()
            if (!mirror.replayActive || !mirror.captureNetworkTimingRemotely) {
                return false
            }
            val generationValid =
                when (startState) {
                    PostHogWrapperNetworkStartState.ACTIVE ->
                        !mirror.explicitlyStopped &&
                            !mirror.optedOut &&
                            replayActivationGenerationAtStart != null &&
                            mirror.replayActivationGeneration == replayActivationGenerationAtStart &&
                            stopGenerationAtStart != null &&
                            mirror.stopGeneration == stopGenerationAtStart &&
                            networkLifecycleGenerationAtStart != null &&
                            mirror.networkLifecycleGeneration == networkLifecycleGenerationAtStart
                    PostHogWrapperNetworkStartState.KNOWN_INACTIVE ->
                        !mirror.explicitlyStopped &&
                            !mirror.optedOut &&
                            stopGenerationAtStart != null &&
                            mirror.stopGeneration == stopGenerationAtStart &&
                            networkLifecycleGenerationAtStart != null &&
                            mirror.networkLifecycleGeneration == networkLifecycleGenerationAtStart
                    PostHogWrapperNetworkStartState.UNKNOWN ->
                        !mirror.explicitlyStopped &&
                            !mirror.optedOut &&
                            mirror.stopGeneration == 0L &&
                            mirror.networkLifecycleGeneration == 0L
                }
            if (!generationValid) {
                return false
            }
            val sanitizedItem = requestItem.toMutableMap()
            val headersDisabledSinceStart =
                headersDisableGenerationAtStart != null && headersDisableGenerationAtStart != mirror.headersDisableGeneration
            val bodyDisabledSinceStart =
                bodyDisableGenerationAtStart != null && bodyDisableGenerationAtStart != mirror.bodyDisableGeneration
            if (startState != PostHogWrapperNetworkStartState.ACTIVE ||
                !mirror.captureNetworkHeadersRemotely ||
                headersDisabledSinceStart
            ) {
                sanitizedItem.remove("requestHeaders")
                sanitizedItem.remove("responseHeaders")
            }
            if (startState != PostHogWrapperNetworkStartState.ACTIVE ||
                !mirror.captureNetworkBodyRemotely ||
                bodyDisabledSinceStart
            ) {
                sanitizedItem.remove("requestBody")
                sanitizedItem.remove("responseBody")
            }
            if (isOptOut() || cfg.networkLifecycleGeneration.get() != mirror.networkLifecycleGeneration) {
                return false
            }
            val events =
                listOf(
                    RRPluginEvent(
                        "rrweb/network@1",
                        mapOf("requests" to listOf(sanitizedItem)),
                        eventTimestamp,
                    ),
                )
            val expectedStopGeneration = mirror.stopGeneration
            val requestBody = sanitizedItem["requestBody"]
            val responseBody = sanitizedItem["responseBody"]
            val hasBody = requestBody != null || responseBody != null
            val hostMarker = hostDenyListMarker(sanitizedItem["name"]?.toString()?.toHttpUrlOrNull()?.host)
            // Dropped whole when it doesn't fit: without its bodies it would get past a beforeSend hook that filters by body.
            val lease =
                cfg.replayNetworkCaptureProcessor.tryReserve(
                    bodyBytes =
                        replayBodyByteCount(requestBody, BODY_TOO_LARGE_MARKER, hostMarker) +
                            replayBodyByteCount(responseBody, BODY_TOO_LARGE_MARKER, hostMarker),
                    countsTowardRecordCap = hasBody,
                ) ?: return false
            val release = { lease.releaseAfterReplayWrite() }
            var taken = false
            try {
                taken =
                    captureReplayEvents(
                        events = events,
                        sessionId = capturedSessionId,
                        onConsumed = release,
                        expectedStopGeneration = expectedStopGeneration,
                        countsTowardRecordCap = hasBody,
                    )
                if (!taken) {
                    if (!isSessionReplayActive() ||
                        cfg.replayNetworkState.isExplicitlyStopped() ||
                        cfg.replayNetworkState.getStopGeneration() != expectedStopGeneration
                    ) {
                        return false
                    }
                    events.capture(this, capturedSessionId)
                }
            } finally {
                if (!taken) {
                    release()
                }
            }
            true
        } catch (e: Throwable) {
            safeLog("captureWrapperNetworkReplayRecord failed: ${e.javaClass.simpleName}")
            false
        }
    }

    public companion object : PostHogInterface {
        /**
         * Marks an event as describing a previous run of the app (a crash or kill found on the next
         * launch), so the current user's registered properties, groups and exception steps are not
         * attached. Removed before the event is sent.
         */
        @PostHogInternal
        public const val PREVIOUS_RUN_EVENT_KEY: String = "\$posthog_internal_previous_run"

        /**
         * Whether the previous run an event describes had person processing on, so the event keeps that
         * run's setting rather than the current one. Removed before the event is sent.
         */
        @PostHogInternal
        public const val PREVIOUS_RUN_PERSON_PROCESSING_KEY: String = "\$posthog_internal_previous_run_person_processing"

        @Volatile
        private var shared: PostHogInterface = PostHog()
        private var defaultSharedInstance = shared

        private val projectTokens = mutableSetOf<String>()

        // Events that change a person or group. PostHog drops or ignores them when person
        // processing is off, so a registered `process_person_profile` doesn't apply to them.
        private val IDENTITY_EVENTS =
            setOf("\$identify", "\$create_alias", "\$merge_dangerously", "\$groupidentify", "\$set", "\$set_once")

        private val MINIMAL_FEATURE_FLAG_CALLED_DEVICE_PROPERTIES =
            setOf(
                "\$browser",
                "\$browser_version",
                "\$os",
                "\$os_name",
                "\$os_version",
                "\$device_type",
                "\$viewport_width",
                "\$viewport_height",
                "\$current_url",
                "\$app_version",
            )

        /**
         * Captures application log records into PostHog's logs product
         * (separate from product analytics events). Forwards to the shared
         * SDK instance.
         *
         * ```kotlin
         * PostHog.logger.info("checkout opened")
         * PostHog.logger.error("payment failed", mapOf("code" to "PAY_3001"))
         * ```
         */
        public override val logger: PostHogLogger
            get() = shared.logger

        public override fun captureLog(
            message: String,
            severity: PostHogLogSeverity,
            attributes: Map<String, Any>?,
            traceId: String?,
            spanId: String?,
            traceFlags: Int?,
        ) {
            shared.captureLog(message, severity, attributes, traceId, spanId, traceFlags)
        }

        @PostHogVisibleForTesting
        public fun overrideSharedInstance(postHog: PostHogInterface) {
            shared = postHog
        }

        @PostHogVisibleForTesting
        public fun resetSharedInstance() {
            shared = defaultSharedInstance
        }

        /**
         * Sets up the SDK and returns an instance that you can hold and pass around.
         *
         * @param config SDK configuration.
         * @return The configured PostHog client instance.
         */
        public fun <T : PostHogConfig> with(config: T): PostHogInterface {
            val instance = PostHog()
            instance.setup(config)
            return instance
        }

        @PostHogVisibleForTesting
        internal fun <T : PostHogConfig> withInternal(
            config: T,
            queueExecutor: ExecutorService,
            replayExecutor: ExecutorService,
            featureFlagsExecutor: ExecutorService,
            cachedEventsExecutor: ExecutorService,
            reloadFeatureFlags: Boolean,
            logsExecutor: ExecutorService =
                Executors.newSingleThreadScheduledExecutor(
                    PostHogThreadFactory("PostHogLogsQueueThread"),
                ),
            aiExecutor: ExecutorService =
                Executors.newSingleThreadScheduledExecutor(
                    PostHogThreadFactory("PostHogAiQueueThread"),
                ),
        ): PostHogInterface {
            val instance =
                PostHog(
                    queueExecutor = queueExecutor,
                    replayExecutor = replayExecutor,
                    logsExecutor = logsExecutor,
                    aiExecutor = aiExecutor,
                    remoteConfigExecutor = featureFlagsExecutor,
                    cachedEventsExecutor = cachedEventsExecutor,
                    reloadFeatureFlags = reloadFeatureFlags,
                )
            instance.setup(config)
            return instance
        }

        public override fun <T : PostHogConfig> setup(config: T) {
            shared.setup(config)
        }

        public override fun close() {
            shared.close()
        }

        public override fun capture(
            event: String,
            distinctId: String?,
            properties: Map<String, Any>?,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
            groups: Map<String, String>?,
            timestamp: Date?,
            options: Map<String, Any?>?,
        ) {
            shared.capture(
                event,
                distinctId = distinctId,
                properties = properties,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                groups = groups,
                timestamp = timestamp,
                options = options,
            )
        }

        public override fun captureAi(
            event: String,
            distinctId: String?,
            properties: Map<String, Any>?,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
            groups: Map<String, String>?,
            timestamp: Date?,
            options: Map<String, Any?>?,
        ): UUID? =
            shared.captureAi(
                event,
                distinctId = distinctId,
                properties = properties,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                groups = groups,
                timestamp = timestamp,
                options = options,
            )

        public override fun captureException(
            throwable: Throwable,
            properties: Map<String, Any>?,
            options: Map<String, Any?>?,
        ) {
            shared.captureException(throwable, properties, options)
        }

        public override fun addExceptionStep(
            message: String,
            properties: Map<String, Any>?,
        ) {
            shared.addExceptionStep(message, properties)
        }

        public override fun identify(
            distinctId: String,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
            options: Map<String, Any?>?,
        ) {
            shared.identify(
                distinctId,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                options = options,
            )
        }

        public override fun reloadFeatureFlags(onFeatureFlags: PostHogFeatureFlagsCallback?) {
            shared.reloadFeatureFlags(onFeatureFlags)
        }

        public override fun onFeatureFlags(callback: PostHogFeatureFlagsCallback): PostHogFeatureFlagsSubscription =
            shared.onFeatureFlags(callback)

        public override fun isFeatureEnabled(
            key: String,
            defaultValue: Boolean,
            sendFeatureFlagEvent: Boolean?,
        ): Boolean =
            shared.isFeatureEnabled(
                key,
                defaultValue = defaultValue,
                sendFeatureFlagEvent = sendFeatureFlagEvent,
            )

        public override fun getFeatureFlag(
            key: String,
            sendFeatureFlagEvent: Boolean?,
        ): Any? = shared.getFeatureFlag(key, sendFeatureFlagEvent)

        override fun getAllFeatureFlags(): List<FeatureFlagResult>? {
            return shared.getAllFeatureFlags()
        }

        public override fun getFeatureFlagResult(
            key: String,
            sendFeatureFlagEvent: Boolean?,
        ): FeatureFlagResult? = shared.getFeatureFlagResult(key, sendFeatureFlagEvent)

        public override fun flush() {
            shared.flush()
        }

        public override fun setPersonProperties(
            userPropertiesToSet: Map<String, Any>?,
            userPropertiesToSetOnce: Map<String, Any>?,
            options: Map<String, Any?>?,
        ) {
            shared.setPersonProperties(userPropertiesToSet, userPropertiesToSetOnce, options)
        }

        public override fun setPersonPropertiesForFlags(
            userProperties: Map<String, Any>,
            reloadFeatureFlags: Boolean,
        ) {
            shared.setPersonPropertiesForFlags(userProperties, reloadFeatureFlags)
        }

        public override fun resetPersonPropertiesForFlags(reloadFeatureFlags: Boolean) {
            shared.resetPersonPropertiesForFlags(reloadFeatureFlags)
        }

        public override fun setGroupPropertiesForFlags(
            type: String,
            groupProperties: Map<String, Any>,
            reloadFeatureFlags: Boolean,
        ) {
            shared.setGroupPropertiesForFlags(type, groupProperties, reloadFeatureFlags)
        }

        public override fun resetGroupPropertiesForFlags(
            type: String?,
            reloadFeatureFlags: Boolean,
        ) {
            shared.resetGroupPropertiesForFlags(type, reloadFeatureFlags)
        }

        public override fun reset() {
            shared.reset()
        }

        public override fun optIn() {
            shared.optIn()
        }

        public override fun optOut() {
            shared.optOut()
        }

        public override fun group(
            type: String,
            key: String,
            groupProperties: Map<String, Any>?,
            options: Map<String, Any?>?,
        ) {
            shared.group(type, key, groupProperties = groupProperties, options = options)
        }

        public override fun screen(
            screenTitle: String,
            properties: Map<String, Any>?,
            options: Map<String, Any?>?,
        ) {
            shared.screen(screenTitle, properties = properties, options = options)
        }

        public override fun alias(
            alias: String,
            options: Map<String, Any?>?,
        ) {
            shared.alias(alias, options)
        }

        public override fun captureFeatureView(
            flag: String,
            flagVariant: String?,
        ) {
            shared.captureFeatureView(flag, flagVariant)
        }

        public override fun captureFeatureInteraction(
            flag: String,
            flagVariant: String?,
        ) {
            shared.captureFeatureInteraction(flag, flagVariant)
        }

        public override fun isOptOut(): Boolean = shared.isOptOut()

        public override fun register(
            key: String,
            value: Any,
        ) {
            shared.register(key, value)
        }

        public override fun unregister(key: String) {
            shared.unregister(key)
        }

        public override fun setAppLanguage(language: String?) {
            shared.setAppLanguage(language)
        }

        override fun distinctId(): String = shared.distinctId()

        override fun getAnonymousId(): String = shared.getAnonymousId()

        override fun getDeviceId(): String = shared.getDeviceId()

        override fun debug(enable: Boolean) {
            shared.debug(enable)
        }

        override fun startSession() {
            shared.startSession()
        }

        override fun endSession() {
            shared.endSession()
        }

        override fun <T : PostHogConfig> getConfig(): T? {
            return shared.getConfig()
        }

        @PostHogInternal
        override fun buildEventForWrapper(
            event: String,
            distinctId: String?,
            properties: Map<String, Any>?,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
            groups: Map<String, String>?,
            options: Map<String, Any?>?,
            ai: Boolean,
            timestamp: Date?,
        ): PostHogEvent? =
            shared.buildEventForWrapper(
                event,
                distinctId = distinctId,
                properties = properties,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                groups = groups,
                options = options,
                ai = ai,
                timestamp = timestamp,
            )

        @PostHogInternal
        override fun sendBuiltEventForWrapper(
            event: PostHogEvent,
            ai: Boolean,
        ): UUID? = shared.sendBuiltEventForWrapper(event, ai)

        @PostHogInternal
        override fun hasPersonProcessingForInternalUse(): Boolean = shared.hasPersonProcessingForInternalUse()

        @PostHogInternal
        override fun registerOptionsForWrapper(options: Map<String, Any>) {
            shared.registerOptionsForWrapper(options)
        }

        @PostHogInternal
        override fun unregisterOptionsForWrapper(key: String) {
            shared.unregisterOptionsForWrapper(key)
        }

        @PostHogInternal
        override fun reloadRemoteConfigIfNotLoaded() {
            shared.reloadRemoteConfigIfNotLoaded()
        }

        override fun isSessionActive(): Boolean {
            return shared.isSessionActive()
        }

        override fun isSessionReplayActive(): Boolean {
            return shared.isSessionReplayActive()
        }

        @PostHogInternal
        public fun captureReplayEvents(events: List<RREvent>): Boolean = (shared as? PostHog)?.captureReplayEvents(events) == true

        @PostHogInternal
        public fun captureReplayEvents(
            events: List<RREvent>,
            sessionId: String?,
        ): Boolean = (shared as? PostHog)?.captureReplayEvents(events, sessionId) == true

        @PostHogInternal
        public fun getReplayNetworkMirrorState(): PostHogReplayNetworkMirrorState =
            (shared as? PostHog)?.getReplayNetworkMirrorState() ?: INACTIVE_REPLAY_NETWORK_MIRROR_STATE

        @PostHogInternal
        public fun setReplayNetworkMirrorStateListener(listener: ((PostHogReplayNetworkMirrorState) -> Unit)?) {
            (shared as? PostHog)?.setReplayNetworkMirrorStateListener(listener)
        }

        @PostHogInternal
        public fun captureWrapperNetworkReplayRecord(
            requestItem: Map<String, Any>,
            eventTimestamp: Long,
            startState: PostHogWrapperNetworkStartState,
            replayActivationGenerationAtStart: Long? = null,
            stopGenerationAtStart: Long? = null,
            networkLifecycleGenerationAtStart: Long? = null,
            headersDisableGenerationAtStart: Long? = null,
            bodyDisableGenerationAtStart: Long? = null,
        ): Boolean =
            (shared as? PostHog)?.captureWrapperNetworkReplayRecord(
                requestItem = requestItem,
                eventTimestamp = eventTimestamp,
                startState = startState,
                replayActivationGenerationAtStart = replayActivationGenerationAtStart,
                stopGenerationAtStart = stopGenerationAtStart,
                networkLifecycleGenerationAtStart = networkLifecycleGenerationAtStart,
                headersDisableGenerationAtStart = headersDisableGenerationAtStart,
                bodyDisableGenerationAtStart = bodyDisableGenerationAtStart,
            ) == true

        internal fun sharedInstance(): PostHogInterface = shared

        override fun startSessionReplay(resumeCurrent: Boolean) {
            shared.startSessionReplay(resumeCurrent)
        }

        override fun stopSessionReplay() {
            shared.stopSessionReplay()
        }

        override fun getSessionId(): UUID? {
            return shared.getSessionId()
        }

        override fun registerPushNotificationToken(
            deviceToken: String,
            appId: String,
        ) {
            shared.registerPushNotificationToken(deviceToken, appId)
        }

        override fun unregisterPushNotificationToken() {
            shared.unregisterPushNotificationToken()
        }

        override fun capturePushNotificationOpened(
            title: String?,
            body: String?,
            payload: Map<String, Any?>?,
            action: String?,
        ) {
            shared.capturePushNotificationOpened(title, body, payload, action)
        }
    }
}
