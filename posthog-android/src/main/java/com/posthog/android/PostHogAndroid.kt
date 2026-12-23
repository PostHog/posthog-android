package com.posthog.android

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import com.posthog.PostHog
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.PostHogVisibleForTesting
import com.posthog.android.errortracking.PostHogNativeCrashIntegration
import com.posthog.android.internal.MainHandler
import com.posthog.android.internal.PostHogActivityLifecycleCallbackIntegration
import com.posthog.android.internal.PostHogAndroidContext
import com.posthog.android.internal.PostHogAndroidDateProvider
import com.posthog.android.internal.PostHogAndroidLogger
import com.posthog.android.internal.PostHogAndroidNetworkStatus
import com.posthog.android.internal.PostHogAndroidNetworkStatusIntegration
import com.posthog.android.internal.PostHogAppInstallIntegration
import com.posthog.android.internal.PostHogElementInteractionIntegration
import com.posthog.android.internal.PostHogLifecycleObserverIntegration
import com.posthog.android.internal.PostHogMetaPropertiesApplier
import com.posthog.android.internal.PostHogPushSubscriptionIntegration
import com.posthog.android.internal.PostHogSharedPreferences
import com.posthog.android.internal.PostHogSplitPreferences
import com.posthog.android.internal.PostHogTouchActivityIntegration
import com.posthog.android.internal.appContext
import com.posthog.android.internal.getPackageInfo
import com.posthog.android.internal.versionCodeCompat
import com.posthog.android.replay.PostHogReplayIntegration
import com.posthog.android.replay.internal.PostHogLogCatIntegration
import com.posthog.android.surveys.PostHogSurveysIntegration
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogNoOpLogger
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.logIntegrationFailure
import com.posthog.vendor.uuid.TimeBasedEpochGenerator
import java.io.File
import java.util.concurrent.Executor

/**
 * Main entry point for the Android SDK.
 *
 * Use [setup] to configure the process-wide singleton, or [with] to create an instance that you
 * hold and pass around.
 */
