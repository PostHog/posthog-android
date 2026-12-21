package com.posthog.errortracking

import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.PostHogInternal
import com.posthog.internal.errortracking.PostHogThrowable
import com.posthog.internal.errortracking.UncaughtExceptionHandlerAdapter
import java.util.concurrent.atomic.AtomicBoolean

public class PostHogErrorTrackingAutoCaptureIntegration : PostHogIntegration, Thread.UncaughtExceptionHandler {
    private val config: PostHogConfig
    private val adapterExceptionHandler: UncaughtExceptionHandlerAdapter

    /**
     * Decides whether the handler may capture. Defaults to the Android/core gate: local
     * `errorTrackingConfig.autoCapture` with remote config acting only as a kill-switch. Layers that
     * decide autocapture purely from local config (e.g. the server SDK, which never fetches remote
     * config) supply their own gate.
     */
    private val enabledGate: () -> Boolean

    /**
     * Whether an uncaught exception on [Thread] is expected to terminate the process (level
     * `fatal`) or only that thread (level `error`). Defaults to always-fatal, which is correct on
     * Android where any uncaught exception kills the app; layers where the process survives a
     * worker-thread crash (e.g. the server SDK) supply their own policy.
     */
    private val fatalPolicy: (Thread) -> Boolean

    // @Volatile: read on the crashing thread in uncaughtException with no happens-before edge to
    // the install()/uninstall() writes; a pre-existing thread could otherwise see a stale null and
    // skip delegating to the app/system handler.
    @Volatile
    private var defaultExceptionHandler: Thread.UncaughtExceptionHandler? = null
    private var ownsInstallation = false

    // Tracks whether we should capture, separate from whether we're linked into the handler chain.
    // We can't always unlink (a handler installed after us keeps us as its delegate), so a disabled
    // instance stays in the chain but dormant.
    @Volatile
    private var captureEnabled = false

    /**
     * Where captured uncaught exceptions are delivered. Set on install. The core [PostHogInterface]
     * client and the stateless server client do not share a common capture supertype, so the handler
     * targets this minimal seam instead of a concrete client type.
     */
    private var captureTarget: CaptureTarget? = null

    // Released when an OutOfMemoryError arrives, so building and persisting its event has heap to use.
    @Volatile
    private var memoryReserve: ByteArray? = null

    public constructor(config: PostHogConfig) {
        this.config = config
        this.adapterExceptionHandler = UncaughtExceptionHandlerAdapter.Adapter.getInstance()
        this.enabledGate = { defaultGate() }
        this.fatalPolicy = { true }
    }

    /**
     * Internal constructor allowing a custom [enabledGate] and [fatalPolicy]. Used by SDK layers
     * (e.g. the server SDK) that decide autocapture purely from local config without any
     * remote-config round trip, and where an uncaught exception does not always terminate the
     * process.
     *
     * Not part of the public API; visible only because of the multi-module architecture.
     */
    @PostHogInternal
    public constructor(config: PostHogConfig, enabledGate: () -> Boolean, fatalPolicy: (Thread) -> Boolean) {
        this.config = config
        this.adapterExceptionHandler = UncaughtExceptionHandlerAdapter.Adapter.getInstance()
        this.enabledGate = enabledGate
        this.fatalPolicy = fatalPolicy
    }

    internal constructor(config: PostHogConfig, adapterExceptionHandler: UncaughtExceptionHandlerAdapter) {
        this.config = config
        this.adapterExceptionHandler = adapterExceptionHandler
        this.enabledGate = { defaultGate() }
        this.fatalPolicy = { true }
    }

    internal constructor(
        config: PostHogConfig,
        adapterExceptionHandler: UncaughtExceptionHandlerAdapter,
        enabledGate: () -> Boolean,
        fatalPolicy: (Thread) -> Boolean = { true },
    ) {
        this.config = config
        this.adapterExceptionHandler = adapterExceptionHandler
        this.enabledGate = enabledGate
        this.fatalPolicy = fatalPolicy
    }

    /**
     * Minimal capture surface the uncaught handler needs. Both the core client and the stateless
     * server client can satisfy it, without sharing a public supertype. [capture] and [flush] are
     * separate so the handler can ask for everything pending to be sent as its last act.
     *
     * Not part of the public API; visible only because of the multi-module architecture.
     */
    @PostHogInternal
    public interface CaptureTarget {
        public fun capture(throwable: Throwable)

        public fun flush()
    }

