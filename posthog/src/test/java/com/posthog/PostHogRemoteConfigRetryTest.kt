package com.posthog

import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// https://github.com/PostHog/posthog-android/issues/1037, based on the reporter's repro.
internal class PostHogRemoteConfigRetryTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private val queueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestQueue"))
    private val replayQueueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestReplayQueue"))
    private val remoteConfigExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestRemoteConfig"))
    private val cachedEventsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestCachedEvents"))
    private val http = MockWebServer()
    private val paths = CopyOnWriteArrayList<String>()
    private var clients = mutableListOf<PostHogInterface>()

    @Volatile
    private var configFails = false

    private val remoteConfigBody = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
    private val flagsBody = File("src/test/resources/json/basic-flags-v2-no-errors.json").readText()

    private val network =
        object : PostHogNetworkStatus {
            @Volatile
            var connected = true
            val callbacks = CopyOnWriteArrayList<() -> Unit>()

            override fun isConnected(): Boolean = connected

            override fun register(callback: () -> Unit) {
                callbacks.add(callback)
            }

            fun comeBack() {
                connected = true
                callbacks.forEach { it() }
            }
        }

    private val configRequests: Int get() = paths.count { it.contains("/config") }

    private fun setup(replay: PostHogSessionReplayHandlerFake): PostHogInterface {
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path ?: ""
                    paths.add(path)
                    return when {
                        path.contains("/config") && configFails -> MockResponse().setResponseCode(500)
                        path.contains("/config") -> MockResponse().setBody(remoteConfigBody)
                        path.startsWith("/flags") -> MockResponse().setBody(flagsBody)
                        else -> MockResponse().setBody("")
                    }
                }
            }
        http.start()
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = File(tmpDir.root, "events").absolutePath
                replayStoragePrefix = File(tmpDir.root, "snapshots").absolutePath
                cachePreferences = PostHogMemoryPreferences()
                sessionReplay = true
                networkStatus = network
                addIntegration(replay)
            }
        return PostHog.withInternal(
            config,
            queueExecutor,
            replayQueueExecutor,
            remoteConfigExecutor,
            cachedEventsExecutor,
            true,
        ).also { clients.add(it) }
    }

    @AfterTest
    fun tearDown() {
        clients.forEach { it.close() }
        listOf(queueExecutor, replayQueueExecutor, remoteConfigExecutor, cachedEventsExecutor).forEach {
            it.shutdownAndAwaitTermination()
        }
        http.shutdown()
        PostHogSessionManager.endSession()
    }

    @Test
    fun `offline first launch requests the remote config when the network comes back and starts replay`() {
        network.connected = false
        val replay = PostHogSessionReplayHandlerFake(false)
        val sut = setup(replay)
        remoteConfigExecutor.awaitExecution()
        sut.reloadRemoteConfigIfNotLoaded()
        remoteConfigExecutor.awaitExecution()
        assertEquals(0, configRequests)
        assertFalse(replay.startCalled)

        network.comeBack()
        remoteConfigExecutor.awaitExecution()

        assertEquals(1, configRequests)
        assertTrue(replay.startCalled)
        assertTrue(sut.isSessionReplayActive())
    }

    @Test
    fun `a failed first remote config is requested again on retry`() {
        configFails = true
        val replay = PostHogSessionReplayHandlerFake(false)
        val sut = setup(replay)
        remoteConfigExecutor.awaitExecution()
        assertFalse(replay.startCalled)

        configFails = false
        sut.reloadRemoteConfigIfNotLoaded()
        remoteConfigExecutor.awaitExecution()

        assertEquals(2, configRequests)
        assertTrue(replay.startCalled)
    }

    @Test
    fun `flags listeners hear about a successful retry but not a failed one`() {
        configFails = true
        val sut = setup(PostHogSessionReplayHandlerFake(false))
        remoteConfigExecutor.awaitExecution()
        val errorsLoading = CopyOnWriteArrayList<Boolean>()
        sut.onFeatureFlags { errorsLoading.add(it.errorsLoading) }
        remoteConfigExecutor.awaitExecution()

        sut.reloadRemoteConfigIfNotLoaded()
        remoteConfigExecutor.awaitExecution()
        configFails = false
        sut.reloadRemoteConfigIfNotLoaded()
        remoteConfigExecutor.awaitExecution()

        assertEquals(listOf(true, false), errorsLoading.toList())
    }

    @Test
    fun `a loaded remote config is not requested again`() {
        val sut = setup(PostHogSessionReplayHandlerFake(false))
        remoteConfigExecutor.awaitExecution()

        network.comeBack()
        sut.reloadRemoteConfigIfNotLoaded()
        remoteConfigExecutor.awaitExecution()

        assertEquals(1, configRequests)
    }
}
