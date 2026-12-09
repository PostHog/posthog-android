package com.posthog.android.internal

import android.content.Context
import android.content.pm.PackageInfo
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.replay.PostHogReplayIntegration
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.replay.PostHogSessionReplayHandler
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures app opened and backgrounded events
 * @property config the Config
 * @property lifecycle The Lifecycle, defaults to ProcessLifecycleOwner.get().lifecycle
 */
internal class PostHogLifecycleObserverIntegration(
    context: Context,
    private val config: PostHogAndroidConfig,
    private val mainHandler: MainHandler,
    private val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val packageInfoProvider: () -> PackageInfo? = { getPackageInfo(context, config) },
) : DefaultLifecycleObserver, PostHogIntegration {
    private val timerLock = Any()
    private var timer = Timer(true)
    private var timerTask: TimerTask? = null

    // Bg timeout for forcing endSession when no events fire to drive the manager's getter check.
    private val bgEndSessionDelayMs = (1000 * 60 * 30).toLong() // 30 minutes

    private var postHog: PostHogInterface? = null
    private var ownsInstallation = false

    // Set once installed, so a later install (e.g. optIn after optOut) is known to be a reinstall.
    private var wasInstalled = false

    // True while addObserver replays onStart for an app that is already started; main thread only.
    private var isReplayingStart = false

    private companion object {
        // in case there are multiple instances or the SDK is closed/setup again
        // the value is still cached
        @JvmStatic
        @Volatile
        private var fromBackground = false

        private val integrationInstalled = AtomicBoolean(false)
    }

    override fun onStart(owner: LifecycleOwner) {
        cancelTask()
        PostHogSessionManager.setAppInBackground(false)
        // touchSession rotates an idle session; startSession creates a fresh one if the
        // session was cleared during bg. Both fire the manager's session-id-changed listener,
        // which drives the sampling-aware replay restart in the replay integration.
        PostHogSessionManager.touchSession()
        postHog?.startSession()
        postHog?.reloadRemoteConfigIfNotLoaded()

        // A reinstall while the app is in the foreground isn't the app opening.
        if (config.captureApplicationLifecycleEvents && !isReplayingStart) {
            val props = mutableMapOf<String, Any>()
            props["from_background"] = fromBackground

            if (!fromBackground) {
                packageInfoProvider()?.let { packageInfo ->
                    packageInfo.versionName?.let { props["version"] = it }
                    packageInfo.versionCodeCompat()?.let { props["build"] = it }
                }

                fromBackground = true
            }

            postHog?.capture("Application Opened", properties = props)
        }
    }

    private fun cancelTask() {
        synchronized(timerLock) {
            timerTask?.cancel()
            timerTask = null
        }
    }

    private fun scheduleEndSession() {
        // Backgrounded apps may fire no events, so the getter's idle check never runs;
        // this timer guarantees the session ends after 30 min of bg per the
        // PostHogInterface.endSession docstring.
        synchronized(timerLock) {
            cancelTask()
            timerTask =
                object : TimerTask() {
                    override fun run() {
                        postHog?.endSession()
                    }
                }
            timer.schedule(timerTask, bgEndSessionDelayMs)
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        val currentTimeMillis = config.dateProvider.currentTimeMillis()
        // Capture expiry before flipping the bg flag: once bg=true, getActiveSessionId
        // would clear an expired session and zero sessionStartedAt, hiding it from the
        // wasExpired branch below.
        val wasExpired = PostHogSessionManager.isSessionExceedingMaxDuration(currentTimeMillis)

        // Touch while still foregrounded so the activity timestamp moves forward; doing
        // this after setAppInBackground(true) would no-op.
        PostHogSessionManager.touchSession()
        PostHogSessionManager.setAppInBackground(true)
        config.integrations.filterIsInstance<PostHogReplayIntegration>().forEach { it.onAppBackgrounded() }
        if (config.captureApplicationLifecycleEvents) {
            postHog?.capture("Application Backgrounded")
        }
        postHog?.flush()

        if (wasExpired) {
            cancelTask()
            // Force the rotation now and stop replay synchronously — process may suspend
            // before the listener's main-thread post can run. Stops the handler directly: the
            // public stopSessionReplay() would record that the app no longer wants replay.
            postHog?.endSession()
            config.integrations.filterIsInstance<PostHogSessionReplayHandler>().forEach { it.stop() }
        } else {
            scheduleEndSession()
        }
    }

    private fun add() {
        // While uninstalled (opted out) no onStop marked the app as backgrounded, so a reinstall
        // while it isn't started sets that here; otherwise the next onStart does.
        if (wasInstalled && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            PostHogSessionManager.setAppInBackground(true)
        }
        // addObserver replays onStart synchronously when the app is already started.
        isReplayingStart = wasInstalled && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        try {
            lifecycle.addObserver(this)
        } finally {
            isReplayingStart = false
            wasInstalled = true
        }
    }

    @Synchronized
    override fun install(postHog: PostHogInterface) {
        if (!integrationInstalled.compareAndSet(false, true)) {
            return
        }
        ownsInstallation = true

        try {
            this.postHog = postHog
            if (isMainThread(mainHandler)) {
                add()
            } else {
                mainHandler.handler.post {
                    add()
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Failed to install PostHogLifecycleObserverIntegration: $e")
        }
    }

    private fun remove() {
        lifecycle.removeObserver(this)
    }

    @Synchronized
    override fun uninstall() {
        if (!ownsInstallation) {
            return
        }
        try {
            this.postHog = null
            if (isMainThread(mainHandler)) {
                remove()
            } else {
                mainHandler.handler.post {
                    remove()
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Failed to uninstall PostHogLifecycleObserverIntegration: $e")
        } finally {
            ownsInstallation = false
            integrationInstalled.set(false)
        }
    }
}