    internal companion object {
        private val integrationInstalled = AtomicBoolean(false)

        private const val MEMORY_RESERVE_BYTES = 256 * 1024

        // Bounds the cause walk against cyclic or very deep chains.
        private const val MAX_CAUSE_DEPTH = 16

        internal fun isOutOfMemory(throwable: Throwable): Boolean {
            var current: Throwable? = throwable
            var depth = 0
            while (current != null && depth < MAX_CAUSE_DEPTH) {
                if (current is OutOfMemoryError) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        internal fun resetForTests() {
            integrationInstalled.set(false)
        }
    }

    @Synchronized
    override fun install(postHog: PostHogInterface) {
        installWith(
            object : CaptureTarget {
                override fun capture(throwable: Throwable) {
                    postHog.captureException(throwable)
                }

                override fun flush() {
                    // Replay records still waiting in a batch, so the flush and the next launch see them.
                    (postHog as? PostHog)?.sendPendingReplayEventsBeforeCrash()
                    postHog.flush()
                }
            },
        )
    }

    /**
     * Installs the handler delivering captures to [target]. Used by SDK layers whose client is not a
     * core [PostHogInterface] (e.g. the server SDK).
     *
     * Not part of the public API; visible only because of the multi-module architecture.
     */
    @PostHogInternal
    @Synchronized
    public fun installWith(target: CaptureTarget) {
        this.captureTarget = target

        // Already linked into the chain (possibly dormant below a handler installed after us):
        // resume capturing in place. Re-running the link logic while we're a mid-chain delegate
        // would point defaultExceptionHandler back at a handler that delegates to us, looping
        // uncaughtException until it StackOverflows — so we never relink, only flip the gate.
        if (ownsInstallation) {
            if (canCapture()) {
                captureEnabled = true
                reserveMemory()
                // Re-arm the process-wide flag: a dormant uninstall clears it, and while we
                // capture again a fresh instance must not also link on top of us.
                integrationInstalled.set(true)
            }
            return
        }

        // A different instance is already linked and armed; don't double-link into the chain.
        if (integrationInstalled.get()) {
            return
        }

        if (!canCapture()) {
            return
        }

        val currentExceptionHandler = adapterExceptionHandler.getDefaultUncaughtExceptionHandler()

        if (currentExceptionHandler != null) {
            if (currentExceptionHandler !is PostHogErrorTrackingAutoCaptureIntegration) {
                defaultExceptionHandler = currentExceptionHandler
                installHandler()
            }
            // we don't install if the handler is us already
        } else {
            defaultExceptionHandler = null
            installHandler()
        }
    }

    // Whether an uncaught exception reaching this handler is captured, with the replay's pending batch.
    internal fun capturesUncaughtExceptions(): Boolean = captureEnabled && captureTarget != null

    private fun canCapture(): Boolean = enabledGate()

    // Local config is the primary gate; remote config is only a kill-switch (below).
    private fun defaultGate(): Boolean = config.errorTrackingConfig.autoCapture && !remoteKillSwitchActive()

    // Remote config is a kill-switch, not a gate: it blocks capture only when a config that
    // already exists — fetched this session or cached from a prior launch — explicitly disables
    // autocapture, keeping the first-launch window (before /flags) covered.
    private fun remoteKillSwitchActive(): Boolean {
        val remoteConfig = config.remoteConfigHolder ?: return false
        val hasRemoteConfig =
            remoteConfig.hasRemoteConfigFetched() || remoteConfig.hasCachedErrorTrackingConfig()
        return hasRemoteConfig && !remoteConfig.isAutocaptureExceptionsEnabled()
    }

    private fun installHandler() {
        if (!integrationInstalled.compareAndSet(false, true)) {
            return
        }
        try {
            adapterExceptionHandler.setDefaultUncaughtExceptionHandler(this)
        } catch (e: Throwable) {
            // e.g. SecurityException under a SecurityManager. Roll the ownership state back so a
            // denied install can neither capture nor permanently block a later installation, then
            // rethrow for the caller (the core client catches and logs per integration; the server
            // client catches around its install helper).
            integrationInstalled.set(false)
            ownsInstallation = false
            defaultExceptionHandler = null
            throw e
        }
        ownsInstallation = true
        captureEnabled = true
        reserveMemory()
        config.logger.log("Exception autocapture is enabled.")
    }

    @Synchronized
    override fun uninstall() {
        if (!ownsInstallation) {
            return
        }
        // Stop capturing regardless of whether we can unlink.
        captureEnabled = false
        memoryReserve = null
        // Only unlink (and release ownership) if we're still the active handler. If something
        // installed after us, we stay linked as its delegate: captureEnabled=false keeps us dormant,
        // and holding the install flags stops a later re-enable from re-linking into a loop.
        if (adapterExceptionHandler.getDefaultUncaughtExceptionHandler() === this) {
            adapterExceptionHandler.setDefaultUncaughtExceptionHandler(defaultExceptionHandler)
            ownsInstallation = false
            integrationInstalled.set(false)
            // We're out of the chain now, so drop the delegate ref (a re-install re-reads it).
            // captureTarget is kept: an onRemoteConfig re-enable re-installs with it.
            defaultExceptionHandler = null
            config.logger.log("Exception autocapture is disabled.")
        } else {
            // Can't unlink — a handler installed after us keeps us as its delegate. Stay linked as
            // a pass-through (captureEnabled is already false), but release the process-wide armed
            // flag so a fresh integration can take over autocapture. We keep ownsInstallation=true
            // so our own later re-enable resumes in place (above) instead of relinking into a loop.
            // ponytail: if this same dormant instance is re-enabled *after* a fresh instance armed
            // on top, both capture (duplicate events, not a loop). Requires a closed client to
            // still receive onRemoteConfig, which doesn't happen in practice.
            integrationInstalled.set(false)
            config.logger.log("Exception autocapture is dormant (still linked below another handler).")
        }
    }

    override fun onRemoteConfig(loaded: Boolean) {
        // Only react to a live config; a failed attempt applies no fresh values, so leave the
        // default first-launch install in place rather than tearing it down until a real config
        // says otherwise.
        if (!loaded) {
            return
        }
        val autocaptureExceptionsEnabled = config.remoteConfigHolder?.isAutocaptureExceptionsEnabled() ?: false
        if (autocaptureExceptionsEnabled) {
            captureTarget?.let { installWith(it) }
        } else {
            uninstall()
        }
    }

    override fun uncaughtException(
        thread: Thread,
        throwable: Throwable,
    ) {
        // Read before capturing: a close() during the flush unlinks us and clears the delegate, and
        // the crash must still reach the handler that ends the process.
        val previousHandler = defaultExceptionHandler
        if (captureEnabled) {
            captureTarget?.let { target ->
                // Telemetry must never replace the application's own crash handling: if capture or
                // flush throws, log and fall through to the delegation below instead of letting the
                // failure escape this handler.
                try {
                    val properties =
                        if (isOutOfMemory(throwable)) {
                            memoryReserve = null
                            heapProperties()
                        } else {
                            emptyMap()
                        }
                    target.capture(PostHogThrowable(throwable, thread, isFatal = fatalPolicy(thread), properties = properties))
                    // Depending on the target's queue the capture above may only enqueue the event, so
                    // this flush is its last chance to reach the network before the process goes down.
                    // Delivery stays best-effort under an immediate hard exit.
                    target.flush()
                } catch (e: Throwable) {
                    config.logger.log("Capturing the uncaught exception failed: $e.")
                }
            }
        }

        // Always delegate: we may still be mid-chain even while dormant.
        if (previousHandler != null) {
            previousHandler.uncaughtException(thread, throwable)
        } else if (!isThreadDeath(throwable)) {
            // No previous default handler: reproduce the JVM's built-in crash output that
            // ThreadGroup would have printed had we not installed ourselves as the default handler,
            // so opting into capture never hides crashes from stderr log collection. ThreadDeath is
            // excluded because ThreadGroup stays silent for it.
            System.err.print("Exception in thread \"${thread.name}\" ")
            throwable.printStackTrace(System.err)
        }
    }

    private fun reserveMemory() {
        if (memoryReserve != null) {
            return
        }
        memoryReserve =
            try {
                ByteArray(MEMORY_RESERVE_BYTES)
            } catch (e: OutOfMemoryError) {
                null
            }
    }

    private fun heapProperties(): Map<String, Any> {
        val runtime = Runtime.getRuntime()
        val total = runtime.totalMemory()
        return mapOf(
            // the same name as the iOS SDK's out-of-memory events, for the app's own memory use
            "\$memory_footprint_bytes" to total - runtime.freeMemory(),
            "\$heap_max_bytes" to runtime.maxMemory(),
            "\$heap_total_bytes" to total,
        )
    }

    // ThreadDeath is deprecated (for removal) since JDK 20 and this project compiles with warnings
    // as errors, so the check lives behind a narrowly scoped suppression (both names, since Kotlin
    // reports for-removal deprecations as DEPRECATION_ERROR). It still matters on older JDKs, where
    // Thread.stop can throw it and ThreadGroup stays silent for it.
    @Suppress("DEPRECATION", "DEPRECATION_ERROR")
    private fun isThreadDeath(throwable: Throwable): Boolean = throwable is ThreadDeath
}
