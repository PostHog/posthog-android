package com.posthog

import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.replay.PostHogSessionReplayHandler
import com.posthog.internal.replay.RREvent

public class PostHogSessionReplayHandlerFake(private var isActive: Boolean) : PostHogIntegration, PostHogSessionReplayHandler {
    public var stopCalled: Boolean = false
    public var startCalled: Boolean = false
    public var resumeCurrent: Boolean? = null
    public var onEventCalled: Boolean = false
    public var lastEventName: String? = null
    public var lastEventProperties: Map<String, Any>? = null
    public var onSessionIdChangedCalled: Boolean = false
    public var screenCaptureInFlightOnSessionIdChanged: Boolean? = null
    public var onStartRequestedCalled: Boolean = false
    public var onStopRequestedCalled: Boolean = false
    public var onFeatureFlagsLoadedCalled: Boolean = false
    public var debugProperties: Map<String, Any> = mapOf("\$recording_status" to "disabled")
    public var throwOnDebugProperties: Boolean = false

    // false models a start held back, e.g. waiting for an event trigger
    public var activateOnStart: Boolean = true

    public fun reset() {
        stopCalled = false
        startCalled = false
        resumeCurrent = null
        onEventCalled = false
        lastEventName = null
        lastEventProperties = null
        onSessionIdChangedCalled = false
        screenCaptureInFlightOnSessionIdChanged = null
        onStartRequestedCalled = false
        onStopRequestedCalled = false
        onFeatureFlagsLoadedCalled = false
    }

    override fun start(resumeCurrent: Boolean) {
        startCalled = true
        this.resumeCurrent = resumeCurrent
        isActive = activateOnStart
    }

    override fun onStartRequested() {
        onStartRequestedCalled = true
    }

    override fun onStopRequested() {
        onStopRequestedCalled = true
    }

    // runs at the start of each stop() call, before the handler goes inactive
    public var onStop: (() -> Unit)? = null

    override fun stop() {
        onStop?.invoke()
        stopCalled = true
        isActive = false
    }

    // runs on each isActive() call, so a test can interleave work at that point
    public var onIsActive: (() -> Unit)? = null

    override fun isActive(): Boolean {
        onIsActive?.invoke()
        return isActive
    }

    // runs after each debugProperties() read, so a test can change the state between reads
    public var onDebugProperties: (() -> Unit)? = null

    override fun debugProperties(): Map<String, Any> {
        if (throwOnDebugProperties) {
            throw RuntimeException("debugProperties failed")
        }
        return debugProperties.also { onDebugProperties?.invoke() }
    }

    override fun onEvent(
        event: String,
        properties: Map<String, Any>?,
    ) {
        onEventCalled = true
        lastEventName = event
        lastEventProperties = properties
    }

    override fun onSessionIdChanged() {
        onSessionIdChangedCalled = true
        screenCaptureInFlightOnSessionIdChanged = PostHogSessionManager.isScreenCaptureInFlight()
    }

    // runs on each remote config delivery, so a test can check what reached the handler before it
    public var onRemoteConfigDelivered: (() -> Unit)? = null

    override fun onRemoteConfig(loaded: Boolean) {
        onRemoteConfigDelivered?.invoke()
    }

    override fun onFeatureFlagsLoaded() {
        onFeatureFlagsLoadedCalled = true
    }

    // true models the Android replay integration, which batches plugin records itself
    public var batchesReplayEvents: Boolean = false
    public val replayEvents: MutableList<RREvent> = java.util.Collections.synchronizedList(mutableListOf())

    override fun captureReplayEvents(events: List<RREvent>): Boolean {
        if (!batchesReplayEvents) return false
        replayEvents.addAll(events)
        return true
    }

    // runs on each sendPendingReplayEvents() call, with its timeout
    public var onSendPendingReplayEvents: ((Long) -> Unit)? = null

    override fun sendPendingReplayEvents(timeoutMs: Long) {
        onSendPendingReplayEvents?.invoke(timeoutMs)
    }
}
