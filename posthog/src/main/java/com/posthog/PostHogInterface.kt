package com.posthog

import com.posthog.logs.PostHogLogSeverity
import com.posthog.logs.PostHogLogger
import java.util.Date
import java.util.UUID

/**
 * The PostHog SDK entry point
 */
public interface PostHogInterface : PostHogCoreInterface {
    /**
     * Captures application log records into PostHog's logs product
     * (separate from product analytics events). Use the severity-specific
     * helpers ([PostHogLogger.trace], [debug][PostHogLogger.debug],
     * [info][PostHogLogger.info], [warn][PostHogLogger.warn],
     * [error][PostHogLogger.error], [fatal][PostHogLogger.fatal]) or the
     * generic [PostHogLogger.log].
     *
     * ```kotlin
     * posthog.logger.info("checkout opened")
     * posthog.logger.error("payment failed", mapOf("code" to "PAY_3001"))
     * ```
     *
     * Not to be confused with the internal `config.logger` debug sink.
     */
    public val logger: PostHogLogger

    /**
     * Captures a single log record into PostHog's logs product, with optional
     * W3C distributed-tracing correlation.
     *
     * Prefer the [logger] facade ([logger].info, .error, …) for everyday
     * logging. Reach for this entry point when you need to correlate a log
     * with a distributed trace by attaching [traceId] / [spanId] / [traceFlags].
     *
     * ```kotlin
     * posthog.captureLog(
     *     "payment failed",
     *     severity = PostHogLogSeverity.ERROR,
     *     attributes = mapOf("code" to "PAY_3001"),
     *     traceId = "4bf92f3577b34da6a3ce929d0e0e4736",
     *     spanId = "00f067aa0ba902b7",
     *     traceFlags = 0x01,
     * )
     * ```
     *
     * @param message the log message body; blank messages are dropped
     * @param severity the log severity, defaults to [PostHogLogSeverity.INFO]
     * @param attributes optional structured attributes; values must be
     *   JSON-serializable (`String`, `Number`, `Boolean`, `Date`, lists or
     *   maps of the same)
     * @param traceId optional 32-character lowercase hex W3C trace id. The
     *   ingestion service zeroes ids that are not exactly 16 bytes.
     * @param spanId optional 16-character lowercase hex W3C span id. The
     *   ingestion service zeroes ids that are not exactly 8 bytes.
     * @param traceFlags optional W3C trace flags bitfield (bit 0 is the
     *   `sampled` flag); emitted on the wire as `flags`.
     */
    public fun captureLog(
        message: String,
        severity: PostHogLogSeverity = PostHogLogSeverity.INFO,
        attributes: Map<String, Any>? = null,
        traceId: String? = null,
        spanId: String? = null,
        traceFlags: Int? = null,
    )

    /**
     * Captures events
     *
     * The event's properties are merged in this order, and later values win: properties the SDK
     * sets itself (such as `$os`, `$app_version`, `$screen_name`, `$is_identified` and the session
     * replay debug properties), registered super properties ([register]), [properties], then
     * `beforeSend`.
     *
     * Events captured while the device is offline are stored on the device. The SDK sends them
     * when the connection returns, or when the app next starts with a connection.
     *
     * Example:
     * ```
     * PostHog.capture("signed_up", options = mapOf("cookieless_mode" to true))
     * ```
     * @param event the event name
     * @param distinctId the distinctId, the generated [distinctId] is used if not given or blank
     * @param properties the custom properties
     * @param userProperties the user properties, set as a "$set" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param groups the groups, set as a "$groups" property, Docs https://posthog.com/docs/product-analytics/group-analytics
     * @param timestamp the event timestamp override. UTC is preferred; the equivalent instant is serialized in UTC. If omitted, the current time is used
     * @param options settings that tell PostHog how to process this event, sent apart from its
     *   properties. Known keys are `process_person_profile`, `cookieless_mode`,
     *   `disable_skew_correction` and `product_tour_id`; unknown keys are sent unchanged and
     *   ignored by PostHog. An option wins over its legacy property (`$process_person_profile`,
     *   `$cookieless_mode`, `$ignore_sent_at`, `$product_tour_id`) when the event is sent. The map
     *   is copied, and `beforeSend` can change it through [PostHogEvent.options]
     */
    public fun capture(
        event: String,
        distinctId: String? = null,
        properties: Map<String, Any>? = null,
        userProperties: Map<String, Any>? = null,
        userPropertiesSetOnce: Map<String, Any>? = null,
        groups: Map<String, String>? = null,
        timestamp: Date? = null,
        options: Map<String, Any?>? = null,
    )

