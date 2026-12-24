package com.posthog.internal.replay

import com.posthog.PostHogInternal

@PostHogInternal
public interface PostHogSessionReplayHandler {
    public fun start(resumeCurrent: Boolean)

    /**
     * Called when the app explicitly asks to start recording, before any gate can refuse it.
     */
    public fun onStartRequested() {}

    /**
     * Called when the app explicitly asks to stop recording.
     */
    public fun onStopRequested() {}

    public fun stop()

    public fun isActive(): Boolean

    /**
     * Snapshot of `$recording_status` and `$sdk_debug_replay_*` properties. PostHog attaches only the
     * required subset to every event and the full map to at most one SDK event per 30s. Must always
     * include `$recording_status`; the rest are omitted when not applicable.
     */
    public fun debugProperties(): Map<String, Any>

    /**
     * Called when an event is captured.
     * Used for event trigger matching to start session recording.
     */
    public fun onEvent(
        event: String,
        properties: Map<String, Any>? = null,
    )

    /**
     * Called when the session ID changes.
     * Used to stop recording if event triggers are configured and the new session hasn't been activated.
     */
    public fun onSessionIdChanged()

    /**
     * Called when feature flags are loaded, before any automatic start.
     * Flags can activate or deactivate session recording trigger groups.
     */
    public fun onFeatureFlagsLoaded() {}

    /**
     * Takes replay plugin records (network requests, console logs) to send right away, with the
     * recording's records still waiting in a batch. Returns false when the handler doesn't take them,
     * so the caller captures them itself.
     */
    public fun captureReplayEvents(events: List<RREvent>): Boolean = false

    /**
     * Variant of [captureReplayEvents] that preserves the session ID captured when the event
     * occurred so records queued across an automatic session rotation stay attributed to that
     * session. Handlers that do not override this fall back to [captureReplayEvents].
     */
    public fun captureReplayEvents(
        events: List<RREvent>,
        sessionId: String?,
    ): Boolean = captureReplayEvents(events)

    /**
     * Variant of [captureReplayEvents] that also scopes non-explicit stop invalidation, validates
     * an optional [expectedStopGeneration] against the current stop generation, accepts an
     * [onConsumed] callback invoked once the handler consumes or drops the batch, and indicates
     * whether the batch [countsTowardRecordCap] (payload/wrapper records vs timing-only records).
     */
    public fun captureReplayEvents(
        events: List<RREvent>,
        sessionId: String?,
        dropOnNonExplicitStop: Boolean,
        onConsumed: (() -> Unit)? = null,
        expectedStopGeneration: Long? = null,
        countsTowardRecordCap: Boolean = true,
    ): Boolean {
        val taken = captureReplayEvents(events, sessionId)
        if (taken) {
            onConsumed?.invoke()
        }
        return taken
    }

    /**
     * Called on the crashing thread when an uncaught exception is captured, before the flush: sends
     * the records still waiting in a batch to the replay queue. Waits at most [timeoutMs] and never
     * throws.
     */
    public fun sendPendingReplayEvents(timeoutMs: Long) {}
}
