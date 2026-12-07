package com.posthog.android.internal

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHog
import com.posthog.PostHogIntegration
import com.posthog.android.FakeLifecycle
import com.posthog.android.PROJECT_TOKEN
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.createPostHogFake
import com.posthog.android.mockPackageInfo
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.replay.PostHogSessionReplayHandler
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import java.util.Calendar
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
internal class PostHogLifecycleObserverIntegrationTest {
    private val context = mock<Context>()
    private val fakeLifecycle = FakeLifecycle(Lifecycle.State.CREATED)

    private fun getSut(): PostHogLifecycleObserverIntegration {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)
        val mainHandler = MainHandler()
        return PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
    }

    @BeforeTest
    fun `set up`() {
        PostHog.resetSharedInstance()
        PostHogSessionManager.endSession()
    }

    @AfterTest
    fun `tear down`() {
        PostHogSessionManager.isReactNative = false
        PostHogSessionManager.setDateProvider(PostHogDeviceDateProvider())
        PostHogSessionManager.endSession()
        // static, so an Application Opened in one test would otherwise leak into the next
        PostHogLifecycleObserverIntegration::class.java.getDeclaredField("fromBackground").apply {
            isAccessible = true
            setBoolean(null, false)
        }
    }

    @Test
    fun `install adds the observer`() {
        val sut = getSut()

        val fake = createPostHogFake()

        sut.install(fake)

        assertEquals(1, fakeLifecycle.observers)

        sut.uninstall()
    }

    @Test
    fun `uninstall removes the observer`() {
        val sut = getSut()

        val fake = createPostHogFake()

        sut.install(fake)
        sut.uninstall()

        assertEquals(0, fakeLifecycle.observers)
    }

    @Test
    fun `onStart captures app opened - cold state`() {
        val sut = getSut()

        val fake = createPostHogFake()
        context.mockPackageInfo("1.0.0", 1)
        sut.install(fake)

        sut.onStart(ProcessLifecycleOwner.get())

        assertEquals("Application Opened", fake.event)
        assertEquals("1.0.0", fake.properties?.get("version"))
        assertEquals(1L, fake.properties?.get("build"))
        assertEquals(false, fake.properties?.get("from_background"))

        sut.uninstall()
    }

    @Test
    fun `onStart captures app opened - warm state`() {
        val sut = getSut()

        val fake = createPostHogFake()
        context.mockPackageInfo("1.0.0", 1)
        sut.install(fake)

        sut.onStart(ProcessLifecycleOwner.get())
        sut.onStart(ProcessLifecycleOwner.get())

        assertEquals("Application Opened", fake.event)
        assertEquals(true, fake.properties?.get("from_background"))

        sut.uninstall()
    }

    @Test
    fun `reinstall while the app is started does not capture app opened`() {
        // held strongly: the registry only keeps a weak reference to its owner
        val owner = mock<LifecycleOwner>()
        val lifecycle = LifecycleRegistry.createUnsafe(owner)
        val sut =
            PostHogLifecycleObserverIntegration(
                context,
                PostHogAndroidConfig(PROJECT_TOKEN),
                MainHandler(),
                lifecycle = lifecycle,
                packageInfoProvider = { null },
            )

        val fake = createPostHogFake()

        sut.install(fake)
        sut.uninstall()

        // e.g. optOut then optIn while the app is in the foreground: re-adding the observer
        // replays onStart, which isn't the app opening
        lifecycle.currentState = Lifecycle.State.RESUMED
        sut.install(fake)

        assertEquals(0, fake.captures)

        sut.uninstall()
        assertNotNull(owner)
    }

    @Test
    fun `reinstall while the app is in the background marks it as backgrounded`() {
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val sut = getSut()
        val fake = createPostHogFake()

        sut.install(fake)
        sut.uninstall()
        // e.g. optIn while backgrounded: the app went to the background while uninstalled
        PostHogSessionManager.setAppInBackground(false)
        sut.install(fake)

        PostHogSessionManager.startSession()
        fakeDateProvider.currentTimeMs = baseTime + 1000L * 60 * 31

        // an idle session is cleared in the background rather than rotated
        assertNull(PostHogSessionManager.getActiveSessionId())

        sut.uninstall()
        PostHogSessionManager.setAppInBackground(false)
    }

    @Test
    fun `onStart captures app backgrounded`() {
        val sut = getSut()

        val fake = createPostHogFake()
        sut.install(fake)

        sut.onStart(ProcessLifecycleOwner.get())
        sut.onStop(ProcessLifecycleOwner.get())

        assertEquals("Application Backgrounded", fake.event)

        sut.uninstall()
    }

    @Test
    fun `onStop flushes the event queue`() {
        val sut = getSut()
        val fake = createPostHogFake()
        sut.install(fake)

        sut.onStart(ProcessLifecycleOwner.get())
        sut.onStop(ProcessLifecycleOwner.get())

        assertEquals(1, fake.flushes)

        sut.uninstall()
    }

    @Test
    fun `onStart requests the remote config again if it hasn't loaded`() {
        val sut = getSut()
        val fake = createPostHogFake()
        sut.install(fake)

        sut.onStart(ProcessLifecycleOwner.get())

        assertEquals(1, fake.remoteConfigReloads)

        sut.uninstall()
    }

    @Test
    fun `onStop flushes even when captureApplicationLifecycleEvents is disabled`() {
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                captureApplicationLifecycleEvents = false
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        sut.onStart(ProcessLifecycleOwner.get())
        sut.onStop(ProcessLifecycleOwner.get())

        assertEquals(1, fake.flushes)

        sut.uninstall()
    }

    @Test
    fun `onStart rotates session when session exceeds 24 hours`() {
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = fakeDateProvider
                captureApplicationLifecycleEvents = false
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        PostHogSessionManager.startSession()
        val firstSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(firstSessionId)

        sut.onStart(ProcessLifecycleOwner.get())

        val twentyFourHoursMs = 1000L * 60 * 60 * 24
        val oneMinuteMs = 1000L * 60

        // Advance past the 24h cap and cycle through bg→fg. onStop's wasExpired branch
        // ends the session; the next onStart calls startSession on the cleared manager,
        // which mints a fresh id.
        fakeDateProvider.currentTimeMs = baseTime + twentyFourHoursMs + oneMinuteMs
        sut.onStop(ProcessLifecycleOwner.get())
        sut.onStart(ProcessLifecycleOwner.get())

        val secondSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(secondSessionId)
        assertNotEquals(firstSessionId, secondSessionId)

        sut.uninstall()
    }

    @Test
    fun `onStop ends session and stops replay synchronously when 24h expired`() {
        // Replay restart on the next onStart is now driven by the manager's listener
        // (covered in PostHogReplayIntegrationTest); here we verify only the synchronous
        // teardown that has to happen before the process suspends.
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val replayHandler = FakeReplayHandler()
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = fakeDateProvider
                captureApplicationLifecycleEvents = false
                addIntegration(replayHandler)
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        PostHogSessionManager.startSession()
        val firstSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(firstSessionId)

        sut.onStart(ProcessLifecycleOwner.get())

        val twentyFourHoursMs = 1000L * 60 * 60 * 24
        val oneMinuteMs = 1000L * 60
        fakeDateProvider.currentTimeMs = baseTime + twentyFourHoursMs + oneMinuteMs
        sut.onStop(ProcessLifecycleOwner.get())

        // an SDK-internal stop: the public stop would clear the app's wish for replay
        assertEquals(0, fake.stopSessionReplayCalls)
        assertEquals(1, replayHandler.stopCalls)
        // Session was ended; the next onStart will create a fresh one.
        assertNull(PostHogSessionManager.getActiveSessionId())

        sut.uninstall()
    }

    @Test
    fun `onStart creates a fresh session after a 24h-expired onStop`() {
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = fakeDateProvider
                captureApplicationLifecycleEvents = false
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        PostHogSessionManager.startSession()
        val firstSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(firstSessionId)
        sut.onStart(ProcessLifecycleOwner.get())

        val twentyFourHoursMs = 1000L * 60 * 60 * 24
        val oneMinuteMs = 1000L * 60
        fakeDateProvider.currentTimeMs = baseTime + twentyFourHoursMs + oneMinuteMs
        sut.onStop(ProcessLifecycleOwner.get())
        sut.onStart(ProcessLifecycleOwner.get())

        val secondSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(secondSessionId)
        assertNotEquals(firstSessionId, secondSessionId)

        sut.uninstall()
    }

    @Test
    fun `onStart does not rotate session when session is under 24 hours`() {
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = fakeDateProvider
                captureApplicationLifecycleEvents = false
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        PostHogSessionManager.startSession()
        val firstSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(firstSessionId)

        sut.onStart(ProcessLifecycleOwner.get())

        val fiveMinutesMs = 1000L * 60 * 5
        fakeDateProvider.currentTimeMs = baseTime + fiveMinutesMs

        sut.onStop(ProcessLifecycleOwner.get())
        sut.onStart(ProcessLifecycleOwner.get())

        val secondSessionId = PostHogSessionManager.getActiveSessionId()
        assertEquals(firstSessionId, secondSessionId)

        sut.uninstall()
    }

    @Test
    fun `onStop touches the session before flipping the bg flag`() {
        // Without the touch in onStop, the activity timestamp would still point at session
        // start. After bg+30min the getter would clear the session even though the user just
        // backgrounded the app a few minutes ago.
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = fakeDateProvider
                captureApplicationLifecycleEvents = false
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(sessionId)

        sut.onStart(ProcessLifecycleOwner.get())

        // Sit foregrounded for 25 min with no activity (under the 30-min idle threshold).
        val twentyFiveMinutesMs = 1000L * 60 * 25
        fakeDateProvider.currentTimeMs = baseTime + twentyFiveMinutesMs

        // Backgrounding — onStop must touch before flipping the bg flag.
        sut.onStop(ProcessLifecycleOwner.get())

        // 35 min total: 10 min since the onStop touch, well under the 30-min idle threshold.
        // The getter under bg=true should preserve the session (clears only if idle is reached).
        fakeDateProvider.currentTimeMs = baseTime + (1000L * 60 * 35)
        assertEquals(sessionId, PostHogSessionManager.getActiveSessionId())

        sut.uninstall()
    }

    @Test
    fun `onStart does not rotate session when React Native even if session exceeds 24 hours`() {
        PostHogSessionManager.isReactNative = true
        val baseTime = System.currentTimeMillis()
        val fakeDateProvider = FakeDateProviderForTest(baseTime)
        PostHogSessionManager.setDateProvider(fakeDateProvider)
        val config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = fakeDateProvider
                captureApplicationLifecycleEvents = false
            }
        val mainHandler = MainHandler()
        val sut = PostHogLifecycleObserverIntegration(context, config, mainHandler, lifecycle = fakeLifecycle)
        val fake = createPostHogFake()
        sut.install(fake)

        // RN owns its session id; the SDK must not rotate it even past the 24h cap.
        val sessionId = java.util.UUID.randomUUID()
        PostHogSessionManager.setSessionId(sessionId)

        sut.onStart(ProcessLifecycleOwner.get())

        val twentyFourHoursMs = 1000L * 60 * 60 * 24
        val oneMinuteMs = 1000L * 60
        fakeDateProvider.currentTimeMs = baseTime + twentyFourHoursMs + oneMinuteMs

        sut.onStop(ProcessLifecycleOwner.get())
        sut.onStart(ProcessLifecycleOwner.get())

        assertEquals(sessionId, PostHogSessionManager.getActiveSessionId())

        sut.uninstall()
    }

    private class FakeDateProviderForTest(initialTimeMs: Long = System.currentTimeMillis()) : PostHogDateProvider {
        var currentTimeMs: Long = initialTimeMs

        override fun currentDate(): Date = Date(currentTimeMs)

        override fun addSecondsToCurrentDate(seconds: Int): Date {
            val cal = Calendar.getInstance()
            cal.timeInMillis = currentTimeMs
            cal.add(Calendar.SECOND, seconds)
            return cal.time
        }

        override fun currentTimeMillis(): Long = currentTimeMs

        override fun nanoTime(): Long = System.nanoTime()
    }

    private class FakeReplayHandler : PostHogIntegration, PostHogSessionReplayHandler {
        var stopCalls = 0

        override fun start(resumeCurrent: Boolean) {}

        override fun stop() {
            stopCalls++
        }

        override fun isActive(): Boolean = false

        override fun debugProperties(): Map<String, Any> = emptyMap()

        override fun onEvent(
            event: String,
            properties: Map<String, Any>?,
        ) {}

        override fun onSessionIdChanged() {}
    }
}