    /**
     * Captures an AI observability event, such as `$ai_generation`, `$ai_span`, `$ai_trace` or
     * `$ai_embedding`, and sends it to PostHog's AI endpoint (`/i/v1/ai/events`), which accepts much
     * larger events than [capture].
     *
     * Takes the same arguments as [capture], merges properties in the same order and goes through
     * the same `beforeSend` hooks. The event is queued on disk separately from other events and sent
     * unchanged: the SDK doesn't redact or truncate prompts, outputs or media. PostHog drops an event
     * sent here whose name doesn't start with `$ai_`, and the SDK logs a debug message when it's
     * given one. [capture] never sends events here, even ones named `$ai_*`.
     *
     * AI events use [PostHogConfig.flushAt], [PostHogConfig.maxBatchSize] and
     * [PostHogConfig.flushIntervalSeconds], like other events, and
     * [PostHogConfig.captureAiCompression], [PostHogConfig.captureAiMaxQueueSize] and
     * [PostHogConfig.captureAiTimeout] instead of `compression`, `maxQueueSize` and the default
     * timeouts. A serialized event over the limit PostHog reports for the project, or
     * [PostHogConfig.captureAiMaxEventBytes] when that is lower, is sent without its AI content, and
     * dropped with a log line naming the event and the limit if it is still over. Requests carry up to about
     * 5 MiB of events, and the SDK sends as soon as that much is queued. Up to 50 MiB of AI events
     * are kept on disk; beyond that, the oldest are dropped.
     *
     * The size check serializes the event on the calling thread, so call this off the main thread
     * for large payloads such as images.
     *
     * Example:
     * ```
     * PostHog.captureAi(
     *     "\$ai_generation",
     *     properties = mapOf("\$ai_model" to "gpt-5", "\$ai_trace_id" to traceId),
     * )
     * ```
     * @param event the AI event name, such as `$ai_generation`
     * @param distinctId the distinctId, the generated [distinctId] is used if not given or blank
     * @param properties the custom properties
     * @param userProperties the user properties, set as a "$set" property
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property
     * @param groups the groups, set as a "$groups" property
     * @param timestamp the event timestamp override. UTC is preferred; the equivalent instant is serialized in UTC. If omitted, the current time is used
     * @param options settings that tell PostHog how to process this event, see `options` in [capture]
     * @return the event's uuid once it's handed to the queue, or null when it isn't: the SDK is
     *   disabled or opted out, the event name is empty, `beforeSend` dropped it, or it's over the
     *   size limit
     */
    public fun captureAi(
        event: String,
        distinctId: String? = null,
        properties: Map<String, Any>? = null,
        userProperties: Map<String, Any>? = null,
        userPropertiesSetOnce: Map<String, Any>? = null,
        groups: Map<String, String>? = null,
        timestamp: Date? = null,
        options: Map<String, Any?>? = null,
    ): UUID?

    /**
     * Captures exceptions
     * @param throwable the Throwable error
     * @param properties the custom properties
     * @param options settings that tell PostHog how to process the `$exception` event, see
     *   `options` in [capture]
     */
    public fun captureException(
        throwable: Throwable,
        properties: Map<String, Any>? = null,
        options: Map<String, Any?>? = null,
    )

    /**
     * Records a breadcrumb-style exception step. A snapshot of the recorded steps is
     * attached to every captured `$exception` event as `$exception_steps`, giving the
     * error-tracking UI a timeline of recent activity leading up to each error.
     *
     * The buffer is a rolling window scoped to the SDK instance: it persists across
     * captures and user identity changes, rotating only by byte-budget eviction
     * (see [com.posthog.errortracking.PostHogExceptionStepsConfig]).
     *
     * Recording never throws into the host app: an empty message is ignored with a
     * warning, and internal failures skip the step (logged via the configured logger).
     *
     * Recording is synchronous: the `$timestamp` is captured at call time and the step
     * is normalized, byte-budget enforced, and buffered before this method returns, so a
     * step recorded immediately before an exception or crash is present when it is
     * captured. The work is bounded and cheap, adding negligible latency to the caller.
     *
     * @param message a non-empty description of the step
     * @param properties optional user-supplied properties (the reserved keys
     * `$message` and `$timestamp` are stripped)
     */
    public fun addExceptionStep(
        message: String,
        properties: Map<String, Any>? = null,
    )

