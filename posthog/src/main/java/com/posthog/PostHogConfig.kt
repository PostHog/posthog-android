package com.posthog

import com.posthog.errortracking.PostHogErrorTrackingConfig
import com.posthog.internal.EndpointSpec
import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogApiEndpoint
import com.posthog.internal.PostHogContext
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDefaultPersonPropertiesProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogFeatureFlagCalledProvider
import com.posthog.internal.PostHogFeatureFlagsInterface
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogNoOpLogger
import com.posthog.internal.PostHogOnRemoteConfigLoaded
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogQueue
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogRemoteConfig
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.replay.PostHogReplayNetworkCaptureProcessor
import com.posthog.internal.replay.PostHogReplayNetworkState
import com.posthog.logs.PostHogLogsConfig
import com.posthog.surveys.PostHogSurveysConfig
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicLong

/**
 * The SDK Config
 */
public open class PostHogConfig(
    /**
     * Your PostHog project token, which starts with `phc_`. Required, no default.
     *
     * Find it in your PostHog project settings:
     * https://us.posthog.com/settings/project-details#variables. Leading and trailing whitespace
     * is trimmed; when the result is blank, setup logs a message and the SDK stays disabled.
     * Formerly named `apiKey`.
     *
     * ```kotlin
     * val config = PostHogConfig(projectToken = "phc_your_project_token")
     * ```
     */
    projectToken: String,
    /**
     * The PostHog Host
     * Defaults to https://us.i.posthog.com
     * EU Host: https://eu.i.posthog.com
     *
     */
    host: String = DEFAULT_HOST,
    /**
     * Logs the debug logs to the [logger] if enabled
     * Defaults to false
     */
    public var debug: Boolean = false,
    /**
     * This flag prevents capturing any data if enabled
     * You can overwrite this value at runtime by calling [PostHog.optIn] or [PostHog.optOut]
     * Defaults to false
     */
    @Volatile
    public var optOut: Boolean = false,
    /**
     * Send a $feature_flag_called event when a feature flag is used automatically
     * Used by experiments
     *
     * Defaults to true
     */
    public var sendFeatureFlagEvent: Boolean = true,
    /**
     * Maximum number of distinct feature flag calls to cache for deduplication
     * When the cache is full, the least recently used entries are evicted
     * Defaults to 1000
     */
    public var featureFlagCalledCacheSize: Int = DEFAULT_FEATURE_FLAG_CALLED_CACHE_SIZE,
    /**
     * Preload feature flags automatically
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * Defaults to true
     */
    public var preloadFeatureFlags: Boolean = true,
    /**
     * Optional list of evaluation context tags for feature flag evaluation
     * When specified, only feature flags that have at least one matching evaluation tag will be evaluated
     * Feature flags with no evaluation tags will always be evaluated for backward compatibility
     * Example: listOf("production", "web", "checkout")
     * Defaults to null (evaluate all flags)
     */
    public var evaluationContexts: List<String>? = null,
    /**
     * Automatically set common device and app properties as person properties for feature flag evaluation.
     *
     * When enabled, the SDK will automatically set the following person properties:
     * - $app_version: App version from package info
     * - $app_build: App build number from package info
     * - $app_namespace: App namespace from package info
     * - $os_name: Operating system name (Android)
     * - $os_version: Operating system version
     * - $device_type: Device type (Mobile, Tablet, TV, etc.)
     * - $lib: The identifier of the SDK
     * - $lib_version: The version of the SDK
     *
     * This helps ensure feature flags that rely on these properties work correctly
     * without waiting for server-side processing of identify() calls.
     *
     * Default: true
     */
    public var setDefaultPersonProperties: Boolean = true,
    /**
     * Number of minimum events before they are sent over the wire
     * Defaults to 20
     */
    public var flushAt: Int = DEFAULT_FLUSH_AT,
    /**
     * Number of maximum events in memory and disk, when the maximum is exceed, the oldest
     * event is deleted and the new one takes place
     * Defaults to 1000
     */
    public var maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    /**
     * Number of maximum events in a batch call
     * Defaults to 50
     */
    public var maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    /**
     * Maximum number of retries for push subscription registration failures.
     *
     * This limit does not apply to event, replay, or log ingestion. Retryable ingestion
     * failures retain queued records for later flush triggers, subject to backoff.
     * Use [maxQueueSize] for events and replay, and [PostHogLogsConfig.maxBufferSize] for logs.
     *
     * Defaults to 3
     */
    public var pushNotificationSubscriptionMaxRetries: Int = 3,
    /**
     * Maximum number of retries for feature flag requests after transient network errors.
     * Defaults to 1. Set to 0 to disable feature flag request retries.
     */
    public var featureFlagRequestMaxRetries: Int = 1,
    // (30).toDuration(DurationUnit.SECONDS) requires Kotlin 1.6
    /**
     * Interval in seconds for sending events over the wire
     * The lower the number, most likely more battery is used
     * Defaults to 30s
     */
    @Suppress("ktlint:standard:no-consecutive-comments")
    public var flushIntervalSeconds: Int = DEFAULT_FLUSH_INTERVAL_SECONDS,
    /**
     * Hook for encrypt and decrypt events
     * Devices are sandbox so likely not needed
     * Defaults to no encryption
     */
    public var encryption: PostHogEncryption? = null,
    /**
     * Enable Recording of Session Replays for Android
     * Requires Record user sessions to be enabled in the PostHog Project Settings
     * Defaults to false
     */
    public var sessionReplay: Boolean = false,
    /**
     * Hook that allows for modification of the default mechanism for
     * generating anonymous id (which as of now is just random UUID v7)
     */
    public var getAnonymousId: ((UUID) -> UUID) = { it },
    /**
     * Flag to reuse the anonymous id.
     * If enabled, the anonymous id will be reused across `identify()` and `reset()` calls.
     *
     * Events captured before the user has identified won't be linked to the identified user, e.g.:
     *
     * Guest user (anonymous id) captures an event (click on X).
     *
     * User logs in (User A) calls identify
     * User A captures an event (clicks on Y)
     * User A logs out (calls reset)
     *
     * Guest user (reused anonymous id) captures an event (click on Z)
     *
     * click on X and click on Z events will be associated to the same user (anonymous id)
     *
     * clicks on Y event will be associated only with User A
     *
     * This will allow you to reuse the anonymous id as a Guest user, but all the events happening before
     * or after the user logs in and logs out won't be associated.
     *
     * Defaults to false.
     */
    public var reuseAnonymousId: Boolean = false,
    /**
     * Determines the behavior for processing user profiles.
     * - `ALWAYS`: We will process persons data for all events.
     * - `NEVER`: Never processes user profile data. This means that anonymous users will not be merged when they sign up or log in.
     * - `IDENTIFIED_ONLY` (default): we will only process persons when you call `identify`, `alias`, and `group`, Anonymous users won't get person profiles.
     */
    public var personProfiles: PersonProfiles = PersonProfiles.IDENTIFIED_ONLY,
    /**
     * Whether the SDK loads surveys and shows the ones that match.
     *
     * Defaults to `true`. Surveys display only when the app depends on
     * `com.posthog:posthog-android-surveys-compose` or sets `surveysConfig.surveysDelegate`;
     * without either, the SDK doesn't match or show surveys. Surveys must also be enabled in
     * the PostHog project settings. Set to `false` to stop loading and showing surveys.
     *
     * ```kotlin
     * val config = PostHogAndroidConfig(projectToken = "phc_...").apply {
     *     surveys = false
     * }
     * ```
     */
    public var surveys: Boolean = true,
    /**
     * Configures an optional HTTP proxy for the PostHog API client.
     *
     * When set, all requests made will be routed through the specified proxy server.
     *
     * Example:
     * ```
     * val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("proxy.example.com",8080))
     * ```
     * - `type`: Type representing the proxy type
     * - `hostname`: The hostname or IP address of the proxy server.
     * - `port`: The port number on which the proxy server is listening.
     *
     * Default: `null` (no proxy).
     */
    public var proxy: Proxy? = null,
    /**
     * Configuration for PostHog Surveys feature. (Intended for internal use only)
     *
     * Note: Not fully supported or documented yet. Primarily used by hybrid SDKs to attach a custom display logic.
     */
    public var surveysConfig: PostHogSurveysConfig = PostHogSurveysConfig(),
    /**
     * Configuration for the logs subsystem. See [PostHogLogsConfig] for
     * per-field mutability semantics — resource attributes and the
     * `flushAt` / `maxBatchSize` knobs are snapshotted at setup; the
     * `beforeSend` chain, `maxBufferSize`, and `flushIntervalSeconds`
     * remain live.
     */
    public var logs: PostHogLogsConfig = PostHogLogsConfig(),
    /**
     * Factory to instantiate a custom [com.posthog.internal.PostHogRemoteConfigInterface] implementation.
     */
    public val remoteConfigProvider: (
        PostHogConfig,
        PostHogApi,
        ExecutorService,
        PostHogDefaultPersonPropertiesProvider?,
        PostHogOnRemoteConfigLoaded?,
        PostHogFeatureFlagCalledProvider?,
    ) -> PostHogFeatureFlagsInterface = DEFAULT_REMOTE_CONFIG_PROVIDER,
    /**
     * Factory to instantiate a custom queue implementation.
     */
    @PostHogInternal
    public val queueProvider: (
        PostHogConfig,
        PostHogApi,
        PostHogApiEndpoint,
        String?,
        ExecutorService,
    ) -> PostHogQueueInterface<PostHogEvent> = DEFAULT_QUEUE_PROVIDER,
    /**
     * Configuration for PostHog Error Tracking feature.
     */
    public val errorTrackingConfig: PostHogErrorTrackingConfig = PostHogErrorTrackingConfig(),
    /**
     * The release identifier used to identify the correct proguard mappings (mapping.txt)
     * in order to make minified stack traces into human readable stack traces
     *
     * If not set, this will be automatically set to a composed version of your app eg:
     * com.posthog.mobile@1.0.0+1
     * Where:
     *   'com.posthog.mobile' is the applicationId
     *   '1.0.0' is the versionName
     *   '1' is the versionCode
     *
     *   It can also be a git sha, the hash of the mapping file, etc
     *   it should be the very same identifier (map-id) used to upload the mapping to the PostHog servers
     *
     *   Soon a Gradle plugin will be provided to do the injection of this identifier automatically
     *
     *  CLI command example:
     *   posthog-cli exp proguard upload --path "app/build/outputs/mapping/release/mapping.txt" --map-id "com.posthog.mobile@1.0.0+1"
     */
    public var releaseIdentifier: String? = null,
    /**
     * Optional bootstrap configuration that seeds identity and feature-flag state before any
     * network request completes. Identity is seeded only on the very first launch, when nothing
     * has been persisted yet. The feature-flag snapshot is applied on every launch as the initial
     * layer — served immediately and taking precedence over any persisted flag cache — until the
     * first `/flags` response replaces it (a complete response drops bootstrapped-only keys; a
     * partial or errored one keeps the keys it did not recompute) or `reset()` drops it. See
     * [PostHogBootstrapConfig] for the precedence rules.
     *
     * Must be set before [PostHog.setup]; it is read once during setup, so mutating it afterward
     * has no effect.
     *
     * Defaults to null (no bootstrap).
     */
    public var bootstrap: PostHogBootstrapConfig? = null,
    /**
     * Hook that supplies a signed identity token for push subscription requests, enabling the
     * optional identity verification of the push subscriptions API.
     *
     * Invoked with the distinctId and appId the request is about to carry, whenever a token is
     * needed and none is cached for that exact pair — and once more after a 401 rejection. Your
     * backend mints the token — an HS256 JWT signed with the project's secret API key (never
     * embedded in the app), with claims `sub` = distinct id, `app_id`, `aud` =
     * "posthog:push_identity", and an `exp` — and you pass it to `completion`, from any thread. Pass `completion(null)`
     * when no token can be minted (e.g. the user is anonymous); the request is then sent without
     * one. `completion` must be called exactly once: further calls are ignored, and never calling
     * it strands the current registration until the next app launch.
     *
     * The hook itself runs on the SDK's push executor thread (only `completion` may be called from
     * any thread), so return quickly: do the token minting asynchronously and call `completion` when
     * it finishes. Blocking here stalls the push retry/offline-resume loop.
     *
     * Defaults to null (requests are sent without an identity token).
     */
    public var pushIdentityProvider: ((distinctId: String, appId: String, completion: (String?) -> Unit) -> Unit)? = null,
) {
    /**
     * Whether the SDK stores the opt-out state itself and restores it on the next setup.
     *
     * Defaults to true: [PostHog.optIn] and [PostHog.optOut] write the state to disk, and it is read
     * back on the first consent check after storage becomes readable, where it takes precedence over
     * [optOut]. A runtime choice made by the user therefore outlives the app's configured default.
     *
     * When false, the SDK neither reads nor writes its own copy: [optOut] is the truth at setup, and
     * [PostHog.optIn]/[PostHog.optOut] change only the running SDK.
     *
     * When true and the layer above already owns consent, a value stored by an earlier launch can
     * outrank the [optOut] passed here — so a host whose own state says opted out can still start the
     * SDK opted in, and capture what it reports during setup.
     *
     * Set it to false only when that layer keeps its own consent store; leave it true otherwise,
     * including for hosts that merely wrap the SDK without owning consent.
     *
     * ```kotlin
     * val config = PostHogAndroidConfig(projectToken = "<ph_project_token>").apply {
     *     persistOptOut = false
     *     optOut = myConsentManager.isOptedOut
     * }
     * PostHogAndroid.setup(context, config)
     * ```
     *
     * Must be set before [PostHog.setup]. Flipping it afterwards does not re-resolve a value already
     * read from storage, but does change whether [PostHog.optIn]/[PostHog.optOut] write to disk.
     */
    @PostHogInternal
    @Volatile
    public var persistOptOut: Boolean = true

    /**
     * Skip server-side GeoIP enrichment for captured events and feature flag requests.
     * When enabled, the server won't infer the user's location from their IP address.
     *
     * Default: false.
     */
    @Volatile
    public var disableGeoIp: Boolean = false

    @Volatile
    private var tracingHeadersList: List<String>? = null

    /**
     * When set, PostHog injects tracing headers into OkHttp requests whose destination hostname
     * exactly matches one of the configured hostnames. Use it to link the app's network requests
     * to the backend events, errors, and LLM traces that a server-side PostHog SDK captures.
     *
     * Injected headers, each sent only when its value exists:
     * - `X-POSTHOG-DISTINCT-ID`
     * - `X-POSTHOG-SESSION-ID`
     *
     * Notes:
     * - List hostnames only, with no protocol or path
     * - Requires installing [PostHogOkHttpInterceptor] on each [OkHttpClient] that should send tracing headers
     * - Hostname matching is exact and does not include ports or subdomain wildcards
     * - The Android SDK does not send `X-POSTHOG-WINDOW-ID` because mobile apps do not have a per-window/tab concept
     * - Existing values for these headers will be overwritten when PostHog provides a value
     * - Reading this property returns a snapshot
     */
    @get:JvmSynthetic
    public var tracingHeaders: List<String>?
        get() = tracingHeadersList?.let { ArrayList(it) }
        set(value) {
            tracingHeadersList = value?.let { ArrayList(it) }
        }

    /**
     * Optional custom OkHttpClient for HTTP requests.
     *
     * When set, the SDK will use this client instead of creating its own.
     * The provided client should be configured with any necessary interceptors,
     * timeouts, and other settings required for your use case.
     *
     * Note: If both `proxy` and `httpClient` are set, the `httpClient` takes precedence
     * and the `proxy` setting will be ignored.
     *
     * Default: `null` (SDK creates its own client).
     */
    @PostHogInternal
    public var httpClient: OkHttpClient? = null

    /**
     * Custom headers to send with every request to the PostHog API.
     *
     * Useful for reverse-proxy setups that require authentication. Capture requests
     * (`/i/v1/analytics/events`) send the project token in an `Authorization: Bearer` header, which
     * replaces an `Authorization` header set here, so authenticate your proxy with a different
     * header, such as `X-Proxy-Token`. Other requests still send your `Authorization` header.
     *
     * Read once when the SDK is set up; changes after setup are ignored.
     *
     * Default: empty (no extra headers).
     */
    @Volatile
    public var requestHeaders: Map<String, String> = emptyMap()

    /**
     * How the SDK compresses request bodies before sending them to the PostHog API.
     *
     * Set this to [PostHogCompression.NONE] when something between the app and PostHog alters the
     * compressed body, e.g. on a managed work profile, which makes the server reject the request.
     *
     * Has no effect when [httpClient] is set, because the SDK only installs the compressing
     * interceptor on the client it builds itself.
     *
     * Default: [PostHogCompression.GZIP].
     */
    public var compression: PostHogCompression = PostHogCompression.GZIP

    /**
     * How the SDK compresses [PostHog.captureAi] request bodies, separately from [compression].
     *
     * When [httpClient] is set, it applies only if that client installs a [com.posthog.internal.GzipRequestInterceptor],
     * which the SDK then reads this setting through for AI requests.
     *
     * Default: [PostHogCompression.GZIP].
     */
    public var captureAiCompression: PostHogCompression = PostHogCompression.GZIP

    /**
     * Maximum number of [PostHog.captureAi] events kept in their on-disk queue before the oldest
     * are dropped.
     *
     * AI events can be megabytes, so this is lower than [maxQueueSize]. The queue also keeps at most
     * 50 MiB of AI events, whatever this is set to. The same limits apply to AI events still waiting
     * to be written to disk, for example during a slow upload: over them, the oldest waiting events
     * are dropped. A value of 0 or less uses the default.
     *
     * Default: 100.
     */
    public var captureAiMaxQueueSize: Int = DEFAULT_CAPTURE_AI_MAX_QUEUE_SIZE

    /**
     * How long, in seconds, a [PostHog.captureAi] request can go without network activity before it
     * times out: its HTTP client's read and write timeouts.
     *
     * AI requests can carry several MB, so this is longer than for other requests, which keep
     * OkHttp's 10 second defaults. A value of 0 or less uses the default.
     *
     * Default: 60.
     */
    public var captureAiTimeout: Int = DEFAULT_CAPTURE_AI_TIMEOUT_SECONDS

    /**
     * The largest [PostHog.captureAi] event that you want to send, as bytes of its serialized
     * properties. PostHog may lower it: the SDK learns the project's limit from capture, keeps it for
     * the next launch, and uses the smaller of the two. The SDK compares the whole serialized event,
     * measured before [encryption], with this limit plus 64 KiB for the fields around the properties.
     * In earlier versions this value bounded the whole event, so the same value now lets up to 64 KiB more through.
     *
     * An event over the limit is sent without its content (`$ai_input`, `$ai_output`, `$ai_output_choices`,
     * `$ai_input_state`, `$ai_output_state` and `$ai_tools`), marked with `$ai_content_removal_reason`
     * and `$ai_event_bytes_before_removal`. If it is still over, `captureAi` returns null and logs only the
     * event name and the limit. The SDK logs a warning once when PostHog's limit is below this value.
     *
     * Until capture reports a limit, the SDK uses this value, or [CAPTURE_AI_STARTING_MAX_EVENT_BYTES]
     * when it is not set. Set it above PostHog's limit only when your project has been granted a higher
     * one. The largest value is 48000000; a larger one uses that and logs a warning. A value of 0 or
     * less leaves it unset.
     *
     * Default: 0 (not set).
     */
    public var captureAiMaxEventBytes: Int = 0

    /**
     * Your PostHog project token, trimmed of leading and trailing whitespace.
     *
     * Find it in your PostHog project settings:
     * https://us.posthog.com/settings/project-details#variables. Set it through the constructor;
     * there is no default.
     *
     * ```kotlin
     * val token = PostHogConfig(projectToken = "phc_your_project_token").projectToken
     * ```
     */
    public val projectToken: String = projectToken.trim()

    /**
     * The PostHog Host
     * Defaults to https://us.i.posthog.com
     * EU Host: https://eu.i.posthog.com
     */
    public val host: String = host.trim().ifBlank { DEFAULT_HOST }

    @PostHogInternal
    public var logger: PostHogLogger = PostHogNoOpLogger()

    @PostHogInternal
    public val serializer: PostHogSerializer by lazy {
        PostHogSerializer(this)
    }

    @PostHogInternal
    public var context: PostHogContext? = null

    @PostHogInternal
    public var sdkName: String = "posthog-java"

    @PostHogInternal
    public var sdkVersion: String = BuildConfig.VERSION_NAME

    internal val userAgent: String
        get() {
            return "$sdkName/$sdkVersion"
        }

    // Incremented on reset(), optOut(), effective optIn(), close(), and subsequent setup() so network timing
    // records started before an identity or SDK lifecycle change are discarded, including through
    // custom PostHogInterface wrappers.
    internal val networkLifecycleGeneration: AtomicLong = AtomicLong(0L)

    @PostHogInternal
    public var legacyStoragePrefix: String? = null

    @PostHogInternal
    public var storagePrefix: String? = null

    @PostHogInternal
    public var replayStoragePrefix: String? = null

    @PostHogInternal
    public var logsStoragePrefix: String? = null

    @PostHogInternal
    public var aiStoragePrefix: String? = null

    @PostHogInternal
    public var cachePreferences: PostHogPreferences? = null

    @PostHogInternal
    public var networkStatus: PostHogNetworkStatus? = null

    @PostHogInternal
    public var snapshotEndpoint: String = "/s/"

    /**
     * Provider for the local session recording sample rate.
     * Set by platform-specific modules (e.g., Android) to supply the sample rate
     * from the session replay config without duplicating the field.
     */
    @PostHogInternal
    public var sampleRateProvider: (() -> Double?)? = null

    @PostHogInternal
    @Volatile
    public var captureNetworkHeadersProvider: (() -> Boolean)? = null

    @PostHogInternal
    @Volatile
    public var captureNetworkBodiesProvider: (() -> Boolean)? = null

    @PostHogInternal
    @Volatile
    public var maskCapturedNetworkRequestProvider: (() -> PostHogMaskCapturedNetworkRequest?)? = null

    @PostHogInternal
    public val replayNetworkState: PostHogReplayNetworkState = PostHogReplayNetworkState()

    @PostHogInternal
    public val replayNetworkCaptureProcessor: PostHogReplayNetworkCaptureProcessor =
        PostHogReplayNetworkCaptureProcessor()

    init {
        replayNetworkState.bindStopCleanup { explicit ->
            replayNetworkCaptureProcessor.clearPending(onlyNonExplicitStopScoped = !explicit)
        }
    }

    /**
     * Runs the [PostHog.onFeatureFlags] listeners. Set by platform-specific modules (e.g., Android)
     * to deliver them on the main thread. When null, they run on the SDK's remote config thread.
     */
    @PostHogInternal
    public var featureFlagsListenerExecutor: Executor? = null

    /**
     * Reference to the PostHogRemoteConfig instance, set during setup.
     * Used by integrations to check remote config values.
     */
    @PostHogInternal
    public var remoteConfigHolder: PostHogRemoteConfig? = null

    @PostHogInternal
    public var dateProvider: PostHogDateProvider = PostHogDeviceDateProvider()

    private val integrationsList: MutableList<PostHogIntegration> = mutableListOf()
    private val integrationLock = Any()

    /**
     * Hook that allows to sanitize the event
     * The hook is called before the event is cached or sent over the wire
     */
    private val beforeSend: MutableList<PostHogBeforeSend> = mutableListOf()
    private val beforeSendLock = Any()

    /**
     * The beforeSend list
     */
    public val beforeSendList: List<PostHogBeforeSend>
        get() {
            val list: List<PostHogBeforeSend>
            synchronized(beforeSendLock) {
                list = beforeSend.toList()
            }
            return list
        }

    /**
     * Adds a new PostHogBeforeSend
     * @param beforeSend the beforeSend
     */
    public fun addBeforeSend(beforeSend: PostHogBeforeSend) {
        synchronized(beforeSendLock) {
            this.beforeSend.add(beforeSend)
        }
    }

    /**
     * Removes the PostHogBeforeSend
     * @param beforeSend the beforeSend
     */
    public fun removeBeforeSend(beforeSend: PostHogBeforeSend) {
        synchronized(beforeSendLock) {
            this.beforeSend.remove(beforeSend)
        }
    }

    /**
     * The integrations list
     */
    public val integrations: List<PostHogIntegration>
        get() {
            val list: List<PostHogIntegration>
            synchronized(integrationLock) {
                list = integrationsList.toList()
            }
            return list
        }

    /**
     * Adds a new integration
     * @param integration the Integration
     */
    public fun addIntegration(integration: PostHogIntegration) {
        synchronized(integrationLock) {
            integrationsList.add(integration)
        }
    }

    /**
     * Removes the integration
     * @param integration the Integration
     */
    public fun removeIntegration(integration: PostHogIntegration) {
        synchronized(integrationLock) {
            integrationsList.remove(integration)
        }
    }

    public companion object {
        /** Shared default for [flushAt] and [PostHogLogsConfig.flushAt]. */
        public const val DEFAULT_FLUSH_AT: Int = 20

        /** Shared default for [maxBatchSize] and [PostHogLogsConfig.maxBatchSize]. */
        public const val DEFAULT_MAX_BATCH_SIZE: Int = 50

        /** Shared default for [maxQueueSize] and [PostHogLogsConfig.maxBufferSize]. */
        public const val DEFAULT_MAX_QUEUE_SIZE: Int = 1000

        /** Shared default for [flushIntervalSeconds] and [PostHogLogsConfig.flushIntervalSeconds]. */
        public const val DEFAULT_FLUSH_INTERVAL_SECONDS: Int = 30

        /** Default for [captureAiMaxQueueSize]. */
        public const val DEFAULT_CAPTURE_AI_MAX_QUEUE_SIZE: Int = 100

        /** Default for [captureAiTimeout]. */
        public const val DEFAULT_CAPTURE_AI_TIMEOUT_SECONDS: Int = 60

        /** The limit on an AI event's properties used by [captureAiMaxEventBytes] until capture reports the project's own: 12 MB. */
        public const val CAPTURE_AI_STARTING_MAX_EVENT_BYTES: Int = 12_000_000

        /** The 4.0 default of [captureAiMaxEventBytes]: 8 MiB + 64 KiB. It no longer applies; the option is unset by default. */
        @Deprecated("The option is unset by default; capture reports the limit. See CAPTURE_AI_STARTING_MAX_EVENT_BYTES.")
        public const val DEFAULT_CAPTURE_AI_MAX_EVENT_BYTES: Int = 8 * 1024 * 1024 + 64 * 1024

        public const val DEFAULT_US_HOST: String = "https://us.i.posthog.com"
        public const val DEFAULT_US_ASSETS_HOST: String = "https://us-assets.i.posthog.com"

        // flutter uses it
        public const val DEFAULT_HOST: String = DEFAULT_US_HOST

        public const val DEFAULT_EU_HOST: String = "https://eu.i.posthog.com"
        public const val DEFAULT_EU_ASSETS_HOST: String = "https://eu-assets.i.posthog.com"

        public const val DEFAULT_FEATURE_FLAG_CALLED_CACHE_SIZE: Int = 1000
    }
}

