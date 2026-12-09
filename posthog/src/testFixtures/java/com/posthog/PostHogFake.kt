package com.posthog

import com.posthog.internal.PostHogPushSubscriptionReceiver
import com.posthog.internal.PostHogSessionManager
import com.posthog.logs.PostHogLogSeverity
import com.posthog.logs.PostHogLogger
import java.util.Date
import java.util.UUID

public class PostHogFake : PostHogInterface, PostHogPushSubscriptionReceiver {
    public var event: String? = null
    public var screenTitle: String? = null
    public var properties: Map<String, Any>? = null
    public var timestamp: Date? = null
    public var captures: Int = 0
    public var flushes: Int = 0
    public var remoteConfigReloads: Int = 0
    public var sessionReplayActive: Boolean = false
    public var startSessionReplayCalls: Int = 0
    public var stopSessionReplayCalls: Int = 0
    public var pushDeviceToken: String? = null
    public var pushAppId: String? = null
    public var pushRegistrations: Int = 0
    public var automaticPushRegistrations: Int = 0
    public var pushUnregistrations: Int = 0
    public var pushOpenedTitle: String? = null
    public var pushOpenedBody: String? = null
    public var pushOpenedPayload: Map<String, Any?>? = null
    public var pushOpenedAction: String? = null
    public var pushOpenedCaptures: Int = 0

    // `PostHogLogger`'s constructor is `internal`. Test fixtures live in the
    // same module, so we can construct a silent no-op here without exposing
    // anything on the public API.
    override val logger: PostHogLogger = PostHogLogger { _, _, _ -> }

    override fun <T : PostHogConfig> setup(config: T) {
    }

    override fun close() {
    }

    override fun capture(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        options: Map<String, Any?>?,
    ) {
        this.event = event
        this.properties = properties
        this.timestamp = timestamp
        captures++
    }

    override fun captureAi(
        event: String,
        distinctId: String?,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        options: Map<String, Any?>?,
    ): UUID? {
        this.event = event
        this.properties = properties
        captures++
        return UUID.randomUUID()
    }

    override fun captureLog(
        message: String,
        severity: PostHogLogSeverity,
        attributes: Map<String, Any>?,
        traceId: String?,
        spanId: String?,
        traceFlags: Int?,
    ) {
    }

    override fun captureException(
        throwable: Throwable,
        properties: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
    }

    override fun addExceptionStep(
        message: String,
        properties: Map<String, Any>?,
    ) {
    }

    override fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
    }

    override fun reloadFeatureFlags(onFeatureFlags: PostHogFeatureFlagsCallback?) {
    }

    override fun onFeatureFlags(callback: PostHogFeatureFlagsCallback): PostHogFeatureFlagsSubscription = PostHogFeatureFlagsSubscription {}

    override fun isFeatureEnabled(
        key: String,
        defaultValue: Boolean,
        sendFeatureFlagEvent: Boolean?,
    ): Boolean {
        return false
    }

    override fun getFeatureFlag(
        key: String,
        sendFeatureFlagEvent: Boolean?,
    ): Any? {
        return null
    }

    override fun getFeatureFlagResult(
        key: String,
        sendFeatureFlagEvent: Boolean?,
    ): FeatureFlagResult? {
        return null
    }

    override fun getAllFeatureFlags(): List<FeatureFlagResult>? {
        return null
    }

    override fun flush() {
        flushes++
    }

    @PostHogInternal
    override fun reloadRemoteConfigIfNotLoaded() {
        remoteConfigReloads++
    }

    override fun setPersonProperties(
        userPropertiesToSet: Map<String, Any>?,
        userPropertiesToSetOnce: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
    }

    override fun setPersonPropertiesForFlags(
        userProperties: Map<String, Any>,
        reloadFeatureFlags: Boolean,
    ) {
    }

    override fun resetPersonPropertiesForFlags(reloadFeatureFlags: Boolean) {
    }

    override fun setGroupPropertiesForFlags(
        type: String,
        groupProperties: Map<String, Any>,
        reloadFeatureFlags: Boolean,
    ) {
    }

    override fun resetGroupPropertiesForFlags(
        type: String?,
        reloadFeatureFlags: Boolean,
    ) {
    }

    override fun captureFeatureView(
        flag: String,
        flagVariant: String?,
    ) {
    }

    override fun captureFeatureInteraction(
        flag: String,
        flagVariant: String?,
    ) {
    }

    override fun reset() {
    }

    override fun optIn() {
        optedOut = false
    }

    public var optedOut: Boolean = false

    override fun optOut() {
        optedOut = true
    }

    override fun group(
        type: String,
        key: String,
        groupProperties: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
    }

    override fun screen(
        screenTitle: String,
        properties: Map<String, Any>?,
        options: Map<String, Any?>?,
    ) {
        this.screenTitle = screenTitle
    }

    override fun alias(
        alias: String,
        options: Map<String, Any?>?,
    ) {
    }

    override fun isOptOut(): Boolean {
        return optedOut
    }

    override fun register(
        key: String,
        value: Any,
    ) {
    }

    override fun unregister(key: String) {
    }

    override fun setAppLanguage(language: String?) {
    }

    override fun distinctId(): String {
        return ""
    }

    override fun getAnonymousId(): String {
        return ""
    }

    override fun getDeviceId(): String {
        return ""
    }

    override fun debug(enable: Boolean) {
    }

    override fun startSession() {
        PostHogSessionManager.startSession()
    }

    override fun endSession() {
        PostHogSessionManager.endSession()
    }

    override fun isSessionActive(): Boolean {
        return PostHogSessionManager.isSessionActive()
    }

    override fun isSessionReplayActive(): Boolean {
        return sessionReplayActive
    }

    override fun startSessionReplay(resumeCurrent: Boolean) {
        startSessionReplayCalls++
        sessionReplayActive = true
    }

    override fun stopSessionReplay() {
        stopSessionReplayCalls++
        sessionReplayActive = false
    }

    override fun getSessionId(): UUID? {
        return null
    }

    override fun registerPushNotificationToken(
        deviceToken: String,
        appId: String,
    ) {
        pushDeviceToken = deviceToken
        pushAppId = appId
        pushRegistrations++
    }

    override fun registerPushNotificationTokenIfNeeded(
        deviceToken: String,
        appId: String,
    ) {
        automaticPushRegistrations++
        registerPushNotificationToken(deviceToken, appId)
    }

    override fun unregisterPushNotificationToken() {
        pushUnregistrations++
    }

    override fun capturePushNotificationOpened(
        title: String?,
        body: String?,
        payload: Map<String, Any?>?,
        action: String?,
    ) {
        pushOpenedTitle = title
        pushOpenedBody = body
        pushOpenedPayload = payload
        pushOpenedAction = action
        pushOpenedCaptures++
    }

    override fun <T : PostHogConfig> getConfig(): T? {
        return null
    }
}
