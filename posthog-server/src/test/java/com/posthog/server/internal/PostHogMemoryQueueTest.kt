package com.posthog.server.internal

import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogApiEndpoint
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogThreadFactory
import com.posthog.server.TestLogger
import com.posthog.server.awaitExecution
import com.posthog.server.generateEvent
import com.posthog.server.shutdownAndAwaitTermination
import com.posthog.server.unGzip
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

internal class PostHogMemoryQueueTest {
    private val queues = mutableListOf<PostHogMemoryQueue>()
    private val servers = mutableListOf<MockWebServer>()
    private val gates = mutableListOf<CountDownLatch>()
    private val workers = mutableListOf<Thread>()
    private val workerErrors = CopyOnWriteArrayList<Throwable>()

    private fun worker(block: () -> Unit): Thread =
        Thread {
            try {
                block()
            } catch (error: Throwable) {
                workerErrors.add(error)
            }
        }.also { workers.add(it) }

    private fun createMockHttp(vararg responses: MockResponse): MockWebServer {
        val server = if (responses.isEmpty()) com.posthog.server.createMockHttp() else com.posthog.server.createMockHttp(*responses)
        return server.also { servers.add(it) }
    }

    @org.junit.After
    fun cleanup() {
        gates.forEach { it.countDown() }
        try {
            workers.forEach { it.join(5_000) }
            assertTrue("Workers must terminate", workers.none { it.isAlive })
            assertTrue("Worker errors: $workerErrors", workerErrors.isEmpty())
        } finally {
            workers.filter { it.isAlive }.forEach { it.interrupt() }
            try {
                if (!executor.isShutdown) {
                    queues.forEach {
                        it.stop()
                        it.clear()
                    }
                    executor.awaitExecution()
                    executor.shutdownAndAwaitTermination()
                }
            } finally {
                servers.forEach { it.shutdown() }
            }
        }
    }