private val DEFAULT_REMOTE_CONFIG_PROVIDER: (
    PostHogConfig,
    PostHogApi,
    ExecutorService,
    PostHogDefaultPersonPropertiesProvider?,
    PostHogOnRemoteConfigLoaded?,
    PostHogFeatureFlagCalledProvider?,
) -> PostHogFeatureFlagsInterface =
    {
            config,
            api,
            executor,
            defaultPersonPropertiesProvider,
            onRemoteConfigLoaded,
            featureFlagCalledProvider,
        ->
        PostHogRemoteConfig(
            config,
            api,
            executor,
            defaultPersonPropertiesProvider ?: PostHogDefaultPersonPropertiesProvider {
                emptyMap()
            },
            featureFlagCalledProvider ?: PostHogFeatureFlagCalledProvider { _, _ -> },
            onRemoteConfigLoaded,
        )
    }

private val DEFAULT_QUEUE_PROVIDER: (
    PostHogConfig,
    PostHogApi,
    PostHogApiEndpoint,
    String?,
    ExecutorService,
) -> PostHogQueueInterface<PostHogEvent> =
    { config, api, endpoint, storagePrefix, executor ->
        val spec =
            when (endpoint) {
                PostHogApiEndpoint.BATCH -> EndpointSpec.batch(config, api, storagePrefix)
                PostHogApiEndpoint.SNAPSHOT -> EndpointSpec.snapshot(config, api, storagePrefix)
            }
        PostHogQueue(config, spec, executor)
    }
