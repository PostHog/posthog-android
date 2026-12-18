package com.posthog.android

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHog
import com.posthog.android.errortracking.PostHogNativeCrashIntegration
import com.posthog.android.internal.PostHogActivityLifecycleCallbackIntegration
import com.posthog.android.internal.PostHogAndroidContext
import com.posthog.android.internal.PostHogAndroidDateProvider
import com.posthog.android.internal.PostHogAndroidLogger
import com.posthog.android.internal.PostHogAndroidNetworkStatus
import com.posthog.android.internal.PostHogAndroidNetworkStatusIntegration
import com.posthog.android.internal.PostHogAppInstallIntegration
import com.posthog.android.internal.PostHogLifecycleObserverIntegration
import com.posthog.android.internal.PostHogPushSubscriptionIntegration
import com.posthog.android.internal.PostHogSharedPreferences
import com.posthog.android.internal.PostHogSplitPreferences
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogPreferences.Companion.FLAGS
import com.posthog.internal.PostHogPreferences.Companion.PUSH_OPENED_MESSAGE_IDS
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class PostHogAndroidTest {
    private val context = mock<Context>()

    @get:Rule
    val tmpDir = TemporaryFolder()

    @BeforeTest
    fun `set up`() {
        PostHog.close()
        // androidConfig is a never-cleared process-wide static; without this the manual push entry
        // stays armed from whichever test ran last.
        PostHogAndroid.resetAndroidConfig()
    }

    @AfterTest
    fun `set down`() {
        PostHog.close()
        PostHogAndroid.resetAndroidConfig()
        tmpDir.root.deleteRecursively()
    }

    @Test
    fun `setup configures Android then core disables SDK for empty trimmed api key`() {
        val config = PostHogAndroidConfig(" \n\t ")
        val logger = TestLogger()
        config.logger = logger

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertTrue(PostHog.isOptOut())
        assertTrue(logger.messages.any { it.contains("PostHog SDK is disabled because the project token is required") })
    }

    @Test
    fun `the manual entry is inert before setup and while the feature is disabled`() {
        mockContextAppStart(context, tmpDir)
        val intent = Intent().putExtra("google.message_id", "manual-entry")

        // Before setup(): no config, so nothing is armed and nothing is persisted.
        PostHogAndroid.capturePushNotificationOpened(intent)

        val config = PostHogAndroidConfig(PROJECT_TOKEN).apply { capturePushNotificationOpened = false }
        PostHogAndroid.setup(context, config)
        // Armed now, but the feature is disabled, so still nothing.
        PostHogAndroid.capturePushNotificationOpened(intent)

        assertNull(config.cachePreferences?.getValue(PUSH_OPENED_MESSAGE_IDS))
    }

    @Test
    fun `a setup the core rejects must not re-arm the manual entry at the rejected config`() {
        mockContextAppStart(context, tmpDir)
        val activePrefs = PostHogMemoryPreferences()
        val rejectedPrefs = PostHogMemoryPreferences()

        PostHogAndroid.setup(context, PostHogAndroidConfig(PROJECT_TOKEN).apply { cachePreferences = activePrefs })
        // The core no-ops this one — an instance is already active — so the shared client keeps
        // sending under the first config and this one must not decide the gate or the prefs file.
        PostHogAndroid.setup(
            context,
            PostHogAndroidConfig(API_KEY_2).apply {
                cachePreferences = rejectedPrefs
                capturePushNotificationOpened = false
            },
        )

        PostHogAndroid.capturePushNotificationOpened(Intent().putExtra("google.message_id", "probe"))

        assertEquals("probe", activePrefs.getValue(PUSH_OPENED_MESSAGE_IDS))
        assertNull(rejectedPrefs.getValue(PUSH_OPENED_MESSAGE_IDS))
    }

    @Test
    @Config(sdk = [34])
    fun `setup and with share one network-time date provider`() {
        mockContextAppStart(context, tmpDir)
        val first = PostHogAndroidConfig(PROJECT_TOKEN).apply { cachePreferences = PostHogMemoryPreferences() }
        PostHogAndroid.setup(context, first)
        PostHog.close()
        val second = PostHogAndroidConfig(PROJECT_TOKEN).apply { cachePreferences = PostHogMemoryPreferences() }
        PostHogAndroid.setup(context, second)
        val other = PostHogAndroidConfig(API_KEY_2).apply { cachePreferences = PostHogMemoryPreferences() }
        val secondary = PostHogAndroid.with(context, other)
        try {
            assertTrue(first.dateProvider is PostHogAndroidDateProvider)
            assertSame(first.dateProvider, second.dateProvider)
            assertSame(first.dateProvider, other.dateProvider)
        } finally {
            secondary.close()
        }
    }

    @Test
    fun `with after setup must not redirect the manual entry to the secondary project`() {
        mockContextAppStart(context, tmpDir)
        val primaryPrefs = PostHogMemoryPreferences()
        val secondaryPrefs = PostHogMemoryPreferences()

        PostHogAndroid.setup(context, PostHogAndroidConfig(PROJECT_TOKEN).apply { cachePreferences = primaryPrefs })
        val secondary = PostHogAndroid.with(context, PostHogAndroidConfig(API_KEY_2).apply { cachePreferences = secondaryPrefs })
        try {
            PostHogAndroid.capturePushNotificationOpened(Intent().putExtra("google.message_id", "probe"))
            assertEquals("probe", primaryPrefs.getValue(PUSH_OPENED_MESSAGE_IDS))
            assertNull(secondaryPrefs.getValue(PUSH_OPENED_MESSAGE_IDS))
        } finally {
            secondary.close()
        }
    }

    @Test
    fun `sets Android Logger if System logger`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertTrue(config.logger is PostHogAndroidLogger)
    }

    @Test
    fun `sets Android context`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertTrue(config.context is PostHogAndroidContext)
    }

    @Test
    fun `runs feature flags listeners on the main thread`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        var ranOn: Thread? = null
        val worker = Thread { config.featureFlagsListenerExecutor!!.execute { ranOn = Thread.currentThread() } }
        worker.start()
        worker.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertSame(Looper.getMainLooper().thread, ranOn)
    }

    @Test
    fun `sets legacy storage path`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(config.legacyStoragePrefix)
    }

    @Test
    fun `sets storage path`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(config.storagePrefix)
    }

    @Test
    fun `sets Android cache preferences`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertTrue(config.cachePreferences is PostHogSplitPreferences)
    }

    @Test
    fun `setup does not open the flag cache file when cached replay has no linked flag`() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        // background flag hydration may open the flag file; only the setup thread's reads count
        val setupThread = Thread.currentThread()
        val openedFiles = CopyOnWriteArrayList<String>()
        val recordingContext =
            object : ContextWrapper(appContext) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): SharedPreferences {
                    if (name != null && Thread.currentThread() === setupThread) openedFiles.add(name)
                    return super.getSharedPreferences(name, mode)
                }
            }
        val token = "setup-no-flag-file-test"
        val seedConfig = PostHogAndroidConfig(token)
        PostHogSplitPreferences(
            main = PostHogSharedPreferences(appContext, seedConfig),
            flagCache = PostHogSharedPreferences(appContext, seedConfig, fileName = "posthog-android-$token-flags"),
        ).apply {
            setValue("sessionReplay", mapOf("endpoint" to "/b/"))
            setValue(FLAGS, mapOf("checkout" to mapOf("key" to "checkout", "enabled" to true)))
        }
        val config =
            PostHogAndroidConfig(token).apply {
                preloadFeatureFlags = false
                storagePrefix = tmpDir.newFolder().absolutePath
                replayStoragePrefix = tmpDir.newFolder().absolutePath
                logsStoragePrefix = tmpDir.newFolder().absolutePath
                aiStoragePrefix = tmpDir.newFolder().absolutePath
                // offline, so no live remote config request is sent
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
            }

        val instance = PostHogAndroid.with(recordingContext, config)
        try {
            assertTrue("posthog-android-$token" in openedFiles)
            assertFalse("posthog-android-$token-flags" in openedFiles)
        } finally {
            instance.close()
        }
    }

    @Test
    fun `capture before the first load does not open the flag cache file on the caller thread`() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        // background flag hydration may open the flag file; only the setup thread's reads count
        val setupThread = Thread.currentThread()
        val openedFiles = CopyOnWriteArrayList<String>()
        val recordingContext =
            object : ContextWrapper(appContext) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): SharedPreferences {
                    if (name != null && Thread.currentThread() === setupThread) openedFiles.add(name)
                    return super.getSharedPreferences(name, mode)
                }
            }
        val token = "capture-no-flag-file-test"
        val seedConfig = PostHogAndroidConfig(token)
        PostHogSplitPreferences(
            main = PostHogSharedPreferences(appContext, seedConfig),
            flagCache = PostHogSharedPreferences(appContext, seedConfig, fileName = "posthog-android-$token-flags"),
        ).apply {
            setValue("sessionReplay", mapOf("endpoint" to "/b/"))
            setValue(FLAGS, mapOf("checkout" to mapOf("key" to "checkout", "enabled" to true)))
        }
        val config =
            PostHogAndroidConfig(token).apply {
                preloadFeatureFlags = false
                storagePrefix = tmpDir.newFolder().absolutePath
                replayStoragePrefix = tmpDir.newFolder().absolutePath
                logsStoragePrefix = tmpDir.newFolder().absolutePath
                aiStoragePrefix = tmpDir.newFolder().absolutePath
                // offline, so no live remote config request is sent
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean = false
                    }
            }

        val instance = PostHogAndroid.with(recordingContext, config)
        try {
            assertTrue("posthog-android-$token" in openedFiles)
            assertFalse("posthog-android-$token-flags" in openedFiles)
            instance.capture("hello")
            assertFalse("posthog-android-$token-flags" in openedFiles, "capture opened the flags file on the caller thread")
        } finally {
            instance.close()
        }
    }

    @Test
    fun `sets Android network checker`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertTrue(config.networkStatus is PostHogAndroidNetworkStatus)
    }

    @Test
    fun `adds connectivity monitor when custom network status is configured`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)
        val customNetworkStatus =
            object : PostHogNetworkStatus {
                override fun isConnected(): Boolean = true
            }
        config.networkStatus = customNetworkStatus

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertSame(customNetworkStatus, config.networkStatus)
        assertTrue(config.context is PostHogAndroidContext)
        assertNotNull(config.integrations.find { it is PostHogAndroidNetworkStatusIntegration })
    }

    @Test
    fun `sets Android SDK version`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertEquals(BuildConfig.VERSION_NAME, config.sdkVersion)
    }

    @Test
    fun `overwrites sdkName and sdkVersion when not a wrapper SDK`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                sdkName = "posthog"
                sdkVersion = "0.0.0"
            }

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertEquals("posthog-android", config.sdkName)
        assertEquals(BuildConfig.VERSION_NAME, config.sdkVersion)
    }

    @Test
    fun `keeps wrapper SDK sdkName and sdkVersion`() {
        for (sdkName in listOf("posthog-flutter", "posthog-react-native", "posthog-kmp")) {
            PostHog.close()
            val config =
                PostHogAndroidConfig(PROJECT_TOKEN).apply {
                    this.sdkName = sdkName
                    sdkVersion = "1.2.3"
                }

            mockContextAppStart(context, tmpDir)

            PostHogAndroid.setup(context, config)

            assertEquals(sdkName, config.sdkName)
            assertEquals("1.2.3", config.sdkVersion)
        }
    }

    @Test
    fun `adds captureApplicationLifecycleEvents integrations`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogAppInstallIntegration
            },
        )
        assertNotNull(
            config.integrations.find {
                it is PostHogLifecycleObserverIntegration
            },
        )
    }

    @Test
    fun `registers the native crash integration when enabled`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)
        config.errorTrackingConfig.captureNativeCrashes = true

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogNativeCrashIntegration
            },
        )
    }

    @Test
    @Config(sdk = [34])
    fun `an opted-out setup opens the native crash opt-out interval`() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                optOut = true
                persistOptOut = false
                preloadFeatureFlags = false
                cachePreferences = PostHogMemoryPreferences()
                storagePrefix = tmpDir.newFolder().absolutePath
                replayStoragePrefix = tmpDir.newFolder().absolutePath
            }

        PostHogAndroid.setup(appContext, config)

        // the write runs on the integration's consent thread
        val preferences = appContext.getSharedPreferences("posthog-native-crash", Context.MODE_PRIVATE)
        val deadline = System.currentTimeMillis() + 5_000
        while (!preferences.contains("optOutSince:$PROJECT_TOKEN") && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(preferences.contains("optOutSince:$PROJECT_TOKEN"))
    }

    @Test
    @Config(sdk = [34])
    fun `a disabled with instance does not open the native crash opt-out interval`() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val config =
            PostHogAndroidConfig("").apply {
                cachePreferences = PostHogMemoryPreferences()
                storagePrefix = tmpDir.newFolder().absolutePath
                replayStoragePrefix = tmpDir.newFolder().absolutePath
            }

        val postHog = PostHogAndroid.with(appContext, config)

        assertTrue(postHog.isOptOut())
        Thread.sleep(300)
        val preferences = appContext.getSharedPreferences("posthog-native-crash", Context.MODE_PRIVATE)
        assertTrue(preferences.all.keys.none { it.startsWith("optOutSince") })
        postHog.close()
    }

    @Test
    fun `registers the native crash integration when disabled so consent changes are recorded`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogNativeCrashIntegration
            },
        )
    }

    @Test
    fun `adds captureDeepLinks integration`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                captureScreenViews = false
                capturePushNotificationOpened = false
                sessionReplay = false
            }

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogActivityLifecycleCallbackIntegration
            },
        )
    }

    @Test
    fun `adds captureScreenViews integration`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                captureDeepLinks = false
                capturePushNotificationOpened = false
                sessionReplay = false
            }

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogActivityLifecycleCallbackIntegration
            },
        )
    }

    @Test
    fun `does not add captureDeepLinks, captureScreenViews and sessionReplay integration if disabled`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                captureDeepLinks = false
                captureScreenViews = false
                sessionReplay = false
                capturePushNotificationOpened = false
            }

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNull(
            config.integrations.find {
                it is PostHogActivityLifecycleCallbackIntegration
            },
        )
    }

    @Test
    fun `adds activity lifecycle integration when only capturePushNotificationOpened is enabled`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                captureDeepLinks = false
                captureScreenViews = false
                sessionReplay = false
            }

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogActivityLifecycleCallbackIntegration
            },
        )
    }

    @Test
    fun `adds capturePushNotificationSubscriptions integration`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNotNull(
            config.integrations.find {
                it is PostHogPushSubscriptionIntegration
            },
        )
    }

    @Test
    fun `does not add capturePushNotificationSubscriptions integration if disabled`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                capturePushNotificationSubscriptions = false
            }

        mockContextAppStart(context, tmpDir)

        PostHogAndroid.setup(context, config)

        assertNull(
            config.integrations.find {
                it is PostHogPushSubscriptionIntegration
            },
        )
    }

    @Test
    fun `with creates new single instance`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        val postHog = PostHogAndroid.with(context, config)

        assertNotNull(postHog)

        postHog.close()
    }

    @Test
    fun `logger uses Logcat by default`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)

        mockContextAppStart(context, tmpDir)

        val postHog = PostHogAndroid.with(context, config)

        assertTrue(config.logger is PostHogAndroidLogger)

        postHog.close()
    }

    private class TestLogger : PostHogLogger {
        val messages = mutableListOf<String>()

        override fun log(message: String) {
            messages.add(message)
        }

        override fun isEnabled(): Boolean = true
    }
}
