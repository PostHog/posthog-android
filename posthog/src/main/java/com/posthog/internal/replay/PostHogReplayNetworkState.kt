package com.posthog.internal.replay

import com.posthog.PostHogInternal

@PostHogInternal
public enum class PostHogWrapperNetworkStartState {
    UNKNOWN,
    KNOWN_INACTIVE,
    ACTIVE,
}

@PostHogInternal
public class PostHogReplayNetworkMirrorState
    @JvmOverloads
    public constructor(
        public val replayActive: Boolean,
        public val explicitlyStopped: Boolean,
        public val replayActivationGeneration: Long,
        public val stopGeneration: Long,
        public val networkLifecycleGeneration: Long,
        public val captureNetworkTimingRemotely: Boolean,
        public val captureNetworkHeadersRemotely: Boolean,
        public val captureNetworkBodyRemotely: Boolean,
        public val optedOut: Boolean = false,
        public val headersDisableGeneration: Long = 0L,
        public val bodyDisableGeneration: Long = 0L,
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
                captureNetworkBodyRemotely == other.captureNetworkBodyRemotely &&
                optedOut == other.optedOut &&
                headersDisableGeneration == other.headersDisableGeneration &&
                bodyDisableGeneration == other.bodyDisableGeneration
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
            result = 31 * result + (if (optedOut) 1 else 0)
            result = 31 * result + longHash(headersDisableGeneration)
            result = 31 * result + longHash(bodyDisableGeneration)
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
                "captureNetworkBodyRemotely=$captureNetworkBodyRemotely, " +
                "optedOut=$optedOut, " +
                "headersDisableGeneration=$headersDisableGeneration, " +
                "bodyDisableGeneration=$bodyDisableGeneration)"
    }

private fun longHash(value: Long): Int = (value xor (value ushr 32)).toInt()

internal val INACTIVE_REPLAY_NETWORK_MIRROR_STATE: PostHogReplayNetworkMirrorState =
    PostHogReplayNetworkMirrorState(
        replayActive = false,
        explicitlyStopped = false,
        replayActivationGeneration = 0L,
        stopGeneration = 0L,
        networkLifecycleGeneration = 0L,
        captureNetworkTimingRemotely = false,
        captureNetworkHeadersRemotely = false,
        captureNetworkBodyRemotely = false,
        optedOut = true,
    )

internal class RequestReplayStartSnapshot(
    val explicitlyStoppedAtStart: Boolean,
    val replayActiveAtStart: Boolean,
    val activationGenerationAtStart: Long,
    val stopGenerationAtStart: Long,
    val explicitStopGenerationAtStart: Long = 0L,
    val dropOnNonExplicitStop: Boolean = true,
)

@PostHogInternal
public class PostHogReplayNetworkState {
    private val lock = Any()
    private val notifyLock = Any()
    private var active: Boolean = false
    private var explicitlyStopped: Boolean = false
    private var replayActivationGeneration: Long = 0L
    private var stopGeneration: Long = 0L
    private var explicitStopGeneration: Long = 0L
    private var transitionEpoch: Long = 0L
    private var sessionRotationInProgress: Boolean = false
    private var mirrorNotifyInProgress: Boolean = false
    private var mirrorNotifyPending: Boolean = false

    @Volatile
    private var mirrorChangeHook: (() -> Unit)? = null

    @Volatile
    private var stateSupplier: (() -> PostHogReplayNetworkMirrorState)? = null

    @Volatile
    private var mirrorListener: ((PostHogReplayNetworkMirrorState) -> Unit)? = null

    private var lastDeliveredMirrorState: PostHogReplayNetworkMirrorState? = null

    @Volatile
    private var stopCleanupHook: ((Boolean) -> Unit)? = null

    internal fun bindMirrorChangeHook(hook: (() -> Unit)?) {
        mirrorChangeHook = hook
    }

    internal fun bindStateSupplier(supplier: (() -> PostHogReplayNetworkMirrorState)?) {
        stateSupplier = supplier
    }

    internal fun bindStopCleanup(hook: ((Boolean) -> Unit)?) {
        stopCleanupHook = hook
    }