    /**
     * Reloads the feature flags
     *
     * The callback is invoked when the reload finishes, on a background thread. If the request fails,
     * [PostHogFeatureFlagsLoaded.errorsLoading] is `true` and the values are the last known flags. If
     * the SDK isn't set up, it's invoked right away with no flags and `errorsLoading` set to `true`.
     *
     * ```kotlin
     * PostHog.reloadFeatureFlags { loaded ->
     *     if (loaded.errorsLoading) {
     *         // The reload failed. loaded.variants holds the last known flags.
     *     }
     * }
     * ```
     *
     * @param onFeatureFlags the callback to get notified once the reload finishes, defaults to none
     */
    public fun reloadFeatureFlags(onFeatureFlags: PostHogFeatureFlagsCallback? = null)

    /**
     * Registers a callback that's invoked whenever feature flags are loaded or updated.
     *
     * On Android, the callback runs on the main thread, after the getters already return the new
     * values. On the JVM, it runs on the SDK's background remote config thread. It's
     * invoked after the SDK loads flags at startup (including from bootstrap values), after
     * [reloadFeatureFlags], and after calls that reload flags such as [identify], [group] or [reset].
     * If a load fails, [PostHogFeatureFlagsLoaded.errorsLoading] is `true` and the values are the last
     * known flags. If flags have already loaded when you register, it's also invoked with the current
     * values shortly afterwards.
     *
     * You can register before `setup()`, and the callback stays registered across `close()` and
     * `setup()`. Treat each invocation as "flags may have changed", not as an exactly-once event.
     *
     * ```kotlin
     * val subscription = PostHog.onFeatureFlags { loaded ->
     *     if (loaded.variants["new-checkout"] == "test") {
     *         // Show the test variant
     *     }
     * }
     *
     * // Later, stop listening
     * subscription.unsubscribe()
     * ```
     *
     * @param callback receives the enabled flags, their values, and whether loading failed
     * @return a subscription; call [PostHogFeatureFlagsSubscription.unsubscribe] to stop receiving updates
     */
    public fun onFeatureFlags(callback: PostHogFeatureFlagsCallback): PostHogFeatureFlagsSubscription

    /**
     * Returns whether a feature flag is enabled: a boolean flag returns its value, and a multivariate
     * flag is enabled when its variant isn't empty
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param key the Key
     * @param defaultValue the default value if not found, false if not given
     * @param sendFeatureFlagEvent (optional) If false, we won't send an $feature_flag_called event to PostHog.
     * @return Whether the feature flag is enabled.
     */
    public fun isFeatureEnabled(
        key: String,
        defaultValue: Boolean = false,
        sendFeatureFlagEvent: Boolean? = null,
    ): Boolean

    /**
     * Returns the feature flag value, or null if the flag has no value or the SDK is disabled.
     * Use `?:` for a fallback; it is never reported in the $feature_flag_called event.
     *
     * ```kotlin
     * val variant = PostHog.getFeatureFlag("my-flag") ?: "control"
     * ```
     *
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param key the Key
     * @param sendFeatureFlagEvent (optional) If false, we won't send an $feature_flag_called event to PostHog.
     * Defaults to [PostHogConfig.sendFeatureFlagEvent].
     * @return The feature flag value, or null if not found.
     */
    public fun getFeatureFlag(
        key: String,
        sendFeatureFlagEvent: Boolean? = null,
    ): Any?

    /**
     * Returns list of all feature flag result containing both value and payload.
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @return The currently loaded feature flag results, or null when flags are unavailable.
     */
    public fun getAllFeatureFlags(): List<FeatureFlagResult>?

    /**
     * Returns the feature flag result containing both value and payload.
     * This is the recommended way to access feature flags when you need both
     * the flag value and its payload atomically.
     *
     * Docs https://posthog.com/docs/feature-flags and https://posthog.com/docs/experiments
     * @param key The feature flag key
     * @param sendFeatureFlagEvent If false, won't send $feature_flag_called event to PostHog
     * @return FeatureFlagResult if the flag exists, null otherwise
     */
    public fun getFeatureFlagResult(
        key: String,
        sendFeatureFlagEvent: Boolean? = null,
    ): FeatureFlagResult?

