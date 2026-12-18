package com.posthog.server

import com.posthog.BuildConfig
import com.posthog.PostHogBeforeSend
import com.posthog.PostHogEncryption
import com.posthog.PostHogExperimental
import com.posthog.PostHogIntegration
import com.posthog.PostHogOnFeatureFlags
import com.posthog.server.internal.PostHogFeatureFlags
import com.posthog.server.internal.PostHogMemoryQueue
import com.posthog.server.internal.PostHogServerContext
import java.net.Proxy
import java.util.Collections

/**
 * Server-side SDK configuration.
 *
 * Create instances directly in Kotlin, or use [builder] from Java.
 */
public open class PostHogConfig constructor(
    /**
     * Your PostHog project token, which starts with `phc_`. Required, no default.
     *
     * Find it in your PostHog project settings:
     * https://us.posthog.com/settings/project-details#variables. Leading and trailing whitespace
     * is trimmed. Formerly named `apiKey`.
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
     * Send a $feature_flag_called event when a feature flag is used automatically
     * Used by experiments
     *
     * Defaults to true
     */
    public var sendFeatureFlagEvent: Boolean = true,
    /**
     * Preload feature flags automatically
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * Defaults to true
     */
    public var preloadFeatureFlags: Boolean = true,
    /**
     * Preload PostHog remote config automatically
     * Defaults to true
     */
    @Deprecated(
        message = "Remote config is now always enabled. This option is a no-op and will be removed in a future version.",
        level = DeprecationLevel.WARNING,
    )
    public var remoteConfig: Boolean = true,
    /**
     * Number of minimum events before they are sent over the wire
     * Defaults to 100
     */
    public var flushAt: Int = DEFAULT_FLUSH_AT,
    /**
     * Number of maximum events in memory and disk, when the maximum is exceed, the oldest
     * event is deleted and the new one takes place
     * Defaults to 10000
     */
    public var maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    /**
     * Number of maximum events in a batch call
     * Defaults to 100
     */
    public var maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    /**
     * Interval in seconds for sending events over the wire
     * The lower the number, most likely more battery is used
     * Defaults to 5s
     */
    public var flushIntervalSeconds: Int = DEFAULT_FLUSH_INTERVAL_SECONDS,
    /**
     * Hook for encrypt and decrypt events
     * Devices are sandbox so likely not needed
     * Defaults to no encryption
     */
    public var encryption: PostHogEncryption? = null,
    /**
     * Hook that is called when feature flag definitions are loaded.
     * This is called immediately if local evaluation is not enabled.
     * Defaults to no callback
     */
    public var onFeatureFlags: PostHogOnFeatureFlags? = null,
    /**
     * Optional HTTP proxy for requests to the PostHog API.
     * Defaults to null.
     */
    public var proxy: Proxy? = null,
    /**
     * The maximum size of the feature flag cache in memory
     * Defaults to 1000
     */
    @PostHogExperimental
    public var featureFlagCacheSize: Int = DEFAULT_FEATURE_FLAG_CACHE_SIZE,
    /**
     * The maximum age of a feature flag cache record in memory in milliseconds
     * Defaults to 5 minutes
     */
    @PostHogExperimental
    public var featureFlagCacheMaxAgeMs: Int = DEFAULT_FEATURE_FLAG_CACHE_MAX_AGE_MS,
    /**
     * The maximum size of the feature flag called cache in memory. This cache prevents
     * duplicate $feature_flag_called events from being sent by keeping track of per-user
     * feature flag usage.
     * Defaults to 1000
     */
    public var featureFlagCalledCacheSize: Int = DEFAULT_FEATURE_FLAG_CALLED_CACHE_SIZE,
    /**
     * Enable local evaluation of feature flags
     * When enabled, the SDK periodically fetches flag definitions and evaluates flags locally
     * without making API calls for each flag check. Falls back to API if evaluation is inconclusive.
     * Requires personalApiKey or flagDefinitionCacheProvider to be set.
     * Defaults to false
     */
    public var localEvaluation: Boolean = false,
    /**
     * Personal API key for fetching local-evaluation definitions from PostHog.
     * Not required to read definitions from flagDefinitionCacheProvider.
     * Defaults to null
     */
    personalApiKey: String? = null,
    /**
     * Interval in seconds for polling feature flag definitions for local evaluation
     * Non-zero values below 5 (including negative values) are raised to 5 seconds and a warning is logged.
     * Set to 0 to disable recurring polling: definitions are still loaded once at startup and
     * can be refreshed manually with reloadFeatureFlags().
     * Defaults to 30 seconds
     */
    public var pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS,
    /**
     * Evaluation contexts for feature flags
     * List of contexts (e.g., "web", "mobile", "checkout") used to filter
     * feature flag evaluations on the server side.
     * Defaults to null
     */
    public var evaluationContexts: List<String>? = null,
) {
    /**
     * Your PostHog project token, trimmed of leading and trailing whitespace.
     *
     * Find it in your PostHog project settings:
     * https://us.posthog.com/settings/project-details#variables. Set it through the constructor or
     * [builder]; there is no default.
     *
     * ```kotlin
     * val token = PostHogConfig(projectToken = "phc_your_project_token").projectToken
     * ```
     */
    public val projectToken: String = projectToken.trim()

    /**
     * Deprecated alias for [projectToken]; returns the same trimmed value.
     *
     * ```kotlin
     * val token = config.projectToken // instead of config.apiKey
     * ```
     */
    @Deprecated(
        "Deprecated in favor of projectToken. This will be removed in the next major version.",
        ReplaceWith("projectToken"),
    )
    public val apiKey: String
        get() = projectToken

    /**
     * The PostHog Host
     * Defaults to https://us.i.posthog.com
     * EU Host: https://eu.i.posthog.com
     */
    public val host: String = host.trim().ifBlank { DEFAULT_HOST }

    /**
     * Personal API key for fetching local-evaluation definitions from PostHog.
     * Not required to read definitions from [flagDefinitionCacheProvider].
     * Defaults to null
     */
    public var personalApiKey: String? = personalApiKey?.trim()?.ifBlank { null }

    /**
     * Shared cache provider for local-evaluation feature flag definitions.
     *
     * This can reduce duplicate definition fetches when multiple SDK instances run in
     * the same service. With [localEvaluation] enabled, instances without [personalApiKey]
     * only read cached definitions, without consulting fetch leadership or publishing.
     * Direct definition fetches still require [personalApiKey]. Defaults to null.
     */
    public var flagDefinitionCacheProvider: PostHogFlagDefinitionCacheProvider? = null

    /**
     * Identifier attached as `map_id` to exception stack frames so PostHog can find the symbols
     * uploaded for this build: a ProGuard/R8 mapping, or the source bundle that adds source code
     * to the frames. It must match the id the symbols were uploaded under, e.g. via
     * `posthog-cli proguard upload --path "mapping.txt" --map-id "<releaseIdentifier>"`.
     * When null, the SDK reads `posthog-meta.properties` on the classpath, which
     * `hog error-tracking process --kind jvm --meta-out` (hog 1.1.0 or newer) writes at build time,
     * also when a PostHog build plugin runs it. It takes the map id from
     * `io.posthog.proguard.mapid`, and sends the release id in `io.posthog.release.id` as
     * `$release_id` on exception events, so PostHog reports the build's release. Other events don't
     * carry it. When set, the SDK reads neither. Defaults to null (no `map_id` attached when that
     * file is absent too).
     */
    public var releaseIdentifier: String? = null

    /**
     * Package prefixes whose stack trace frames are marked in-app (`in_app: true`) on captured
     * exceptions, e.g. `listOf("com.yourcompany")`.
     * Docs https://posthog.com/docs/error-tracking
     *
     * When empty, every frame not matched by [inAppExcludes] is considered in-app.
     * [inAppExcludes] always wins over this list.
     * Defaults to an empty list.
     */
    public var inAppIncludes: List<String> = emptyList()

    /**
     * Package prefixes whose stack trace frames are never marked in-app on captured exceptions.
     * Excludes always win over [inAppIncludes].
     * Docs https://posthog.com/docs/error-tracking
     *
     * Defaults to [DEFAULT_IN_APP_EXCLUDES], which covers common JVM and framework packages
     * (JDK, Kotlin, Spring, Netty, servlet containers, HTTP clients, the PostHog SDK, ...).
     * Assigning your own list replaces these defaults; start from [DEFAULT_IN_APP_EXCLUDES]
     * if you only want to add entries.
     */
    public var inAppExcludes: List<String> = DEFAULT_IN_APP_EXCLUDES

    /**
     * Opt in to capturing uncaught exceptions for the whole JVM as `$exception` events.
     *
     * When true, [PostHog] installs a [Thread.defaultUncaughtExceptionHandler] on setup that
     * captures the crashing exception (`handled=false`, mechanism `onuncaughtexception`,
     * `$exception_source: jvm.uncaught_exception_handler`), flushes, and then delegates to the
     * previously registered handler. The handler is removed again on [PostHog.close].
     *
     * A main-thread crash is captured with `$exception_level` `fatal` (the process is expected to
     * terminate); an uncaught exception on any other thread kills only that thread, so it is
     * captured with level `error` and delivered like a regular event.
     *
     * Unlike the Android SDK, this is gated purely on this local flag — the server SDK never
     * fetches remote config, so no remote toggle is involved.
     *
     * The JVM has a single process-wide default handler, so capture is single-owner: the first
     * client that opts in installs the handler, later opted-in clients do not. Closing the owner
     * restores the previous handler — other still-open clients do not take over; capture resumes
     * with the next client that is set up with this flag enabled. Server apps normally run one
     * client per process, where none of this matters.
     *
     * Delivery for a fatal (main-thread) crash: the event takes a dedicated queue path that
     * enqueues and sends in one ordered task, draining the queue batch by batch and ignoring
     * [flushAt], while the crashing thread waits on it for a bounded timeout — so the crash gets a
     * network attempt before the JVM exits without ever blocking the crashing thread indefinitely.
     * Delivery stays best-effort, the same guarantee class the Android SDK provides: the drain can
     * hit its timeout, the HTTP attempt can fail, and an immediate hard exit can cut it short. See
     * [PostHog] for details.
     *
     * Docs https://posthog.com/docs/error-tracking
     * Defaults to false
     */
    public var captureUncaughtExceptions: Boolean = false

    private val beforeSendCallbacks = mutableListOf<PostHogBeforeSend>()
    private val integrations = mutableListOf<PostHogIntegration>()

    /**
     * Adds a before-send hook that can mutate or drop events before they are queued.
     *
     * @param beforeSend Hook to add.
     */
    public fun addBeforeSend(beforeSend: PostHogBeforeSend) {
        beforeSendCallbacks.add(beforeSend)
    }

    /**
     * Removes a previously added before-send hook.
     *
     * @param beforeSend Hook to remove.
     */
    public fun removeBeforeSend(beforeSend: PostHogBeforeSend) {
        beforeSendCallbacks.remove(beforeSend)
    }

    /**
     * Adds an integration to install when the SDK is set up.
     *
     * @param integration Integration to add.
     */
    public fun addIntegration(integration: PostHogIntegration) {
        integrations.add(integration)
    }

    @Suppress("DEPRECATION")
    @JvmSynthetic
    internal fun asCoreConfig(): com.posthog.PostHogConfig {
        val coreConfig =
            com.posthog.PostHogConfig(
                projectToken = projectToken,
                host = host,
                debug = debug,
                sendFeatureFlagEvent = sendFeatureFlagEvent,
                preloadFeatureFlags = preloadFeatureFlags,
                flushAt = flushAt,
                maxQueueSize = maxQueueSize,
                maxBatchSize = maxBatchSize,
                flushIntervalSeconds = flushIntervalSeconds,
                encryption = encryption,
                proxy = proxy,
                remoteConfigProvider = { config, api, _, _, _, _ ->
                    PostHogFeatureFlags(
                        config,
                        api,
                        cacheMaxAgeMs = featureFlagCacheMaxAgeMs,
                        cacheMaxSize = featureFlagCacheSize,
                        localEvaluation = localEvaluation,
                        personalApiKey = personalApiKey,
                        pollIntervalSeconds = pollIntervalSeconds,
                        onFeatureFlags = onFeatureFlags,
                        flagDefinitionCacheProvider = flagDefinitionCacheProvider,
                    )
                },
                queueProvider = { config, api, endpoint, _, executor ->
                    PostHogMemoryQueue(config, api, endpoint, executor)
                },
            )

        // Apply stored callbacks and integrations
        beforeSendCallbacks.forEach { coreConfig.addBeforeSend(it) }
        integrations.forEach { coreConfig.addIntegration(it) }

        // Set SDK identification
        coreConfig.sdkName = BuildConfig.SDK_NAME
        coreConfig.sdkVersion = BuildConfig.VERSION_NAME
        coreConfig.context = PostHogServerContext(coreConfig)

        // Propagate evaluationContexts if set
        coreConfig.evaluationContexts = evaluationContexts

        // Propagate releaseIdentifier so exception frames carry map_id for symbolication
        coreConfig.releaseIdentifier = releaseIdentifier

        // Error tracking: in-app frame classification
        coreConfig.errorTrackingConfig.inAppIncludes.addAll(inAppIncludes)
        coreConfig.errorTrackingConfig.inAppExcludes.addAll(inAppExcludes)

        return coreConfig
    }

    public companion object {
        public const val DEFAULT_US_HOST: String = "https://us.i.posthog.com"
        public const val DEFAULT_US_ASSETS_HOST: String = "https://us-assets.i.posthog.com"

        // flutter uses it
        public const val DEFAULT_HOST: String = DEFAULT_US_HOST

        public const val DEFAULT_EU_HOST: String = "https://eu.i.posthog.com"
        public const val DEFAULT_EU_ASSETS_HOST: String = "https://eu-assets.i.posthog.com"

        public const val DEFAULT_FLUSH_AT: Int = 100
        public const val DEFAULT_MAX_QUEUE_SIZE: Int = 10000
        public const val DEFAULT_MAX_BATCH_SIZE: Int = 100
        public const val DEFAULT_FLUSH_INTERVAL_SECONDS: Int = 5
        public const val DEFAULT_FEATURE_FLAG_CACHE_SIZE: Int = 1000
        public const val DEFAULT_FEATURE_FLAG_CACHE_MAX_AGE_MS: Int = 5 * 60 * 1000 // 5 minutes
        public const val DEFAULT_FEATURE_FLAG_CALLED_CACHE_SIZE: Int = 1000
        public const val DEFAULT_POLL_INTERVAL_SECONDS: Int = 30

        /**
         * Default [inAppExcludes] prefixes: common JVM, Kotlin, and server-framework packages
         * whose frames are noise in application stack traces. Assigning your own list to
         * [inAppExcludes] replaces these defaults.
         *
         * Unmodifiable: `List<String>` is only read-only in Kotlin, and this single instance is
         * shared by every config and builder that does not override it, so a Java caller reaching
         * the `@JvmField` could otherwise `set()` an element and change the default for the whole
         * process.
         */
        @JvmField
        public val DEFAULT_IN_APP_EXCLUDES: List<String> =
            Collections.unmodifiableList(
                listOf(
                    "java.",
                    "javax.",
                    "jakarta.",
                    "kotlin.",
                    "kotlinx.",
                    "scala.",
                    "sun.",
                    "com.sun.",
                    "jdk.",
                    "org.springframework.",
                    "io.netty.",
                    "org.apache.",
                    "org.eclipse.jetty.",
                    "io.undertow.",
                    "okhttp3.",
                    "okio.",
                    "com.posthog.",
                ),
            )

        /**
         * Creates a Java-friendly builder.
         *
         * @param apiKey Your PostHog project token, which starts with `phc_`. Find it in your
         *   PostHog project settings: https://us.posthog.com/settings/project-details#variables.
         *   Example: `PostHogConfig.builder("phc_your_project_token").build()`.
         * @return A new [Builder].
         */
        @JvmStatic
        public fun builder(apiKey: String): Builder = Builder(apiKey)

        /**
         * Deprecated form of the [PostHogConfig] constructor that takes `apiKey` instead of
         * `projectToken`, kept so Kotlin calls such as `PostHogConfig(apiKey = "phc_...")` still
         * compile. Every other parameter and default matches the constructor.
         *
         * ```kotlin
         * val config = PostHogConfig(projectToken = "phc_your_project_token") // instead of apiKey =
         * ```
         */
        @Deprecated(
            "Deprecated in favor of projectToken. This will be removed in the next major version.",
        )
        @Suppress("DEPRECATION")
        @JvmSynthetic
        public operator fun invoke(
            apiKey: String,
            host: String = DEFAULT_HOST,
            debug: Boolean = false,
            sendFeatureFlagEvent: Boolean = true,
            preloadFeatureFlags: Boolean = true,
            remoteConfig: Boolean = true,
            flushAt: Int = DEFAULT_FLUSH_AT,
            maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
            maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
            flushIntervalSeconds: Int = DEFAULT_FLUSH_INTERVAL_SECONDS,
            encryption: PostHogEncryption? = null,
            onFeatureFlags: PostHogOnFeatureFlags? = null,
            proxy: Proxy? = null,
            featureFlagCacheSize: Int = DEFAULT_FEATURE_FLAG_CACHE_SIZE,
            featureFlagCacheMaxAgeMs: Int = DEFAULT_FEATURE_FLAG_CACHE_MAX_AGE_MS,
            featureFlagCalledCacheSize: Int = DEFAULT_FEATURE_FLAG_CALLED_CACHE_SIZE,
            localEvaluation: Boolean = false,
            personalApiKey: String? = null,
            pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS,
            evaluationContexts: List<String>? = null,
        ): PostHogConfig =
            PostHogConfig(
                projectToken = apiKey,
                host = host,
                debug = debug,
                sendFeatureFlagEvent = sendFeatureFlagEvent,
                preloadFeatureFlags = preloadFeatureFlags,
                remoteConfig = remoteConfig,
                flushAt = flushAt,
                maxQueueSize = maxQueueSize,
                maxBatchSize = maxBatchSize,
                flushIntervalSeconds = flushIntervalSeconds,
                encryption = encryption,
                onFeatureFlags = onFeatureFlags,
                proxy = proxy,
                featureFlagCacheSize = featureFlagCacheSize,
                featureFlagCacheMaxAgeMs = featureFlagCacheMaxAgeMs,
                featureFlagCalledCacheSize = featureFlagCalledCacheSize,
                localEvaluation = localEvaluation,
                personalApiKey = personalApiKey,
                pollIntervalSeconds = pollIntervalSeconds,
                evaluationContexts = evaluationContexts,
            )
    }

    /**
     * Java-friendly builder for [PostHogConfig].
     *
     * @param apiKey Your PostHog project token, which starts with `phc_`. Find it in your PostHog
     *   project settings: https://us.posthog.com/settings/project-details#variables.
     */
    public class Builder(private val apiKey: String) {
        private var host: String = DEFAULT_HOST
        private var debug: Boolean = false
        private var sendFeatureFlagEvent: Boolean = true
        private var preloadFeatureFlags: Boolean = true

        @Suppress("DEPRECATION")
        private var remoteConfig: Boolean = true
        private var flushAt: Int = DEFAULT_FLUSH_AT
        private var maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE
        private var maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE
        private var flushIntervalSeconds: Int = DEFAULT_FLUSH_INTERVAL_SECONDS
        private var encryption: PostHogEncryption? = null
        private var onFeatureFlags: PostHogOnFeatureFlags? = null
        private var proxy: Proxy? = null
        private var featureFlagCacheSize: Int = DEFAULT_FEATURE_FLAG_CACHE_SIZE
        private var featureFlagCacheMaxAgeMs: Int = DEFAULT_FEATURE_FLAG_CACHE_MAX_AGE_MS
        private var featureFlagCalledCacheSize: Int = DEFAULT_FEATURE_FLAG_CALLED_CACHE_SIZE
        private var localEvaluation: Boolean? = null
        private var personalApiKey: String? = null
        private var pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS
        private var evaluationContexts: List<String>? = null
        private var flagDefinitionCacheProvider: PostHogFlagDefinitionCacheProvider? = null
        private var releaseIdentifier: String? = null
        private var inAppIncludes: List<String> = emptyList()
        private var inAppExcludes: List<String> = DEFAULT_IN_APP_EXCLUDES
        private var captureUncaughtExceptions: Boolean = false

        /**
         * Sets the PostHog ingestion host.
         *
         * @param host Host URL, usually [DEFAULT_US_HOST] or [DEFAULT_EU_HOST].
         * @return This builder.
         */
        public fun host(host: String): Builder = apply { this.host = host }

        /**
         * Enables or disables SDK debug logging.
         *
         * @param debug true to enable detailed SDK logs.
         * @return This builder.
         */
        public fun debug(debug: Boolean): Builder = apply { this.debug = debug }

        /**
         * Sets whether feature flag lookups send `$feature_flag_called` events by default.
         *
         * @param sendFeatureFlagEvent true to send usage events automatically.
         * @return This builder.
         */
        public fun sendFeatureFlagEvent(sendFeatureFlagEvent: Boolean): Builder = apply { this.sendFeatureFlagEvent = sendFeatureFlagEvent }

        /**
         * Sets whether feature flags are preloaded automatically during setup.
         *
         * @param preloadFeatureFlags true to preload feature flags.
         * @return This builder.
         */
        public fun preloadFeatureFlags(preloadFeatureFlags: Boolean): Builder = apply { this.preloadFeatureFlags = preloadFeatureFlags }

        /**
         * Sets the remote config preload flag.
         *
         * This option is deprecated because remote config is always enabled.
         *
         * @param remoteConfig Deprecated no-op value.
         * @return This builder.
         */
        @Deprecated(
            message = "Remote config is now always enabled. This option is a no-op and will be removed in a future version.",
            level = DeprecationLevel.WARNING,
        )
        @Suppress("DEPRECATION")
        public fun remoteConfig(remoteConfig: Boolean): Builder = apply { this.remoteConfig = remoteConfig }

        /**
         * Sets how many events are queued before an automatic flush.
         *
         * @param flushAt Event count threshold.
         * @return This builder.
         */
        public fun flushAt(flushAt: Int): Builder = apply { this.flushAt = flushAt }

        /**
         * Sets the maximum number of queued events kept in memory.
         *
         * @param maxQueueSize Maximum queued events.
         * @return This builder.
         */
        public fun maxQueueSize(maxQueueSize: Int): Builder = apply { this.maxQueueSize = maxQueueSize }

        /**
         * Sets the maximum number of events sent in one batch request.
         *
         * @param maxBatchSize Maximum batch size.
         * @return This builder.
         */
        public fun maxBatchSize(maxBatchSize: Int): Builder = apply { this.maxBatchSize = maxBatchSize }

        /**
         * Sets the periodic flush interval in seconds.
         *
         * @param flushIntervalSeconds Flush interval in seconds.
         * @return This builder.
         */
        public fun flushIntervalSeconds(flushIntervalSeconds: Int): Builder = apply { this.flushIntervalSeconds = flushIntervalSeconds }

        /**
         * Sets custom event encryption hooks.
         *
         * @param encryption Encryption implementation, or null for no encryption.
         * @return This builder.
         */
        public fun encryption(encryption: PostHogEncryption?): Builder = apply { this.encryption = encryption }

        /**
         * Sets the callback invoked when feature flags are loaded.
         *
         * @param onFeatureFlags Callback, or null for no callback.
         * @return This builder.
         */
        public fun onFeatureFlags(onFeatureFlags: PostHogOnFeatureFlags?): Builder = apply { this.onFeatureFlags = onFeatureFlags }

        /**
         * Sets an HTTP proxy for PostHog API requests.
         *
         * @param proxy Proxy to use, or null for no proxy.
         * @return This builder.
         */
        public fun proxy(proxy: Proxy?): Builder = apply { this.proxy = proxy }

        /**
         * Sets the maximum number of feature flag results cached in memory.
         *
         * @param featureFlagCacheSize Maximum cache entries.
         * @return This builder.
         */
        public fun featureFlagCacheSize(featureFlagCacheSize: Int): Builder = apply { this.featureFlagCacheSize = featureFlagCacheSize }

        /**
         * Sets the maximum age of a cached feature flag result in milliseconds.
         *
         * @param featureFlagCacheMaxAgeMs Maximum cache age in milliseconds.
         * @return This builder.
         */
        public fun featureFlagCacheMaxAgeMs(featureFlagCacheMaxAgeMs: Int): Builder =
            apply { this.featureFlagCacheMaxAgeMs = featureFlagCacheMaxAgeMs }

        /**
         * Sets the maximum number of distinct `$feature_flag_called` events tracked for deduplication.
         *
         * @param featureFlagCalledCacheSize Maximum deduplication cache entries.
         * @return This builder.
         */
        public fun featureFlagCalledCacheSize(featureFlagCalledCacheSize: Int): Builder =
            apply { this.featureFlagCalledCacheSize = featureFlagCalledCacheSize }

        /**
         * Enables or disables local feature flag evaluation.
         *
         * @param localEvaluation true to periodically fetch definitions and evaluate flags locally.
         * @return This builder.
         */
        public fun localEvaluation(localEvaluation: Boolean): Builder = apply { this.localEvaluation = localEvaluation }

        /**
         * Sets the personal API key used to fetch local feature flag definitions from PostHog.
         *
         * Setting a non-blank personal API key automatically enables [localEvaluation] unless it has
         * already been set explicitly.
         *
         * @param personalApiKey Personal API key, or null/blank to clear it.
         * @return This builder.
         */
        public fun personalApiKey(personalApiKey: String?): Builder =
            apply {
                this.personalApiKey = personalApiKey?.trim()?.ifBlank { null }
                if (localEvaluation == null) {
                    this.localEvaluation = this.personalApiKey != null
                }
            }

        /**
         * Sets how often local evaluation flag definitions are polled.
         *
         * Non-zero values below 5 (including negative values) are raised to 5 seconds and a warning is logged.
         * Use 0 to disable recurring polling; definitions are still loaded once at startup.
         *
         * @param pollIntervalSeconds Poll interval in seconds.
         * @return This builder.
         */
        public fun pollIntervalSeconds(pollIntervalSeconds: Int): Builder = apply { this.pollIntervalSeconds = pollIntervalSeconds }

        /**
         * Sets evaluation context tags that constrain which feature flags are evaluated.
         *
         * @param evaluationContexts Context tags, or null to evaluate all flags.
         * @return This builder.
         */
        public fun evaluationContexts(evaluationContexts: List<String>?): Builder = apply { this.evaluationContexts = evaluationContexts }

        /**
         * Sets the provider for caching feature flag definitions.
         * Enable [localEvaluation] to read cached definitions without a personal API key.
         *
         * @param flagDefinitionCacheProvider The cache provider, or null to use the default.
         * @return This builder.
         */
        public fun flagDefinitionCacheProvider(flagDefinitionCacheProvider: PostHogFlagDefinitionCacheProvider?): Builder =
            apply { this.flagDefinitionCacheProvider = flagDefinitionCacheProvider }

        /**
         * Sets the identifier attached as `map_id` to exception stack frames for symbolication.
         *
         * @param releaseIdentifier The map-id the build's symbols were uploaded under, or null to
         * read it, and the build's release id, from `posthog-meta.properties` on the classpath.
         * @return This builder.
         */
        public fun releaseIdentifier(releaseIdentifier: String?): Builder = apply { this.releaseIdentifier = releaseIdentifier }

        /**
         * Sets the package prefixes whose stack trace frames are marked in-app on captured
         * exceptions. [inAppExcludes] always wins over this list.
         *
         * The list is copied: the caller keeps a reference to what it passed, and a `List<String>`
         * parameter is only read-only from Kotlin, so without a copy a later mutation would reach
         * the built config.
         *
         * @param inAppIncludes Package prefixes, e.g. `listOf("com.yourcompany")`.
         * @return This builder.
         */
        public fun inAppIncludes(inAppIncludes: List<String>): Builder = apply { this.inAppIncludes = inAppIncludes.toList() }

        /**
         * Sets the package prefixes whose stack trace frames are never marked in-app on captured
         * exceptions, replacing [DEFAULT_IN_APP_EXCLUDES]. Excludes win over [inAppIncludes].
         *
         * Copied for the same reason as [inAppIncludes].
         *
         * @param inAppExcludes Package prefixes to exclude from in-app classification.
         * @return This builder.
         */
        public fun inAppExcludes(inAppExcludes: List<String>): Builder = apply { this.inAppExcludes = inAppExcludes.toList() }

        /**
         * Opts in to capturing uncaught JVM exceptions as `$exception` events.
         *
         * @param captureUncaughtExceptions true to install a global uncaught-exception handler on setup.
         * @return This builder.
         */
        public fun captureUncaughtExceptions(captureUncaughtExceptions: Boolean): Builder =
            apply { this.captureUncaughtExceptions = captureUncaughtExceptions }

        /**
         * Builds a [PostHogConfig] from the accumulated values.
         *
         * @return The configured server SDK config.
         */
        @Suppress("DEPRECATION")
        public fun build(): PostHogConfig {
            val config =
                PostHogConfig(
                    projectToken = apiKey,
                    host = host,
                    debug = debug,
                    sendFeatureFlagEvent = sendFeatureFlagEvent,
                    preloadFeatureFlags = preloadFeatureFlags,
                    remoteConfig = remoteConfig,
                    flushAt = flushAt,
                    maxQueueSize = maxQueueSize,
                    maxBatchSize = maxBatchSize,
                    flushIntervalSeconds = flushIntervalSeconds,
                    encryption = encryption,
                    onFeatureFlags = onFeatureFlags,
                    proxy = proxy,
                    featureFlagCacheSize = featureFlagCacheSize,
                    featureFlagCacheMaxAgeMs = featureFlagCacheMaxAgeMs,
                    featureFlagCalledCacheSize = featureFlagCalledCacheSize,
                    localEvaluation = localEvaluation ?: false,
                    personalApiKey = personalApiKey,
                    pollIntervalSeconds = pollIntervalSeconds,
                    evaluationContexts = evaluationContexts,
                )
            config.flagDefinitionCacheProvider = flagDefinitionCacheProvider
            config.releaseIdentifier = releaseIdentifier
            config.inAppIncludes = inAppIncludes
            config.inAppExcludes = inAppExcludes
            config.captureUncaughtExceptions = captureUncaughtExceptions
            return config
        }
    }
}
