package com.posthog.internal

import com.posthog.PROJECT_TOKEN
import com.posthog.PostHogBootstrapConfig
import com.posthog.PostHogConfig
import com.posthog.PostHogFeatureFlagsCallback
import com.posthog.PostHogFeatureFlagsLoaded
import com.posthog.TestHttpServers
import com.posthog.awaitExecution
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.ERROR_TRACKING
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS_PAYLOAD
import com.posthog.internal.PostHogPreferences.Companion.FLAGS
import com.posthog.internal.PostHogPreferences.Companion.PUSH
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogPreferences.Companion.SURVEYS
import com.posthog.shutdownAndAwaitTermination
import com.posthog.unGzip
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogRemoteConfigTest {
    @get:Rule
    val servers = TestHttpServers()

    private fun mockHttp(
        total: Int = 1,
        response: MockResponse = MockResponse().setBody(""),
    ) = servers.mockHttp(total, response)

    private val clients = mutableListOf<PostHogRemoteConfig>()
    private val extraExecutors = mutableListOf<java.util.concurrent.ExecutorService>()
    private val responseGates = mutableListOf<CountDownLatch>()

    @AfterTest
    fun cleanup() {
        responseGates.forEach { it.countDown() }
        extraExecutors.forEach { it.shutdownAndAwaitTermination() }
        executor.shutdownAndAwaitTermination()
        clients.forEach { it.clear() }
    }

    private fun gatedFlagsServer(release: CountDownLatch) =
        servers.create().apply {
            responseGates.add(release)
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (!release.await(5, TimeUnit.SECONDS)) return MockResponse().setResponseCode(500)
                        return MockResponse().setBody(responseFlagsApi)
                    }
                }
            start()
        }

    private val executor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("Test"))

    private val file = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json")
    private val responseFlagsApi = file.readText()
    private val preferences = PostHogMemoryPreferences()

    private var config: PostHogConfig? = null

    private fun getSut(
        host: String,
        networkStatus: PostHogNetworkStatus? = null,
        surveys: Boolean = false,
        bootstrap: PostHogBootstrapConfig? = null,
        onRemoteConfigLoaded: PostHogOnRemoteConfigLoaded? = null,
        cachePreferences: PostHogPreferences = preferences,
        featureFlagCalledProvider: PostHogFeatureFlagCalledProvider = PostHogFeatureFlagCalledProvider { _, _ -> },
    ): PostHogRemoteConfig {
        config =
            PostHogConfig(PROJECT_TOKEN, host).apply {
                this.networkStatus = networkStatus
                this.surveys = surveys
                this.bootstrap = bootstrap
                this.cachePreferences = cachePreferences
            }
        val api = PostHogApi(config!!)
        return PostHogRemoteConfig(
            config!!,
            api,
            executor = executor,
            defaultPersonPropertiesProvider = { emptyMap() },
            featureFlagCalledProvider = featureFlagCalledProvider,
            onRemoteConfigLoaded = onRemoteConfigLoaded,
        ).also { clients.add(it) }
    }

    @BeforeTest
    fun `set up`() {
        preferences.clear()
        // isReactNative is a process-global flag on the PostHogSessionManager singleton; reset it so a
        // test in another suite that sets it true can't leak into these (e.g. flip getEventTriggers to null).
        PostHogSessionManager.isReactNative = false
    }

    // Delegates to an in-memory store but parks the reader inside getValue(ERROR_TRACKING), standing in
    // for a slow disk read of the cached /config while a flags load re-arms it. ERROR_TRACKING is read
    // only on the flags-load re-arm path, so parking on it isolates that critical section (SESSION_REPLAY
    // is also read by the preload path, which would entangle the test).
    private class BlockingPreferences(private val delegate: PostHogPreferences) : PostHogPreferences {
        // Armed only after construction, so the init-block preload reads pass through and only the
        // flags-load re-arm read is parked.
        @Volatile
        var armed = false
        val enteredRead = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun getValue(
            key: String,
            defaultValue: Any?,
        ): Any? {
            if (armed && key == ERROR_TRACKING) {
                enteredRead.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return delegate.getValue(key, defaultValue)
        }

        override fun setValue(
            key: String,
            value: Any,
        ) = delegate.setValue(key, value)

        override fun clear(except: List<String>) = delegate.clear(except)

        override fun remove(key: String) = delegate.remove(key)

        override fun getAll(): Map<String, Any> = delegate.getAll()
    }

    @Test
    fun `clear does not block on the feature flags lock while a flags load reads cached config`() {
        // A flags reload re-arms session replay from the cached /config. Reading that cache can hit
        // disk, and it must not happen while holding featureFlagsLock, or a concurrent reset()/clear()
        // on the main thread blocks acquiring the lock and ANRs.
        val delegate = PostHogMemoryPreferences()
        delegate.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to true))
        val blockingPreferences = BlockingPreferences(delegate)

        val flags = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val http = mockHttp(response = MockResponse().setBody(flags))
        val sut = getSut(host = http.url("/").toString(), cachePreferences = blockingPreferences)

        // Arm only now, so the init-block preloads completed above without parking.
        blockingPreferences.armed = true

        // Kick off a flags load; it parks in the cached-config read on the executor thread.
        sut.loadFeatureFlags("distinct", anonymousId = "anon", groups = emptyMap())
        assertTrue(
            blockingPreferences.enteredRead.await(5, TimeUnit.SECONDS),
            "the flags load should reach the cached error tracking read",
        )

        // While the load is parked in that read, clear() must complete without blocking on the lock.
        val cleared = CountDownLatch(1)
        Thread {
            sut.clear()
            cleared.countDown()
        }.apply { isDaemon = true }.start()

        val completedWhileParked = cleared.await(2, TimeUnit.SECONDS)
        blockingPreferences.release.countDown()

        assertTrue(
            completedWhileParked,
            "clear() blocked on featureFlagsLock held across the cached-config disk read",
        )
    }

    private class ReadRecordingPreferences(
        private val delegate: PostHogPreferences = PostHogMemoryPreferences(),
    ) : PostHogPreferences by delegate {
        val readKeys = CopyOnWriteArrayList<String>()

        override fun getValue(
            key: String,
            defaultValue: Any?,
        ): Any? {
            readKeys.add(key)
            return delegate.getValue(key, defaultValue)
        }
    }

    @Test
    fun `cached replay config without a linked flag does not read flag details at setup`() {
        val prefs = ReadRecordingPreferences()
        prefs.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))
        prefs.setValue(FLAGS, mapOf("checkout" to mapOf("key" to "checkout", "enabled" to true)))

        val sut = getSut(host = "http://localhost/", cachePreferences = prefs)

        assertFalse(FLAGS in prefs.readKeys)
        assertFalse(FEATURE_FLAGS in prefs.readKeys)
        assertTrue(sut.isSessionReplayFlagActive())
    }

    @Test
    fun `cached failed linked flag keeps replay inactive at setup`() {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "replay-flag"))
        preferences.setValue(FEATURE_FLAGS, mapOf("replay-flag" to true))
        preferences.setValue(FLAGS, mapOf("replay-flag" to mapOf("key" to "replay-flag", "enabled" to false, "failed" to true)))

        val sut = getSut(host = "http://localhost/")

        assertFalse(sut.isSessionReplayFlagActive())
    }

    @Test
    fun `re-arms session replay after reset on a flags reload`() {
        // /config cached the recording config; production /flags omits it.
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

        val withoutRecording = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val http = mockHttp(response = MockResponse().setBody(withoutRecording))
        http.enqueue(MockResponse().setBody(withoutRecording))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        val firstLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { firstLatch.countDown() },
        )
        assertTrue(firstLatch.await(5, TimeUnit.SECONDS), "first flags load should complete")
        assertTrue(sut.isSessionReplayFlagActive())

        // reset() zeroes the in-memory flag but keeps the cached config.
        sut.clear()
        assertFalse(sut.isSessionReplayFlagActive())

        val secondLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { secondLatch.countDown() },
        )
        assertTrue(secondLatch.await(5, TimeUnit.SECONDS), "second flags load should complete")

        // Must re-arm from the cached config, not stay clobbered to false.
        assertTrue(sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `hasRemoteConfigFetched flips true on a flags reload and resets on clear`() {
        val response = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        val sut = getSut(host = http.url("/").toString())

        assertFalse(sut.hasRemoteConfigFetched())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // The flags path also resolves the remote config for the current identity.
        assertTrue(sut.hasRemoteConfigFetched())

        // reset()/clear() re-arms the gate for the next identity.
        sut.clear()
        assertFalse(sut.hasRemoteConfigFetched())

        http.shutdown()
    }

    @Test
    fun `hasRemoteConfigFetched flips true on a remote config load`() {
        val response = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        val sut = getSut(host = http.url("/").toString())

        assertFalse(sut.hasRemoteConfigFetched())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertTrue(sut.hasRemoteConfigFetched())

        sut.clear()
        assertFalse(sut.hasRemoteConfigFetched())

        http.shutdown()
    }

    @Test
    fun `offline remote config load still notifies without marking fetched`() {
        // Offline -> loadRemoteConfig short-circuits, but it must still fire the callback so the
        // replay integration can fall back to the cached flag instead of buffering forever. The
        // attempt resolved no live config, so hasRemoteConfigFetched stays false to distinguish it.
        val offline =
            object : PostHogNetworkStatus {
                override fun isConnected(): Boolean = false
            }
        val notified = CountDownLatch(1)
        val sut = getSut(host = "http://localhost", networkStatus = offline, onRemoteConfigLoaded = { notified.countDown() })

        assertFalse(sut.hasRemoteConfigFetched())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        assertTrue(notified.await(5, TimeUnit.SECONDS), "offline load should still notify")
        assertFalse(sut.hasRemoteConfigFetched())

        sut.clear()
    }

    @Test
    fun `quota-limited flags reload resolves the config and notifies`() {
        // A quota-limited first /flags re-arms replay from the cached config, so it must resolve the
        // gate (mark fetched + notify) instead of leaving the buffer-and-decide gate stuck.
        val quotaLimited = File("src/test/resources/json/basic-flags-quota-limited.json").readText()
        val http = mockHttp(response = MockResponse().setBody(quotaLimited))
        val notified = CountDownLatch(1)
        val sut = getSut(host = http.url("/").toString(), onRemoteConfigLoaded = { notified.countDown() })

        assertFalse(sut.hasRemoteConfigFetched())

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())

        assertTrue(notified.await(5, TimeUnit.SECONDS), "quota-limited load should still notify")
        assertTrue(sut.hasRemoteConfigFetched())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `failure notify does not re-fire on an offline reload after a successful load`() {
        val response = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        var online = true
        val networkStatus =
            object : PostHogNetworkStatus {
                override fun isConnected(): Boolean = online
            }
        val notifyCount = AtomicInteger(0)
        val sut =
            getSut(
                host = http.url("/").toString(),
                networkStatus = networkStatus,
                onRemoteConfigLoaded = { notifyCount.incrementAndGet() },
            )

        val firstLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { firstLatch.countDown() },
        )
        assertTrue(firstLatch.await(5, TimeUnit.SECONDS), "first flags load should complete")
        assertTrue(sut.hasRemoteConfigFetched())
        assertEquals(1, notifyCount.get())

        // Offline reload after a successful resolve: the failure notify is gated on
        // !hasRemoteConfigFetched, so it must not fire a second (spurious) resolution.
        online = false
        val secondLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { secondLatch.countDown() },
        )
        assertTrue(secondLatch.await(5, TimeUnit.SECONDS), "second (offline) flags load should complete")

        assertEquals(1, notifyCount.get())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `config success with a failing nested flags call notifies once and stays fetched`() {
        // /config succeeds (hasFeatureFlags=true) and nests a /flags call with
        // notifyRemoteConfigLoaded=false; that nested call fails (empty body). The nested failure must
        // NOT fire a second (spurious) failure notify — /config already resolved the config.
        val remoteConfigResponse = File("src/test/resources/json/basic-remote-config.json").readText()
        val http = mockHttp(response = MockResponse().setBody(remoteConfigResponse))
        http.enqueue(MockResponse().setBody(""))
        val notifyCount = AtomicInteger(0)
        val sut = getSut(host = http.url("/").toString(), onRemoteConfigLoaded = { notifyCount.incrementAndGet() })

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        // /config resolved the config; the nested flags failure must not have re-fired the callback.
        assertTrue(sut.hasRemoteConfigFetched())
        assertEquals(1, notifyCount.get())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `re-arms session replay on a quota-limited flags reload`() {
        // Project config lives in /config (cached); a flags reload that is quota-limited for
        // feature_flags must still re-arm replay instead of leaving it disabled until app restart.
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

        val quotaLimited = File("src/test/resources/json/basic-flags-quota-limited.json").readText()
        val http = mockHttp(response = MockResponse().setBody(quotaLimited))
        val sut = getSut(host = http.url("/").toString())

        // reset() zeroes the in-memory flag but keeps the cached config.
        sut.clear()
        assertFalse(sut.isSessionReplayFlagActive())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // Re-armed from the cached config despite the flag quota limit.
        assertTrue(sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `re-arms error tracking and capture performance on a quota-limited flags reload`() {
        // Error tracking comes from /config (cached) and is zeroed by clear(), so a flags reload that
        // is quota-limited for feature_flags must still re-arm it; capture performance stays enabled
        // across clear() and must remain untouched.
        preferences.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to true))
        preferences.setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))

        val quotaLimited = File("src/test/resources/json/basic-flags-quota-limited.json").readText()
        val http = mockHttp(response = MockResponse().setBody(quotaLimited))
        val sut = getSut(host = http.url("/").toString())
        config!!.errorTrackingConfig.autoCapture = true

        // reset() zeroes error tracking in memory and keeps capture performance; both stay cached.
        sut.clear()
        assertFalse(sut.isAutocaptureExceptionsEnabled())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // Error tracking re-armed from cache and capture performance kept despite the flag quota limit.
        assertTrue(sut.isAutocaptureExceptionsEnabled())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `re-arm on a flags reload restores consoleLogRecordingEnabled from the cached config`() {
        preferences.setValue(SESSION_REPLAY, mapOf("consoleLogRecordingEnabled" to true))

        // /flags omits sessionRecording, so the reload must re-arm from the cached config.
        val withoutRecording = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val http = mockHttp(response = MockResponse().setBody(withoutRecording))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        assertFalse(sut.isConsoleLogRecordingEnabled())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // Restored from cache, not left clobbered to false.
        assertTrue(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `flags reload without a cached recording config leaves replay inactive`() {
        val withoutRecording = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()

        val http = mockHttp(response = MockResponse().setBody(withoutRecording))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        assertFalse(sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `read session replay config from start`() {
        val flags = mapOf("endpoint" to "/b/")
        preferences.setValue(SESSION_REPLAY, flags)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isSessionReplayFlagActive())
        assertEquals("/b/", config?.snapshotEndpoint)

        sut.clear()
        http.shutdown()
    }

    // The linkedFlag config comes from /config (cached); a /flags reload re-evaluates it against the
    // new flags. Seed the cache, then load the flags fixture so reevaluate runs over those flags.
    private fun assertReplayActiveForLinkedFlag(
        cachedRecording: Map<String, Any?>,
        flagsFixture: String,
        expectedActive: Boolean,
    ) {
        preferences.setValue(SESSION_REPLAY, cachedRecording)

        val http = mockHttp(response = MockResponse().setBody(File(flagsFixture).readText()))
        val sut = getSut(host = http.url("/").toString())

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertEquals(expectedActive, sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `returns isSessionReplayFlagActive true if bool linked flag is enabled`() {
        assertReplayActiveForLinkedFlag(
            cachedRecording = mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"),
            flagsFixture = "src/test/resources/json/basic-flags-recording-bool-linked-enabled.json",
            expectedActive = true,
        )
    }

    @Test
    fun `returns isSessionReplayFlagActive false if bool linked flag is disabled`() {
        assertReplayActiveForLinkedFlag(
            cachedRecording = mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"),
            flagsFixture = "src/test/resources/json/basic-flags-recording-bool-linked-disabled.json",
            expectedActive = false,
        )
    }

    @Test
    fun `returns isSessionReplayFlagActive true if multi variant linked flag is a match`() {
        assertReplayActiveForLinkedFlag(
            cachedRecording =
                mapOf(
                    "endpoint" to "/b/",
                    "linkedFlag" to mapOf("flag" to "session-replay-flag", "variant" to "variant-1"),
                ),
            flagsFixture = "src/test/resources/json/basic-flags-recording-bool-linked-variant-match.json",
            expectedActive = true,
        )
    }

    @Test
    fun `returns isSessionReplayFlagActive false if multi variant linked flag is not a match`() {
        assertReplayActiveForLinkedFlag(
            cachedRecording =
                mapOf(
                    "endpoint" to "/b/",
                    "linkedFlag" to mapOf("flag" to "session-replay-flag", "variant" to "variant-1"),
                ),
            flagsFixture = "src/test/resources/json/basic-flags-recording-bool-linked-variant-not-match.json",
            expectedActive = false,
        )
    }

    @Test
    fun `re-arm on reset turns replay off when the new user is outside the linked-flag rollout`() {
        // /config cached a linkedFlag recording config; replay is gated on the flag per user.
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))

        // First user is in the rollout (flag true), second is outside it (flag false).
        val inRollout = File("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json").readText()
        val outOfRollout = File("src/test/resources/json/basic-flags-recording-bool-linked-disabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(inRollout))
        http.enqueue(MockResponse().setBody(outOfRollout))
        val sut = getSut(host = http.url("/").toString())

        val firstLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "user-in-rollout",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { firstLatch.countDown() },
        )
        assertTrue(firstLatch.await(5, TimeUnit.SECONDS), "first flags load should complete")
        assertTrue(sut.isSessionReplayFlagActive())

        sut.clear()

        val secondLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "user-outside-rollout",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { secondLatch.countDown() },
        )
        assertTrue(secondLatch.await(5, TimeUnit.SECONDS), "second flags load should complete")

        // Re-arm must re-evaluate the linked flag against the new user and stay OFF, not blindly true.
        assertFalse(sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    private fun linkedFlagSnapshotAfterFlagsLoad(flagsFixture: String): PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))

        val http = mockHttp(response = MockResponse().setBody(File(flagsFixture).readText()))
        val sut = getSut(host = http.url("/").toString())

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        val snapshot = sut.sessionReplayLinkedFlagSnapshot()

        sut.clear()
        http.shutdown()
        return snapshot
    }

    @Test
    fun `linked flag snapshot is configured but not activated while the linked flag is off`() {
        assertEquals(
            PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = true, activated = false),
            linkedFlagSnapshotAfterFlagsLoad("src/test/resources/json/basic-flags-recording-bool-linked-disabled.json"),
        )
    }

    @Test
    fun `linked flag snapshot is activated once the linked flag matches`() {
        assertEquals(
            PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = true, activated = true),
            linkedFlagSnapshotAfterFlagsLoad("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json"),
        )
    }

    @Test
    fun `linked flag snapshot is not configured when remote config has no linkedFlag`() {
        val response = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.sessionReplayLinkedFlagSnapshot().configured)

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `linked flag snapshot is preloaded from the cache and reset by a boolean sessionRecording`() {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))

        val disabled = File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(disabled))
        val sut = getSut(host = http.url("/").toString())

        assertEquals(
            PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = true, activated = false),
            sut.sessionReplayLinkedFlagSnapshot(),
        )

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertEquals(
            PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = false, activated = false),
            sut.sessionReplayLinkedFlagSnapshot(),
        )

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `linked flag snapshot is reset by clear`() {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))

        val enabled = File("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(enabled))
        val sut = getSut(host = http.url("/").toString())

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()
        assertTrue(sut.sessionReplayLinkedFlagSnapshot().activated)

        sut.clear()

        assertEquals(
            PostHogRemoteConfig.SessionReplayLinkedFlagSnapshot(configured = false, activated = false),
            sut.sessionReplayLinkedFlagSnapshot(),
        )

        http.shutdown()
    }

    @Test
    fun `re-arm survives the Gson round-trip for a variant linked flag`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(File("src/test/resources/json/basic-flags-recording-bool-linked-variant-match.json").readText()),
            )
        val sut = getSut(host = http.url("/").toString())

        // Mirror the on-disk cache: serialize then read back the way PostHogSharedPreferences does,
        // so the nested linkedFlag map goes through the real Gson round-trip the device hit.
        val serializer = config!!.serializer
        val original =
            mapOf(
                "endpoint" to "/b/",
                "linkedFlag" to mapOf("flag" to "session-replay-flag", "variant" to "variant-1"),
            )

        @Suppress("UNCHECKED_CAST")
        val roundTripped = serializer.deserializeString(serializer.serializeObject(original)!!) as Map<String, Any?>
        preferences.setValue(SESSION_REPLAY, roundTripped)

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // The variant linkedFlag must still match after the JSON round-trip.
        assertTrue(sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `returns session replay enabled after remote config API call`() {
        val file = File("src/test/resources/json/basic-remote-config-no-flags.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertTrue(sut.isSessionReplayFlagActive())
        assertEquals("/s/", config?.snapshotEndpoint)
        assertEquals(1, http.requestCount)

        sut.clear()
        http.shutdown()

        assertFalse(sut.isSessionReplayFlagActive())
    }

    @Test
    fun `explicit sessionRecording false from remote config evicts the cached recording config`() {
        // Stale cache from when the project had replay enabled.
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

        // basic-remote-config-features-disabled.json carries sessionRecording: false.
        val disabled = File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(disabled))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isSessionReplayFlagActive())
        // The cache must be evicted, otherwise a later reset()+reload could re-arm a disabled project.
        assertNull(preferences.getValue(SESSION_REPLAY))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `mobile_recordings quota limit disables replay until a later remote config drops it`() {
        val enabled = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
        val quotaLimited =
            enabled.replace(
                "\"hasFeatureFlags\": false,",
                "\"hasFeatureFlags\": false, \"quotaLimited\": [\"mobile_recordings\"],",
            )
        val http = mockHttp(response = MockResponse().setBody(quotaLimited))
        http.enqueue(MockResponse().setBody(enabled))
        val sut = getSut(host = http.url("/").toString())

        val latch = CountDownLatch(1)
        sut.loadRemoteConfig(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "quota limited remote config load should complete")

        assertFalse(sut.isSessionReplayFlagActive())
        assertNull(preferences.getValue(SESSION_REPLAY))

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertTrue(sut.isSessionReplayFlagActive())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `explicit errorTracking false from remote config caches the disabled stance`() {
        // Stale cache from when the project had autocapture enabled.
        preferences.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to true))

        // basic-remote-config-features-disabled.json carries errorTracking: false.
        val disabled = File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(disabled))
        val sut = getSut(host = http.url("/").toString())
        config!!.errorTrackingConfig.autoCapture = true

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isAutocaptureExceptionsEnabled())
        // Persist the disabled stance (not evict), so the next launch knows the project
        // disabled autocapture before /config lands and skips the default first-launch install.
        // Overwrites the stale enabled cache, so a later reset()+reload can't re-arm it.
        assertEquals(mapOf("autocaptureExceptions" to false), preferences.getValue(ERROR_TRACKING))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `the project's exception autocapture setting is unknown until a config is applied and survives clear`() {
        val first = getSut(host = "http://localhost")
        assertNull(first.autocaptureExceptionsSetting())

        preferences.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to true))
        val sut = getSut(host = "http://localhost")
        assertEquals(true, sut.autocaptureExceptionsSetting())

        // reset(): project config, so it stays while the in-memory autocapture flag waits for a reload
        sut.clear()
        assertEquals(true, sut.autocaptureExceptionsSetting())
    }

    @Test
    fun `a returning launch sees the cached disabled stance before its own config lands`() {
        val disabled = File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(disabled))
        val sut = getSut(host = http.url("/").toString())
        config!!.errorTrackingConfig.autoCapture = true
        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()
        sut.clear()

        // Fresh process over the same on-disk preferences.
        val next = getSut(host = http.url("/").toString())
        config!!.errorTrackingConfig.autoCapture = true
        assertTrue(next.hasCachedErrorTrackingConfig())
        assertFalse(next.isAutocaptureExceptionsEnabled())

        http.shutdown()
    }

    @Test
    fun `explicit capturePerformance false from remote config replaces the cached config`() {
        // Stale cache from when the project had network timing enabled.
        preferences.setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))

        // basic-remote-config-features-disabled.json carries capturePerformance: false.
        val disabled = File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()
        val http = mockHttp(response = MockResponse().setBody(disabled))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isCaptureNetworkTimingEnabled())
        // Must replace the cache, else a later relaunch or reload could re-arm a disabled project.
        assertEquals(false, preferences.getValue(CAPTURE_PERFORMANCE))

        sut.clear()
        http.shutdown()
    }

    private fun testFlagsCallback(pathname: String) {
        val file = File(pathname)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")
        var called = false
        var calledInternal = false

        val onFeatureFlags: PostHogFeatureFlagsCallback =
            PostHogFeatureFlagsCallback {
                called = true
            }

        val internalOnFeatureFlags = { _: Boolean ->
            calledInternal = true
        }

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            internalOnFeatureFlags = internalOnFeatureFlags,
            onFeatureFlags = onFeatureFlags,
        )

        executor.shutdownAndAwaitTermination()

        assertTrue(called)
        assertTrue(calledInternal)

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `on feature flag callbacks are called after remote config API call`() {
        testFlagsCallback("src/test/resources/json/basic-remote-config-no-flags.json")
    }

    @Test
    fun `on feature flag callbacks are called after flag API call`() {
        testFlagsCallback("src/test/resources/json/basic-remote-config.json")
    }

    @Test
    fun `setPersonPropertiesForFlags writes to preferences`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        val personProps =
            mapOf(
                "email" to "user@example.com",
                "plan" to "premium",
                "age" to 30,
            )

        sut.setPersonPropertiesForFlags(personProps)

        val cachedProps = preferences.getValue(PostHogPreferences.PERSON_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertEquals("user@example.com", cachedProps?.get("email"))
        assertEquals("premium", cachedProps?.get("plan"))
        assertEquals(30, cachedProps?.get("age"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `setGroupPropertiesForFlags writes to preferences`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        val orgProps = mapOf("plan" to "enterprise", "seats" to 50)
        val teamProps = mapOf("name" to "Engineering", "size" to 10)

        sut.setGroupPropertiesForFlags("organization", orgProps)
        sut.setGroupPropertiesForFlags("team", teamProps)

        val cachedProps = preferences.getValue(PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        val cachedOrgProps = cachedProps?.get("organization") as? Map<*, *>
        val cachedTeamProps = cachedProps?.get("team") as? Map<*, *>

        assertEquals("enterprise", cachedOrgProps?.get("plan"))
        assertEquals(50, cachedOrgProps?.get("seats"))
        assertEquals("Engineering", cachedTeamProps?.get("name"))
        assertEquals(10, cachedTeamProps?.get("size"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `resetPersonPropertiesForFlags removes from preferences`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.setPersonPropertiesForFlags(mapOf("email" to "user@example.com"))

        var cachedProps = preferences.getValue(PostHogPreferences.PERSON_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertEquals("user@example.com", cachedProps?.get("email"))

        sut.resetPersonPropertiesForFlags()

        cachedProps = preferences.getValue(PostHogPreferences.PERSON_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertTrue(cachedProps == null, "Person properties should be removed from preferences")

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `resetGroupPropertiesForFlags removes all groups from preferences`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.setGroupPropertiesForFlags("organization", mapOf("plan" to "enterprise"))
        sut.setGroupPropertiesForFlags("team", mapOf("name" to "Engineering"))

        var cachedProps = preferences.getValue(PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertTrue(cachedProps?.containsKey("organization") == true)
        assertTrue(cachedProps?.containsKey("team") == true)

        sut.resetGroupPropertiesForFlags()

        cachedProps = preferences.getValue(PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertTrue(cachedProps == null, "Group properties should be removed from preferences")

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `resetGroupPropertiesForFlags removes specific group from preferences`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.setGroupPropertiesForFlags("organization", mapOf("plan" to "enterprise"))
        sut.setGroupPropertiesForFlags("team", mapOf("name" to "Engineering"))

        sut.resetGroupPropertiesForFlags("organization")

        val cachedProps = preferences.getValue(PostHogPreferences.GROUP_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertFalse(cachedProps?.containsKey("organization") == true, "organization should be removed")
        assertTrue(cachedProps?.containsKey("team") == true, "team should remain")

        val teamProps = cachedProps?.get("team") as? Map<*, *>
        assertEquals("Engineering", teamProps?.get("name"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `pending reload is executed when loadFeatureFlags is called during in-flight request`() {
        // Use a multi-threaded executor to allow concurrent execution
        val multiThreadExecutor = Executors.newFixedThreadPool(2, PostHogThreadFactory("Test"))

        // Add delay to simulate network latency
        val http =
            mockHttp(
                total = 2,
                response =
                    MockResponse()
                        .setBody(responseFlagsApi)
                        .setBodyDelay(100, TimeUnit.MILLISECONDS),
            )
        val url = http.url("/")

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
            }
        val api = PostHogApi(localConfig)
        val sut = PostHogRemoteConfig(localConfig, api, executor = multiThreadExecutor, defaultPersonPropertiesProvider = { emptyMap() })

        val firstCallbackLatch = CountDownLatch(1)
        val secondCallbackLatch = CountDownLatch(1)

        val firstCallback =
            PostHogFeatureFlagsCallback {
                firstCallbackLatch.countDown()
            }

        val secondCallback =
            PostHogFeatureFlagsCallback {
                secondCallbackLatch.countDown()
            }

        // Start the first request
        sut.loadFeatureFlags(
            distinctId = "user1",
            anonymousId = null,
            groups = emptyMap(),
            onFeatureFlags = firstCallback,
        )

        // Give it a moment to start processing
        Thread.sleep(20)

        // Call loadFeatureFlags again while the first is in flight
        // This should queue a pending reload instead of being dropped
        sut.loadFeatureFlags(
            distinctId = "user2",
            anonymousId = "anonId123",
            groups = emptyMap(),
            onFeatureFlags = secondCallback,
        )

        // Wait for both callbacks to be called
        assertTrue(
            firstCallbackLatch.await(5, TimeUnit.SECONDS),
            "First callback should be called",
        )
        assertTrue(
            secondCallbackLatch.await(5, TimeUnit.SECONDS),
            "Second callback should be called (pending reload)",
        )

        // Both requests should have been made
        assertEquals(2, http.requestCount, "Both requests should have been made (original + pending)")

        multiThreadExecutor.shutdownAndAwaitTermination()
        sut.clear()
        http.shutdown()
    }

    @Test
    fun `pending reload contains correct parameters including anonymousId`() {
        val multiThreadExecutor = Executors.newFixedThreadPool(2, PostHogThreadFactory("Test")).also { extraExecutors.add(it) }
        val release = CountDownLatch(1)
        val http = gatedFlagsServer(release)
        val url = http.url("/")

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
            }
        val api = PostHogApi(localConfig)
        val sut = PostHogRemoteConfig(localConfig, api, executor = multiThreadExecutor, defaultPersonPropertiesProvider = { emptyMap() })

        val secondCallbackLatch = CountDownLatch(1)

        // Start the first request (simulating preload)
        sut.loadFeatureFlags(
            distinctId = "preload_user",
            anonymousId = null,
            groups = emptyMap(),
        )

        assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))

        // Call loadFeatureFlags with anonymousId (simulating identify() call)
        // This is the critical case - the anonymousId should NOT be dropped
        sut.loadFeatureFlags(
            distinctId = "identified_user",
            anonymousId = "anon_id_for_hash_key",
            groups = mapOf("company" to "posthog"),
            onFeatureFlags =
                PostHogFeatureFlagsCallback {
                    secondCallbackLatch.countDown()
                },
        )

        // The other worker has queued the pending reload while the first response is held.
        multiThreadExecutor.submit {}.get(5, TimeUnit.SECONDS)
        release.countDown()

        // Wait for the pending reload to complete
        assertTrue(
            secondCallbackLatch.await(5, TimeUnit.SECONDS),
            "Pending reload callback should be called",
        )

        assertEquals(2, http.requestCount, "Both requests should be made")

        val pending = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val body = PostHogSerializer(localConfig).deserialize<Map<String, Any>>(pending.body.unGzip().reader())
        assertEquals("identified_user", body["distinct_id"])
        assertEquals("anon_id_for_hash_key", body["\$anon_distinct_id"])
        assertEquals(mapOf("company" to "posthog"), body["groups"])

        multiThreadExecutor.shutdownAndAwaitTermination()
        sut.clear()
        http.shutdown()
    }

    // --- Error Tracking remote config tests ---

    @Test
    fun `remote config enables autocaptureExceptions when remote is enabled`() {
        val file = File("src/test/resources/json/basic-remote-config-features-enabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Enable local config
        config!!.errorTrackingConfig.autoCapture = true

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertTrue(sut.isAutocaptureExceptionsEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `remote config disables autocaptureExceptions when remote is disabled (boolean false)`() {
        val file = File("src/test/resources/json/basic-remote-config-features-disabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        config!!.errorTrackingConfig.autoCapture = true

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isAutocaptureExceptionsEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `autocaptureExceptions is disabled when remote is enabled but local is disabled`() {
        val file = File("src/test/resources/json/basic-remote-config-features-enabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Local config is disabled (default)
        config!!.errorTrackingConfig.autoCapture = false

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isAutocaptureExceptionsEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `autocaptureExceptions is disabled when both remote and local are disabled`() {
        val file = File("src/test/resources/json/basic-remote-config-features-disabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        config!!.errorTrackingConfig.autoCapture = false

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isAutocaptureExceptionsEnabled())

        sut.clear()
        http.shutdown()
    }

    // --- Console Log Recording remote config tests (from sessionRecording) ---

    @Test
    fun `remote config enables consoleLogRecordingEnabled from sessionRecording`() {
        val file = File("src/test/resources/json/basic-remote-config-no-flags.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertTrue(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `remote config disables consoleLogRecordingEnabled when sessionRecording is boolean false`() {
        val file = File("src/test/resources/json/basic-remote-config-features-disabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        http.shutdown()
    }

    // --- Capture Performance remote config tests ---

    @Test
    fun `remote config enables network timing when remote is enabled`() {
        val file = File("src/test/resources/json/basic-remote-config-features-enabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `remote config disables network timing when remote is disabled (boolean false)`() {
        val file = File("src/test/resources/json/basic-remote-config-features-disabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    // --- Cache preload tests ---

    @Test
    fun `preloads error tracking config from cache on start`() {
        val cachedConfig = mapOf("autocaptureExceptions" to true)
        preferences.setValue(ERROR_TRACKING, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
                errorTrackingConfig.autoCapture = true
            }
        val api = PostHogApi(localConfig)
        val sut = PostHogRemoteConfig(localConfig, api, executor = executor, defaultPersonPropertiesProvider = { emptyMap() })

        assertTrue(sut.isAutocaptureExceptionsEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `preloads consoleLogRecordingEnabled from session replay cache on start`() {
        val cachedConfig = mapOf("consoleLogRecordingEnabled" to true)
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `preloads capture performance config from cache on start`() {
        val cachedConfig = mapOf("network_timing" to true)
        preferences.setValue(CAPTURE_PERFORMANCE, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `clear keeps cached error tracking config so it can re-arm`() {
        val cachedConfig = mapOf("autocaptureExceptions" to true)
        preferences.setValue(ERROR_TRACKING, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
                errorTrackingConfig.autoCapture = true
            }
        val api = PostHogApi(localConfig)
        val sut = PostHogRemoteConfig(localConfig, api, executor = executor, defaultPersonPropertiesProvider = { emptyMap() })

        assertTrue(sut.isAutocaptureExceptionsEnabled())

        sut.clear()

        // reset() zeroes the in-memory flag but keeps the project-level config so a reload can re-arm it.
        assertFalse(sut.isAutocaptureExceptionsEnabled())
        assertEquals(cachedConfig, preferences.getValue(ERROR_TRACKING))

        http.shutdown()
    }

    @Test
    fun `clear resets consoleLogRecordingEnabled`() {
        val cachedConfig = mapOf("consoleLogRecordingEnabled" to true)
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isConsoleLogRecordingEnabled())

        sut.clear()

        assertFalse(sut.isConsoleLogRecordingEnabled())

        http.shutdown()
    }

    @Test
    fun `clear keeps capture performance in memory and in cache`() {
        val cachedConfig = mapOf("network_timing" to true)
        preferences.setValue(CAPTURE_PERFORMANCE, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()

        // reset() keeps the project-level value in memory and in cache.
        assertTrue(sut.isCaptureNetworkTimingEnabled())
        assertEquals(cachedConfig, preferences.getValue(CAPTURE_PERFORMANCE))

        http.shutdown()
    }

    @Test
    fun `remote config caches error tracking config to disk`() {
        val file = File("src/test/resources/json/basic-remote-config-features-enabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        config!!.errorTrackingConfig.autoCapture = true

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        @Suppress("UNCHECKED_CAST")
        val cached = preferences.getValue(ERROR_TRACKING) as? Map<String, Any>
        assertEquals(true, cached?.get("autocaptureExceptions"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `remote config caches consoleLogRecordingEnabled via sessionRecording to disk`() {
        val file = File("src/test/resources/json/basic-remote-config-no-flags.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        @Suppress("UNCHECKED_CAST")
        val cached = preferences.getValue(SESSION_REPLAY) as? Map<String, Any>
        assertEquals(true, cached?.get("consoleLogRecordingEnabled"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `remote config caches capture performance config to disk`() {
        val file = File("src/test/resources/json/basic-remote-config-features-enabled.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        @Suppress("UNCHECKED_CAST")
        val cached = preferences.getValue(CAPTURE_PERFORMANCE) as? Map<String, Any>
        assertEquals(true, cached?.get("network_timing"))

        sut.clear()
        http.shutdown()
    }

    // --- Default values tests ---

    @Test
    fun `isAutocaptureExceptionsEnabled is false by default`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertFalse(sut.isAutocaptureExceptionsEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `isConsoleLogRecordingEnabled is true by default`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertTrue(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `isCaptureNetworkTimingEnabled is false by default`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertFalse(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    // --- Remote network timing value (capturePerformance) ---

    // A /config body; null leaves the capturePerformance key out, any other value is inlined as raw JSON.
    private fun configWithCapturePerformance(capturePerformance: String?): MockResponse {
        val field = if (capturePerformance == null) "" else "\"capturePerformance\": $capturePerformance,"
        return MockResponse().setBody("""{$field "hasFeatureFlags": false, "sessionRecording": false}""")
    }

    private fun networkTimingSut(vararg configs: MockResponse): PostHogRemoteConfig {
        val http = mockHttp(total = 0)
        configs.forEach { http.enqueue(it) }
        return getSut(host = http.url("/").toString())
    }

    private fun PostHogRemoteConfig.loadRemoteConfigAndWait() {
        loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.awaitExecution()
    }

    // A fresh instance over the same preferences, as after an app restart.
    private fun relaunch(): PostHogRemoteConfig = networkTimingSut()

    @Test
    fun `network timing - a boolean is used as is`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"), configWithCapturePerformance("false"))

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())
        assertEquals(true, preferences.getValue(CAPTURE_PERFORMANCE))

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
        assertEquals(false, preferences.getValue(CAPTURE_PERFORMANCE))
    }

    @Test
    fun `network timing - an object with network_timing false is off`() {
        val sut =
            networkTimingSut(
                configWithCapturePerformance("""{"network_timing": true}"""),
                configWithCapturePerformance("""{"network_timing": false}"""),
            )

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - an object without network_timing is off`() {
        val sut =
            networkTimingSut(
                configWithCapturePerformance("true"),
                configWithCapturePerformance("""{"web_vitals": true}"""),
            )

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - a missing key is off`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"), configWithCapturePerformance(null))

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - a null value is off`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"), configWithCapturePerformance("null"))

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
        assertNull(preferences.getValue(CAPTURE_PERFORMANCE))
    }

    @Test
    fun `network timing - a network_timing value of another type is off`() {
        val sut =
            networkTimingSut(
                configWithCapturePerformance("true"),
                configWithCapturePerformance("""{"network_timing": "true"}"""),
            )

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - a string or a number is off`() {
        val sut =
            networkTimingSut(
                configWithCapturePerformance("true"),
                configWithCapturePerformance("\"true\""),
                configWithCapturePerformance("true"),
                configWithCapturePerformance("1"),
            )

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
        assertNull(preferences.getValue(CAPTURE_PERFORMANCE))

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertFalse(sut.isCaptureNetworkTimingEnabled())
        assertNull(preferences.getValue(CAPTURE_PERFORMANCE))
    }

    @Test
    fun `network timing - a flags response without the key does not change the value`() {
        val withoutCapturePerformance = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val sut =
            networkTimingSut(
                configWithCapturePerformance("true"),
                MockResponse().setBody(withoutCapturePerformance),
            )

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        assertTrue(sut.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - the value survives reset`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"))
        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()

        assertTrue(sut.isCaptureNetworkTimingEnabled())
        assertEquals(true, preferences.getValue(CAPTURE_PERFORMANCE))
    }

    @Test
    fun `network timing - the cached value survives reset and a relaunch`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"))
        sut.loadRemoteConfigAndWait()

        sut.clear()
        val next = relaunch()

        assertTrue(next.isCaptureNetworkTimingEnabled())
        assertEquals(true, preferences.getValue(CAPTURE_PERFORMANCE))
    }

    @Test
    fun `network timing - a cached on value applies at launch`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"))
        sut.loadRemoteConfigAndWait()

        val next = relaunch()

        assertTrue(next.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - an off value survives a relaunch`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"), configWithCapturePerformance("false"))
        sut.loadRemoteConfigAndWait()
        sut.loadRemoteConfigAndWait()

        val next = relaunch()

        assertFalse(next.isCaptureNetworkTimingEnabled())
        assertEquals(false, preferences.getValue(CAPTURE_PERFORMANCE))
    }

    @Test
    fun `network timing - a cached replay config without a capturePerformance value is off until the config loads`() {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/s/"))
        val sut = networkTimingSut(configWithCapturePerformance("""{"network_timing": true}"""))

        assertFalse(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())
    }

    @Test
    fun `network timing - no remote config loaded or cached is off until the config loads`() {
        val sut = networkTimingSut(configWithCapturePerformance("true"))

        assertFalse(sut.isCaptureNetworkTimingEnabled())

        sut.loadRemoteConfigAndWait()
        assertTrue(sut.isCaptureNetworkTimingEnabled())
    }

    // --- Flags-only path tests (loadFeatureFlags -> executeFeatureFlags) ---

    @Test
    fun `re-arms error tracking and capture performance from cached config after reset`() {
        // /config cached these; production /flags omits them, so the reload must re-arm error tracking
        // from cache and leave capture performance untouched.
        preferences.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to true))
        preferences.setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))

        val withoutConfig = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val http = mockHttp(response = MockResponse().setBody(withoutConfig))
        http.enqueue(MockResponse().setBody(withoutConfig))
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        config!!.errorTrackingConfig.autoCapture = true

        // Preloaded from cache at construction.
        assertTrue(sut.isAutocaptureExceptionsEnabled())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        // reset() zeroes error tracking in memory and keeps capture performance; both stay cached.
        sut.clear()
        assertFalse(sut.isAutocaptureExceptionsEnabled())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // Error tracking re-armed from cache and capture performance kept, not clobbered to false by /flags.
        assertTrue(sut.isAutocaptureExceptionsEnabled())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `flags reload with no cached error tracking or capture performance does not re-arm them`() {
        // Nothing cached, so a /flags reload after reset() leaves error tracking off (no cached config
        // to re-arm) and capture performance off (never mutated by /flags).
        val withoutConfig = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val http = mockHttp(response = MockResponse().setBody(withoutConfig))
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Local autocapture is on, so a true result could only come from the (absent) remote config.
        config!!.errorTrackingConfig.autoCapture = true

        // reset() zeroes error tracking; capture performance is off by default with nothing cached.
        sut.clear()
        assertFalse(sut.isAutocaptureExceptionsEnabled())
        assertFalse(sut.isCaptureNetworkTimingEnabled())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // Still off: nothing cached to re-arm error tracking, and /flags never touches capture performance.
        assertFalse(sut.isAutocaptureExceptionsEnabled())
        assertFalse(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `flags reload does not read cached capture performance or mutate network timing`() {
        val delegate = PostHogMemoryPreferences()
        delegate.setValue(CAPTURE_PERFORMANCE, true)
        val capturePerformanceReads = AtomicInteger(0)
        val countingPreferences =
            object : PostHogPreferences {
                override fun getValue(
                    key: String,
                    defaultValue: Any?,
                ): Any? {
                    if (key == CAPTURE_PERFORMANCE) {
                        capturePerformanceReads.incrementAndGet()
                    }
                    return delegate.getValue(key, defaultValue)
                }

                override fun setValue(
                    key: String,
                    value: Any,
                ) = delegate.setValue(key, value)

                override fun clear(except: List<String>) = delegate.clear(except)

                override fun remove(key: String) = delegate.remove(key)

                override fun getAll(): Map<String, Any> = delegate.getAll()
            }

        val normalFlags = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val quotaLimitedFlags = File("src/test/resources/json/basic-flags-quota-limited.json").readText()
        val http = mockHttp(response = MockResponse().setBody(normalFlags))
        http.enqueue(MockResponse().setBody(quotaLimitedFlags))

        val sut = getSut(host = http.url("/").toString(), cachePreferences = countingPreferences)
        assertEquals(1, capturePerformanceReads.get(), "init should preload CAPTURE_PERFORMANCE once")
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        // Mutate cache after init to prove /flags neither reads nor re-evaluates CAPTURE_PERFORMANCE.
        delegate.setValue(CAPTURE_PERFORMANCE, false)
        capturePerformanceReads.set(0)
        sut.clear()

        val normalLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { normalLatch.countDown() },
        )
        assertTrue(normalLatch.await(5, TimeUnit.SECONDS), "normal flags load should complete")
        assertEquals(0, capturePerformanceReads.get())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        val quotaLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify_2",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { quotaLatch.countDown() },
        )
        assertTrue(quotaLatch.await(5, TimeUnit.SECONDS), "quota-limited flags load should complete")
        assertEquals(0, capturePerformanceReads.get())
        assertTrue(sut.isCaptureNetworkTimingEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `surveys survive reset and stay in memory and cache`() {
        preferences.setValue(
            SURVEYS,
            listOf(
                mapOf(
                    "id" to "s1",
                    "name" to "Test Survey",
                    "type" to "popover",
                    "questions" to emptyList<Any>(),
                ),
            ),
        )

        val sut = getSut(host = "https://localhost", surveys = true)
        assertEquals("s1", sut.getSurveys()?.single()?.id)

        sut.clear()
        assertEquals("s1", sut.getSurveys()?.single()?.id)
        assertNotNull(preferences.getValue(SURVEYS))
    }

    @Test
    fun `surveys loaded from remote config survive reset`() {
        val file = File("src/test/resources/json/basic-remote-config-with-surveys.json")
        val http = mockHttp(response = MockResponse().setBody(file.readText()))
        val sut = getSut(host = http.url("/").toString(), surveys = true)

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertEquals("s1", sut.getSurveys()?.single()?.id)
        assertNotNull(preferences.getValue(SURVEYS))

        sut.clear()
        assertEquals("s1", sut.getSurveys()?.single()?.id)
        assertNotNull(preferences.getValue(SURVEYS))

        http.shutdown()
    }

    @Test
    fun `onRemoteConfigLoaded fires via flags-only path`() {
        val file = File("src/test/resources/json/basic-flags-with-remote-config-features.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        var callbackCount = 0

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
            }
        val api = PostHogApi(localConfig)
        val sut =
            PostHogRemoteConfig(
                localConfig,
                api,
                executor = executor,
                defaultPersonPropertiesProvider = PostHogDefaultPersonPropertiesProvider { emptyMap() },
                onRemoteConfigLoaded = PostHogOnRemoteConfigLoaded { callbackCount++ },
            )

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertEquals(1, callbackCount)

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `onRemoteConfigLoaded fires exactly once via loadRemoteConfig with flags`() {
        // basic-remote-config.json has hasFeatureFlags=true, so loadRemoteConfig
        // will also call executeFeatureFlags with notifyRemoteConfigLoaded=false
        val remoteConfigFile = File("src/test/resources/json/basic-remote-config.json")
        val flagsFile = File("src/test/resources/json/basic-flags-with-remote-config-features.json")

        val http =
            mockHttp(
                total = 1,
                response =
                    MockResponse()
                        .setBody(remoteConfigFile.readText()),
            )
        // Second response for the flags call
        http.enqueue(
            MockResponse()
                .setBody(flagsFile.readText()),
        )
        val url = http.url("/")

        var callbackCount = 0

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
                preloadFeatureFlags = true
            }
        val api = PostHogApi(localConfig)
        val sut =
            PostHogRemoteConfig(
                localConfig,
                api,
                executor = executor,
                defaultPersonPropertiesProvider = PostHogDefaultPersonPropertiesProvider { emptyMap() },
                onRemoteConfigLoaded = PostHogOnRemoteConfigLoaded { callbackCount++ },
            )

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertEquals(2, http.requestCount)
        assertTrue(assertNotNull(http.takeRequest(5, TimeUnit.SECONDS)).path!!.contains("/config"))
        assertTrue(assertNotNull(http.takeRequest(5, TimeUnit.SECONDS)).path!!.startsWith("/flags"))
        assertEquals(mapOf("4535-funnel-bar-viz" to true), sut.getFeatureFlags())
        // Only the outer load notifies remote-config listeners.
        assertEquals(1, callbackCount)

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `loadRemoteConfig does not overwrite remote config values when executeFeatureFlags is called`() {
        // Remote config API says errorTracking enabled, capturePerformance enabled
        val remoteConfigFile = File("src/test/resources/json/basic-remote-config-features-enabled.json")
        val http =
            mockHttp(
                response =
                    MockResponse().setBody(
                        remoteConfigFile.readText().replace("\"hasFeatureFlags\": false", "\"hasFeatureFlags\": true"),
                    ),
            )
        http.enqueue(
            MockResponse().setBody(
                """{
            "featureFlags":{"conflicting-flag":true},
            "errorTracking":{"autocaptureExceptions":false},
            "capturePerformance":false,
            "sessionRecording":{"consoleLogRecordingEnabled":true}
        }""",
            ),
        )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        config!!.errorTrackingConfig.autoCapture = true

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertTrue(sut.isAutocaptureExceptionsEnabled())
        assertTrue(sut.isCaptureNetworkTimingEnabled())
        assertEquals(2, http.requestCount)
        assertEquals(mapOf("conflicting-flag" to true), sut.getFeatureFlags())
        // sessionRecording is boolean false in features-enabled.json
        assertFalse(sut.isConsoleLogRecordingEnabled())

        sut.clear()
        http.shutdown()
    }

    // --- Sample Rate tests ---

    @Test
    fun `simpleHash produces consistent positive values`() {
        val hash1 = simpleHash("test-session-id")
        val hash2 = simpleHash("test-session-id")
        assertEquals(hash1, hash2)
        assertTrue(hash1 >= 0)
    }

    @Test
    fun `simpleHash matches the web helper, including negative hashes`() {
        // java "abc".hashCode() == 96354
        assertEquals(96354L, simpleHash("abc"))
        // java "posthog".hashCode() == -391202912; js Math.abs of the int32 yields 391202912
        assertEquals(391202912L, simpleHash("posthog"))
    }

    @Test
    fun `sampling uses the hash bucket like the web helper`() {
        // java "session-1group-1".hashCode() == 365459561; 365459561 % 100 == 61
        assertFalse(sampleOnProperty("session-1group-1", 0.61))
        assertTrue(sampleOnProperty("session-1group-1", 0.62))
        assertTrue(sampleOnProperty("session-1group-1", 1.0))
        assertFalse(sampleOnProperty("session-1group-1", 0.0))
    }

    @Test
    fun `simpleHash produces different values for different inputs`() {
        val hash1 = simpleHash("session-1")
        val hash2 = simpleHash("session-2")
        assertTrue(hash1 != hash2)
    }

    @Test
    fun `sampleOnProperty returns true when rate is 1`() {
        assertTrue(sampleOnProperty("any-session-id", 1.0))
    }

    @Test
    fun `sampleOnProperty returns false when rate is 0`() {
        assertFalse(sampleOnProperty("any-session-id", 0.0))
    }

    @Test
    fun `sampleOnProperty is deterministic for same session id and rate`() {
        val result1 = sampleOnProperty("my-session", 0.5)
        val result2 = sampleOnProperty("my-session", 0.5)
        assertEquals(result1, result2)
    }

    @Test
    fun `makeSamplingDecision returns true when no sample rate is configured`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        // No sample rate set, should always return true
        assertTrue(sut.makeSamplingDecision("any-session-id"))
        assertNull(sut.getSessionRecordingSampleRate())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision returns true when sample rate is 1`() {
        // Cache a session recording config with sampleRate "1"
        val cachedConfig = mapOf("sampleRate" to "1")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertEquals(1.0, sut.getSessionRecordingSampleRate())
        assertTrue(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision returns false when sample rate is 0`() {
        val cachedConfig = mapOf("sampleRate" to "0")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertEquals(0.0, sut.getSessionRecordingSampleRate())
        assertFalse(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `processSessionRecordingConfig parses sampleRate as string from remote config`() {
        val file = File("src/test/resources/json/basic-remote-config-with-sample-rate.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertEquals(0.5, sut.getSessionRecordingSampleRate())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `processSessionRecordingConfig sets null sampleRate when not present`() {
        val file = File("src/test/resources/json/basic-remote-config-no-flags.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertNull(sut.getSessionRecordingSampleRate())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `preloads sampleRate from cache on start`() {
        val cachedConfig = mapOf("sampleRate" to "0.75")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertEquals(0.75, sut.getSessionRecordingSampleRate())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `preloads sampleRate from cache as number`() {
        // Some serializers may store numbers rather than strings in the cache
        val cachedConfig = mapOf("sampleRate" to 0.5)
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertEquals(0.5, sut.getSessionRecordingSampleRate())

        sut.clear()
        http.shutdown()
    }

    private val remoteConfigWithMasking = File("src/test/resources/json/basic-remote-config-with-masking.json").readText()

    private fun remoteConfigWithMasking(masking: String): String =
        File("src/test/resources/json/basic-remote-config-with-sample-rate.json").readText()
            .replace("\"masking\": null", "\"masking\": $masking")

    private fun PostHogRemoteConfig.loadRemoteConfigAndAwait() {
        val latch = CountDownLatch(1)
        loadRemoteConfig(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "remote config load should complete")
    }

    @Test
    fun `processSessionRecordingConfig parses masking mobile flags`() {
        val http = mockHttp(response = MockResponse().setBody(remoteConfigWithMasking))
        val sut = getSut(host = http.url("/").toString())

        assertFalse(sut.isSessionRecordingMaskAllTextEnabled())
        assertFalse(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.loadRemoteConfigAndAwait()

        assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
        assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `masking mobile false, missing, null, non-boolean or non-map keeps the getters false`() {
        val variants =
            listOf(
                """{"mobile": {"maskAllText": false, "maskAllImages": false}}""",
                """{"mobile": {}}""",
                """{"mobile": {"maskAllText": null, "maskAllImages": null}}""",
                """{"mobile": {"maskAllText": "true", "maskAllImages": 1}}""",
                """{"mobile": true}""",
                """{"mobile": null}""",
                """{}""",
                """"mobile"""",
                """null""",
            )
        val http = servers.create().apply { start() }
        variants.forEach {
            http.enqueue(MockResponse().setBody(remoteConfigWithMasking))
            http.enqueue(MockResponse().setBody(remoteConfigWithMasking(it)))
        }
        val sut = getSut(host = http.url("/").toString())

        variants.forEach { masking ->
            sut.loadRemoteConfigAndAwait()
            assertTrue(sut.isSessionRecordingMaskAllTextEnabled(), "masking on before $masking")

            sut.loadRemoteConfigAndAwait()
            assertFalse(sut.isSessionRecordingMaskAllTextEnabled(), "maskAllText for $masking")
            assertFalse(sut.isSessionRecordingMaskAllImagesEnabled(), "maskAllImages for $masking")
        }

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `web masking keys are ignored`() {
        val web = remoteConfigWithMasking("""{"maskAllInputs": true, "maskTextSelector": "*", "blockSelector": "img"}""")
        val http = mockHttp(response = MockResponse().setBody(web))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()

        assertFalse(sut.isSessionRecordingMaskAllTextEnabled())
        assertFalse(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `preloads masking mobile from cache on start`() {
        preferences.setValue(SESSION_REPLAY, mapOf("masking" to mapOf("mobile" to mapOf("maskAllText" to true))))
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))

        val sut = getSut(host = http.url("/").toString())

        assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
        assertFalse(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `masking from a live config is applied on the next launch`() {
        val http = mockHttp(response = MockResponse().setBody(remoteConfigWithMasking("""{"mobile": {"maskAllText": true}}""")))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()

        val nextLaunch = getSut(host = http.url("/").toString())
        assertTrue(nextLaunch.isSessionRecordingMaskAllTextEnabled())
        assertFalse(nextLaunch.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `sessionRecording false keeps masking getters latched and drops the cache for the next launch`() {
        val http = mockHttp(response = MockResponse().setBody(remoteConfigWithMasking))
        http.enqueue(MockResponse().setBody(File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()
        assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
        assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.loadRemoteConfigAndAwait()
        assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
        assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())
        assertNull(preferences.getValue(SESSION_REPLAY))

        val nextLaunch = getSut(host = http.url("/").toString())
        assertFalse(nextLaunch.isSessionRecordingMaskAllTextEnabled())
        assertFalse(nextLaunch.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `flags reload after sessionRecording false keeps the latched masks`() {
        val http = mockHttp(response = MockResponse().setBody(remoteConfigWithMasking))
        http.enqueue(MockResponse().setBody(File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()))
        http.enqueue(MockResponse().setBody(responseFlagsApi))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()
        sut.loadRemoteConfigAndAwait()
        val flagsLoaded = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { flagsLoaded.countDown() },
        )
        assertTrue(flagsLoaded.await(5, TimeUnit.SECONDS))

        assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
        assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `masking map after sessionRecording false replaces the latched masks`() {
        val http = mockHttp(response = MockResponse().setBody(remoteConfigWithMasking))
        http.enqueue(MockResponse().setBody(File("src/test/resources/json/basic-remote-config-features-disabled.json").readText()))
        http.enqueue(MockResponse().setBody(remoteConfigWithMasking("""{"mobile": {"maskAllText": false, "maskAllImages": true}}""")))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()
        sut.loadRemoteConfigAndAwait()
        sut.loadRemoteConfigAndAwait()

        assertFalse(sut.isSessionRecordingMaskAllTextEnabled())
        assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `masking survives clear`() {
        val http = mockHttp(response = MockResponse().setBody(remoteConfigWithMasking))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()
        sut.clear()

        assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
        assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())

        http.shutdown()
    }

    @Test
    fun `cold start sessionRecording false preserves remote masking until onRemoteConfigLoaded runs`() {
        assertRemoteMaskingPreservedUntilOnRemoteConfigLoaded(
            """{"hasFeatureFlags":true,"sessionRecording":false,"surveys":false}""",
        )
    }

    @Test
    fun `cold start mobile quota limit preserves remote masking until onRemoteConfigLoaded runs`() {
        assertRemoteMaskingPreservedUntilOnRemoteConfigLoaded(
            """{"hasFeatureFlags":true,"quotaLimited":["mobile_recordings"],"sessionRecording":{"endpoint":"/s/",""" +
                """"masking":{"mobile":{"maskAllText":true,"maskAllImages":true}}},"surveys":false}""",
        )
    }

    private fun assertRemoteMaskingPreservedUntilOnRemoteConfigLoaded(configBody: String) {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "endpoint" to "/s/",
                "masking" to mapOf("mobile" to mapOf("maskAllText" to true, "maskAllImages" to true)),
            ),
        )
        val flagsStarted = CountDownLatch(1)
        val releaseFlags = CountDownLatch(1)
        val onRemoteConfigCalled = CountDownLatch(1)
        val http =
            servers.create().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            return when {
                                request.path?.contains("/config") == true -> MockResponse().setBody(configBody)
                                request.path?.contains("/flags") == true -> {
                                    flagsStarted.countDown()
                                    releaseFlags.await(5, TimeUnit.SECONDS)
                                    MockResponse().setBody(responseFlagsApi)
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }
                start()
            }
        val sut =
            getSut(
                host = http.url("/").toString(),
                onRemoteConfigLoaded = PostHogOnRemoteConfigLoaded { onRemoteConfigCalled.countDown() },
            )
        try {
            assertTrue(sut.isSessionRecordingMaskAllTextEnabled())
            assertTrue(sut.isSessionRecordingMaskAllImagesEnabled())

            sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
            assertTrue(flagsStarted.await(5, TimeUnit.SECONDS))
            assertEquals(1L, onRemoteConfigCalled.count)

            val textMaskDuringFlags = sut.isSessionRecordingMaskAllTextEnabled()
            val imageMaskDuringFlags = sut.isSessionRecordingMaskAllImagesEnabled()

            releaseFlags.countDown()
            assertTrue(onRemoteConfigCalled.await(5, TimeUnit.SECONDS))

            assertTrue(textMaskDuringFlags, "text masking was cleared before onRemoteConfigLoaded stopped replay")
            assertTrue(imageMaskDuringFlags, "image masking was cleared before onRemoteConfigLoaded stopped replay")
        } finally {
            releaseFlags.countDown()
            sut.clear()
            http.shutdown()
        }
    }

    private fun remoteConfigWithNetworkPayloadCapture(networkPayloadCapture: String?): String {
        val field =
            if (networkPayloadCapture != null) {
                """"networkPayloadCapture": $networkPayloadCapture,"""
            } else {
                ""
            }
        return """{"hasFeatureFlags":false,"sessionRecording":{"endpoint":"/s/",$field""" +
            """"consoleLogRecordingEnabled":true},"surveys":false}"""
    }

    @Test
    fun `processSessionRecordingConfig parses networkPayloadCapture flags independently`() {
        val http =
            servers.create().apply {
                enqueue(
                    MockResponse().setBody(
                        remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true, "recordBody": false}"""),
                    ),
                )
                enqueue(
                    MockResponse().setBody(
                        remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": false, "recordBody": true}"""),
                    ),
                )
                enqueue(
                    MockResponse().setBody(
                        remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true, "recordBody": true}"""),
                    ),
                )
                start()
            }
        val sut = getSut(host = http.url("/").toString())

        assertFalse(sut.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(sut.isSessionRecordingNetworkBodyEnabled())

        sut.loadRemoteConfigAndAwait()
        assertTrue(sut.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(sut.isSessionRecordingNetworkBodyEnabled())

        sut.loadRemoteConfigAndAwait()
        assertFalse(sut.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(sut.isSessionRecordingNetworkBodyEnabled())

        sut.loadRemoteConfigAndAwait()
        assertTrue(sut.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(sut.isSessionRecordingNetworkBodyEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `network disable generations go up only when capture is turned off`() {
        fun remoteConfig(
            timing: Boolean,
            headers: Boolean,
            body: Boolean,
        ) = MockResponse().setBody(
            """{"hasFeatureFlags":false,"capturePerformance":{"network_timing":$timing},""" +
                """"sessionRecording":{"networkPayloadCapture":{"recordHeaders":$headers,"recordBody":$body}}}""",
        )
        val http = servers.create().apply { start() }
        val sut = getSut(host = http.url("/").toString())

        fun assertGenerations(
            response: MockResponse,
            headers: Long,
            body: Long,
        ) {
            http.enqueue(response)
            sut.loadRemoteConfigAndAwait()
            assertEquals(headers, sut.networkHeadersDisableGeneration)
            assertEquals(body, sut.networkBodyDisableGeneration)
        }

        assertGenerations(remoteConfig(timing = true, headers = true, body = true), headers = 0L, body = 0L)
        assertGenerations(remoteConfig(timing = true, headers = false, body = true), headers = 1L, body = 0L)
        assertGenerations(remoteConfig(timing = true, headers = false, body = false), headers = 1L, body = 1L)
        assertGenerations(remoteConfig(timing = true, headers = true, body = true), headers = 1L, body = 1L)
        assertGenerations(remoteConfig(timing = false, headers = true, body = true), headers = 2L, body = 2L)
        assertGenerations(remoteConfig(timing = false, headers = false, body = false), headers = 2L, body = 2L)

        sut.clear()
    }

    @Test
    fun `networkPayloadCapture false, missing, null, non-boolean or non-map resets getters to false`() {
        val bothEnabled = remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true, "recordBody": true}""")
        val variants =
            listOf(
                """{"recordHeaders": false, "recordBody": false}""",
                """{}""",
                """{"recordHeaders": null, "recordBody": null}""",
                """{"recordHeaders": "true", "recordBody": "true"}""",
                """{"recordHeaders": 1, "recordBody": 1.0}""",
                """{"recordHeaders": 0, "recordBody": 0}""",
                """{"recordHeaders": {"request": true, "response": true}, """ +
                    """"recordBody": {"request": true, "response": true}}""",
                """{"recordHeaders": ["application/json"], "recordBody": ["application/json"]}""",
                """null""",
                """true""",
                """false""",
                """"true"""",
                """1""",
                """["application/json"]""",
                null,
            )
        val http = servers.create().apply { start() }
        variants.forEach { variant ->
            http.enqueue(MockResponse().setBody(bothEnabled))
            http.enqueue(MockResponse().setBody(remoteConfigWithNetworkPayloadCapture(variant)))
        }
        http.enqueue(MockResponse().setBody(bothEnabled))
        http.enqueue(MockResponse().setBody(remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true}""")))
        http.enqueue(MockResponse().setBody(bothEnabled))
        http.enqueue(MockResponse().setBody(remoteConfigWithNetworkPayloadCapture("""{"recordBody": true}""")))

        val sut = getSut(host = http.url("/").toString())

        variants.forEach { variant ->
            sut.loadRemoteConfigAndAwait()
            assertTrue(sut.isSessionRecordingNetworkHeadersEnabled(), "headers on before $variant")
            assertTrue(sut.isSessionRecordingNetworkBodyEnabled(), "body on before $variant")

            sut.loadRemoteConfigAndAwait()
            assertFalse(sut.isSessionRecordingNetworkHeadersEnabled(), "recordHeaders for $variant")
            assertFalse(sut.isSessionRecordingNetworkBodyEnabled(), "recordBody for $variant")
        }

        sut.loadRemoteConfigAndAwait()
        sut.loadRemoteConfigAndAwait()
        assertTrue(sut.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(sut.isSessionRecordingNetworkBodyEnabled())

        sut.loadRemoteConfigAndAwait()
        sut.loadRemoteConfigAndAwait()
        assertFalse(sut.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(sut.isSessionRecordingNetworkBodyEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `sessionRecording false, true, null or mobile quota limit resets networkPayloadCapture to false`() {
        val bothEnabled = remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true, "recordBody": true}""")
        val disabledConfigs =
            listOf(
                """{"hasFeatureFlags":false,"sessionRecording":false,"surveys":false}""",
                """{"hasFeatureFlags":false,"sessionRecording":true,"surveys":false}""",
                """{"hasFeatureFlags":false,"sessionRecording":null,"surveys":false}""",
                """{"hasFeatureFlags":false,"surveys":false}""",
                """{"hasFeatureFlags":false,"quotaLimited":["mobile_recordings"],"sessionRecording":{"endpoint":"/s/",""" +
                    """"networkPayloadCapture":{"recordHeaders":true,"recordBody":true}},"surveys":false}""",
            )
        val http = servers.create().apply { start() }
        disabledConfigs.forEach { body ->
            http.enqueue(MockResponse().setBody(bothEnabled))
            http.enqueue(MockResponse().setBody(body))
        }

        val sut = getSut(host = http.url("/").toString())

        disabledConfigs.forEach { body ->
            sut.loadRemoteConfigAndAwait()
            assertTrue(sut.isSessionRecordingNetworkHeadersEnabled(), "headers on before $body")
            assertTrue(sut.isSessionRecordingNetworkBodyEnabled(), "body on before $body")

            sut.loadRemoteConfigAndAwait()
            assertFalse(sut.isSessionRecordingNetworkHeadersEnabled(), "headers reset for $body")
            assertFalse(sut.isSessionRecordingNetworkBodyEnabled(), "body reset for $body")
        }

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `non-object sessionRecording clears cached networkPayloadCapture before flags reload`() {
        val cases =
            listOf(
                "null" to """{"hasFeatureFlags":true,"sessionRecording":null,"surveys":false}""",
                "true" to """{"hasFeatureFlags":true,"sessionRecording":true,"surveys":false}""",
                "string" to """{"hasFeatureFlags":true,"sessionRecording":"invalid","surveys":false}""",
            )
        val flagsBody = """{"featureFlags":{"flag-a":true},"featureFlagPayloads":{},"errorsWhileComputingFlags":false}"""

        cases.forEach { (label, configBody) ->
            val prefs =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                    setValue(
                        SESSION_REPLAY,
                        mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                }
            val http =
                servers.create().apply {
                    dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                if (request.path?.contains("/config") == true) {
                                    MockResponse().setBody(configBody)
                                } else {
                                    MockResponse().setBody(flagsBody)
                                }
                        }
                    start()
                }
            val cfg =
                PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                    cachePreferences = prefs
                    preloadFeatureFlags = true
                }
            val remote =
                PostHogRemoteConfig(
                    cfg,
                    PostHogApi(cfg),
                    executor = executor,
                    defaultPersonPropertiesProvider = { emptyMap() },
                )
            assertTrue(remote.isSessionRecordingNetworkHeadersEnabled(), "preloaded headers for $label")
            assertTrue(remote.isSessionRecordingNetworkBodyEnabled(), "preloaded body for $label")

            remote.loadRemoteConfig("user-1", "anon-1", emptyMap())
            executor.awaitExecution()

            assertFalse(remote.isSessionRecordingNetworkHeadersEnabled(), "headers cleared for $label")
            assertFalse(remote.isSessionRecordingNetworkBodyEnabled(), "body cleared for $label")
            assertNull(prefs.getValue(SESSION_REPLAY), "cache cleared for $label")
            remote.clear()
            http.shutdown()
        }
    }

    @Test
    fun `non-object sessionRecording clears cached networkPayloadCapture across relaunch when hasFeatureFlags is false`() {
        val cases =
            listOf(
                "null" to """{"hasFeatureFlags":false,"sessionRecording":null,"surveys":false}""",
                "true" to """{"hasFeatureFlags":false,"sessionRecording":true,"surveys":false}""",
                "string" to """{"hasFeatureFlags":false,"sessionRecording":"invalid","surveys":false}""",
            )

        cases.forEach { (label, configBody) ->
            val prefs =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                    setValue(
                        SESSION_REPLAY,
                        mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                }
            val http = mockHttp(total = 2, response = MockResponse().setBody(configBody))
            val cfg1 = PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply { cachePreferences = prefs }
            val remote1 = PostHogRemoteConfig(cfg1, PostHogApi(cfg1), executor = executor, defaultPersonPropertiesProvider = { emptyMap() })
            remote1.loadRemoteConfig("user-1", "anon-1", emptyMap())
            executor.awaitExecution()
            assertFalse(remote1.isSessionRecordingNetworkHeadersEnabled(), "in-memory false for $label")

            val cfg2 = PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply { cachePreferences = prefs }
            val remote2 = PostHogRemoteConfig(cfg2, PostHogApi(cfg2), executor = executor, defaultPersonPropertiesProvider = { emptyMap() })
            assertFalse(remote2.isSessionRecordingNetworkHeadersEnabled(), "relaunch headers false for $label")
            assertFalse(remote2.isSessionRecordingNetworkBodyEnabled(), "relaunch body false for $label")
            remote1.clear()
            remote2.clear()
            http.shutdown()
        }
    }

    @Test
    fun `preloads networkPayloadCapture from cache on start`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to false)),
        )
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))

        val first = getSut(host = http.url("/").toString())
        assertTrue(first.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(first.isSessionRecordingNetworkBodyEnabled())

        preferences.setValue(
            SESSION_REPLAY,
            mapOf("networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to true)),
        )
        val second = getSut(host = http.url("/").toString())
        assertFalse(second.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(second.isSessionRecordingNetworkBodyEnabled())

        preferences.setValue(
            SESSION_REPLAY,
            mapOf("networkPayloadCapture" to mapOf("recordHeaders" to "true", "recordBody" to 1)),
        )
        val third = getSut(host = http.url("/").toString())
        assertFalse(third.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(third.isSessionRecordingNetworkBodyEnabled())

        first.clear()
        second.clear()
        third.clear()
        http.shutdown()
    }

    @Test
    fun `networkPayloadCapture from a live config persists for next launch and sessionRecording false clears it`() {
        val http =
            servers.create().apply {
                enqueue(
                    MockResponse().setBody(
                        remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true, "recordBody": true}"""),
                    ),
                )
                enqueue(
                    MockResponse().setBody(
                        """{"hasFeatureFlags":false,"sessionRecording":false,"surveys":false}""",
                    ),
                )
                start()
            }
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()

        val nextLaunch = getSut(host = http.url("/").toString())
        assertTrue(nextLaunch.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(nextLaunch.isSessionRecordingNetworkBodyEnabled())

        sut.loadRemoteConfigAndAwait()
        assertFalse(sut.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(sut.isSessionRecordingNetworkBodyEnabled())
        assertNull(preferences.getValue(SESSION_REPLAY))

        val afterDisableLaunch = getSut(host = http.url("/").toString())
        assertFalse(afterDisableLaunch.isSessionRecordingNetworkHeadersEnabled())
        assertFalse(afterDisableLaunch.isSessionRecordingNetworkBodyEnabled())

        sut.clear()
        nextLaunch.clear()
        afterDisableLaunch.clear()
        http.shutdown()
    }

    @Test
    fun `networkPayloadCapture survives clear and a subsequent flags reload`() {
        val bothEnabled = remoteConfigWithNetworkPayloadCapture("""{"recordHeaders": true, "recordBody": true}""")
        val flagsWithoutRecording = File("src/test/resources/json/basic-flags-no-session-recording.json").readText()
        val http =
            servers.create().apply {
                enqueue(MockResponse().setBody(bothEnabled))
                enqueue(MockResponse().setBody(flagsWithoutRecording))
                start()
            }
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfigAndAwait()
        assertTrue(sut.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(sut.isSessionRecordingNetworkBodyEnabled())

        sut.clear()
        assertTrue(sut.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(sut.isSessionRecordingNetworkBodyEnabled())

        val flagsLoaded = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { flagsLoaded.countDown() },
        )
        assertTrue(flagsLoaded.await(5, TimeUnit.SECONDS), "flags reload should complete")

        assertTrue(sut.isSessionRecordingNetworkHeadersEnabled())
        assertTrue(sut.isSessionRecordingNetworkBodyEnabled())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision uses local sample rate when set`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Set local sample rate to 0 (should never record)
        config!!.sampleRateProvider = { 0.0 }

        assertFalse(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision local sample rate takes precedence over remote`() {
        // Cache a remote sample rate of 1.0 (always record)
        val cachedConfig = mapOf("sampleRate" to "1")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Local overrides remote: set to 0 (never record)
        config!!.sampleRateProvider = { 0.0 }

        assertFalse(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision falls back to remote when local is null`() {
        // Cache a remote sample rate of 0 (never record)
        val cachedConfig = mapOf("sampleRate" to "0")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Local is null (default), so remote takes effect
        assertNull(config!!.sampleRateProvider)

        assertFalse(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision local sample rate 1 overrides remote 0`() {
        // Cache a remote sample rate of 0 (never record)
        val cachedConfig = mapOf("sampleRate" to "0")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Local overrides remote: set to 1 (always record)
        config!!.sampleRateProvider = { 1.0 }

        assertTrue(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision ignores local sample rate above 1`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Invalid local rate should be ignored, no remote rate set, so returns true
        config!!.sampleRateProvider = { 1.5 }

        assertTrue(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision ignores local sample rate below 0`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Invalid local rate should be ignored, no remote rate set, so returns true
        config!!.sampleRateProvider = { -0.5 }

        assertTrue(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `makeSamplingDecision ignores invalid local sample rate and falls back to remote`() {
        // Cache a remote sample rate of 0 (never record)
        val cachedConfig = mapOf("sampleRate" to "0")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        // Invalid local rate should be ignored, falls back to remote (0)
        config!!.sampleRateProvider = { 2.0 }

        assertFalse(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `parseSampleRate ignores invalid remote sample rate from cache`() {
        // Cache an out-of-range remote sample rate
        val cachedConfig = mapOf("sampleRate" to "1.5")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        // Invalid remote rate should be ignored (parsed as null)
        assertNull(sut.getSessionRecordingSampleRate())
        // No valid rate, so should return true
        assertTrue(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `parseSampleRate ignores negative remote sample rate from cache`() {
        val cachedConfig = mapOf("sampleRate" to "-0.5")
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertNull(sut.getSessionRecordingSampleRate())
        assertTrue(sut.makeSamplingDecision("any-session-id"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `onRemoteConfigLoaded fires once via loadRemoteConfig without flags`() {
        // basic-remote-config-no-flags.json has hasFeatureFlags=false
        val file = File("src/test/resources/json/basic-remote-config-no-flags.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        var callbackCount = 0

        val localConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                cachePreferences = preferences
            }
        val api = PostHogApi(localConfig)
        val sut =
            PostHogRemoteConfig(
                localConfig,
                api,
                executor = executor,
                defaultPersonPropertiesProvider = PostHogDefaultPersonPropertiesProvider { emptyMap() },
                onRemoteConfigLoaded = PostHogOnRemoteConfigLoaded { callbackCount++ },
            )

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertEquals(1, callbackCount)

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `getEventTriggers returns null when not configured`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertNull(sut.getEventTriggers())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `getEventTriggers returns null when eventTriggers is empty array`() {
        val cachedConfig = mapOf("eventTriggers" to emptyList<String>())
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertNull(sut.getEventTriggers())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `getEventTriggers returns set when configured`() {
        val triggers = listOf("checkout_started", "payment_completed")
        val cachedConfig = mapOf("eventTriggers" to triggers)
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertEquals(triggers.toSet(), sut.getEventTriggers())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `getEventTriggers returns null for react native even when configured`() {
        val triggers = listOf("checkout_started", "payment_completed")
        preferences.setValue(SESSION_REPLAY, mapOf("eventTriggers" to triggers))

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        // React Native evaluates event triggers in its JS layer, so the native gate opts out.
        PostHogSessionManager.isReactNative = true
        assertNull(sut.getEventTriggers())

        // Non-RN still receives the configured set.
        PostHogSessionManager.isReactNative = false
        assertEquals(triggers.toSet(), sut.getEventTriggers())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `processSessionRecordingConfig parses eventTriggers from remote config`() {
        val file = File("src/test/resources/json/basic-remote-config-with-event-triggers.json")

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(file.readText()),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())
        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())

        executor.shutdownAndAwaitTermination()

        assertEquals(setOf("checkout_started", "payment_completed"), sut.getEventTriggers())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `preloads eventTriggers from cache on start`() {
        val triggers = listOf("button_clicked", "form_submitted")
        val cachedConfig = mapOf("eventTriggers" to triggers)
        preferences.setValue(SESSION_REPLAY, cachedConfig)

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(host = url.toString())

        assertEquals(triggers.toSet(), sut.getEventTriggers())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `serves bootstrapped flags and payloads before the first flags response`() {
        val http = mockHttp()
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("beta-ui" to "variant-a"),
                        featureFlagPayloads = mapOf("beta-ui" to mapOf("color" to "blue")),
                    ),
            )

        assertEquals("variant-a", sut.getFeatureFlag("beta-ui"))
        assertEquals(mapOf("color" to "blue"), sut.getFeatureFlagPayload("beta-ui"))
        assertFalse(sut.hasLoadedFeatureFlagsFromRemote())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `loaded flags override bootstrapped flags`() {
        // fixture returns featureFlags {"4535-funnel-bar-viz": true}
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("4535-funnel-bar-viz" to "variant-old")),
            )

        // before load, the bootstrapped value is served
        assertEquals("variant-old", sut.getFeatureFlag("4535-funnel-bar-viz"))
        assertFalse(sut.hasLoadedFeatureFlagsFromRemote())

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // the freshly loaded value wins
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))
        assertTrue(sut.hasLoadedFeatureFlagsFromRemote())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `complete flags load drops bootstrapped-only keys`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("legacy" to true),
                    ),
            )

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // a complete /flags response replaces the served flags: the loaded value wins, and the
        // bootstrapped-only key the server didn't return is dropped (not served)
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))
        assertNull(sut.getFeatureFlag("legacy"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `complete flags load replaces the bootstrapped payload`() {
        // complete response returns the flag with a new value and no payload for it
        val responseNoPayload =
            """{"errorsWhileComputingFlags":false,"featureFlags":{"beta-ui":"variant-b"},"featureFlagPayloads":{}}"""
        val http = mockHttp(response = MockResponse().setBody(responseNoPayload))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("beta-ui" to "variant-a"),
                        featureFlagPayloads = mapOf("beta-ui" to mapOf("color" to "blue")),
                    ),
            )

        // before load, the bootstrapped payload is served
        assertEquals(mapOf("color" to "blue"), sut.getFeatureFlagPayload("beta-ui"))

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // the complete response replaces flags and payloads: new value, no stale bootstrapped payload
        assertEquals("variant-b", sut.getFeatureFlag("beta-ui"))
        assertNull(sut.getFeatureFlagPayload("beta-ui"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `disabled bootstrap flag and its payload are not served`() {
        val http = mockHttp()
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("enabled" to true, "disabled" to false),
                        featureFlagPayloads = mapOf("disabled" to mapOf("k" to "v")),
                    ),
            )

        // only enabled bootstrap flags are served (posthog-js !!value): a false flag and its payload
        // are dropped, and the disabled key isn't retained for reporting either
        assertEquals(true, sut.getFeatureFlag("enabled"))
        assertNull(sut.getFeatureFlag("disabled"))
        assertNull(sut.getFeatureFlagPayload("disabled"))
        assertNull(sut.getBootstrappedFeatureFlag("disabled"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `retains bootstrapped values for reporting after a load overrides them`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("4535-funnel-bar-viz" to "variant-old"),
                        featureFlagPayloads = mapOf("4535-funnel-bar-viz" to mapOf("k" to "v")),
                    ),
            )

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // served value is the loaded one, but the retained bootstrap copy is unchanged
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))
        assertEquals("variant-old", sut.getBootstrappedFeatureFlag("4535-funnel-bar-viz"))
        assertEquals(mapOf("k" to "v"), sut.getBootstrappedFeatureFlagPayload("4535-funnel-bar-viz"))
        assertTrue(sut.hasLoadedFeatureFlagsFromRemote())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `re-seeds bootstrapped flags when remote config reports no feature flags`() {
        // /config with hasFeatureFlags=false clears the flag cache; bootstrapped flags are a
        // caller-provided base layer, not server state, so they must be re-seeded and stay served.
        val noFlags = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
        val http = mockHttp(response = MockResponse().setBody(noFlags))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("beta-ui" to true)),
            )

        val latch = CountDownLatch(1)
        sut.loadRemoteConfig(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "remote config load should complete")

        // bootstrapped flag survives the hasFeatureFlags=false clear, and no /flags response
        // arrived so $used_bootstrap_value stays true.
        assertEquals(true, sut.getFeatureFlag("beta-ui"))
        assertFalse(sut.hasLoadedFeatureFlagsFromRemote())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `bootstrap snapshot wins over persisted flags on a returning user`() {
        // Simulate a prior session: a real /flags response was persisted to the flag cache.
        preferences.setValue(FEATURE_FLAGS, mapOf("beta-ui" to false))

        val http = mockHttp()
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("beta-ui" to true, "legacy" to true)),
            )

        // bootstrap is an initial snapshot that takes precedence over the persisted cache (spec)
        assertEquals(true, sut.getFeatureFlag("beta-ui"))
        assertEquals(true, sut.getFeatureFlag("legacy"))
        // the "loaded from remote" signal is per-session: a returning user hasn't hit /flags this
        // launch, so while served bootstrap values $used_bootstrap_value is correctly true
        assertFalse(sut.hasLoadedFeatureFlagsFromRemote())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `failed detailed records never supply values or payloads regardless of global errors`() {
        for (errorBit in listOf("true", "false", null)) {
            for (variant in listOf("null", "\"failed-variant\"")) {
                val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
                val body =
                    """{$global"flags":{
                        "checkout":{"key":"checkout","enabled":false,"variant":$variant,"failed":true,
                            "metadata":{"id":1,"version":1,"payload":"\"remote\""}},
                        "disabled":{"key":"disabled","enabled":false,"failed":false,"metadata":{"id":2,"version":1}},
                        "healthy":{"key":"healthy","enabled":true,"metadata":{"id":3,"version":1}}
                    },"featureFlags":{"checkout":true},"featureFlagPayloads":{"checkout":"\"mirror\""}}"""
                val http = mockHttp(response = MockResponse().setBody(body))
                val sut = getSut(http.url("/").toString(), cachePreferences = PostHogMemoryPreferences())
                val loaded = CountDownLatch(1)
                sut.loadFeatureFlags("user", null, null, onFeatureFlags = { loaded.countDown() })
                assertTrue(loaded.await(5, TimeUnit.SECONDS))
                assertNull(sut.getFeatureFlagResult("checkout"), "global=$errorBit variant=$variant")
                assertEquals(true, sut.getFeatureFlag("checkout", defaultValue = true))
                assertNull(sut.getFeatureFlagPayload("checkout"))
                assertEquals(false, sut.getFeatureFlagResult("disabled")?.enabled)
                assertEquals(setOf("disabled", "healthy"), sut.getFeatureFlags()?.keys)
                sut.clear()
                http.shutdown()
            }
        }
    }

    @Test
    fun `cached failed details suppress old derived placeholders while bootstrap and legacy remain valid`() {
        for (typedDetails in listOf(false, true)) {
            val cache = PostHogMemoryPreferences()
            val failed = FeatureFlag("checkout", false, "placeholder", FeatureFlagMetadata(1, "\"remote\"", 2), null, true)
            val details: Any =
                if (typedDetails) {
                    failed
                } else {
                    PostHogSerializer(PostHogConfig(PROJECT_TOKEN)).deserializeString(
                        """{"key":"checkout","enabled":false,"variant":"placeholder","failed":true,"metadata":{"id":1,"version":2}}""",
                    )!!
                }
            cache.setValue(PostHogPreferences.FLAGS, mapOf("checkout" to details))
            cache.setValue(FEATURE_FLAGS, mapOf("checkout" to "placeholder", "disabled" to false, "legacy" to true))
            cache.setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "remote", "legacy" to "valid"))
            cache.setValue(PostHogPreferences.ERRORS_WHILE_COMPUTING_FLAGS, true)
            val sut = getSut("https://example.invalid", cachePreferences = cache)
            assertNull(sut.getFeatureFlagResult("checkout"))
            assertEquals(setOf("disabled", "legacy"), sut.getFeatureFlags()?.keys)
            assertEquals(false, sut.getFeatureFlagResult("disabled")?.enabled)
            assertEquals("valid", sut.getFeatureFlagResult("legacy")?.payload)
            assertEquals("errors_while_computing_flags,evaluation_failed", sut.getFlagError("checkout"))
            assertEquals(1, sut.getFlagDetails("checkout")?.metadata?.id)

            val bootstrapped =
                getSut(
                    "https://example.invalid",
                    bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("checkout" to "bootstrap")),
                    cachePreferences = cache,
                )
            assertEquals("bootstrap", bootstrapped.getFeatureFlagResult("checkout")?.variant)
            assertNull(bootstrapped.getFlagError("checkout"))
            sut.clear()
            assertNull(cache.getValue(PostHogPreferences.ERRORS_WHILE_COMPUTING_FLAGS))
            bootstrapped.clear()
        }
    }

    @Test
    fun `all failed detailed flags replace prior client state with no decisions`() {
        val http =
            mockHttp(
                response =
                    MockResponse().setBody(
                        """{"flags":{"checkout":{"key":"checkout","enabled":true,"variant":"placeholder","failed":true,
                "metadata":{"id":1,"version":1,"payload":"\"placeholder\""}}}}""",
                    ),
            )
        val sut = getSut(http.url("/").toString(), bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("checkout" to true)))
        val loaded = CountDownLatch(1)
        sut.loadFeatureFlags("user", null, null, onFeatureFlags = { loaded.countDown() })
        assertTrue(loaded.await(5, TimeUnit.SECONDS))
        assertEquals(emptySet(), sut.getFeatureFlags()?.keys)
        assertNull(sut.getFeatureFlagResult("checkout"))
        assertNull(sut.getFeatureFlagPayload("checkout"))
        sut.clear()
        http.shutdown()
    }

    @Test
    fun `errored refresh preserves successful cached values payloads and diagnostic source`() {
        for (value in listOf("true", "false", "\"blue\"")) {
            val variant = if (value == "\"blue\"") "\"blue\"" else "null"
            val enabled = value != "false"
            val http =
                mockHttp(
                    response =
                        MockResponse().setBody(
                            """{"flags":{"checkout":{"key":"checkout","enabled":$enabled,"variant":$variant,
                    "metadata":{"id":1,"version":1,"payload":"\"local\""}}}}""",
                        ),
                )
            http.enqueue(
                MockResponse().setBody(
                    """{"errorsWhileComputingFlags":true,"flags":{
                    "checkout":{"key":"checkout","enabled":false,"failed":true,
                        "metadata":{"id":9,"version":9,"payload":"\"remote\""}}
                }}""",
                ),
            )
            val sut = getSut(http.url("/").toString(), cachePreferences = PostHogMemoryPreferences())
            repeat(2) {
                val loaded = CountDownLatch(1)
                sut.loadFeatureFlags("user", null, null, onFeatureFlags = { loaded.countDown() })
                assertTrue(loaded.await(5, TimeUnit.SECONDS))
            }
            val expected: Any =
                when (value) {
                    "true" -> true
                    "false" -> false
                    else -> "blue"
                }
            assertEquals<Any?>(expected, sut.getFeatureFlagResult("checkout")?.value)
            assertEquals("local", sut.getFeatureFlagResult("checkout")?.payload)
            assertEquals(1, sut.getFlagDetails("checkout")?.metadata?.id)
            assertEquals("errors_while_computing_flags", sut.getFlagError("checkout"))
            val restored = getSut(http.url("/").toString(), cachePreferences = config!!.cachePreferences!!)
            assertEquals<Any?>(expected, restored.getFeatureFlagResult("checkout")?.value)
            assertEquals("local", restored.getFeatureFlagResult("checkout")?.payload)
            assertEquals("errors_while_computing_flags", restored.getFlagError("checkout"))
            sut.clear()
            restored.clear()
            http.shutdown()
        }
    }

    @Test
    fun `failed refresh retains prior pairs only with response wide errors`() {
        for (errorBit in listOf("true", "false", null)) {
            val cache =
                PostHogMemoryPreferences().apply {
                    setValue(PostHogPreferences.ERRORS_WHILE_COMPUTING_FLAGS, true)
                }
            val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
            val http =
                mockHttp(
                    response =
                        MockResponse().setBody(
                            """{$global"flags":{"checkout":{"key":"checkout","enabled":false,"failed":true,
                    "metadata":{"id":1,"version":1,"payload":"\"remote\""}}}}""",
                        ),
                )
            val sut =
                getSut(
                    http.url("/").toString(),
                    bootstrap =
                        PostHogBootstrapConfig(
                            featureFlags = mapOf("checkout" to "blue"),
                            featureFlagPayloads = mapOf("checkout" to "local"),
                        ),
                    cachePreferences = cache,
                )
            val loaded = CountDownLatch(1)
            sut.loadFeatureFlags("user", null, null, onFeatureFlags = { loaded.countDown() })
            assertTrue(loaded.await(5, TimeUnit.SECONDS))
            if (errorBit == "true") {
                assertEquals("blue", sut.getFeatureFlagResult("checkout")?.variant)
                assertEquals("local", sut.getFeatureFlagResult("checkout")?.payload)
            } else {
                assertNull(sut.getFeatureFlagResult("checkout"))
                assertNull(cache.getValue(PostHogPreferences.ERRORS_WHILE_COMPUTING_FLAGS))
                assertEquals("evaluation_failed", sut.getFlagError("checkout"))
            }
            sut.clear()
            http.shutdown()
        }
    }

    @Test
    fun `errorsWhileComputingFlags load keeps bootstrapped-only keys`() {
        // V1 partial-failure response returns {"foo": true} with errorsWhileComputingFlags=true.
        val withErrors = File("src/test/resources/json/flags-v1/basic-flags-with-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(withErrors))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("legacy" to true)),
            )

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // loaded key is served through the upsert path, and the bootstrapped-only key survives
        assertEquals(true, sut.getFeatureFlag("foo"))
        assertEquals(true, sut.getFeatureFlag("legacy"))
        assertTrue(sut.hasLoadedFeatureFlagsFromRemote())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `errorsWhileComputingFlags load does not persist bootstrapped-only keys`() {
        // V1 partial-failure response returns {"foo": true} with errorsWhileComputingFlags=true.
        val withErrors = File("src/test/resources/json/flags-v1/basic-flags-with-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(withErrors))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("legacy" to true)),
            )

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // in-memory, the bootstrapped-only key is still served this session (base-layer contract)
        assertEquals(true, sut.getFeatureFlag("legacy"))

        // but it must NOT reach the durable cache: a later launch without bootstrap would otherwise
        // load it from cache and serve it as a genuine remote flag (bootstrap is first-session-only)
        @Suppress("UNCHECKED_CAST")
        val cached = preferences.getValue(FEATURE_FLAGS) as? Map<String, Any> ?: emptyMap()
        assertEquals(true, cached["foo"]) // the server-confirmed key is persisted
        assertNull(cached["legacy"]) // the bootstrap-only key is not

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `complete flags load persists a server-confirmed flag whose value equals its bootstrap value`() {
        // A complete /flags response confirms beta-ui to the *same* value the caller bootstrapped.
        // Provenance, not value equality, decides what persists: the server evaluated beta-ui, so it
        // must reach the durable cache even though it matches bootstrap, or a later offline launch
        // without bootstrap couldn't recover a flag the server actually confirmed.
        val responseEqualToBootstrap =
            """{"errorsWhileComputingFlags":false,"featureFlags":{"beta-ui":true},""" +
                """"featureFlagPayloads":{"beta-ui":"{\"color\":\"blue\"}"}}"""
        val http = mockHttp(response = MockResponse().setBody(responseEqualToBootstrap))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("beta-ui" to true),
                        featureFlagPayloads = mapOf("beta-ui" to mapOf("color" to "blue")),
                    ),
            )

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // the server-confirmed flag and its payload reach the durable cache
        @Suppress("UNCHECKED_CAST")
        val cachedFlags = preferences.getValue(FEATURE_FLAGS) as? Map<String, Any> ?: emptyMap()
        assertEquals(true, cachedFlags["beta-ui"])
        @Suppress("UNCHECKED_CAST")
        val cachedPayloads = preferences.getValue(FEATURE_FLAGS_PAYLOAD) as? Map<String, Any?> ?: emptyMap()
        assertEquals(mapOf("color" to "blue"), cachedPayloads["beta-ui"])

        // a later launch with the same cache but no bootstrap still recovers the confirmed flag/payload
        val returning = getSut(host = http.url("/").toString())
        assertEquals(true, returning.getFeatureFlag("beta-ui"))
        assertEquals(mapOf("color" to "blue"), returning.getFeatureFlagPayload("beta-ui"))

        sut.clear()
        returning.clear()
        http.shutdown()
    }

    @Test
    fun `bootstrapped flags are not resurrected after clear`() {
        // fixture returns featureFlags {"4535-funnel-bar-viz": true}, not the bootstrapped key
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        http.enqueue(MockResponse().setBody(responseFlagsApi))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("legacy" to true)),
            )

        val firstLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "user-1",
            anonymousId = "anon-1",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { firstLatch.countDown() },
        )
        assertTrue(firstLatch.await(5, TimeUnit.SECONDS), "first flags load should complete")
        // a complete /flags response replaces the served flags, so the bootstrapped-only key is dropped
        assertNull(sut.getFeatureFlag("legacy"))
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))

        // reset() calls clear(): bootstrap is first-session only, so the retained reporting copy is dropped
        sut.clear()
        assertNull(sut.getBootstrappedFeatureFlag("legacy"))
        assertFalse(sut.hasLoadedFeatureFlagsFromRemote())

        val secondLatch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "user-2",
            anonymousId = "anon-2",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { secondLatch.countDown() },
        )
        assertTrue(secondLatch.await(5, TimeUnit.SECONDS), "second flags load should complete")

        // the new user is never served the previous user's bootstrapped-only key
        assertNull(sut.getFeatureFlag("legacy"))
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `drops non-serializable bootstrapped values and keeps valid ones`() {
        // A non-serializable host value (NaN/Infinity) would otherwise fail the whole FEATURE_FLAGS
        // cache write; it is dropped at construction while valid entries stay served.
        val http = mockHttp()
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("good" to true, "bad" to Double.NaN),
                        featureFlagPayloads =
                            mapOf("good" to mapOf("k" to "v"), "bad" to mapOf("n" to Double.POSITIVE_INFINITY)),
                    ),
            )

        assertEquals(true, sut.getFeatureFlag("good"))
        assertEquals(mapOf("k" to "v"), sut.getFeatureFlagPayload("good"))
        assertNull(sut.getFeatureFlag("bad"))
        assertNull(sut.getBootstrappedFeatureFlag("bad"))
        assertNull(sut.getBootstrappedFeatureFlagPayload("bad"))

        sut.clear()
        http.shutdown()
    }

    // The queuing branch is unreachable on the single-threaded executor every production path uses,
    // so forcing overlap is the only way to exercise the contract that machinery claims.
    @Test
    fun `queued reloads displaced from the pending slot still run their callbacks`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        repeat(9) {
            http.enqueue(MockResponse().setBody(responseFlagsApi).setBodyDelay(300, TimeUnit.MILLISECONDS))
        }
        val overlapping = Executors.newFixedThreadPool(4, PostHogThreadFactory("TestOverlap"))
        val config = PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply { cachePreferences = preferences }
        val sut =
            PostHogRemoteConfig(
                config,
                PostHogApi(config),
                executor = overlapping,
                defaultPersonPropertiesProvider = { emptyMap() },
                onRemoteConfigLoaded = null,
            )

        val reloads = 10
        val fired = CountDownLatch(reloads)
        val counts = List(reloads) { AtomicInteger(0) }
        repeat(reloads) { index ->
            sut.loadFeatureFlags(
                "my_identify",
                anonymousId = "anonId",
                emptyMap(),
                onFeatureFlags =
                    PostHogFeatureFlagsCallback {
                        counts[index].incrementAndGet()
                        fired.countDown()
                    },
            )
        }

        assertTrue(fired.await(10, TimeUnit.SECONDS), "every queued reload must run its callback, ${fired.count} never did")
        assertTrue(http.requestCount < reloads, "reloads must have coalesced, otherwise this never reached the queuing branch")
        counts.forEachIndexed { index, count -> assertEquals(1, count.get(), "callback $index ran ${count.get()} times") }

        sut.clear()
        overlapping.shutdownAndAwaitTermination()
        http.shutdown()
    }

    @Test
    fun `a listener reused across queued reloads is notified once per response`() {
        val release = CountDownLatch(1)
        val http = gatedFlagsServer(release)
        val overlapping = Executors.newFixedThreadPool(2, PostHogThreadFactory("TestShared"))
        val config = PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply { cachePreferences = preferences }
        val sut =
            PostHogRemoteConfig(
                config,
                PostHogApi(config),
                executor = overlapping,
                defaultPersonPropertiesProvider = { emptyMap() },
                onRemoteConfigLoaded = null,
            )

        // the SDK passes the same listener instance on every automatic reload
        val invocations = AtomicInteger(0)
        val completed = CountDownLatch(2)
        val shared =
            PostHogFeatureFlagsCallback {
                invocations.incrementAndGet()
                completed.countDown()
            }
        try {
            sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = shared)
            assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
            repeat(9) {
                sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = shared)
            }
            // One worker is blocked in HTTP; this barrier runs after all nine pending reloads.
            overlapping.submit {}.get(5, TimeUnit.SECONDS)
            release.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS), "both response callbacks must run")
            overlapping.shutdownAndAwaitTermination()
            assertEquals(2, http.requestCount)
            assertEquals(2, invocations.get())
        } finally {
            release.countDown()
            overlapping.shutdownAndAwaitTermination()
            sut.clear()
        }

        sut.clear()
        overlapping.shutdownAndAwaitTermination()
        http.shutdown()
    }

    @Test
    fun `a throwing logger in a throwing callback does not stop later reloads`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        repeat(3) { http.enqueue(MockResponse().setBody(responseFlagsApi)) }
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                cachePreferences = preferences
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) = throw IllegalStateException("logger blew up")

                        override fun isEnabled(): Boolean = true
                    }
            }
        val sut =
            PostHogRemoteConfig(
                config,
                PostHogApi(config),
                executor = executor,
                defaultPersonPropertiesProvider = { emptyMap() },
                onRemoteConfigLoaded = null,
            )

        val first = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags =
                PostHogFeatureFlagsCallback {
                    first.countDown()
                    throw IllegalStateException("callback blew up")
                },
        )
        assertTrue(first.await(5, TimeUnit.SECONDS), "the throwing callback never ran")
        val afterFirst = http.requestCount

        val second = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { second.countDown() },
        )

        assertTrue(second.await(5, TimeUnit.SECONDS), "a later reload never ran - the in-flight claim was stranded")
        assertTrue(http.requestCount > afterFirst, "a later reload never reached the network")

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `the feature flags callback receives the enabled flags and their values`() {
        val flags = File("src/test/resources/json/flags-v1/basic-flags-with-non-active-flags.json").readText()
        val http = mockHttp(response = MockResponse().setBody(flags))
        val sut = getSut(host = http.url("/").toString())

        val results = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })

        val loaded = results.poll(5, TimeUnit.SECONDS)!!
        assertEquals(mapOf("4535-funnel-bar-viz" to true, "splashScreenName" to "SplashV2"), loaded.variants)
        assertEquals(setOf("4535-funnel-bar-viz", "splashScreenName"), loaded.flags.toSet())
        assertFalse(loaded.errorsLoading)
    }

    @Test
    fun `a failed flags load reports errorsLoading with the last known flags`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        http.enqueue(MockResponse().setResponseCode(500))
        val sut = getSut(host = http.url("/").toString())

        val results = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })
        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })

        assertFalse(results.poll(5, TimeUnit.SECONDS)!!.errorsLoading)
        val failed = results.poll(5, TimeUnit.SECONDS)!!
        assertTrue(failed.errorsLoading)
        assertEquals(mapOf<String, Any>("4535-funnel-bar-viz" to true), failed.variants)
    }

    @Test
    fun `a failed remote config load reports errorsLoading`() {
        val http = mockHttp(response = MockResponse().setResponseCode(500))
        val sut = getSut(host = http.url("/").toString())

        val results = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })

        val loaded = results.poll(5, TimeUnit.SECONDS)!!
        assertTrue(loaded.errorsLoading)
        assertTrue(loaded.flags.isEmpty())
    }

    @Test
    fun `the bulk getter reads the persisted flags before the first load`() {
        preferences.setValue(FEATURE_FLAGS, mapOf("cached-flag" to true, "cached-variant" to "blue"))
        val http = mockHttp()
        val sut = getSut(host = http.url("/").toString())

        assertEquals(mapOf<String, Any>("cached-flag" to true, "cached-variant" to "blue"), sut.getFeatureFlags())
    }

    @Test
    fun `the active keys getter reads only the flags already loaded from the cache`() {
        preferences.setValue(FEATURE_FLAGS, mapOf("cached-flag" to true, "cached-variant" to "blue", "off-flag" to false))
        val http = mockHttp()
        val sut = getSut(host = http.url("/").toString())

        assertNull(sut.getActiveFeatureFlagKeys())

        sut.preloadFeatureFlagsFromCache()

        assertEquals(listOf("cached-flag", "cached-variant"), sut.getActiveFeatureFlagKeys())
    }

    @Test
    fun `a failed first load reports the persisted flags`() {
        preferences.setValue(FEATURE_FLAGS, mapOf("cached-flag" to true))
        val http = mockHttp(response = MockResponse().setResponseCode(500))
        val sut = getSut(host = http.url("/").toString())

        val results = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })

        val loaded = results.poll(5, TimeUnit.SECONDS)!!
        assertTrue(loaded.errorsLoading)
        assertEquals(mapOf<String, Any>("cached-flag" to true), loaded.variants)
    }

    // Unreadable until [available] is set, like Android preferences before first unlock (Direct Boot).
    private class LockedPreferences(private val delegate: PostHogPreferences) : PostHogPreferences {
        @Volatile
        var available = false
        val lockedReads = AtomicInteger()

        override fun getValue(
            key: String,
            defaultValue: Any?,
        ): Any? {
            if (!available) {
                lockedReads.incrementAndGet()
                return defaultValue
            }
            return delegate.getValue(key, defaultValue)
        }

        override fun setValue(
            key: String,
            value: Any,
        ) = delegate.setValue(key, value)

        override fun clear(except: List<String>) = delegate.clear(except)

        override fun remove(key: String) = delegate.remove(key)

        override fun getAll(): Map<String, Any> = if (available) delegate.getAll() else emptyMap()

        override fun isAvailable(): Boolean = available
    }

    @Test
    fun `a failed load while storage is unreadable still serves the persisted flags once readable`() {
        val locked = LockedPreferences(PostHogMemoryPreferences().apply { setValue(FEATURE_FLAGS, mapOf("cached-flag" to true)) })
        val offline =
            object : PostHogNetworkStatus {
                override fun isConnected(): Boolean = false
            }
        val sut = getSut(host = "http://localhost", networkStatus = offline, cachePreferences = locked)

        val results = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })
        val loaded = results.poll(5, TimeUnit.SECONDS)!!
        assertTrue(loaded.errorsLoading)
        assertTrue(loaded.variants.isEmpty())

        locked.available = true

        assertEquals(true, sut.getFeatureFlag("cached-flag"))
    }

    @Test
    fun `a reset during cache hydration doesn't restore the previous identity's flags`() {
        val stored = PostHogMemoryPreferences().apply { setValue(FEATURE_FLAGS, mapOf("old-user-flag" to true)) }
        lateinit var sut: PostHogRemoteConfig
        var resetMidRead = false
        // stands in for reset() landing between hydration's cache read and its commit
        val resetting =
            object : PostHogPreferences by stored {
                override fun getValue(
                    key: String,
                    defaultValue: Any?,
                ): Any? {
                    val value = stored.getValue(key, defaultValue)
                    if (key == FEATURE_FLAGS && resetMidRead) {
                        resetMidRead = false
                        stored.clear()
                        sut.clear()
                    }
                    return value
                }
            }
        sut = getSut(host = "http://localhost", cachePreferences = resetting)
        resetMidRead = true

        assertNull(sut.getFeatureFlag("old-user-flag"))
    }

    @Test
    fun `flag reads while storage is unreadable don't read the flag cache`() {
        val locked = LockedPreferences(PostHogMemoryPreferences().apply { setValue(FEATURE_FLAGS, mapOf("cached-flag" to true)) })
        val sut = getSut(host = "http://localhost", cachePreferences = locked)
        val readsAtStartup = locked.lockedReads.get()

        repeat(3) { assertNull(sut.getFeatureFlag("cached-flag")) }

        assertEquals(readsAtStartup, locked.lockedReads.get())
    }

    @Test
    fun `a failed reload after a successful load reports the loaded flags, not bootstrap`() {
        // fixture returns featureFlags {"4535-funnel-bar-viz": true}
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        http.enqueue(MockResponse().setBody(""))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("4535-funnel-bar-viz" to "variant-old")),
            )

        val results = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })
        assertEquals(true, results.poll(5, TimeUnit.SECONDS)!!.variants["4535-funnel-bar-viz"])

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap(), onFeatureFlags = { results.add(it) })

        val reloaded = results.poll(5, TimeUnit.SECONDS)!!
        assertTrue(reloaded.errorsLoading)
        assertEquals(true, reloaded.variants["4535-funnel-bar-viz"])
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))
    }

    @Test
    fun `a throwing internal callback does not suppress the caller's callback`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val sut = getSut(host = http.url("/").toString())

        val userCallbackRan = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            internalOnFeatureFlags = { throw IllegalStateException("internal blew up") },
            onFeatureFlags = PostHogFeatureFlagsCallback { userCallbackRan.countDown() },
        )

        assertTrue(userCallbackRan.await(5, TimeUnit.SECONDS), "the caller's callback was suppressed by the internal one")

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `v2 trigger groups replace the v1 gates once loaded from remote config`() {
        val response = File("src/test/resources/json/remote-config-v2-trigger-groups.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        val sut = getSut(host = http.url("/").toString())

        assertFalse(sut.hasSessionRecordingTriggerGroups())
        assertNull(sut.getEventTriggers())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertTrue(sut.hasSessionRecordingTriggerGroups())

        // the v1 event-trigger gate stands down even though the config also carries eventTriggers
        assertNull(sut.getEventTriggers())
        // per-group sampling replaces the global gate: group-a records every session
        assertTrue(sut.makeSamplingDecision("any-session"))

        // group-a has empty conditions and is fully sampled, group-b waits for a purchase
        // group-a already records, so recording does not wait on the pending group-b
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(sut.hasPendingSessionRecordingTriggerGroups("session-1"))
        assertEquals(30000L, sut.getSessionRecordingTriggerGroupsMinimumDurationMs("session-1"))

        assertFalse(sut.onSessionRecordingTriggerEvent("session-1", "purchase", mapOf("amount" to 50)))

        assertTrue(sut.onSessionRecordingTriggerEvent("session-1", "purchase", mapOf("amount" to 150)))
        assertFalse(sut.hasPendingSessionRecordingTriggerGroups("session-1"))
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertEquals(5000L, sut.getSessionRecordingTriggerGroupsMinimumDurationMs("session-1"))

        val debugProps = sut.sessionRecordingTriggerGroupsDebugProperties("session-1")
        assertEquals("v2_trigger_groups", debugProps["\$sdk_debug_replay_remote_trigger_matching_config"])
        assertEquals(2, debugProps["\$sdk_debug_replay_trigger_groups_count"])
        assertEquals(
            listOf(
                mapOf("id" to "group-a", "name" to "Always on", "matched" to true, "sampled" to true),
                mapOf("id" to "group-b", "name" to "Big purchases", "matched" to true, "sampled" to true),
            ),
            debugProps["\$sdk_debug_replay_matched_recording_trigger_groups"],
        )

        sut.clear()
        http.shutdown()
    }

    private val enabledFlagsFixture = "src/test/resources/json/basic-flags-recording-bool-linked-enabled.json"

    private fun flagLegConfig(vararg legs: Any?) =
        mapOf(
            "endpoint" to "/b/",
            "version" to 2,
            "triggerGroups" to
                legs.mapIndexed { index, leg ->
                    mapOf("id" to "g$index", "sampleRate" to 1.0, "conditions" to mapOf("flag" to leg))
                },
        )

    @Test
    fun `v2 flag leg does not call the provider on flags load, config load, quota limit and preload`() {
        preferences.setValue(SESSION_REPLAY, flagLegConfig("session-replay-flag"))
        preferences.setValue(FEATURE_FLAGS, mapOf("session-replay-flag" to true))
        val calls = CopyOnWriteArrayList<Pair<String, Any?>>()
        val http = mockHttp(response = MockResponse().setBody(File(enabledFlagsFixture).readText()))
        http.enqueue(
            MockResponse().setBody(File("src/test/resources/json/basic-flags-quota-limited.json").readText()),
        )
        http.enqueue(
            MockResponse().setBody(
                File("src/test/resources/json/remote-config-v2-trigger-groups-flag-leg.json").readText(),
            ),
        )
        val sut =
            getSut(
                host = http.url("/").toString(),
                featureFlagCalledProvider = { key, value -> calls.add(key to value) },
            )

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertEquals(3, http.requestCount)
        assertTrue(sut.hasSessionRecordingTriggerGroups())
        assertTrue(calls.isEmpty())

        sut.clear()
        http.shutdown()
    }

    private fun v1LinkedFlagCallsAndDecision(flagsFixture: String): Pair<List<Pair<String, Any?>>, Boolean> {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))
        val calls = CopyOnWriteArrayList<Pair<String, Any?>>()
        val http = mockHttp(response = MockResponse().setBody(File(flagsFixture).readText()))
        val sut =
            getSut(
                host = http.url("/").toString(),
                featureFlagCalledProvider = { key, value -> calls.add(key to value) },
            )

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        val active = sut.isSessionReplayFlagActive()
        sut.clear()
        http.shutdown()
        return calls.toList() to active
    }

    @Test
    fun `v1 linked flag true does not call the provider and keeps the decision`() {
        val (calls, active) = v1LinkedFlagCallsAndDecision(enabledFlagsFixture)

        assertTrue(calls.isEmpty())
        assertTrue(active)
    }

    @Test
    fun `v1 linked flag false does not call the provider and keeps the decision`() {
        val (calls, active) =
            v1LinkedFlagCallsAndDecision("src/test/resources/json/basic-flags-recording-bool-linked-disabled.json")

        assertTrue(calls.isEmpty())
        assertFalse(active)
    }

    @Test
    fun `v1 linked flag variant does not call the provider and keeps the decision`() {
        val (calls, active) =
            v1LinkedFlagCallsAndDecision("src/test/resources/json/basic-flags-recording-bool-linked-variant-match.json")

        assertTrue(calls.isEmpty())
        assertTrue(active)
    }

    @Test
    fun `v2 trigger group decisions do not report`() {
        preferences.setValue(SESSION_REPLAY, flagLegConfig("session-replay-flag"))
        val calls = CopyOnWriteArrayList<Pair<String, Any?>>()
        val http = mockHttp(response = MockResponse().setBody(File(enabledFlagsFixture).readText()))
        val sut =
            getSut(
                host = http.url("/").toString(),
                featureFlagCalledProvider = { key, value -> calls.add(key to value) },
            )

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()
        assertTrue(calls.isEmpty())

        repeat(10) {
            sut.isSessionRecordingPermittedByTriggerGroups("session-1")
            sut.onSessionRecordingTriggerEvent("session-1", "purchase", null)
        }

        assertTrue(calls.isEmpty())

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `v2 trigger groups wait while no group records and some group is pending`() {
        val response =
            File("src/test/resources/json/remote-config-v2-trigger-groups.json").readText()
                .replaceFirst("\"sampleRate\": 1.0", "\"sampleRate\": 0.0")
        val http = mockHttp(response = MockResponse().setBody(response))
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertTrue(sut.hasPendingSessionRecordingTriggerGroups("session-1"))
        // a pending group defers the start in the integration instead of refusing it
        assertTrue(sut.makeSamplingDecision("session-1"))

        assertTrue(sut.onSessionRecordingTriggerEvent("session-1", "purchase", mapOf("amount" to 150)))
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(sut.hasPendingSessionRecordingTriggerGroups("session-1"))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `v2 trigger groups are preloaded from the cache`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "group-a",
                            "name" to "Always on",
                            "sampleRate" to 0.0,
                            "conditions" to emptyMap<String, Any?>(),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.hasSessionRecordingTriggerGroups())
        // activated immediately, but sampled out by its rate
        assertFalse(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(sut.hasPendingSessionRecordingTriggerGroups("session-1"))
        // an explicit start goes through the sampling decision, so it must honour the group rate
        assertFalse(sut.makeSamplingDecision("session-1"))

        sut.clear()
    }

    @Test
    fun `v2 with no usable trigger group records nothing and ignores the v1 fields`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to listOf(mapOf("id" to "", "sampleRate" to 0)),
                "sampleRate" to "1.0",
                "eventTriggers" to listOf("purchase"),
                "minimumDurationMilliseconds" to 0,
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.hasSessionRecordingTriggerGroups())
        assertNull(sut.getEventTriggers())
        assertFalse(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(sut.hasPendingSessionRecordingTriggerGroups("session-1"))
        assertFalse(sut.makeSamplingDecision("session-1"))
        assertNull(sut.getSessionRecordingTriggerGroupsMinimumDurationMs("session-1"))
        assertFalse(sut.onSessionRecordingTriggerEvent("session-1", "purchase", null))
        assertEquals(0, sut.sessionRecordingTriggerGroupsDebugProperties("session-1")["\$sdk_debug_replay_trigger_groups_count"])

        sut.clear()
    }

    @Test
    fun `v2 with an empty trigger group list uses the v1 fields`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf("version" to 2, "triggerGroups" to emptyList<Any>(), "eventTriggers" to listOf("purchase")),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertFalse(sut.hasSessionRecordingTriggerGroups())
        assertEquals(setOf("purchase"), sut.getEventTriggers())
        assertTrue(sut.makeSamplingDecision("session-1"))

        sut.clear()
    }

    private fun cachedScreenGroupForProPlan() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "g1",
                            "sampleRate" to 1.0,
                            "conditions" to
                                mapOf(
                                    "urls" to listOf(mapOf("url" to "checkout", "matching" to "regex")),
                                    "properties" to listOf(mapOf("key" to "plan", "type" to "person", "value" to "pro")),
                                ),
                        ),
                    ),
            ),
        )
    }

    @Test
    fun `a flags reload does not make the trigger groups check the screen again`() {
        cachedScreenGroupForProPlan()
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val sut = getSut(host = http.url("/").toString())
        assertFalse(sut.onSessionRecordingTriggerEvent("session-1", "\$screen", mapOf("\$screen_name" to "/checkout")))
        sut.setPersonPropertiesForFlags(mapOf("plan" to "pro"))

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.checkSessionRecordingScreenOnNewSession("session-1", includeUnevaluatedScreen = true))

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `v2 trigger groups ignore a leftover linkedFlag`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "linkedFlag" to "replay-flag",
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "group-a",
                            "name" to "Always on",
                            "sampleRate" to 1.0,
                            "conditions" to emptyMap<String, Any?>(),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.hasSessionRecordingTriggerGroups())
        // per-group flag conditions replace the v1 linkedFlag gate, so an unmatched linkedFlag
        // must not disable recording for a v2 config
        assertTrue(sut.isSessionReplayFlagActive())
        assertFalse(sut.sessionReplayLinkedFlagSnapshot().configured)
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        sut.clear()
    }

    private fun cacheFlagGroupConfig(flag: Any = "replay-flag") {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "flag-group",
                            "name" to "Flagged",
                            "sampleRate" to 1.0,
                            "conditions" to mapOf("matchType" to "all", "flag" to flag),
                        ),
                    ),
            ),
        )
    }

    @Test
    fun `a cached flag group reads the cached flags before any flag getter runs`() {
        cacheFlagGroupConfig()
        preferences.setValue(FEATURE_FLAGS, mapOf("replay-flag" to true))
        // offline: the first request fails, so only the cache can decide
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        sut.clear()
    }

    @Test
    fun `a cached flag group stays pending when the cached flag is off`() {
        cacheFlagGroupConfig()
        preferences.setValue(FEATURE_FLAGS, mapOf("replay-flag" to false))
        val sut = getSut(host = "http://localhost:1/")

        assertFalse(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        sut.clear()
    }

    @Test
    fun `bootstrapped flags still win over cached flags for a flag group`() {
        // bootstrap only keeps enabled flags, so a differing variant is what can show precedence
        cacheFlagGroupConfig(flag = mapOf("flag" to "replay-flag", "variant" to "test"))
        preferences.setValue(FEATURE_FLAGS, mapOf("replay-flag" to "test"))
        val sut =
            getSut(
                host = "http://localhost:1/",
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("replay-flag" to "control")),
            )

        assertFalse(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        sut.clear()
    }

    // Stands in for the disk during the race: the cached FEATURE_FLAGS read (which
    // loadFeatureFlagsFromCache does before taking featureFlagsLock) parks, then serves a stale
    // snapshot — as if the flags block was read before a /flags response landed — while every
    // other key and all writes go to the live store.
    private class ParkingFlagsPreferences(
        private val live: PostHogPreferences,
        private val staleFlags: Map<String, Any>,
    ) : PostHogPreferences {
        // Armed only after construction, so the init-block preloads completed without parking.
        @Volatile
        var armed = false
        val enteredRead = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun getValue(
            key: String,
            defaultValue: Any?,
        ): Any? {
            if (armed && key == FEATURE_FLAGS) {
                enteredRead.countDown()
                release.await(5, TimeUnit.SECONDS)
                return staleFlags
            }
            return live.getValue(key, defaultValue)
        }

        override fun setValue(
            key: String,
            value: Any,
        ) = live.setValue(key, value)

        override fun clear(except: List<String>) = live.clear(except)

        override fun remove(key: String) = live.remove(key)

        override fun getAll(): Map<String, Any> = live.getAll()
    }

    @Test
    fun `a flags response that lands during a cache load keeps its values`() {
        cacheFlagGroupConfig(flag = "4535-funnel-bar-viz")
        // the disk (staleFlags below) still has the flag off; the /flags response says it is on

        val response = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        val parking = ParkingFlagsPreferences(preferences, mapOf("4535-funnel-bar-viz" to false))
        val sut = getSut(host = http.url("/").toString(), cachePreferences = parking)
        parking.armed = true

        // Park the cache load between the unlocked isFeatureFlagsLoaded check and the lock,
        // with the stale cached flags already read.
        val cacheLoader =
            Thread {
                sut.isSessionRecordingPermittedByTriggerGroups("session-1")
            }.apply { isDaemon = true }
        cacheLoader.start()
        assertTrue(parking.enteredRead.await(5, TimeUnit.SECONDS), "cache load should reach the cached flags read")

        // The /flags response lands inside that window and writes fresh flags.
        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")

        // The parked cache load resumes: it must bail instead of overwriting the fresh flags.
        parking.release.countDown()
        cacheLoader.join(5_000)

        assertEquals(true, sut.getFeatureFlagResult("4535-funnel-bar-viz")?.enabled)
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        sut.clear()
        http.shutdown()
    }

    // Parks the /flags response's FEATURE_FLAGS write: it runs after featureFlagsLock is released, so a cache
    // load that starts meanwhile must already see the flags as loaded. Reads serve a stale disk snapshot.
    private class ParkingFlagsWritePreferences(
        private val live: PostHogPreferences,
        private val staleFlags: Map<String, Any>,
    ) : PostHogPreferences {
        @Volatile
        var armed = false
        val enteredWrite = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun getValue(
            key: String,
            defaultValue: Any?,
        ): Any? = if (armed && key == FEATURE_FLAGS) staleFlags else live.getValue(key, defaultValue)

        override fun setValue(
            key: String,
            value: Any,
        ) {
            if (armed && key == FEATURE_FLAGS) {
                enteredWrite.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            live.setValue(key, value)
        }

        override fun clear(except: List<String>) = live.clear(except)

        override fun remove(key: String) = live.remove(key)

        override fun getAll(): Map<String, Any> = live.getAll()
    }

    @Test
    fun `a cache load while a flags response is still persisting keeps the fresh values`() {
        cacheFlagGroupConfig(flag = "4535-funnel-bar-viz")

        val response = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        val parking = ParkingFlagsWritePreferences(preferences, mapOf("4535-funnel-bar-viz" to false))
        val sut = getSut(host = http.url("/").toString(), cachePreferences = parking)
        parking.armed = true

        // The /flags response has written the fresh flags in memory and is now persisting them to disk.
        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(parking.enteredWrite.await(5, TimeUnit.SECONDS), "flags load should reach the disk write")

        // A cache load in that window must not replace the fresh in-memory flags with the stale disk copy.
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        parking.release.countDown()
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")
        assertEquals(true, sut.getFeatureFlagResult("4535-funnel-bar-viz")?.enabled)

        sut.clear()
        http.shutdown()
    }

    @Test
    fun `a cached flag group is eligible from the cache before flags answers`() {
        cacheFlagGroupConfig()
        preferences.setValue(FEATURE_FLAGS, mapOf("replay-flag" to true))
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertTrue(sut.makeSamplingDecision("session-1"))

        sut.clear()
    }

    @Test
    fun `an event-leg group does not care whether the flags are loaded`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "event-group",
                            "name" to "Event",
                            "sampleRate" to 1.0,
                            "conditions" to mapOf("matchType" to "any", "events" to listOf(mapOf("name" to "purchase"))),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        // pending until the event fires, whatever the flags state
        assertFalse(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertTrue(sut.hasPendingSessionRecordingTriggerGroups("session-1"))

        assertTrue(sut.onSessionRecordingTriggerEvent("session-1", "purchase", mapOf("amount" to 150)))
        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))

        sut.clear()
    }

    @Test
    fun `the local sample rate still caps recording under v2 trigger groups`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "group-a",
                            "name" to "Always on",
                            "sampleRate" to 1.0,
                            "conditions" to emptyMap<String, Any?>(),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.hasSessionRecordingTriggerGroups())
        assertTrue(sut.makeSamplingDecision("session-1"))
        // an app that turns recording off locally stays off, whatever the groups allow
        config!!.sampleRateProvider = { 0.0 }
        assertFalse(sut.makeSamplingDecision("session-1"))
        config!!.sampleRateProvider = { 1.0 }
        assertTrue(sut.makeSamplingDecision("session-1"))
        config!!.sampleRateProvider = null

        sut.clear()
    }

    @Test
    fun `v2 trigger groups are left to the JS layer under react native`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                // the v1 rate is still sent next to the groups for older SDKs
                "sampleRate" to 0.0,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "group-a",
                            "name" to "Purchase",
                            "sampleRate" to 1.0,
                            "conditions" to mapOf("matchType" to "any", "events" to listOf(mapOf("name" to "purchase"))),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        // JS captures the events and decides when to start, so native must not wait or refuse.
        PostHogSessionManager.isReactNative = true
        assertFalse(sut.hasSessionRecordingTriggerGroups())
        // JS samples the groups, so the leftover v1 rate must not gate the start either
        assertTrue(sut.makeSamplingDecision("session-1"))
        // an app's own local rate still applies, like on iOS
        config!!.sampleRateProvider = { 0.0 }
        assertFalse(sut.makeSamplingDecision("session-1"))
        config!!.sampleRateProvider = null

        PostHogSessionManager.isReactNative = false
        assertTrue(sut.hasSessionRecordingTriggerGroups())
        assertTrue(sut.hasPendingSessionRecordingTriggerGroups("session-1"))

        sut.clear()
    }

    @Test
    fun `trigger group debug properties list the pending group conditions`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf(
                            "id" to "group-a",
                            "name" to "Purchases",
                            "sampleRate" to 1.0,
                            "conditions" to mapOf("events" to listOf(mapOf("name" to "purchase"))),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertEquals(
            listOf("trigger group \"Purchases\": event condition not matched"),
            sut.sessionRecordingTriggerGroupsDebugProperties("session-1")["\$sdk_debug_replay_pending_trigger_conditions"],
        )

        assertTrue(sut.onSessionRecordingTriggerEvent("session-1", "purchase", null))
        assertFalse(
            sut.sessionRecordingTriggerGroupsDebugProperties("session-1").containsKey("\$sdk_debug_replay_pending_trigger_conditions"),
        )

        sut.clear()
    }

    @Test
    fun `trigger group debug properties omit pending conditions while another group records`() {
        preferences.setValue(
            SESSION_REPLAY,
            mapOf(
                "version" to 2,
                "triggerGroups" to
                    listOf(
                        mapOf("id" to "group-a", "name" to "Always on", "sampleRate" to 1.0, "conditions" to emptyMap<String, Any?>()),
                        mapOf(
                            "id" to "group-b",
                            "name" to "Purchases",
                            "sampleRate" to 1.0,
                            "conditions" to mapOf("events" to listOf(mapOf("name" to "purchase"))),
                        ),
                    ),
            ),
        )
        val sut = getSut(host = "http://localhost:1/")

        assertTrue(sut.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(
            sut.sessionRecordingTriggerGroupsDebugProperties("session-1").containsKey("\$sdk_debug_replay_pending_trigger_conditions"),
        )

        sut.clear()
    }

    // Stores values the way the on-device cache does: through the SDK's Gson serializer, which drops null
    // map entries. PostHogMemoryPreferences keeps them, so it can't show a difference between the two paths.
    private class SerializingPreferences(
        private val serializer: PostHogSerializer,
        private val delegate: PostHogPreferences = PostHogMemoryPreferences(),
    ) : PostHogPreferences by delegate {
        override fun setValue(
            key: String,
            value: Any,
        ) {
            val json = serializer.serializeObject(value) ?: return
            delegate.setValue(key, serializer.deserializeString(json) ?: return)
        }
    }

    @Test
    fun `a null rate trigger group samples the same from config and from the cache`() {
        val response =
            """
            {
              "hasFeatureFlags": false,
              "sessionRecording": {
                "endpoint": "/s/",
                "version": 2,
                "triggerGroups": [{"id": "group-a", "name": "Null rate", "sampleRate": null, "conditions": {}}]
              }
            }
            """.trimIndent()
        val http = mockHttp(response = MockResponse().setBody(response))
        val cache = SerializingPreferences(PostHogSerializer(PostHogConfig(PROJECT_TOKEN)))

        val fromConfig = getSut(host = http.url("/").toString(), cachePreferences = cache)
        fromConfig.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertTrue(fromConfig.hasSessionRecordingTriggerGroups())
        assertFalse(fromConfig.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(fromConfig.makeSamplingDecision("session-1"))

        val fromCache = getSut(host = "http://localhost:1/", cachePreferences = cache)
        assertTrue(fromCache.hasSessionRecordingTriggerGroups())
        assertFalse(fromCache.isSessionRecordingPermittedByTriggerGroups("session-1"))
        assertFalse(fromCache.makeSamplingDecision("session-1"))

        fromConfig.clear()
        fromCache.clear()
        http.shutdown()
    }

    private fun loadFlagsWithPayloads(
        payloads: Map<String, String>,
        logs: MutableList<String> = mutableListOf(),
    ): PostHogRemoteConfig {
        val serializedPayloads = payloads.entries.joinToString(",") { (key, value) -> "\"$key\":${jsonString(value)}" }
        val flags = payloads.keys.joinToString(",") { "\"$it\":\"blue\"" }
        val http =
            mockHttp(
                response =
                    MockResponse().setBody(
                        """{"errorsWhileComputingFlags":false,"featureFlags":{$flags,"beta-ui":true},""" +
                            """"featureFlagPayloads":{$serializedPayloads,"beta-ui":"{\"color\":\"green\"}"}}""",
                    ),
            )
        val sut = getSut(host = http.url("/").toString())
        config!!.logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    logs.add(message)
                }

                override fun isEnabled(): Boolean = true
            }

        val latch = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { latch.countDown() },
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS), "flags load should complete")
        http.shutdown()
        return sut
    }

    private fun jsonString(value: String): String = PostHogSerializer(PostHogConfig(PROJECT_TOKEN)).gson.toJson(value)

    @Test
    fun `malformed, empty or whitespace payloads are null and keep the flag and sibling payloads`() {
        for (input in listOf("{broken", "", "   ", "hello", "{\"a\":1} trailing")) {
            preferences.clear()
            val logs = mutableListOf<String>()
            val sut = loadFlagsWithPayloads(mapOf("checkout" to input), logs)

            assertNull(sut.getFeatureFlagPayload("checkout"), "payload for input '$input'")
            val result = sut.getFeatureFlagResult("checkout")
            assertNotNull(result)
            assertTrue(result.enabled)
            assertEquals("blue", result.variant)
            assertNull(result.payload)
            assertEquals(mapOf<String, Any>("checkout" to "blue", "beta-ui" to true), sut.getFeatureFlags())
            assertEquals(mapOf("color" to "green"), sut.getFeatureFlagPayload("beta-ui"))
            assertTrue(logs.any { "checkout" in it && "malformed" in it }, "logs for input '$input': $logs")

            // the cache holds no raw string either, so a later launch reads no payload
            assertNull(getSut(host = "http://127.0.0.1:1/").getFeatureFlagPayload("checkout"))
        }
    }

    @Test
    fun `a malformed payload cached by 3x reads as null after the upgrade`() {
        fun metadata(payload: String?) = FeatureFlagMetadata(id = 1, payload = payload, version = 1)
        val asObjects =
            mapOf<String, Any>(
                "checkout" to FeatureFlag("checkout", true, "blue", metadata("hello"), null),
                "beta-ui" to FeatureFlag("beta-ui", true, null, metadata("{\"color\":\"green\"}"), null),
            )
        val asStoredJson =
            mapOf<String, Any>(
                "checkout" to mapOf("key" to "checkout", "metadata" to mapOf("payload" to "hello")),
                "beta-ui" to mapOf("key" to "beta-ui", "metadata" to mapOf("payload" to "{\"color\":\"green\"}")),
            )
        for (cachedFlags in listOf(asObjects, asStoredJson)) {
            preferences.clear()
            preferences.setValue(FLAGS, cachedFlags)
            preferences.setValue(FEATURE_FLAGS, mapOf("checkout" to "blue", "beta-ui" to true))
            preferences.setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "hello", "beta-ui" to mapOf("color" to "green")))

            val sut = getSut(host = "http://127.0.0.1:1/")

            assertNull(sut.getFeatureFlagResult("checkout")?.payload)
            assertEquals("blue", sut.getFeatureFlagResult("checkout")?.variant)
            assertEquals(mapOf("color" to "green"), sut.getFeatureFlagResult("beta-ui")?.payload)
        }
    }

    @Test
    fun `a cache without flag details keeps its payloads`() {
        preferences.setValue(FEATURE_FLAGS, mapOf("beta-ui" to true))
        preferences.setValue(FEATURE_FLAGS_PAYLOAD, mapOf("beta-ui" to mapOf("color" to "green")))

        val sut = getSut(host = "http://127.0.0.1:1/")

        assertEquals(mapOf("color" to "green"), sut.getFeatureFlagResult("beta-ui")?.payload)
    }

    @Test
    fun `valid JSON payloads keep their decoded value`() {
        val sut =
            loadFlagsWithPayloads(
                mapOf(
                    "string" to "\"hello\"",
                    "empty" to "\"\"",
                    "false" to "false",
                    "zero" to "0",
                    "null" to "null",
                    "object" to "{\"color\":\"green\"}",
                    "array" to "[1,false]",
                ),
            )

        assertEquals("hello", sut.getFeatureFlagPayload("string"))
        assertEquals("", sut.getFeatureFlagPayload("empty"))
        assertEquals(false, sut.getFeatureFlagPayload("false"))
        assertEquals(0, sut.getFeatureFlagPayload("zero"))
        assertNull(sut.getFeatureFlagPayload("null"))
        assertEquals(mapOf("color" to "green"), sut.getFeatureFlagPayload("object"))
        assertEquals(listOf(1, false), sut.getFeatureFlagPayload("array"))
    }

    @Test
    fun `bootstrapped string payloads are not JSON-decoded again`() {
        for (payload in listOf("hello", "123", "true")) {
            val sut =
                getSut(
                    host = "http://127.0.0.1:1/",
                    bootstrap =
                        PostHogBootstrapConfig(
                            featureFlags = mapOf("beta-ui" to "variant-a"),
                            featureFlagPayloads = mapOf("beta-ui" to payload),
                        ),
                )

            assertEquals(payload, sut.getFeatureFlagResult("beta-ui")?.payload)
        }
    }

    private val linkedFlagFlagsBody = File("src/test/resources/json/basic-flags-v2-no-errors.json").readText()

    private fun linkedFlagServer(
        configBody: String = "",
        flagsResponse: () -> MockResponse = {
            MockResponse().setBody(
                linkedFlagFlagsBody,
            )
        },
    ) = servers.create().apply {
        dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when {
                        request.path?.startsWith("/flags") == true -> flagsResponse()
                        request.path?.endsWith("/config") == true -> MockResponse().setBody(configBody)
                        else -> MockResponse().setBody("")
                    }
            }
        start()
    }

    private fun noReportSut(
        host: String,
        calls: MutableList<Pair<String, Any?>> = CopyOnWriteArrayList(),
        cachePreferences: PostHogPreferences = preferences,
    ): PostHogRemoteConfig =
        getSut(host, cachePreferences = cachePreferences, featureFlagCalledProvider = { key, value -> calls.add(key to value) })

    @Test
    fun `quota limited flags response does not report the linked flag and keeps the cached flags`() {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/s/", "linkedFlag" to "4535-funnel-bar-viz"))
        preferences.setValue(FEATURE_FLAGS, mapOf("4535-funnel-bar-viz" to true))
        val quotaLimited = File("src/test/resources/json/basic-flags-quota-limited.json").readText()
        val http = linkedFlagServer(flagsResponse = { MockResponse().setBody(quotaLimited) })
        val calls = CopyOnWriteArrayList<Pair<String, Any?>>()
        val sut = noReportSut(http.url("/").toString(), calls)

        sut.loadFeatureFlags("user", null, null)
        executor.awaitExecution()

        assertTrue(calls.isEmpty())
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz", defaultValue = false))
    }

    @Test
    fun `preload does not report the linked flag from the cached flags`() {
        preferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/s/", "linkedFlag" to "4535-funnel-bar-viz"))
        preferences.setValue(FEATURE_FLAGS, mapOf("4535-funnel-bar-viz" to true))
        val calls = CopyOnWriteArrayList<Pair<String, Any?>>()

        val sut = noReportSut("http://localhost/", calls)

        assertTrue(sut.isSessionReplayFlagActive())
        assertTrue(calls.isEmpty())
    }

    private class ThrowingFlagsPreferences(
        private val delegate: PostHogPreferences,
    ) : PostHogPreferences by delegate {
        @Volatile
        var armed = false

        override fun setValue(
            key: String,
            value: Any,
        ) {
            if (armed && key == FEATURE_FLAGS) throw IllegalStateException("disk full")
            delegate.setValue(key, value)
        }
    }

    @Test
    fun `flags load marks flags loaded from remote even when persisting the flags throws`() {
        val throwing = ThrowingFlagsPreferences(PostHogMemoryPreferences())
        val http = linkedFlagServer()
        val sut = noReportSut(http.url("/").toString(), cachePreferences = throwing)
        throwing.armed = true

        sut.loadFeatureFlags("user", null, null)
        executor.awaitExecution()

        assertTrue(sut.hasLoadedFeatureFlagsFromRemote())
    }

    @Test
    fun `config without flags does not report the linked flag`() {
        val http =
            linkedFlagServer(
                configBody = """{"sessionRecording":{"endpoint":"/s/","linkedFlag":"4535-funnel-bar-viz"},"hasFeatureFlags":false}""",
            )
        val calls = CopyOnWriteArrayList<Pair<String, Any?>>()
        val sut = noReportSut(http.url("/").toString(), calls)

        sut.loadFeatureFlags("user", null, null)
        executor.awaitExecution()
        sut.loadRemoteConfig("user", null, null)
        executor.awaitExecution()

        assertTrue(sut.isSessionReplayFlagActive())
        assertTrue(calls.isEmpty())
    }

    private fun loadFlagsAcrossClear(heldResponse: MockResponse): Int {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        responseGates.add(release)
        val http =
            servers.create().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            arrived.countDown()
                            release.await(5, TimeUnit.SECONDS)
                            return heldResponse
                        }
                    }
                start()
            }
        val notifyCount = AtomicInteger(0)
        val sut = getSut(host = http.url("/").toString(), onRemoteConfigLoaded = { notifyCount.incrementAndGet() })
        val loaded = CountDownLatch(1)

        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { loaded.countDown() },
        )
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        sut.clear()
        release.countDown()
        assertTrue(loaded.await(5, TimeUnit.SECONDS))

        assertFalse(sut.hasRemoteConfigFetched())
        return notifyCount.get()
    }

    @Test
    fun `an empty flags response requested before clear does not resolve the remote config`() {
        assertEquals(0, loadFlagsAcrossClear(MockResponse().setBody("")))
    }

    @Test
    fun `a failed flags request made before clear does not resolve the remote config`() {
        assertEquals(0, loadFlagsAcrossClear(MockResponse().setResponseCode(400)))
    }

    @Test
    fun `a remote config load whose nested flags request crosses clear does not resolve the remote config`() {
        val remoteConfigResponse = File("src/test/resources/json/basic-remote-config.json").readText()
        val flagsArrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        responseGates.add(release)
        val http =
            servers.create().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.path?.contains("/flags") != true) return MockResponse().setBody(remoteConfigResponse)
                            flagsArrived.countDown()
                            release.await(5, TimeUnit.SECONDS)
                            return MockResponse().setBody(responseFlagsApi)
                        }
                    }
                start()
            }
        val notifyCount = AtomicInteger(0)
        val sut = getSut(host = http.url("/").toString(), onRemoteConfigLoaded = { notifyCount.incrementAndGet() })

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        assertTrue(flagsArrived.await(5, TimeUnit.SECONDS))
        sut.clear()
        release.countDown()
        executor.shutdownAndAwaitTermination()

        assertFalse(sut.hasRemoteConfigFetched())
        assertEquals(0, notifyCount.get())
    }

    @Test
    fun `a flag read between a stale cache write and its undo doesn't keep the previous identity's flags`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        lateinit var sut: PostHogRemoteConfig
        var armed = false
        var resetting = false
        // stands in for reset() landing before the cache writes and a flag getter hydrating from them
        val prefs =
            object : PostHogPreferences by preferences {
                override fun setValue(
                    key: String,
                    value: Any,
                ) {
                    if (armed && key == FEATURE_FLAGS_PAYLOAD) {
                        armed = false
                        resetting = true
                        sut.clear()
                        resetting = false
                        preferences.setValue(key, value)
                        sut.getFeatureFlag("4535-funnel-bar-viz")
                        return
                    }
                    preferences.setValue(key, value)
                }

                override fun remove(key: String) {
                    if (!resetting) preferences.remove(key)
                }
            }
        sut = getSut(host = http.url("/").toString(), cachePreferences = prefs)
        armed = true

        val loaded = CountDownLatch(1)
        sut.loadFeatureFlags(
            "my_identify",
            anonymousId = "anonId",
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { loaded.countDown() },
        )
        assertTrue(loaded.await(5, TimeUnit.SECONDS))

        assertNull(sut.getFeatureFlag("4535-funnel-bar-viz"))
        assertNull(preferences.getValue(FEATURE_FLAGS))
        http.shutdown()
    }

    private fun gatedRemoteConfigServer(
        arrived: CountDownLatch,
        release: CountDownLatch,
        response: () -> MockResponse,
    ) = servers.create().apply {
        responseGates.add(release)
        dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path?.contains("/config") != true) return MockResponse().setBody(responseFlagsApi)
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return response()
                }
            }
        start()
    }

    @Test
    fun `a failed remote config load that crosses clear does not resolve the remote config`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = gatedRemoteConfigServer(arrived, release) { MockResponse().setResponseCode(500) }
        val notifyCount = AtomicInteger(0)
        val sut = getSut(host = http.url("/").toString(), onRemoteConfigLoaded = { notifyCount.incrementAndGet() })

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        sut.clear()
        release.countDown()
        executor.shutdownAndAwaitTermination()

        assertEquals(0, notifyCount.get())
        assertTrue(sut.shouldRetryRemoteConfig())
    }

    @Test
    fun `an offline remote config load queued before clear does not resolve the remote config`() {
        val http = mockHttp()
        lateinit var sut: PostHogRemoteConfig
        val notifyCount = AtomicInteger(0)
        sut =
            getSut(
                host = http.url("/").toString(),
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean {
                            sut.clear()
                            return false
                        }
                    },
                onRemoteConfigLoaded = { notifyCount.incrementAndGet() },
            )

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertEquals(0, notifyCount.get())
        http.shutdown()
    }

    @Test
    fun `a remote config load that crosses clear is requested again`() {
        val remoteConfigResponse = File("src/test/resources/json/basic-remote-config.json").readText()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = gatedRemoteConfigServer(arrived, release) { MockResponse().setBody(remoteConfigResponse) }
        val sut = getSut(host = http.url("/").toString())

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        sut.clear()
        release.countDown()
        executor.shutdownAndAwaitTermination()

        assertTrue(sut.shouldRetryRemoteConfig())
    }

    @Test
    fun `a remote config retry after reset preserves unconsumed newly registerable push app ids`() {
        val body = """{"hasFeatureFlags":false,"push":{"appIds":["com.example.app"]}}"""
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val http =
            servers.create().apply {
                responseGates.add(release)
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (first.compareAndSet(true, false)) {
                                arrived.countDown()
                                release.await(5, TimeUnit.SECONDS)
                            }
                            return MockResponse().setBody(body)
                        }
                    }
                start()
            }
        var consumed: Set<String> = emptySet()
        lateinit var sut: PostHogRemoteConfig
        sut =
            getSut(
                host = http.url("/").toString(),
                onRemoteConfigLoaded = {
                    if (sut.hasRemoteConfigFetched()) {
                        consumed = sut.consumeNewlyRegisterablePushAppIds()
                    }
                },
            )

        sut.loadRemoteConfig("my_identify", anonymousId = "anonId", emptyMap())
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        sut.clear()
        release.countDown()
        executor.awaitExecution()

        assertTrue(sut.shouldRetryRemoteConfig())
        sut.loadRemoteConfig("new_anon", anonymousId = "new_anon", emptyMap())
        executor.awaitExecution()

        assertEquals(setOf("com.example.app"), consumed)
        assertNull(preferences.getValue(PUSH))
    }

    @Test
    fun `an offline feature flags load queued before clear does not resolve the remote config`() {
        val http = mockHttp()
        lateinit var sut: PostHogRemoteConfig
        val notifyCount = AtomicInteger(0)
        sut =
            getSut(
                host = http.url("/").toString(),
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean {
                            sut.clear()
                            return false
                        }
                    },
                onRemoteConfigLoaded = { notifyCount.incrementAndGet() },
            )

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        executor.shutdownAndAwaitTermination()

        assertEquals(0, notifyCount.get())
        http.shutdown()
    }

    @Test
    fun `an in flight flags response dropped by reset logs the drop`() {
        val release = CountDownLatch(1)
        val http = gatedFlagsServer(release)
        val sut = getSut(host = http.url("/").toString())
        val logs = CopyOnWriteArrayList<String>()
        config!!.logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    logs.add(message)
                }

                override fun isEnabled() = true
            }

        sut.loadFeatureFlags("my_identify", anonymousId = "anonId", emptyMap())
        assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        sut.clear()
        release.countDown()
        executor.awaitExecution()

        assertTrue(sut.getFeatureFlags().isNullOrEmpty())
        assertTrue(
            logs.contains("Dropping a feature flags response requested before reset."),
            "logs were: $logs",
        )
    }

    @Test
    fun `a stale request on a multi threaded executor does not replace a newer pending reload`() {
        assertStaleRequestLeavesTheNewerPendingReload(staleQueuesFirst = false)
    }

    @Test
    fun `a newer pending reload on a multi threaded executor does not carry a stale request's callbacks`() {
        assertStaleRequestLeavesTheNewerPendingReload(staleQueuesFirst = true)
    }

    private fun assertStaleRequestLeavesTheNewerPendingReload(staleQueuesFirst: Boolean) {
        val pool = Executors.newFixedThreadPool(3, PostHogThreadFactory("Test")).also { extraExecutors.add(it) }
        val release = CountDownLatch(1)
        val http = gatedFlagsServer(release)
        val calls = AtomicInteger(0)
        val staleEntered = CountDownLatch(1)
        val staleRelease = CountDownLatch(1)
        val firstQueued = CountDownLatch(1)
        val queuedTwice = CountDownLatch(2)
        val localConfig =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                cachePreferences = preferences
                // Parks the second (pre-reset) request before it reaches the pending slot.
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected(): Boolean {
                            if (calls.incrementAndGet() == 2) {
                                staleEntered.countDown()
                                staleRelease.await(5, TimeUnit.SECONDS)
                            }
                            return true
                        }
                    }
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) {
                            if (message.contains("queuing reload")) {
                                firstQueued.countDown()
                                queuedTwice.countDown()
                            }
                        }

                        override fun isEnabled() = true
                    }
            }
        val sut =
            PostHogRemoteConfig(
                localConfig,
                PostHogApi(localConfig),
                executor = pool,
                defaultPersonPropertiesProvider = { emptyMap() },
            ).also { clients.add(it) }
        val staleCallback = LinkedBlockingQueue<Boolean>()
        val postResetCallback = LinkedBlockingQueue<Boolean>()

        sut.loadFeatureFlags("userA", anonymousId = null, emptyMap())
        assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        sut.loadFeatureFlags(
            "userA",
            anonymousId = null,
            emptyMap(),
            onFeatureFlags = PostHogFeatureFlagsCallback { staleCallback.add(it.errorsLoading) },
        )
        assertTrue(staleEntered.await(5, TimeUnit.SECONDS))
        sut.clear()
        val loadPostReset = {
            sut.loadFeatureFlags(
                "userB",
                anonymousId = null,
                emptyMap(),
                onFeatureFlags = PostHogFeatureFlagsCallback { postResetCallback.add(it.errorsLoading) },
            )
        }
        if (staleQueuesFirst) {
            staleRelease.countDown()
            assertTrue(firstQueued.await(5, TimeUnit.SECONDS))
            loadPostReset()
        } else {
            loadPostReset()
            assertTrue(firstQueued.await(5, TimeUnit.SECONDS))
            staleRelease.countDown()
        }
        assertTrue(queuedTwice.await(5, TimeUnit.SECONDS))
        release.countDown()

        assertEquals(true, staleCallback.poll(5, TimeUnit.SECONDS))
        assertEquals(false, postResetCallback.poll(5, TimeUnit.SECONDS))
        pool.shutdownAndAwaitTermination()
        assertEquals(2, http.requestCount, "the post-reset reload must be requested")
        assertTrue(staleCallback.isEmpty())
        assertTrue(postResetCallback.isEmpty())
    }
}