    private val executor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("Test"))

    private class MutableDateProvider(
        var nowMillis: Long = 0,
    ) : PostHogDateProvider {
        override fun currentDate(): Date = Date(nowMillis)

        override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMillis + seconds * 1000L)

        override fun currentTimeMillis(): Long = nowMillis

        override fun nanoTime(): Long = nowMillis * 1_000_000L
    }

    private fun getSut(
        host: String,
        maxQueueSize: Int = 1000,
        flushAt: Int = 20,
        flushIntervalSeconds: Int = 10,
        dateProvider: PostHogDateProvider = PostHogDeviceDateProvider(),
        maxBatchSize: Int = 50,
        networkStatus: PostHogNetworkStatus? = null,
        retryDelaySeconds: Int = 5,
        fatalFlushTimeoutMs: Long = 2_000L,
        logger: PostHogLogger? = null,
    ): PostHogMemoryQueue {
        val config =
            PostHogConfig("some_api_key", host).apply {
                logger?.let { this.logger = it }
                this.maxQueueSize = maxQueueSize
                this.flushAt = flushAt
                this.networkStatus = networkStatus
                this.maxBatchSize = maxBatchSize
                this.dateProvider = dateProvider
                this.flushIntervalSeconds = flushIntervalSeconds
            }
        val api = PostHogApi(config)
        return PostHogMemoryQueue(
            config,
            api,
            PostHogApiEndpoint.BATCH,
            executor = executor,
            retryDelaySeconds = retryDelaySeconds,
            fatalFlushTimeoutMs = fatalFlushTimeoutMs,
        ).also { queues.add(it) }
    }

    // A fatal $exception event, i.e. one PostHogEvent.isFatalExceptionEvent() marks for the
    // blocking crash path in add().
    private fun generateFatalEvent(): PostHogEvent {
        val event = generateEvent("\$exception")
        event.properties?.put("\$exception_level", "fatal")
        return event
    }

    @Test
    fun `adds a single event`() {
        val http = createMockHttp()
        val url = http.url("/")
        http.enqueue(MockResponse().setBody("{}"))
        val sut = getSut(url.toString(), flushAt = 1)
        val event = generateEvent()
        sut.add(event)
        executor.awaitExecution()

        val request = http.takeRequest()
        assertEquals("POST", request.method)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `does not flush empty queue`() {
        val http = createMockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 1)
        sut.flush()
        executor.awaitExecution()

        assertEquals(0, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `flushes if queue is above threshold`() {
        val http = createMockHttp(MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 2)
        val event = generateEvent()
        sut.add(event)
        sut.add(event.copy())
        executor.awaitExecution()

        val request = http.takeRequest()
        assertEquals("POST", request.method)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `does not flush if queue is below threshold`() {
        val http = createMockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 2)
        val event = generateEvent()
        sut.add(event)
        executor.awaitExecution()

        assertEquals(0, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `discards oldest event when queue is full`() {
        val http = createMockHttp(MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), maxQueueSize = 2, flushAt = 5)

        sut.add(generateEvent("event1"))
        sut.add(generateEvent("event2"))
        sut.add(generateEvent("event3")) // Should discard event1
        executor.awaitExecution()

        sut.flush()

        val request = http.takeRequest()
        val body = request.body.unGzip()

        assertEquals("POST", request.method)
        assertTrue("Body should contain event2", body.contains("event2"))
        assertTrue("Body should contain event3", body.contains("event3"))
        assertFalse("Body should not contain event1", body.contains("event1"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `respects max batch size`() {
        val http = createMockHttp(MockResponse().setBody("{}"), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), maxBatchSize = 2, flushAt = 3)
        (1..3).forEach { index ->
            sut.add(generateEvent("event-$index", java.util.UUID(0, index.toLong())))
        }
        executor.awaitExecution()

        // Should make one request with 2 events (maxBatchSize)
        val request1 = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("POST", request1.method)
        val firstBatch = com.google.gson.JsonParser.parseString(request1.body.unGzip()).asJsonObject.getAsJsonArray("batch")
        assertEquals(listOf("event-1", "event-2"), firstBatch.map { it.asJsonObject["event"].asString })

        // Flush the remaining event
        sut.flush()
        executor.awaitExecution()

        val request2 = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("POST", request2.method)
        val secondBatch = com.google.gson.JsonParser.parseString(request2.body.unGzip()).asJsonObject.getAsJsonArray("batch")
        assertEquals(listOf("event-3"), secondBatch.map { it.asJsonObject["event"].asString })
        assertEquals(0, sut.size)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `flush drains all pending batches`() {
        val http =
            createMockHttp(
                MockResponse().setBody("{}"),
                MockResponse().setBody("{}"),
                MockResponse().setBody("{}"),
            )
        val sut = getSut(http.url("/").toString(), maxBatchSize = 2, flushAt = 10)
        val event = generateEvent()

        repeat(5) {
            sut.add(event.copy())
        }
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()

        assertEquals(3, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `does not flush if network is not connected`() {
        val http = createMockHttp()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 1,
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected() = false
                    },
            )

        sut.add(generateEvent())
        executor.awaitExecution()

        assertEquals(0, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `explicit flush does not flush if network is not connected`() {
        val http = createMockHttp(MockResponse().setBody("{}"))
        var connected = false
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 10,
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected() = connected
                    },
            )

        sut.add(generateEvent())
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()

        assertEquals(0, http.requestCount)

        connected = true
        sut.flush()
        executor.awaitExecution()

        assertEquals(1, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `explicit flush stops draining if network disconnects between batches`() {
        var connected = true
        val http = createMockHttp()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    connected = false
                    return MockResponse().setBody("{}")
                }
            }
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 10,
                maxBatchSize = 2,
                networkStatus =
                    object : PostHogNetworkStatus {
                        override fun isConnected() = connected
                    },
            )

        repeat(3) {
            sut.add(generateEvent())
        }
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()

        assertEquals(1, http.requestCount)

        connected = true
        sut.flush()
        executor.awaitExecution()

        assertEquals(2, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `explicit flush waits for retry pause to expire`() {
        val http =
            createMockHttp(
                MockResponse().setResponseCode(500),
                MockResponse().setBody("{}"),
            )
        val dateProvider = MutableDateProvider()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 10,
                dateProvider = dateProvider,
                retryDelaySeconds = 5,
            )

        sut.add(generateEvent())
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()
        assertEquals(1, http.requestCount)

        sut.flush()
        executor.awaitExecution()
        assertEquals(1, http.requestCount)

        dateProvider.nowMillis += 5_000
        sut.flush()
        executor.awaitExecution()
        assertEquals(2, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `retries on network error`() {
        val http = createMockHttp(MockResponse().setResponseCode(500), MockResponse().setBody("{}"))
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 1,
                flushIntervalSeconds = 1,
                retryDelaySeconds = 1,
            )
        val event = generateEvent()

        sut.start() // Start the timer for retries
        sut.add(event)
        executor.awaitExecution()

        assertEquals(1, http.requestCount)

        val original = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val retry = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val originalEvents = com.google.gson.JsonParser.parseString(original.body.unGzip()).asJsonObject["batch"]
        val retryEvents = com.google.gson.JsonParser.parseString(retry.body.unGzip()).asJsonObject["batch"]
        assertEquals(originalEvents, retryEvents)
        assertEquals(2, http.requestCount)
        sut.stop()
        executor.awaitExecution()
        assertEquals("Retried events must leave the queue", 0, sut.size)
    }

    @Test
    fun `requeues batch when rate limited with a 429`() {
        assertBatchSurvivesStatus(429, failingRequests = 1)
    }

    @Test
    fun `requeues batch when the request times out with a 408`() {
        // OkHttp resends a 408 once by itself, so only a repeated 408 reaches the queue.
        assertBatchSurvivesStatus(408, failingRequests = 2)
    }

    @Test
    fun `drops batch rejected with a 400`() {
        val http = createMockHttp(MockResponse().setResponseCode(400))
        val sut = getSut(http.url("/").toString(), flushAt = 10)

        sut.add(generateEvent())
        executor.awaitExecution()
        sut.flush()
        executor.awaitExecution()

        assertEquals("A rejected batch must not be retried", 0, sut.size)
        assertEquals(1, http.requestCount)
    }

    private fun assertBatchSurvivesStatus(
        statusCode: Int,
        failingRequests: Int,
    ) {
        val failures = Array(failingRequests) { MockResponse().setResponseCode(statusCode) }
        val http = createMockHttp(*failures, MockResponse().setBody("{}"))
        val dateProvider = MutableDateProvider()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 10,
                dateProvider = dateProvider,
                retryDelaySeconds = 5,
            )

        sut.add(generateEvent("event_1"))
        sut.add(generateEvent("event_2"))
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()
        assertEquals("Batch must stay queued after a $statusCode", 2, sut.size)
        assertEquals(failingRequests, http.requestCount)

        // Retry pause must hold before retryDelaySeconds elapses.
        sut.flush()
        executor.awaitExecution()
        assertEquals(failingRequests, http.requestCount)

        dateProvider.nowMillis += 5_000
        sut.flush()
        executor.awaitExecution()

        assertEquals(0, sut.size)
        assertEquals(failingRequests + 1, http.requestCount)
        val requests = List(failingRequests + 1) { kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS)) }
        val batches = requests.map { com.google.gson.JsonParser.parseString(it.body.unGzip()).asJsonObject["batch"] }
        assertEquals(batches.first(), batches.last())
    }

    @Test
    fun `requeues batch when the connection drops with an IOException`() {
        val http =
            createMockHttp(
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
                MockResponse().setBody("{}"),
                MockResponse().setBody("{}"),
            )
        val dateProvider = MutableDateProvider()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 10,
                maxBatchSize = 2,
                dateProvider = dateProvider,
                retryDelaySeconds = 5,
            )

        sut.add(generateEvent("io_event_1"))
        sut.add(generateEvent("io_event_2"))
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()
        assertEquals("Batch must stay queued after a transport failure", 2, sut.size)
        assertEquals(1, http.requestCount)

        // Retry pause must hold before retryDelaySeconds elapses, and newer events queue behind the requeued batch.
        sut.add(generateEvent("io_event_3"))
        sut.flush()
        executor.awaitExecution()
        assertEquals(1, http.requestCount)

        dateProvider.nowMillis += 5_000
        sut.flush()
        executor.awaitExecution()

        assertEquals(0, sut.size)
        kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val retry1 = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val retry1Events =
            com.google.gson.JsonParser.parseString(retry1.body.unGzip())
                .asJsonObject.getAsJsonArray("batch")
                .map { it.asJsonObject["event"].asString }
        assertEquals(listOf("io_event_1", "io_event_2"), retry1Events)

        val retry2 = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val retry2Events =
            com.google.gson.JsonParser.parseString(retry2.body.unGzip())
                .asJsonObject.getAsJsonArray("batch")
                .map { it.asJsonObject["event"].asString }
        assertEquals(listOf("io_event_3"), retry2Events)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `requeue on IOException during concurrent timer flush does not exceed maxQueueSize`() {
        val requestStarted = CountDownLatch(1)
        val releaseRequest = CountDownLatch(1).also { gates.add(it) }
        val flushFinished = CountDownLatch(1)
        val requests = AtomicInteger(0)
        val http = MockWebServer().also { servers.add(it) }
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (requests.getAndIncrement() == 0) {
                        requestStarted.countDown()
                        releaseRequest.await(5, TimeUnit.SECONDS)
                        return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    }
                    return MockResponse().setBody("{}")
                }
            }
        http.start()

        val logger =
            object : PostHogLogger {
                override fun log(message: String) {
                    if (message.startsWith("Retrying in ")) {
                        flushFinished.countDown()
                    }
                }

                override fun isEnabled(): Boolean = true
            }

        val dateProvider = MutableDateProvider()
        val sut =
            getSut(
                http.url("/").toString(),
                maxQueueSize = 2,
                maxBatchSize = 2,
                flushAt = 10,
                flushIntervalSeconds = 1,
                dateProvider = dateProvider,
                retryDelaySeconds = 60,
                logger = logger,
            )

        sut.add(generateEvent("old_1"))
        sut.add(generateEvent("old_2"))
        executor.awaitExecution()

        sut.start()
        assertTrue(
            "Expected timer flush to reach the server",
            requestStarted.await(5, TimeUnit.SECONDS),
        )

        sut.add(generateEvent("new_1"))
        sut.add(generateEvent("new_2"))
        executor.awaitExecution()
        assertEquals(2, sut.size)

        releaseRequest.countDown()
        assertTrue(
            "Expected failed timer flush to complete",
            flushFinished.await(5, TimeUnit.SECONDS),
        )
        sut.stop()
        executor.awaitExecution()

        assertEquals("Queue size must stay bounded by maxQueueSize after requeue", 2, sut.size)
    }

    @Test
    fun `clears queue`() {
        val http = createMockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 10)
        val event = generateEvent()
        sut.add(event)
        sut.add(event.copy())
        executor.awaitExecution()

        sut.clear()
        executor.awaitExecution()

        sut.flush()
        executor.awaitExecution()

        // No requests should be made after clearing
        assertEquals(0, http.requestCount)

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `starts and stops timer`() {
        val http = createMockHttp(MockResponse().setBody("{}"), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100, flushIntervalSeconds = 1)
        sut.start()
        sut.add(generateEvent("timer-event"))
        executor.awaitExecution()
        val timedRequest = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        assertTrue(timedRequest.body.unGzip().contains("timer-event"))

        sut.stop()
        executor.awaitExecution()
        sut.add(generateEvent("after-stop"))
        executor.awaitExecution()
        kotlin.test.assertNull(http.takeRequest(1500, TimeUnit.MILLISECONDS), "A stopped timer must not send")
        assertEquals(1, sut.size)
        sut.flush()
        val explicitRequest = kotlin.test.assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        assertTrue(explicitRequest.body.unGzip().contains("after-stop"))
    }

    @Test
    fun `a fatal exception event is sent before add returns`() {
        val http = createMockHttp(MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100)

        // add() blocks on the fatal path, so the request must already be there when it returns —
        // no executor await, no waiting takeRequest.
        sut.add(generateFatalEvent())

        assertEquals(1, http.requestCount)
        val body = http.takeRequest().body.unGzip()
        assertTrue("Body should contain the fatal exception event", body.contains("\$exception"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `the fatal path is ordered behind a pending enqueue instead of racing it`() {
        val http = createMockHttp(MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100)

        // Park the single queue thread so the enqueue below is provably still pending: the
        // crash-path race, made deterministic without any sleeping.
        val blocked = CountDownLatch(1).also { gates.add(it) }
        executor.execute { blocked.await() }

        sut.add(generateEvent("earlier_event"))

        // The fatal add has to wait for the parked thread, so nothing can have been sent yet.
        val sender = worker { sut.add(generateFatalEvent()) }
        sender.start()
        assertEquals(0, http.requestCount)

        blocked.countDown()
        sender.join(5_000)
        assertFalse("Expected the fatal add to return once the queue drained", sender.isAlive)

        // Both the pending earlier event and the fatal event went out.
        val body = http.takeRequest().body.unGzip()
        assertTrue("Body should contain the earlier pending event", body.contains("earlier_event"))
        assertTrue("Body should contain the fatal exception event", body.contains("\$exception"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `the fatal path drains a backlog larger than maxBatchSize so the crash event is not stranded`() {
        // 5 older events + the fatal one at maxBatchSize=2 need 3 sequential batches; a single
        // bounded batch would send only the oldest 2 and strand the crash event (FIFO puts it last).
        val http =
            createMockHttp(
                MockResponse().setBody("{}"),
                MockResponse().setBody("{}"),
                MockResponse().setBody("{}"),
            )
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxBatchSize = 2)

        repeat(5) { sut.add(generateEvent("backlog_event_$it")) }
        executor.awaitExecution()
        assertEquals(0, http.requestCount)

        sut.add(generateFatalEvent())

        assertEquals(3, http.requestCount)
        // Front-inserted, so the crash event rides the very first batch instead of trailing the
        // backlog.
        val firstBody = http.takeRequest().body.unGzip()
        assertTrue("The crash event must be in the first drained batch", firstBody.contains("\$exception"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `the fatal event gets its wire attempt even when the first batch fails`() {
        // A retriable failure requeues the batch and stops the drain (no retry loops on a crashing
        // process). With the fatal event appended last it would never have reached the wire; front
        // insertion puts it in that first, only attempt.
        val http = createMockHttp(MockResponse().setResponseCode(500))
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxBatchSize = 2)

        repeat(5) { sut.add(generateEvent("backlog_event_$it")) }
        executor.awaitExecution()

        sut.add(generateFatalEvent())

        assertEquals(1, http.requestCount)
        val body = http.takeRequest().body.unGzip()
        assertTrue("The failed attempt must have carried the crash event", body.contains("\$exception"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `the fatal path waits out a flush already in progress instead of giving up`() {
        // A periodic-timer flush racing the crash used to make the fatal drain a silent no-op: the
        // drain saw no progress and returned with the crash event still queued.
        val gate = CountDownLatch(1).also { gates.add(it) }
        val firstRequestReceived = CountDownLatch(1)
        val requestBodies = CopyOnWriteArrayList<String>()
        val http = MockWebServer().also { servers.add(it) }
        http.dispatcher =
            object : Dispatcher() {
                private val requests = AtomicInteger(0)

                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestBodies.add(request.body.unGzip())
                    if (requests.getAndIncrement() == 0) {
                        firstRequestReceived.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                    }
                    return MockResponse().setBody("{}")
                }
            }
        http.start()
        val sut = getSut(http.url("/").toString(), flushAt = 100)

        sut.add(generateEvent("pre_event"))
        executor.awaitExecution()

        // A stand-in for the periodic timer: flush() runs inline on this thread and parks in the
        // gated request while holding the isFlushing flag.
        val flusher = worker { sut.flush() }
        flusher.start()
        assertTrue(
            "Expected the concurrent flush to reach the server and hold the flag",
            firstRequestReceived.await(5, TimeUnit.SECONDS),
        )

        val sender = worker { sut.add(generateFatalEvent()) }
        sender.start()
        val waitingBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (sender.isAlive && sender.state != Thread.State.TIMED_WAITING && System.nanoTime() < waitingBy) {
            Thread.yield()
        }
        assertEquals(Thread.State.TIMED_WAITING, sender.state)
        gate.countDown()

        sender.join(5_000)
        flusher.join(5_000)
        assertFalse("Expected the fatal add to return", sender.isAlive)

        assertTrue(
            "The crash event must be sent once the concurrent flush finished, got: $requestBodies",
            requestBodies.any { it.contains("\$exception") },
        )

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `a fatal event parked at the head after a failed attempt is not evicted by capacity trimming`() {
        // First attempt fails, requeueing the fatal event at the deque head; in a process that
        // survived, later ordinary captures reaching maxQueueSize used to evict the head as the
        // "oldest" event — discarding the crash before any retry could send it.
        val http = createMockHttp(MockResponse().setResponseCode(500), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxQueueSize = 2, retryDelaySeconds = 0)

        sut.add(generateFatalEvent())
        assertEquals(1, http.requestCount)

        // Two ordinary events on a full queue: eviction must take the non-fatal one.
        sut.add(generateEvent("ordinary_1"))
        sut.add(generateEvent("ordinary_2"))
        executor.awaitExecution()

        sut.flush()
        assertEquals(2, http.requestCount)
        http.takeRequest() // the failed first attempt
        val retryBody = http.takeRequest().body.unGzip()
        assertTrue("The retried batch must still contain the crash event", retryBody.contains("\$exception"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `maxQueueSize stays a hard bound even when every queued event is fatal`() {
        // Persistent send failures in a surviving process can park fatal events; the fatal-eviction
        // preference must not turn the cap into unbounded growth — with only fatal events queued,
        // the oldest one is evicted anyway.
        val http =
            createMockHttp(
                MockResponse().setResponseCode(500),
                MockResponse().setResponseCode(500),
                MockResponse().setBody("{}"),
            )
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxQueueSize = 1, retryDelaySeconds = 0)

        val fatalA = generateFatalEvent().also { it.properties?.put("marker", "fatal_a") }
        val fatalB = generateFatalEvent().also { it.properties?.put("marker", "fatal_b") }

        sut.add(fatalA)
        sut.add(fatalB)
        assertEquals(2, http.requestCount)
        http.takeRequest()
        http.takeRequest()

        // Only the newer fatal event survived the cap; the retry sends it alone.
        sut.flush()
        assertEquals(3, http.requestCount)
        val retryBody = http.takeRequest().body.unGzip()
        assertTrue("The newest fatal event must survive", retryBody.contains("fatal_b"))
        assertFalse("The evicted fatal event must be gone", retryBody.contains("fatal_a"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `ordinary traffic is dropped rather than displacing a parked fatal event`() {
        val http = createMockHttp(MockResponse().setResponseCode(500), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxQueueSize = 1, retryDelaySeconds = 0)

        val fatal = generateFatalEvent().also { it.properties?.put("marker", "fatal_a") }
        sut.add(fatal)
        assertEquals(1, http.requestCount)
        http.takeRequest()

        // The queue is full of exactly one parked crash report; the ordinary event loses.
        sut.add(generateEvent("ordinary_1"))
        executor.awaitExecution()

        sut.flush()
        assertEquals(2, http.requestCount)
        val retryBody = http.takeRequest().body.unGzip()
        assertTrue("The parked fatal event must survive ordinary traffic", retryBody.contains("fatal_a"))
        assertFalse("The ordinary event must have been dropped", retryBody.contains("ordinary_1"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `fatal-on-fatal eviction removes the oldest crash report, not the newest`() {
        // Fatal records are front-inserted (head is NEWEST), so all-fatal trimming must take the
        // tail; taking the head would silently discard the most recent crash.
        val http =
            createMockHttp(
                MockResponse().setResponseCode(500),
                MockResponse().setResponseCode(500),
                MockResponse().setResponseCode(500),
                MockResponse().setBody("{}"),
            )
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxQueueSize = 2, retryDelaySeconds = 0)

        listOf("fatal_a", "fatal_b", "fatal_c").forEach { marker ->
            sut.add(generateFatalEvent().also { it.properties?.put("marker", marker) })
        }
        assertEquals(3, http.requestCount)
        repeat(3) { http.takeRequest() }

        sut.flush()
        assertEquals(4, http.requestCount)
        val retryBody = http.takeRequest().body.unGzip()
        assertTrue("The newest crash reports must survive", retryBody.contains("fatal_b"))
        assertTrue("The newest crash reports must survive", retryBody.contains("fatal_c"))
        assertFalse("The oldest crash report is the one trimmed", retryBody.contains("fatal_a"))

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `the fatal path still flushes when the calling thread is already interrupted`() {
        val http = createMockHttp(MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100)

        // A crash on a thread some shutdown just interrupted must not lose its flush.
        Thread.currentThread().interrupt()
        try {
            sut.add(generateFatalEvent())
            assertEquals(1, http.requestCount)
            assertTrue(
                "Expected the interrupt flag to be restored for the caller",
                Thread.currentThread().isInterrupted,
            )
        } finally {
            // Never leak the interrupt into whatever runs next on this thread.
            Thread.interrupted()
        }

        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    @Test
    fun `the fatal path gives up after the timeout instead of hanging the crashing thread`() {
        val http = createMockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 100, fatalFlushTimeoutMs = 200)

        // Occupy the single queue thread so the fatal enqueue-and-drain task can never run.
        val blocked = CountDownLatch(1).also { gates.add(it) }
        executor.execute { blocked.await() }

        val startedAt = System.nanoTime()
        sut.add(generateFatalEvent())
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("Expected to wait for the timeout, waited $elapsedMs ms", elapsedMs >= 200)
        assertTrue("Expected to return right after the timeout, waited $elapsedMs ms", elapsedMs < 2_000)
        assertEquals(0, http.requestCount)

        blocked.countDown()
        http.shutdown()
        executor.shutdownAndAwaitTermination()
    }

    private class GatedHttp(
        val server: MockWebServer,
        val firstRequestReceived: CountDownLatch,
        val release: CountDownLatch,
    )

    private fun gatedHttp(firstResponseCode: Int): GatedHttp {
        val gated = GatedHttp(MockWebServer().also { servers.add(it) }, CountDownLatch(1), CountDownLatch(1).also { gates.add(it) })
        val requests = AtomicInteger(0)
        gated.server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (requests.getAndIncrement() > 0) {
                        return MockResponse().setBody("{}")
                    }
                    gated.firstRequestReceived.countDown()
                    gated.release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(firstResponseCode).setBody("{}")
                }
            }
        gated.server.start()
        return gated
    }

    private fun flushForShutdownBehindAnotherFlush(
        firstResponseCode: Int,
        interruptCloser: Boolean = false,
    ): Int {
        val http = gatedHttp(firstResponseCode)
        val sut = getSut(http.server.url("/").toString(), flushAt = 100, maxBatchSize = 1)
        repeat(3) { sut.add(generateEvent("event_$it")) }
        executor.awaitExecution()

        worker { sut.flush() }.start()
        assertTrue(http.firstRequestReceived.await(5, TimeUnit.SECONDS))
        val closer =
            worker {
                if (interruptCloser) {
                    Thread.currentThread().interrupt()
                }
                sut.flushForShutdown()
                if (interruptCloser) {
                    assertTrue("Expected the interrupt flag to be restored", Thread.currentThread().isInterrupted)
                }
            }
        closer.start()
        closer.join(200)
        assertTrue("Expected flushForShutdown to wait for the flush in progress", closer.isAlive)

        http.release.countDown()
        closer.join(5_000)
        assertFalse(closer.isAlive)
        assertFalse(sut.shutdownFlushCutShort)
        return http.server.requestCount
    }

    @Test
    fun `flushForShutdown waits for a flush in progress and sends the rest`() {
        assertEquals(3, flushForShutdownBehindAnotherFlush(firstResponseCode = 200))
    }

    @Test
    fun `an interrupted flushForShutdown still waits for a flush in progress and sends the rest`() {
        assertEquals(3, flushForShutdownBehindAnotherFlush(firstResponseCode = 200, interruptCloser = true))
    }

    @Test
    fun `an interrupted flushForShutdown on an idle queue sends everything before it returns`() {
        val http = createMockHttp(MockResponse().setBody("{}"), MockResponse().setBody("{}"), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100, maxBatchSize = 1)
        repeat(3) { sut.add(generateEvent("event_$it")) }
        executor.awaitExecution()

        // Parks the queue thread so the drain is still pending if flushForShutdown returns early.
        val blocked = CountDownLatch(1).also { gates.add(it) }
        executor.execute { blocked.await() }
        val requestsAtReturn = AtomicInteger(-1)
        val closer =
            worker {
                Thread.currentThread().interrupt()
                sut.flushForShutdown()
                requestsAtReturn.set(http.requestCount)
                assertTrue("Expected the interrupt flag to be restored", Thread.currentThread().isInterrupted)
            }
        closer.start()
        closer.join(200)
        assertTrue("Expected an interrupted flushForShutdown to wait for its drain", closer.isAlive)

        blocked.countDown()
        closer.join(5_000)
        assertFalse(closer.isAlive)
        assertEquals(3, requestsAtReturn.get())
        assertFalse(sut.shutdownFlushCutShort)
    }

    @Test
    fun `flushForShutdown warns and returns when interrupted while waiting for a flush in progress`() {
        val logger = TestLogger()
        val http = gatedHttp(firstResponseCode = 200)
        val sut = getSut(http.server.url("/").toString(), flushAt = 100, maxBatchSize = 1, logger = logger)
        repeat(3) { sut.add(generateEvent("event_$it")) }
        executor.awaitExecution()

        worker { sut.flush() }.start()
        assertTrue(http.firstRequestReceived.await(5, TimeUnit.SECONDS))
        val closer = interruptedShutdown(sut)

        closer.join(5_000)
        assertFalse(closer.isAlive)
        assertTrue(
            logger.warnings.toString(),
            logger.warnings.contains("Shutdown flush was interrupted, so some events may not be sent yet."),
        )
        assertTrue(sut.shutdownFlushCutShort)

        http.release.countDown()
        sut.flushForShutdown()
        assertFalse("Expected a later shutdown flush that completes to clear the flag", sut.shutdownFlushCutShort)
    }

    @Test
    fun `flushForShutdown warns and returns when interrupted while its drain waits`() {
        val logger = TestLogger()
        val http = createMockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 100, logger = logger)
        sut.add(generateEvent())
        executor.awaitExecution()

        val blocked = CountDownLatch(1).also { gates.add(it) }
        executor.execute { blocked.await() }
        val closer = interruptedShutdown(sut)

        closer.join(5_000)
        assertFalse(closer.isAlive)
        assertTrue(
            logger.warnings.toString(),
            logger.warnings.contains("Shutdown flush was interrupted, so some events may not be sent yet."),
        )
        assertTrue(sut.shutdownFlushCutShort)
    }

    // Starts flushForShutdown on a worker, interrupts it once it is waiting, and checks the flag survives.
    private fun interruptedShutdown(sut: PostHogMemoryQueue): Thread {
        val closer =
            worker {
                sut.flushForShutdown()
                assertTrue("Expected the interrupt flag to be restored", Thread.currentThread().isInterrupted)
            }
        closer.start()
        closer.join(200)
        assertTrue("Expected flushForShutdown to be waiting", closer.isAlive)
        closer.interrupt()
        return closer
    }

    @Test
    fun `flushForShutdown does not try again when the flush it waited for failed`() {
        assertEquals(1, flushForShutdownBehindAnotherFlush(firstResponseCode = 500))
    }

    @Test
    fun `flushForShutdown ignores the retry pause of an earlier flush`() {
        val http = createMockHttp(MockResponse().setResponseCode(500), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100)
        sut.add(generateEvent())
        sut.flush()

        sut.flush()
        assertEquals(1, http.requestCount)
        sut.flushForShutdown()
        assertEquals(2, http.requestCount)
    }

    @Test
    fun `flushForShutdown is not held off by add traffic that keeps flushing`() {
        withAddTraffic { sut ->
            val closer = worker { sut.flushForShutdown() }
            closer.start()
            closer.join(2_500)
            assertFalse("Expected flushForShutdown to return while add() traffic keeps flushing", closer.isAlive)
        }
    }

    @Test
    fun `two concurrent flushForShutdown calls are not held off by add traffic`() {
        withAddTraffic { sut ->
            val closers = List(2) { worker { sut.flushForShutdown() } }
            closers.forEach { it.start() }
            val deadline = System.currentTimeMillis() + 3_000
            closers.forEach { it.join(maxOf(1, deadline - System.currentTimeMillis())) }
            assertTrue("Expected both shutdown flushes to return while add() traffic keeps flushing", closers.none { it.isAlive })
        }
    }

    @Test
    fun `flushForShutdown retries after a normal flush that only skipped because of an old retry pause`() {
        val http = createMockHttp(MockResponse().setResponseCode(500), MockResponse().setBody("{}"))
        val sut = getSut(http.url("/").toString(), flushAt = 100)
        sut.add(generateEvent())
        sut.flush()
        assertEquals(1, http.requestCount)

        // a normal flush takes the flag but its task waits behind the parked queue thread
        val blocked = CountDownLatch(1).also { gates.add(it) }
        executor.execute { blocked.await() }
        worker { sut.flush() }.start()
        Thread.sleep(200)
        val closer = worker { sut.flushForShutdown() }
        closer.start()
        closer.join(200)
        assertTrue("Expected flushForShutdown to wait for the flush in progress", closer.isAlive)

        blocked.countDown()
        closer.join(5_000)
        assertFalse(closer.isAlive)
        assertEquals(2, http.requestCount)
    }

    private fun withAddTraffic(block: (PostHogMemoryQueue) -> Unit) {
        val slow = AtomicBoolean(true)
        val firstRequestReceived = CountDownLatch(1)
        val http = MockWebServer().also { servers.add(it) }
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    firstRequestReceived.countDown()
                    if (slow.get()) {
                        Thread.sleep(300)
                    }
                    return MockResponse().setBody("{}")
                }
            }
        http.start()
        // flushAt = 1 makes every add() take the flushing flag for a whole request.
        val sut = getSut(http.url("/").toString(), flushAt = 1, maxBatchSize = 1_000)
        val traffic = AtomicBoolean(true)
        val producer =
            worker {
                while (traffic.get()) {
                    sut.add(generateEvent())
                    Thread.sleep(5)
                }
            }
        producer.start()
        try {
            assertTrue(firstRequestReceived.await(5, TimeUnit.SECONDS))
            block(sut)
        } finally {
            traffic.set(false)
            slow.set(false)
        }
    }
}