    /**
     * Resets all the cached properties including the [distinctId]
     * The SDK will behave as its been setup for the first time
     */
    public fun reset()

    /**
     * Creates a group
     * Docs https://posthog.com/docs/product-analytics/group-analytics
     * @param type the Group type
     * @param key the Group key
     * @param groupProperties the Group properties, set as a "$group_set" property, Docs https://posthog.com/docs/product-analytics/group-analytics
     * @param options settings that tell PostHog how to process the `$groupidentify` event, see
     *   `options` in [capture]
     */
    public fun group(
        type: String,
        key: String,
        groupProperties: Map<String, Any>? = null,
        options: Map<String, Any?>? = null,
    )

    /**
     * Captures a screen view event
     * @param screenTitle the screen title. It takes precedence over a `$screen_name` key in [properties].
     * @param properties the custom properties
     * @param options settings that tell PostHog how to process the `$screen` event, see
     *   `options` in [capture]
     */
    public fun screen(
        screenTitle: String,
        properties: Map<String, Any>? = null,
        options: Map<String, Any?>? = null,
    )

    /**
     * Creates an alias for the user
     * Docs https://posthog.com/docs/product-analytics/identify#alias-assigning-multiple-distinct-ids-to-the-same-user
     * @param alias the alias
     * @param options settings that tell PostHog how to process the `$create_alias` event, see
     *   `options` in [capture]
     */
    public fun alias(
        alias: String,
        options: Map<String, Any?>? = null,
    )

    /**
     * Register a property to always be sent with all the following events until you call
     * [unregister] with the same key. The property persists across app restarts.
     * PostHogPreferences.ALL_INTERNAL_KEYS are not allowed since they are internal and used by
     * the SDK only.
     * A registered `$process_person_profile` isn't sent with `$identify`, `$create_alias`,
     * `$merge_dangerously`, `$groupidentify`, `$set` or `$set_once`, so it can't stop those events
     * from updating persons and groups. A value passed on the call still applies.
     * @param key the Key
     * @param value the Value
     */
    public fun register(
        key: String,
        value: Any,
    )

    /**
     * Unregisters the previously set property to be sent with all the following events
     * @param key the Key
     */
    public fun unregister(key: String)

    /**
     * Sets the `$app_language` property: the language your app displays, sent with every event.
     *
     * Call it at startup and whenever the language changes, because the value is kept in memory
     * only. It overrides the language the SDK detects, and survives [reset].
     *
     * Default: on Android 13+ the SDK detects the language from your `localeConfig` declaration, and
     * on Android 6-12 it sends no `$app_language` unless you call this. Compare `$locale`, which is
     * the device language whichever language your app displays.
     *
     * ```kotlin
     * PostHog.setAppLanguage("de")
     * ```
     *
     * @param language a BCP 47 language tag, such as `de` or `pt-BR`. Pass `null` to go back to the
     *   detected language
     */
    public fun setAppLanguage(language: String?)

    /**
     * Returns the registered [distinctId] property
     * @return The current distinct ID.
     */
    public fun distinctId(): String

    /**
     * Returns the anonymous ID generated for this device before any [identify] call.
     *
     * Unlike [distinctId], this value does not change after [identify] — it always reflects
     * the pre-identification anonymous identifier. Useful for linking anonymous sessions to
     * identified users in downstream systems.
     *
     * @return The anonymous ID, or an empty string if the SDK is not enabled.
     */
    public fun getAnonymousId(): String

    /**
     * Returns the stable device identifier used for device-level feature flag bucketing.
     * This ID persists across [identify] and [reset] calls, only changing on a fresh
     * app install, manual cache clearing, or OS-initiated storage cleanup.
     *
     * @return The device ID, or an empty string if not yet initialized
     */
    public fun getDeviceId(): String

    /**
     * Starts a session
     * The SDK will automatically start a session when you call [setup]
     * On Android, the SDK will automatically start a session when the app is in the foreground
     */
    public fun startSession()

    /**
     * Ends a session
     * The SDK will automatically end a session when you call [close]
     * On Android, the SDK will automatically end a session when the app is in the background
     * for at least 30 minutes
     */
    public fun endSession()