public class PostHogAndroid private constructor() {
    public companion object {
        private val lock = Any()

        // One per process, like the session and UUID clocks it is installed into: a later setup() or
        // with() reuses the sampled network time instead of starting over on the device clock.
        @Volatile
        private var androidDateProvider: PostHogDateProvider? = null

        // Guards only the creation of androidDateProvider, so with() never waits on setup()'s lock.
        private val dateProviderLock = Any()

        /**
         * Retained so a host can hand the SDK a launch intent after setup; see
         * [capturePushNotificationOpened]. Never cleared in production — a `close()` leaves the last
         * config here.
         */
        @Volatile
        private var androidConfig: PostHogAndroidConfig? = null

        @PostHogVisibleForTesting
        internal fun resetAndroidConfig() {
            androidConfig = null
            androidDateProvider = null
        }

        /**
         * Captures `$push_notification_opened` for a notification tap carried on [intent].
         *
         * The SDK reads the tray intent when the launch Activity is created. A host that configures
         * PostHog from its own runtime — Flutter and React Native reach `setup()` from Dart/JS, after
         * the launch Activity has already created, started and resumed — installs too late to see that
         * callback, and should pass the Activity's intent here instead.
         *
         * Deduped by `google.message_id`, so calling it alongside the automatic path cannot
         * double-count, including across a process-death restore: on this path recently opened ids are
         * remembered on disk, because a caller with no `savedInstanceState` cannot otherwise tell a
         * restore — which hands the Activity back its original intent — from a real second tap. The
         * cost of that trade is that a genuine second tap of the *same* notification after a process
         * restart reads as a restore and is dropped, until that id ages out of the remembered set.
         *
         * No-op when [intent] is null or carries no push id, when `capturePushNotificationOpened` is
         * disabled, or before [setup]. Events go to the shared instance, so a host that only called
         * [with] is not served.
         *
         * Covers launch intents only. A warm-start tap arrives through `Activity.onNewIntent`, which
         * nothing here observes — pass that intent in yourself.
         */
        public fun capturePushNotificationOpened(intent: Intent?) {
            val config = androidConfig ?: return
            if (!config.capturePushNotificationOpened) return
            val pushIntent = intent ?: return

            PostHogActivityLifecycleCallbackIntegration.capturePushNotificationOpened(
                intent = pushIntent,
                postHog = PostHog,
                config = config,
                usePersistedDedupe = true,
            )
        }

        /**
         * Sets up the SDK and stores it as the global singleton.
         *
         * @param context Android context; the application context is retained internally.
         * @param config Android SDK configuration.
         */
        public fun <T : PostHogAndroidConfig> setup(
            context: Context,
            config: T,
        ) {
            synchronized(lock) {
                setAndroidConfig(context.appContext(), config)

                PostHog.setup(config)

                // Only setup() arms the manual entry point: with() builds a secondary instance whose
                // config must not decide the gate, or the preferences file, for events that are
                // delivered to the shared one. The identity check is the other half of that: setup()
                // no-ops when an instance is already active or the key was empty, and adopting a
                // config it rejected would gate and persist under a project nothing is sent to.
                if (PostHog.getConfig<PostHogAndroidConfig>() === config) {
                    androidConfig = config
                    onOptedOutStart(PostHog.isOptOut(), config)
                }
            }
        }

        /**
         * Creates and returns a configured SDK instance that you can hold and pass around.
         *
         * Default PostHog integrations are installed only on the first instance created by either
         * [setup] or [with]. The first instance in the host app owns those integrations, so setup
         * order matters.
         *
         * @param context Android context; the application context is retained internally.
         * @param config Android SDK configuration.
         * @return The configured PostHog client instance.
         */
        public fun <T : PostHogAndroidConfig> with(
            context: Context,
            config: T,
        ): PostHogInterface {
            setAndroidConfig(context.appContext(), config)
            val postHog = PostHog.with(config)
            // a disabled instance (empty token) reports opted out without the user having opted out
            if (config.projectToken.isNotEmpty()) {
                onOptedOutStart(postHog.isOptOut(), config)
            }
            return postHog
        }

        // Integrations aren't installed while opted out, but version accounting and the native
        // crash opt-out interval must still be recorded.
        private fun onOptedOutStart(
            optedOut: Boolean,
            config: PostHogAndroidConfig,
        ) {
            if (optedOut) {
                config.integrations.filterIsInstance<PostHogAppInstallIntegration>().forEach { it.recordAppVersion() }
                config.integrations.filterIsInstance<PostHogNativeCrashIntegration>().forEach { it.recordOptedOutStart() }
            }
        }

        private fun <T : PostHogAndroidConfig> setAndroidConfig(
            context: Context,
            config: T,
        ) {
            config.logger =
                if (config.logger is PostHogNoOpLogger) PostHogAndroidLogger(config) else config.logger

            val packageInfo by lazy { getPackageInfo(context, config) }
            val packageInfoProvider = { packageInfo }
            val packageName = context.packageName ?: ""

            // only frames coming from the package name will be considered inApp by default
            if (packageName.isNotEmpty() && !packageName.startsWith("android.")) {
                config.errorTrackingConfig.inAppIncludes.add(packageName)
            }

            if (config.context == null) {
                val contextNetworkStatus =
                    (config.networkStatus as? PostHogAndroidNetworkStatus)
                        ?: PostHogAndroidNetworkStatus(context)
                if (config.networkStatus == null) {
                    config.networkStatus = contextNetworkStatus
                }
                config.context =
                    PostHogAndroidContext(
                        context,
                        config,
                        packageInfoProvider,
                        contextNetworkStatus::getNetworkProperties,
                    )
                if (config.networkStatus !== contextNetworkStatus) {
                    config.addIntegration(PostHogAndroidNetworkStatusIntegration(contextNetworkStatus))
                }
            } else if (config.networkStatus == null) {
                config.networkStatus = PostHogAndroidNetworkStatus(context)
            }

            val cacheDir by lazy { context.cacheDir }
            config.legacyStoragePrefix =
                config.legacyStoragePrefix ?: context.getDir("app_posthog-disk-queue", Context.MODE_PRIVATE).absolutePath
            config.storagePrefix = config.storagePrefix ?: File(cacheDir, "posthog-disk-queue").absolutePath
            config.replayStoragePrefix = config.replayStoragePrefix ?: File(cacheDir, "posthog-disk-replay-queue").absolutePath
            config.logsStoragePrefix = config.logsStoragePrefix ?: File(cacheDir, "posthog-disk-logs-queue").absolutePath
            config.aiStoragePrefix = config.aiStoragePrefix ?: File(cacheDir, "posthog-disk-ai-queue").absolutePath
            val preferences =
                config.cachePreferences ?: PostHogSplitPreferences(
                    main = PostHogSharedPreferences(context, config),
                    flagCache = PostHogSharedPreferences(context, config, fileName = "posthog-android-${config.projectToken}-flags"),
                )
            config.cachePreferences = preferences
            // Defaults to PostHogDeviceDateProvider when api < 33
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (config.dateProvider is PostHogDeviceDateProvider) {
                    var created = false
                    val dateProvider =
                        androidDateProvider ?: synchronized(dateProviderLock) {
                            androidDateProvider ?: PostHogAndroidDateProvider().also {
                                androidDateProvider = it
                                created = true
                            }
                        }
                    if (created) {
                        // Starts the first network-time sample now, so it usually lands before setup() starts
                        // the session. Outside dateProviderLock: off the main thread this is a Binder IPC.
                        dateProvider.currentTimeMillis()
                    }
                    config.dateProvider = dateProvider
                    TimeBasedEpochGenerator.setDateProvider(dateProvider)
                    PostHogSessionManager.setDateProvider(dateProvider)
                } else {
                    TimeBasedEpochGenerator.setDateProvider(config.dateProvider)
                    PostHogSessionManager.setDateProvider(config.dateProvider)
                }
            }
            // Flutter, RN, and KMP SDKs set the sdkName and sdkVersion, so this guard is not to allow
            // the values to be overwritten again
            if (config.sdkName != "posthog-flutter" &&
                config.sdkName != "posthog-react-native" &&
                config.sdkName != "posthog-kmp"
            ) {
                config.sdkName = "posthog-android"
                config.sdkVersion = BuildConfig.VERSION_NAME
            }

            PostHogSessionManager.isReactNative = config.sdkName == "posthog-react-native"
            // Mark the process as backgrounded until the first onStart fires; an expired
            // session before any UI exists is cleared rather than silently rotated.
            PostHogSessionManager.setAppInBackground(true)

            val metaPropertiesApplier = PostHogMetaPropertiesApplier()
            metaPropertiesApplier.applyToConfig(context, config) {
                val info = packageInfo
                val versionName = info?.versionName ?: ""
                val buildNumber = info?.versionCodeCompat() ?: 0L
                "$packageName@$versionName+$buildNumber"
            }

            // Wire session replay sample rate provider so the core SDK can read the local value
            config.sampleRateProvider = { config.sessionReplayConfig.sampleRate }
            config.captureNetworkHeadersProvider = { config.sessionReplayConfig.captureNetworkHeaders }
            config.captureNetworkBodiesProvider = { config.sessionReplayConfig.captureNetworkBodies }
            config.maskCapturedNetworkRequestProvider = { config.sessionReplayConfig.maskCapturedNetworkRequest }

            val mainHandler = MainHandler()
            // onFeatureFlags listeners usually update UI, so deliver them on the main thread
            config.featureFlagsListenerExecutor = Executor { mainHandler.handler.post(it) }
            config.addIntegrationSafely("PostHogReplayIntegration") {
                PostHogReplayIntegration(context, config, mainHandler)
            }
            config.addIntegrationSafely("PostHogTouchActivityIntegration") {
                PostHogTouchActivityIntegration(config)
            }
            if (config.captureElementInteractions || config.captureRageClicks || config.captureDeadClicks) {
                config.addIntegrationSafely("PostHogElementInteractionIntegration") {
                    PostHogElementInteractionIntegration(config, mainHandler)
                }
            }
            config.addIntegrationSafely("PostHogLogCatIntegration") { PostHogLogCatIntegration(config) }
            if (context is Application) {
                if (config.captureDeepLinks || config.captureScreenViews || config.sessionReplay ||
                    config.capturePushNotificationOpened
                ) {
                    config.addIntegrationSafely("PostHogActivityLifecycleCallbackIntegration") {
                        PostHogActivityLifecycleCallbackIntegration(context, config)
                    }
                }
            }
            // Version accounting also runs when lifecycle event capture is disabled.
            config.addIntegrationSafely("PostHogAppInstallIntegration") {
                PostHogAppInstallIntegration(context, config, packageInfoProvider)
            }
            config.addIntegrationSafely("PostHogLifecycleObserverIntegration") {
                PostHogLifecycleObserverIntegration(context, config, mainHandler, packageInfoProvider = packageInfoProvider)
            }
            if (config.surveys) {
                config.addIntegrationSafely("PostHogSurveysIntegration") { PostHogSurveysIntegration(context, config) }
            }
            if (config.capturePushNotificationSubscriptions) {
                config.addIntegrationSafely("PostHogPushSubscriptionIntegration") {
                    PostHogPushSubscriptionIntegration(config)
                }
            }
            // added even when captureNativeCrashes is off, so consent changes are still recorded
            config.addIntegrationSafely("PostHogNativeCrashIntegration") {
                PostHogNativeCrashIntegration(context, config)
            }
        }

        /**
         * Builds an integration and registers it. Reports a failure instead of raising it.
         *
         * An integration can fail before [PostHogIntegration.install] ever runs, because building
         * its listeners resolves the classes of the artifact that provides them. A host build that
         * excludes such an artifact must lose that one integration, not the whole SDK.
         */
        internal fun PostHogAndroidConfig.addIntegrationSafely(
            name: String,
            create: () -> PostHogIntegration,
        ) {
            try {
                addIntegration(create())
            } catch (e: Throwable) {
                logIntegrationFailure(name, e)
            }
        }
    }
}
