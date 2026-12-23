package com.posthog.internal.replay

import com.posthog.PostHogInternal

@PostHogInternal
public enum class PostHogWrapperNetworkStartState {
    UNKNOWN,
    KNOWN_INACTIVE,
    ACTIVE,
}

@PostHogInternal
public class PostHogReplayNetworkMirrorState(
    public val replayActive: Boolean,
    public val explicitlyStopped: Boolean,
    public val replayActivationGeneration: Long,
    public val stopGeneration: Long,
    public val networkLifecycleGeneration: Long,
    public val captureNetworkTimingRemotely: Boolean,
    public val captureNetworkHeadersRemotely: Boolean,
    public val captureNetworkBodyRemotely: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PostHogReplayNetworkMirrorState) return false
        return replayActive == other.replayActive &&
            explicitlyStopped == other.explicitlyStopped &&
            replayActivationGeneration == other.replayActivationGeneration &&
            stopGeneration == other.stopGeneration &&
            networkLifecycleGeneration == other.networkLifecycleGeneration &&
            captureNetworkTimingRemotely == other.captureNetworkTimingRemotely &&
            captureNetworkHeadersRemotely == other.captureNetworkHeadersRemotely &&
            captureNetworkBodyRemotely == other.captureNetworkBodyRemotely
    }

    override fun hashCode(): Int {
        var result = if (replayActive) 1 else 0
        result = 31 * result + (if (explicitlyStopped) 1 else 0)
        result = 31 * result + longHash(replayActivationGeneration)
        result = 31 * result + longHash(stopGeneration)
        result = 31 * result + longHash(networkLifecycleGeneration)
        result = 31 * result + (if (captureNetworkTimingRemotely) 1 else 0)
        result = 31 * result + (if (captureNetworkHeadersRemotely) 1 else 0)
        result = 31 * result + (if (captureNetworkBodyRemotely) 1 else 0)
        return result
    }

    override fun toString(): String =
        "PostHogReplayNetworkMirrorState(" +
            "replayActive=$replayActive, " +
            "explicitlyStopped=$explicitlyStopped, " +
            "replayActivationGeneration=$replayActivationGeneration, " +
            "stopGeneration=$stopGeneration, " +
            "networkLifecycleGeneration=$networkLifecycleGeneration, " +
            "captureNetworkTimingRemotely=$captureNetworkTimingRemotely, " +
            "captureNetworkHeadersRemotely=$captureNetworkHeadersRemotely, " +
            "captureNetworkBodyRemotely=$captureNetworkBodyRemotely)"
}

private fun longHash(value: Long): Int = (value xor (value ushr 32)).toInt()

internal class RequestReplayStartSnapshot(
    val explicitlyStoppedAtStart: Boolean,
    val replayActiveAtStart: Boolean,
    val activationGenerationAtStart: Long,
    val stopGenerationAtStart: Long,
)

@PostHogInternal
public class PostHogReplayNetworkState {
    private val lock = Any()
    private var active: Boolean = false
    private var explicitlyStopped: Boolean = false
    private var replayActivationGeneration: Long = 0L
    private var stopGeneration: Long = 0L
    private var sessionRotationInProgress: Boolean = false

    @Volatile
    private var stateSupplier: (() -> PostHogReplayNetworkMirrorState)? = null

    @Volatile
    private var mirrorListener: ((PostHogReplayNetworkMirrorState) -> Unit)? = null

    internal fun bindStateSupplier(supplier: (() -> PostHogReplayNetworkMirrorState)?) {
        stateSupplier = supplier
    }

    internal fun setMirrorListenerWithoutPush(listener: ((PostHogReplayNetworkMirrorState) -> Unit)?) {
        mirrorListener = listener
    }

    public fun setMirrorListener(listener: ((PostHogReplayNetworkMirrorState) -> Unit)?) {
        mirrorListener = listener
        if (listener != null) {
            stateSupplier?.invoke()?.let { state ->
                runCatching { listener(state) }
            }
        }
    }

    public fun notifyMirrorListener() {
        val listener = mirrorListener ?: return
        val state = stateSupplier?.invoke() ?: return
        runCatching { listener(state) }
    }

    public fun isExplicitlyStopped(): Boolean = synchronized(lock) { explicitlyStopped }

    public fun getReplayActivationGeneration(): Long = synchronized(lock) { replayActivationGeneration }

    public fun getStopGeneration(): Long = synchronized(lock) { stopGeneration }

    public fun isSessionRotationInProgress(): Boolean = synchronized(lock) { sessionRotationInProgress }

    internal fun resetForSetup() {
        synchronized(lock) {
            active = false
            explicitlyStopped = false
            replayActivationGeneration = 0L
            stopGeneration = 0L
            sessionRotationInProgress = false
        }
        notifyMirrorListener()
    }

    internal fun onStartRequested() {
        val changed =
            synchronized(lock) {
                if (explicitlyStopped) {
                    explicitlyStopped = false
                    true
                } else {
                    false
                }
            }
        if (changed) {
            notifyMirrorListener()
        }
    }

    internal fun onExplicitStop() {
        synchronized(lock) {
            explicitlyStopped = true
            active = false
            sessionRotationInProgress = false
            stopGeneration++
        }
        notifyMirrorListener()
    }