    /**
     * Returns if a session is active
     * @return Whether a session is currently active.
     */
    public fun isSessionActive(): Boolean

    /**
     * Returns if Session Replay is Active
     * Android only.
     * @return Whether session replay is currently active.
     */
    public fun isSessionReplayActive(): Boolean

    /**
     * Starts session replay.
     * This method will be NoOp if session replay is disabled in your project settings.
     *
     * Note: This method respects ingestion controls configured in your project settings.
     * If sampling is configured and the session is not sampled, recording will not start.
     * If event triggers are configured, recording will not start until a matching event is captured.
     *
     * Android only.
     *
     * @param resumeCurrent Whether to resume session replay of current session (true) or start a new session (false).
     */
    public fun startSessionReplay(resumeCurrent: Boolean = true)

    /**
     * Stops the current session replay if one is in progress.
     *
     * Android only.
     */
    public fun stopSessionReplay()

    /**
     * Returns the session Id if a session is active
     * @return The current session ID, or null if no session is active.
     */
    public fun getSessionId(): UUID?

    /**
     * Identifies the user
     * Docs https://posthog.com/docs/product-analytics/identify
     * @param distinctId the distinctId
     * @param userProperties the user properties, set as a "$set" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param userPropertiesSetOnce the user properties to set only once, set as a "$set_once" property, Docs https://posthog.com/docs/product-analytics/user-properties
     * @param options settings that tell PostHog how to process the `$identify` or `$set` event
     *   this call sends, see `options` in [capture]
     */
    public fun identify(
        distinctId: String,
        userProperties: Map<String, Any>? = null,
        userPropertiesSetOnce: Map<String, Any>? = null,
        options: Map<String, Any?>? = null,
    )

    /**
     * Sets properties on the person profile associated with the current distinct_id.
     * Learn more about [identifying users](https://posthog.com/docs/product-analytics/identify)
     *
     * Updates user properties that are stored with the person profile in PostHog.
     * If `personProfiles` is set to `IDENTIFIED_ONLY` and no profile exists, this will create one.
     *
     * This method sends a `$set` event to PostHog.
     *
     * @param userPropertiesToSet Optional: Properties to store about the user. These will overwrite existing values.
     * @param userPropertiesToSetOnce Optional: Properties to store about the user only if not previously set.
     *   Note: For feature flag evaluations, if the same key is present in both parameters,
     *   the value from userPropertiesToSet will take precedence.
     * @param options settings that tell PostHog how to process the `$set` event, see `options`
     *   in [capture]
     */
    public fun setPersonProperties(
        userPropertiesToSet: Map<String, Any>? = null,
        userPropertiesToSetOnce: Map<String, Any>? = null,
        options: Map<String, Any?>? = null,
    )

    /**
     * Sets person properties that will be included in feature flag evaluation requests.
     *
     * @param userProperties Dictionary of person properties to include in flag evaluation
     * @param reloadFeatureFlags Whether to automatically reload feature flags after setting properties
     */
    public fun setPersonPropertiesForFlags(
        userProperties: Map<String, Any>,
        reloadFeatureFlags: Boolean = true,
    )

    /**
     * Resets all person properties that were set for feature flag evaluation.
     * @param reloadFeatureFlags Whether to automatically reload feature flags after resetting properties
     */
    public fun resetPersonPropertiesForFlags(reloadFeatureFlags: Boolean = true)

    /**
     * Sets properties for a specific group type to include when evaluating feature flags.
     *
     * @param type The group type identifier (e.g., "organization", "team")
     * @param groupProperties Dictionary of properties to set for this group type
     * @param reloadFeatureFlags Whether to automatically reload feature flags after setting properties
     */
    public fun setGroupPropertiesForFlags(
        type: String,
        groupProperties: Map<String, Any>,
        reloadFeatureFlags: Boolean = true,
    )

    /**
     * Clears group properties for feature flag evaluation.
     *
     * @param type Optional group type to clear. If null, clears all group properties.
     * @param reloadFeatureFlags Whether to automatically reload feature flags after resetting properties
     */
    public fun resetGroupPropertiesForFlags(
        type: String? = null,
        reloadFeatureFlags: Boolean = true,
    )