    public fun setMirrorListener(listener: ((PostHogReplayNetworkMirrorState) -> Unit)?) {
        synchronized(notifyLock) {
            lastDeliveredMirrorState = null
            mirrorListener = listener
        }
        if (listener != null) {
            notifyMirrorListener()
        }
    }

    public fun notifyMirrorListener() {
        mirrorChangeHook?.let { hook ->
            hook()
            return
        }
        val runNow =
            synchronized(notifyLock) {
                mirrorNotifyPending = true
                if (mirrorNotifyInProgress) {
                    false
                } else {
                    mirrorNotifyInProgress = true
                    true
                }
            }
        if (runNow) {
            drainMirrorNotifications()
        }
    }

    private fun drainMirrorNotifications() {
        var ownsNotify = true
        try {
            while (true) {
                val listener: ((PostHogReplayNetworkMirrorState) -> Unit)? =
                    synchronized(notifyLock) {
                        if (!mirrorNotifyPending) {
                            mirrorNotifyInProgress = false
                            ownsNotify = false
                            return
                        }
                        mirrorNotifyPending = false
                        mirrorListener
                    }
                if (listener == null) {
                    continue
                }
                val state = stateSupplier?.invoke() ?: continue
                val shouldDeliver =
                    synchronized(notifyLock) {
                        if (mirrorListener !== listener) {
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
                synchronized(notifyLock) {
                    mirrorNotifyInProgress = false
                }
            }
        }
    }

    private fun invokeStopCleanup(explicit: Boolean) {
        runCatching { stopCleanupHook?.invoke(explicit) }
    }

    private fun isEffectiveActiveLocked(currentlyActiveFromInstance: Boolean): Boolean =
        (currentlyActiveFromInstance || sessionRotationInProgress) && !explicitlyStopped

    private fun reconcileActiveLocked(
        currentlyActiveFromInstance: Boolean,
        allowActivation: Boolean = true,
        observedTransitionEpoch: Long? = null,
    ): Boolean {
        val epochCurrent = observedTransitionEpoch == null || observedTransitionEpoch == transitionEpoch
        if (!epochCurrent) {
            return false
        }
        if (!currentlyActiveFromInstance && !sessionRotationInProgress && active) {
            active = false
            stopGeneration++
            transitionEpoch++
            return true
        }
        if (allowActivation && currentlyActiveFromInstance && !active && !explicitlyStopped) {
            active = true
            replayActivationGeneration++
            transitionEpoch++
            return true
        }
        return false
    }

    private fun hasStoppedSinceLocked(
        snapshot: RequestReplayStartSnapshot,
        currentlyActiveFromInstance: Boolean,
    ): Boolean =
        when {
            snapshot.explicitlyStoppedAtStart || explicitlyStopped -> true
            !snapshot.dropOnNonExplicitStop ->
                explicitStopGeneration != snapshot.explicitStopGenerationAtStart
            stopGeneration != snapshot.stopGenerationAtStart -> true
            snapshot.replayActiveAtStart ->
                replayActivationGeneration != snapshot.activationGenerationAtStart ||
                    !isEffectiveActiveLocked(currentlyActiveFromInstance)
            else -> false
        }

    private fun postReconcile(
        reconciled: Boolean,
        stopped: Boolean,
    ) {
        if (stopped) {
            invokeStopCleanup(explicit = false)
        }
        if (reconciled) {
            notifyMirrorListener()
        }
    }

    internal fun reconcileActiveState(
        currentlyActiveFromInstance: Boolean,
        allowActivation: Boolean = true,
        observedTransitionEpoch: Long? = null,
    ): Boolean {
        var reconciled = false
        var stopped = false
        synchronized(lock) {
            val previousStopGeneration = stopGeneration
            reconciled =
                reconcileActiveLocked(
                    currentlyActiveFromInstance = currentlyActiveFromInstance,
                    allowActivation = allowActivation,
                    observedTransitionEpoch = observedTransitionEpoch,
                )
            stopped = stopGeneration != previousStopGeneration
        }
        postReconcile(reconciled, stopped)
        return reconciled
    }

    public fun isExplicitlyStopped(): Boolean = synchronized(lock) { explicitlyStopped }

    public fun getReplayActivationGeneration(): Long = synchronized(lock) { replayActivationGeneration }

    public fun getStopGeneration(): Long = synchronized(lock) { stopGeneration }

    public fun getExplicitStopGeneration(): Long = synchronized(lock) { explicitStopGeneration }

    internal fun currentTransitionEpoch(): Long = synchronized(lock) { transitionEpoch }

    public fun isSessionRotationInProgress(): Boolean = synchronized(lock) { sessionRotationInProgress }

    internal fun resetForSetup(
        minReplayActivationGeneration: Long = 0L,
        minStopGeneration: Long = 0L,
        minExplicitStopGeneration: Long = 0L,
    ) {
        synchronized(lock) {
            active = false
            explicitlyStopped = false
            replayActivationGeneration = maxOf(replayActivationGeneration, minReplayActivationGeneration)
            stopGeneration = maxOf(stopGeneration, minStopGeneration)
            explicitStopGeneration = maxOf(explicitStopGeneration, minExplicitStopGeneration)
            transitionEpoch++
            sessionRotationInProgress = false
        }
        synchronized(notifyLock) {
            lastDeliveredMirrorState = null
        }
        notifyMirrorListener()
    }

    internal fun onStartRequested() {
        val changed =
            synchronized(lock) {
                if (explicitlyStopped) {
                    explicitlyStopped = false
                    transitionEpoch++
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
            explicitStopGeneration++
            transitionEpoch++
        }
        invokeStopCleanup(explicit = true)
        notifyMirrorListener()
    }

    public fun onReplayActivated() {
        val activated =
            synchronized(lock) {
                if (sessionRotationInProgress) {
                    sessionRotationInProgress = false
                    active = true
                    transitionEpoch++
                    false
                } else if (!active) {
                    active = true
                    replayActivationGeneration++
                    transitionEpoch++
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
                    transitionEpoch++
                    true
                } else {
                    false
                }
            }
        if (deactivated) {
            invokeStopCleanup(explicit = false)
            notifyMirrorListener()
        }
    }

    public fun beginSessionRotation() {
        synchronized(lock) {
            if (active) {
                sessionRotationInProgress = true
                transitionEpoch++
            }
        }
    }

    public fun completeSessionRotation(resumed: Boolean) {
        var shouldNotify = false
        var stopped = false
        synchronized(lock) {
            if (!sessionRotationInProgress) {
                if (!resumed) {
                    return
                }
                if (!active) {
                    active = true
                    replayActivationGeneration++
                    transitionEpoch++
                    shouldNotify = true
                }
            } else {
                sessionRotationInProgress = false
                transitionEpoch++
                if (resumed) {
                    active = true
                } else {
                    active = false
                    stopGeneration++
                    stopped = true
                    shouldNotify = true
                }
            }
        }
        if (stopped) {
            invokeStopCleanup(explicit = false)
        }
        if (shouldNotify) {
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
        optedOut: Boolean = !enabledAndOptedIn,
        observedTransitionEpoch: Long? = null,
        headersDisableGeneration: Long = 0L,
        bodyDisableGeneration: Long = 0L,
    ): PostHogReplayNetworkMirrorState {
        var reconciled = false
        var stopped = false
        val state =
            synchronized(lock) {
                val epochCurrent = observedTransitionEpoch == null || observedTransitionEpoch == transitionEpoch
                if (enabledAndOptedIn && reconcile) {
                    val previousStopGeneration = stopGeneration
                    reconciled = reconcileActiveLocked(currentlyActiveFromInstance, observedTransitionEpoch = observedTransitionEpoch)
                    stopped = stopGeneration != previousStopGeneration
                }
                val effectiveActiveInput = if (epochCurrent) currentlyActiveFromInstance else active
                PostHogReplayNetworkMirrorState(
                    replayActive = enabledAndOptedIn && isEffectiveActiveLocked(effectiveActiveInput),
                    explicitlyStopped = explicitlyStopped,
                    replayActivationGeneration = replayActivationGeneration,
                    stopGeneration = stopGeneration,
                    networkLifecycleGeneration = networkLifecycleGeneration,
                    captureNetworkTimingRemotely = captureNetworkTimingRemotely,
                    captureNetworkHeadersRemotely = captureNetworkHeadersRemotely,
                    captureNetworkBodyRemotely = captureNetworkBodyRemotely,
                    optedOut = optedOut,
                    headersDisableGeneration = headersDisableGeneration,
                    bodyDisableGeneration = bodyDisableGeneration,
                )
            }
        postReconcile(reconciled, stopped)
        return state
    }

    internal fun captureStartSnapshot(
        currentlyActiveFromInstance: Boolean,
        observedTransitionEpoch: Long? = null,
    ): RequestReplayStartSnapshot {
        var reconciled = false
        var stopped = false
        val snapshot =
            synchronized(lock) {
                val epochCurrent = observedTransitionEpoch == null || observedTransitionEpoch == transitionEpoch
                val previousStopGeneration = stopGeneration
                reconciled = reconcileActiveLocked(currentlyActiveFromInstance, observedTransitionEpoch = observedTransitionEpoch)
                stopped = stopGeneration != previousStopGeneration
                val effectiveActiveInput = if (epochCurrent) currentlyActiveFromInstance else (currentlyActiveFromInstance && active)
                RequestReplayStartSnapshot(
                    explicitlyStoppedAtStart = explicitlyStopped,
                    replayActiveAtStart = isEffectiveActiveLocked(effectiveActiveInput),
                    activationGenerationAtStart = replayActivationGeneration,
                    stopGenerationAtStart = stopGeneration,
                    explicitStopGenerationAtStart = explicitStopGeneration,
                    dropOnNonExplicitStop = true,
                )
            }
        postReconcile(reconciled, stopped)
        return snapshot
    }

    internal fun captureTimingOnlyStartSnapshot(): RequestReplayStartSnapshot =
        synchronized(lock) {
            RequestReplayStartSnapshot(
                explicitlyStoppedAtStart = explicitlyStopped,
                replayActiveAtStart = false,
                activationGenerationAtStart = replayActivationGeneration,
                stopGenerationAtStart = stopGeneration,
                explicitStopGenerationAtStart = explicitStopGeneration,
                dropOnNonExplicitStop = false,
            )
        }

    internal fun isContinuousReplayActiveNow(currentlyActiveFromInstance: Boolean): Boolean =
        synchronized(lock) {
            isEffectiveActiveLocked(currentlyActiveFromInstance)
        }

    internal fun hasReplayStoppedSince(
        snapshot: RequestReplayStartSnapshot,
        currentlyActiveFromInstance: Boolean,
        observedTransitionEpoch: Long? = null,
    ): Boolean {
        var stopped = false
        val hasStopped =
            synchronized(lock) {
                val epochCurrent = observedTransitionEpoch == null || observedTransitionEpoch == transitionEpoch
                stopped =
                    reconcileActiveLocked(
                        currentlyActiveFromInstance,
                        allowActivation = false,
                        observedTransitionEpoch = observedTransitionEpoch,
                    )
                val effectiveActiveInput = if (epochCurrent) currentlyActiveFromInstance else active
                hasStoppedSinceLocked(snapshot, effectiveActiveInput)
            }
        postReconcile(reconciled = stopped, stopped = stopped)
        return hasStopped
    }

    internal fun canRecordContinuous(
        snapshot: RequestReplayStartSnapshot?,
        currentlyActiveFromInstance: Boolean,
        observedTransitionEpoch: Long? = null,
    ): Boolean {
        var stopped = false
        val allowed =
            synchronized(lock) {
                val epochCurrent = observedTransitionEpoch == null || observedTransitionEpoch == transitionEpoch
                val effectiveActiveInput =
                    if (epochCurrent) {
                        currentlyActiveFromInstance
                    } else if (snapshot?.replayActiveAtStart == true) {
                        active
                    } else {
                        currentlyActiveFromInstance && active
                    }
                if (snapshot != null) {
                    stopped =
                        reconcileActiveLocked(
                            currentlyActiveFromInstance,
                            allowActivation = false,
                            observedTransitionEpoch = observedTransitionEpoch,
                        )
                    if (hasStoppedSinceLocked(snapshot, effectiveActiveInput)) {
                        return@synchronized false
                    }
                }
                isEffectiveActiveLocked(effectiveActiveInput)
            }
        postReconcile(reconciled = stopped, stopped = stopped)
        return allowed
    }
}