    public fun onReplayActivated() {
        val activated =
            synchronized(lock) {
                if (sessionRotationInProgress) {
                    sessionRotationInProgress = false
                    active = true
                    false
                } else if (!active) {
                    active = true
                    replayActivationGeneration++
                    true
                } else {
                    false
                }
            }
        if (activated) {
            notifyMirrorListener()
        }
    }

    public fun onReplayDeactivated() {
        val deactivated =
            synchronized(lock) {
                if (active || sessionRotationInProgress) {
                    active = false
                    sessionRotationInProgress = false
                    stopGeneration++
                    true
                } else {
                    false
                }
            }
        if (deactivated) {
            notifyMirrorListener()
        }
    }

    public fun beginSessionRotation() {
        synchronized(lock) {
            if (active) {
                sessionRotationInProgress = true
            }
        }
    }

    public fun completeSessionRotation(resumed: Boolean) {
        val stopped =
            synchronized(lock) {
                if (!sessionRotationInProgress) {
                    return
                }
                sessionRotationInProgress = false
                if (resumed) {
                    active = true
                    false
                } else {
                    active = false
                    stopGeneration++
                    true
                }
            }
        if (stopped) {
            notifyMirrorListener()
        }
    }

    internal fun buildMirrorState(
        currentlyActiveFromInstance: Boolean,
        enabledAndOptedIn: Boolean,
        networkLifecycleGeneration: Long,
        captureNetworkTimingRemotely: Boolean,
        captureNetworkHeadersRemotely: Boolean,
        captureNetworkBodyRemotely: Boolean,
        reconcile: Boolean = true,
    ): PostHogReplayNetworkMirrorState {
        var reconciled = false
        val state =
            synchronized(lock) {
                if (enabledAndOptedIn && reconcile) {
                    if (!currentlyActiveFromInstance && !sessionRotationInProgress && active) {
                        active = false
                        stopGeneration++
                        reconciled = true
                    } else if (currentlyActiveFromInstance && !active && !explicitlyStopped) {
                        active = true
                        replayActivationGeneration++
                        reconciled = true
                    }
                }
                val effectiveActive =
                    enabledAndOptedIn &&
                        (currentlyActiveFromInstance || sessionRotationInProgress) &&
                        !explicitlyStopped
                PostHogReplayNetworkMirrorState(
                    replayActive = effectiveActive,
                    explicitlyStopped = explicitlyStopped,
                    replayActivationGeneration = replayActivationGeneration,
                    stopGeneration = stopGeneration,
                    networkLifecycleGeneration = networkLifecycleGeneration,
                    captureNetworkTimingRemotely = captureNetworkTimingRemotely,
                    captureNetworkHeadersRemotely = captureNetworkHeadersRemotely,
                    captureNetworkBodyRemotely = captureNetworkBodyRemotely,
                )
            }
        if (reconciled) {
            notifyMirrorListener()
        }
        return state
    }

    internal fun captureStartSnapshot(currentlyActiveFromInstance: Boolean): RequestReplayStartSnapshot {
        var reconciled = false
        val snapshot =
            synchronized(lock) {
                if (!currentlyActiveFromInstance && !sessionRotationInProgress && active) {
                    active = false
                    stopGeneration++
                    reconciled = true
                } else if (currentlyActiveFromInstance && !active && !explicitlyStopped) {
                    active = true
                    replayActivationGeneration++
                    reconciled = true
                }
                val effectiveActive = (currentlyActiveFromInstance || sessionRotationInProgress) && !explicitlyStopped
                RequestReplayStartSnapshot(
                    explicitlyStoppedAtStart = explicitlyStopped,
                    replayActiveAtStart = effectiveActive,
                    activationGenerationAtStart = replayActivationGeneration,
                    stopGenerationAtStart = stopGeneration,
                )
            }
        if (reconciled) {
            notifyMirrorListener()
        }
        return snapshot
    }

    internal fun captureTimingOnlyStartSnapshot(): RequestReplayStartSnapshot =
        synchronized(lock) {
            RequestReplayStartSnapshot(
                explicitlyStoppedAtStart = explicitlyStopped,
                replayActiveAtStart = false,
                activationGenerationAtStart = replayActivationGeneration,
                stopGenerationAtStart = stopGeneration,
            )
        }

    internal fun isContinuousReplayActiveNow(currentlyActiveFromInstance: Boolean): Boolean =
        synchronized(lock) {
            (currentlyActiveFromInstance || sessionRotationInProgress) && !explicitlyStopped
        }

    internal fun hasReplayStoppedSince(
        snapshot: RequestReplayStartSnapshot,
        currentlyActiveFromInstance: Boolean,
    ): Boolean {
        var reconciled = false
        val stopped =
            synchronized(lock) {
                if (!currentlyActiveFromInstance && !sessionRotationInProgress && active) {
                    active = false
                    stopGeneration++
                    reconciled = true
                }
                when {
                    snapshot.explicitlyStoppedAtStart || explicitlyStopped -> true
                    stopGeneration != snapshot.stopGenerationAtStart -> true
                    snapshot.replayActiveAtStart ->
                        replayActivationGeneration != snapshot.activationGenerationAtStart ||
                            !(currentlyActiveFromInstance || sessionRotationInProgress)
                    else -> false
                }
            }
        if (reconciled) {
            notifyMirrorListener()
        }
        return stopped
    }
}
