package com.posthog

import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkTimingResponseBody
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.replay.RREvent
import okhttp3.Cache
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.GzipSink
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class PostHogOkHttpInterceptorTest {
    private data class ExpectedHeaders(
        val distinctId: String? = null,
        val sessionId: String? = null,
        val windowId: String? = null,
    )

    private data class HostMatchingCase(
        val name: String,
        val configHosts: List<String>?,
        val requestHost: String,
        val shouldInject: Boolean,
    )

    private data class HeaderMutationCase(
        val name: String,
        val configHosts: List<String>?,
        val requestHost: String = PRIMARY_HOST,
        val captureNetworkTelemetry: Boolean = false,
        val endSessionBeforeRequest: Boolean = false,
        val initialHeaders: ExpectedHeaders = ExpectedHeaders(),
        val expectedHeaders: (PostHogInterface) -> ExpectedHeaders,
    )

    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun `host matching cases inject tracing headers as expected`() {
        HOST_MATCHING_CASES.forEach { testCase ->
            withTracingSut(tracingHeaders = testCase.configHosts) { postHog ->
                withServer { server ->
                    server.enqueue(MockResponse().setBody("ok"))

                    val client = newClient(postHog)
                    try {
                        executeRequest(client, server, testCase.requestHost)

                        val recordedRequest = takeRecordedRequest(server)
                        val expectedHeaders =
                            if (testCase.shouldInject) {
                                ExpectedHeaders(
                                    distinctId = postHog.distinctId(),
                                    sessionId = postHog.getSessionId()?.toString(),
                                )
                            } else {
                                ExpectedHeaders()
                            }

                        assertHeaders(recordedRequest, expectedHeaders, testCase.name)
                    } finally {
                        client.shutdown()
                    }
                }
            }
        }
    }

    @Test
    fun `tracing header mutation cases behave as expected`() {
        HEADER_MUTATION_CASES.forEach { testCase ->
            withTracingSut(tracingHeaders = testCase.configHosts) { postHog ->
                if (testCase.endSessionBeforeRequest) {
                    postHog.endSession()
                }

                withServer { server ->
                    server.enqueue(MockResponse().setBody("ok"))

                    val client = newClient(postHog, captureNetworkTelemetry = testCase.captureNetworkTelemetry)
                    try {
                        executeRequest(
                            client = client,
                            server = server,
                            host = testCase.requestHost,
                            requestBuilder = requestBuilder(testCase.initialHeaders),
                        )

                        val recordedRequest = takeRecordedRequest(server)
                        assertHeaders(recordedRequest, testCase.expectedHeaders(postHog), testCase.name)
                    } finally {
                        client.shutdown()
                    }
                }
            }
        }
    }

    private fun assertHeaders(
        recordedRequest: RecordedRequest,
        expectedHeaders: ExpectedHeaders,
        caseName: String,
    ) {
        assertEquals(
            expectedHeaders.distinctId,
            recordedRequest.getHeader(DISTINCT_ID_HEADER),
            "$caseName: unexpected distinct id header",
        )
        assertEquals(
            expectedHeaders.sessionId,
            recordedRequest.getHeader(SESSION_ID_HEADER),
            "$caseName: unexpected session id header",
        )
        assertEquals(
            expectedHeaders.windowId,
            recordedRequest.getHeader(WINDOW_ID_HEADER),
            "$caseName: unexpected window id header",
        )
    }

    private fun requestBuilder(initialHeaders: ExpectedHeaders): Request.Builder {
        return Request.Builder().apply {
            initialHeaders.distinctId?.let { header(DISTINCT_ID_HEADER, it) }
            initialHeaders.sessionId?.let { header(SESSION_ID_HEADER, it) }
            initialHeaders.windowId?.let { header(WINDOW_ID_HEADER, it) }
        }
    }

    private fun executeRequest(
        client: OkHttpClient,
        server: MockWebServer,
        host: String,
        requestBuilder: Request.Builder = Request.Builder(),
    ) {
        val request =
            requestBuilder
                .url(server.url("/test").newBuilder().host(host).build())
                .build()

        client.newCall(request).execute().use { response ->
            response.body?.string()
        }
    }

    private fun takeRecordedRequest(server: MockWebServer): RecordedRequest {
        return server.takeRequest(5, TimeUnit.SECONDS)
            ?: error("Timed out waiting for request")
    }

    private fun newClient(
        postHog: PostHogInterface,
        captureNetworkTelemetry: Boolean = false,
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .dns(LOOPBACK_DNS)
            .addInterceptor(
                PostHogOkHttpInterceptor(
                    captureNetworkTelemetry = captureNetworkTelemetry,
                    postHog = postHog,
                ),
            )
            .build()
    }

    private fun withServer(block: (MockWebServer) -> Unit) {
        val server = MockWebServer()
        server.start()
        try {
            block(server)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `network requests go to the replay handler when it batches them`() {
        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val captured = java.util.Collections.synchronizedList(mutableListOf<String>())
        withTracingSut(tracingHeaders = null, replay = replay, cachedCapturePerformance = NETWORK_TIMING_ON, beforeSend = {
            captured.add(it.event)
            it
        }) { postHog ->
            postHog.startSession()
            try {
                assertTrue(postHog.isSessionReplayActive())
                withServer { server ->
                    server.enqueue(MockResponse().setBody("ok"))
                    val client = newClient(postHog, captureNetworkTelemetry = true)
                    try {
                        executeRequest(client = client, server = server, host = PRIMARY_HOST)
                    } finally {
                        client.shutdown()
                    }
                }

                val event = replay.replayEvents.single()
                assertEquals("rrweb/network@1", (event.data as Map<*, *>)["plugin"])
                // Batched records are not also captured directly.
                assertTrue("\$snapshot" !in captured)
            } finally {
                postHog.endSession()
            }
        }
    }

    @Test
    fun `network requests through the shared PostHog client go to the replay handler`() {
        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val captured = java.util.Collections.synchronizedList(mutableListOf<String>())
        withTracingSut(tracingHeaders = null, replay = replay, cachedCapturePerformance = NETWORK_TIMING_ON, beforeSend = {
            captured.add(it.event)
            it
        }) { postHog ->
            PostHog.overrideSharedInstance(postHog)
            postHog.startSession()
            try {
                withServer { server ->
                    server.enqueue(MockResponse().setBody("ok"))
                    // The PostHog companion, which forwards to the shared instance.
                    val client = newClient(PostHog, captureNetworkTelemetry = true)
                    try {
                        executeRequest(client = client, server = server, host = PRIMARY_HOST)
                    } finally {
                        client.shutdown()
                    }
                }

                assertEquals(1, replay.replayEvents.size)
                assertTrue("\$snapshot" !in captured)
            } finally {
                postHog.endSession()
                PostHog.resetSharedInstance()
            }
        }
    }

    @Test
    fun `network requests are not recorded when no remote config is loaded or cached`() {
        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val captured = java.util.Collections.synchronizedList(mutableListOf<String>())
        withTracingSut(tracingHeaders = null, replay = replay, beforeSend = {
            captured.add(it.event)
            it
        }) { postHog ->
            postHog.startSession()
            try {
                assertTrue(postHog.isSessionReplayActive())
                withServer { server ->
                    server.enqueue(MockResponse().setBody("ok"))
                    val client = newClient(postHog, captureNetworkTelemetry = true)
                    try {
                        executeRequest(client = client, server = server, host = PRIMARY_HOST)
                    } finally {
                        client.shutdown()
                    }
                }

                assertTrue(replay.replayEvents.isEmpty())
                assertTrue("\$snapshot" !in captured)
            } finally {
                postHog.endSession()
            }
        }
    }

    @Test
    fun `network requests are not recorded before setup and still succeed`() {
        val replay = PostHogSessionReplayHandlerFake(true)
        val captured = java.util.Collections.synchronizedList(mutableListOf<String>())
        withTracingSut(tracingHeaders = null, replay = replay, cachedCapturePerformance = NETWORK_TIMING_ON, beforeSend = {
            captured.add(it.event)
            it
        }) { postHog ->
            val notSetUp =
                object : PostHogInterface by postHog {
                    override fun <T : PostHogConfig> getConfig(): T? = null
                }
            notSetUp.startSession()
            try {
                assertNull(notSetUp.getConfig<PostHogConfig>())
                assertTrue(notSetUp.isSessionReplayActive())
                withServer { server ->
                    server.enqueue(MockResponse().setBody("ok"))
                    val client = newClient(notSetUp, captureNetworkTelemetry = true)
                    try {
                        val request = Request.Builder().url(server.url("/test").newBuilder().host(PRIMARY_HOST).build()).build()
                        client.newCall(request).execute().use { response ->
                            assertEquals(200, response.code)
                            assertEquals("ok", response.body?.string())
                        }
                    } finally {
                        client.shutdown()
                    }
                }

                assertTrue(replay.replayEvents.isEmpty())
                assertTrue("\$snapshot" !in captured)
            } finally {
                notSetUp.endSession()
            }
        }
    }

    @Test
    fun `timestamp is the clock before the request and duration includes the time inside the chain`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 200, after = 100)) { client ->
                client.fetch(r.get("/slow"))
            }

            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(300L, item.long("duration"))
        }

    @Test
    fun `a cache hit records the time of this request and not the cached one`() =
        withRecording { r ->
            withCache { cache ->
                r.server.enqueue(MockResponse().setHeader("Cache-Control", "max-age=3600").setBody("cached"))
                r.withClient(httpCache = cache) { client ->
                    client.fetch(r.get("/cached"))
                    r.replay.replayEvents.clear()
                    r.clock.millis += ONE_DAY_MS
                    val secondStart = r.clock.millis

                    client.fetch(r.get("/cached"))

                    assertEquals(1, r.server.requestCount)
                    val item = r.items().single()
                    assertEquals(secondStart, item.long("timestamp"))
                    assertEquals(0L, item.long("duration"))
                    assertEquals(0L, item.long("transferSize"))
                }
            }
        }

    @Test
    fun `a failed connection is recorded without a status or size and the exception is rethrown`() =
        withRecording { r ->
            val url = r.server.url("/down").newBuilder().port(closedPort()).build()
            val start = r.clock.millis

            r.withClient { client ->
                assertFailsWith<IOException> { client.fetch(Request.Builder().url(url).build()) }
            }

            val item = r.items().single()
            assertEquals(url.toString(), item["name"])
            assertEquals("GET", item["method"])
            assertEquals(start, item.long("timestamp"))
            assertFalse(item.containsKey("responseStatus"))
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `a timeout records the elapsed time and rethrows the same exception`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val timeout = SocketTimeoutException("timed out")
            val failing =
                Interceptor {
                    r.clock.millis += 10_000
                    throw timeout
                }

            r.withClient(inner = failing) { client ->
                val thrown = assertFailsWith<SocketTimeoutException> { client.fetch(r.get("/slow")) }
                assertSame(timeout, thrown)
            }

            val item = r.items().single()
            assertEquals(10_000L, item.long("duration"))
            assertFalse(item.containsKey("responseStatus"))
        }

    @Test
    fun `a runtime exception from the chain is recorded and rethrown as the same object`() =
        withRecording { r ->
            val failure = IllegalStateException("boom")
            val failing = Interceptor { throw failure }

            r.withClient(inner = failing) { client ->
                val thrown = assertFailsWith<IllegalStateException> { client.fetch(r.get("/boom")) }
                assertSame(failure, thrown)
            }

            val item = r.items().single()
            assertFalse(item.containsKey("responseStatus"))
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `an error status is a normal item with that status`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setResponseCode(500).setBody("oops"))

            r.withClient { client -> client.fetch(r.get("/error")) }

            assertEquals(500, r.items().single()["responseStatus"])
        }

    @Test
    fun `a request that fails after a followed redirect is recorded with the original url and no status`() =
        withRecording { r ->
            val deadUrl = r.server.url("/new").newBuilder().port(closedPort()).build()
            r.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", deadUrl.toString()))
            val original = r.server.url("/old")

            r.withClient { client ->
                assertFailsWith<IOException> { client.fetch(Request.Builder().url(original).build()) }
            }

            val item = r.items().single()
            assertEquals(original.toString(), item["name"])
            assertFalse(item.containsKey("responseStatus"))
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `transfer size follows the known sizes of the request and response bodies`() =
        withRecording { r ->
            val hundredBytes = "a".repeat(100).toRequestBody()
            val cases =
                listOf(
                    SizeCase("known response size", { MockResponse().setBody("x".repeat(2048)) }, { get(it) }, 2048L),
                    SizeCase(
                        "request body plus response",
                        { MockResponse().setBody("x".repeat(2048)) },
                        { post(it, hundredBytes) },
                        2148L,
                    ),
                    SizeCase(
                        "chunked response",
                        { MockResponse().setChunkedBody("x".repeat(100), 10) },
                        { post(it, hundredBytes) },
                        null,
                    ),
                    SizeCase("no content", { MockResponse().setResponseCode(204) }, { get(it) }, null),
                    SizeCase(
                        "head with announced length",
                        { MockResponse().setHeader("Content-Length", "2048") },
                        { Request.Builder().url(it).head().build() },
                        null,
                    ),
                )

            r.withClient { client ->
                cases.forEach { case ->
                    r.replay.replayEvents.clear()
                    r.server.enqueue(case.response())

                    client.fetch(case.request(r.server.url("/size")))

                    val item = r.items().single()
                    if (case.expected == null) {
                        assertFalse(item.containsKey("transferSize"), case.name)
                    } else {
                        assertEquals(case.expected, item.long("transferSize"), case.name)
                    }
                }
            }
        }

    @Test
    fun `a failed request with a body has no transfer size`() =
        withRecording { r ->
            val url = r.server.url("/down").newBuilder().port(closedPort()).build()

            r.withClient { client ->
                assertFailsWith<IOException> {
                    client.fetch(Request.Builder().url(url).post("a".repeat(100).toRequestBody()).build())
                }
            }

            assertFalse(r.items().single().containsKey("transferSize"))
        }

    @Test
    fun `a conditional request answered with not modified has transfer size zero`() =
        withRecording { r ->
            withCache { cache ->
                r.server.enqueue(MockResponse().setHeader("ETag", "\"v1\"").setHeader("Cache-Control", "no-cache").setBody("first"))
                r.server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"v1\""))
                r.withClient(httpCache = cache) { client ->
                    client.fetch(r.get("/validated"))
                    r.replay.replayEvents.clear()

                    client.fetch(r.get("/validated"))

                    assertEquals(2, r.server.requestCount)
                    assertEquals(0L, r.items().single().long("transferSize"))
                }
            }
        }

    @Test
    fun `a conditional request answered with a new body has the real transfer size`() =
        withRecording { r ->
            withCache { cache ->
                r.server.enqueue(MockResponse().setHeader("ETag", "\"v1\"").setHeader("Cache-Control", "no-cache").setBody("first"))
                r.server.enqueue(
                    MockResponse().setHeader("ETag", "\"v2\"").setHeader("Cache-Control", "no-cache").setBody("y".repeat(2048)),
                )
                r.withClient(httpCache = cache) { client ->
                    client.fetch(r.get("/validated"))
                    r.replay.replayEvents.clear()

                    client.fetch(r.get("/validated"))

                    assertEquals(2048L, r.items().single().long("transferSize"))
                }
            }
        }

    @Test
    fun `a websocket upgrade is not recorded and a later request is`() =
        withRecording { r ->
            val finished = CountDownLatch(1)
            val listener =
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) = finished.countDown()

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) = finished.countDown()
                }
            r.server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient { client ->
                val socket = client.newWebSocket(Request.Builder().url(r.server.url("/socket?token=abc123")).build(), listener)
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                socket.cancel()

                client.fetch(r.get("/users"))
            }

            assertEquals(r.server.url("/users").toString(), r.items().single()["name"])
            assertFalse("abc123" in r.recorded())
        }

    @Test
    fun `an upgrade header in any letter case is not recorded`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient { client ->
                client.fetch(Request.Builder().url(r.server.url("/upgrade")).header("Upgrade", "WebSocket").build())
                client.fetch(r.get("/users"))
            }

            assertEquals(r.server.url("/users").toString(), r.items().single()["name"])
        }

    @Test
    fun `the query string and fragment are kept in the recorded url`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val url = r.server.url("/items").newBuilder().addQueryParameter("page", "2").fragment("top").build()

            r.withClient { client -> client.fetch(Request.Builder().url(url).build()) }

            assertEquals(url.toString(), r.items().single()["name"])
            assertTrue(url.toString().endsWith("/items?page=2#top"))
        }

    @Test
    fun `credentials are removed from the recorded url`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            r.server.enqueue(MockResponse().setBody("ok"))
            val plain = r.server.url("/items")

            r.withClient { client ->
                client.fetch(Request.Builder().url(plain.newBuilder().username("user").password("secret").build()).build())
                client.fetch(Request.Builder().url(plain.newBuilder().username("TOKEN").build()).build())
            }

            assertEquals(listOf(plain.toString(), plain.toString()), r.items().map { it["name"] })
            assertFalse("secret" in r.recorded())
            assertFalse("TOKEN" in r.recorded())
        }

    @Test
    fun `a followed redirect is one item with the original url the final status and both hops in the duration`() =
        withRecording { r ->
            val target = r.server.url("/new")
            r.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.toString()))
            r.server.enqueue(MockResponse().setBody("ok"))
            var hops = 0
            val hopTimes = longArrayOf(50, 70)
            val perHop =
                Interceptor { chain ->
                    val response = chain.proceed(chain.request())
                    r.clock.millis += hopTimes[hops++]
                    response
                }
            val original = r.server.url("/old")
            val start = r.clock.millis

            r.withClient(network = perHop) { client -> client.fetch(Request.Builder().url(original).build()) }

            val item = r.items().single()
            assertEquals(original.toString(), item["name"])
            assertEquals(200, item["responseStatus"])
            assertEquals(start, item.long("timestamp"))
            assertEquals(120L, item.long("duration"))
        }

    @Test
    fun `a redirect adds neither the target url nor credentials to the recording`() =
        withRecording { r ->
            val target = r.server.url("/b?sig=abc123").newBuilder().host(OTHER_HOST).build()
            r.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.toString()))
            r.server.enqueue(MockResponse().setBody("ok"))
            val plain = r.server.url("/a")

            r.withClient { client ->
                client.fetch(Request.Builder().url(plain.newBuilder().username("user").password("secret").build()).build())
            }

            assertEquals(plain.toString(), r.items().single()["name"])
            assertFalse("secret" in r.recorded())
            assertFalse("abc123" in r.recorded())
        }

    @Test
    fun `own ingestion requests are not recorded and other requests are`() =
        withRecording(ownHost = { it.rootUrl() }) { r ->
            val notRecorded = listOf("/batch", "/e/", "/e", "/e/?compression=gzip", "/i/", "/i/v1/analytics/events", "/s/")
            val recorded = listOf("/batches", "/flags", "/array/x/config", "/api/surveys")

            r.withClient { client ->
                (notRecorded + recorded).forEach { path ->
                    r.replay.replayEvents.clear()

                    client.fetch(Request.Builder().url(r.server.url("/").resolve(path)!!).post("x".toRequestBody()).build())

                    assertEquals(path in recorded, r.items().isNotEmpty(), path)
                }
            }
        }

    @Test
    fun `a custom snapshot endpoint is not recorded`() =
        withRecording(ownHost = { it.rootUrl() }, configure = { snapshotEndpoint = "/custom-replay/" }) { r ->
            r.withClient { client ->
                client.fetch(Request.Builder().url(r.server.url("/custom-replay/")).post("x".toRequestBody()).build())
                assertTrue(r.items().isEmpty())

                client.fetch(Request.Builder().url(r.server.url("/s/")).post("x".toRequestBody()).build())
                assertEquals(1, r.items().size)
            }
        }

    @Test
    fun `the same path on another host or port is recorded`() =
        withRecording(ownHost = { it.rootUrl() }) { r ->
            val other = MockWebServer().apply { start() }
            try {
                other.dispatcher = okDispatcher()
                r.withClient { client ->
                    client.fetch(Request.Builder().url(r.server.url("/batch").newBuilder().host(OTHER_HOST).build()).build())
                    assertEquals(1, r.items().size)

                    r.replay.replayEvents.clear()
                    client.fetch(Request.Builder().url(other.url("/batch").newBuilder().host(r.server.hostName).build()).build())
                    assertEquals(1, r.items().size)
                }
            } finally {
                other.shutdown()
            }
        }

    @Test
    fun `a request on another scheme than the configured host is recorded`() =
        withRecording(ownHost = { it.rootUrl().replace("http://", "https://") }) { r ->
            r.withClient { client -> client.fetch(r.get("/batch")) }

            assertEquals(1, r.items().size)
        }

    @Test
    fun `own ingestion respects a path prefix on the host`() =
        withRecording(ownHost = { it.rootUrl() + "/ph" }) { r ->
            val notRecorded = listOf("/ph/batch", "/ph/i/")
            val recorded = listOf("/batch", "/phx/batch")

            r.withClient { client ->
                (notRecorded + recorded).forEach { path ->
                    r.replay.replayEvents.clear()

                    client.fetch(Request.Builder().url(r.server.url(path)).post("x".toRequestBody()).build())

                    assertEquals(path in recorded, r.items().isNotEmpty(), path)
                }
            }
        }

    @Test
    fun `the letter case of the host name makes no difference to own ingestion`() =
        withRecording(ownHost = { it.rootUrl().replace(it.hostName, it.hostName.uppercase()) }) { r ->
            r.withClient { client ->
                client.fetch(Request.Builder().url(r.server.url("/batch")).post("x".toRequestBody()).build())
            }

            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `a request that starts while opted out is not recorded when opt in happens during it`() =
        withRecording(configure = { cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>()) }) { r ->
            r.postHog.startSessionReplay()
            r.postHog.optOut()
            r.server.enqueue(MockResponse().setBody("ok"))
            r.server.enqueue(MockResponse().setBody("ok"))
            var optedIn = false
            val optInDuringRequest =
                Interceptor { chain ->
                    if (!optedIn) {
                        optedIn = true
                        r.postHog.optIn()
                    }
                    chain.proceed(chain.request())
                }

            r.withClient(inner = optInDuringRequest) { client ->
                client.fetch(r.get("/first"))
                assertTrue(r.items().isEmpty())
                client.fetch(r.get("/second"))
            }

            assertEquals(r.server.url("/second").toString(), r.items().single()["name"])
        }

    @Test
    fun `a request that starts opted in and then opts out is not recorded`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient(inner = Interceptor { chain -> r.postHog.optOut().let { chain.proceed(chain.request()) } }) { client ->
                client.fetch(r.get("/first"))
            }

            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `a local option that is off records nothing`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient(captureNetworkTelemetry = false) { client -> client.fetch(r.get("/off")) }

            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `a request is not recorded when replay is not active at completion`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient(inner = Interceptor { chain -> r.postHog.endSession().let { chain.proceed(chain.request()) } }) { client ->
                client.fetch(r.get("/ended"))
            }

            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `a failing clock does not change the response`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            r.clock.failingThread = Thread.currentThread()

            try {
                r.withClient { client ->
                    client.newCall(r.get("/clock")).execute().use { response ->
                        assertEquals(200, response.code)
                        assertEquals("ok", response.body?.string())
                    }
                }
            } finally {
                r.clock.failingThread = null
            }

            val item = r.items().single()
            assertEquals(r.server.url("/clock").toString(), item["name"])
            assertTrue(item.long("duration") >= 0L)
        }

    @Test
    fun `a backward clock jump clamps duration to zero and keeps replay timestamp at least start`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val start = r.clock.millis

            r.withClient(
                inner =
                    Interceptor { chain ->
                        r.clock.millis -= 500
                        chain.proceed(chain.request())
                    },
            ) { client ->
                client.fetch(r.get("/backward-clock"))
            }

            val replayEvent = r.replay.replayEvents.single()
            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(0L, item.long("duration"))
            assertEquals(start, replayEvent.timestamp)
        }

    @Test
    fun `a mixed clock fallback where start throws and end is earlier clamps duration to zero`() {
        val calls = AtomicInteger(0)
        var beforeStart = 0L
        var afterStart = 0L
        val mixedClock =
            object : PostHogDateProvider {
                override fun currentDate(): Date = Date(System.currentTimeMillis())

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(System.currentTimeMillis() + seconds * 1000L)

                override fun currentTimeMillis(): Long {
                    return if (calls.getAndIncrement() == 0) {
                        throw IllegalStateException("start clock failed")
                    } else {
                        beforeStart - 5_000L
                    }
                }

                override fun nanoTime(): Long = System.nanoTime()
            }

        withRecording(configure = { dateProvider = mixedClock }) { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            beforeStart = System.currentTimeMillis()

            r.withClient(
                inner =
                    Interceptor { chain ->
                        afterStart = System.currentTimeMillis()
                        chain.proceed(chain.request())
                    },
            ) { client ->
                client.fetch(r.get("/mixed-clock"))
            }

            val replayEvent = r.replay.replayEvents.single()
            val item = r.items().single()
            val start = item.long("timestamp")
            assertEquals(r.server.url("/mixed-clock").toString(), item["name"])
            assertTrue(start in beforeStart..afterStart)
            assertEquals(0L, item.long("duration"))
            assertTrue(replayEvent.timestamp >= start)
        }
    }

    @Test
    fun `a mixed clock fallback where end throws and falls back earlier clamps duration to zero`() {
        val calls = AtomicInteger(0)
        var start = 0L
        val mixedClock =
            object : PostHogDateProvider {
                override fun currentDate(): Date = Date(System.currentTimeMillis())

                override fun addSecondsToCurrentDate(seconds: Int): Date = Date(System.currentTimeMillis() + seconds * 1000L)

                override fun currentTimeMillis(): Long {
                    return if (calls.getAndIncrement() == 0) {
                        start = System.currentTimeMillis() + 5_000L
                        start
                    } else {
                        throw IllegalStateException("end clock failed")
                    }
                }

                override fun nanoTime(): Long = System.nanoTime()
            }

        withRecording(configure = { dateProvider = mixedClock }) { r ->
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient { client ->
                client.fetch(r.get("/mixed-clock-end-throws"))
            }

            val replayEvent = r.replay.replayEvents.single()
            val item = r.items().single()
            assertEquals(r.server.url("/mixed-clock-end-throws").toString(), item["name"])
            assertEquals(start, item.long("timestamp"))
            assertEquals(0L, item.long("duration"))
            assertTrue(replayEvent.timestamp >= start)
        }
    }

    @Test
    fun `a failing record path does not change the response or the exception`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val failure = IOException("network down")
            var failing = false
            val caller = Thread.currentThread()
            var handlerFailures = 0
            r.replay.onIsActive = {
                if (failing && Thread.currentThread() === caller) {
                    handlerFailures++
                    throw IllegalStateException("handler failed")
                }
            }
            val throwOnSecond =
                Interceptor {
                        chain ->
                    if (failing && chain.request().url.encodedPath == "/fail") throw failure else chain.proceed(chain.request())
                }

            r.withClient(inner = throwOnSecond) { client ->
                failing = true
                client.newCall(r.get("/ok")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("ok", response.body?.string())
                }

                val thrown = assertFailsWith<IOException> { client.fetch(r.get("/fail")) }
                assertSame(failure, thrown)
                failing = false
            }

            assertEquals(2, handlerFailures)
            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `a request body of unknown length has no transfer size`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("x".repeat(2048)))
            val streamed =
                object : RequestBody() {
                    override fun contentType(): MediaType? = null

                    override fun contentLength(): Long = -1L

                    override fun writeTo(sink: BufferedSink) {
                        sink.writeUtf8("hello")
                    }
                }

            r.withClient { client -> client.fetch(post(r.server.url("/streamed"), streamed)) }

            assertFalse(r.items().single().containsKey("transferSize"))
        }

    @Test
    fun `an upload the SDK sends through its own client is not recorded`() {
        val postHog = AtomicReference<PostHogInterface>()
        val uploaded = CountDownLatch(1)
        val sdkClient =
            OkHttpClient.Builder()
                .addInterceptor(
                    Interceptor { chain ->
                        try {
                            PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = postHog.get()).intercept(chain)
                        } finally {
                            if (chain.request().url.encodedPath != "/app") {
                                uploaded.countDown()
                            }
                        }
                    },
                )
                .build()
        try {
            withRecording(ownHost = { it.rootUrl() }, configure = {
                httpClient = sdkClient
                flushAt = 1
            }) { r ->
                postHog.set(r.postHog)

                r.postHog.capture("event")
                r.postHog.flush()

                assertTrue(uploaded.await(5, TimeUnit.SECONDS))
                assertTrue(r.items().isEmpty(), r.recorded())

                sdkClient.fetch(r.get("/app"))
                assertEquals(r.server.url("/app").toString(), r.items().single()["name"])
            }
        } finally {
            sdkClient.shutdown()
        }
    }

    @Test
    fun `duration ends when the response body is fully read`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("hello body"))
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 100)) { client ->
                client.newCall(r.get("/body-end")).execute().use { response ->
                    assertTrue(r.items().isEmpty())
                    r.clock.millis += 300
                    assertEquals("hello body", response.body?.string())
                }
            }

            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(400L, item.long("duration"))
            assertEquals(start + 400L, r.replay.replayEvents.single().timestamp)
        }

    @Test
    fun `duration covers a throttled slow response body`() =
        withRecording(configure = { dateProvider = PostHogDeviceDateProvider() }) { r ->
            val payload = "a".repeat(2048)
            r.server.enqueue(
                MockResponse()
                    .setBody(payload)
                    .throttleBody(1024L, 50L, TimeUnit.MILLISECONDS),
            )

            r.withClient { client ->
                client.newCall(r.get("/throttled")).execute().use { response ->
                    assertEquals(payload, response.body?.string())
                }
            }

            val item = r.items().single()
            assertTrue(item.long("duration") >= 50L, "Expected duration >= 50ms, was ${item.long("duration")}")
            assertEquals(2048L, item.long("transferSize"))
        }

    @Test
    fun `a streaming chunked body records at close when closed early`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setChunkedBody("chunk1-chunk2-chunk3", 7))
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 40)) { client ->
                val response = client.newCall(r.get("/stream")).execute()
                val partial = Buffer()
                response.body!!.source().read(partial, 6L)
                assertEquals("chunk1", partial.readUtf8())
                assertTrue(r.items().isEmpty())

                r.clock.millis += 110
                response.close()
                response.close()
            }

            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(150L, item.long("duration"))
            assertEquals(200, item["responseStatus"])
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `a response body never read or closed is not recorded`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("unread body"))

            r.withClient { client ->
                val response = client.newCall(r.get("/unread")).execute()
                assertTrue(r.items().isEmpty())
                // Close only after asserting so MockWebServer/OkHttp resources are released cleanly.
                response.close()
            }
        }

    @Test
    fun `responses without a body to read record immediately at the headers`() =
        withRecording { r ->
            val cases =
                listOf(
                    "HEAD" to
                        Pair(
                            MockResponse().setHeader("Content-Length", "2048"),
                            Request.Builder().url(r.server.url("/head")).head().build(),
                        ),
                    "101" to Pair(MockResponse().setResponseCode(101), r.get("/switching")),
                    "204" to Pair(MockResponse().setResponseCode(204), r.get("/no-content")),
                    "304" to Pair(MockResponse().setResponseCode(304), r.get("/not-modified")),
                    "empty" to Pair(MockResponse().setBody(""), r.get("/empty")),
                )

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 50)) { client ->
                cases.forEach { (name, pair) ->
                    val (mockResponse, request) = pair
                    r.replay.replayEvents.clear()
                    r.server.enqueue(mockResponse)

                    client.newCall(request).execute().use { response ->
                        val item = r.items().single()
                        assertEquals(50L, item.long("duration"), name)
                        r.clock.millis += 250
                        response.body?.string()
                    }

                    assertEquals(1, r.items().size, name)
                    assertEquals(50L, r.items().single().long("duration"), name)
                }
            }
        }

    @Test
    fun `a connection drop during the response body keeps status omits transfer size and uses failure time`() =
        withRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", "1000000")
                    .setBody("a".repeat(10_000))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 100)) { client ->
                client.newCall(post(r.server.url("/drop"), "b".repeat(500).toRequestBody())).execute().use { response ->
                    assertTrue(r.items().isEmpty())
                    r.clock.millis += 200
                    assertFailsWith<IOException> { response.body?.string() }
                }
            }

            val item = r.items().single()
            assertEquals(200, item["responseStatus"])
            assertEquals(start, item.long("timestamp"))
            assertEquals(300L, item.long("duration"))
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `an exception thrown while reading the body keeps status omits transfer size and rethrows the same object`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ignored"))
            val failure = IOException("mid-body read failure")
            val failingBodyInterceptor =
                Interceptor { chain ->
                    val original = chain.proceed(chain.request())
                    original.close()
                    val failingSource =
                        object : Source {
                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                r.clock.millis += 250
                                throw failure
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() = Unit
                        }.buffer()
                    val failingBody =
                        object : ResponseBody() {
                            override fun contentType(): MediaType? = null

                            override fun contentLength(): Long = 1000L

                            override fun source(): BufferedSource = failingSource
                        }
                    original.newBuilder().body(failingBody).build()
                }

            r.withClient(inner = failingBodyInterceptor) { client ->
                client.newCall(post(r.server.url("/read-throw"), "abc".toRequestBody())).execute().use { response ->
                    val thrown = assertFailsWith<IOException> { response.body?.string() }
                    assertSame(failure, thrown)
                }
            }

            val item = r.items().single()
            assertEquals(200, item["responseStatus"])
            assertEquals(250L, item.long("duration"))
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `stopping session replay before the body finishes prevents recording`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("late body"))

            r.withClient { client ->
                client.newCall(r.get("/stop-replay")).execute().use { response ->
                    r.postHog.endSession()
                    assertEquals("late body", response.body?.string())
                }
            }

            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `disabling remote network timing before the body finishes prevents recording`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody("""{"capturePerformance":{"network_timing":false}}"""),
            )
            withRecording(ownHost = { configServer.rootUrl() }) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!

                r.withClient { client ->
                    client.newCall(r.get("/remote-off")).execute().use { response ->
                        val loaded = CountDownLatch(1)
                        config.remoteConfigHolder!!.loadRemoteConfig(
                            distinctId = r.postHog.distinctId(),
                            anonymousId = null,
                            groups = null,
                            internalOnFeatureFlags = { loaded.countDown() },
                        )
                        assertTrue(loaded.await(5, TimeUnit.SECONDS))
                        assertFalse(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                        assertTrue(r.postHog.isSessionReplayActive())

                        assertEquals("ok", response.body?.string())
                    }
                }

                assertTrue(r.items().isEmpty())
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `response body is not wrapped when captureNetworkTelemetry is false`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("plain"))
            r.server.enqueue(MockResponse().setBody("wrapped"))

            r.withClient(captureNetworkTelemetry = false) { client ->
                client.newCall(r.get("/unwrapped")).execute().use { response ->
                    assertFalse(response.body is PostHogNetworkTimingResponseBody)
                    assertEquals("plain", response.body?.string())
                }
            }

            r.withClient(captureNetworkTelemetry = true) { client ->
                client.newCall(r.get("/wrapped")).execute().use { response ->
                    assertTrue(response.body is PostHogNetworkTimingResponseBody)
                    assertEquals("wrapped", response.body?.string())
                }
            }
        }

    @Test
    fun `a failed request spanning reset is not recorded under the new user`() {
        val configServer =
            MockWebServer().apply {
                dispatcher = configDispatcher()
                start()
            }
        try {
            withRecording(ownHost = { configServer.rootUrl() }) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                val failure = IOException("network down")
                val resetAndFail =
                    Interceptor { chain ->
                        if (chain.request().url.encodedPath == "/user-a-fail") {
                            r.postHog.reset()
                            r.postHog.identify("user-b")
                            val loaded = CountDownLatch(1)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = { loaded.countDown() },
                            )
                            assertTrue(loaded.await(5, TimeUnit.SECONDS))
                            assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                            assertTrue(r.postHog.isSessionReplayActive())
                            throw failure
                        }
                        chain.proceed(chain.request())
                    }

                r.withClient(inner = resetAndFail) { client ->
                    val thrown = assertFailsWith<IOException> { client.fetch(r.get("/user-a-fail")) }
                    assertSame(failure, thrown)
                    assertTrue(r.items().isEmpty())

                    client.fetch(r.get("/user-b"))
                }

                assertEquals(r.server.url("/user-b").toString(), r.items().single()["name"])
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `a failed request spanning optOut and optIn is not recorded`() =
        withRecording(configure = { cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>()) }) { r ->
            r.postHog.startSessionReplay()
            r.server.enqueue(MockResponse().setBody("after"))
            val failure = IOException("network down")
            val optOutOptInAndFail =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/before-opt-out-fail") {
                        r.postHog.optOut()
                        r.postHog.optIn()
                        assertFalse(r.postHog.isOptOut())
                        assertTrue(r.postHog.isSessionReplayActive())
                        throw failure
                    }
                    chain.proceed(chain.request())
                }

            r.withClient(inner = optOutOptInAndFail) { client ->
                val thrown = assertFailsWith<IOException> { client.fetch(r.get("/before-opt-out-fail")) }
                assertSame(failure, thrown)
                assertTrue(r.items().isEmpty())

                client.fetch(r.get("/after-opt-in"))
            }

            assertEquals(r.server.url("/after-opt-in").toString(), r.items().single()["name"])
        }

    @Test
    fun `a failed request spanning close and setup on default singleton does not leak or reread old clock`() {
        withServer { server ->
            server.dispatcher = okDispatcher()

            val clockACalls = AtomicInteger(0)
            val clockA = countingDateProvider(clockACalls)
            val replayA = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val replayB = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val prefsA = PostHogMemoryPreferences().apply { setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true)) }
            val prefsB = PostHogMemoryPreferences().apply { setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true)) }
            val configA =
                PostHogConfig("phc_project_a", server.rootUrl()).apply {
                    storagePrefix = tmpDir.newFolder().absolutePath
                    replayStoragePrefix = tmpDir.newFolder().absolutePath
                    cachePreferences = prefsA
                    preloadFeatureFlags = false
                    dateProvider = clockA
                    addIntegration(replayA)
                }
            val configB =
                PostHogConfig("phc_project_b", server.rootUrl()).apply {
                    storagePrefix = tmpDir.newFolder().absolutePath
                    replayStoragePrefix = tmpDir.newFolder().absolutePath
                    cachePreferences = prefsB
                    preloadFeatureFlags = false
                    addIntegration(replayB)
                }

            val failure = IOException("network down")
            val reinitAndFail =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/project-a-fail") {
                        PostHog.close()
                        PostHog.setup(configB)
                        PostHog.startSession()
                        assertTrue(PostHog.isSessionReplayActive())
                        throw failure
                    }
                    chain.proceed(chain.request())
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true))
                    .addInterceptor(reinitAndFail)
                    .build()
            try {
                PostHog.setup(configA)
                PostHog.startSession()
                assertTrue(PostHog.isSessionReplayActive())
                clockACalls.set(0)

                val thrown = assertFailsWith<IOException> { client.fetch(Request.Builder().url(server.url("/project-a-fail")).build()) }
                assertSame(failure, thrown)

                assertEquals(1, clockACalls.get())
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())

                client.fetch(Request.Builder().url(server.url("/project-b")).build())
                assertEquals(1, replayB.replayEvents.size)
            } finally {
                client.shutdown()
                PostHog.close()
            }
        }
    }

    @Test
    fun `a succeeding request spanning reset is not recorded under the new user`() {
        val configServer =
            MockWebServer().apply {
                dispatcher = configDispatcher()
                start()
            }
        try {
            withRecording(ownHost = { configServer.rootUrl() }) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                val resetDuringRequest =
                    Interceptor { chain ->
                        if (chain.request().url.encodedPath == "/user-a") {
                            r.postHog.reset()
                            r.postHog.identify("user-b")
                            val loaded = CountDownLatch(1)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = { loaded.countDown() },
                            )
                            assertTrue(loaded.await(5, TimeUnit.SECONDS))
                            assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                            assertTrue(r.postHog.isSessionReplayActive())
                        }
                        chain.proceed(chain.request())
                    }

                r.withClient(inner = resetDuringRequest) { client ->
                    client.fetch(r.get("/user-a"))
                    assertTrue(r.items().isEmpty())

                    client.fetch(r.get("/user-b"))
                }

                assertEquals(r.server.url("/user-b").toString(), r.items().single()["name"])
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `calling optIn while already opted in preserves an in-flight request record`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("kept"))

            r.withClient(
                inner =
                    Interceptor { chain ->
                        r.postHog.optIn()
                        chain.proceed(chain.request())
                    },
            ) { client ->
                client.fetch(r.get("/redundant-opt-in"))
            }

            assertEquals(r.server.url("/redundant-opt-in").toString(), r.items().single()["name"])
        }

    @Test
    fun `a runtime exception spanning optOut and optIn is not recorded`() =
        withRecording(configure = { cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>()) }) { r ->
            r.postHog.startSessionReplay()
            r.server.enqueue(MockResponse().setBody("after"))
            val failure = IllegalStateException("boom")
            val optOutOptInAndThrow =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/before-opt-out-throw") {
                        r.postHog.optOut()
                        r.postHog.optIn()
                        assertFalse(r.postHog.isOptOut())
                        assertTrue(r.postHog.isSessionReplayActive())
                        throw failure
                    }
                    chain.proceed(chain.request())
                }

            r.withClient(inner = optOutOptInAndThrow) { client ->
                val thrown = assertFailsWith<IllegalStateException> { client.fetch(r.get("/before-opt-out-throw")) }
                assertSame(failure, thrown)
                assertTrue(r.items().isEmpty())

                client.fetch(r.get("/after-opt-in"))
            }

            assertEquals(r.server.url("/after-opt-in").toString(), r.items().single()["name"])
        }

    @Test
    fun `a succeeding request spanning optOut and optIn is not recorded`() =
        withRecording(configure = { cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>()) }) { r ->
            r.postHog.startSessionReplay()
            r.server.enqueue(MockResponse().setBody("before"))
            r.server.enqueue(MockResponse().setBody("after"))
            val optOutOptIn =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/before-opt-out") {
                        r.postHog.optOut()
                        r.postHog.optIn()
                        assertFalse(r.postHog.isOptOut())
                        assertTrue(r.postHog.isSessionReplayActive())
                    }
                    chain.proceed(chain.request())
                }

            r.withClient(inner = optOutOptIn) { client ->
                assertEquals(200, client.fetch(r.get("/before-opt-out")))
                assertTrue(r.items().isEmpty())

                assertEquals(200, client.fetch(r.get("/after-opt-in")))
            }

            assertEquals(r.server.url("/after-opt-in").toString(), r.items().single()["name"])
        }

    @Test
    fun `a succeeding request spanning close and setup on default singleton does not leak or reread old clock`() {
        withServer { server ->
            server.dispatcher = okDispatcher()

            val clockACalls = AtomicInteger(0)
            val clockA = countingDateProvider(clockACalls)
            val replayA = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val replayB = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val configA = singletonConfig(server.rootUrl(), "phc_project_a", replayA, dateProvider = clockA)
            val configB = singletonConfig(server.rootUrl(), "phc_project_b", replayB)

            val reinit =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/project-a") {
                        PostHog.close()
                        PostHog.setup(configB)
                        PostHog.startSession()
                        assertTrue(PostHog.isSessionReplayActive())
                    }
                    chain.proceed(chain.request())
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true))
                    .addInterceptor(reinit)
                    .build()
            try {
                PostHog.setup(configA)
                PostHog.startSession()
                assertTrue(PostHog.isSessionReplayActive())
                clockACalls.set(0)

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/project-a")).build()))

                assertEquals(1, clockACalls.get())
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/project-b")).build()))
                assertEquals(1, replayB.replayEvents.size)
            } finally {
                client.shutdown()
                PostHog.close()
            }
        }
    }

    @Test
    fun `overriding or resetting the shared instance mid-flight discards the request and keeps later records`() {
        withServer { server ->
            server.dispatcher = okDispatcher()
            val replayDefault = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val configDefault = singletonConfig(server.rootUrl(), "phc_default", replayDefault)
            val executorsA = TestExecutors()
            val executorsB = TestExecutors()
            val replayA = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val replayB = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val instanceA = newIsolatedPostHog(server.rootUrl(), "phc_a", replayA, executorsA)
            val instanceB = newIsolatedPostHog(server.rootUrl(), "phc_b", replayB, executorsB)

            val switchInstance =
                Interceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/from-a" -> PostHog.overrideSharedInstance(instanceB)
                        "/from-b-before-reset" -> PostHog.resetSharedInstance()
                    }
                    chain.proceed(chain.request())
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true))
                    .addInterceptor(switchInstance)
                    .build()
            try {
                PostHog.setup(configDefault)
                PostHog.startSession()
                instanceA.startSession()
                instanceB.startSession()
                PostHog.overrideSharedInstance(instanceA)

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-a")).build()))
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())
                assertTrue(replayDefault.replayEvents.isEmpty())

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-b")).build()))
                assertEquals(1, replayB.replayEvents.size)

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-b-before-reset")).build()))
                assertEquals(1, replayB.replayEvents.size)
                assertTrue(replayDefault.replayEvents.isEmpty())

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-default")).build()))
                assertEquals(1, replayDefault.replayEvents.size)
            } finally {
                PostHog.resetSharedInstance()
                client.shutdown()
                PostHog.close()
                instanceA.close()
                instanceB.close()
                executorsA.shutdown()
                executorsB.shutdown()
            }
        }
    }

    @Test
    fun `a request that enters during reset before teardown finishes is not recorded under the new user`() {
        val triggerResetRace = AtomicBoolean(false)
        val requestEntered = CountDownLatch(1)
        val allowRequestToFinish = CountDownLatch(1)
        val seenDistinctId = AtomicReference<String?>()
        val seenSessionId = AtomicReference<String?>()
        val inFlight = AtomicReference<Future<Int>>()
        val worker = Executors.newSingleThreadExecutor()
        val clientRef = AtomicReference<OkHttpClient>()
        val requestUrlRef = AtomicReference<HttpUrl>()
        val backingPrefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
            }
        val racingPrefs =
            object : PostHogPreferences by backingPrefs {
                override fun clear(except: List<String>) {
                    if (triggerResetRace.compareAndSet(true, false)) {
                        inFlight.set(
                            worker.submit<Int> {
                                clientRef.get().fetch(Request.Builder().url(requestUrlRef.get()).build())
                            },
                        )
                        assertTrue(requestEntered.await(5, TimeUnit.SECONDS))
                    }
                    backingPrefs.clear(except)
                }
            }
        val configServer =
            MockWebServer().apply {
                dispatcher = configDispatcher()
                start()
            }
        try {
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = { cachePreferences = racingPrefs },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                config.tracingHeaders = listOf(r.server.hostName)
                r.postHog.identify("user-a")
                val userADistinctId = r.postHog.distinctId()
                val userASessionId = r.postHog.getSessionId()?.toString()
                requestUrlRef.set(r.server.url("/mid-reset"))

                val pauseMidReset =
                    Interceptor { chain ->
                        if (chain.request().url.encodedPath == "/mid-reset") {
                            seenDistinctId.set(chain.request().header(DISTINCT_ID_HEADER))
                            seenSessionId.set(chain.request().header(SESSION_ID_HEADER))
                            requestEntered.countDown()
                            assertTrue(allowRequestToFinish.await(5, TimeUnit.SECONDS))
                        }
                        chain.proceed(chain.request())
                    }

                r.withClient(inner = pauseMidReset) { client ->
                    clientRef.set(client)
                    triggerResetRace.set(true)
                    r.postHog.reset()
                    r.postHog.identify("user-b")
                    val loaded = CountDownLatch(1)
                    config.remoteConfigHolder!!.loadRemoteConfig(
                        distinctId = r.postHog.distinctId(),
                        anonymousId = null,
                        groups = null,
                        internalOnFeatureFlags = { loaded.countDown() },
                    )
                    assertTrue(loaded.await(5, TimeUnit.SECONDS))
                    assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                    assertTrue(r.postHog.isSessionReplayActive())
                    allowRequestToFinish.countDown()
                    assertEquals(200, inFlight.get().get(5, TimeUnit.SECONDS))

                    assertEquals(userADistinctId, seenDistinctId.get())
                    assertEquals(userASessionId, seenSessionId.get())
                    assertTrue(r.items().isEmpty())

                    assertEquals(200, client.fetch(r.get("/user-b")))
                }

                assertEquals(r.server.url("/user-b").toString(), r.items().single()["name"])
            }
        } finally {
            allowRequestToFinish.countDown()
            worker.shutdownNow()
            configServer.shutdown()
        }
    }

    @Test
    fun `a custom PostHogInterface wrapper discards failing and succeeding requests crossing reset`() {
        val configServer =
            MockWebServer().apply {
                dispatcher = configDispatcher()
                start()
            }
        try {
            listOf(null, IOException("network down")).forEach { failure ->
                val captured = java.util.Collections.synchronizedList(mutableListOf<PostHogEvent>())
                withRecording(
                    ownHost = { configServer.rootUrl() },
                    configure = {
                        addBeforeSend {
                            captured.add(it)
                            it
                        }
                    },
                ) { r ->
                    val wrapper = DelegatingPostHog(r.postHog)
                    val config = wrapper.getConfig<PostHogConfig>()!!
                    val client =
                        OkHttpClient.Builder()
                            .dns(LOOPBACK_DNS)
                            .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = wrapper))
                            .addInterceptor(
                                Interceptor { chain ->
                                    if (chain.request().url.encodedPath == "/user-a") {
                                        wrapper.reset()
                                        wrapper.identify("user-b")
                                        val loaded = CountDownLatch(1)
                                        config.remoteConfigHolder!!.loadRemoteConfig(
                                            distinctId = wrapper.distinctId(),
                                            anonymousId = null,
                                            groups = null,
                                            internalOnFeatureFlags = { loaded.countDown() },
                                        )
                                        assertTrue(loaded.await(5, TimeUnit.SECONDS))
                                        assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                                        assertTrue(wrapper.isSessionReplayActive())
                                        if (failure != null) throw failure
                                    }
                                    chain.proceed(chain.request())
                                },
                            )
                            .build()
                    try {
                        if (failure != null) {
                            val thrown = assertFailsWith<IOException> { client.fetch(r.get("/user-a")) }
                            assertSame(failure, thrown)
                        } else {
                            assertEquals(200, client.fetch(r.get("/user-a")))
                        }
                        assertTrue(r.items().isEmpty())
                        assertTrue(captured.none { it.event == PostHogEventName.SNAPSHOT.event })

                        assertEquals(200, client.fetch(r.get("/user-b")))
                        val snapshot = captured.single { it.event == PostHogEventName.SNAPSHOT.event }
                        assertEquals(r.server.url("/user-b").toString(), snapshot.snapshotItems().single()["name"])
                    } finally {
                        client.shutdown()
                    }
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `a custom PostHogInterface wrapper discards failing and succeeding requests crossing optOut and optIn`() {
        listOf(null, IOException("network down")).forEach { failure ->
            val captured = java.util.Collections.synchronizedList(mutableListOf<PostHogEvent>())
            withRecording(
                configure = {
                    cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>())
                    addBeforeSend {
                        captured.add(it)
                        it
                    }
                },
            ) { r ->
                r.postHog.startSessionReplay()
                r.server.enqueue(MockResponse().setBody("before"))
                r.server.enqueue(MockResponse().setBody("after"))
                val wrapper = DelegatingPostHog(r.postHog)
                val client =
                    OkHttpClient.Builder()
                        .dns(LOOPBACK_DNS)
                        .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = wrapper))
                        .addInterceptor(
                            Interceptor { chain ->
                                if (chain.request().url.encodedPath == "/before-opt-out") {
                                    wrapper.optOut()
                                    wrapper.optIn()
                                    assertFalse(wrapper.isOptOut())
                                    assertTrue(wrapper.isSessionReplayActive())
                                    if (failure != null) throw failure
                                }
                                chain.proceed(chain.request())
                            },
                        )
                        .build()
                try {
                    if (failure != null) {
                        val thrown = assertFailsWith<IOException> { client.fetch(r.get("/before-opt-out")) }
                        assertSame(failure, thrown)
                    } else {
                        assertEquals(200, client.fetch(r.get("/before-opt-out")))
                    }
                    assertTrue(r.items().isEmpty())
                    assertTrue(captured.none { it.event == PostHogEventName.SNAPSHOT.event })

                    assertEquals(200, client.fetch(r.get("/after-opt-in")))
                    val snapshot = captured.single { it.event == PostHogEventName.SNAPSHOT.event }
                    assertEquals(r.server.url("/after-opt-in").toString(), snapshot.snapshotItems().single()["name"])
                } finally {
                    client.shutdown()
                }
            }
        }
    }

    @Test
    fun `a custom PostHogInterface wrapper discards failing and succeeding requests crossing close and setup with the same config`() {
        listOf(null, IOException("network down")).forEach { failure ->
            withServer { server ->
                server.dispatcher = okDispatcher()
                val clockCalls = AtomicInteger(0)
                val clock = countingDateProvider(clockCalls)
                val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
                val captured = java.util.Collections.synchronizedList(mutableListOf<PostHogEvent>())
                val sameConfig =
                    singletonConfig(server.rootUrl(), "phc_same_config", replay, dateProvider = clock).apply {
                        addBeforeSend {
                            captured.add(it)
                            it
                        }
                    }
                val wrapper = DelegatingPostHog(PostHog)
                val client =
                    OkHttpClient.Builder()
                        .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = wrapper))
                        .addInterceptor(
                            Interceptor { chain ->
                                if (chain.request().url.encodedPath == "/wrapper-before-reinit") {
                                    wrapper.close()
                                    wrapper.setup(sameConfig)
                                    wrapper.startSession()
                                    assertTrue(wrapper.isSessionReplayActive())
                                    if (failure != null) throw failure
                                }
                                chain.proceed(chain.request())
                            },
                        )
                        .build()
                try {
                    wrapper.setup(sameConfig)
                    wrapper.startSession()
                    assertTrue(wrapper.isSessionReplayActive())
                    clockCalls.set(0)

                    val request = Request.Builder().url(server.url("/wrapper-before-reinit")).build()
                    if (failure != null) {
                        val thrown = assertFailsWith<IOException> { client.fetch(request) }
                        assertSame(failure, thrown)
                    } else {
                        assertEquals(200, client.fetch(request))
                    }
                    assertEquals(1, clockCalls.get())
                    assertTrue(replay.replayEvents.isEmpty())
                    assertTrue(captured.none { it.event == PostHogEventName.SNAPSHOT.event })

                    assertEquals(200, client.fetch(Request.Builder().url(server.url("/wrapper-after-reinit")).build()))
                    val snapshot = captured.single { it.event == PostHogEventName.SNAPSHOT.event }
                    assertEquals(server.url("/wrapper-after-reinit").toString(), snapshot.snapshotItems().single()["name"])
                } finally {
                    client.shutdown()
                    PostHog.close()
                }
            }
        }
    }

    @Test
    fun `a throwing getConfig during recordNetworkEvent on a failing request preserves the original exception`() =
        withRecording { r ->
            val failGetConfig = AtomicBoolean(false)
            val getConfigFailures = AtomicInteger(0)
            val wrapper =
                object : PostHogInterface by r.postHog {
                    override fun <T : PostHogConfig> getConfig(): T? {
                        if (failGetConfig.get()) {
                            getConfigFailures.incrementAndGet()
                            throw IllegalStateException("getConfig failed")
                        }
                        return r.postHog.getConfig()
                    }
                }
            val failure = IOException("network down")
            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = wrapper))
                    .addInterceptor(
                        Interceptor {
                            failGetConfig.set(true)
                            throw failure
                        },
                    )
                    .build()
            try {
                val thrown = assertFailsWith<IOException> { client.fetch(r.get("/fail")) }
                assertSame(failure, thrown)
                assertTrue(getConfigFailures.get() >= 2)
                assertTrue(r.items().isEmpty())
            } finally {
                failGetConfig.set(false)
                client.shutdown()
            }
        }

    @Test
    fun `a throwing logger during recordNetworkEvent on a failing request preserves the original exception`() {
        val failLogger = AtomicBoolean(false)
        val logged = java.util.Collections.synchronizedList(mutableListOf<String>())
        val caller = Thread.currentThread()
        val handlerFailures = AtomicInteger(0)
        val throwingLogger =
            object : PostHogLogger {
                override fun log(message: String) {
                    if (failLogger.get() && Thread.currentThread() === caller) {
                        logged.add(message)
                        throw IllegalStateException("logger failed")
                    }
                }

                override fun isEnabled(): Boolean = true
            }
        withRecording(configure = { logger = throwingLogger }) { r ->
            r.replay.onIsActive = {
                if (failLogger.get() && Thread.currentThread() === caller) {
                    handlerFailures.incrementAndGet()
                    throw IllegalStateException("handler failed")
                }
            }
            val failure = IOException("network down")
            r.withClient(
                inner =
                    Interceptor {
                        failLogger.set(true)
                        throw failure
                    },
            ) { client ->
                try {
                    val thrown = assertFailsWith<IOException> { client.fetch(r.get("/fail")) }
                    assertSame(failure, thrown)
                } finally {
                    failLogger.set(false)
                }
            }
            assertEquals(1, handlerFailures.get())
            assertTrue(logged.single().contains("Failed to record a network request"))
            assertTrue(r.items().isEmpty())
        }
    }

    @Test
    fun `a throwing logger during shouldRecord does not abort the request`() {
        val failLogger = AtomicBoolean(false)
        val optOutCalls = AtomicInteger(0)
        val logged = java.util.Collections.synchronizedList(mutableListOf<String>())
        val caller = Thread.currentThread()
        val throwingLogger =
            object : PostHogLogger {
                override fun log(message: String) {
                    if (failLogger.get() && Thread.currentThread() === caller) {
                        logged.add(message)
                        throw IllegalStateException("logger failed")
                    }
                }

                override fun isEnabled(): Boolean = true
            }
        withRecording(configure = { logger = throwingLogger }) { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val wrapper =
                object : PostHogInterface by r.postHog {
                    override fun isOptOut(): Boolean {
                        if (failLogger.get() && Thread.currentThread() === caller) {
                            optOutCalls.incrementAndGet()
                            throw IllegalStateException("optOut failed")
                        }
                        return r.postHog.isOptOut()
                    }
                }
            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = wrapper))
                    .build()
            try {
                failLogger.set(true)
                client.newCall(r.get("/ok")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("ok", response.body?.string())
                }
            } finally {
                failLogger.set(false)
                client.shutdown()
            }
            assertEquals(1, optOutCalls.get())
            assertTrue(logged.single().contains("Failed to decide whether to record a network request"))
            assertTrue(r.items().isEmpty())
        }
    }

    private fun countingDateProvider(calls: AtomicInteger): PostHogDateProvider =
        object : PostHogDateProvider {
            override fun currentDate(): Date = Date(1_700_000_000_000L)

            override fun addSecondsToCurrentDate(seconds: Int): Date = Date(1_700_000_000_000L + seconds * 1000L)

            override fun currentTimeMillis(): Long {
                calls.incrementAndGet()
                return 1_700_000_000_000L
            }

            override fun nanoTime(): Long = 1_700_000_000_000L * 1_000_000L
        }

    private fun singletonConfig(
        host: String,
        token: String,
        replay: PostHogSessionReplayHandlerFake,
        dateProvider: PostHogDateProvider? = null,
    ): PostHogConfig {
        val prefs = PostHogMemoryPreferences().apply { setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true)) }
        return PostHogConfig(token, host).apply {
            storagePrefix = tmpDir.newFolder().absolutePath
            replayStoragePrefix = tmpDir.newFolder().absolutePath
            cachePreferences = prefs
            preloadFeatureFlags = false
            dateProvider?.let { this.dateProvider = it }
            addIntegration(replay)
        }
    }

    @Suppress("DEPRECATION")
    private fun newIsolatedPostHog(
        host: String,
        token: String,
        replay: PostHogSessionReplayHandlerFake,
        executors: TestExecutors,
    ): PostHogInterface =
        PostHog.withInternal(
            singletonConfig(host, token, replay),
            executors.queue,
            executors.replay,
            executors.featureFlags,
            executors.cachedEvents,
            reloadFeatureFlags = false,
        )

    @Test
    fun `consuming an old response body after reset does not record under the new user`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody("""{"capturePerformance":{"network_timing":true}}"""),
            )
            withRecording(ownHost = { configServer.rootUrl() }) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!

                r.withClient { client ->
                    client.newCall(r.get("/user-a")).execute().use { responseA ->
                        r.postHog.reset()
                        r.postHog.identify("user-b")

                        val loaded = CountDownLatch(1)
                        config.remoteConfigHolder!!.loadRemoteConfig(
                            distinctId = r.postHog.distinctId(),
                            anonymousId = null,
                            groups = null,
                            internalOnFeatureFlags = { loaded.countDown() },
                        )
                        assertTrue(loaded.await(5, TimeUnit.SECONDS))
                        assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                        assertTrue(r.postHog.isSessionReplayActive())

                        assertEquals("ok", responseA.body?.string())
                    }

                    assertTrue(r.items().isEmpty())

                    client.fetch(r.get("/user-b"))
                }

                assertEquals(r.server.url("/user-b").toString(), r.items().single()["name"])
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `consuming an old response body after optOut and optIn is discarded`() =
        withRecording(configure = { cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>()) }) { r ->
            r.postHog.startSessionReplay()
            r.server.enqueue(MockResponse().setBody("before"))
            r.server.enqueue(MockResponse().setBody("after"))

            r.withClient { client ->
                client.newCall(r.get("/before-opt-out")).execute().use { responseA ->
                    r.postHog.optOut()
                    r.postHog.optIn()
                    assertFalse(r.postHog.isOptOut())
                    assertTrue(r.postHog.isSessionReplayActive())

                    assertEquals("before", responseA.body?.string())
                }

                assertTrue(r.items().isEmpty())

                client.fetch(r.get("/after-opt-in"))
            }

            assertEquals(r.server.url("/after-opt-in").toString(), r.items().single()["name"])
        }

    @Test
    fun `calling optIn while already opted in preserves a pending response record`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("kept"))

            r.withClient { client ->
                client.newCall(r.get("/redundant-opt-in")).execute().use { response ->
                    r.postHog.optIn()
                    assertEquals("kept", response.body?.string())
                }
            }

            assertEquals(r.server.url("/redundant-opt-in").toString(), r.items().single()["name"])
        }

    @Test
    fun `consuming an old response body after close and setup on default singleton does not leak to new project`() {
        withServer { server ->
            server.enqueue(MockResponse().setBody("from-a"))
            server.enqueue(MockResponse().setBody("from-b"))

            val replayA = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val replayB = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val prefsA = PostHogMemoryPreferences().apply { setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true)) }
            val prefsB = PostHogMemoryPreferences().apply { setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true)) }
            val configA =
                PostHogConfig("phc_project_a", "http://localhost").apply {
                    storagePrefix = tmpDir.newFolder().absolutePath
                    replayStoragePrefix = tmpDir.newFolder().absolutePath
                    cachePreferences = prefsA
                    preloadFeatureFlags = false
                    addIntegration(replayA)
                }
            val configB =
                PostHogConfig("phc_project_b", "http://localhost").apply {
                    storagePrefix = tmpDir.newFolder().absolutePath
                    replayStoragePrefix = tmpDir.newFolder().absolutePath
                    cachePreferences = prefsB
                    preloadFeatureFlags = false
                    addIntegration(replayB)
                }

            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true))
                    .build()
            try {
                PostHog.setup(configA)
                PostHog.startSession()
                assertTrue(PostHog.isSessionReplayActive())

                client.newCall(Request.Builder().url(server.url("/project-a")).build()).execute().use { responseA ->
                    PostHog.close()
                    PostHog.setup(configB)
                    PostHog.startSession()
                    assertTrue(PostHog.isSessionReplayActive())

                    assertEquals("from-a", responseA.body?.string())
                }

                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())

                client.fetch(Request.Builder().url(server.url("/project-b")).build())
                assertEquals(1, replayB.replayEvents.size)
            } finally {
                client.shutdown()
                PostHog.close()
            }
        }
    }

    @Test
    fun `consuming an old response body after shared instance swap does not leak to the new instance`() {
        withRecording { rA ->
            withRecording { rB ->
                rA.server.enqueue(MockResponse().setBody("from-a"))
                rA.server.enqueue(MockResponse().setBody("from-b"))

                val client =
                    OkHttpClient.Builder()
                        .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true))
                        .build()
                try {
                    PostHog.overrideSharedInstance(rA.postHog)
                    client.newCall(rA.get("/inst-a")).execute().use { responseA ->
                        PostHog.overrideSharedInstance(rB.postHog)
                        assertEquals("from-a", responseA.body?.string())
                    }

                    assertTrue(rA.items().isEmpty())
                    assertTrue(rB.items().isEmpty())

                    client.fetch(rA.get("/inst-b"))
                    assertEquals(rA.server.url("/inst-b").toString(), rB.items().single()["name"])
                } finally {
                    client.shutdown()
                    PostHog.resetSharedInstance()
                }
            }
        }
    }

    @Test
    fun `a reset while waiting for response headers skips wrapping and discards the record`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody("""{"capturePerformance":{"network_timing":true}}"""),
            )
            withRecording(ownHost = { configServer.rootUrl() }) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                val resetDuringProceed =
                    Interceptor { chain ->
                        r.postHog.reset()
                        val loaded = CountDownLatch(1)
                        config.remoteConfigHolder!!.loadRemoteConfig(
                            distinctId = r.postHog.distinctId(),
                            anonymousId = null,
                            groups = null,
                            internalOnFeatureFlags = { loaded.countDown() },
                        )
                        assertTrue(loaded.await(5, TimeUnit.SECONDS))
                        chain.proceed(chain.request())
                    }

                r.withClient(inner = resetDuringProceed) { client ->
                    client.newCall(r.get("/in-flight-reset")).execute().use { response ->
                        assertFalse(response.body is PostHogNetworkTimingResponseBody)
                        assertEquals("ok", response.body?.string())
                    }
                }

                assertTrue(r.items().isEmpty())
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `a request whose headers arrive while replay is stopped is not wrapped or recorded after replay resumes`() =
        withRecording(configure = { cachePreferences?.setValue(SESSION_REPLAY, emptyMap<String, String>()) }) { r ->
            r.server.enqueue(MockResponse().setBody("resumed-true"))
            r.server.enqueue(MockResponse().setBody("resumed-false"))

            r.withClient { client ->
                listOf(true to "resumed-true", false to "resumed-false").forEach { (resumeCurrent, expectedBody) ->
                    r.postHog.stopSessionReplay()
                    assertFalse(r.postHog.isSessionReplayActive())

                    client.newCall(r.get("/stopped-$resumeCurrent")).execute().use { response ->
                        assertFalse(response.body is PostHogNetworkTimingResponseBody, "resumeCurrent=$resumeCurrent")
                        r.postHog.startSessionReplay(resumeCurrent = resumeCurrent)
                        assertTrue(r.postHog.isSessionReplayActive(), "resumeCurrent=$resumeCurrent")
                        assertEquals(expectedBody, response.body?.string())
                    }

                    assertTrue(r.items().isEmpty(), "resumeCurrent=$resumeCurrent")
                }
            }
        }

    @Test
    fun `a request whose headers arrive while remote network timing is false is not wrapped or recorded after it turns true`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody("""{"capturePerformance":{"network_timing":true}}"""),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to false))
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                assertFalse(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())

                r.withClient { client ->
                    client.newCall(r.get("/remote-starts-off")).execute().use { response ->
                        assertFalse(response.body is PostHogNetworkTimingResponseBody)

                        val loaded = CountDownLatch(1)
                        config.remoteConfigHolder!!.loadRemoteConfig(
                            distinctId = r.postHog.distinctId(),
                            anonymousId = null,
                            groups = null,
                            internalOnFeatureFlags = { loaded.countDown() },
                        )
                        assertTrue(loaded.await(5, TimeUnit.SECONDS))
                        assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                        assertTrue(r.postHog.isSessionReplayActive())

                        assertEquals("ok", response.body?.string())
                    }
                }

                assertTrue(r.items().isEmpty())
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `a fixed-length body records immediately when bytes read reach contentLength`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("hello"))
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 100)) { client ->
                client.newCall(r.get("/exact-length")).execute().use { response ->
                    assertTrue(r.items().isEmpty())
                    val length = response.body!!.contentLength()
                    assertEquals(5L, length)

                    assertEquals("hello", response.body!!.source().readUtf8(length))

                    val item = r.items().single()
                    assertEquals(start, item.long("timestamp"))
                    assertEquals(100L, item.long("duration"))
                    assertEquals(5L, item.long("transferSize"))

                    r.clock.millis += 5_000
                }
            }

            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(100L, item.long("duration"))
            assertEquals(5L, item.long("transferSize"))
        }

    @Test
    fun `a fixed-length body cancelled and closed after a partial read keeps status and omits transfer size`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("a".repeat(1_000_000)))
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 50)) { client ->
                val call = client.newCall(r.get("/large"))
                val response = call.execute()
                val partial = Buffer()
                assertEquals(10L, response.body!!.source().read(partial, 10L))
                assertEquals("a".repeat(10), partial.readUtf8())
                assertTrue(r.items().isEmpty())

                r.clock.millis += 200
                call.cancel()
                response.close()
            }

            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(250L, item.long("duration"))
            assertEquals(200, item["responseStatus"])
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `a fixed-length body closed early without reading keeps status and omits transfer size`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("unread fixed body"))
            val start = r.clock.millis

            r.withClient(inner = advancingClock(r.clock, before = 0, after = 40)) { client ->
                val response = client.newCall(r.get("/unread-close")).execute()
                assertTrue(r.items().isEmpty())

                r.clock.millis += 120
                response.close()
            }

            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(160L, item.long("duration"))
            assertEquals(200, item["responseStatus"])
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `a backward clock step during body read clamps duration to zero and replay timestamp to start`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val start = r.clock.millis

            r.withClient { client ->
                client.newCall(r.get("/backward-body-clock")).execute().use { response ->
                    r.clock.millis = start - 50L
                    assertEquals("ok", response.body?.string())
                }
            }

            val replayEvent = r.replay.replayEvents.single()
            val item = r.items().single()
            assertEquals(start, item.long("timestamp"))
            assertEquals(0L, item.long("duration"))
            assertEquals(start, replayEvent.timestamp)
        }

    @Test
    fun `opting out between request start and response headers skips wrapping and records nothing`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("secret"))
            val optedOut = AtomicBoolean(false)
            val wrapper =
                object : PostHogInterface by r.postHog {
                    override fun isOptOut(): Boolean = optedOut.get() || r.postHog.isOptOut()
                }
            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = wrapper))
                    .addInterceptor { chain ->
                        optedOut.set(true)
                        chain.proceed(chain.request())
                    }
                    .build()
            try {
                client.newCall(r.get("/opt-out-before-headers")).execute().use { response ->
                    assertFalse(response.body is PostHogNetworkTimingResponseBody)
                    assertEquals("secret", response.body?.string())
                }
            } finally {
                client.shutdown()
            }

            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `a truncated fixed-length body hitting EOF early keeps status and omits transfer size`() =
        withRecording { r ->
            val truncatedBody =
                object : ResponseBody() {
                    private val inner =
                        object : Source {
                            private var sent = false

                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                if (sent) {
                                    return -1L
                                }
                                sent = true
                                sink.write(ByteArray(500))
                                return 500L
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() = Unit
                        }.buffer()

                    override fun contentType(): MediaType? = null

                    override fun contentLength(): Long = 1_000L

                    override fun source(): BufferedSource = inner
                }
            val truncatedResponse =
                Interceptor { chain ->
                    val response = chain.proceed(chain.request())
                    response.newBuilder().body(truncatedBody).build()
                }
            r.server.enqueue(MockResponse().setResponseCode(200))

            r.withClient(inner = truncatedResponse) { client ->
                client.newCall(r.get("/truncated-fixed")).execute().use { response ->
                    assertFailsWith<IOException> {
                        response.body?.bytes()
                    }
                }
            }

            val item = r.items().single()
            assertEquals(200, item["responseStatus"])
            assertFalse(item.containsKey("transferSize"))
        }

    @Test
    fun `a transparently gzipped response reads completely with unknown length and omits transfer size`() =
        withRecording { r ->
            val payload = "hello gzip ".repeat(50)
            val gzipped =
                Buffer().also { buffer ->
                    GzipSink(buffer).buffer().use { sink ->
                        sink.writeUtf8(payload)
                    }
                }
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Encoding", "gzip")
                    .setBody(gzipped),
            )

            r.withClient { client ->
                client.newCall(r.get("/gzip")).execute().use { response ->
                    assertEquals(-1L, response.body?.contentLength())
                    assertEquals(payload, response.body?.string())
                }
            }

            val item = r.items().single()
            assertEquals(200, item["responseStatus"])
            assertFalse(item.containsKey("transferSize"))
        }

    private fun Recording.get(path: String): Request = Request.Builder().url(server.url(path)).build()

    private fun Recording.withClient(
        captureNetworkTelemetry: Boolean = true,
        httpCache: Cache? = null,
        inner: Interceptor? = null,
        network: Interceptor? = null,
        block: (OkHttpClient) -> Unit,
    ) {
        val client =
            OkHttpClient.Builder()
                .dns(LOOPBACK_DNS)
                .apply { httpCache?.let { cache(it) } }
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = captureNetworkTelemetry, postHog = postHog))
                .apply {
                    inner?.let { addInterceptor(it) }
                    network?.let { addNetworkInterceptor(it) }
                }
                .build()
        try {
            block(client)
        } finally {
            client.shutdown()
        }
    }

    private fun OkHttpClient.fetch(request: Request): Int {
        return newCall(request).execute().use { response ->
            response.body?.string()
            response.code
        }
    }

    private fun post(
        url: HttpUrl,
        body: RequestBody,
    ): Request = Request.Builder().url(url).post(body).build()

    private fun get(url: HttpUrl): Request = Request.Builder().url(url).build()

    private fun advancingClock(
        clock: SettableDateProvider,
        before: Long,
        after: Long,
    ) = Interceptor { chain ->
        clock.millis += before
        val response = chain.proceed(chain.request())
        clock.millis += after
        response
    }

    private fun withCache(block: (Cache) -> Unit) {
        val cache = Cache(tmpDir.newFolder(), CACHE_SIZE)
        try {
            block(cache)
        } finally {
            cache.close()
        }
    }

    private fun closedPort(): Int {
        val server = MockWebServer().apply { start() }
        val port = server.port
        server.shutdown()
        return port
    }

    private fun MockWebServer.rootUrl(): String = url("/").toString().trimEnd('/')

    private fun okDispatcher() =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody("ok")
        }

    private fun configDispatcher() =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/array/") || path.startsWith("/config")) {
                    MockResponse().setBody("""{"capturePerformance":{"network_timing":true}}""")
                } else {
                    MockResponse().setBody("ok")
                }
            }
        }

    @Suppress("DEPRECATION")
    private fun withRecording(
        ownHost: ((MockWebServer) -> String)? = null,
        configure: PostHogConfig.() -> Unit = {},
        block: (Recording) -> Unit,
    ) {
        withServer { server ->
            if (ownHost != null) {
                server.dispatcher = okDispatcher()
            }
            val executors = TestExecutors()
            val clock = SettableDateProvider()
            val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
            val preferences =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                }
            val config =
                PostHogConfig(PROJECT_TOKEN, ownHost?.invoke(server) ?: "http://localhost").apply {
                    this.storagePrefix = tmpDir.newFolder().absolutePath
                    this.replayStoragePrefix = tmpDir.newFolder().absolutePath
                    this.cachePreferences = preferences
                    this.preloadFeatureFlags = false
                    this.dateProvider = clock
                    addIntegration(replay)
                    configure()
                }
            val postHog =
                PostHog.withInternal(
                    config,
                    executors.queue,
                    executors.replay,
                    executors.featureFlags,
                    executors.cachedEvents,
                    reloadFeatureFlags = false,
                )

            try {
                postHog.startSession()
                block(Recording(postHog, replay, clock, server))
            } finally {
                postHog.close()
                executors.shutdown()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun withTracingSut(
        tracingHeaders: List<String>?,
        replay: PostHogSessionReplayHandlerFake? = null,
        cachedCapturePerformance: Map<String, Any>? = null,
        beforeSend: PostHogBeforeSend? = null,
        block: (PostHogInterface) -> Unit,
    ) {
        val executors = TestExecutors()
        val config =
            PostHogConfig(PROJECT_TOKEN, "http://localhost").apply {
                this.tracingHeaders = tracingHeaders
                this.storagePrefix = tmpDir.newFolder().absolutePath
                this.replayStoragePrefix = tmpDir.newFolder().absolutePath
                this.cachePreferences =
                    PostHogMemoryPreferences().apply {
                        cachedCapturePerformance?.let { setValue(CAPTURE_PERFORMANCE, it) }
                    }
                this.preloadFeatureFlags = false
                replay?.let { addIntegration(it) }
                beforeSend?.let { addBeforeSend(it) }
            }

        val postHog =
            PostHog.withInternal(
                config,
                executors.queue,
                executors.replay,
                executors.featureFlags,
                executors.cachedEvents,
                reloadFeatureFlags = false,
            )

        try {
            block(postHog)
        } finally {
            postHog.close()
            executors.shutdown()
        }
    }

    private class TestExecutors {
        val queue: ScheduledExecutorService = scheduledExecutor("TestQueue")
        val replay: ScheduledExecutorService = scheduledExecutor("TestReplayQueue")
        val featureFlags: ScheduledExecutorService = scheduledExecutor("TestRemoteConfig")
        val cachedEvents: ScheduledExecutorService = scheduledExecutor("TestCachedEvents")

        fun shutdown() {
            queue.shutdownAndAwaitTermination()
            replay.shutdownAndAwaitTermination()
            featureFlags.shutdownAndAwaitTermination()
            cachedEvents.shutdownAndAwaitTermination()
        }
    }

    private companion object {
        private const val CACHE_SIZE = 1024L * 1024L
        private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L
        private const val PRIMARY_HOST = "api.example.com"
        private const val OTHER_HOST = "other.example.com"
        private const val SUBDOMAIN_HOST = "sub.api.example.com"

        private val NETWORK_TIMING_ON = mapOf<String, Any>("network_timing" to true)

        private const val DISTINCT_ID_HEADER = "X-POSTHOG-DISTINCT-ID"
        private const val SESSION_ID_HEADER = "X-POSTHOG-SESSION-ID"
        private const val WINDOW_ID_HEADER = "X-POSTHOG-WINDOW-ID"

        private val HOST_MATCHING_CASES =
            listOf(
                HostMatchingCase(
                    name = "injects headers for an exact host match",
                    configHosts = listOf(PRIMARY_HOST),
                    requestHost = PRIMARY_HOST,
                    shouldInject = true,
                ),
                HostMatchingCase(
                    name = "normalizes configured hostnames",
                    configHosts = listOf("  API.EXAMPLE.COM  "),
                    requestHost = PRIMARY_HOST,
                    shouldInject = true,
                ),
                HostMatchingCase(
                    name = "injects headers when any configured host matches",
                    configHosts = listOf(OTHER_HOST, PRIMARY_HOST),
                    requestHost = PRIMARY_HOST,
                    shouldInject = true,
                ),
                HostMatchingCase(
                    name = "ignores blank configured hostnames",
                    configHosts = listOf(" ", "\t", PRIMARY_HOST),
                    requestHost = PRIMARY_HOST,
                    shouldInject = true,
                ),
                HostMatchingCase(
                    name = "does not inject headers for an empty host list",
                    configHosts = emptyList(),
                    requestHost = PRIMARY_HOST,
                    shouldInject = false,
                ),
                HostMatchingCase(
                    name = "does not inject headers when tracing headers are disabled",
                    configHosts = null,
                    requestHost = PRIMARY_HOST,
                    shouldInject = false,
                ),
                HostMatchingCase(
                    name = "does not inject headers for subdomains when only the parent host is configured",
                    configHosts = listOf(PRIMARY_HOST),
                    requestHost = SUBDOMAIN_HOST,
                    shouldInject = false,
                ),
                HostMatchingCase(
                    name = "does not inject headers for unlisted hosts",
                    configHosts = listOf(PRIMARY_HOST),
                    requestHost = OTHER_HOST,
                    shouldInject = false,
                ),
            )

        private val HEADER_MUTATION_CASES =
            listOf(
                HeaderMutationCase(
                    name = "injects headers even when network telemetry capture is disabled",
                    configHosts = listOf(PRIMARY_HOST),
                    captureNetworkTelemetry = false,
                    expectedHeaders = { postHog ->
                        ExpectedHeaders(
                            distinctId = postHog.distinctId(),
                            sessionId = postHog.getSessionId()?.toString(),
                        )
                    },
                ),
                HeaderMutationCase(
                    name = "injects headers when network telemetry capture is enabled",
                    configHosts = listOf(PRIMARY_HOST),
                    captureNetworkTelemetry = true,
                    expectedHeaders = { postHog ->
                        ExpectedHeaders(
                            distinctId = postHog.distinctId(),
                            sessionId = postHog.getSessionId()?.toString(),
                        )
                    },
                ),
                HeaderMutationCase(
                    name = "overwrites existing tracing headers on matching hosts",
                    configHosts = listOf(PRIMARY_HOST),
                    initialHeaders =
                        ExpectedHeaders(
                            distinctId = "existing-distinct-id",
                            sessionId = "existing-session-id",
                        ),
                    expectedHeaders = { postHog ->
                        ExpectedHeaders(
                            distinctId = postHog.distinctId(),
                            sessionId = postHog.getSessionId()?.toString(),
                        )
                    },
                ),
                HeaderMutationCase(
                    name = "keeps the distinct id header but omits the session header when the session has ended",
                    configHosts = listOf(PRIMARY_HOST),
                    endSessionBeforeRequest = true,
                    expectedHeaders = { postHog ->
                        ExpectedHeaders(distinctId = postHog.distinctId())
                    },
                ),
                HeaderMutationCase(
                    name = "does not touch existing tracing headers on unlisted hosts",
                    configHosts = listOf(PRIMARY_HOST),
                    requestHost = OTHER_HOST,
                    initialHeaders =
                        ExpectedHeaders(
                            distinctId = "existing-distinct-id",
                            sessionId = "existing-session-id",
                        ),
                    expectedHeaders = {
                        ExpectedHeaders(
                            distinctId = "existing-distinct-id",
                            sessionId = "existing-session-id",
                        )
                    },
                ),
                HeaderMutationCase(
                    name = "does not touch existing tracing headers when tracing header config is disabled",
                    configHosts = null,
                    initialHeaders =
                        ExpectedHeaders(
                            distinctId = "existing-distinct-id",
                            sessionId = "existing-session-id",
                        ),
                    expectedHeaders = {
                        ExpectedHeaders(
                            distinctId = "existing-distinct-id",
                            sessionId = "existing-session-id",
                        )
                    },
                ),
            )

        private val LOOPBACK_DNS =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return when (hostname) {
                        PRIMARY_HOST,
                        OTHER_HOST,
                        SUBDOMAIN_HOST,
                        -> {
                            listOf(InetAddress.getByAddress(hostname, byteArrayOf(127.toByte(), 0, 0, 1)))
                        }

                        else -> Dns.SYSTEM.lookup(hostname)
                    }
                }
            }
    }
}

