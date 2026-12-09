package com.posthog.internal.replay

import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.internal.errortracking.UncaughtExceptionHandlerAdapter

/**
 * Sends the session replay's pending batch to the replay queue before an uncaught exception ends the
 * process, when error tracking autocapture isn't handling the crash (it sends the batch itself).
 * Captures no `$exception` and always hands the crash on to the handler it replaced.
 */
internal class PostHogReplayCrashIntegration(
    private val config: PostHogConfig,
    // Whether the autocapture handler will capture this crash, and send the batch with it.
    private val autoCaptureHandlesCrash: () -> Boolean,
    private val adapterExceptionHandler: UncaughtExceptionHandlerAdapter = UncaughtExceptionHandlerAdapter.Adapter.getInstance(),
) : PostHogIntegration, Thread.UncaughtExceptionHandler {
    // @Volatile: read on the crashing thread, with no happens-before edge to install()/uninstall().
    @Volatile
    private var defaultExceptionHandler: Thread.UncaughtExceptionHandler? = null

    // Null while uninstalled (close, opt-out): nothing to send, but a handler installed after us may
    // keep us in the chain as its delegate, so we stay a pass-through.
    @Volatile
    private var postHog: PostHog? = null

    // Whether we're linked into the handler chain, possibly as a delegate of a later handler.
    private var linked = false

    @Synchronized
    override fun install(postHog: PostHogInterface) {
        val client = postHog as? PostHog ?: return
        // Still linked below a handler installed after us: resume in place. Relinking would point
        // defaultExceptionHandler back at a handler that delegates to us, looping until it overflows.
        if (!linked) {
            // Set before linking, so a crash right after the link still delegates.
            defaultExceptionHandler = adapterExceptionHandler.getDefaultUncaughtExceptionHandler()
            try {
                adapterExceptionHandler.setDefaultUncaughtExceptionHandler(this)
            } catch (e: Throwable) {
                // e.g. SecurityException; the core logs it per integration.
                defaultExceptionHandler = null
                throw e
            }
            linked = true
        }
        this.postHog = client
    }

    @Synchronized
    override fun uninstall() {
        postHog = null
        // Only unlink while we're still the active handler; otherwise a later handler delegates to us.
        if (linked && adapterExceptionHandler.getDefaultUncaughtExceptionHandler() === this) {
            adapterExceptionHandler.setDefaultUncaughtExceptionHandler(defaultExceptionHandler)
            defaultExceptionHandler = null
            linked = false
        }
    }

    override fun uncaughtException(
        thread: Thread,
        throwable: Throwable,
    ) {
        // Read before the send: a close() during its wait unlinks us and clears the delegate, and the
        // crash must still reach the handler that ends the process.
        val previousHandler = defaultExceptionHandler
        try {
            val client = postHog
            if (client != null && !autoCaptureHandlesCrash()) {
                // Bounded wait; the session, epoch and recording gates still apply.
                client.sendPendingReplayEventsBeforeCrash()
            }
        } catch (e: Throwable) {
            config.logger.log("Sending replay events before the crash failed: $e.")
        }

        if (previousHandler != null) {
            previousHandler.uncaughtException(thread, throwable)
        } else if (!isThreadDeath(throwable)) {
            // What ThreadGroup would have printed had we not installed ourselves as the default handler.
            System.err.print("Exception in thread \"${thread.name}\" ")
            throwable.printStackTrace(System.err)
        }
    }

    // See PostHogErrorTrackingAutoCaptureIntegration.isThreadDeath.
    @Suppress("DEPRECATION", "DEPRECATION_ERROR")
    private fun isThreadDeath(throwable: Throwable): Boolean = throwable is ThreadDeath
}