    /**
     * Captures a feature view event when a user sees a feature in the UI.
     *
     * @param flag The feature flag key.
     * @param flagVariant Optional variant key.
     */
    public fun captureFeatureView(
        flag: String,
        flagVariant: String? = null,
    )

    /**
     * Captures a feature interaction event when a user interacts with a feature.
     *
     * @param flag The feature flag key
     * @param flagVariant Optional variant key.
     */
    public fun captureFeatureInteraction(
        flag: String,
        flagVariant: String? = null,
    )

    /**
     * Registers a push notification device token with PostHog so the backend can deliver
     * push notifications sent from PostHog Workflows to this device.
     *
     * The token is persisted and (re)sent with the current [distinctId]; transient failures
     * are retried automatically. On Android, when Firebase Messaging is on the classpath and
     * `capturePushNotificationSubscriptions` is enabled, this is called for you at startup.
     * Call it manually to forward Firebase's `onNewToken` or `onRegistered` callback. An explicit
     * call refreshes a previously delivered subscription, even when the identifier is unchanged,
     * so a subscription removed after a delivery failure can be restored. Pending registrations
     * retain their retry backoff.
     *
     * @param deviceToken the device push token or Firebase Installation ID (FID)
     * @param appId the app identifier — the Firebase `project_id` on Android, the APNS `bundle_id` on iOS
     */
    public fun registerPushNotificationToken(
        deviceToken: String,
        appId: String,
    )

    /**
     * Unregisters this device's push token from PostHog so Workflows stop targeting it — for example
     * from your logout flow.
     *
     * Sends a `DELETE /api/push_subscriptions` for the current [distinctId] (the backend unsets the
     * subscription property) and forgets the locally stored token. The DELETE intent is durable: an
     * offline or transiently failed attempt is persisted and retried passively on the next flush or
     * app launch, the same way registration is. On [reset] the SDK already moves any registered token
     * to the new anonymous identity (unregister then re-register), independently of `capturePushNotificationSubscriptions` —
     * that flag only gates automatic token subscription at startup. Call it directly if you manage
     * push subscriptions yourself.
     */
    public fun unregisterPushNotificationToken()

    /**
     * Captures a `$push_notification_opened` event when the user opens a push notification.
     *
     * On Android, cold-start taps on a tray notification are captured automatically (from the
     * launch intent) when `capturePushNotificationOpened` is enabled. Call this manually for the
     * paths auto-detection can't observe — foreground data messages and warm-start `onNewIntent`.
     *
     * Each key of `payload["posthog"]` (accepted as a `Map` or a JSON string) is attached as a
     * `$notification_<key>` property.
     *
     * A notification sent by PostHog is captured once: when `payload["posthog"]` carries an
     * `invocation_id`, a repeat with the same `invocation_id` and `action_id` within 5 minutes of the
     * first capture is skipped, whether that first capture came from this method or from the SDK's
     * automatic capture. Payloads without a `posthog.invocation_id` are always captured. Only the 20
     * most recently captured notifications are remembered, so a host that reports more than that
     * inside the window can capture a repeat of the oldest.
     *
     * A rerun of that workflow, or a loop back to its push step, sends the pair again as a new
     * notification, and its open counts separately: a payload whose `google.message_id` differs from the
     * one captured first is captured. Forward the tapped intent's extras (which carry that id) to keep
     * those apart — a payload without one, such as an FCM foreground `message.data`, is treated as a
     * repeat report of the tap already captured.
     *
     * @param title the notification title, attached as `$notification_title` when non-empty
     * @param body the notification body, attached as `$notification_body` when non-empty
     * @param payload the notification data payload; its `posthog` entry is spread into `$notification_*` props
     * @param action the tapped notification action identifier, attached as `$notification_action`; leave
     *   `null` for a plain tap/open (the default action carries no identifier)
     */
    public fun capturePushNotificationOpened(
        title: String? = null,
        body: String? = null,
        payload: Map<String, Any?>? = null,
        action: String? = null,
    )

    @PostHogInternal
    public fun <T : PostHogConfig> getConfig(): T?