private fun scheduledExecutor(name: String): ScheduledExecutorService {
    return Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory(name))
}

private fun OkHttpClient.shutdown() {
    dispatcher.executorService.shutdown()
    connectionPool.evictAll()
}

private class SettableDateProvider(
    @Volatile var millis: Long = System.currentTimeMillis(),
) : PostHogDateProvider {
    @Volatile
    var failingThread: Thread? = null

    override fun currentDate(): Date = Date(millis)

    override fun addSecondsToCurrentDate(seconds: Int): Date = Date(millis + seconds * 1000L)

    override fun currentTimeMillis(): Long {
        if (failingThread === Thread.currentThread()) {
            throw IllegalStateException("clock failed")
        }
        return millis
    }

    override fun nanoTime(): Long = millis * 1_000_000L
}

private class Recording(
    val postHog: PostHogInterface,
    val replay: PostHogSessionReplayHandlerFake,
    val clock: SettableDateProvider,
    val server: MockWebServer,
) {
    fun items(): List<Map<String, Any?>> {
        return replay.replayEvents.toList().flatMap { event ->
            val data = event.data as Map<*, *>
            if (data["plugin"] != "rrweb/network@1") {
                emptyList()
            } else {
                @Suppress("UNCHECKED_CAST")
                ((data["payload"] as Map<*, *>)["requests"] as List<Map<String, Any?>>)
            }
        }
    }

    fun recorded(): String = replay.replayEvents.toList().map { it.data }.toString()
}

private class DelegatingPostHog(
    private val delegate: PostHogInterface,
) : PostHogInterface by delegate

private class SizeCase(
    val name: String,
    val response: () -> MockResponse,
    val request: (HttpUrl) -> Request,
    val expected: Long?,
)

private fun Map<String, Any?>.long(key: String): Long = (this[key] as Number).toLong()

private fun PostHogEvent.snapshotItems(): List<Map<String, Any?>> {
    @Suppress("UNCHECKED_CAST")
    val events = properties?.get("\$snapshot_data") as? List<RREvent> ?: return emptyList()
    return events.flatMap { event ->
        val data = event.data as? Map<*, *> ?: return@flatMap emptyList()
        if (data["plugin"] != "rrweb/network@1") {
            emptyList()
        } else {
            @Suppress("UNCHECKED_CAST")
            ((data["payload"] as Map<*, *>)["requests"] as List<Map<String, Any?>>)
        }
    }
}
