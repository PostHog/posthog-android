package com.posthog.internal.replay

import com.posthog.PROJECT_TOKEN
import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.PostHogEncryption
import com.posthog.PostHogEvent
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.PostHogSessionReplayHandlerFake
import com.posthog.TestHttpServers
import com.posthog.TestPostHogContext
import com.posthog.assertRetained
import com.posthog.awaitExecution
import com.posthog.awaitReplayWrites
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import com.posthog.shutdownAndAwaitTermination
import com.posthog.unGzip
import com.posthog.whileReplayQueueBlocked
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogReplayNetworkStateTest {
    @get:Rule
    val tmpDir: TemporaryFolder = TemporaryFolder()

    @get:Rule
    val httpServers: TestHttpServers = TestHttpServers()

    private val queueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestQueue"))
    private val replayQueueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestReplayQueue"))
    private val logsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestLogsQueue"))
    private val aiExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestAiQueue"))
    private val remoteConfigExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestRemoteConfig"))
    private val cachedEventsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestCachedEvents"))
    private val clients = mutableListOf<PostHogInterface>()
    private val processors = mutableListOf<PostHogReplayNetworkCaptureProcessor>()
    private val serializer = PostHogSerializer(PostHogConfig(PROJECT_TOKEN))

    @AfterTest
    fun tearDown() {
        PostHog.setReplayNetworkMirrorStateListener(null)
        PostHog.close()
        PostHog.resetSharedInstance()
        clients.forEach { it.close() }
        processors.forEach { it.shutdown() }
        listOf(
            queueExecutor,
            replayQueueExecutor,
            logsExecutor,
            aiExecutor,
            remoteConfigExecutor,
            cachedEventsExecutor,
        ).forEach { it.shutdownAndAwaitTermination() }
        PostHogSessionManager.endSession()
        tmpDir.root.deleteRecursively()
    }

    private fun newProcessor(): PostHogReplayNetworkCaptureProcessor = PostHogReplayNetworkCaptureProcessor().also { processors.add(it) }

    private fun createSut(
        http: MockWebServer,
        replayInitiallyActive: Boolean = true,
        networkTimingEnabled: Boolean = true,
        recordHeaders: Boolean = true,
        recordBody: Boolean = true,
        replayHandler: PostHogIntegration = PostHogSessionReplayHandlerFake(replayInitiallyActive),
        replayExecutor: ExecutorService = replayQueueExecutor,
        configure: PostHogConfig.() -> Unit = {},
    ): PostHog {
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to networkTimingEnabled))
                setValue(
                    SESSION_REPLAY,
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to
                            mapOf(
                                "recordHeaders" to recordHeaders,
                                "recordBody" to recordBody,
                            ),
                    ),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                context = TestPostHogContext()
                sessionReplay = replayInitiallyActive
                addIntegration(replayHandler)
                configure()
            }
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
                logsExecutor = logsExecutor,
                aiExecutor = aiExecutor,
            ) as PostHog
        clients.add(sut)
        return sut
    }

    private class HeldRecord(
        val countsTowardRecordCap: Boolean,
        val onConsumed: () -> Unit,
    )

    private class HoldingReplayHandler(
        private val fake: PostHogSessionReplayHandlerFake = PostHogSessionReplayHandlerFake(true),
    ) : PostHogIntegration by fake, PostHogSessionReplayHandler by fake {
        val held = CopyOnWriteArrayList<HeldRecord>()
        var onCapture: () -> Boolean = { true }

        override fun captureReplayEvents(
            events: List<RREvent>,
            sessionId: String?,
            dropOnNonExplicitStop: Boolean,
            onConsumed: (() -> Unit)?,
            expectedStopGeneration: Long?,
            countsTowardRecordCap: Boolean,
        ): Boolean {
            held.add(HeldRecord(countsTowardRecordCap, assertNotNull(onConsumed)))
            return onCapture()
        }
    }

    private val offline =
        object : PostHogNetworkStatus {
            override fun isConnected(): Boolean = false
        }

    private class RecordingExecutor(
        private val delegate: ExecutorService,
    ) : ExecutorService by delegate {
        val executed = AtomicInteger(0)
        val acceptedBeforeRejecting = AtomicInteger(Int.MAX_VALUE)

        override fun execute(command: Runnable) {
            if (acceptedBeforeRejecting.getAndDecrement() <= 0) {
                throw RejectedExecutionException("rejected")
            }
            executed.incrementAndGet()
            delegate.execute(command)
        }
    }

    private fun awaitReplayWrites() = replayQueueExecutor.awaitReplayWrites()

    private fun whileReplayQueueBlocked(
        awaitWrites: Boolean = true,
        block: () -> Unit,
    ) = replayQueueExecutor.whileReplayQueueBlocked(awaitWrites, block)

    private fun snapshotFiles(sut: PostHog): Int {
        val config = assertNotNull(sut.getConfig<PostHogConfig>())
        return File(assertNotNull(config.replayStoragePrefix), config.projectToken).listFiles()?.size ?: 0
    }

    private fun directCaptureHandler() = HoldingReplayHandler().apply { onCapture = { false } }

    private fun assertBodyBytesFreedAfterDirectCapture(
        expectedFiles: Int,
        bytesWhileQueueBlocked: Long = 1_000L,
        configure: PostHogConfig.() -> Unit,
    ) {
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                configure()
            }

        whileReplayQueueBlocked {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(1_000)))
            assertRetained(sut.networkProcessor, records = 0, bytes = bytesWhileQueueBlocked)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(expectedFiles, snapshotFiles(sut))
    }

    private val PostHog.networkProcessor: PostHogReplayNetworkCaptureProcessor
        get() = assertNotNull(getConfig<PostHogConfig>()).replayNetworkCaptureProcessor

    private fun PostHog.captureWrapperRecord(
        vararg payload: Pair<String, Any>,
        startState: PostHogWrapperNetworkStartState = PostHogWrapperNetworkStartState.ACTIVE,
        headersDisableGenerationAtStart: Long? = null,
        bodyDisableGenerationAtStart: Long? = null,
    ): Boolean {
        val mirror = getReplayNetworkMirrorState()
        return captureWrapperNetworkReplayRecord(
            requestItem =
                mapOf(
                    "name" to "https://api.example.com/wrapper",
                    "method" to "POST",
                    "timestamp" to 1_000L,
                    "duration" to 10L,
                ) + payload,
            eventTimestamp = 1_010L,
            startState = startState,
            replayActivationGenerationAtStart = mirror.replayActivationGeneration,
            stopGenerationAtStart = mirror.stopGeneration,
            networkLifecycleGenerationAtStart = mirror.networkLifecycleGeneration,
            headersDisableGenerationAtStart = headersDisableGenerationAtStart,
            bodyDisableGenerationAtStart = bodyDisableGenerationAtStart,
        )
    }

    private fun PostHog.loadNetworkPayloadCapture(
        http: MockWebServer,
        recordHeaders: Boolean,
        recordBody: Boolean,
    ) {
        http.enqueue(
            MockResponse().setBody(
                """{"capturePerformance":{"network_timing":true},"sessionRecording":{"endpoint":"/s/",""" +
                    """"networkPayloadCapture":{"recordHeaders":$recordHeaders,"recordBody":$recordBody}}}""",
            ),
        )
        val loaded = CountDownLatch(1)
        assertNotNull(getConfig<PostHogConfig>()?.remoteConfigHolder).loadRemoteConfig(
            distinctId = distinctId(),
            anonymousId = null,
            groups = null,
            internalOnFeatureFlags = { loaded.countDown() },
        )
        assertTrue(loaded.await(5, TimeUnit.SECONDS))
    }

    private fun body(bytes: Long): String = "a".repeat(bytes.toInt())

    @Suppress("UNCHECKED_CAST")
    private fun takeSnapshotNetworkRequests(http: MockWebServer): List<Map<String, Any?>> {
        val recorded: RecordedRequest = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/s/", recorded.path)
        val events = serializer.deserialize<List<Map<String, Any?>>>(recorded.body.unGzip().reader())
        val snapshot = events.single()
        assertEquals("\$snapshot", snapshot["event"])
        val props = snapshot["properties"] as Map<String, Any?>
        val snapshotData = props["\$snapshot_data"] as List<Map<String, Any?>>
        val pluginEvent = snapshotData.single()
        val data = pluginEvent["data"] as Map<String, Any?>
        assertEquals("rrweb/network@1", data["plugin"])
        val payload = data["payload"] as Map<String, Any?>
        return payload["requests"] as List<Map<String, Any?>>
    }

    @Test
    fun `state initializes at zero and tracks explicit stop before activation`() {
        val state = PostHogReplayNetworkState()

        assertEquals(0L, state.getReplayActivationGeneration())
        assertEquals(0L, state.getStopGeneration())
        assertFalse(state.isExplicitlyStopped())
        assertFalse(state.isSessionRotationInProgress())
        assertFalse(state.isContinuousReplayActiveNow(currentlyActiveFromInstance = false))

        state.onExplicitStop()

        assertTrue(state.isExplicitlyStopped())
        assertEquals(0L, state.getReplayActivationGeneration())
        assertEquals(1L, state.getStopGeneration())

        state.onStartRequested()
        assertFalse(state.isExplicitlyStopped())
        assertEquals(0L, state.getReplayActivationGeneration())
        assertEquals(1L, state.getStopGeneration())

        state.onReplayActivated()
        assertFalse(state.isExplicitlyStopped())
        assertEquals(1L, state.getReplayActivationGeneration())
        assertEquals(1L, state.getStopGeneration())
        assertTrue(state.isContinuousReplayActiveNow(currentlyActiveFromInstance = true))

        state.onReplayActivated()
        assertEquals(1L, state.getReplayActivationGeneration())
        assertEquals(1L, state.getStopGeneration())
    }

    @Test
    fun `automatic session rotation preserves continuous replay and generations when resumed`() {
        val state = PostHogReplayNetworkState()
        state.onReplayActivated()
        val snapshotBeforeRotation = state.captureStartSnapshot(currentlyActiveFromInstance = true)
        assertTrue(snapshotBeforeRotation.replayActiveAtStart)
        assertEquals(1L, snapshotBeforeRotation.activationGenerationAtStart)
        assertEquals(0L, snapshotBeforeRotation.stopGenerationAtStart)

        state.beginSessionRotation()
        assertTrue(state.isSessionRotationInProgress())
        assertTrue(state.isContinuousReplayActiveNow(currentlyActiveFromInstance = false))
        assertFalse(state.hasReplayStoppedSince(snapshotBeforeRotation, currentlyActiveFromInstance = false))

        val midRotationSnapshot = state.captureStartSnapshot(currentlyActiveFromInstance = false)
        assertTrue(midRotationSnapshot.replayActiveAtStart)
        assertEquals(1L, midRotationSnapshot.activationGenerationAtStart)
        assertEquals(0L, midRotationSnapshot.stopGenerationAtStart)

        state.completeSessionRotation(resumed = true)
        assertFalse(state.isSessionRotationInProgress())
        assertEquals(1L, state.getReplayActivationGeneration())
        assertEquals(0L, state.getStopGeneration())
        assertFalse(state.hasReplayStoppedSince(snapshotBeforeRotation, currentlyActiveFromInstance = true))
    }

    @Test
    fun `failed session rotation increments stopGeneration and marks in-flight snapshot stopped`() {
        val state = PostHogReplayNetworkState()
        state.onReplayActivated()
        val snapshot = state.captureStartSnapshot(currentlyActiveFromInstance = true)

        state.beginSessionRotation()
        assertTrue(state.isSessionRotationInProgress())

        state.completeSessionRotation(resumed = false)
        assertFalse(state.isSessionRotationInProgress())
        assertEquals(1L, state.getReplayActivationGeneration())
        assertEquals(1L, state.getStopGeneration())
        assertFalse(state.isContinuousReplayActiveNow(currentlyActiveFromInstance = false))
        assertTrue(state.hasReplayStoppedSince(snapshot, currentlyActiveFromInstance = false))
    }

    @Test
    fun `mirror listener receives initial push and subsequent transitions without propagating listener errors`() {
        val state = PostHogReplayNetworkState()
        state.bindStateSupplier {
            PostHogReplayNetworkMirrorState(
                replayActive = state.getReplayActivationGeneration() > state.getStopGeneration() && !state.isExplicitlyStopped(),
                explicitlyStopped = state.isExplicitlyStopped(),
                replayActivationGeneration = state.getReplayActivationGeneration(),
                stopGeneration = state.getStopGeneration(),
                networkLifecycleGeneration = 7L,
                captureNetworkTimingRemotely = true,
                captureNetworkHeadersRemotely = true,
                captureNetworkBodyRemotely = false,
            )
        }

        val updates = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
        state.setMirrorListener { updates.add(it) }
        assertEquals(1, updates.size)
        assertFalse(updates.last().replayActive)
        assertEquals(0L, updates.last().stopGeneration)

        state.onExplicitStop()
        assertEquals(2, updates.size)
        assertTrue(updates.last().explicitlyStopped)
        assertEquals(1L, updates.last().stopGeneration)

        state.onStartRequested()
        assertEquals(3, updates.size)
        assertFalse(updates.last().explicitlyStopped)

        state.onReplayActivated()
        assertEquals(4, updates.size)
        assertEquals(1L, updates.last().replayActivationGeneration)

        state.onReplayDeactivated()
        assertEquals(5, updates.size)
        assertEquals(2L, updates.last().stopGeneration)

        state.setMirrorListener { throw IllegalStateException("listener boom") }
        state.resetForSetup()
        assertEquals(1L, state.getReplayActivationGeneration())
        assertEquals(2L, state.getStopGeneration())
    }

    @Test
    fun `mirror state value equality and hashCode cover all fields`() {
        val a =
            PostHogReplayNetworkMirrorState(
                replayActive = true,
                explicitlyStopped = false,
                replayActivationGeneration = 3L,
                stopGeneration = 1L,
                networkLifecycleGeneration = 9L,
                captureNetworkTimingRemotely = true,
                captureNetworkHeadersRemotely = true,
                captureNetworkBodyRemotely = false,
            )
        val b =
            PostHogReplayNetworkMirrorState(
                replayActive = true,
                explicitlyStopped = false,
                replayActivationGeneration = 3L,
                stopGeneration = 1L,
                networkLifecycleGeneration = 9L,
                captureNetworkTimingRemotely = true,
                captureNetworkHeadersRemotely = true,
                captureNetworkBodyRemotely = false,
            )
        val c =
            PostHogReplayNetworkMirrorState(
                replayActive = true,
                explicitlyStopped = false,
                replayActivationGeneration = 3L,
                stopGeneration = 2L,
                networkLifecycleGeneration = 9L,
                captureNetworkTimingRemotely = true,
                captureNetworkHeadersRemotely = true,
                captureNetworkBodyRemotely = false,
            )

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertNotEquals(
            a,
            PostHogReplayNetworkMirrorState(
                replayActive = true,
                explicitlyStopped = false,
                replayActivationGeneration = 3L,
                stopGeneration = 1L,
                networkLifecycleGeneration = 9L,
                captureNetworkTimingRemotely = true,
                captureNetworkHeadersRemotely = true,
                captureNetworkBodyRemotely = false,
                optedOut = true,
            ),
        )
        listOf(1L to 0L, 0L to 1L).forEach { (headersDisableGeneration, bodyDisableGeneration) ->
            assertNotEquals(
                a,
                PostHogReplayNetworkMirrorState(
                    replayActive = true,
                    explicitlyStopped = false,
                    replayActivationGeneration = 3L,
                    stopGeneration = 1L,
                    networkLifecycleGeneration = 9L,
                    captureNetworkTimingRemotely = true,
                    captureNetworkHeadersRemotely = true,
                    captureNetworkBodyRemotely = false,
                    headersDisableGeneration = headersDisableGeneration,
                    bodyDisableGeneration = bodyDisableGeneration,
                ),
            )
        }
        assertTrue(a.toString().contains("replayActivationGeneration=3"))
        assertTrue(a.toString().contains("optedOut=false"))
    }

    @Test
    fun `processor executes tasks serially in FIFO order off the caller thread`() {
        val processor = newProcessor()
        val callerThread = Thread.currentThread()
        val order = CopyOnWriteArrayList<Int>()
        val workerThreads = CopyOnWriteArrayList<Thread>()

        assertTrue(
            processor.enqueue(100L) {
                workerThreads.add(Thread.currentThread())
                order.add(1)
                throw RuntimeException("task 1 error should be isolated")
            },
        )
        assertTrue(
            processor.enqueue(200L) {
                workerThreads.add(Thread.currentThread())
                order.add(2)
            },
        )
        assertTrue(
            processor.enqueue(300L) {
                workerThreads.add(Thread.currentThread())
                order.add(3)
            },
        )

        assertTrue(processor.awaitIdle())
        assertEquals(listOf(1, 2, 3), order.toList())
        assertEquals(3, workerThreads.size)
        workerThreads.forEach { thread ->
            assertNotEquals(callerThread, thread)
            assertEquals("PostHogReplayNetworkCaptureThread", thread.name)
        }
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `processor enforces 32-record cap and drops 33rd newest record without blocking`() {
        val processor = newProcessor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Int>()

        assertTrue(
            processor.enqueue(0L) {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                delivered.add(1)
            },
        )
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        for (index in 2..MAX_PENDING_NETWORK_CAPTURE_RECORDS) {
            assertTrue(
                processor.enqueue(0L) {
                    delivered.add(index)
                },
                "Expected record $index to be accepted",
            )
        }
        assertEquals(MAX_PENDING_NETWORK_CAPTURE_RECORDS, processor.pendingRecordCount)

        assertFalse(
            processor.enqueue(0L) {
                delivered.add(33)
            },
        )
        assertEquals(MAX_PENDING_NETWORK_CAPTURE_RECORDS, processor.pendingRecordCount)

        releaseFirst.countDown()
        assertTrue(processor.awaitIdle())
        assertEquals((1..MAX_PENDING_NETWORK_CAPTURE_RECORDS).toList(), delivered.toList())
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `processor enforces separate 1024-record cap for timing-only rows without consuming 32 payload slots`() {
        val processor = newProcessor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val deliveredTiming = CopyOnWriteArrayList<Int>()
        val deliveredPayload = CopyOnWriteArrayList<Int>()

        assertTrue(
            processor.enqueue(0L, countsTowardRecordCap = false) {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                deliveredTiming.add(1)
            },
        )
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        for (index in 2..MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS) {
            assertTrue(
                processor.enqueue(0L, countsTowardRecordCap = false) {
                    deliveredTiming.add(index)
                },
                "Expected timing-only record $index to be accepted",
            )
        }
        assertEquals(MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS, processor.pendingRecordCount)

        // 1,025th timing-only record is dropped.
        assertFalse(
            processor.enqueue(0L, countsTowardRecordCap = false) {
                deliveredTiming.add(MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS + 1)
            },
        )
        assertEquals(MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS, processor.pendingRecordCount)

        // All 32 payload/masked slots must remain available while 1,024 timing-only rows are pending.
        for (index in 1..MAX_PENDING_NETWORK_CAPTURE_RECORDS) {
            assertTrue(
                processor.enqueue(0L, countsTowardRecordCap = true) {
                    deliveredPayload.add(index)
                },
                "Expected payload record $index to be accepted independently of timing-only cap",
            )
        }
        assertEquals(
            MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS + MAX_PENDING_NETWORK_CAPTURE_RECORDS,
            processor.pendingRecordCount,
        )

        // 33rd payload/masked record is dropped.
        assertFalse(
            processor.enqueue(0L, countsTowardRecordCap = true) {
                deliveredPayload.add(MAX_PENDING_NETWORK_CAPTURE_RECORDS + 1)
            },
        )
        assertEquals(
            MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS + MAX_PENDING_NETWORK_CAPTURE_RECORDS,
            processor.pendingRecordCount,
        )

        releaseFirst.countDown()
        assertTrue(processor.awaitIdle())
        assertEquals((1..MAX_PENDING_TIMING_NETWORK_CAPTURE_RECORDS).toList(), deliveredTiming.toList())
        assertEquals((1..MAX_PENDING_NETWORK_CAPTURE_RECORDS).toList(), deliveredPayload.toList())
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `processor enforces 16MB body-byte cap and drops 17th 1MB record without blocking`() {
        val processor = newProcessor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Int>()
        val oneMegabyte = 1_000_000L

        assertTrue(
            processor.enqueue(oneMegabyte) {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                delivered.add(1)
            },
        )
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        for (index in 2..16) {
            assertTrue(
                processor.enqueue(oneMegabyte) {
                    delivered.add(index)
                },
                "Expected 1MB record $index to fit in 16MB cap",
            )
        }
        assertEquals(16, processor.pendingRecordCount)
        assertEquals(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES, processor.pendingBodyBytes)

        assertFalse(
            processor.enqueue(oneMegabyte) {
                delivered.add(17)
            },
        )
        assertEquals(16, processor.pendingRecordCount)
        assertEquals(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES, processor.pendingBodyBytes)

        releaseFirst.countDown()
        assertTrue(processor.awaitIdle())
        assertEquals((1..16).toList(), delivered.toList())
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `clearPending drops waiting tasks while preserving in-flight counter invariant`() {
        val processor = newProcessor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Int>()

        assertTrue(
            processor.enqueue(500_000L) {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                delivered.add(1)
            },
        )
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        assertTrue(processor.enqueue(300_000L) { delivered.add(2) })
        assertTrue(processor.enqueue(300_000L) { delivered.add(3) })
        assertTrue(processor.enqueue(300_000L) { delivered.add(4) })
        assertEquals(4, processor.pendingRecordCount)
        assertEquals(1_400_000L, processor.pendingBodyBytes)

        processor.clearPending()
        assertEquals(1, processor.pendingRecordCount)
        assertEquals(500_000L, processor.pendingBodyBytes)

        releaseFirst.countDown()
        assertTrue(processor.awaitIdle())
        assertEquals(listOf(1), delivered.toList())
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `processor shutdown rejects new tasks and prepareForSetup re-enables execution`() {
        val processor = newProcessor()
        val delivered = CopyOnWriteArrayList<Int>()

        processor.shutdown()
        assertFalse(processor.enqueue(10L) { delivered.add(1) })
        assertEquals(0, processor.pendingRecordCount)

        processor.prepareForSetup()
        assertTrue(processor.enqueue(10L) { delivered.add(2) })
        assertTrue(processor.awaitIdle())
        assertEquals(listOf(2), delivered.toList())
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `ACTIVE startState selectively strips headers or bodies when disabled remotely and requires start generations`() {
        val http = httpServers.mockHttp(total = 1)
        val sut =
            createSut(
                http = http,
                replayInitiallyActive = true,
                networkTimingEnabled = true,
                recordHeaders = true,
                recordBody = false,
            )

        val mirror = sut.getReplayNetworkMirrorState()
        assertTrue(mirror.captureNetworkHeadersRemotely)
        assertFalse(mirror.captureNetworkBodyRemotely)

        // Missing generations on ACTIVE or KNOWN_INACTIVE must fail closed.
        assertFalse(
            sut.captureWrapperNetworkReplayRecord(
                requestItem = mapOf("name" to "https://api.example.com/missing-act", "method" to "GET"),
                eventTimestamp = 1_000L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = null,
                stopGenerationAtStart = mirror.stopGeneration,
            ),
        )
        assertFalse(
            sut.captureWrapperNetworkReplayRecord(
                requestItem = mapOf("name" to "https://api.example.com/missing-stop", "method" to "GET"),
                eventTimestamp = 1_000L,
                startState = PostHogWrapperNetworkStartState.KNOWN_INACTIVE,
                stopGenerationAtStart = null,
            ),
        )

        assertTrue(
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/headers-only",
                        "method" to "POST",
                        "timestamp" to 1_000L,
                        "duration" to 15L,
                        "requestHeaders" to mapOf("accept" to "application/json"),
                        "responseHeaders" to mapOf("content-type" to "application/json"),
                        "requestBody" to "{\"secret\":\"no\"}",
                        "responseBody" to "{\"body\":\"no\"}",
                    ),
                eventTimestamp = 1_015L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = mirror.replayActivationGeneration,
                stopGenerationAtStart = mirror.stopGeneration,
                networkLifecycleGenerationAtStart = mirror.networkLifecycleGeneration,
            ),
        )
        replayQueueExecutor.awaitExecution()

        val recorded = takeSnapshotNetworkRequests(http).single()
        assertEquals(mapOf("accept" to "application/json"), recorded["requestHeaders"])
        assertEquals(mapOf("content-type" to "application/json"), recorded["responseHeaders"])
        assertFalse(recorded.containsKey("requestBody"))
        assertFalse(recorded.containsKey("responseBody"))

        sut.optOut()
        assertFalse(sut.getReplayNetworkMirrorState().replayActive)
        assertFalse(
            sut.captureWrapperNetworkReplayRecord(
                requestItem = mapOf("name" to "https://api.example.com/opted-out", "method" to "GET"),
                eventTimestamp = 2_000L,
                startState = PostHogWrapperNetworkStartState.UNKNOWN,
            ),
        )
    }

    @Test
    fun `Wrapper SDK treats unknown mirrored replay state as off and re-checks natively before queueing`() {
        val http = httpServers.mockHttp(total = 3)
        val sut =
            createSut(
                http = http,
                replayInitiallyActive = true,
                networkTimingEnabled = true,
                recordHeaders = true,
                recordBody = true,
            )
        PostHog.overrideSharedInstance(sut)

        val mirror = PostHog.getReplayNetworkMirrorState()
        assertTrue(mirror.replayActive)
        assertFalse(mirror.explicitlyStopped)
        assertEquals(1L, mirror.replayActivationGeneration)
        assertEquals(0L, mirror.stopGeneration)
        assertTrue(mirror.captureNetworkTimingRemotely)
        assertTrue(mirror.captureNetworkHeadersRemotely)
        assertTrue(mirror.captureNetworkBodyRemotely)

        // UNKNOWN start state: allowed as timing-only when replay never stopped (stopGeneration == 0),
        // stripping any payload fields as defense-in-depth.
        val unknownAccepted =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/unknown",
                        "method" to "POST",
                        "timestamp" to 1_000L,
                        "duration" to 50L,
                        "responseStatus" to 200,
                        "requestHeaders" to mapOf("x-test" to "1"),
                        "responseHeaders" to mapOf("content-type" to "application/json"),
                        "requestBody" to "{\"hello\":\"world\"}",
                        "responseBody" to "{\"ok\":true}",
                    ),
                eventTimestamp = 1_050L,
                startState = PostHogWrapperNetworkStartState.UNKNOWN,
            )
        assertTrue(unknownAccepted)
        replayQueueExecutor.awaitExecution()

        val unknownRecorded = takeSnapshotNetworkRequests(http).single()
        assertEquals("https://api.example.com/unknown", unknownRecorded["name"])
        assertEquals("POST", unknownRecorded["method"])
        assertFalse(unknownRecorded.containsKey("requestHeaders"))
        assertFalse(unknownRecorded.containsKey("responseHeaders"))
        assertFalse(unknownRecorded.containsKey("requestBody"))
        assertFalse(unknownRecorded.containsKey("responseBody"))

        val knownInactiveAccepted =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/known-inactive",
                        "method" to "GET",
                        "timestamp" to 2_000L,
                        "duration" to 40L,
                        "requestHeaders" to mapOf("x-test" to "1"),
                        "responseBody" to "{\"ok\":true}",
                    ),
                eventTimestamp = 2_040L,
                startState = PostHogWrapperNetworkStartState.KNOWN_INACTIVE,
                stopGenerationAtStart = mirror.stopGeneration,
                networkLifecycleGenerationAtStart = mirror.networkLifecycleGeneration,
            )
        assertTrue(knownInactiveAccepted)
        replayQueueExecutor.awaitExecution()

        val knownInactiveRecorded = takeSnapshotNetworkRequests(http).single()
        assertEquals("https://api.example.com/known-inactive", knownInactiveRecorded["name"])
        assertFalse(knownInactiveRecorded.containsKey("requestHeaders"))
        assertFalse(knownInactiveRecorded.containsKey("responseBody"))

        val activeAccepted =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/active",
                        "method" to "POST",
                        "timestamp" to 3_000L,
                        "duration" to 60L,
                        "requestHeaders" to mapOf("x-test" to "1"),
                        "responseHeaders" to mapOf("content-type" to "application/json"),
                        "requestBody" to "{\"hello\":\"world\"}",
                        "responseBody" to "{\"ok\":true}",
                    ),
                eventTimestamp = 3_060L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = mirror.replayActivationGeneration,
                stopGenerationAtStart = mirror.stopGeneration,
                networkLifecycleGenerationAtStart = mirror.networkLifecycleGeneration,
            )
        assertTrue(activeAccepted)
        replayQueueExecutor.awaitExecution()

        val activeRecorded = takeSnapshotNetworkRequests(http).single()
        assertEquals("https://api.example.com/active", activeRecorded["name"])
        assertEquals(mapOf("x-test" to "1"), activeRecorded["requestHeaders"])
        assertEquals("{\"ok\":true}", activeRecorded["responseBody"])
    }

    @Test
    fun `Wrapper SDK drops pre-sync requests when replay stopped before native receipt`() {
        val http = httpServers.mockHttp(total = 2)
        val sut =
            createSut(
                http = http,
                replayInitiallyActive = false,
                networkTimingEnabled = true,
                recordHeaders = false,
                recordBody = false,
            )
        PostHog.overrideSharedInstance(sut)

        val mirrorUpdates = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
        PostHog.setReplayNetworkMirrorStateListener { mirrorUpdates.add(it) }
        assertEquals(1, mirrorUpdates.size)
        assertFalse(mirrorUpdates.last().replayActive)
        assertEquals(0L, mirrorUpdates.last().stopGeneration)

        // Stop replay BEFORE initial activation: stopGeneration MUST advance to 1 and explicitlyStopped = true.
        PostHog.stopSessionReplay()
        val stoppedBeforeStart = PostHog.getReplayNetworkMirrorState()
        assertTrue(stoppedBeforeStart.explicitlyStopped)
        assertEquals(1L, stoppedBeforeStart.stopGeneration)
        assertEquals(0L, stoppedBeforeStart.replayActivationGeneration)

        PostHog.startSessionReplay()
        val afterRestart = PostHog.getReplayNetworkMirrorState()
        assertTrue(afterRestart.replayActive)
        assertFalse(afterRestart.explicitlyStopped)
        assertEquals(1L, afterRestart.replayActivationGeneration)
        assertEquals(1L, afterRestart.stopGeneration)

        // Pre-sync UNKNOWN request must now be dropped because stopGeneration > 0 (clock-free fail-closed rule).
        val unknownAfterPriorStop =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/pre-sync",
                        "method" to "GET",
                        "timestamp" to 1_000L,
                        "duration" to 25L,
                    ),
                eventTimestamp = 1_025L,
                startState = PostHogWrapperNetworkStartState.UNKNOWN,
            )
        assertFalse(unknownAfterPriorStop)

        val staleKnownInactive =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/stale-inactive",
                        "method" to "GET",
                        "timestamp" to 1_000L,
                        "duration" to 30L,
                    ),
                eventTimestamp = 1_030L,
                startState = PostHogWrapperNetworkStartState.KNOWN_INACTIVE,
                stopGenerationAtStart = 0L,
                networkLifecycleGenerationAtStart = afterRestart.networkLifecycleGeneration,
            )
        assertFalse(staleKnownInactive)

        PostHog.stopSessionReplay()
        PostHog.startSessionReplay()
        val secondEpisode = PostHog.getReplayNetworkMirrorState()
        assertEquals(2L, secondEpisode.replayActivationGeneration)
        assertEquals(2L, secondEpisode.stopGeneration)

        val staleActive =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/stale-active",
                        "method" to "GET",
                        "timestamp" to 1_100L,
                        "duration" to 30L,
                    ),
                eventTimestamp = 1_130L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = afterRestart.replayActivationGeneration,
                stopGenerationAtStart = afterRestart.stopGeneration,
                networkLifecycleGenerationAtStart = afterRestart.networkLifecycleGeneration,
            )
        assertFalse(staleActive)

        val preResetLifecycle = secondEpisode.networkLifecycleGeneration
        PostHog.reset()
        val afterReset = PostHog.getReplayNetworkMirrorState()
        assertNotEquals(preResetLifecycle, afterReset.networkLifecycleGeneration)

        val staleLifecycle =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/pre-reset",
                        "method" to "GET",
                        "timestamp" to 1_200L,
                        "duration" to 20L,
                    ),
                eventTimestamp = 1_220L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = afterReset.replayActivationGeneration,
                stopGenerationAtStart = afterReset.stopGeneration,
                networkLifecycleGenerationAtStart = preResetLifecycle,
            )
        assertFalse(staleLifecycle)

        replayQueueExecutor.awaitExecution()
        assertEquals(0, http.requestCount)
        assertTrue(mirrorUpdates.size >= 4)
    }

    @Test
    fun `close and setup with new config drops pre-close wrapper record`() {
        val http = httpServers.mockHttp(total = 10)
        val replayA = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val storageA = tmpDir.newFolder().absolutePath
        val prefsA =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
            }
        val configA =
            PostHogConfig("phc_project_A", http.url("/").toString()).apply {
                storagePrefix = File(storageA, "events").absolutePath
                replayStoragePrefix = File(storageA, "snapshots").absolutePath
                logsStoragePrefix = File(storageA, "logs").absolutePath
                aiStoragePrefix = File(storageA, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefsA
                context = TestPostHogContext()
                sessionReplay = true
                addIntegration(replayA)
            }
        PostHog.setup(configA)
        val mirrorA = PostHog.getReplayNetworkMirrorState()
        assertTrue(mirrorA.replayActive)

        PostHog.close()

        val replayB = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val storageB = tmpDir.newFolder().absolutePath
        val prefsB =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
            }
        val configB =
            PostHogConfig("phc_project_B", http.url("/").toString()).apply {
                storagePrefix = File(storageB, "events").absolutePath
                replayStoragePrefix = File(storageB, "snapshots").absolutePath
                logsStoragePrefix = File(storageB, "logs").absolutePath
                aiStoragePrefix = File(storageB, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefsB
                context = TestPostHogContext()
                sessionReplay = true
                addIntegration(replayB)
            }
        PostHog.setup(configB)
        val mirrorB = PostHog.getReplayNetworkMirrorState()
        assertNotEquals(mirrorA.networkLifecycleGeneration, mirrorB.networkLifecycleGeneration)
        assertNotEquals(mirrorA.replayActivationGeneration, mirrorB.replayActivationGeneration)
        assertNotEquals(mirrorA.stopGeneration, mirrorB.stopGeneration)

        val accepted =
            PostHog.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://project-a.example.com/secret",
                        "method" to "POST",
                        "requestHeaders" to mapOf("x-tenant" to "project-a"),
                        "requestBody" to """{"tenant":"A"}""",
                        "timestamp" to 1_000L,
                        "duration" to 50L,
                        "initiatorType" to "fetch",
                        "entryType" to "resource",
                    ),
                eventTimestamp = 1_050L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = mirrorA.replayActivationGeneration,
                stopGenerationAtStart = mirrorA.stopGeneration,
                networkLifecycleGenerationAtStart = mirrorA.networkLifecycleGeneration,
            )

        assertFalse(accepted)
        assertEquals(0, replayB.replayEvents.size)
    }

    @Test
    fun `UNKNOWN wrapper record started while replay inactive before reset is dropped`() {
        val http = httpServers.mockHttp(total = 10)
        val replay =
            PostHogSessionReplayHandlerFake(false).apply {
                batchesReplayEvents = true
                activateOnStart = false
            }
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                context = TestPostHogContext()
                sessionReplay = true
                addIntegration(replay)
            }
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
                logsExecutor = logsExecutor,
                aiExecutor = aiExecutor,
            ) as PostHog
        clients.add(sut)
        assertFalse(sut.isSessionReplayActive())

        sut.reset()
        replay.activateOnStart = true
        replay.start(true)
        config.replayNetworkState.onReplayActivated()

        val accepted =
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/user-a-before-reset",
                        "method" to "GET",
                        "timestamp" to 1_000L,
                        "duration" to 20L,
                        "initiatorType" to "fetch",
                        "entryType" to "resource",
                    ),
                eventTimestamp = 1_020L,
                startState = PostHogWrapperNetworkStartState.UNKNOWN,
            )

        assertFalse(accepted)
        assertEquals(0, replay.replayEvents.size)
    }

    @Test
    fun `UNKNOWN wrapper record started while opted out is dropped after optIn`() {
        val http = httpServers.mockHttp(total = 10)
        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                context = TestPostHogContext()
                sessionReplay = true
                optOut = true
                addIntegration(replay)
            }
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
                logsExecutor = logsExecutor,
                aiExecutor = aiExecutor,
            ) as PostHog
        clients.add(sut)
        assertTrue(sut.isOptOut())
        assertTrue(sut.getReplayNetworkMirrorState().optedOut)

        sut.optIn()
        val mirrorAfterOptIn = sut.getReplayNetworkMirrorState()
        assertTrue(mirrorAfterOptIn.replayActive)
        assertFalse(mirrorAfterOptIn.optedOut)

        val accepted =
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/started-while-opted-out",
                        "method" to "GET",
                        "timestamp" to 1_000L,
                        "duration" to 20L,
                        "initiatorType" to "fetch",
                        "entryType" to "resource",
                    ),
                eventTimestamp = 1_020L,
                startState = PostHogWrapperNetworkStartState.UNKNOWN,
            )

        assertFalse(accepted)
        assertEquals(0, replay.replayEvents.size)
    }

    @Test
    fun `ACTIVE and KNOWN_INACTIVE wrapper records fail closed on null networkLifecycleGenerationAtStart`() {
        val http = httpServers.mockHttp(total = 10)
        val sut =
            createSut(
                http = http,
                replayInitiallyActive = true,
                networkTimingEnabled = true,
                recordHeaders = true,
                recordBody = true,
            )
        val mirror = sut.getReplayNetworkMirrorState()

        val activeNullAccepted =
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/a",
                        "method" to "GET",
                        "timestamp" to 1L,
                        "duration" to 1L,
                        "initiatorType" to "fetch",
                        "entryType" to "resource",
                    ),
                eventTimestamp = 2L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = mirror.replayActivationGeneration,
                stopGenerationAtStart = mirror.stopGeneration,
                networkLifecycleGenerationAtStart = null,
            )
        val inactiveNullAccepted =
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/b",
                        "method" to "GET",
                        "timestamp" to 1L,
                        "duration" to 1L,
                        "initiatorType" to "fetch",
                        "entryType" to "resource",
                    ),
                eventTimestamp = 2L,
                startState = PostHogWrapperNetworkStartState.KNOWN_INACTIVE,
                stopGenerationAtStart = mirror.stopGeneration,
                networkLifecycleGenerationAtStart = null,
            )

        assertFalse(activeNullAccepted)
        assertFalse(inactiveNullAccepted)
    }

    @Test
    fun `notifyMirrorListener does not deliver stale active state after newer stopped state`() {
        val state = PostHogReplayNetworkState()
        val t1ObtainedState1 = CountDownLatch(1)
        val allowT1Return = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
        val firstCall = AtomicBoolean(true)

        state.bindStateSupplier {
            val snap =
                state.buildMirrorState(
                    currentlyActiveFromInstance = state.getStopGeneration() == 0L && state.getReplayActivationGeneration() > 0L,
                    enabledAndOptedIn = true,
                    networkLifecycleGeneration = 1L,
                    captureNetworkTimingRemotely = true,
                    captureNetworkHeadersRemotely = true,
                    captureNetworkBodyRemotely = true,
                    reconcile = false,
                )
            if (snap.replayActive && firstCall.compareAndSet(true, false)) {
                t1ObtainedState1.countDown()
                assertTrue(allowT1Return.await(5, TimeUnit.SECONDS))
            }
            snap
        }
        state.setMirrorListener { delivered.add(it) }
        delivered.clear()

        val t1 = Thread { state.onReplayActivated() }
        t1.start()
        assertTrue(t1ObtainedState1.await(5, TimeUnit.SECONDS))

        val t2 = Thread { state.onReplayDeactivated() }
        t2.start()
        t2.join(5_000L)

        allowT1Return.countDown()
        t1.join(5_000L)

        assertTrue(delivered.size >= 2, "Expected at least 2 deliveries, got $delivered")
        assertFalse(delivered.last().replayActive, "Stale active state delivered last: $delivered")
    }

    @Test
    fun `public setReplayNetworkMirrorStateListener serializes concurrent state transitions in order`() {
        val http = httpServers.mockHttp(total = 10)
        val replay =
            PostHogSessionReplayHandlerFake(false).apply {
                batchesReplayEvents = true
                activateOnStart = false
            }
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                context = TestPostHogContext()
                sessionReplay = true
                addIntegration(replay)
            }
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
                logsExecutor = logsExecutor,
                aiExecutor = aiExecutor,
            ) as PostHog
        clients.add(sut)

        val t1EnteredListener = CountDownLatch(1)
        val t2FinishedListener = CountDownLatch(1)
        val latestMirror = AtomicReference<PostHogReplayNetworkMirrorState?>()
        val pausedOnce = AtomicBoolean(false)

        sut.setReplayNetworkMirrorStateListener { mirror ->
            if (mirror.replayActive && pausedOnce.compareAndSet(false, true)) {
                t1EnteredListener.countDown()
                assertTrue(t2FinishedListener.await(5, TimeUnit.SECONDS))
            }
            latestMirror.set(mirror)
        }

        val t1 =
            Thread {
                replay.activateOnStart = true
                replay.start(true)
                config.replayNetworkState.onReplayActivated()
            }
        t1.start()
        assertTrue(t1EnteredListener.await(5, TimeUnit.SECONDS))

        val t2 =
            Thread {
                replay.stop()
                config.replayNetworkState.onReplayDeactivated()
                t2FinishedListener.countDown()
            }
        t2.start()
        t2.join(5_000L)
        t1.join(5_000L)

        assertFalse(latestMirror.get()!!.replayActive, "Final mirror reverted to active: ${latestMirror.get()}")
    }

    @Test
    fun `setReplayNetworkMirrorStateListener after close immediately pushes inactive optedOut mirror state`() {
        val http = MockWebServer()
        http.start()
        try {
            val storage = tmpDir.newFolder().absolutePath
            val config =
                PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                    storagePrefix = File(storage, "events").absolutePath
                    replayStoragePrefix = File(storage, "snapshots").absolutePath
                    logsStoragePrefix = File(storage, "logs").absolutePath
                    aiStoragePrefix = File(storage, "ai").absolutePath
                    preloadFeatureFlags = false
                    sendFeatureFlagEvent = false
                    cachePreferences = PostHogMemoryPreferences()
                    context = TestPostHogContext()
                    sessionReplay = true
                }
            val sut =
                PostHog.withInternal(
                    config,
                    queueExecutor,
                    replayQueueExecutor,
                    remoteConfigExecutor,
                    cachedEventsExecutor,
                    reloadFeatureFlags = false,
                    logsExecutor = logsExecutor,
                    aiExecutor = aiExecutor,
                ) as PostHog
            clients.add(sut)

            sut.close()

            val received = mutableListOf<PostHogReplayNetworkMirrorState>()
            sut.setReplayNetworkMirrorStateListener { received.add(it) }

            assertEquals(1, received.size)
            assertTrue(received.single().optedOut)
            assertFalse(received.single().replayActive)
        } finally {
            http.shutdown()
        }
    }

    @Test
    fun `stale inactive read from an earlier transition epoch does not record a spurious stop`() {
        val state = PostHogReplayNetworkState()
        var cleanups = 0
        state.bindStopCleanup { cleanups++ }

        val observedEpochBeforeActivation = state.currentTransitionEpoch()
        val staleActiveNow = false
        val timingSnapshotA = state.captureTimingOnlyStartSnapshot()

        state.onReplayActivated()
        val snapshotB = state.captureStartSnapshot(currentlyActiveFromInstance = true)
        val stopGenerationBefore = state.getStopGeneration()

        assertFalse(state.canRecordContinuous(timingSnapshotA, staleActiveNow, observedEpochBeforeActivation))

        assertEquals(stopGenerationBefore, state.getStopGeneration())
        assertEquals(0, cleanups)
        assertFalse(state.hasReplayStoppedSince(snapshotB, currentlyActiveFromInstance = true))
    }

    @Test
    fun `notifyMirrorListener serializes concurrent callers and preserves monotonic state delivery`() {
        val state = PostHogReplayNetworkState()
        val versionCounter = AtomicLong(0L)
        val activeListeners = AtomicInteger(0)
        val maxConcurrentListeners = AtomicInteger(0)
        val outOfOrderCount = AtomicInteger(0)
        val lastSeenVersion = AtomicLong(0L)

        state.bindStateSupplier {
            val v = versionCounter.incrementAndGet()
            PostHogReplayNetworkMirrorState(
                replayActive = (v % 2L) == 0L,
                explicitlyStopped = false,
                replayActivationGeneration = v,
                stopGeneration = 0L,
                networkLifecycleGeneration = v,
                captureNetworkTimingRemotely = true,
                captureNetworkHeadersRemotely = true,
                captureNetworkBodyRemotely = true,
                optedOut = false,
            )
        }

        state.setMirrorListener { mirror ->
            val currentConcurrent = activeListeners.incrementAndGet()
            while (true) {
                val prevMax = maxConcurrentListeners.get()
                if (currentConcurrent <= prevMax || maxConcurrentListeners.compareAndSet(prevMax, currentConcurrent)) {
                    break
                }
            }
            val prev = lastSeenVersion.getAndSet(mirror.networkLifecycleGeneration)
            if (mirror.networkLifecycleGeneration < prev) {
                outOfOrderCount.incrementAndGet()
            }
            var spin = 0
            while (spin < 50) {
                spin++
            }
            activeListeners.decrementAndGet()
        }

        val stop = AtomicBoolean(false)
        val threads =
            (1..4).map { idx ->
                Thread(
                    {
                        var iter = 0
                        while (!stop.get() && iter < 80_000) {
                            state.notifyMirrorListener()
                            if (maxConcurrentListeners.get() > 1 && outOfOrderCount.get() > 0) {
                                stop.set(true)
                                break
                            }
                            iter++
                        }
                    },
                    "MirrorRace-$idx",
                )
            }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000L) }

        assertEquals(
            1,
            maxConcurrentListeners.get(),
            "notifyMirrorListener ran concurrently: maxConcurrent=${maxConcurrentListeners.get()}, outOfOrder=${outOfOrderCount.get()}",
        )
        assertEquals(
            0,
            outOfOrderCount.get(),
            "notifyMirrorListener delivered mirror states out of order: outOfOrder=${outOfOrderCount.get()}",
        )
    }

    @Test
    fun `captureStartSnapshot ignores stale true activity read from earlier transition epoch`() {
        val state = PostHogReplayNetworkState()
        state.onReplayActivated()
        val observedEpoch = state.currentTransitionEpoch()
        state.onReplayDeactivated()

        val snapshot = state.captureStartSnapshot(currentlyActiveFromInstance = true, observedTransitionEpoch = observedEpoch)
        assertEquals(1L, snapshot.stopGenerationAtStart)
        assertFalse(
            snapshot.replayActiveAtStart,
            "Torn snapshot: replayActiveAtStart=true paired with post-stop stopGenerationAtStart=${snapshot.stopGenerationAtStart}",
        )
    }

    @Test
    fun `canRecordContinuous and hasReplayStoppedSince ignore stale false read across rotation completion`() {
        val state = PostHogReplayNetworkState()
        state.onReplayActivated()
        val snapshot = state.captureStartSnapshot(currentlyActiveFromInstance = true)

        state.beginSessionRotation()
        val observedEpoch = state.currentTransitionEpoch()
        state.completeSessionRotation(resumed = true)

        val stopped = state.hasReplayStoppedSince(snapshot, currentlyActiveFromInstance = false, observedTransitionEpoch = observedEpoch)
        val allowed = state.canRecordContinuous(snapshot, currentlyActiveFromInstance = false, observedTransitionEpoch = observedEpoch)
        assertFalse(stopped, "hasReplayStoppedSince reported true after continuous rotation completed")
        assertTrue(allowed, "canRecordContinuous dropped continuous request on stale false across rotation completion")
    }

    @Test
    fun `timing-only start snapshot survives non-explicit stop-and-restart but drops on explicit stop-and-restart`() {
        val state = PostHogReplayNetworkState()
        state.onReplayActivated()
        val timingSnapshot = state.captureTimingOnlyStartSnapshot()
        val payloadSnapshot = state.captureStartSnapshot(currentlyActiveFromInstance = true)

        state.onReplayDeactivated()
        assertFalse(state.canRecordContinuous(timingSnapshot, currentlyActiveFromInstance = false))
        assertFalse(state.canRecordContinuous(payloadSnapshot, currentlyActiveFromInstance = false))

        state.onReplayActivated()
        assertTrue(state.canRecordContinuous(timingSnapshot, currentlyActiveFromInstance = true))
        assertFalse(state.canRecordContinuous(payloadSnapshot, currentlyActiveFromInstance = true))

        state.onExplicitStop()
        state.onStartRequested()
        state.onReplayActivated()
        assertFalse(state.canRecordContinuous(timingSnapshot, currentlyActiveFromInstance = true))
    }

    @Test
    fun `clearPending with onlyNonExplicitStopScoped keeps timing-only tasks while dropping payload-scoped tasks`() {
        val processor = newProcessor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<String>()

        assertTrue(
            processor.enqueue(100_000L, dropOnNonExplicitStop = true) {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                delivered.add("in-flight")
            },
        )
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        assertTrue(processor.enqueue(200_000L, dropOnNonExplicitStop = true) { delivered.add("payload") })
        assertTrue(processor.enqueue(0L, dropOnNonExplicitStop = false) { delivered.add("timing-only") })
        assertEquals(3, processor.pendingRecordCount)
        assertEquals(300_000L, processor.pendingBodyBytes)

        processor.clearPending(onlyNonExplicitStopScoped = true)
        assertEquals(2, processor.pendingRecordCount)
        assertEquals(100_000L, processor.pendingBodyBytes)

        releaseFirst.countDown()
        assertTrue(processor.awaitIdle())
        assertEquals(listOf("in-flight", "timing-only"), delivered.toList())
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `processor holds retained record and byte budget across deferred lease while awaitIdle returns once worker finishes`() {
        val processor = newProcessor()
        val releaseRef = AtomicReference<(() -> Unit)?>(null)
        val oneMegabyte = 1_000_000L

        assertTrue(
            processor.enqueueWithLease(oneMegabyte) { lease ->
                releaseRef.set(lease.deferRelease())
            },
        )
        assertTrue(processor.awaitIdle(5_000L))
        assertEquals(1, processor.pendingRecordCount)
        assertEquals(oneMegabyte, processor.pendingBodyBytes)

        val release = assertNotNull(releaseRef.get())
        release()
        // Idempotent second call must not underflow.
        release()
        assertEquals(0, processor.pendingRecordCount)
        assertEquals(0L, processor.pendingBodyBytes)
    }

    @Test
    fun `non-batching replay handler rejects wrapper record while replay is paused for session rotation`() {
        val server = httpServers.create().apply { start() }
        val storage = tmpDir.newFolder()
        val replayFake = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = false }
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                context = TestPostHogContext()
                sessionReplay = true
                addIntegration(replayFake)
            }
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
                logsExecutor = logsExecutor,
                aiExecutor = aiExecutor,
            ) as PostHog
        clients.add(sut)

        sut.startSession()
        val startMirror = sut.getReplayNetworkMirrorState()
        assertTrue(startMirror.replayActive)

        config.replayNetworkState.beginSessionRotation()
        replayFake.stop()

        assertFalse(sut.isSessionReplayActive())
        assertTrue(sut.getReplayNetworkMirrorState().replayActive)

        val accepted =
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/non-batching",
                        "method" to "GET",
                        "timestamp" to 1_000L,
                        "duration" to 10L,
                    ),
                eventTimestamp = 1_010L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = startMirror.replayActivationGeneration,
                stopGenerationAtStart = startMirror.stopGeneration,
                networkLifecycleGenerationAtStart = startMirror.networkLifecycleGeneration,
            )
        replayQueueExecutor.awaitExecution()

        assertFalse(accepted, "Non-batching replay handler must reject wrapper record while replay is paused")
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `captureWrapperNetworkReplayRecord forwards expectedStopGeneration and rejects when stop generation advances`() {
        val server = httpServers.create().apply { start() }
        val storage = tmpDir.newFolder()
        val forwardedExpectedGenerations = CopyOnWriteArrayList<Long?>()
        val activeFlag = AtomicBoolean(true)
        val bumpBeforeCheck = AtomicBoolean(false)
        lateinit var configRef: PostHogConfig
        val handler =
            object : PostHogIntegration, PostHogSessionReplayHandler {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun start(resumeCurrent: Boolean) {
                    activeFlag.set(true)
                }

                override fun stop() {
                    activeFlag.set(false)
                }

                override fun isActive(): Boolean = activeFlag.get()

                override fun debugProperties(): Map<String, Any> = emptyMap()

                override fun onEvent(
                    event: String,
                    properties: Map<String, Any>?,
                ) {}

                override fun onSessionIdChanged() {}

                override fun captureReplayEvents(
                    events: List<RREvent>,
                    sessionId: String?,
                    dropOnNonExplicitStop: Boolean,
                    onConsumed: (() -> Unit)?,
                    expectedStopGeneration: Long?,
                    countsTowardRecordCap: Boolean,
                ): Boolean {
                    forwardedExpectedGenerations.add(expectedStopGeneration)
                    if (bumpBeforeCheck.compareAndSet(true, false)) {
                        configRef.replayNetworkState.onReplayDeactivated()
                        configRef.replayNetworkState.onReplayActivated()
                    }
                    val currentGen = configRef.replayNetworkState.getStopGeneration()
                    if (expectedStopGeneration != null && currentGen != expectedStopGeneration) {
                        onConsumed?.invoke()
                        return false
                    }
                    onConsumed?.invoke()
                    return true
                }
            }
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                context = TestPostHogContext()
                sessionReplay = true
                addIntegration(handler)
            }
        configRef = config
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
                logsExecutor = logsExecutor,
                aiExecutor = aiExecutor,
            ) as PostHog
        clients.add(sut)

        sut.startSession()
        assertEquals(0L, config.replayNetworkState.getStopGeneration())

        // UNKNOWN at stopGeneration 0 forwards expectedStopGeneration = 0L.
        assertTrue(
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/unknown",
                        "method" to "GET",
                        "timestamp" to 1_000L,
                        "duration" to 10L,
                    ),
                eventTimestamp = 1_010L,
                startState = PostHogWrapperNetworkStartState.UNKNOWN,
            ),
        )
        assertEquals(listOf<Long?>(0L), forwardedExpectedGenerations.toList())

        // Advance stopGeneration to 1, then reactivate and verify ACTIVE forwards 1L.
        config.replayNetworkState.onReplayDeactivated()
        config.replayNetworkState.onReplayActivated()
        val mirrorAfterRestart = sut.getReplayNetworkMirrorState()
        assertEquals(1L, mirrorAfterRestart.stopGeneration)
        assertTrue(
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/active",
                        "method" to "GET",
                        "timestamp" to 2_000L,
                        "duration" to 10L,
                    ),
                eventTimestamp = 2_010L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = mirrorAfterRestart.replayActivationGeneration,
                stopGenerationAtStart = mirrorAfterRestart.stopGeneration,
                networkLifecycleGenerationAtStart = mirrorAfterRestart.networkLifecycleGeneration,
            ),
        )
        assertEquals(listOf<Long?>(0L, 1L), forwardedExpectedGenerations.toList())

        // Simulate TOCTOU deactivate+reactivate right before captureReplayEvents validates expectedStopGeneration:
        // handler rejects with false AND fallback must NOT call events.capture().
        bumpBeforeCheck.set(true)
        val rejected =
            sut.captureWrapperNetworkReplayRecord(
                requestItem =
                    mapOf(
                        "name" to "https://api.example.com/toctou",
                        "method" to "GET",
                        "timestamp" to 3_000L,
                        "duration" to 10L,
                    ),
                eventTimestamp = 3_010L,
                startState = PostHogWrapperNetworkStartState.ACTIVE,
                replayActivationGenerationAtStart = mirrorAfterRestart.replayActivationGeneration,
                stopGenerationAtStart = mirrorAfterRestart.stopGeneration,
                networkLifecycleGenerationAtStart = mirrorAfterRestart.networkLifecycleGeneration,
            )
        replayQueueExecutor.awaitExecution()

        assertFalse(rejected, "Stale wrapper record must be rejected when stopGeneration advances before captureReplayEvents")
        assertEquals(listOf<Long?>(0L, 1L, 1L), forwardedExpectedGenerations.toList())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `wrapper bodies stop at the 16MB cap until a held record is consumed`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor

        assertTrue(sut.captureWrapperRecord("requestBody" to body(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES - 2)))
        assertTrue(sut.captureWrapperRecord("requestBody" to body(1)))
        assertTrue(sut.captureWrapperRecord("responseBody" to body(1)))
        assertRetained(processor, records = 3, bytes = 16_000_000L)

        assertFalse(sut.captureWrapperRecord("requestBody" to body(1)))
        assertEquals(3, handler.held.size)
        assertRetained(processor, records = 3, bytes = 16_000_000L)

        // The second call must not free the bytes of the records still held.
        handler.held[1].onConsumed()
        handler.held[1].onConsumed()
        awaitReplayWrites()
        assertRetained(processor, records = 2, bytes = 15_999_999L)

        assertTrue(sut.captureWrapperRecord("requestBody" to body(1)))
        assertFalse(sut.captureWrapperRecord("requestBody" to body(1)))
        assertEquals(4, handler.held.size)

        handler.held.forEach { it.onConsumed() }
        awaitReplayWrites()
        assertRetained(processor, records = 0, bytes = 0L)
    }

    @Test
    fun `wrapper body size is the UTF-8 size of both bodies`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor

        assertTrue(sut.captureWrapperRecord("requestBody" to "\u00e9\u20ac", "responseBody" to "\uD83D\uDE00"))
        assertRetained(processor, records = 1, bytes = 9L)
        handler.held.single().onConsumed()
        awaitReplayWrites()

        assertTrue(sut.captureWrapperRecord("requestBody" to mapOf("a" to 1), "responseBody" to ""))
        assertRetained(processor, records = 1, bytes = "{a=1}".length.toLong())
        handler.held.last().onConsumed()
        awaitReplayWrites()

        val halfCapInChars = (MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES / 2).toInt()
        assertFalse(sut.captureWrapperRecord("requestBody" to "\u00e9".repeat(halfCapInChars + 1)))
        assertTrue(sut.captureWrapperRecord("requestBody" to "\u00e9".repeat(halfCapInChars)))
    }

    @Test
    fun `only a wrapper record with a body counts as a payload record`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)

        assertTrue(sut.captureWrapperRecord("requestHeaders" to mapOf("accept" to "*/*")))
        assertTrue(sut.captureWrapperRecord("responseHeaders" to mapOf("accept" to "*/*")))
        assertTrue(sut.captureWrapperRecord("requestBody" to "a"))
        assertTrue(sut.captureWrapperRecord("responseBody" to "a"))
        assertTrue(sut.captureWrapperRecord())

        assertEquals(listOf(false, false, true, true, false), handler.held.map { it.countsTowardRecordCap })
        assertRetained(sut.networkProcessor, records = 5, bytes = 2L)
    }

    @Test
    fun `wrapper payload removed for a KNOWN_INACTIVE start reserves no bytes and no payload slot`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        repeat(MAX_PENDING_NETWORK_CAPTURE_RECORDS) {
            assertTrue(sut.captureWrapperRecord("requestBody" to "a"))
        }

        assertTrue(
            sut.captureWrapperRecord(
                "requestHeaders" to mapOf("accept" to "*/*"),
                "responseHeaders" to mapOf("accept" to "*/*"),
                "requestBody" to body(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES),
                "responseBody" to "a",
                startState = PostHogWrapperNetworkStartState.KNOWN_INACTIVE,
            ),
        )

        assertFalse(handler.held.last().countsTowardRecordCap)
        assertRetained(sut.networkProcessor, records = 33, bytes = 32L)
    }

    @Test
    fun `wrapper payload removed by remote config reserves no bytes and no payload slot`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), recordHeaders = false, recordBody = false, replayHandler = handler)

        repeat(MAX_PENDING_NETWORK_CAPTURE_RECORDS + 1) {
            assertTrue(
                sut.captureWrapperRecord(
                    "requestHeaders" to mapOf("accept" to "*/*"),
                    "responseHeaders" to mapOf("accept" to "*/*"),
                    "requestBody" to "a",
                    "responseBody" to "a",
                ),
            )
        }

        assertTrue(handler.held.none { it.countsTowardRecordCap })
        assertRetained(sut.networkProcessor, records = 33, bytes = 0L)
    }

    @Test
    fun `wrapper payload is removed when capture was turned off and on again during the request`() {
        val http = httpServers.create().apply { start() }
        val sut = createSut(http)
        val start = sut.getReplayNetworkMirrorState()
        val payload = arrayOf("requestHeaders" to mapOf("accept" to "*/*"), "responseBody" to "a")

        fun captured(
            headersDisableGeneration: Long?,
            bodyDisableGeneration: Long?,
        ): Set<String> {
            http.enqueue(MockResponse())
            assertTrue(
                sut.captureWrapperRecord(
                    *payload,
                    headersDisableGenerationAtStart = headersDisableGeneration,
                    bodyDisableGenerationAtStart = bodyDisableGeneration,
                ),
            )
            replayQueueExecutor.awaitExecution()
            return takeSnapshotNetworkRequests(http).single().keys intersect payload.map { it.first }.toSet()
        }

        sut.loadNetworkPayloadCapture(http, recordHeaders = false, recordBody = true)
        sut.loadNetworkPayloadCapture(http, recordHeaders = true, recordBody = true)
        repeat(2) { http.takeRequest() }

        assertEquals(setOf("responseBody"), captured(start.headersDisableGeneration, start.bodyDisableGeneration))

        sut.loadNetworkPayloadCapture(http, recordHeaders = true, recordBody = false)
        sut.loadNetworkPayloadCapture(http, recordHeaders = true, recordBody = true)
        repeat(2) { http.takeRequest() }

        assertEquals(emptySet(), captured(start.headersDisableGeneration, start.bodyDisableGeneration))
        val now = sut.getReplayNetworkMirrorState()
        assertEquals(setOf("requestHeaders", "responseBody"), captured(now.headersDisableGeneration, now.bodyDisableGeneration))
        // A wrapper that doesn't pass the generations
        assertEquals(setOf("requestHeaders", "responseBody"), captured(null, null))
    }

    @Test
    fun `header-only wrapper records are kept past 32 waiting records and share the timing-only cap`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val requestHeaders = "requestHeaders" to mapOf("accept" to "*/*")
        val responseHeaders = "responseHeaders" to mapOf("accept" to "*/*")

        repeat(33) { assertTrue(sut.captureWrapperRecord(requestHeaders, responseHeaders), "header-only record $it") }
        assertTrue(handler.held.none { it.countsTowardRecordCap })
        assertRetained(sut.networkProcessor, records = 33, bytes = 0L)

        repeat(32) { assertTrue(sut.captureWrapperRecord(requestHeaders, "requestBody" to "a"), "body record $it") }
        assertFalse(sut.captureWrapperRecord(requestHeaders, "requestBody" to "a"))
        assertFalse(sut.captureWrapperRecord(responseHeaders, "responseBody" to "a"))

        repeat(1_024 - 33) { assertTrue(sut.captureWrapperRecord()) }
        assertFalse(sut.captureWrapperRecord(requestHeaders))
        assertFalse(sut.captureWrapperRecord())
    }

    @Test
    fun `wrapper body and timing-only records have separate record caps`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val payload = "requestBody" to ""

        repeat(32) { assertTrue(sut.captureWrapperRecord(payload)) }
        assertFalse(sut.captureWrapperRecord(payload))
        assertEquals(32, handler.held.size)

        repeat(1_024) { assertTrue(sut.captureWrapperRecord()) }
        assertFalse(sut.captureWrapperRecord())
        assertEquals(32 + 1_024, handler.held.size)

        handler.held.last().onConsumed()
        assertFalse(sut.captureWrapperRecord(payload), "A timing-only release must not free a payload slot")
        assertTrue(sut.captureWrapperRecord())

        handler.held.first().onConsumed()
        assertFalse(sut.captureWrapperRecord(), "A payload release must not free a timing-only slot")
        assertTrue(sut.captureWrapperRecord(payload))
    }

    @Test
    fun `wrapper records are refused while processor tasks hold the shared budget`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor
        val releaseTask = AtomicReference<(() -> Unit)?>(null)

        assertTrue(
            processor.enqueueWithLease(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES - 10) { releaseTask.set(it.deferRelease()) },
        )
        assertTrue(processor.awaitIdle())

        assertFalse(sut.captureWrapperRecord("requestBody" to body(11)))
        assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))

        assertNotNull(releaseTask.get())()
        awaitReplayWrites()
        assertTrue(sut.captureWrapperRecord("requestBody" to body(11)))
        repeat(30) { assertTrue(processor.enqueueWithLease(0L) { it.deferRelease() }) }
        assertTrue(processor.awaitIdle())
        assertFalse(sut.captureWrapperRecord("requestBody" to "a"), "Processor tasks must use the same 32 payload slots")
    }

    @Test
    fun `processor tasks are refused while wrapper records hold the shared budget`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor

        assertTrue(sut.captureWrapperRecord("requestBody" to body(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES - 10)))
        assertFalse(processor.enqueue(11L) {})
        assertFalse(processor.enqueueWithLease(11L) {})
        assertTrue(processor.enqueue(10L) {})
        assertTrue(processor.awaitIdle())

        repeat(31) { assertTrue(sut.captureWrapperRecord("requestBody" to "")) }
        assertFalse(processor.enqueue(0L) {})
        assertTrue(processor.enqueue(0L, countsTowardRecordCap = false) {})
        assertTrue(processor.awaitIdle())

        handler.held.first().onConsumed()
        awaitReplayWrites()
        assertTrue(processor.enqueue(11L) {})
        assertTrue(processor.awaitIdle())
    }

    @Test
    fun `wrapper reservation is released when the handler refuses after the stop generation moved`() {
        val http = httpServers.mockHttp()
        val handler = HoldingReplayHandler()
        val sut = createSut(http, replayHandler = handler)
        val replayState = assertNotNull(sut.getConfig<PostHogConfig>()).replayNetworkState
        handler.onCapture = {
            replayState.onReplayDeactivated()
            replayState.onReplayActivated()
            false
        }

        assertFalse(sut.captureWrapperRecord("requestBody" to "a"))

        assertEquals(1, handler.held.size)
        awaitReplayWrites()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(0, http.requestCount)
    }

    @Test
    fun `wrapper reservation is released when the handler refuses and the record is captured directly`() {
        val http = httpServers.mockHttp()
        val handler = HoldingReplayHandler().apply { onCapture = { false } }
        val sut = createSut(http, replayHandler = handler)

        assertTrue(sut.captureWrapperRecord("requestBody" to "direct"))

        assertEquals(1, handler.held.size)
        awaitReplayWrites()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals("direct", takeSnapshotNetworkRequests(http).single()["requestBody"])
    }

    @Test
    fun `wrapper reservation is released when the handler throws`() {
        val handler = HoldingReplayHandler().apply { onCapture = { throw IllegalStateException("handler failed") } }
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)

        assertFalse(sut.captureWrapperRecord("requestBody" to "a"))

        assertEquals(1, handler.held.size)
        awaitReplayWrites()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
    }

    @Test
    fun `wrapper reservation is released by a handler without the onConsumed variant`() {
        val http = httpServers.mockHttp()
        val handler = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val sut = createSut(http, replayHandler = handler)

        assertTrue(sut.captureWrapperRecord("requestBody" to "taken"))
        assertEquals(1, handler.replayEvents.size)
        awaitReplayWrites()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)

        handler.batchesReplayEvents = false
        assertTrue(sut.captureWrapperRecord("requestBody" to "not taken"))
        assertEquals(1, handler.replayEvents.size)
        awaitReplayWrites()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals("not taken", takeSnapshotNetworkRequests(http).single()["requestBody"])
    }

    @Test
    fun `wrapper reservation is released when no replay handler is installed`() {
        val sut = createSut(httpServers.mockHttp(), replayHandler = object : PostHogIntegration {})
        val replayState = assertNotNull(sut.getConfig<PostHogConfig>()).replayNetworkState
        replayState.onReplayActivated()
        replayState.beginSessionRotation()
        assertTrue(sut.getReplayNetworkMirrorState().replayActive)

        assertFalse(sut.captureWrapperRecord("requestBody" to "a"))

        awaitReplayWrites()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
    }

    @Test
    fun `wrapper reservation outlives clearPending and its late release frees only its own bytes`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)

        try {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(100)))
            assertTrue(
                processor.enqueue(1_000L) {
                    blockerStarted.countDown()
                    assertTrue(releaseBlocker.await(5, TimeUnit.SECONDS))
                },
            )
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))
            assertTrue(processor.enqueue(10_000L) {})

            processor.clearPending()
            assertRetained(processor, records = 2, bytes = 1_100L)

            assertTrue(sut.captureWrapperRecord("requestBody" to body(20)))
            handler.held.first().onConsumed()
            awaitReplayWrites()
            assertRetained(processor, records = 2, bytes = 1_020L)
        } finally {
            releaseBlocker.countDown()
        }
        assertTrue(processor.awaitIdle())
        assertRetained(processor, records = 1, bytes = 20L)
    }

    @Test
    fun `wrapper reservation outlives shutdown and setup and its late release frees only its own bytes`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor
        assertTrue(sut.captureWrapperRecord("requestBody" to body(100)))

        processor.shutdown()
        assertNull(processor.tryReserve(0L, countsTowardRecordCap = false))
        assertFalse(sut.captureWrapperRecord("requestBody" to "a"))
        assertEquals(1, handler.held.size)
        assertRetained(processor, records = 1, bytes = 100L)

        processor.prepareForSetup()
        assertTrue(sut.captureWrapperRecord("requestBody" to body(20)))
        assertRetained(processor, records = 2, bytes = 120L)

        handler.held.first().onConsumed()
        awaitReplayWrites()
        assertRetained(processor, records = 1, bytes = 20L)
    }

    @Test
    fun `awaitIdle does not wait for a held wrapper reservation`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val processor = sut.networkProcessor

        assertTrue(sut.captureWrapperRecord("requestBody" to "a"))

        assertTrue(processor.awaitIdle(0L))
        assertRetained(processor, records = 1, bytes = 1L)
    }

    @Test
    fun `wrapper bodies count toward the 16MB cap until a blocked replay queue has written them`() {
        val sut = createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) { networkStatus = offline }
        val processor = sut.networkProcessor

        whileReplayQueueBlocked {
            repeat(16) { assertTrue(sut.captureWrapperRecord("responseBody" to body(1_000_000))) }
            assertRetained(processor, records = 0, bytes = 16_000_000L)
            assertFalse(sut.captureWrapperRecord("requestBody" to body(1)))

            repeat(MAX_PENDING_NETWORK_CAPTURE_RECORDS + 1) {
                assertTrue(sut.captureWrapperRecord("requestHeaders" to mapOf("accept" to "*/*")))
                assertTrue(sut.captureWrapperRecord())
            }
            assertEquals(0, snapshotFiles(sut))
        }

        assertRetained(processor, records = 0, bytes = 0L)
        assertEquals(16 + 2 * 33, snapshotFiles(sut))
        assertTrue(sut.captureWrapperRecord("requestBody" to body(1_000_000)))
    }

    @Test
    fun `written wrapper bodies free their bytes while later bodies wait behind a slow upload`() {
        val uploads = AtomicInteger(0)
        val secondUploadStarted = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val http = httpServers.create()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/s/" && uploads.incrementAndGet() == 2) {
                        secondUploadStarted.countDown()
                        releaseUpload.await()
                    }
                    return MockResponse().setBody("")
                }
            }
        val sut = createSut(http, replayHandler = directCaptureHandler()) { flushAt = 100 }
        val processor = sut.networkProcessor

        try {
            whileReplayQueueBlocked(awaitWrites = false) {
                repeat(16) { assertTrue(sut.captureWrapperRecord("responseBody" to body(1_000_000))) }
                assertRetained(processor, records = 0, bytes = 16_000_000L)
            }

            assertTrue(secondUploadStarted.await(10, TimeUnit.SECONDS))
            assertRetained(processor, records = 0, bytes = 14_000_000L)
            assertTrue(sut.captureWrapperRecord("responseBody" to body(1_000_000)))
        } finally {
            releaseUpload.countDown()
        }
        awaitReplayWrites()
        assertRetained(processor, records = 0, bytes = 0L)
    }

    @Suppress("UNCHECKED_CAST")
    private fun PostHogEvent.networkItem(): Map<String, Any?> {
        val event = (properties?.get("\$snapshot_data") as List<RREvent>).single()
        val payload = (event.data as Map<String, Any?>)["payload"] as Map<String, Any?>
        return (payload["requests"] as List<Map<String, Any?>>).single()
    }

    @Test
    fun `a wrapper record whose bodies do not fit never reaches a beforeSend hook that filters by body`() {
        val loginBodiesSeen = CopyOnWriteArrayList<Any?>()
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { event ->
                    val item = event.networkItem()
                    if (item["responseStatus"] == 201) loginBodiesSeen.add(item["requestBody"])
                    event.takeUnless { "mutation Login" in item["requestBody"].toString() }
                }
            }
        val login = arrayOf<Pair<String, Any>>("requestBody" to "mutation Login { password }", "responseStatus" to 201)

        whileReplayQueueBlocked {
            repeat(16) { assertTrue(sut.captureWrapperRecord("responseBody" to body(1_000_000))) }
            assertFalse(sut.captureWrapperRecord(*login))
            assertEquals(emptyList(), loginBodiesSeen)
            assertRetained(sut.networkProcessor, records = 0, bytes = 16_000_000L)
        }

        assertTrue(sut.captureWrapperRecord(*login))
        assertEquals(listOf<Any?>("mutation Login { password }"), loginBodiesSeen)
        awaitReplayWrites()
        assertEquals(16, snapshotFiles(sut))
    }

    @Test
    fun `only exact wrapper placeholder bodies count as zero bytes`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)
        val deniedUrl = "name" to "https://API.segment.io/v1/batch"
        val hostMarker = "api.segment.io is in deny list"
        assertTrue(sut.captureWrapperRecord("requestBody" to body(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES)))

        listOf(
            arrayOf<Pair<String, Any>>("responseBody" to "a$BODY_TOO_LARGE_MARKER"),
            arrayOf<Pair<String, Any>>("responseBody" to "${BODY_TOO_LARGE_MARKER}a"),
            arrayOf<Pair<String, Any>>("responseBody" to BODY_TOO_LARGE_MARKER, "requestBody" to "a"),
            arrayOf<Pair<String, Any>>("responseBody" to hostMarker),
            arrayOf("responseBody" to "a$hostMarker", deniedUrl),
        ).forEach { assertFalse(sut.captureWrapperRecord(*it), it.contentToString()) }

        assertTrue(sut.captureWrapperRecord("responseBody" to BODY_TOO_LARGE_MARKER, "requestBody" to BODY_TOO_LARGE_MARKER))
        assertTrue(sut.captureWrapperRecord("responseBody" to hostMarker, "requestBody" to hostMarker, deniedUrl))
        assertRetained(sut.networkProcessor, records = 3, bytes = MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES)

        repeat(29) { assertTrue(sut.captureWrapperRecord("responseBody" to BODY_TOO_LARGE_MARKER)) }
        assertFalse(sut.captureWrapperRecord("responseBody" to BODY_TOO_LARGE_MARKER), "Placeholder records must use the 32 body slots")
    }

    @Test
    fun `consumed wrapper records free their slot at once and their bytes after the replay queue`() {
        val handler = HoldingReplayHandler()
        handler.onCapture = {
            handler.held.last().onConsumed()
            true
        }
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler)

        whileReplayQueueBlocked {
            repeat(MAX_PENDING_NETWORK_CAPTURE_RECORDS + 1) { assertTrue(sut.captureWrapperRecord("requestBody" to "a")) }
            assertRetained(sut.networkProcessor, records = 0, bytes = 33L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
    }

    @Test
    fun `only wrapper records with body bytes queue release tasks and only once`() {
        val handler = HoldingReplayHandler()
        val executor = RecordingExecutor(replayQueueExecutor)
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler, replayExecutor = executor)
        assertTrue(sut.captureWrapperRecord())
        assertTrue(sut.captureWrapperRecord("requestHeaders" to mapOf("accept" to "*/*")))
        assertTrue(sut.captureWrapperRecord("requestBody" to ""))
        val executedBefore = executor.executed.get()

        handler.held.forEach { it.onConsumed() }
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(executedBefore, executor.executed.get())

        assertTrue(sut.captureWrapperRecord("requestBody" to "a"))
        repeat(3) { handler.held.last().onConsumed() }
        awaitReplayWrites()
        assertEquals(executedBefore + 2, executor.executed.get())
    }

    @Test
    fun `wrapper body bytes are freed when the replay executor rejects either release task`() {
        val handler = HoldingReplayHandler()
        val executor = RecordingExecutor(replayQueueExecutor)
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler, replayExecutor = executor)

        assertTrue(sut.captureWrapperRecord("requestBody" to "a"))
        executor.acceptedBeforeRejecting.set(0)
        handler.held.last().onConsumed()
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)

        assertTrue(sut.captureWrapperRecord("requestBody" to "a"))
        executor.acceptedBeforeRejecting.set(1)
        whileReplayQueueBlocked {
            handler.held.last().onConsumed()
            assertRetained(sut.networkProcessor, records = 0, bytes = 1L)
        }
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
    }

    @Test
    fun `plain and queued releases of one lease free it once in any order`() {
        val processor = newProcessor()
        assertNotNull(processor.tryReserve(10L, countsTowardRecordCap = true))
        val plainFirst = assertNotNull(processor.tryReserve(100L, countsTowardRecordCap = true))
        val queuedFirst = assertNotNull(processor.tryReserve(1_000L, countsTowardRecordCap = true))

        whileReplayQueueBlocked {
            plainFirst.release()
            plainFirst.releaseAfterQueuedWrites(replayQueueExecutor)
            assertRetained(processor, records = 2, bytes = 1_010L)

            queuedFirst.releaseAfterQueuedWrites(replayQueueExecutor)
            assertRetained(processor, records = 1, bytes = 1_010L)
            queuedFirst.release()
            assertRetained(processor, records = 1, bytes = 10L)
        }

        assertRetained(processor, records = 1, bytes = 10L)
    }

    @Test
    fun `a release waits for every snapshot of the last capture on its thread and for no other`() {
        val processor = newProcessor().apply { prepareForSetup(replayQueueExecutor) }
        val first = assertNotNull(processor.tryReserve(10L, countsTowardRecordCap = true))
        val second = assertNotNull(processor.tryReserve(100L, countsTowardRecordCap = true))

        fun expectSnapshotWrites(count: Int): List<() -> Unit> {
            val capture = assertNotNull(processor.startSnapshotCapture())
            val written = List(count) { assertNotNull(processor.expectSnapshotWrite()) }
            capture.capturing = false
            return written
        }

        whileReplayQueueBlocked {
            expectSnapshotWrites(1)
            val (earlier, later) = expectSnapshotWrites(2)
            first.releaseAfterReplayWrite()
            val (other) = expectSnapshotWrites(1)
            second.releaseAfterReplayWrite()
            assertRetained(processor, records = 0, bytes = 110L)

            repeat(2) { later() }
            assertRetained(processor, records = 0, bytes = 110L)
            earlier()
            assertRetained(processor, records = 0, bytes = 100L)
            other()
            assertRetained(processor, records = 0, bytes = 0L)
        }

        assertRetained(processor, records = 0, bytes = 0L)
    }

    @Test
    fun `concurrent reservations stay inside the byte limit and concurrent releases free each lease once`() {
        val processor = newProcessor()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val barrier = CyclicBarrier(threads)

        fun onAllThreads(block: () -> Unit) {
            val awake = AtomicInteger(0)
            List(threads) {
                pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    // Threads leave the barrier one by one, so wait until all of them run.
                    awake.incrementAndGet()
                    while (awake.get() < threads) Thread.yield()
                    block()
                }
            }.forEach { it.get(10, TimeUnit.SECONDS) }
        }

        try {
            repeat(500) {
                val leases = CopyOnWriteArrayList<PostHogReplayNetworkCaptureProcessor.BudgetLease>()
                onAllThreads {
                    repeat(4) { processor.tryReserve(1_000_000L, countsTowardRecordCap = true)?.let(leases::add) }
                }
                assertEquals(16, leases.size)
                assertRetained(processor, records = 16, bytes = 16_000_000L)

                val control = leases.removeAt(0)
                onAllThreads { leases.forEach { it.release() } }
                assertRetained(processor, records = 1, bytes = 1_000_000L)
                control.release()
                assertRetained(processor, records = 0, bytes = 0L)
            }
        } finally {
            pool.shutdownAndAwaitTermination()
        }
    }

    @Test
    fun `a resized lease keeps its record slot and frees its new size once`() {
        val processor = newProcessor()
        assertNotNull(processor.tryReserve(1_000L, countsTowardRecordCap = true))
        val lease = assertNotNull(processor.tryReserve(100L, countsTowardRecordCap = true))

        assertTrue(lease.resize(10L))
        assertRetained(processor, records = 2, bytes = 1_010L)
        assertTrue(lease.resize(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES - 1_000L))
        assertRetained(processor, records = 2, bytes = MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES)
        assertFalse(lease.resize(MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES - 999L))
        assertRetained(processor, records = 2, bytes = MAX_PENDING_NETWORK_CAPTURE_BODY_BYTES)

        repeat(2) { lease.release() }
        assertRetained(processor, records = 1, bytes = 1_000L)
        assertFalse(lease.resize(5L))
        assertRetained(processor, records = 1, bytes = 1_000L)
    }

    @Test
    fun `a release runs at once when its snapshots already left memory`() {
        val processor = newProcessor().apply { prepareForSetup(replayQueueExecutor) }
        val written = assertNotNull(processor.tryReserve(10L, countsTowardRecordCap = true))
        val withoutSnapshot = assertNotNull(processor.tryReserve(100L, countsTowardRecordCap = true))

        whileReplayQueueBlocked {
            val capture = assertNotNull(processor.startSnapshotCapture())
            assertNotNull(processor.expectSnapshotWrite()).invoke()
            capture.capturing = false
            written.releaseAfterReplayWrite()
            assertRetained(processor, records = 1, bytes = 100L)

            withoutSnapshot.releaseAfterReplayWrite()
            assertRetained(processor, records = 0, bytes = 100L)
        }
    }

    @Test
    fun `a processor that was never set up frees the bytes at once and one that was shut down still waits`() {
        val processor = newProcessor()
        assertNotNull(processor.tryReserve(10L, countsTowardRecordCap = true)).releaseAfterReplayWrite()
        assertRetained(processor, records = 0, bytes = 0L)

        processor.prepareForSetup(replayQueueExecutor)
        val lease = assertNotNull(processor.tryReserve(10L, countsTowardRecordCap = true))
        whileReplayQueueBlocked {
            processor.shutdown()
            lease.releaseAfterReplayWrite()
            assertRetained(processor, records = 0, bytes = 10L)
        }
        assertRetained(processor, records = 0, bytes = 0L)
    }

    @Test
    fun `a snapshot written before does not free the bytes of a renamed one`() {
        val rename = AtomicBoolean(false)
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { if (rename.get()) it.copy(event = "renamed") else it }
            }
        listOf(RRPluginEvent("rrweb/console@1", mapOf("payload" to listOf("log")), 1L)).capture(sut, sut.getSessionId().toString())
        awaitReplayWrites()
        assertEquals(1, snapshotFiles(sut))

        rename.set(true)
        whileReplayQueueBlocked {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            assertRetained(sut.networkProcessor, records = 0, bytes = 10L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(1, snapshotFiles(sut))
    }

    @Test
    fun `wrapper body bytes are freed at once when beforeSend drops the snapshot`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0, bytesWhileQueueBlocked = 0L) { addBeforeSend { null } }

    @Test
    fun `wrapper body bytes are freed at once when beforeSend throws`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0, bytesWhileQueueBlocked = 0L) {
            addBeforeSend { throw IllegalStateException("hook failed") }
        }

    @Test
    fun `wrapper body bytes are freed at once when beforeSend empties the snapshot name`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0, bytesWhileQueueBlocked = 0L) {
            addBeforeSend { it.copy(event = "") }
        }

    @Test
    fun `wrapper body bytes are freed at once when beforeSend removes the snapshot session`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0, bytesWhileQueueBlocked = 0L) {
            addBeforeSend { event -> event.also { it.properties?.remove("\$session_id") } }
        }

    @Test
    fun `records that beforeSend filters do not use up the byte limit for wanted ones`() {
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { event -> event.takeUnless { it.networkItem()["responseStatus"] == 201 } }
            }
        val large = "responseBody" to body(1_000_000)

        whileReplayQueueBlocked {
            repeat(17) { assertTrue(sut.captureWrapperRecord(large, "responseStatus" to 201)) }
            assertRetained(sut.networkProcessor, records = 0, bytes = 0L)

            assertTrue(sut.captureWrapperRecord(large))
            assertTrue(sut.captureWrapperRecord(large, "responseStatus" to 201))
            assertRetained(sut.networkProcessor, records = 0, bytes = 1_000_000L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(1, snapshotFiles(sut))
    }

    @Test
    fun `a dropped snapshot does not free the bytes of a copy that its hook queued`() {
        val hookRan = AtomicBoolean(false)
        lateinit var sut: PostHog
        sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { event ->
                    if (hookRan.compareAndSet(false, true)) {
                        sut.capture("\$snapshot", properties = event.properties)
                        null
                    } else {
                        event
                    }
                }
            }

        whileReplayQueueBlocked {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            assertRetained(sut.networkProcessor, records = 0, bytes = 10L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(1, snapshotFiles(sut))
    }

    private fun PostHog.captureFrame() =
        listOf(RRFullSnapshotEvent(emptyList(), initialOffsetTop = 0, initialOffsetLeft = 0, timestamp = 1L))
            .capture(this, getSessionId().toString())

    @Test
    fun `dropped records free their bytes at once while older frames of the same thread still wait`() {
        val dropping = AtomicBoolean(false)
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { event -> event.takeUnless { dropping.get() } }
            }
        val large = "responseBody" to body(1_000_000)

        whileReplayQueueBlocked {
            repeat(17) {
                sut.captureFrame()
                dropping.set(true)
                assertTrue(sut.captureWrapperRecord(large))
                dropping.set(false)
                assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
            }

            assertTrue(sut.captureWrapperRecord(large))
            assertRetained(sut.networkProcessor, records = 0, bytes = 1_000_000L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(18, snapshotFiles(sut))
    }

    @Test
    fun `a kept record frees its bytes when its own snapshot is written and not when an older frame is`() {
        val sut = createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) { networkStatus = offline }
        val processor = sut.networkProcessor
        val bytesAfterFrame = AtomicLong(-1L)
        val bytesAfterRecord = AtomicLong(-1L)

        whileReplayQueueBlocked {
            sut.captureFrame()
            replayQueueExecutor.execute { bytesAfterFrame.set(processor.pendingBodyBytes) }
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            replayQueueExecutor.execute { bytesAfterRecord.set(processor.pendingBodyBytes) }
            assertRetained(processor, records = 0, bytes = 10L)
        }

        assertEquals(10L, bytesAfterFrame.get())
        assertEquals(0L, bytesAfterRecord.get())
        assertEquals(2, snapshotFiles(sut))
    }

    @Test
    fun `a record captured inside a hook does not free the bytes of the outer record's queued copy`() {
        val outerSeen = AtomicBoolean(false)
        val dropping = AtomicBoolean(false)
        lateinit var sut: PostHog
        sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { event ->
                    if (outerSeen.compareAndSet(false, true)) {
                        sut.capture("\$snapshot", properties = event.properties)
                        dropping.set(true)
                        sut.captureWrapperRecord("requestBody" to body(100))
                        sut.captureFrame()
                    }
                    event.takeUnless { dropping.get() }
                }
            }

        whileReplayQueueBlocked {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            assertRetained(sut.networkProcessor, records = 0, bytes = 110L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(1, snapshotFiles(sut))
    }

    @Test
    fun `only records whose snapshot still waits queue release tasks`() {
        val dropping = AtomicBoolean(true)
        val executor = RecordingExecutor(replayQueueExecutor)
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler(), replayExecutor = executor) {
                networkStatus = offline
                addBeforeSend { event -> event.takeUnless { dropping.get() } }
            }
        val executedBefore = executor.executed.get()

        whileReplayQueueBlocked {
            repeat(100) { assertTrue(sut.captureWrapperRecord("requestBody" to body(10))) }
            assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
            assertEquals(executedBefore, executor.executed.get())

            dropping.set(false)
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            assertRetained(sut.networkProcessor, records = 0, bytes = 10L)
        }

        // The write and the first release task. The snapshot is written by then, so there is no second one.
        assertEquals(executedBefore + 2, executor.executed.get())
        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
    }

    @Test
    fun `snapshots queued outside a snapshot capture do not hold back the release of an earlier one`() {
        val hook = AtomicReference<(PostHogEvent) -> PostHogEvent?> { null }
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { hook.get()(it) }
            }
        val processor = sut.networkProcessor
        val session = mapOf("\$session_id" to sut.getSessionId().toString())

        fun assertReleasedAtOnceAfter(queueSnapshot: () -> Unit) {
            hook.set { null }
            sut.captureFrame()
            hook.set { it.copy(event = "\$snapshot") }
            queueSnapshot()
            assertNotNull(processor.tryReserve(10L, countsTowardRecordCap = true)).releaseAfterReplayWrite()
            assertRetained(processor, records = 0, bytes = 0L)
        }

        whileReplayQueueBlocked {
            assertReleasedAtOnceAfter { sut.capture("renamed", properties = session) }
            assertReleasedAtOnceAfter {
                val built = assertNotNull(sut.buildEventForWrapper("\$snapshot", properties = session))
                assertNotNull(sut.sendBuiltEventForWrapper(built))
            }
        }

        assertEquals(2, snapshotFiles(sut))
    }

    @Test
    fun `a plain snapshot dropped before does not free the bytes of a later record that still waits`() {
        val hook = AtomicReference<(PostHogEvent) -> PostHogEvent?> { null }
        val sut =
            createSut(httpServers.mockHttp(), replayHandler = directCaptureHandler()) {
                networkStatus = offline
                addBeforeSend { hook.get()(it) }
            }

        fun dropPlainSnapshot() {
            hook.set { null }
            listOf(RRPluginEvent("rrweb/console@1", mapOf("payload" to listOf("log")), 1L)).capture(sut, sut.getSessionId().toString())
        }

        whileReplayQueueBlocked {
            dropPlainSnapshot()
            hook.set { it }
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            assertRetained(sut.networkProcessor, records = 0, bytes = 10L)

            dropPlainSnapshot()
            hook.set { it.copy(event = "renamed") }
            assertTrue(sut.captureWrapperRecord("requestBody" to body(100)))
            assertRetained(sut.networkProcessor, records = 0, bytes = 110L)
        }

        assertRetained(sut.networkProcessor, records = 0, bytes = 0L)
        assertEquals(1, snapshotFiles(sut))
    }

    @Test
    fun `wrapper body bytes are freed when beforeSend returns another snapshot`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 1) {
            addBeforeSend { PostHogEvent(it.event, it.distinctId, properties = it.properties) }
        }

    @Test
    fun `wrapper body bytes are freed when beforeSend renames the snapshot`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0) {
            addBeforeSend { PostHogEvent("renamed", it.distinctId, properties = it.properties) }
        }

    @Test
    fun `wrapper body bytes are freed when encoding the snapshot fails`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0) {
            encryption =
                object : PostHogEncryption {
                    override fun decrypt(inputStream: InputStream): InputStream = inputStream

                    override fun encrypt(outputStream: OutputStream): OutputStream {
                        outputStream.close()
                        throw IOException("encoding failed")
                    }
                }
        }

    @Test
    fun `wrapper body bytes are freed when the snapshot directory is not writable`() =
        assertBodyBytesFreedAfterDirectCapture(expectedFiles = 0) {
            replayStoragePrefix = tmpDir.newFile().absolutePath
        }

    @Test
    fun `wrapper body bytes are freed after opt out`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler) { networkStatus = offline }
        val processor = sut.networkProcessor

        whileReplayQueueBlocked {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(10)))
            assertTrue(sut.captureWrapperRecord("requestBody" to body(100)))
            handler.held.first().onConsumed()

            sut.optOut()
            handler.held.last().onConsumed()
            assertRetained(processor, records = 0, bytes = 110L)
        }

        assertRetained(processor, records = 0, bytes = 0L)
    }

    @Test
    fun `wrapper body bytes held across close and setup free only their own bytes`() {
        val handler = HoldingReplayHandler()
        val sut = createSut(httpServers.mockHttp(), replayHandler = handler) { networkStatus = offline }
        val config = assertNotNull(sut.getConfig<PostHogConfig>())
        val processor = sut.networkProcessor

        whileReplayQueueBlocked {
            assertTrue(sut.captureWrapperRecord("requestBody" to body(100)))
            handler.held.single().onConsumed()

            sut.close()
            assertRetained(processor, records = 0, bytes = 100L)

            sut.setup(config)
            assertTrue(sut.captureWrapperRecord("requestBody" to body(20)))
            assertRetained(processor, records = 1, bytes = 120L)
        }

        assertRetained(processor, records = 1, bytes = 20L)
        handler.held.last().onConsumed()
        awaitReplayWrites()
        assertRetained(processor, records = 0, bytes = 0L)
    }

    @Test
    fun `release tasks keep the order of the other replay events`() {
        val http = httpServers.mockHttp(total = 5)
        val sut = createSut(http, replayHandler = directCaptureHandler())
        val sessionId = assertNotNull(sut.getSessionId()).toString()

        whileReplayQueueBlocked {
            listOf("first", "second").forEach { body ->
                listOf(RRPluginEvent("rrweb/network@1", mapOf("requests" to listOf(mapOf("requestBody" to "before $body"))), 1L))
                    .capture(sut, sessionId)
                assertTrue(sut.captureWrapperRecord("requestBody" to body))
            }
        }

        assertEquals(
            listOf("before first", "first", "before second", "second"),
            List(4) { takeSnapshotNetworkRequests(http).single()["requestBody"] },
        )
    }

    @Test
    fun `concurrent setReplayNetworkMirrorStateListener before setup serializes callbacks and ends on active state`() {
        val server = httpServers.create().apply { start() }

        // Deterministic phase: block inside the !isEnabled() fallback while setup() runs concurrently.
        // Without setupLock guarding the fallback invocation, setup() enters and invokes the listener
        // concurrently (maxConcurrent == 2) and/or before the fallback appends its stale inactive state.
        run {
            PostHog.setReplayNetworkMirrorStateListener(null)
            PostHog.close()
            PostHog.resetSharedInstance()

            val storage = tmpDir.newFolder("setup-race-deterministic")
            val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val prefs =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                    setValue(
                        SESSION_REPLAY,
                        mapOf(
                            "endpoint" to "/s/",
                            "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                        ),
                    )
                }
            val config =
                PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                    storagePrefix = File(storage, "events").absolutePath
                    replayStoragePrefix = File(storage, "snapshots").absolutePath
                    logsStoragePrefix = File(storage, "logs").absolutePath
                    aiStoragePrefix = File(storage, "ai").absolutePath
                    preloadFeatureFlags = false
                    sendFeatureFlagEvent = false
                    networkStatus =
                        object : PostHogNetworkStatus {
                            override fun isConnected(): Boolean = false
                        }
                    cachePreferences = prefs
                    context = TestPostHogContext()
                    sessionReplay = true
                    addIntegration(replay)
                }

            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val delivered = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
            val fallbackEntered = CountDownLatch(1)
            val setupStarted = CountDownLatch(1)
            val pausedOnce = AtomicBoolean(false)

            val tRegister =
                Thread {
                    PostHog.setReplayNetworkMirrorStateListener { mirror ->
                        val activeNow = inFlight.incrementAndGet()
                        recordMax(maxConcurrent, activeNow)
                        try {
                            if (!mirror.replayActive && pausedOnce.compareAndSet(false, true)) {
                                fallbackEntered.countDown()
                                assertTrue(setupStarted.await(5, TimeUnit.SECONDS))
                                Thread.sleep(50)
                            }
                            delivered.add(mirror)
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            val tSetup =
                Thread {
                    assertTrue(fallbackEntered.await(5, TimeUnit.SECONDS))
                    setupStarted.countDown()
                    PostHog.setup(config)
                }

            tRegister.start()
            tSetup.start()
            tRegister.join(5_000L)
            tSetup.join(5_000L)

            assertFalse(tRegister.isAlive, "tRegister did not finish")
            assertFalse(tSetup.isAlive, "tSetup did not finish")
            assertEquals(1, maxConcurrent.get(), "Deterministic phase: listener callbacks ran concurrently")
            assertTrue(delivered.size >= 2, "Deterministic phase: expected inactive fallback + active setup delivery, got $delivered")
            assertFalse(delivered.first().replayActive, "Deterministic phase: expected initial inactive fallback state")
            assertTrue(delivered.last().replayActive, "Deterministic phase: expected final mirror replayActive=true, got $delivered")
            assertFalse(delivered.last().optedOut, "Deterministic phase: expected final mirror optedOut=false, got $delivered")

            PostHog.setReplayNetworkMirrorStateListener(null)
            PostHog.close()
            PostHog.resetSharedInstance()
        }

        repeat(20) { iteration ->
            PostHog.setReplayNetworkMirrorStateListener(null)
            PostHog.close()
            PostHog.resetSharedInstance()

            val storage = tmpDir.newFolder("setup-race-$iteration")
            val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val prefs =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                    setValue(
                        SESSION_REPLAY,
                        mapOf(
                            "endpoint" to "/s/",
                            "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                        ),
                    )
                }
            val config =
                PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                    storagePrefix = File(storage, "events").absolutePath
                    replayStoragePrefix = File(storage, "snapshots").absolutePath
                    logsStoragePrefix = File(storage, "logs").absolutePath
                    aiStoragePrefix = File(storage, "ai").absolutePath
                    preloadFeatureFlags = false
                    sendFeatureFlagEvent = false
                    networkStatus =
                        object : PostHogNetworkStatus {
                            override fun isConnected(): Boolean = false
                        }
                    cachePreferences = prefs
                    context = TestPostHogContext()
                    sessionReplay = true
                    addIntegration(replay)
                }

            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val delivered = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
            val barrier = CyclicBarrier(2)

            val tRegister =
                Thread {
                    barrier.await(5, TimeUnit.SECONDS)
                    PostHog.setReplayNetworkMirrorStateListener { mirror ->
                        val activeNow = inFlight.incrementAndGet()
                        recordMax(maxConcurrent, activeNow)
                        try {
                            Thread.yield()
                            delivered.add(mirror)
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            val tSetup =
                Thread {
                    barrier.await(5, TimeUnit.SECONDS)
                    PostHog.setup(config)
                }

            tRegister.start()
            tSetup.start()
            tRegister.join(5_000L)
            tSetup.join(5_000L)

            assertEquals(1, maxConcurrent.get(), "Iteration $iteration: listener callbacks ran concurrently")
            assertTrue(delivered.isNotEmpty(), "Iteration $iteration: expected at least one mirror delivery")
            val finalMirror = delivered.last()
            assertTrue(finalMirror.replayActive, "Iteration $iteration: expected final mirror replayActive=true, got $delivered")
            assertFalse(finalMirror.optedOut, "Iteration $iteration: expected final mirror optedOut=false, got $delivered")

            PostHog.setReplayNetworkMirrorStateListener(null)
            PostHog.close()
            PostHog.resetSharedInstance()
        }
    }

    @Test
    fun `concurrent setReplayNetworkMirrorStateListener on enabled client and close ends on optedOut inactive state`() {
        val server = httpServers.create().apply { start() }
        repeat(20) { iteration ->
            val storage = tmpDir.newFolder("close-race-$iteration")
            val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val prefs =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                    setValue(
                        SESSION_REPLAY,
                        mapOf(
                            "endpoint" to "/s/",
                            "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                        ),
                    )
                }
            val config =
                PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                    storagePrefix = File(storage, "events").absolutePath
                    replayStoragePrefix = File(storage, "snapshots").absolutePath
                    logsStoragePrefix = File(storage, "logs").absolutePath
                    aiStoragePrefix = File(storage, "ai").absolutePath
                    preloadFeatureFlags = false
                    sendFeatureFlagEvent = false
                    cachePreferences = prefs
                    context = TestPostHogContext()
                    sessionReplay = true
                    addIntegration(replay)
                }
            val sut =
                PostHog.withInternal(
                    config,
                    queueExecutor,
                    replayQueueExecutor,
                    remoteConfigExecutor,
                    cachedEventsExecutor,
                    reloadFeatureFlags = false,
                    logsExecutor = logsExecutor,
                    aiExecutor = aiExecutor,
                ) as PostHog
            clients.add(sut)
            sut.startSession()
            assertTrue(sut.getReplayNetworkMirrorState().replayActive)

            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val delivered = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()
            val barrier = CyclicBarrier(2)

            val tRegister =
                Thread {
                    barrier.await(5, TimeUnit.SECONDS)
                    sut.setReplayNetworkMirrorStateListener { mirror ->
                        val activeNow = inFlight.incrementAndGet()
                        recordMax(maxConcurrent, activeNow)
                        try {
                            Thread.yield()
                            delivered.add(mirror)
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            val tClose =
                Thread {
                    barrier.await(5, TimeUnit.SECONDS)
                    sut.close()
                }

            tRegister.start()
            tClose.start()
            tRegister.join(5_000L)
            tClose.join(5_000L)

            assertEquals(1, maxConcurrent.get(), "Iteration $iteration: listener callbacks ran concurrently")
            assertTrue(delivered.isNotEmpty(), "Iteration $iteration: expected at least one mirror delivery")
            val finalMirror = delivered.last()
            assertTrue(finalMirror.optedOut, "Iteration $iteration: expected final mirror optedOut=true, got $delivered")
            assertFalse(finalMirror.replayActive, "Iteration $iteration: expected final mirror replayActive=false, got $delivered")
        }
    }

    @Test
    fun `setReplayNetworkMirrorStateListener on enabled client does not deadlock on cross-thread startSessionReplay`() {
        val http = httpServers.mockHttp(total = 1)
        val sut =
            createSut(
                http = http,
                replayInitiallyActive = true,
                networkTimingEnabled = true,
                recordHeaders = true,
                recordBody = true,
            )
        val callbackInvoked = CountDownLatch(1)
        val helperCompleted = AtomicBoolean(false)
        val helperError = AtomicReference<Throwable?>(null)
        val spawnedOnce = AtomicBoolean(false)

        sut.setReplayNetworkMirrorStateListener {
            if (spawnedOnce.compareAndSet(false, true)) {
                val worker =
                    Thread {
                        try {
                            sut.startSessionReplay(true)
                            helperCompleted.set(true)
                        } catch (t: Throwable) {
                            helperError.set(t)
                        }
                    }
                worker.start()
                worker.join(3_000L)
                assertFalse(worker.isAlive, "startSessionReplay(true) deadlocked waiting on setupLock")
                callbackInvoked.countDown()
            }
        }

        assertTrue(callbackInvoked.await(5, TimeUnit.SECONDS))
        assertTrue(helperCompleted.get(), "Expected startSessionReplay(true) to complete, error=${helperError.get()}")
        assertEquals(null, helperError.get())
    }

    private fun newActiveSharedConfig(
        name: String,
        host: String,
    ): PostHogConfig {
        val storage = tmpDir.newFolder(name)
        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        return PostHogConfig(PROJECT_TOKEN, host).apply {
            storagePrefix = File(storage, "events").absolutePath
            replayStoragePrefix = File(storage, "snapshots").absolutePath
            logsStoragePrefix = File(storage, "logs").absolutePath
            aiStoragePrefix = File(storage, "ai").absolutePath
            preloadFeatureFlags = false
            sendFeatureFlagEvent = false
            networkStatus =
                object : PostHogNetworkStatus {
                    override fun isConnected(): Boolean = false
                }
            cachePreferences = prefs
            context = TestPostHogContext()
            sessionReplay = true
            addIntegration(replay)
        }
    }

    @Test
    fun `close while mirror callback is in flight followed by setup with new config leaves active mirror intact`() {
        val server = httpServers.create().apply { start() }
        val host = server.url("/").toString()
        PostHog.setup(newActiveSharedConfig("m1-first", host))

        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)
        val delivered = CopyOnWriteArrayList<PostHogReplayNetworkMirrorState>()

        val registerThread =
            Thread {
                PostHog.setReplayNetworkMirrorStateListener { mirror ->
                    delivered.add(mirror)
                    if (mirror.replayActive && pausedOnce.compareAndSet(false, true)) {
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        registerThread.start()
        try {
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            PostHog.close()
            PostHog.setup(newActiveSharedConfig("m1-second", host))

            releaseCallback.countDown()
            registerThread.join(5_000L)
            assertFalse(registerThread.isAlive, "registerThread did not finish")

            val finalState = delivered.last()
            assertTrue(
                finalState.replayActive,
                "Expected final mirror state after re-setup to be replayActive=true, got $delivered",
            )
            assertFalse(
                finalState.optedOut,
                "Expected final mirror state after re-setup to be optedOut=false, got $delivered",
            )
        } finally {
            releaseCallback.countDown()
            registerThread.join(5_000L)
        }
    }

    @Test
    fun `close while mirror callback is in flight followed by unsubscribe does not invoke unsubscribed listener`() {
        val server = httpServers.create().apply { start() }
        val host = server.url("/").toString()
        PostHog.setup(newActiveSharedConfig("m1-unsub", host))

        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)
        val unsubscribed = AtomicBoolean(false)
        val callsAfterUnsubscribe = AtomicInteger(0)

        val registerThread =
            Thread {
                PostHog.setReplayNetworkMirrorStateListener { mirror ->
                    if (unsubscribed.get()) {
                        callsAfterUnsubscribe.incrementAndGet()
                    }
                    if (mirror.replayActive && pausedOnce.compareAndSet(false, true)) {
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        registerThread.start()
        try {
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            PostHog.close()
            PostHog.setReplayNetworkMirrorStateListener(null)
            unsubscribed.set(true)

            releaseCallback.countDown()
            registerThread.join(5_000L)
            assertFalse(registerThread.isAlive, "registerThread did not finish")

            assertEquals(
                0,
                callsAfterUnsubscribe.get(),
                "Expected no listener invocations after setReplayNetworkMirrorStateListener(null)",
            )
        } finally {
            releaseCallback.countDown()
            registerThread.join(5_000L)
        }
    }

    @Test
    fun `close while mirror callback is in flight followed by replacing listener does not invoke old listener`() {
        val server = httpServers.create().apply { start() }
        val host = server.url("/").toString()
        PostHog.setup(newActiveSharedConfig("m1-replace", host))

        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)
        val replaced = AtomicBoolean(false)
        val oldListenerCallsAfterReplace = AtomicInteger(0)
        val newListenerCalls = AtomicInteger(0)

        val registerThread =
            Thread {
                PostHog.setReplayNetworkMirrorStateListener { mirror ->
                    if (replaced.get()) {
                        oldListenerCallsAfterReplace.incrementAndGet()
                    }
                    if (mirror.replayActive && pausedOnce.compareAndSet(false, true)) {
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        registerThread.start()
        try {
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            PostHog.close()
            PostHog.setReplayNetworkMirrorStateListener {
                newListenerCalls.incrementAndGet()
            }
            replaced.set(true)

            releaseCallback.countDown()
            registerThread.join(5_000L)
            assertFalse(registerThread.isAlive, "registerThread did not finish")

            assertTrue(newListenerCalls.get() >= 1, "Expected replacement listener to receive disabled state")
            assertEquals(
                0,
                oldListenerCallsAfterReplace.get(),
                "Expected replaced listener not to receive closed state after replacement",
            )
        } finally {
            releaseCallback.countDown()
            registerThread.join(5_000L)
        }
    }

    @Test
    fun `setReplayNetworkMirrorStateListener on uninitialized client does not deadlock on cross-thread PostHog setup`() {
        val server = httpServers.create().apply { start() }
        val host = server.url("/").toString()
        val setupCompleted = AtomicBoolean(false)
        val invokedOnce = AtomicBoolean(false)
        val workerRef = AtomicReference<Thread?>(null)

        try {
            PostHog.setReplayNetworkMirrorStateListener { mirror ->
                if (!mirror.replayActive && invokedOnce.compareAndSet(false, true)) {
                    val setupThread =
                        Thread {
                            PostHog.setup(newActiveSharedConfig("m2-cross-thread-setup", host))
                            setupCompleted.set(true)
                        }
                    workerRef.set(setupThread)
                    setupThread.start()
                    setupThread.join(2_000L)
                }
            }

            assertTrue(setupCompleted.get(), "Cross-thread PostHog.setup deadlocked waiting on setupLock")
        } finally {
            workerRef.get()?.join(5_000L)
        }
    }

    @Test
    fun `setReplayNetworkMirrorStateListener after close does not deadlock on cross-thread PostHog setup`() {
        val server = httpServers.create().apply { start() }
        val host = server.url("/").toString()
        PostHog.setup(newActiveSharedConfig("m2-initial", host))
        PostHog.close()

        val setupCompleted = AtomicBoolean(false)
        val invokedOnce = AtomicBoolean(false)
        val workerRef = AtomicReference<Thread?>(null)

        try {
            PostHog.setReplayNetworkMirrorStateListener { mirror ->
                if (!mirror.replayActive && invokedOnce.compareAndSet(false, true)) {
                    val setupThread =
                        Thread {
                            PostHog.setup(newActiveSharedConfig("m2-post-close-setup", host))
                            setupCompleted.set(true)
                        }
                    workerRef.set(setupThread)
                    setupThread.start()
                    setupThread.join(2_000L)
                }
            }

            assertTrue(setupCompleted.get(), "Cross-thread PostHog.setup after close deadlocked waiting on setupLock")
        } finally {
            workerRef.get()?.join(5_000L)
        }
    }

    private fun recordMax(
        target: AtomicInteger,
        candidate: Int,
    ) {
        while (true) {
            val prev = target.get()
            if (candidate <= prev || target.compareAndSet(prev, candidate)) {
                return
            }
        }
    }
}