    /**
     * For wrapper SDKs only (Flutter, React Native); apps use [capture] and [captureAi].
     *
     * Builds the event that [capture] (or [captureAi] when [ai] is true) would send: the same
     * checks, SDK and registered properties, per-call values, session, screen and options, with a
     * new uuid and timestamp. It doesn't run `beforeSend` and doesn't queue the event, so a wrapper
     * can run its own hook on the full event, then pass the result to [sendBuiltEventForWrapper].
     * It changes no SDK state, so a wrapper can drop the event: the current screen, the person
     * properties used for flags, person processing turned on by [userProperties],
     * [userPropertiesSetOnce] or [groups], and the replay debug window are updated by
     * [sendBuiltEventForWrapper]. That send uses the event name passed here to decide whether the
     * replay debug bundle applies, even if the wrapper's hook renamed the event.
     *
     * Returns null when the SDK wouldn't capture the event: disabled, opted out, an ignored
     * exception type, or a `$screen` event (not on the AI lane) without a non-blank `$screen_name`. Defaults to null.
     *
     * ```kotlin
     * val event = PostHog.buildEventForWrapper("purchase", properties = mapOf("plan" to "pro"))
     *     ?: return
     * PostHog.sendBuiltEventForWrapper(wrapperBeforeSend(event) ?: return)
     * ```
     *
     * @suppress
     */
    @PostHogInternal
    public fun buildEventForWrapper(
        event: String,
        distinctId: String? = null,
        properties: Map<String, Any>? = null,
        userProperties: Map<String, Any>? = null,
        userPropertiesSetOnce: Map<String, Any>? = null,
        groups: Map<String, String>? = null,
        options: Map<String, Any?>? = null,
        ai: Boolean = false,
        timestamp: Date? = null,
    ): PostHogEvent? = null

    /**
     * For wrapper SDKs only (Flutter, React Native); apps use [capture] and [captureAi].
     *
     * Sends an event from [buildEventForWrapper] without adding properties again: runs the native
     * `beforeSend` chain, then queues it on the analytics lane, or the AI lane when [ai] is true.
     * The event keeps its uuid and timestamp. Legacy option properties are moved into options when
     * the event is sent, as for [capture].
     * Surveys and session replay event triggers see [event] as passed in, after the wrapper's hook.
     * Like [capture], it updates the person properties used for flags from `$set` and `$set_once`,
     * caches the `$screen_name` of an event built and sent as `$screen` as the current screen, turns person processing on
     * when the build had user properties or groups, and may add the replay debug values snapshotted
     * at build that the event lacks. Keys the wrapper's hook removed aren't added back.
     *
     * Person processing and the person properties for flags are skipped when `reset()` or
     * `identify()` changed the user since the build. The event is dropped when this instance didn't
     * build it, when `setup()` or `close()` ran since the build, or when it was already sent.
     *
     * Returns the event's uuid once it's queued, or null when it's dropped. Defaults to null.
     *
     * @suppress
     */
    @PostHogInternal
    public fun sendBuiltEventForWrapper(
        event: PostHogEvent,
        ai: Boolean = false,
    ): UUID? = null

    /**
     * For wrapper SDKs only (Flutter, React Native); not for app code.
     *
     * Registers capture options sent with every later event, under each event's own options. New
     * values overwrite existing ones for the same keys and persist across app restarts until removed
     * with [unregisterOptionsForWrapper] or cleared by `reset()`. A registered `process_person_profile`
     * isn't sent with identity events, as described on [register].
     *
     * @suppress
     */
    @PostHogInternal
    public fun registerOptionsForWrapper(options: Map<String, Any>) {}

    /**
     * For SDK integrations only; not for app code.
     *
     * Whether events of the current user are sent with person processing on. Defaults to true.
     *
     * @suppress
     */
    @PostHogInternal
    public fun hasPersonProcessingForInternalUse(): Boolean = true

    /**
     * For wrapper SDKs only (Flutter, React Native); not for app code.
     *
     * Removes an option registered with [registerOptionsForWrapper].
     *
     * @suppress
     */
    @PostHogInternal
    public fun unregisterOptionsForWrapper(key: String) {}

    /**
     * For the SDK's own integrations only; not for app code.
     *
     * Requests the remote config again if the last request failed and none has succeeded since
     * setup. Called when the network comes back and when the app comes to the foreground, so an app
     * whose first request failed (for example, started in the background without network) still
     * gets session replay and the rest of the remote config.
     *
     * @suppress
     */
    @PostHogInternal
    public fun reloadRemoteConfigIfNotLoaded() {}
}
