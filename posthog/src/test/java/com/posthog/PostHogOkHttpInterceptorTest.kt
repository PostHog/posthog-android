package com.posthog

import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkTimingResponseBody
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.gzip
import com.posthog.internal.replay.PostHogSessionReplayHandler
import com.posthog.internal.replay.RREvent
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Route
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
import okio.source
import okio.utf8Size
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

                postHog.awaitNetworkProcessorIdle()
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

                postHog.awaitNetworkProcessorIdle()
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

                postHog.awaitNetworkProcessorIdle()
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

                postHog.awaitNetworkProcessorIdle()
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
                    r.clearRecorded()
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
                    r.clearRecorded()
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
                    r.clearRecorded()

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
                    r.clearRecorded()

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
    fun `the query string is kept and the fragment is removed from the recorded url`() =
        withRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val expectedUrl = r.server.url("/items").newBuilder().addQueryParameter("page", "2").build()
            val urlWithFragment = expectedUrl.newBuilder().fragment("access_token=secret").build()

            r.withClient { client -> client.fetch(Request.Builder().url(urlWithFragment).build()) }

            assertEquals(expectedUrl.toString(), r.items().single()["name"])
            assertTrue(expectedUrl.toString().endsWith("/items?page=2"))
            assertFalse("access_token" in r.recorded())
            assertFalse("secret" in r.recorded())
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
                    r.clearRecorded()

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

                    r.clearRecorded()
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
                    r.clearRecorded()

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

            val item = r.items().single()
            val replayEvent = r.replay.replayEvents.single()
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

            val item = r.items().single()
            val replayEvent = r.replay.replayEvents.single()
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

            val item = r.items().single()
            val replayEvent = r.replay.replayEvents.single()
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
                    r.clearRecorded()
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
                configA.replayNetworkCaptureProcessor.awaitIdle()
                configB.replayNetworkCaptureProcessor.awaitIdle()
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())

                client.fetch(Request.Builder().url(server.url("/project-b")).build())
                configB.replayNetworkCaptureProcessor.awaitIdle()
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
                configA.replayNetworkCaptureProcessor.awaitIdle()
                configB.replayNetworkCaptureProcessor.awaitIdle()
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/project-b")).build()))
                configB.replayNetworkCaptureProcessor.awaitIdle()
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
                instanceA.awaitNetworkProcessorIdle()
                instanceB.awaitNetworkProcessorIdle()
                configDefault.replayNetworkCaptureProcessor.awaitIdle()
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())
                assertTrue(replayDefault.replayEvents.isEmpty())

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-b")).build()))
                instanceB.awaitNetworkProcessorIdle()
                assertEquals(1, replayB.replayEvents.size)

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-b-before-reset")).build()))
                instanceB.awaitNetworkProcessorIdle()
                configDefault.replayNetworkCaptureProcessor.awaitIdle()
                assertEquals(1, replayB.replayEvents.size)
                assertTrue(replayDefault.replayEvents.isEmpty())

                assertEquals(200, client.fetch(Request.Builder().url(server.url("/from-default")).build()))
                configDefault.replayNetworkCaptureProcessor.awaitIdle()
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
                        r.awaitIdle()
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
                    r.awaitIdle()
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
                    sameConfig.replayNetworkCaptureProcessor.awaitIdle()
                    assertTrue(replay.replayEvents.isEmpty())
                    assertTrue(captured.none { it.event == PostHogEventName.SNAPSHOT.event })

                    assertEquals(200, client.fetch(Request.Builder().url(server.url("/wrapper-after-reinit")).build()))
                    sameConfig.replayNetworkCaptureProcessor.awaitIdle()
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

                configA.replayNetworkCaptureProcessor.awaitIdle()
                configB.replayNetworkCaptureProcessor.awaitIdle()
                assertTrue(replayA.replayEvents.isEmpty())
                assertTrue(replayB.replayEvents.isEmpty())

                client.fetch(Request.Builder().url(server.url("/project-b")).build())
                configB.replayNetworkCaptureProcessor.awaitIdle()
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

            val item = r.items().single()
            val replayEvent = r.replay.replayEvents.single()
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

    @Test
    fun `header capture requires both local and remote opt-in`() {
        data class GateCase(
            val name: String,
            val localProvider: (() -> Boolean)?,
            val cachedSessionReplay: Map<String, Any?>?,
            val cachedCapturePerformance: Map<String, Any>? = NETWORK_TIMING_ON,
            val expectRecorded: Boolean = true,
            val expectHeaders: Boolean = false,
        )

        val remoteHeadersOn = mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordHeaders" to true))
        val remoteHeadersOff = mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordHeaders" to false))
        val cases =
            listOf(
                GateCase(
                    name = "default unset omits headers even when remote recordHeaders is true",
                    localProvider = null,
                    cachedSessionReplay = remoteHeadersOn,
                ),
                GateCase(
                    name = "local true and remote payload capture missing omits headers",
                    localProvider = { true },
                    cachedSessionReplay = emptyMap(),
                ),
                GateCase(
                    name = "local true and remote recordHeaders false omits headers",
                    localProvider = { true },
                    cachedSessionReplay = remoteHeadersOff,
                ),
                GateCase(
                    name = "local false and remote recordHeaders true omits headers",
                    localProvider = { false },
                    cachedSessionReplay = remoteHeadersOn,
                ),
                GateCase(
                    name = "local true and no cached session replay config omits headers",
                    localProvider = { true },
                    cachedSessionReplay = null,
                ),
                GateCase(
                    name = "no remote config cached or loaded records nothing and omits headers",
                    localProvider = { true },
                    cachedSessionReplay = null,
                    cachedCapturePerformance = null,
                    expectRecorded = false,
                ),
                GateCase(
                    name = "capturePerformance network_timing false records nothing and never invokes callback",
                    localProvider = { true },
                    cachedSessionReplay = remoteHeadersOn,
                    cachedCapturePerformance = mapOf("network_timing" to false),
                    expectRecorded = false,
                ),
                GateCase(
                    name = "throwing local header provider falls back to omitting headers",
                    localProvider = { throw IllegalStateException("provider failed") },
                    cachedSessionReplay = remoteHeadersOn,
                ),
                GateCase(
                    name = "both local true and remote recordHeaders true records lowercased headers without bodies",
                    localProvider = { true },
                    cachedSessionReplay = remoteHeadersOn,
                    expectHeaders = true,
                ),
            )

        cases.forEach { testCase ->
            val callbackCalls = AtomicInteger(0)
            withRecording(
                configure = {
                    if (testCase.cachedCapturePerformance == null) {
                        cachePreferences?.remove(CAPTURE_PERFORMANCE)
                    } else {
                        cachePreferences?.setValue(CAPTURE_PERFORMANCE, testCase.cachedCapturePerformance)
                    }
                    testCase.cachedSessionReplay?.let { cachePreferences?.setValue(SESSION_REPLAY, it) }
                    captureNetworkHeadersProvider = testCase.localProvider
                    maskCapturedNetworkRequestProvider = {
                        PostHogMaskCapturedNetworkRequest { request ->
                            callbackCalls.incrementAndGet()
                            request
                        }
                    }
                },
            ) { r ->
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setHeader("X-Server-Region", "eu")
                        .setBody("""{"ok":true}"""),
                )

                r.withClient { client ->
                    val request =
                        Request.Builder()
                            .url(r.server.url("/items"))
                            .header("Content-Type", "application/json")
                            .header("X-Client-Version", "1.2.3")
                            .post("""{"hello":"world"}""".toRequestBody())
                            .build()
                    assertEquals(200, client.fetch(request), testCase.name)
                }

                val items = r.items()
                if (!testCase.expectRecorded) {
                    assertTrue(items.isEmpty(), testCase.name)
                    assertEquals(0, callbackCalls.get(), testCase.name)
                } else {
                    assertEquals(1, callbackCalls.get(), testCase.name)
                    val item = items.single()
                    assertFalse(item.containsKey("requestBody"), testCase.name)
                    assertFalse(item.containsKey("responseBody"), testCase.name)
                    if (testCase.expectHeaders) {
                        @Suppress("UNCHECKED_CAST")
                        val reqHeaders = item["requestHeaders"] as? Map<String, String>

                        @Suppress("UNCHECKED_CAST")
                        val respHeaders = item["responseHeaders"] as? Map<String, String>
                        assertNotNull(reqHeaders, testCase.name)
                        assertNotNull(respHeaders, testCase.name)
                        assertEquals("application/json", reqHeaders["content-type"], testCase.name)
                        assertEquals("1.2.3", reqHeaders["x-client-version"], testCase.name)
                        assertEquals("application/json", respHeaders["content-type"], testCase.name)
                        assertEquals("eu", respHeaders["x-server-region"], testCase.name)
                        assertTrue(reqHeaders.keys.all { it == it.lowercase() }, testCase.name)
                        assertTrue(respHeaders.keys.all { it == it.lowercase() }, testCase.name)
                    } else {
                        assertFalse(item.containsKey("requestHeaders"), testCase.name)
                        assertFalse(item.containsKey("responseHeaders"), testCase.name)
                    }
                }
            }
        }
    }

    @Test
    fun `header capture redacts sensitive request and response headers end-to-end`() =
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                )
                captureNetworkHeadersProvider = { true }
            },
        ) { r ->
            r.server.enqueue(
                MockResponse()
                    .addHeader("Set-Cookie", "sid=raw-cookie-one; HttpOnly")
                    .addHeader("set-cookie", "theme=raw-cookie-two")
                    .addHeader("X-Session-Id", "raw-session-999")
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .addHeader("X-Multi", "alpha")
                    .addHeader("x-multi", "beta")
                    .setBody("ok"),
            )

            r.withClient { client ->
                val request =
                    Request.Builder()
                        .url(r.server.url("/profile"))
                        .addHeader("Authorization", "Bearer raw-jwt-token")
                        .addHeader("X-Gist-Encoded-User-Token", "raw-gist-token")
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Accept", "application/json")
                        .addHeader("accept", "text/plain")
                        .build()
                assertEquals(200, client.fetch(request))
            }

            val item = r.items().single()

            @Suppress("UNCHECKED_CAST")
            val reqHeaders = item["requestHeaders"] as Map<String, String>

            @Suppress("UNCHECKED_CAST")
            val respHeaders = item["responseHeaders"] as Map<String, String>

            assertEquals("redacted", reqHeaders["authorization"])
            assertEquals("redacted", reqHeaders["x-gist-encoded-user-token"])
            assertEquals("application/json", reqHeaders["content-type"])
            assertEquals("application/json, text/plain", reqHeaders["accept"])

            assertEquals("redacted", respHeaders["set-cookie"])
            assertEquals("redacted", respHeaders["x-session-id"])
            assertEquals("application/json; charset=utf-8", respHeaders["content-type"])
            assertEquals("alpha, beta", respHeaders["x-multi"])

            val serialized = r.recorded()
            assertFalse("raw-jwt-token" in serialized)
            assertFalse("raw-gist-token" in serialized)
            assertFalse("raw-cookie-one" in serialized)
            assertFalse("raw-cookie-two" in serialized)
            assertFalse("raw-session-999" in serialized)
        }

    @Test
    fun `a failed request with header capture enabled records requestHeaders and omits responseHeaders and responseStatus`() =
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                )
                captureNetworkHeadersProvider = { true }
            },
        ) { r ->
            val url = r.server.url("/down").newBuilder().port(closedPort()).build()

            r.withClient { client ->
                val request =
                    Request.Builder()
                        .url(url)
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer secret-on-failed-call")
                        .build()
                assertFailsWith<IOException> { client.fetch(request) }
            }

            val item = r.items().single()

            @Suppress("UNCHECKED_CAST")
            val reqHeaders = item["requestHeaders"] as Map<String, String>
            assertEquals("application/json", reqHeaders["content-type"])
            assertEquals("redacted", reqHeaders["authorization"])
            assertFalse(item.containsKey("responseHeaders"))
            assertFalse(item.containsKey("responseStatus"))
            assertFalse(item.containsKey("transferSize"))
            assertFalse(item.containsKey("requestBody"))
            assertFalse(item.containsKey("responseBody"))
            assertFalse("secret-on-failed-call" in r.recorded())
        }

    @Test
    fun `maskCapturedNetworkRequest never sees url credentials or raw sensitive header values`() {
        val seen = AtomicReference<PostHogCapturedNetworkRequest?>()
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                )
                captureNetworkHeadersProvider = { true }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { captured ->
                        seen.set(
                            captured.cloneForTest(
                                requestHeaders = captured.requestHeaders?.toMutableMap(),
                                responseHeaders = captured.responseHeaders?.toMutableMap(),
                            ),
                        )
                        captured
                    }
                }
            },
        ) { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Set-Cookie", "sid=raw-cookie-secret")
                    .setHeader("X-Trace", "trace-1")
                    .setBody("ok"),
            )
            val plainUrl = r.server.url("/books?page=2").newBuilder().host(PRIMARY_HOST).build()
            val credentialedUrl =
                plainUrl
                    .newBuilder()
                    .username("ada")
                    .password("pw123")
                    .fragment("frag-secret")
                    .build()

            r.withClient { client ->
                val request =
                    Request.Builder()
                        .url(credentialedUrl)
                        .header("Authorization", "Bearer raw-auth-secret")
                        .header("X-Gist-Encoded-User-Token", "raw-token-secret")
                        .header("Content-Type", "application/json")
                        .build()
                assertEquals(200, client.fetch(request))
            }

            val item = r.items().single()
            val observed = assertNotNull(seen.get())
            assertEquals(plainUrl.toString(), observed.url)
            assertEquals(plainUrl.toString(), item["name"])
            assertFalse("ada" in observed.url)
            assertFalse("pw123" in observed.url)
            assertFalse("frag-secret" in observed.url)
            assertFalse("pw123" in r.recorded())
            assertFalse("frag-secret" in r.recorded())
            assertEquals("redacted", observed.requestHeaders?.get("authorization"))
            assertEquals("redacted", observed.requestHeaders?.get("x-gist-encoded-user-token"))
            assertEquals("application/json", observed.requestHeaders?.get("content-type"))
            assertEquals("redacted", observed.responseHeaders?.get("set-cookie"))
            assertEquals("trace-1", observed.responseHeaders?.get("x-trace"))
        }
    }

    @Test
    fun `maskCapturedNetworkRequest is not invoked for own-ingestion requests websocket upgrades or disabled gates`() {
        val seenUrls = java.util.Collections.synchronizedList(mutableListOf<String>())
        withRecording(
            ownHost = { it.rootUrl() },
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                )
                captureNetworkHeadersProvider = { true }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { captured ->
                        seenUrls.add(captured.url)
                        captured
                    }
                }
            },
        ) { r ->
            r.postHog.startSessionReplay()
            val otherServer = MockWebServer().apply { start() }
            try {
                val wsFinished = CountDownLatch(1)
                val wsListener =
                    object : WebSocketListener() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: Response,
                        ) = wsFinished.countDown()

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?,
                        ) = wsFinished.countDown()
                    }
                otherServer.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
                otherServer.enqueue(MockResponse().setBody("ok"))
                otherServer.enqueue(MockResponse().setBody("ok"))
                otherServer.enqueue(MockResponse().setBody("ok"))
                otherServer.enqueue(MockResponse().setBody("ok"))
                otherServer.enqueue(MockResponse().setBody("ok"))
                otherServer.enqueue(MockResponse().setBody("ok"))

                r.withClient(
                    inner =
                        Interceptor { chain ->
                            if (chain.request().url.encodedPath == "/reset-mid-flight") {
                                r.postHog.reset()
                                r.postHog.startSession()
                            }
                            chain.proceed(chain.request())
                        },
                ) { client ->
                    listOf("/s/", "/batch", "/e/", "/i/v1/analytics/events").forEach { path ->
                        client.fetch(Request.Builder().url(r.server.url(path)).post("x".toRequestBody()).build())
                    }
                    assertTrue(seenUrls.isEmpty())

                    val socket =
                        client.newWebSocket(
                            Request.Builder().url(otherServer.url("/socket?token=ws123")).build(),
                            wsListener,
                        )
                    assertTrue(wsFinished.await(5, TimeUnit.SECONDS))
                    socket.cancel()
                    client.fetch(
                        Request.Builder()
                            .url(otherServer.url("/manual-upgrade"))
                            .header("Upgrade", "websocket")
                            .build(),
                    )
                    assertTrue(seenUrls.isEmpty())

                    r.postHog.optOut()
                    client.fetch(Request.Builder().url(otherServer.url("/opted-out")).build())
                    assertTrue(seenUrls.isEmpty())
                    r.postHog.optIn()
                    r.postHog.startSessionReplay()

                    r.postHog.stopSessionReplay()
                    client.fetch(Request.Builder().url(otherServer.url("/replay-stopped")).build())
                    assertTrue(seenUrls.isEmpty())
                    r.postHog.startSessionReplay()

                    client.fetch(Request.Builder().url(otherServer.url("/reset-mid-flight")).build())
                    assertTrue(seenUrls.isEmpty())

                    client.fetch(Request.Builder().url(otherServer.url("/recorded")).build())
                }

                r.withClient(captureNetworkTelemetry = false) { disabledClient ->
                    disabledClient.fetch(Request.Builder().url(otherServer.url("/local-telemetry-off")).build())
                }

                val recordedNames = r.items().map { it["name"] }
                assertEquals(listOf(otherServer.url("/recorded").toString()), seenUrls.toList())
                assertEquals(listOf(otherServer.url("/recorded").toString()), recordedNames)
            } finally {
                otherServer.shutdown()
            }
        }
    }

    @Test
    fun `maskCapturedNetworkRequest works on timing-only records to rewrite url or drop record`() {
        val seenHeaders = java.util.Collections.synchronizedList(mutableListOf<Pair<Any?, Any?>>())
        withRecording(
            configure = {
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { captured ->
                        seenHeaders.add(captured.requestHeaders to captured.responseHeaders)
                        if (captured.url.contains("/login")) {
                            null
                        } else {
                            captured.cloneForTest(url = captured.url.substringBefore("?"))
                        }
                    }
                }
            },
        ) { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            r.server.enqueue(MockResponse().setBody("ok"))

            r.withClient { client ->
                assertEquals(200, client.fetch(r.get("/login?user=secret-user")))
                assertEquals(200, client.fetch(r.get("/feed?token=secret-query-token")))
            }

            val item = r.items().single()
            assertEquals(listOf(null to null, null to null), seenHeaders.toList())
            assertEquals(r.server.url("/feed").toString(), item["name"])
            assertFalse(item.containsKey("requestHeaders"))
            assertFalse(item.containsKey("responseHeaders"))
            assertFalse("secret-user" in r.recorded())
            assertFalse("secret-query-token" in r.recorded())
        }
    }

    @Test
    fun `mandatory cleaning is not reapplied after maskCapturedNetworkRequest`() {
        var retainedHeaders: MutableMap<String, String>? = null
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { captured ->
                        val customReqHeaders =
                            (captured.requestHeaders ?: mutableMapOf()).apply {
                                put("authorization", "[masked-by-app]")
                                put("Authorization", "[MixedCasePreserved]")
                            }
                        retainedHeaders = customReqHeaders
                        captured.cloneForTest(
                            url = "https://placeholder@api.example.com/rewritten#kept-fragment",
                            method = "PATCH",
                            statusCode = 202,
                            transferSize = 512L,
                            requestHeaders = customReqHeaders,
                            responseHeaders = mutableMapOf("Set-Cookie" to "[cookie-placeholder]"),
                            requestBody = "[app-scrubbed-request-password]",
                            responseBody = "[app-scrubbed-response-token]",
                            timestamp = 4_000L,
                            duration = 75L,
                        )
                    }
                }
            },
        ) { r ->
            r.server.enqueue(MockResponse().setHeader("Set-Cookie", "sid=raw").setBody("ok"))

            r.withClient { client ->
                val request =
                    Request.Builder()
                        .url(r.server.url("/original"))
                        .header("Authorization", "Bearer raw-secret")
                        .build()
                assertEquals(200, client.fetch(request))
            }

            r.awaitIdle()
            // Mutating the map after the callback returns must not mutate the recorded snapshot.
            retainedHeaders?.put("post-return-mutation", "leaked")

            val item = r.items().single()
            assertEquals("https://placeholder@api.example.com/rewritten#kept-fragment", item["name"])
            assertEquals("PATCH", item["method"])
            assertEquals(202, item["responseStatus"])
            assertEquals(512L, item.long("transferSize"))
            assertEquals(4_000L, item.long("timestamp"))
            assertEquals(75L, item.long("duration"))
            assertEquals("[app-scrubbed-request-password]", item["requestBody"])
            assertEquals("[app-scrubbed-response-token]", item["responseBody"])

            @Suppress("UNCHECKED_CAST")
            val reqHeaders = item["requestHeaders"] as Map<String, String>

            @Suppress("UNCHECKED_CAST")
            val respHeaders = item["responseHeaders"] as Map<String, String>
            assertEquals("[masked-by-app]", reqHeaders["authorization"])
            assertEquals("[MixedCasePreserved]", reqHeaders["Authorization"])
            assertFalse(reqHeaders.containsKey("post-return-mutation"))
            assertEquals(mapOf("Set-Cookie" to "[cookie-placeholder]"), respHeaders)
        }
    }

    @Test
    fun `a throwing maskCapturedNetworkRequest drops only the failing record keeps http calls working and logs once safely`() {
        val testLogger = TestLogger()
        withRecording(
            configure = {
                logger = testLogger
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                )
                captureNetworkHeadersProvider = { true }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { captured ->
                        if (captured.url.contains("/broken")) {
                            throw IllegalStateException("callback crashed on secret-exception-text")
                        }
                        captured
                    }
                }
            },
        ) { r ->
            r.server.enqueue(MockResponse().setBody("body-before"))
            r.server.enqueue(MockResponse().setBody("body-broken"))
            r.server.enqueue(MockResponse().setBody("body-after"))
            r.server.enqueue(MockResponse().setBody("body-broken-again"))

            r.withClient { client ->
                client.newCall(r.get("/before")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("body-before", response.body?.string())
                }
                client.newCall(
                    Request.Builder()
                        .url(r.server.url("/broken?secret=secret-query-val"))
                        .header("X-Custom-Plain", "secret-header-val")
                        .build(),
                ).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("body-broken", response.body?.string())
                }
                client.newCall(r.get("/after")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("body-after", response.body?.string())
                }
                client.newCall(
                    Request.Builder()
                        .url(r.server.url("/broken-again?secret=secret-query-val-2"))
                        .build(),
                ).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("body-broken-again", response.body?.string())
                }
            }

            assertEquals(
                listOf(r.server.url("/before").toString(), r.server.url("/after").toString()),
                r.items().map { it["name"] },
            )
            assertEquals(1, testLogger.messages.size)
            val warning = testLogger.messages.single()
            assertFalse("broken" in warning)
            assertFalse("secret-query-val" in warning)
            assertFalse("secret-header-val" in warning)
            assertFalse("secret-exception-text" in warning)
        }
    }

    @Test
    fun `reloading remote config with recordHeaders false mid-flight omits headers when wrapped body finishes`() {
        val configServer = MockWebServer().apply { start() }
        val callbackObserved = java.util.Collections.synchronizedList(mutableListOf<PostHogCapturedNetworkRequest>())
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":false}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                    )
                    captureNetworkHeadersProvider = { true }
                    maskCapturedNetworkRequestProvider = {
                        PostHogMaskCapturedNetworkRequest { captured ->
                            callbackObserved.add(captured)
                            captured
                        }
                    }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkHeadersEnabled())

                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "text/plain")
                            .setHeader("X-Backend", "v1")
                            .setBody("streamed body"),
                    )

                    r.withClient { client ->
                        val request =
                            Request.Builder()
                                .url(appServer.url("/mid-flight"))
                                .header("Content-Type", "text/plain")
                                .build()
                        client.newCall(request).execute().use { response ->
                            assertTrue(response.body is PostHogNetworkTimingResponseBody)
                            assertTrue(r.items().isEmpty())

                            val loaded = CountDownLatch(1)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = { loaded.countDown() },
                            )
                            assertTrue(loaded.await(5, TimeUnit.SECONDS))
                            assertFalse(config.remoteConfigHolder!!.isSessionRecordingNetworkHeadersEnabled())
                            assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())

                            assertEquals("streamed body", response.body?.string())
                        }
                    }

                    val item = r.items().single()
                    assertEquals(appServer.url("/mid-flight").toString(), item["name"])
                    assertEquals(200, item["responseStatus"])
                    assertFalse(item.containsKey("requestHeaders"))
                    assertFalse(item.containsKey("responseHeaders"))

                    val observed = callbackObserved.single()
                    assertNull(observed.requestHeaders)
                    assertNull(observed.responseHeaders)
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `body capture requires both local and remote opt-in and never pre-reads request bodies when disabled`() {
        class BodyGateCase(
            val name: String,
            val localHeadersProvider: (() -> Boolean)? = null,
            val localBodiesProvider: (() -> Boolean)? = null,
            val cachedSessionReplay: Map<String, Any?>? = null,
            val cachedCapturePerformance: Map<String, Any>? = NETWORK_TIMING_ON,
            val captureNetworkTelemetry: Boolean = true,
            val stopReplay: Boolean = false,
            val optOut: Boolean = false,
            val expectedWriteToCount: Int = 1,
            val expectRecorded: Boolean = true,
            val expectHeaders: Boolean = false,
            val expectBodies: Boolean = false,
        )

        val remoteBodiesOn = mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordBody" to true))
        val remoteBodiesOff = mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordBody" to false))
        val remoteHeadersOnly =
            mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to false))
        val remoteBodiesOnly =
            mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to true))
        val remoteBothOn =
            mapOf<String, Any?>("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true))

        val cases =
            listOf(
                BodyGateCase(
                    name = "default local unset omits bodies and does not pre-read even when remote recordBody is true",
                    localBodiesProvider = null,
                    cachedSessionReplay = remoteBodiesOn,
                ),
                BodyGateCase(
                    name = "local false and remote recordBody true omits bodies and does not pre-read",
                    localBodiesProvider = { false },
                    cachedSessionReplay = remoteBodiesOn,
                ),
                BodyGateCase(
                    name = "local true and remote recordBody false omits bodies and does not pre-read",
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBodiesOff,
                ),
                BodyGateCase(
                    name = "local true and remote networkPayloadCapture missing omits bodies and does not pre-read",
                    localBodiesProvider = { true },
                    cachedSessionReplay = emptyMap(),
                ),
                BodyGateCase(
                    name = "local true and uncached session replay config omits bodies and does not pre-read",
                    localBodiesProvider = { true },
                    cachedSessionReplay = null,
                ),
                BodyGateCase(
                    name = "local true and remote recordBody true with network_timing false does not pre-read or record",
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBodiesOn,
                    cachedCapturePerformance = mapOf("network_timing" to false),
                    expectRecorded = false,
                ),
                BodyGateCase(
                    name = "local true and remote recordBody true with interceptor telemetry false does not pre-read or record",
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBodiesOn,
                    captureNetworkTelemetry = false,
                    expectRecorded = false,
                ),
                BodyGateCase(
                    name = "local true and remote recordBody true while replay inactive does not pre-read or record",
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBodiesOn,
                    stopReplay = true,
                    expectRecorded = false,
                ),
                BodyGateCase(
                    name = "local true and remote recordBody true while opted out does not pre-read or record",
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBodiesOn,
                    optOut = true,
                    expectRecorded = false,
                ),
                BodyGateCase(
                    name = "throwing local bodies provider omits bodies and does not pre-read",
                    localBodiesProvider = { throw IllegalStateException("bodies provider failed") },
                    cachedSessionReplay = remoteBodiesOn,
                ),
                BodyGateCase(
                    name = "headers-only records headers only without pre-reading request body",
                    localHeadersProvider = { true },
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteHeadersOnly,
                    expectHeaders = true,
                    expectBodies = false,
                ),
                BodyGateCase(
                    name = "bodies-only records bodies only without headers",
                    localHeadersProvider = { true },
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBodiesOnly,
                    expectedWriteToCount = 1,
                    expectHeaders = false,
                    expectBodies = true,
                ),
                BodyGateCase(
                    name = "both headers and bodies enabled records all four keys",
                    localHeadersProvider = { true },
                    localBodiesProvider = { true },
                    cachedSessionReplay = remoteBothOn,
                    expectedWriteToCount = 1,
                    expectHeaders = true,
                    expectBodies = true,
                ),
            )

        cases.forEach { testCase ->
            withRecording(
                configure = {
                    if (testCase.cachedCapturePerformance == null) {
                        cachePreferences?.remove(CAPTURE_PERFORMANCE)
                    } else {
                        cachePreferences?.setValue(CAPTURE_PERFORMANCE, testCase.cachedCapturePerformance)
                    }
                    testCase.cachedSessionReplay?.let { cachePreferences?.setValue(SESSION_REPLAY, it) }
                    captureNetworkHeadersProvider = testCase.localHeadersProvider
                    captureNetworkBodiesProvider = testCase.localBodiesProvider
                },
            ) { r ->
                if (testCase.stopReplay) {
                    r.postHog.stopSessionReplay()
                }
                if (testCase.optOut) {
                    r.postHog.optOut()
                }

                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setHeader("X-Server", "s1")
                        .setBody("""{"result":"ok"}"""),
                )

                val body = CountingRequestBody("""{"item":"book"}""", "application/json".toMediaType())
                val copierCalls = AtomicInteger(0)
                r.withClient(
                    captureNetworkTelemetry = testCase.captureNetworkTelemetry,
                    interceptorConfigure = { interceptor ->
                        interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                            copierCalls.incrementAndGet()
                            source.copyTo(target, offset, byteCount)
                        }
                    },
                ) { client ->
                    val request =
                        Request.Builder()
                            .url(r.server.url("/orders"))
                            .header("Content-Type", "application/json")
                            .header("X-Client", "c1")
                            .post(body)
                            .build()
                    assertEquals(200, client.fetch(request), testCase.name)
                }

                assertEquals(testCase.expectedWriteToCount, body.writeToCount.get(), testCase.name)
                assertEquals("""{"item":"book"}""", takeRecordedRequest(r.server).body.readUtf8(), testCase.name)
                if (!testCase.expectBodies) {
                    assertEquals(0, copierCalls.get(), "${testCase.name}: response body must not be copied")
                } else {
                    assertTrue(copierCalls.get() > 0, "${testCase.name}: expected response body copy")
                }

                if (!testCase.expectRecorded) {
                    assertTrue(r.items().isEmpty(), testCase.name)
                } else {
                    val item = r.items().single()
                    assertEquals(testCase.expectHeaders, item.containsKey("requestHeaders"), testCase.name)
                    assertEquals(testCase.expectHeaders, item.containsKey("responseHeaders"), testCase.name)
                    if (testCase.expectBodies) {
                        assertEquals("""{"item":"book"}""", item["requestBody"], testCase.name)
                        assertEquals("""{"result":"ok"}""", item["responseBody"], testCase.name)
                    } else {
                        assertFalse(item.containsKey("requestBody"), testCase.name)
                        assertFalse(item.containsKey("responseBody"), testCase.name)
                    }
                }
            }
        }
    }

    @Test
    fun `binary request and response content types skip body reading and take precedence over host deny list`() =
        withBodyRecording { r ->
            val binaryTypes =
                listOf(
                    "image/png",
                    "application/pdf",
                    "application/octet-stream",
                    "Image/WebP; quality=80",
                )
            val copierCalls = AtomicInteger(0)

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                binaryTypes.forEachIndexed { index, binaryType ->
                    r.clearRecorded()
                    val payloadBytes = ByteArray(128) { (it + index).toByte() }
                    r.server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", binaryType)
                            .setBody(Buffer().write(payloadBytes)),
                    )

                    val reqBody =
                        CountingRequestBody(
                            bytes = payloadBytes,
                            mediaType = if (index % 2 == 0) binaryType.toMediaType() else null,
                        )
                    val requestBuilder = Request.Builder().url(r.server.url("/binary-$index")).post(reqBody)
                    if (index % 2 == 1) {
                        requestBuilder.header("Content-Type", binaryType)
                    }

                    client.newCall(requestBuilder.build()).execute().use { response ->
                        assertEquals(200, response.code, binaryType)
                        assertContentEquals(payloadBytes, response.body!!.bytes(), binaryType)
                    }

                    assertEquals(1, reqBody.writeToCount.get(), "Binary request '$binaryType' must not be pre-read")
                    assertContentEquals(payloadBytes, takeRecordedRequest(r.server).body.readByteArray())
                    val item = r.items().single()
                    assertEquals(200, item["responseStatus"], binaryType)
                    assertEquals(256L, item.long("transferSize"), binaryType)
                    assertFalse(item.containsKey("requestBody"), binaryType)
                    assertFalse(item.containsKey("responseBody"), binaryType)
                }

                // Binary exclusion takes precedence over the host deny list.
                r.clearRecorded()
                val gifBytes = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61)
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "image/gif")
                        .setBody(Buffer().write(gifBytes)),
                )
                val gaUrl = r.server.url("/g/collect").newBuilder().host(DENIED_GA_HOST).build()
                client.newCall(Request.Builder().url(gaUrl).build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertContentEquals(gifBytes, response.body!!.bytes())
                }
                takeRecordedRequest(r.server)
                val gaItem = r.items().single()
                assertEquals(gaUrl.toString(), gaItem["name"])
                assertEquals(200, gaItem["responseStatus"])
                assertFalse(gaItem.containsKey("requestBody"))
                assertFalse(gaItem.containsKey("responseBody"))
            }

            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `server-sent events response omits responseBody and delivers events as they arrive without buffering ahead`() =
        withBodyRecording { r ->
            val allowSecondEvent = CountDownLatch(1)
            val copierCalls = AtomicInteger(0)

            withChunkedStreamingServer(
                contentType = "text/event-stream; charset=utf-8",
                firstChunk = "data: first\n\n",
                secondChunk = "data: second\n\n",
                allowSecondChunk = allowSecondEvent,
                onSecondChunkReleased = { r.clock.millis += 150 },
            ) { streamUrl ->
                r.withClient(
                    interceptorConfigure = { interceptor ->
                        interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                            copierCalls.incrementAndGet()
                            source.copyTo(target, offset, byteCount)
                        }
                    },
                ) { client ->
                    client.newCall(Request.Builder().url(streamUrl).build()).execute().use { response ->
                        assertEquals(200, response.code)
                        val source = response.body!!.source()

                        // Read first SSE event while second event is still blocked on the server.
                        assertEquals("data: first", source.readUtf8Line())
                        assertEquals("", source.readUtf8Line())
                        assertTrue(r.items().isEmpty())

                        allowSecondEvent.countDown()
                        assertEquals("data: second", source.readUtf8Line())
                        assertEquals("", source.readUtf8Line())
                        assertTrue(source.exhausted())
                    }
                }

                assertEquals(0, copierCalls.get())
                val item = r.items().single()
                assertEquals(streamUrl.toString(), item["name"])
                assertEquals(200, item["responseStatus"])
                assertEquals(150L, item.long("duration"))
                assertFalse(item.containsKey("responseBody"))
            }
        }

    @Test
    fun `one-shot and duplex request bodies skip pre-reading preserve upload intact and still record response body`() =
        withBodyRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"uploaded":true}"""),
            )

            val oneShotPayload = """{"stream":"one-shot-data"}"""
            val oneShotWrites = AtomicInteger(0)
            val oneShotBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "application/json".toMediaType()

                    override fun isOneShot(): Boolean = true

                    override fun writeTo(sink: BufferedSink) {
                        check(oneShotWrites.incrementAndGet() == 1) { "One-shot RequestBody must only be read once" }
                        sink.writeUtf8(oneShotPayload)
                    }
                }

            r.withClient { client ->
                val code = client.fetch(Request.Builder().url(r.server.url("/upload")).post(oneShotBody).build())
                assertEquals(200, code)
            }

            assertEquals(1, oneShotWrites.get())
            assertEquals(oneShotPayload, takeRecordedRequest(r.server).body.readUtf8())
            val oneShotItem = r.items().single()
            assertEquals(200, oneShotItem["responseStatus"])
            assertFalse(oneShotItem.containsKey("requestBody"))
            assertEquals("""{"uploaded":true}""", oneShotItem["responseBody"])

            // Duplex RequestBody: simulated HTTP/2 transport inner interceptor consumes request body once.
            r.clearRecorded()
            val duplexPayload = """{"stream":"duplex-frames"}"""
            val duplexWrites = AtomicInteger(0)
            val duplexReceived = AtomicReference<String>()
            val duplexBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "application/json".toMediaType()

                    override fun isDuplex(): Boolean = true

                    override fun writeTo(sink: BufferedSink) {
                        duplexWrites.incrementAndGet()
                        sink.writeUtf8(duplexPayload)
                    }
                }
            val fakeHttp2Transport =
                Interceptor { chain ->
                    val sink = Buffer()
                    chain.request().body?.writeTo(sink)
                    duplexReceived.set(sink.readUtf8())
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_2)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body("""{"duplexAck":true}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }

            r.withClient(inner = fakeHttp2Transport) { client ->
                val code = client.fetch(Request.Builder().url(r.server.url("/duplex")).post(duplexBody).build())
                assertEquals(200, code)
            }

            assertEquals(1, duplexWrites.get())
            assertEquals(duplexPayload, duplexReceived.get())
            val duplexItem = r.items().single()
            assertEquals(200, duplexItem["responseStatus"])
            assertFalse(duplexItem.containsKey("requestBody"))
            assertEquals("""{"duplexAck":true}""", duplexItem["responseBody"])
        }

    @Test
    fun `throwing request body writeTo propagates unchanged and undecoded compressed or invalid utf-8 bodies are omitted`() =
        withBodyRecording { r ->
            // Passive capture does not pre-read, so a throwing writeTo propagates once without partial capture.
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"ok":true}"""),
            )
            val transientWrites = AtomicInteger(0)
            val transientThrowingBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "application/json".toMediaType()

                    override fun writeTo(sink: BufferedSink) {
                        transientWrites.incrementAndGet()
                        sink.writeUtf8("""{"partial":true}""")
                        throw IllegalStateException("wire write failed")
                    }
                }

            r.withClient { client ->
                assertFailsWith<IllegalStateException> {
                    client.fetch(
                        Request.Builder().url(r.server.url("/transient")).post(transientThrowingBody).build(),
                    )
                }
            }

            assertEquals(1, transientWrites.get())
            val transientItem = r.items().single()
            assertFalse(transientItem.containsKey("requestBody"))
            assertFalse(transientItem.containsKey("responseBody"))
            assertFalse(transientItem.containsKey("responseStatus"))

            // Always-throwing RequestBody: pre-read does not crash interceptor; chain.proceed throws IOException.
            r.clearRecorded()
            r.server.enqueue(MockResponse().setBody("unused"))
            val ioFailure = IOException("persistent read failure")
            val alwaysThrowingBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "application/json".toMediaType()

                    override fun writeTo(sink: BufferedSink) {
                        throw ioFailure
                    }
                }
            r.withClient { client ->
                assertFailsWith<IOException> {
                    client.fetch(Request.Builder().url(r.server.url("/always-throws")).post(alwaysThrowingBody).build())
                }
            }
            val failedItem = r.items().single()
            assertFalse(failedItem.containsKey("requestBody"))
            assertFalse(failedItem.containsKey("responseBody"))
            assertFalse(failedItem.containsKey("responseStatus"))

            // Undecoded Content-Encoding: gzip on request + raw invalid UTF-8 binary response with no Content-Type.
            r.clearRecorded()
            val serverAfterFail = MockWebServer().apply { start() }
            try {
                val invalidUtf8Response = byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0xFE.toByte(), 0xC3.toByte())
                serverAfterFail.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(invalidUtf8Response)))
                val gzippedReqBytes = gzip("""{"compressed":true}""".toByteArray(Charsets.UTF_8))
                val compressedReqBody = CountingRequestBody(gzippedReqBytes, "application/json".toMediaType())

                r.withClient { client ->
                    val request =
                        Request.Builder()
                            .url(serverAfterFail.url("/compressed-and-invalid"))
                            .header("Content-Type", "application/json")
                            .header("Content-Encoding", "gzip")
                            .post(compressedReqBody)
                            .build()
                    client.newCall(request).execute().use { response ->
                        assertEquals(200, response.code)
                        assertContentEquals(invalidUtf8Response, response.body!!.bytes())
                    }
                }

                assertEquals(1, compressedReqBody.writeToCount.get())
                val binaryItem = r.items().single()
                assertEquals(200, binaryItem["responseStatus"])
                assertFalse(binaryItem.containsKey("requestBody"))
                assertFalse(binaryItem.containsKey("responseBody"))

                // Raw invalid UTF-8 request body without Content-Encoding is also omitted without U+FFFD.
                r.clearRecorded()
                serverAfterFail.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("ack"))
                val invalidUtf8Req = invalidUtf8Response.toRequestBody(null)
                r.withClient { client ->
                    assertEquals(
                        200,
                        client.fetch(Request.Builder().url(serverAfterFail.url("/raw-proto")).post(invalidUtf8Req).build()),
                    )
                }
                val protoItem = r.items().single()
                assertFalse(protoItem.containsKey("requestBody"))
                assertEquals("ack", protoItem["responseBody"])

                // Explicit ISO-8859-1 charset decodes cleanly in both directions.
                r.clearRecorded()
                val latin1Bytes = "caf\u00e9".toByteArray(Charsets.ISO_8859_1)
                serverAfterFail.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/plain; charset=iso-8859-1")
                        .setBody(Buffer().write(latin1Bytes)),
                )
                r.withClient { client ->
                    val request =
                        Request.Builder()
                            .url(serverAfterFail.url("/latin1"))
                            .header("Content-Type", "text/plain; charset=iso-8859-1")
                            .post(latin1Bytes.toRequestBody("text/plain".toMediaType()))
                            .build()
                    client.newCall(request).execute().use { response ->
                        assertEquals(200, response.code)
                        assertContentEquals(latin1Bytes, response.body!!.bytes())
                    }
                }
                val latin1Item = r.items().single()
                assertEquals("caf\u00e9", latin1Item["requestBody"])
                assertEquals("caf\u00e9", latin1Item["responseBody"])

                // Transparently gunzipped response (decompressed by OkHttp BridgeInterceptor) IS captured as text.
                r.clearRecorded()
                val transparentJson = """{"decompressed":"by-okhttp"}"""
                val gzippedResp = Buffer().write(gzip(transparentJson.toByteArray(Charsets.UTF_8)))
                serverAfterFail.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Content-Encoding", "gzip")
                        .setBody(gzippedResp),
                )
                r.withClient { client ->
                    client.newCall(Request.Builder().url(serverAfterFail.url("/transparent-gzip")).build()).execute().use { resp ->
                        assertEquals(transparentJson, resp.body!!.string())
                    }
                }
                assertEquals(transparentJson, r.items().single()["responseBody"])
            } finally {
                serverAfterFail.shutdown()
            }
        }

    @Test
    fun `denied hosts record deny-list markers without reading bodies take precedence over size cap and survive scrubber`() =
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                // POST JSON to api.segment.io (uppercase in URL) -> deny marker without reading request or response.
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"accepted":true}"""),
                )
                val postBody = CountingRequestBody("""{"userId":"123"}""", "application/json".toMediaType())
                val segmentUrl = r.server.url("/v1/batch").newBuilder().host("API.SEGMENT.IO").build()
                assertEquals(200, client.fetch(Request.Builder().url(segmentUrl).post(postBody).build()))
                assertEquals(1, postBody.writeToCount.get())
                takeRecordedRequest(r.server)

                val segmentItem = r.items().single()
                assertEquals("api.segment.io is in deny list", segmentItem["requestBody"])
                assertEquals("api.segment.io is in deny list", segmentItem["responseBody"])

                // auth.segment.io with oversized body (> 1 MB) and default scrubber active:
                // deny list takes precedence over size cap, and "auth" in marker is NOT scrubbed!
                r.clearRecorded()
                val oversizedPayload = ByteArray(1_000_050) { 'x'.code.toByte() }
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(Buffer().write(oversizedPayload)),
                )
                val oversizedPostBody = CountingRequestBody(oversizedPayload, "application/json".toMediaType())
                val authSegmentUrl = r.server.url("/v1/track").newBuilder().host(DENIED_AUTH_SUBDOMAIN_HOST).build()
                assertEquals(200, client.fetch(Request.Builder().url(authSegmentUrl).post(oversizedPostBody).build()))
                assertEquals(1, oversizedPostBody.writeToCount.get())
                takeRecordedRequest(r.server)

                val authSegmentItem = r.items().single()
                assertEquals("auth.segment.io is in deny list", authSegmentItem["requestBody"])
                assertEquals("auth.segment.io is in deny list", authSegmentItem["responseBody"])

                // GET (no request body) to api.segment.io omits requestBody and sets responseBody deny marker.
                r.clearRecorded()
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"settings":{}}"""),
                )
                val getUrl = r.server.url("/v1/settings").newBuilder().host(DENIED_HOST).build()
                assertEquals(200, client.fetch(Request.Builder().url(getUrl).get().build()))
                takeRecordedRequest(r.server)

                val getItem = r.items().single()
                assertFalse(getItem.containsKey("requestBody"))
                assertEquals("api.segment.io is in deny list", getItem["responseBody"])
            }

            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `302 redirect from allowed host to denied host keeps original URL and emits deny marker without copying response body`() =
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)
            val startUrl = r.server.url("/redirect-to-denied").newBuilder().host(PRIMARY_HOST).build()
            val deniedUrl = r.server.url("/v1/secret").newBuilder().host(DENIED_HOST).build()

            r.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", deniedUrl.toString()))
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"secret":"do-not-capture"}"""),
            )

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                assertEquals(200, client.fetch(Request.Builder().url(startUrl).get().build()))
            }

            val item = r.items().single()
            assertEquals(startUrl.toString(), item["name"])
            assertFalse(item.containsKey("requestBody"))
            assertEquals("api.segment.io is in deny list", item["responseBody"])
            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `307 POST redirect from allowed host to denied host emits deny markers for request and response bodies`() =
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)
            val startUrl = r.server.url("/redirect-307").newBuilder().host(PRIMARY_HOST).build()
            val deniedUrl = r.server.url("/v1/batch").newBuilder().host(DENIED_HOST).build()

            r.server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", deniedUrl.toString()))
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"accepted":true}"""),
            )

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                val body = """{"hello":"world"}""".toRequestBody("application/json".toMediaType())
                assertEquals(200, client.fetch(Request.Builder().url(startUrl).post(body).build()))
            }

            val item = r.items().single()
            assertEquals(startUrl.toString(), item["name"])
            assertEquals("api.segment.io is in deny list", item["requestBody"])
            assertEquals("api.segment.io is in deny list", item["responseBody"])
            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `302 POST-to-GET redirect from allowed host to denied host keeps request body and masks denied response body`() =
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)
            val startUrl = r.server.url("/redirect-302-post").newBuilder().host(PRIMARY_HOST).build()
            val deniedUrl = r.server.url("/v1/result").newBuilder().host(DENIED_HOST).build()

            r.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", deniedUrl.toString()))
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"secret":"nope"}"""),
            )

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                val body = """{"hello":"world"}""".toRequestBody("application/json".toMediaType())
                assertEquals(200, client.fetch(Request.Builder().url(startUrl).post(body).build()))
            }

            val item = r.items().single()
            assertEquals(startUrl.toString(), item["name"])
            assertEquals("""{"hello":"world"}""", item["requestBody"])
            assertEquals("api.segment.io is in deny list", item["responseBody"])
            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `307 redirect from allowed host to PostHog ingestion endpoint drops record and skips mask callback`() {
        val maskCalls = AtomicInteger(0)
        withRecording(
            ownHost = { server -> server.url("/").newBuilder().host(OTHER_HOST).build().toString() },
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordBody" to true)),
                )
                captureNetworkBodiesProvider = { true }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { req ->
                        maskCalls.incrementAndGet()
                        req
                    }
                }
            },
        ) { r ->
            val startUrl = r.server.url("/redirect-to-ingestion").newBuilder().host(PRIMARY_HOST).build()
            val ingestionUrl = r.server.url("/batch").newBuilder().host(OTHER_HOST).build()
            r.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.path == "/redirect-to-ingestion") {
                            MockResponse().setResponseCode(307).setHeader("Location", ingestionUrl.toString())
                        } else {
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"status":1}""")
                        }
                }

            r.withClient { client ->
                val body = """{"payload":"secret"}""".toRequestBody("application/json".toMediaType())
                assertEquals(200, client.fetch(Request.Builder().url(startUrl).post(body).build()))
            }

            assertTrue(r.items().isEmpty())
            assertEquals(0, maskCalls.get())
        }
    }

    @Test
    fun `302 redirect from denied host to allowed host still emits deny marker without copying response body`() =
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)
            val startUrl = r.server.url("/v1/bounce").newBuilder().host(DENIED_HOST).build()
            val allowedUrl = r.server.url("/allowed").newBuilder().host(PRIMARY_HOST).build()

            r.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", allowedUrl.toString()))
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"ok":true}"""),
            )

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                assertEquals(200, client.fetch(Request.Builder().url(startUrl).get().build()))
            }

            val item = r.items().single()
            assertEquals(startUrl.toString(), item["name"])
            assertEquals("api.segment.io is in deny list", item["responseBody"])
            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `enforces 1000000-byte cap across exact boundary unknown-length streams and declared Content-Length`() {
        val sizeMarker = "[SessionReplay] Body too large to record (> 1000000 bytes)"
        val callbackObserved = java.util.Collections.synchronizedList(mutableListOf<PostHogCapturedNetworkRequest>())

        withBodyRecording(
            maskCallback =
                PostHogMaskCapturedNetworkRequest { captured ->
                    callbackObserved.add(captured.cloneForTest())
                    captured
                },
        ) { r ->
            // 1. Exact 1,000,000-byte request body and 1,000,000-byte response body are recorded in full.
            val exactReqPayload = "q".repeat(1_000_000)
            val exactRespPayload = "p".repeat(1_000_000)
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/plain; charset=utf-8")
                    .setBody(exactRespPayload),
            )
            r.withClient { client ->
                val request =
                    Request.Builder()
                        .url(r.server.url("/exact-1mb"))
                        .post(exactReqPayload.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                        .build()
                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(exactRespPayload, response.body!!.string())
                }
            }
            assertEquals(1_000_000L, takeRecordedRequest(r.server).bodySize)
            val exactItem = r.items().single()
            assertEquals(exactReqPayload, exactItem["requestBody"])
            assertEquals(exactRespPayload, exactItem["responseBody"])

            // 2. 1,000,001-byte unknown-length RequestBody (contentLength = -1) + 1,000,001-byte chunked response body.
            r.clearRecorded()
            callbackObserved.clear()
            val overReqPayload = "u".repeat(1_000_001)
            val overRespPayload = "v".repeat(1_000_001)
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/plain; charset=utf-8")
                    .setChunkedBody(overRespPayload, 65_536),
            )
            val unknownLengthReqBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "text/plain; charset=utf-8".toMediaType()

                    override fun contentLength(): Long = -1L

                    override fun writeTo(sink: BufferedSink) {
                        var offset = 0
                        while (offset < overReqPayload.length) {
                            val end = minOf(offset + 65_536, overReqPayload.length)
                            sink.writeUtf8(overReqPayload, offset, end)
                            offset = end
                        }
                    }
                }
            r.withClient { client ->
                val request = Request.Builder().url(r.server.url("/stream-over-1mb")).post(unknownLengthReqBody).build()
                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(overRespPayload, response.body!!.string())
                }
            }
            assertEquals(overReqPayload, takeRecordedRequest(r.server).body.readUtf8())
            val streamOverItem = r.items().single()
            assertEquals(sizeMarker, streamOverItem["requestBody"])
            assertEquals(sizeMarker, streamOverItem["responseBody"])
            assertEquals(sizeMarker, callbackObserved.single().requestBody)
            assertEquals(sizeMarker, callbackObserved.single().responseBody)

            // 3. Declared Content-Length > 1,000,000 skips request pre-read and skips response byte copying.
            r.clearRecorded()
            callbackObserved.clear()
            val declaredReqBytes = ByteArray(1_000_001) { 'a'.code.toByte() }
            val declaredRespBytes = ByteArray(5_000_000) { 'b'.code.toByte() }
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(Buffer().write(declaredRespBytes)),
            )
            val declaredReqBody = CountingRequestBody(declaredReqBytes, "application/json".toMediaType())
            val copierCalls = AtomicInteger(0)

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                val request = Request.Builder().url(r.server.url("/declared-5mb")).post(declaredReqBody).build()
                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(5_000_000L, response.body!!.contentLength())
                    assertEquals(5_000_000, response.body!!.bytes().size)
                }
            }

            assertEquals(1, declaredReqBody.writeToCount.get(), "Declared >1MB request body must not be pre-read")
            assertEquals(0, copierCalls.get(), "Declared >1MB response body must not copy bytes")
            assertEquals(1_000_001L, takeRecordedRequest(r.server).bodySize)
            val declaredOverItem = r.items().single()
            assertEquals(sizeMarker, declaredOverItem["requestBody"])
            assertEquals(sizeMarker, declaredOverItem["responseBody"])
            assertEquals(sizeMarker, callbackObserved.single().requestBody)
            assertEquals(sizeMarker, callbackObserved.single().responseBody)
        }
    }

    @Test
    fun `streams chunked response without read-ahead omits partial responseBody on early close and handles redirects`() =
        withBodyRecording(maskCallback = PostHogMaskCapturedNetworkRequest { it }) { r ->
            // 1. Multi-part chunked JSON response read to EOF: first chunk readable before second chunk arrives.
            val allowSecondChunk = CountDownLatch(1)
            val start = r.clock.millis
            withChunkedStreamingServer(
                contentType = "application/json",
                firstChunk = """{"ok":""",
                secondChunk = "true}",
                allowSecondChunk = allowSecondChunk,
                onFirstChunkFlushed = { r.clock.millis = start + 100 },
                onSecondChunkReleased = { r.clock.millis = start + 350 },
            ) { streamUrl ->
                r.withClient { client ->
                    client.newCall(Request.Builder().url(streamUrl).build()).execute().use { response ->
                        assertEquals(200, response.code)
                        val source = response.body!!.source()
                        val firstPart = source.readUtf8(6L)
                        assertEquals("""{"ok":""", firstPart)
                        assertTrue(r.items().isEmpty())

                        allowSecondChunk.countDown()
                        val rest = source.readUtf8()
                        assertEquals("true}", rest)
                    }
                }

                val item = r.items().single()
                assertEquals(streamUrl.toString(), item["name"])
                assertEquals(200, item["responseStatus"])
                assertEquals(350L, item.long("duration"))
                assertEquals("""{"ok":true}""", item["responseBody"])
                assertFalse(item.containsKey("transferSize"))
            }

            // 2. Multi-part chunked JSON response closed early after first chunk omits responseBody and transferSize,
            //    while preserving requestBody, URL, method, status, and duration.
            r.clearRecorded()
            val blockedSecondChunk = CountDownLatch(1)
            val earlyStart = r.clock.millis
            try {
                withChunkedStreamingServer(
                    contentType = "application/json",
                    firstChunk = """{"items":[1,""",
                    secondChunk = "2,3]}",
                    allowSecondChunk = blockedSecondChunk,
                    onFirstChunkFlushed = { r.clock.millis = earlyStart + 80 },
                ) { streamUrl ->
                    r.withClient { client ->
                        val postReq =
                            Request.Builder()
                                .url(streamUrl)
                                .post("""{"query":"items"}""".toRequestBody("application/json".toMediaType()))
                                .build()
                        val call = client.newCall(postReq)
                        val response = call.execute()
                        assertEquals("""{"items":[1,""", response.body!!.source().readUtf8(12L))
                        assertTrue(r.items().isEmpty())

                        r.clock.millis = earlyStart + 200
                        call.cancel()
                        response.close()
                    }

                    val earlyItem = r.items().single()
                    assertEquals(streamUrl.toString(), earlyItem["name"])
                    assertEquals("POST", earlyItem["method"])
                    assertEquals(200, earlyItem["responseStatus"])
                    assertEquals(200L, earlyItem.long("duration"))
                    assertEquals("""{"query":"items"}""", earlyItem["requestBody"])
                    assertFalse(earlyItem.containsKey("responseBody"))
                    assertFalse(earlyItem.containsKey("transferSize"))
                }
            } finally {
                blockedSecondChunk.countDown()
            }

            // 3. Bodyless 204 and zero-length 200 emit immediately at headers with no responseBody even if unread.
            r.clearRecorded()
            r.server.enqueue(MockResponse().setResponseCode(204))
            r.server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "0"))
            r.withClient { client ->
                val resp204 = client.newCall(r.get("/no-content")).execute()
                val respZero = client.newCall(r.get("/zero-length")).execute()
                try {
                    assertEquals(2, r.items().size)
                    r.items().forEach { item ->
                        assertFalse(item.containsKey("requestBody"))
                        assertFalse(item.containsKey("responseBody"))
                    }
                } finally {
                    resp204.close()
                    respZero.close()
                }
            }

            // 4. Error status (500 JSON) and followed redirect (302 -> 200 JSON) record final response body.
            r.clearRecorded()
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(500)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"error":"boom"}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", r.server.url("/final").toString())
                    .setBody("redirecting"),
            )
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"final":true}"""),
            )
            r.withClient { client ->
                assertEquals(500, client.fetch(r.get("/err-json")))
                assertEquals(200, client.fetch(r.get("/start-redirect")))
            }
            val items = r.items()
            assertEquals(2, items.size)
            assertEquals(500, items[0]["responseStatus"])
            assertEquals("""{"error":"boom"}""", items[0]["responseBody"])
            assertEquals(r.server.url("/start-redirect").toString(), items[1]["name"])
            assertEquals(200, items[1]["responseStatus"])
            assertEquals("""{"final":true}""", items[1]["responseBody"])
        }

    @Test
    fun `default scrubber redacts secrets cards and ssns including on failed requests while maskCapturedNetworkRequest replaces it`() {
        // 1. Default scrubber active (maskCapturedNetworkRequest == null).
        withBodyRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"AccessToken":"raw-server-token"}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"ssn":"123-45-6789"}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"optionId":"a2086e30-2564-40d2-b260-074641cd3b89"}"""),
            )

            r.withClient { client ->
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/login"))
                            .post("""{"PassWord":"raw-user-pw"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/checkout"))
                            .post("""{"card":"4242 4242 4242 4242"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/safe"))
                            .post("""{"createdAt":1760000000008}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )

                r.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                assertFailsWith<IOException> {
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/drop-after-write"))
                            .post("""{"password":"failed-call-secret"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    )
                }

                val deadUrl = r.server.url("/down").newBuilder().port(closedPort()).build()
                assertFailsWith<IOException> {
                    client.fetch(
                        Request.Builder()
                            .url(deadUrl)
                            .post("""{"password":"never-written-secret"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    )
                }
            }

            val items = r.items()
            assertEquals(5, items.size)

            assertEquals("[SessionRecording] Request body redacted as might contain: password", items[0]["requestBody"])
            assertEquals("[SessionRecording] Response body redacted as might contain: token", items[0]["responseBody"])

            assertEquals("[SessionRecording] Request body redacted", items[1]["requestBody"])
            assertEquals("[SessionRecording] Response body redacted", items[1]["responseBody"])

            assertEquals("""{"createdAt":1760000000008}""", items[2]["requestBody"])
            assertEquals("""{"optionId":"a2086e30-2564-40d2-b260-074641cd3b89"}""", items[2]["responseBody"])

            assertEquals("[SessionRecording] Request body redacted as might contain: password", items[3]["requestBody"])
            assertFalse(items[3].containsKey("responseBody"))
            assertFalse(items[3].containsKey("responseStatus"))

            assertFalse(items[4].containsKey("requestBody"))
            assertFalse(items[4].containsKey("responseBody"))
            assertFalse(items[4].containsKey("responseStatus"))

            val serialized = r.recorded()
            assertFalse("raw-user-pw" in serialized)
            assertFalse("raw-server-token" in serialized)
            assertFalse("4242 4242 4242 4242" in serialized)
            assertFalse("123-45-6789" in serialized)
            assertFalse("failed-call-secret" in serialized)
            assertFalse("never-written-secret" in serialized)
        }

        // 2. With maskCapturedNetworkRequest: callback receives unscrubbed bodies and replaces default scrubber.
        val observedInputs = java.util.Collections.synchronizedList(mutableListOf<Pair<String?, String?>>())
        withBodyRecording(
            maskCallback =
                PostHogMaskCapturedNetworkRequest { captured ->
                    observedInputs.add(captured.requestBody to captured.responseBody)
                    captured.cloneForTest(
                        requestBody = captured.requestBody?.replace(""","password":"secret"""", ""),
                        responseBody = captured.responseBody?.replace(""","password":"secret"""", ""),
                    )
                },
        ) { r ->
            val rawPayload = """{"author":"Ada","password":"secret"}"""
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(rawPayload),
            )

            r.withClient { client ->
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/authors"))
                            .post(rawPayload.toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
            }

            val item = r.items().single()
            assertEquals(listOf(rawPayload to rawPayload), observedInputs.toList())
            assertEquals("""{"author":"Ada"}""", item["requestBody"])
            assertEquals("""{"author":"Ada"}""", item["responseBody"])
            assertFalse("secret" in r.recorded())
        }
    }

    @Test
    fun `isolates throwing responseBodyChunkCopier without breaking caller reads and records subsequent requests normally`() =
        withBodyRecording(maskCallback = PostHogMaskCapturedNetworkRequest { it }) { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"first":"complete-for-app"}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"second":"recorded-for-replay"}"""),
            )

            var interceptorRef: PostHogOkHttpInterceptor? = null
            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptorRef = interceptor
                    interceptor.responseBodyChunkCopier = { _, _, _, _ ->
                        throw IllegalStateException("simulated chunk copy failure")
                    }
                },
            ) { client ->
                val req1 =
                    Request.Builder()
                        .url(r.server.url("/first"))
                        .post("""{"step":1}""".toRequestBody("application/json".toMediaType()))
                        .build()
                client.newCall(req1).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("""{"first":"complete-for-app"}""", response.body!!.string())
                }

                interceptorRef!!.responseBodyChunkCopier = null

                val req2 =
                    Request.Builder()
                        .url(r.server.url("/second"))
                        .post("""{"step":2}""".toRequestBody("application/json".toMediaType()))
                        .build()
                client.newCall(req2).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("""{"second":"recorded-for-replay"}""", response.body!!.string())
                }
            }

            val items = r.items()
            assertEquals(2, items.size)
            assertEquals(r.server.url("/first").toString(), items[0]["name"])
            assertEquals(200, items[0]["responseStatus"])
            assertEquals("""{"step":1}""", items[0]["requestBody"])
            assertFalse(items[0].containsKey("responseBody"))

            assertEquals(r.server.url("/second").toString(), items[1]["name"])
            assertEquals(200, items[1]["responseStatus"])
            assertEquals("""{"step":2}""", items[1]["requestBody"])
            assertEquals("""{"second":"recorded-for-replay"}""", items[1]["responseBody"])
        }

    @Test
    fun `reloading remote config with recordBody false mid-flight drops both pre-captured requestBody and responseBody`() {
        val configServer = MockWebServer().apply { start() }
        val callbackObserved = java.util.Collections.synchronizedList(mutableListOf<PostHogCapturedNetworkRequest>())
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":false}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                    maskCapturedNetworkRequestProvider = {
                        PostHogMaskCapturedNetworkRequest { captured ->
                            callbackObserved.add(captured.cloneForTest())
                            captured
                        }
                    }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())

                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"streamed":"response"}"""),
                    )

                    val reqBody = CountingRequestBody("""{"preCaptured":"request"}""", "application/json".toMediaType())
                    r.withClient { client ->
                        val request =
                            Request.Builder()
                                .url(appServer.url("/mid-flight-body"))
                                .header("Content-Type", "application/json")
                                .post(reqBody)
                                .build()
                        client.newCall(request).execute().use { response ->
                            assertEquals(1, reqBody.writeToCount.get(), "Request body must be captured passively in a single write")
                            assertTrue(response.body is PostHogNetworkTimingResponseBody)
                            assertTrue(r.items().isEmpty())

                            val loaded = CountDownLatch(1)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = { loaded.countDown() },
                            )
                            assertTrue(loaded.await(5, TimeUnit.SECONDS))
                            assertFalse(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())
                            assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkHeadersEnabled())
                            assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())

                            assertEquals("""{"streamed":"response"}""", response.body?.string())
                        }
                    }

                    val item = r.items().single()
                    assertEquals(appServer.url("/mid-flight-body").toString(), item["name"])
                    assertEquals(200, item["responseStatus"])
                    assertTrue(item.containsKey("requestHeaders"))
                    assertTrue(item.containsKey("responseHeaders"))
                    assertFalse(item.containsKey("requestBody"))
                    assertFalse(item.containsKey("responseBody"))

                    val observed = callbackObserved.single()
                    assertNull(observed.requestBody)
                    assertNull(observed.responseBody)
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `mobile sensitive headers redact location appcheck and jwt without over-redacting location variants`() =
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true)),
                )
                captureNetworkHeadersProvider = { true }
            },
        ) { r ->
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "myapp://callback?code=abc#access_token=xyz")
                    .setHeader("Content-Location", "/v1/item")
                    .setHeader("X-Geo-Location", "EU")
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"redirect":true}"""),
            )

            r.withClient(followRedirects = false) { client ->
                val request =
                    Request.Builder()
                        .url(r.server.url("/oauth/start"))
                        .header("X-Firebase-AppCheck", "appcheck-tok")
                        .header("X-JWT", "jwt-val")
                        .header("X-JWT-Assertion", "assertion-val")
                        .header("X-User-Location", "home")
                        .header("Content-Type", "application/json")
                        .build()
                assertEquals(302, client.fetch(request))
            }

            val item = r.items().single()
            assertEquals(302, item["responseStatus"])

            @Suppress("UNCHECKED_CAST")
            val reqHeaders = item["requestHeaders"] as Map<String, String>

            @Suppress("UNCHECKED_CAST")
            val respHeaders = item["responseHeaders"] as Map<String, String>

            assertEquals("redacted", reqHeaders["x-firebase-appcheck"])
            assertEquals("redacted", reqHeaders["x-jwt"])
            assertEquals("redacted", reqHeaders["x-jwt-assertion"])
            assertEquals("home", reqHeaders["x-user-location"])
            assertEquals("application/json", reqHeaders["content-type"])

            assertEquals("redacted", respHeaders["location"])
            assertEquals("/v1/item", respHeaders["content-location"])
            assertEquals("EU", respHeaders["x-geo-location"])

            val serialized = r.recorded()
            assertFalse("appcheck-tok" in serialized)
            assertFalse("jwt-val" in serialized)
            assertFalse("assertion-val" in serialized)
            assertFalse("myapp://callback" in serialized)
            assertFalse("access_token=xyz" in serialized)
        }

    @Test
    fun `default scrubber redacts mastercard 2-series and boundary cards and preserves deny-list and size markers`() =
        withBodyRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"pan":"2223 0031 2200 3222"}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"ssn":"123456789"}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"accepted":true}"""),
            )
            val fiveMbBytes = ByteArray(5_000_000) { 'b'.code.toByte() }
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(Buffer().write(fiveMbBytes)),
            )

            r.withClient { client ->
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/mc2"))
                            .post("""{"pan":"2223003122003222"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/card-boundary"))
                            .post("""{"note":"card1 4242 4242 4242 4242 3rd floor"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
                val authSegmentUrl = r.server.url("/v1/batch").newBuilder().host(DENIED_AUTH_SUBDOMAIN_HOST).build()
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(authSegmentUrl)
                            .post("""{"event":"Identify"}""".toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
                val largeUrl = r.server.url("/large").newBuilder().host(PRIMARY_HOST).build()
                client.newCall(Request.Builder().url(largeUrl).get().build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(5_000_000, response.body!!.bytes().size)
                }
            }

            val items = r.items()
            assertEquals(4, items.size)
            assertEquals("[SessionRecording] Request body redacted", items[0]["requestBody"])
            assertEquals("[SessionRecording] Response body redacted", items[0]["responseBody"])
            assertEquals("[SessionRecording] Request body redacted", items[1]["requestBody"])
            assertEquals("[SessionRecording] Response body redacted", items[1]["responseBody"])
            assertEquals("auth.segment.io is in deny list", items[2]["requestBody"])
            assertEquals("auth.segment.io is in deny list", items[2]["responseBody"])
            assertFalse(items[3].containsKey("requestBody"))
            assertEquals("[SessionReplay] Body too large to record (> 1000000 bytes)", items[3]["responseBody"])

            val serialized = r.recorded()
            assertFalse("2223003122003222" in serialized)
            assertFalse("2223 0031 2200 3222" in serialized)
            assertFalse("4242 4242 4242 4242" in serialized)
            assertFalse("123456789" in serialized)
        }

    @Test
    fun `protobuf connectrpc grpc content types and control-character bodies are omitted while valid json whitespace is preserved`() =
        withBodyRecording { r ->
            val protoTypesWithHello =
                listOf(
                    "application/x-protobuf",
                    "application/protobuf",
                    "application/x-google-protobuf",
                    "application/vnd.google.protobuf",
                    "application/grpc+proto",
                    "application/grpc-web",
                    "application/grpc",
                )
            val protoTypesWithSingleFieldToken =
                listOf(
                    "application/proto",
                    "application/connect+proto",
                )
            val singleFieldTokenPayload = "\n+dGhpc2lzYXJlZnJlc2h0b2tlbnZhbHVlZm9yYWRh-_Q"
            val copierCalls = AtomicInteger(0)

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                val allProtoCases =
                    protoTypesWithHello.map { it to "hello-proto" } +
                        protoTypesWithSingleFieldToken.map { it to singleFieldTokenPayload }

                allProtoCases.forEachIndexed { index, (contentType, payload) ->
                    r.clearRecorded()
                    r.server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", contentType)
                            .setBody(payload),
                    )
                    val reqBody =
                        CountingRequestBody(
                            text = payload,
                            mediaType = if (index % 2 == 0) contentType.toMediaType() else null,
                        )
                    val reqBuilder = Request.Builder().url(r.server.url("/proto-$index")).post(reqBody)
                    if (index % 2 == 1) {
                        reqBuilder.header("Content-Type", contentType)
                    }
                    client.newCall(reqBuilder.build()).execute().use { response ->
                        assertEquals(200, response.code, contentType)
                        assertEquals(payload, response.body!!.string(), contentType)
                    }
                    assertEquals(1, reqBody.writeToCount.get(), "Protobuf/gRPC '$contentType' must not be pre-read")
                    val item = r.items().single()
                    assertFalse(item.containsKey("requestBody"), contentType)
                    assertFalse(item.containsKey("responseBody"), contentType)
                }
                assertEquals(0, copierCalls.get(), "Protobuf/gRPC responses must not copy bytes")

                // Valid-UTF-8 2-field protobuf login message with no Content-Type contains U+000F, U+0012, U+0015.
                r.clearRecorded()
                val twoFieldProtoLogin =
                    byteArrayOf(0x0a, 0x0f) +
                        "ada@example.com".toByteArray(Charsets.UTF_8) +
                        byteArrayOf(0x12, 0x15) +
                        "hunter2-correct-horse".toByteArray(Charsets.UTF_8)
                r.server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(twoFieldProtoLogin)),
                )
                client.newCall(
                    Request.Builder()
                        .url(r.server.url("/untyped-proto-login"))
                        .post(twoFieldProtoLogin.toRequestBody(null))
                        .build(),
                ).execute().use { response ->
                    assertEquals(200, response.code)
                    assertContentEquals(twoFieldProtoLogin, response.body!!.bytes())
                }
                val untypedProtoItem = r.items().single()
                assertFalse(untypedProtoItem.containsKey("requestBody"))
                assertFalse(untypedProtoItem.containsKey("responseBody"))
                assertFalse("ada@example.com" in r.recorded())
                assertFalse("hunter2-correct-horse" in r.recorded())

                // RFC 8259 JSON with \r, \n, \t and non-ASCII UTF-8 is preserved.
                r.clearRecorded()
                val prettyJson = "{\r\n\t\"note\": \"caf\u00e9\"\n}"
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(prettyJson),
                )
                assertEquals(
                    200,
                    client.fetch(
                        Request.Builder()
                            .url(r.server.url("/pretty-json"))
                            .post(prettyJson.toRequestBody("application/json".toMediaType()))
                            .build(),
                    ),
                )
                val jsonItem = r.items().single()
                assertEquals(prettyJson, jsonItem["requestBody"])
                assertEquals(prettyJson, jsonItem["responseBody"])
            }
        }

    @Test
    fun `zero-length bodies are omitted before host deny list and step 2 and 3 markers survive early response close`() =
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)

            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                r.server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setHeader("Content-Length", "0"),
                )
                val emptyDeniedBody = CountingRequestBody(ByteArray(0), "application/json".toMediaType())
                val deniedEmptyUrl = r.server.url("/v1/empty").newBuilder().host(DENIED_HOST).build()
                val emptyResp =
                    client.newCall(
                        Request.Builder()
                            .url(deniedEmptyUrl)
                            .header("Content-Length", "0")
                            .post(emptyDeniedBody)
                            .build(),
                    ).execute()
                try {
                    assertFalse(emptyResp.body is PostHogNetworkTimingResponseBody)
                    val emptyItem = r.items().single()
                    assertEquals(200, emptyItem["responseStatus"])
                    assertFalse(emptyItem.containsKey("requestBody"))
                    assertFalse(emptyItem.containsKey("responseBody"))
                } finally {
                    emptyResp.close()
                }
                assertEquals(1, emptyDeniedBody.writeToCount.get())

                r.clearRecorded()
                r.server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("x".repeat(20_000)),
                )
                val deniedStreamUrl = r.server.url("/v1/stream").newBuilder().host(DENIED_HOST).build()
                val deniedCall = client.newCall(Request.Builder().url(deniedStreamUrl).get().build())
                val deniedResp = deniedCall.execute()
                assertEquals(10L, deniedResp.body!!.source().read(Buffer(), 10L))
                deniedCall.cancel()
                deniedResp.close()

                val deniedEarlyItem = r.items().single()
                assertEquals(200, deniedEarlyItem["responseStatus"])
                assertFalse(deniedEarlyItem.containsKey("transferSize"))
                assertEquals("api.segment.io is in deny list", deniedEarlyItem["responseBody"])

                r.clearRecorded()
                r.server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("y".repeat(1_200_000)),
                )
                val largeEarlyUrl = r.server.url("/v1/large-early").newBuilder().host(PRIMARY_HOST).build()
                val largeCall = client.newCall(Request.Builder().url(largeEarlyUrl).get().build())
                val largeResp = largeCall.execute()
                assertEquals(10L, largeResp.body!!.source().read(Buffer(), 10L))
                largeCall.cancel()
                largeResp.close()

                val largeEarlyItem = r.items().single()
                assertEquals(200, largeEarlyItem["responseStatus"])
                assertFalse(largeEarlyItem.containsKey("transferSize"))
                assertEquals("[SessionReplay] Body too large to record (> 1000000 bytes)", largeEarlyItem["responseBody"])
            }

            assertEquals(0, copierCalls.get())
        }

    @Test
    fun `transparently decompressed response with compressed Content-Length waits for EOF and stream error omits partial body`() =
        withBodyRecording { r ->
            // 1. Transparently decompressed response declaring compressed Content-Length: 67 delivering 86 + 20 decompressed bytes.
            val chunk1 = """{"items":["${"a".repeat(72)}"],"""
            val chunk2 = """"password":"secret"}"""
            assertEquals(86, chunk1.toByteArray(Charsets.UTF_8).size)
            assertEquals(20, chunk2.toByteArray(Charsets.UTF_8).size)
            val allowChunk2 = CountDownLatch(1)

            val fakeTransparentDecompressor =
                Interceptor { chain ->
                    val req = chain.request()
                    val networkResp =
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .header("Content-Encoding", "gzip")
                            .header("Content-Length", "67")
                            .build()
                    val streamSource =
                        object : Source {
                            private var stage = 0

                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                return when (stage) {
                                    0 -> {
                                        stage = 1
                                        val bytes = chunk1.toByteArray(Charsets.UTF_8)
                                        sink.write(bytes)
                                        bytes.size.toLong()
                                    }
                                    1 -> {
                                        assertTrue(allowChunk2.await(5, TimeUnit.SECONDS))
                                        stage = 2
                                        val bytes = chunk2.toByteArray(Charsets.UTF_8)
                                        sink.write(bytes)
                                        bytes.size.toLong()
                                    }
                                    else -> -1L
                                }
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() = Unit
                        }.buffer()
                    val decompressedBody =
                        object : ResponseBody() {
                            override fun contentType(): MediaType = "application/json".toMediaType()

                            override fun contentLength(): Long = 67L

                            override fun source(): BufferedSource = streamSource
                        }
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .networkResponse(networkResp)
                        .header("Content-Type", "application/json")
                        .header("Content-Length", "67")
                        .body(decompressedBody)
                        .build()
                }

            try {
                r.withClient(inner = fakeTransparentDecompressor) { client ->
                    client.newCall(r.get("/decompressed")).execute().use { response ->
                        val source = response.body!!.source()
                        assertEquals(chunk1, source.readUtf8(86L))
                        assertTrue(r.items().isEmpty())

                        allowChunk2.countDown()
                        assertEquals(chunk2, source.readUtf8())
                    }
                }
            } finally {
                allowChunk2.countDown()
            }

            val decompressedItem = r.items().single()
            assertEquals(200, decompressedItem["responseStatus"])
            assertEquals(
                "[SessionRecording] Response body redacted as might contain: password",
                decompressedItem["responseBody"],
            )
            assertFalse("secret" in r.recorded())

            // 2. Underlying response-stream IOException after first chunk reaches app unchanged and omits partial body.
            r.clearRecorded()
            val streamError = IOException("connection reset mid-json")
            val failingMidJsonTransport =
                Interceptor { chain ->
                    val source =
                        object : Source {
                            private var firstDelivered = false

                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                if (!firstDelivered) {
                                    firstDelivered = true
                                    val firstBytes = """{"partial":""".toByteArray(Charsets.UTF_8)
                                    sink.write(firstBytes)
                                    return firstBytes.size.toLong()
                                }
                                throw streamError
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() = Unit
                        }.buffer()
                    val body =
                        object : ResponseBody() {
                            override fun contentType(): MediaType = "application/json".toMediaType()

                            override fun contentLength(): Long = 128L

                            override fun source(): BufferedSource = source
                        }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body(body)
                        .build()
                }

            r.withClient(inner = failingMidJsonTransport) { client ->
                client.newCall(r.get("/stream-drop")).execute().use { response ->
                    val thrown = assertFailsWith<IOException> { response.body!!.string() }
                    assertSame(streamError, thrown)
                }
            }

            val dropItem = r.items().single()
            assertEquals(200, dropItem["responseStatus"])
            assertFalse(dropItem.containsKey("transferSize"))
            assertFalse(dropItem.containsKey("responseBody"))
            assertFalse("partial" in r.recorded())
        }

    @Test
    fun `request started while replay is explicitly stopped is dropped without reading bodies even if replay restarts`() =
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
            },
        ) { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"ok":true}"""),
            )
            r.postHog.stopSessionReplay()
            assertFalse(r.postHog.isSessionReplayActive())

            val reqBody = CountingRequestBody("""{"secret":"stopped-req"}""", "application/json".toMediaType())
            val copierCalls = AtomicInteger(0)
            val restartDuringProceed =
                Interceptor { chain ->
                    r.postHog.startSessionReplay()
                    assertTrue(r.postHog.isSessionReplayActive())
                    chain.proceed(chain.request())
                }

            r.withClient(
                inner = restartDuringProceed,
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                },
            ) { client ->
                val request =
                    Request.Builder()
                        .url(r.server.url("/explicitly-stopped"))
                        .header("Content-Type", "application/json")
                        .post(reqBody)
                        .build()
                client.newCall(request).execute().use { response ->
                    assertFalse(response.body is PostHogNetworkTimingResponseBody)
                    assertEquals("""{"ok":true}""", response.body!!.string())
                }
            }

            assertEquals(1, reqBody.writeToCount.get())
            assertEquals(0, copierCalls.get())
            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `request started before initial replay activation omits headers and bodies without reading bodies when replay activates`() {
        withServer { server ->
            val executors = TestExecutors()
            val clock = SettableDateProvider()
            val replay = PostHogSessionReplayHandlerFake(false).apply { batchesReplayEvents = true }
            val callbackObserved = java.util.Collections.synchronizedList(mutableListOf<PostHogCapturedNetworkRequest>())
            val preferences =
                PostHogMemoryPreferences().apply {
                    setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                    setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                }
            val config =
                PostHogConfig(PROJECT_TOKEN, "http://localhost").apply {
                    storagePrefix = tmpDir.newFolder().absolutePath
                    replayStoragePrefix = tmpDir.newFolder().absolutePath
                    cachePreferences = preferences
                    preloadFeatureFlags = false
                    dateProvider = clock
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                    maskCapturedNetworkRequestProvider = {
                        PostHogMaskCapturedNetworkRequest { captured ->
                            callbackObserved.add(captured.cloneForTest())
                            captured
                        }
                    }
                    addIntegration(replay)
                }

            @Suppress("DEPRECATION")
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
                assertFalse(postHog.isSessionReplayActive())

                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setHeader("X-Server", "s1")
                        .setBody("""{"activated":"mid-flight"}"""),
                )

                val r = Recording(postHog, replay, clock, server, executors.replay)
                val reqBody = CountingRequestBody("""{"before":"activation"}""", "application/json".toMediaType())
                val copierCalls = AtomicInteger(0)
                val activateDuringProceed =
                    Interceptor { chain ->
                        postHog.startSessionReplay()
                        assertTrue(postHog.isSessionReplayActive())
                        chain.proceed(chain.request())
                    }

                r.withClient(
                    inner = activateDuringProceed,
                    interceptorConfigure = { interceptor ->
                        interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                            copierCalls.incrementAndGet()
                            source.copyTo(target, offset, byteCount)
                        }
                    },
                ) { client ->
                    val request =
                        Request.Builder()
                            .url(server.url("/pre-activation"))
                            .header("Content-Type", "application/json")
                            .header("X-Client", "c1")
                            .post(reqBody)
                            .build()
                    assertEquals(200, client.fetch(request))
                }

                assertEquals(1, reqBody.writeToCount.get(), "Request body must not be pre-read before replay activates")
                assertEquals(0, copierCalls.get(), "Response body must not be copied when replay was inactive at start")

                val item = r.items().single()
                assertEquals(server.url("/pre-activation").toString(), item["name"])
                assertEquals("POST", item["method"])
                assertEquals(200, item["responseStatus"])
                assertFalse(item.containsKey("requestHeaders"))
                assertFalse(item.containsKey("responseHeaders"))
                assertFalse(item.containsKey("requestBody"))
                assertFalse(item.containsKey("responseBody"))

                val observed = callbackObserved.single()
                assertNull(observed.requestHeaders)
                assertNull(observed.responseHeaders)
                assertNull(observed.requestBody)
                assertNull(observed.responseBody)
            } finally {
                postHog.close()
                executors.shutdown()
            }
        }
    }

    @Test
    fun `stopping replay mid-stream discards partial body copy stops copying and drops record even if replay restarts`() =
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
            },
        ) { r ->
            val allowSecondChunk = CountDownLatch(1)
            val copierCalls = AtomicInteger(0)

            withChunkedStreamingServer(
                contentType = "application/json",
                firstChunk = """{"part":1,""",
                secondChunk = """"part":2}""",
                allowSecondChunk = allowSecondChunk,
            ) { streamUrl ->
                r.withClient(
                    interceptorConfigure = { interceptor ->
                        interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                            copierCalls.incrementAndGet()
                            source.copyTo(target, offset, byteCount)
                        }
                    },
                ) { client ->
                    client.newCall(Request.Builder().url(streamUrl).build()).execute().use { response ->
                        val source = response.body!!.source()
                        assertEquals("""{"part":1,""", source.readUtf8(10L))
                        assertEquals(1, copierCalls.get())

                        r.postHog.stopSessionReplay()
                        assertFalse(r.postHog.isSessionReplayActive())
                        r.postHog.startSessionReplay()
                        assertTrue(r.postHog.isSessionReplayActive())

                        allowSecondChunk.countDown()
                        assertEquals(""""part":2}""", source.readUtf8())
                    }
                }
            }

            assertEquals(1, copierCalls.get(), "Must stop copying chunks after replay stopped mid-stream")
            assertTrue(r.items().isEmpty())
        }

    @Test
    fun `disabling active replay via remote config mid-stream discards partial body copy and drops record even if re-enabled`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":false
                    }""",
                ),
            )
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":true}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                val deliveredLatch = AtomicReference<CountDownLatch>()
                r.replay.onRemoteConfigDelivered = {
                    if (config.remoteConfigHolder!!.isSessionReplayFlagActive()) {
                        r.replay.start(true)
                    } else {
                        r.replay.stop()
                    }
                    deliveredLatch.get()?.countDown()
                }

                val allowSecondChunk = CountDownLatch(1)
                val copierCalls = AtomicInteger(0)
                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"after":"re-enable"}"""),
                    )

                    r.withClient(
                        interceptorConfigure = { interceptor ->
                            interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                                copierCalls.incrementAndGet()
                                source.copyTo(target, offset, byteCount)
                            }
                        },
                    ) { client ->
                        withChunkedStreamingServer(
                            contentType = "application/json",
                            firstChunk = """{"part":1,""",
                            secondChunk = """"part":2}""",
                            allowSecondChunk = allowSecondChunk,
                        ) { streamUrl ->
                            client.newCall(
                                Request.Builder()
                                    .url(streamUrl)
                                    .header("X-Req", "a")
                                    .build(),
                            ).execute().use { response ->
                                val source = response.body!!.source()
                                assertEquals("""{"part":1,""", source.readUtf8(10L))
                                assertEquals(1, copierCalls.get())

                                val disabledLatch = CountDownLatch(1)
                                deliveredLatch.set(disabledLatch)
                                config.remoteConfigHolder!!.loadRemoteConfig(
                                    distinctId = r.postHog.distinctId(),
                                    anonymousId = null,
                                    groups = null,
                                    internalOnFeatureFlags = {},
                                )
                                assertTrue(disabledLatch.await(5, TimeUnit.SECONDS))
                                assertFalse(r.postHog.isSessionReplayActive())

                                val reEnabledLatch = CountDownLatch(1)
                                deliveredLatch.set(reEnabledLatch)
                                config.remoteConfigHolder!!.loadRemoteConfig(
                                    distinctId = r.postHog.distinctId(),
                                    anonymousId = null,
                                    groups = null,
                                    internalOnFeatureFlags = {},
                                )
                                assertTrue(reEnabledLatch.await(5, TimeUnit.SECONDS))
                                assertTrue(r.postHog.isSessionReplayActive())

                                allowSecondChunk.countDown()
                                assertEquals(""""part":2}""", source.readUtf8())
                            }
                        }

                        assertEquals(1, copierCalls.get(), "Chunk 2 must not be copied after mid-stream remote disable")
                        assertTrue(r.items().isEmpty())

                        val reqB =
                            Request.Builder()
                                .url(appServer.url("/after-remote-enable"))
                                .header("Content-Type", "application/json")
                                .header("X-Req", "b")
                                .post("""{"req":"b"}""".toRequestBody("application/json".toMediaType()))
                                .build()
                        assertEquals(200, client.fetch(reqB))
                    }

                    val itemB = r.items().single()
                    assertEquals(appServer.url("/after-remote-enable").toString(), itemB["name"])

                    @Suppress("UNCHECKED_CAST")
                    val reqHeadersB = itemB["requestHeaders"] as Map<String, String>
                    assertEquals("b", reqHeadersB["x-req"])
                    assertEquals("""{"req":"b"}""", itemB["requestBody"])
                    assertEquals("""{"after":"re-enable"}""", itemB["responseBody"])
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `slow maskCapturedNetworkRequest runs off HTTP path and re-checks payload and replay gates on return`() {
        val configServer = MockWebServer().apply { start() }
        val enteredGate1 = CountDownLatch(1)
        val releaseGate1 = CountDownLatch(1)
        val enteredGate2 = CountDownLatch(1)
        val releaseGate2 = CountDownLatch(1)
        val enteredGate3 = CountDownLatch(1)
        val releaseGate3 = CountDownLatch(1)
        val enteredGate4 = CountDownLatch(1)
        val releaseGate4 = CountDownLatch(1)
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":false}}
                    }""",
                ),
            )
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":true}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                    maskCapturedNetworkRequestProvider = {
                        PostHogMaskCapturedNetworkRequest { captured ->
                            when {
                                captured.url.endsWith("/slow-ok") -> {
                                    enteredGate1.countDown()
                                    assertTrue(releaseGate1.await(5, TimeUnit.SECONDS))
                                }
                                captured.url.endsWith("/slow-payload-off") -> {
                                    enteredGate2.countDown()
                                    assertTrue(releaseGate2.await(5, TimeUnit.SECONDS))
                                }
                                captured.url.endsWith("/slow-stopped") -> {
                                    enteredGate3.countDown()
                                    assertTrue(releaseGate3.await(5, TimeUnit.SECONDS))
                                }
                                captured.url.endsWith("/slow-restarted") -> {
                                    enteredGate4.countDown()
                                    assertTrue(releaseGate4.await(5, TimeUnit.SECONDS))
                                }
                            }
                            captured
                        }
                    }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                val oneMbJson = "{\"d\":\"" + "a".repeat(1_000_000 - 8) + "\"}"
                assertEquals(1_000_000, oneMbJson.toByteArray(Charsets.UTF_8).size)

                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(oneMbJson))
                    appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"step":2}"""))
                    appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"step":3}"""))
                    appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"step":4}"""))

                    r.withClient { client ->
                        // Gate 1: read(), close(), and flush() all return while gate 1 is held; nothing delivered yet.
                        client.newCall(Request.Builder().url(appServer.url("/slow-ok")).build()).execute().use { response ->
                            assertEquals(200, response.code)
                            assertEquals(oneMbJson, response.body!!.string())
                        }
                        assertTrue(enteredGate1.await(5, TimeUnit.SECONDS))
                        r.postHog.flush()
                        assertTrue(r.itemsWithoutAwait().isEmpty())

                        releaseGate1.countDown()
                        r.postHog.flush()
                        val item1 = r.items().single()
                        assertEquals(appServer.url("/slow-ok").toString(), item1["name"])
                        assertEquals(oneMbJson, item1["responseBody"])

                        // Gate 2: remote recordBody turns false while callback is blocked on gate 2 -> responseBody stripped on return.
                        r.clearRecorded()
                        assertEquals(
                            200,
                            client.fetch(
                                Request.Builder()
                                    .url(appServer.url("/slow-payload-off"))
                                    .post("""{"req":2}""".toRequestBody("application/json".toMediaType()))
                                    .build(),
                            ),
                        )
                        assertTrue(enteredGate2.await(5, TimeUnit.SECONDS))
                        val offLoaded = CountDownLatch(1)
                        config.remoteConfigHolder!!.loadRemoteConfig(
                            distinctId = r.postHog.distinctId(),
                            anonymousId = null,
                            groups = null,
                            internalOnFeatureFlags = { offLoaded.countDown() },
                        )
                        assertTrue(offLoaded.await(5, TimeUnit.SECONDS))
                        assertFalse(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())

                        releaseGate2.countDown()
                        r.postHog.flush()
                        val item2 = r.items().single()
                        assertEquals(appServer.url("/slow-payload-off").toString(), item2["name"])
                        assertEquals(200, item2["responseStatus"])
                        assertFalse(item2.containsKey("requestBody"))
                        assertFalse(item2.containsKey("responseBody"))

                        // Re-enable remote recordBody -> Gate 3: stopSessionReplay() while gate 3 is held drops record.
                        r.clearRecorded()
                        val onLoaded = CountDownLatch(1)
                        config.remoteConfigHolder!!.loadRemoteConfig(
                            distinctId = r.postHog.distinctId(),
                            anonymousId = null,
                            groups = null,
                            internalOnFeatureFlags = { onLoaded.countDown() },
                        )
                        assertTrue(onLoaded.await(5, TimeUnit.SECONDS))
                        assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())

                        assertEquals(200, client.fetch(Request.Builder().url(appServer.url("/slow-stopped")).build()))
                        assertTrue(enteredGate3.await(5, TimeUnit.SECONDS))
                        r.postHog.stopSessionReplay()
                        releaseGate3.countDown()
                        r.postHog.flush()
                        assertTrue(r.items().isEmpty())

                        // Restart replay -> Gate 4: stopSessionReplay() then startSessionReplay() while gate 4 is held drops record.
                        r.postHog.startSessionReplay()
                        assertTrue(r.postHog.isSessionReplayActive())
                        assertEquals(200, client.fetch(Request.Builder().url(appServer.url("/slow-restarted")).build()))
                        assertTrue(enteredGate4.await(5, TimeUnit.SECONDS))
                        r.postHog.stopSessionReplay()
                        r.postHog.startSessionReplay()
                        assertTrue(r.postHog.isSessionReplayActive())
                        releaseGate4.countDown()
                        r.postHog.flush()
                        assertTrue(r.items().isEmpty())
                    }
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            releaseGate1.countDown()
            releaseGate2.countDown()
            releaseGate3.countDown()
            releaseGate4.countDown()
            configServer.shutdown()
        }
    }

    @Test
    fun `pending post-copy queue drops 33rd record past 32-record cap without blocking HTTP requests`() {
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        try {
            withBodyRecording(
                maskCallback =
                    PostHogMaskCapturedNetworkRequest { captured ->
                        if (captured.url.endsWith("/item-1")) {
                            enteredFirst.countDown()
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        }
                        captured
                    },
            ) { r ->
                repeat(33) { index ->
                    r.server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"index":${index + 1}}"""),
                    )
                }

                r.withClient { client ->
                    assertEquals(200, client.fetch(r.get("/item-1")))
                    assertTrue(enteredFirst.await(5, TimeUnit.SECONDS))

                    for (i in 2..33) {
                        assertEquals(200, client.fetch(r.get("/item-$i")))
                    }
                    assertTrue(r.itemsWithoutAwait().isEmpty())
                }

                releaseFirst.countDown()
                val items = r.items()
                assertEquals(32, items.size)
                assertEquals((1..32).map { r.server.url("/item-$it").toString() }, items.map { it["name"] })
                assertFalse(r.server.url("/item-33").toString() in items.map { it["name"] })
            }
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test
    fun `pending post-copy queue drops 17th 1MB record past 16000000-byte cap without blocking HTTP requests`() {
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val oneMbJson = "{\"d\":\"" + "a".repeat(1_000_000 - 8) + "\"}"
        assertEquals(1_000_000, oneMbJson.toByteArray(Charsets.UTF_8).size)
        try {
            withBodyRecording(
                maskCallback =
                    PostHogMaskCapturedNetworkRequest { captured ->
                        if (captured.url.endsWith("/large-1")) {
                            enteredFirst.countDown()
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        }
                        captured
                    },
            ) { r ->
                repeat(17) {
                    r.server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(oneMbJson),
                    )
                }

                r.withClient { client ->
                    assertEquals(200, client.fetch(r.get("/large-1")))
                    assertTrue(enteredFirst.await(5, TimeUnit.SECONDS))

                    for (i in 2..17) {
                        assertEquals(200, client.fetch(r.get("/large-$i")))
                    }
                    assertTrue(r.itemsWithoutAwait().isEmpty())
                }

                releaseFirst.countDown()
                val items = r.items()
                assertEquals(16, items.size)
                assertEquals((1..16).map { r.server.url("/large-$it").toString() }, items.map { it["name"] })
                assertTrue(items.all { (it["responseBody"] as? String)?.length == 1_000_000 })
                assertFalse(r.server.url("/large-17").toString() in items.map { it["name"] })
            }
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test
    fun `request completed in sessionA stays attributed to sessionA after rotation during slow callback`() {
        val capturedSnapshots = Collections.synchronizedList(mutableListOf<PostHogEvent>())
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val sessionA = UUID.randomUUID()
        val sessionB = UUID.randomUUID()
        val executors = TestExecutors()
        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = false }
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
            PostHogConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                replayStoragePrefix = tmpDir.newFolder().absolutePath
                cachePreferences = prefs
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                sessionReplay = true
                addIntegration(replay)
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackEntered.countDown()
                        assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                        req
                    }
                }
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        if (event.event == "\$snapshot") {
                            capturedSnapshots.add(event)
                        }
                        event
                    },
                )
            }
        val sut =
            PostHog.withInternal(
                config,
                executors.queue,
                executors.replay,
                executors.featureFlags,
                executors.cachedEvents,
                reloadFeatureFlags = false,
            )
        PostHogSessionManager.setSessionId(sessionA)
        val server = MockWebServer().apply { start() }
        val client =
            OkHttpClient.Builder()
                .dns(LOOPBACK_DNS)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = sut))
                .build()
        try {
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val req = Request.Builder().url(server.url("/items").newBuilder().host(PRIMARY_HOST).build()).build()
            client.newCall(req).execute().use { resp ->
                assertEquals("""{"ok":true}""", resp.body?.string())
            }

            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            config.replayNetworkState.beginSessionRotation()
            PostHogSessionManager.setSessionId(sessionB)
            config.replayNetworkState.completeSessionRotation(resumed = true)

            releaseCallback.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))
            executors.queue.awaitExecution()
            executors.replay.awaitExecution()

            assertEquals(1, capturedSnapshots.size)
            assertEquals(sessionA.toString(), capturedSnapshots.single().properties?.get("\$session_id"))
        } finally {
            releaseCallback.countDown()
            client.shutdown()
            server.shutdown()
            sut.close()
            executors.shutdown()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `stream-backed RequestBody without isOneShot override reaches server intact when body capture is enabled`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val stream = ByteArrayInputStream("hello-upload".toByteArray(Charsets.UTF_8))
            val streamBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "text/plain".toMediaType()

                    override fun writeTo(sink: BufferedSink) {
                        stream.source().use { src -> sink.writeAll(src) }
                    }
                }
            r.withClient { client ->
                val req = Request.Builder().url(r.server.url("/upload")).post(streamBody).build()
                assertEquals(200, client.fetch(req))
            }

            assertEquals("hello-upload", r.server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            val item = r.items().single()
            assertEquals("hello-upload", item["requestBody"])
        }
    }

    @Test
    fun `MultipartBody with explicit isOneShot part reaches server intact when body capture is enabled`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val stream = ByteArrayInputStream("csv,row,1\ncsv,row,2".toByteArray(Charsets.UTF_8))
            val oneShotPart =
                object : RequestBody() {
                    override fun contentType(): MediaType = "text/csv".toMediaType()

                    override fun isOneShot(): Boolean = true

                    override fun writeTo(sink: BufferedSink) {
                        stream.source().use { src -> sink.writeAll(src) }
                    }
                }
            val multipart =
                MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("meta", "report")
                    .addFormDataPart("file", "data.csv", oneShotPart)
                    .build()
            assertFalse(multipart.isOneShot())

            r.withClient { client ->
                val req = Request.Builder().url(r.server.url("/multipart")).post(multipart).build()
                assertEquals(200, client.fetch(req))
            }

            val received = r.server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(received.contains("csv,row,1"), "MultipartBody lost its CSV part: $received")
            val item = r.items().single()
            assertNull(item["requestBody"])
        }
    }

    @Test
    fun `unknown-length 8MB RequestBody is written once and marked too large`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val bytesPerPass = Collections.synchronizedList(mutableListOf<Long>())
            val totalSize = 8 * 1024 * 1024L
            val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
            val streamingBody =
                object : RequestBody() {
                    override fun contentType(): MediaType = "text/plain".toMediaType()

                    override fun contentLength(): Long = -1L

                    override fun writeTo(sink: BufferedSink) {
                        var written = 0L
                        while (written < totalSize) {
                            sink.write(chunk)
                            written += chunk.size
                        }
                        bytesPerPass.add(written)
                    }
                }

            r.withClient { client ->
                val req = Request.Builder().url(r.server.url("/big")).post(streamingBody).build()
                assertEquals(200, client.fetch(req))
            }

            val item = r.items().single()
            assertEquals("[SessionReplay] Body too large to record (> 1000000 bytes)", item["requestBody"])
            assertEquals(listOf(totalSize), bytesPerPass.toList())
        }
    }

    @Test
    fun `maskCapturedNetworkRequest is not called when replay stops while queued`() {
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondCallbackCalls = AtomicInteger(0)
        try {
            withBodyRecording(
                maskCallback =
                    PostHogMaskCapturedNetworkRequest { captured ->
                        if (captured.url.endsWith("/first")) {
                            enteredFirst.countDown()
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        } else if (captured.url.endsWith("/second")) {
                            secondCallbackCalls.incrementAndGet()
                        }
                        captured
                    },
            ) { r ->
                r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("one"))
                r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("two"))

                r.withClient { client ->
                    assertEquals(200, client.fetch(r.get("/first")))
                    assertTrue(enteredFirst.await(5, TimeUnit.SECONDS))
                    assertEquals(200, client.fetch(r.get("/second")))
                }

                // Stop replay while /second is still waiting in the serial capture queue.
                r.postHog.stopSessionReplay()
                releaseFirst.countDown()
                r.awaitIdle()

                assertEquals(0, secondCallbackCalls.get())
                assertTrue(r.itemsWithoutAwait().isEmpty())
            }
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test
    fun `transparently decompressed response does not complete early when first chunk equals compressed Content-Length`() {
        val chunk1 = "hello-".toByteArray(Charsets.UTF_8)
        val chunk2 = "world-decompressed".toByteArray(Charsets.UTF_8)
        val fullBody = String(chunk1 + chunk2, Charsets.UTF_8)
        withBodyRecording { r ->
            val networkResponseInterceptor =
                Interceptor {
                    var step = 0
                    val twoChunkSource =
                        object : Source {
                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                return when (step++) {
                                    0 -> {
                                        sink.write(chunk1)
                                        chunk1.size.toLong()
                                    }
                                    1 -> {
                                        sink.write(chunk2)
                                        chunk2.size.toLong()
                                    }
                                    else -> -1L
                                }
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() {}
                        }
                    val compressedNetworkResp =
                        Response.Builder()
                            .request(it.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Encoding", "gzip")
                            .header("Content-Length", chunk1.size.toString())
                            .build()
                    Response.Builder()
                        .request(it.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .networkResponse(compressedNetworkResp)
                        .header("Content-Type", "text/plain")
                        .header("Content-Length", chunk1.size.toString())
                        .body(twoChunkSource.buffer().asResponseBody("text/plain".toMediaType(), chunk1.size.toLong()))
                        .build()
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .addInterceptor(networkResponseInterceptor)
                    .build()
            try {
                client.newCall(r.get("/gzip-chunked")).execute().use { response ->
                    val source = response.body!!.source()
                    val firstRead = Buffer()
                    assertEquals(chunk1.size.toLong(), source.read(firstRead, 64))
                    // Not yet complete after reading chunk1 even though bytesRead == Content-Length!
                    assertTrue(r.itemsWithoutAwait().isEmpty())
                    val rest = source.readUtf8()
                    assertEquals(fullBody, firstRead.readUtf8() + rest)
                }
            } finally {
                client.shutdown()
            }

            val item = r.items().single()
            assertEquals(fullBody, item["responseBody"])
        }
    }

    @Test
    fun `requestHeaders include content-type from RequestBody when header is not duplicated`() {
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
            },
        ) { r ->
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":1}"""))
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":2}"""))
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":3}"""))

            r.withClient { client ->
                val req1 =
                    Request.Builder()
                        .url(r.server.url("/string-body"))
                        .post("""{"a":1}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(req1))

                val req2 =
                    Request.Builder()
                        .url(r.server.url("/bytes-body"))
                        .post("""{"b":2}""".toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(req2))

                val req3 =
                    Request.Builder()
                        .url(r.server.url("/explicit-header"))
                        .header("Content-Type", "application/vnd.custom+json")
                        .post("""{"c":3}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(req3))
            }

            val items = r.items()
            assertEquals(3, items.size)
            @Suppress("UNCHECKED_CAST")
            val headers1 = items[0]["requestHeaders"] as Map<String, String>

            @Suppress("UNCHECKED_CAST")
            val headers2 = items[1]["requestHeaders"] as Map<String, String>

            @Suppress("UNCHECKED_CAST")
            val headers3 = items[2]["requestHeaders"] as Map<String, String>

            assertEquals("application/json; charset=utf-8", headers1["content-type"])
            assertEquals("application/json", headers2["content-type"])
            assertEquals("application/vnd.custom+json", headers3["content-type"])
        }
    }

    @Test
    fun `multi-header Content-Encoding gzip then identity skips body copy`() {
        withBodyRecording { r ->
            val copierCalls = AtomicInteger(0)
            r.server.enqueue(
                MockResponse()
                    .addHeader("Content-Encoding", "gzip")
                    .addHeader("Content-Encoding", "identity")
                    .addHeader("Content-Type", "text/plain")
                    .setBody("encoded-payload-bytes"),
            )
            r.withClient(
                interceptorConfigure = { interceptor ->
                    interceptor.responseBodyChunkCopier = { src, dst, offset, count ->
                        copierCalls.incrementAndGet()
                        src.copyTo(dst, offset, count)
                    }
                },
            ) { client ->
                assertEquals(200, client.fetch(r.get("/multi-ce")))
            }

            val item = r.items().single()
            assertEquals(0, copierCalls.get())
            assertFalse(item.containsKey("responseBody"))
        }
    }

    @Test
    fun `maskCapturedNetworkRequest without local payload opts drops request spanning non-explicit stop and restart`() {
        val callbackCount = AtomicInteger(0)
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to false)),
                )
                captureNetworkHeadersProvider = { false }
                captureNetworkBodiesProvider = { false }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { req ->
                        callbackCount.incrementAndGet()
                        req
                    }
                }
            },
        ) { r ->
            r.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requestStarted.countDown()
                        assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                        return MockResponse().setBody("ok")
                    }
                }
            val config = r.postHog.getConfig<PostHogConfig>()!!
            config.replayNetworkState.resetForSetup()
            r.replay.start(true)

            val requestThread =
                Thread {
                    r.withClient { client ->
                        assertEquals(200, client.fetch(r.get("/masked-timing")))
                    }
                }
            requestThread.start()
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            r.replay.stop()
            config.replayNetworkState.onReplayDeactivated()
            r.replay.start(true)

            releaseResponse.countDown()
            requestThread.join(5_000L)
            assertTrue(r.items().isEmpty())
            assertEquals(0, callbackCount.get())
        }
    }

    @Test
    fun `trailing-dot FQDN denied host is replaced with deny list marker`() {
        val fqdnDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val client =
                OkHttpClient.Builder()
                    .dns(fqdnDns)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .build()
            try {
                val req =
                    Request.Builder()
                        .url(r.server.url("/v1/t").newBuilder().host("api.segment.io.").build())
                        .post("""{"event":"checkout"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(req))
            } finally {
                client.shutdown()
            }

            val item = r.items().single()
            assertEquals("api.segment.io is in deny list", item["requestBody"])
            assertEquals("api.segment.io is in deny list", item["responseBody"])
        }
    }

    @Test
    fun `request body wrapper releases captured raw bytes and callback after normal completion`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val rawSecret = """{"password":"super-secret-value"}"""
            val originalBody = rawSecret.toRequestBody("application/json".toMediaType())
            var capturedWireBody: RequestBody? = null
            r.withClient(
                inner =
                    Interceptor { chain ->
                        capturedWireBody = chain.request().body
                        chain.proceed(chain.request())
                    },
            ) { client ->
                val req =
                    Request.Builder()
                        .url(r.server.url("/login"))
                        .post(originalBody)
                        .build()
                val resp = client.newCall(req).execute()
                assertEquals("""{"ok":true}""", resp.body?.string())
                assertSame(originalBody, resp.request.body)
                resp.close()
            }
            val item = r.items().single()
            assertEquals("[SessionRecording] Request body redacted as might contain: password", item["requestBody"])
            assertRequestBodyWrapperCleared(capturedWireBody!!)
        }
    }

    @Test
    fun `request body wrapper releases captured raw bytes and callback after mid-request stop`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
            val rawSecret = """{"password":"secret-stopped-mid-flight"}"""
            val originalBody = rawSecret.toRequestBody("application/json".toMediaType())
            var capturedWireBody: RequestBody? = null
            r.withClient(
                inner =
                    Interceptor { chain ->
                        capturedWireBody = chain.request().body
                        val resp = chain.proceed(chain.request())
                        r.postHog.stopSessionReplay()
                        resp
                    },
            ) { client ->
                val req =
                    Request.Builder()
                        .url(r.server.url("/login-stopped"))
                        .post(originalBody)
                        .build()
                val resp = client.newCall(req).execute()
                assertEquals("""{"ok":true}""", resp.body?.string())
                assertSame(originalBody, resp.request.body)
                resp.close()
            }
            assertEquals(0, r.items().size)
            assertRequestBodyWrapperCleared(capturedWireBody!!)
        }
    }

    private fun assertRequestBodyWrapperCleared(reqBody: RequestBody) {
        val fields = reqBody.javaClass.declaredFields.associateBy { it.name }
        val bodyField = fields["capturedBodyRef"] ?: fields["capturedBody"]
        assertNotNull(bodyField, "Expected captured body field on ${reqBody.javaClass.name}")
        bodyField!!.isAccessible = true
        val rawBodyValue = bodyField.get(reqBody).let { if (it is AtomicReference<*>) it.get() else it }
        assertNull(rawBodyValue, "response.request.body still retains raw unscrubbed request body: $rawBodyValue")

        val callbackField = fields["shouldContinueCopyingRef"] ?: fields["shouldContinueCopying"]
        assertNotNull(callbackField, "Expected shouldContinueCopying field on ${reqBody.javaClass.name}")
        callbackField!!.isAccessible = true
        val callbackValue = callbackField.get(reqBody).let { if (it is AtomicReference<*>) it.get() else it }
        assertNull(callbackValue, "response.request.body still retains shouldContinueCopying reference: $callbackValue")
    }

    private class SinkClosingRequestBody(private val text: String) : RequestBody() {
        override fun contentType(): MediaType? = "application/json; charset=utf-8".toMediaType()

        override fun writeTo(sink: BufferedSink) {
            java.io.OutputStreamWriter(sink.outputStream(), Charsets.UTF_8).use { it.write(text) }
        }
    }

    private class GsonStreamingRequestBody(private val value: Map<String, Any>) : RequestBody() {
        override fun contentType(): MediaType? = "application/json; charset=UTF-8".toMediaType()

        override fun writeTo(sink: BufferedSink) {
            val gson = com.google.gson.Gson()
            val writer = java.io.OutputStreamWriter(sink.outputStream(), Charsets.UTF_8)
            val jsonWriter = gson.newJsonWriter(writer)
            gson.getAdapter(Map::class.java).write(jsonWriter, value)
            jsonWriter.close()
        }
    }

    @Test
    fun `sink-closing request body succeeds synchronously with body capture enabled`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            r.withClient { client ->
                val code = client.fetch(post(r.server.url("/upload"), SinkClosingRequestBody("""{"a":1}""")))
                val sent = r.server.takeRequest(5, TimeUnit.SECONDS)?.body?.readUtf8()
                assertEquals(200, code)
                assertEquals("""{"a":1}""", sent)
            }
            val item = r.items().single()
            assertEquals("""{"a":1}""", item["requestBody"])
        }
    }

    @Test
    fun `sink-closing Gson streaming request body succeeds on enqueue without crashing dispatcher`() {
        val uncaught = AtomicReference<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
        try {
            withBodyRecording { r ->
                r.server.enqueue(MockResponse().setBody("ok"))
                val result = AtomicReference<String>()
                val done = CountDownLatch(1)
                r.withClient { client ->
                    client.newCall(post(r.server.url("/gson"), GsonStreamingRequestBody(mapOf("a" to 1)))).enqueue(
                        object : okhttp3.Callback {
                            override fun onFailure(
                                call: okhttp3.Call,
                                e: IOException,
                            ) {
                                result.set("onFailure ${e.message}")
                                done.countDown()
                            }

                            override fun onResponse(
                                call: okhttp3.Call,
                                response: Response,
                            ) {
                                result.set("onResponse ${response.code}")
                                response.close()
                                done.countDown()
                            }
                        },
                    )
                    assertTrue(done.await(5, TimeUnit.SECONDS))
                    Thread.sleep(200)
                }
                assertEquals("onResponse 200", result.get())
                assertNull(uncaught.get())
                val item = r.items().single()
                assertEquals("""{"a":1}""", item["requestBody"])
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun `downstream interceptor still sees FormBody type when body capture is enabled`() {
        val seenBodyClass = AtomicReference<String>()
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            r.withClient(
                inner =
                    Interceptor { chain ->
                        seenBodyClass.set(chain.request().body?.javaClass?.name)
                        chain.proceed(chain.request())
                    },
            ) { client ->
                val form = okhttp3.FormBody.Builder().add("a", "1").build()
                assertEquals(200, client.fetch(post(r.server.url("/form"), form)))
            }
            assertEquals(okhttp3.FormBody::class.java.name, seenBodyClass.get())
            assertEquals("a=1", r.items().single()["requestBody"])
        }
    }

    @Test
    fun `stopping replay mid-RequestBody writeTo discards partial copy and drops record even if replay restarts`() {
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setBody("ok"))
            val chunk1 = "a".repeat(16_384)
            val chunk2 = "b".repeat(16_384)
            val chunk3 = "c".repeat(16_384)
            val body =
                object : RequestBody() {
                    override fun contentType(): MediaType? = "text/plain; charset=utf-8".toMediaType()

                    override fun writeTo(sink: BufferedSink) {
                        sink.writeUtf8(chunk1)
                        sink.flush()
                        r.postHog.stopSessionReplay()
                        assertFalse(r.postHog.isSessionReplayActive())
                        sink.writeUtf8(chunk2)
                        sink.flush()
                        r.postHog.startSessionReplay()
                        assertTrue(r.postHog.isSessionReplayActive())
                        sink.writeUtf8(chunk3)
                        sink.flush()
                    }
                }
            var capturedWireBody: RequestBody? = null
            r.withClient(
                inner =
                    Interceptor { chain ->
                        capturedWireBody = chain.request().body
                        chain.proceed(chain.request())
                    },
            ) { client ->
                val resp = client.newCall(post(r.server.url("/mid-write-stop"), body)).execute()
                assertEquals(200, resp.code)
                resp.body?.string()
                assertSame(body, resp.request.body)
                resp.close()
            }
            val serverBody = r.server.takeRequest(5, TimeUnit.SECONDS)?.body?.readUtf8()
            assertEquals(chunk1 + chunk2 + chunk3, serverBody)
            assertTrue(r.items().isEmpty())
            assertRequestBodyWrapperCleared(capturedWireBody!!)
        }
    }

    @Test
    fun `disabling remote recordBody mid-RequestBody writeTo discards partial copy even if re-enabled`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":false}}
                    }""",
                ),
            )
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":true}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                val deliveredLatch = AtomicReference<CountDownLatch>()
                r.replay.onRemoteConfigDelivered = { deliveredLatch.get()?.countDown() }

                val chunk1 = "a".repeat(16_384)
                val chunk2 = "b".repeat(16_384)
                val chunk3 = "c".repeat(16_384)
                val body =
                    object : RequestBody() {
                        override fun contentType(): MediaType? = "text/plain; charset=utf-8".toMediaType()

                        override fun writeTo(sink: BufferedSink) {
                            sink.writeUtf8(chunk1)
                            sink.flush()

                            val disabledLatch = CountDownLatch(1)
                            deliveredLatch.set(disabledLatch)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = {},
                            )
                            assertTrue(disabledLatch.await(5, TimeUnit.SECONDS))
                            assertFalse(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())

                            sink.writeUtf8(chunk2)
                            sink.flush()

                            val reEnabledLatch = CountDownLatch(1)
                            deliveredLatch.set(reEnabledLatch)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = {},
                            )
                            assertTrue(reEnabledLatch.await(5, TimeUnit.SECONDS))
                            assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())

                            sink.writeUtf8(chunk3)
                            sink.flush()
                        }
                    }

                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
                    var capturedWireBody: RequestBody? = null
                    r.withClient(
                        inner =
                            Interceptor { chain ->
                                capturedWireBody = chain.request().body
                                chain.proceed(chain.request())
                            },
                    ) { client ->
                        val resp = client.newCall(post(appServer.url("/mid-write-remote-disable"), body)).execute()
                        assertEquals(200, resp.code)
                        assertEquals("""{"ok":true}""", resp.body?.string())
                        assertSame(body, resp.request.body)
                        resp.close()
                    }
                    val serverBody = appServer.takeRequest(5, TimeUnit.SECONDS)?.body?.readUtf8()
                    assertEquals(chunk1 + chunk2 + chunk3, serverBody)
                    val item = r.items().single()
                    assertNull(item["requestBody"], "Partial request body must be discarded when recordBody turns off mid-writeTo")
                    assertRequestBodyWrapperCleared(capturedWireBody!!)
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `small-chunked response body does not pin oversized Okio segments`() {
        withBodyRecording { r ->
            val total = 500_000
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setChunkedBody("a".repeat(total), 64),
            )
            r.withClient { client ->
                client.newCall(r.get("/stream-small-chunks")).execute().use { response ->
                    val body = response.body!!
                    val stream = body.byteStream()
                    val buf = ByteArray(8192)
                    var read = 0L
                    while (read < total - 1000) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        read += n
                    }
                    val capture = body.javaClass.getDeclaredField("bodyCapture").apply { isAccessible = true }.get(body)
                    assertNotNull(capture)
                    val buffer = capture.javaClass.getDeclaredField("buffer").apply { isAccessible = true }.get(capture) as Buffer
                    val headField = Buffer::class.java.getDeclaredField("head").apply { isAccessible = true }
                    val head = headField.get(buffer)!!
                    val dataField = head.javaClass.getDeclaredField("data").apply { isAccessible = true }
                    val nextField = head.javaClass.getDeclaredField("next").apply { isAccessible = true }
                    val arrays = java.util.IdentityHashMap<Any, Boolean>()
                    var node: Any? = head
                    do {
                        arrays[dataField.get(node)] = true
                        node = nextField.get(node)
                    } while (node != null && node !== head)
                    val pinnedBytes = arrays.size * 8192L
                    assertTrue(
                        pinnedBytes <= 1_048_576L,
                        "Response capture of ${buffer.size} bytes pinned $pinnedBytes bytes of segment arrays",
                    )
                }
            }
        }
    }

    @Test
    fun `stale inactive replay read from another thread does not trigger spurious stop`() {
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
            },
        ) { r ->
            val cfg = r.postHog.getConfig<PostHogConfig>()!!
            r.replay.stop()
            cfg.replayNetworkState.onReplayDeactivated()
            val stopGenBefore = cfg.replayNetworkState.getStopGeneration()

            val readFalse = CountDownLatch(1)
            val activatedAndStartedB = CountDownLatch(1)
            val armed = AtomicBoolean(true)

            val racingPostHog =
                object : PostHogInterface by r.postHog {
                    override fun isSessionReplayActive(): Boolean {
                        val activeNow = r.postHog.isSessionReplayActive()
                        if (!activeNow && armed.compareAndSet(true, false)) {
                            readFalse.countDown()
                            assertTrue(activatedAndStartedB.await(5, TimeUnit.SECONDS))
                        }
                        return activeNow
                    }
                }

            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"req":"A"}"""))
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"req":"B"}"""))

            val clientA =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = racingPostHog))
                    .build()
            val clientB =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .build()

            try {
                val threadA = Thread { clientA.fetch(r.get("/a")) }
                threadA.start()
                assertTrue(readFalse.await(5, TimeUnit.SECONDS))

                r.replay.start(true)
                cfg.replayNetworkState.onReplayActivated()
                val reqBStarted = CountDownLatch(1)
                val releaseB = CountDownLatch(1)
                val threadB =
                    Thread {
                        clientB.newCall(r.get("/b")).execute().use { resp ->
                            reqBStarted.countDown()
                            assertTrue(releaseB.await(5, TimeUnit.SECONDS))
                            resp.body?.string()
                        }
                    }
                threadB.start()
                assertTrue(reqBStarted.await(5, TimeUnit.SECONDS))

                activatedAndStartedB.countDown()
                threadA.join(5_000L)

                val stopGenAfter = cfg.replayNetworkState.getStopGeneration()
                releaseB.countDown()
                threadB.join(5_000L)
                r.awaitIdle()

                assertEquals(stopGenBefore, stopGenAfter, "Stale false read from Thread A caused spurious replay stop")
                assertEquals(1, r.items().size, "Request B started while replay was active should not be dropped")
            } finally {
                activatedAndStartedB.countDown()
                clientA.shutdown()
                clientB.shutdown()
            }
        }
    }

    @Test
    fun `skips body capture when any Content-Type header line is binary or event-stream`() {
        withBodyRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "image/png")
                    .addHeader("Content-Type", "text/plain")
                    .setBody("hello"),
            )
            r.server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/event-stream")
                    .addHeader("Content-Type", "text/plain")
                    .setBody("data: hi\n\n"),
            )
            r.withClient { client ->
                val req1 =
                    Request.Builder()
                        .url(r.server.url("/multi-ct-req-and-resp"))
                        .addHeader("Content-Type", "image/png")
                        .addHeader("Content-Type", "text/plain")
                        .post("request-body".toRequestBody("text/plain".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(req1))

                val req2 =
                    Request.Builder()
                        .url(r.server.url("/multi-ct-sse"))
                        .addHeader("Content-Type", "text/event-stream")
                        .addHeader("Content-Type", "text/plain")
                        .post("request-body-2".toRequestBody("text/plain".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(req2))
            }
            val items = r.items()
            assertEquals(2, items.size)
            assertNull(items[0]["requestBody"])
            assertNull(items[0]["responseBody"])
            assertNull(items[1]["requestBody"])
            assertNull(items[1]["responseBody"])
        }
    }

    @Test
    fun `body capture restores MultipartBody on response request for streamed bodyless and stopped responses`() {
        withBodyRecording { r ->
            val upstreamBodies = Collections.synchronizedList(mutableListOf<RequestBody?>())
            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor { chain ->
                        val response = chain.proceed(chain.request())
                        upstreamBodies.add(response.request.body)
                        response
                    }
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .build()
            try {
                // 1. Streamed 200 response
                val streamedMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("field", "streamed")
                        .build()
                r.server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
                client.newCall(Request.Builder().url(r.server.url("/streamed")).post(streamedMultipart).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("ok", resp.body?.string())
                    assertSame(streamedMultipart, resp.request.body)
                }

                // 2. Bodyless 204 response
                val bodylessMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("field", "bodyless")
                        .build()
                r.server.enqueue(MockResponse().setResponseCode(204))
                client.newCall(Request.Builder().url(r.server.url("/bodyless")).post(bodylessMultipart).build()).execute().use { resp ->
                    assertEquals(204, resp.code)
                    assertSame(bodylessMultipart, resp.request.body)
                }

                // 3. !canRecordSafely response (replay stops before response is processed)
                val stoppedMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("field", "stopped")
                        .build()
                r.server.enqueue(MockResponse().setResponseCode(200).setBody("stopped"))
                val stoppingClient =
                    OkHttpClient.Builder()
                        .dns(LOOPBACK_DNS)
                        .addInterceptor { chain ->
                            val response = chain.proceed(chain.request())
                            upstreamBodies.add(response.request.body)
                            response
                        }
                        .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                        .addNetworkInterceptor { chain ->
                            r.replay.stop()
                            chain.proceed(chain.request())
                        }
                        .build()
                try {
                    val stoppedReq = Request.Builder().url(r.server.url("/stopped")).post(stoppedMultipart).build()
                    stoppingClient.newCall(stoppedReq).execute().use { resp ->
                        assertEquals(200, resp.code)
                        assertEquals("stopped", resp.body?.string())
                        assertSame(stoppedMultipart, resp.request.body)
                    }
                } finally {
                    stoppingClient.shutdown()
                }

                assertEquals(listOf<RequestBody?>(streamedMultipart, bodylessMultipart, stoppedMultipart), upstreamBodies)
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun `body capture restores custom RequestBody and preserves redirected response request`() {
        withBodyRecording { r ->
            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .build()
            try {
                val customBody = CountingRequestBody("hello-custom", "text/plain".toMediaType())
                r.server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
                client.newCall(Request.Builder().url(r.server.url("/custom")).post(customBody).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("ok", resp.body?.string())
                    assertSame(customBody, resp.request.body)
                }

                val redirectedMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("field", "redirect")
                        .build()
                val redirectedUrl = r.server.url("/redirected")
                r.server.enqueue(MockResponse().setResponseCode(303).addHeader("Location", redirectedUrl.toString()))
                r.server.enqueue(MockResponse().setResponseCode(200).setBody("arrived"))
                client.newCall(Request.Builder().url(r.server.url("/start")).post(redirectedMultipart).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("arrived", resp.body?.string())
                    assertEquals("/redirected", resp.request.url.encodedPath)
                    assertEquals("GET", resp.request.method)
                }
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun `enabling remote recordHeaders and recordBody mid-flight leaves in-flight request without headers or bodies`() {
        val configServer = MockWebServer().apply { start() }
        val callbackObserved = Collections.synchronizedList(mutableListOf<PostHogCapturedNetworkRequest>())
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":true}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to false)),
                    )
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                    maskCapturedNetworkRequestProvider = {
                        PostHogMaskCapturedNetworkRequest { captured ->
                            callbackObserved.add(captured)
                            captured
                        }
                    }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                assertFalse(config.remoteConfigHolder!!.isSessionRecordingNetworkHeadersEnabled())
                assertFalse(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())

                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setHeader("X-Server", "s1")
                            .setBody("""{"ok":true}"""),
                    )
                    appServer.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setHeader("X-Server", "s2")
                            .setBody("""{"after":true}"""),
                    )

                    val reqBody = CountingRequestBody("""{"mid":true}""", "application/json".toMediaType())
                    val copierCalls = AtomicInteger(0)
                    val enablePayloadsDuringProceed =
                        Interceptor { chain ->
                            if (chain.request().url.encodedPath == "/mid-enable") {
                                val loaded = CountDownLatch(1)
                                config.remoteConfigHolder!!.loadRemoteConfig(
                                    distinctId = r.postHog.distinctId(),
                                    anonymousId = null,
                                    groups = null,
                                    internalOnFeatureFlags = { loaded.countDown() },
                                )
                                assertTrue(loaded.await(5, TimeUnit.SECONDS))
                                assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkHeadersEnabled())
                                assertTrue(config.remoteConfigHolder!!.isSessionRecordingNetworkBodyEnabled())
                            }
                            chain.proceed(chain.request())
                        }

                    r.withClient(
                        inner = enablePayloadsDuringProceed,
                        interceptorConfigure = { interceptor ->
                            interceptor.responseBodyChunkCopier = { source, target, offset, byteCount ->
                                copierCalls.incrementAndGet()
                                source.copyTo(target, offset, byteCount)
                            }
                        },
                    ) { client ->
                        val firstReq =
                            Request.Builder()
                                .url(appServer.url("/mid-enable"))
                                .header("Content-Type", "application/json")
                                .header("X-Client", "c1")
                                .post(reqBody)
                                .build()
                        assertEquals(200, client.fetch(firstReq))
                        assertEquals(
                            0,
                            copierCalls.get(),
                            "Response body of in-flight request must not be copied when body capture started off",
                        )

                        val secondReq =
                            Request.Builder()
                                .url(appServer.url("/after-enable"))
                                .header("Content-Type", "application/json")
                                .header("X-Client", "c2")
                                .post("""{"second":true}""".toRequestBody("application/json".toMediaType()))
                                .build()
                        assertEquals(200, client.fetch(secondReq))
                        assertTrue(copierCalls.get() >= 1)
                    }

                    assertEquals(1, reqBody.writeToCount.get())
                    val items = r.items()
                    assertEquals(2, items.size)

                    val firstItem = items[0]
                    assertEquals(appServer.url("/mid-enable").toString(), firstItem["name"])
                    assertFalse(firstItem.containsKey("requestHeaders"))
                    assertFalse(firstItem.containsKey("responseHeaders"))
                    assertFalse(firstItem.containsKey("requestBody"))
                    assertFalse(firstItem.containsKey("responseBody"))

                    val firstObserved = callbackObserved[0]
                    assertNull(firstObserved.requestHeaders)
                    assertNull(firstObserved.responseHeaders)
                    assertNull(firstObserved.requestBody)
                    assertNull(firstObserved.responseBody)

                    val secondItem = items[1]
                    assertEquals(appServer.url("/after-enable").toString(), secondItem["name"])
                    assertTrue(secondItem.containsKey("requestHeaders"))
                    assertTrue(secondItem.containsKey("responseHeaders"))
                    assertEquals("""{"second":true}""", secondItem["requestBody"])
                    assertEquals("""{"after":true}""", secondItem["responseBody"])
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `enabling local captureNetworkHeaders or captureNetworkBodies mid-flight leaves in-flight request without headers or bodies`() {
        val localHeadersEnabled = AtomicBoolean(false)
        val localBodiesEnabled = AtomicBoolean(false)
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { localHeadersEnabled.get() }
                captureNetworkBodiesProvider = { localBodiesEnabled.get() }
            },
        ) { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("X-Server", "s1")
                    .setBody("""{"first":true}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("X-Server", "s2")
                    .setBody("""{"second":true}"""),
            )

            val enableLocallyDuringProceed =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/local-mid") {
                        localHeadersEnabled.set(true)
                        localBodiesEnabled.set(true)
                    }
                    chain.proceed(chain.request())
                }

            r.withClient(inner = enableLocallyDuringProceed) { client ->
                val firstReq =
                    Request.Builder()
                        .url(r.server.url("/local-mid"))
                        .header("X-Client", "c1")
                        .post("""{"req":1}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(firstReq))

                val secondReq =
                    Request.Builder()
                        .url(r.server.url("/local-after"))
                        .header("X-Client", "c2")
                        .post("""{"req":2}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(secondReq))
            }

            val items = r.items()
            assertEquals(2, items.size)
            assertFalse(items[0].containsKey("requestHeaders"))
            assertFalse(items[0].containsKey("responseHeaders"))
            assertFalse(items[0].containsKey("requestBody"))
            assertFalse(items[0].containsKey("responseBody"))

            assertTrue(items[1].containsKey("requestHeaders"))
            assertTrue(items[1].containsKey("responseHeaders"))
            assertEquals("""{"req":2}""", items[1]["requestBody"])
            assertEquals("""{"second":true}""", items[1]["responseBody"])
        }
    }

    @Test
    fun `enabling remote network_timing mid-flight omits headers and bodies even when payloads started true`() {
        val configServer = MockWebServer().apply { start() }
        try {
            configServer.enqueue(
                MockResponse().setBody(
                    """{
                        "capturePerformance":{"network_timing":true},
                        "sessionRecording":{"networkPayloadCapture":{"recordHeaders":true,"recordBody":true}}
                    }""",
                ),
            )
            withRecording(
                ownHost = { configServer.rootUrl() },
                configure = {
                    cachePreferences?.setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to false))
                    cachePreferences?.setValue(
                        SESSION_REPLAY,
                        mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                    )
                    captureNetworkHeadersProvider = { true }
                    captureNetworkBodiesProvider = { true }
                },
            ) { r ->
                val config = r.postHog.getConfig<PostHogConfig>()!!
                assertFalse(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())

                val appServer = MockWebServer().apply { start() }
                try {
                    appServer.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setHeader("X-Server", "s1")
                            .setBody("""{"ok":true}"""),
                    )

                    val enableTimingDuringProceed =
                        Interceptor { chain ->
                            val loaded = CountDownLatch(1)
                            config.remoteConfigHolder!!.loadRemoteConfig(
                                distinctId = r.postHog.distinctId(),
                                anonymousId = null,
                                groups = null,
                                internalOnFeatureFlags = { loaded.countDown() },
                            )
                            assertTrue(loaded.await(5, TimeUnit.SECONDS))
                            assertTrue(config.remoteConfigHolder!!.isCaptureNetworkTimingEnabled())
                            chain.proceed(chain.request())
                        }

                    r.withClient(inner = enableTimingDuringProceed) { client ->
                        val req =
                            Request.Builder()
                                .url(appServer.url("/timing-mid"))
                                .header("X-Client", "c1")
                                .post("""{"req":1}""".toRequestBody("application/json".toMediaType()))
                                .build()
                        assertEquals(200, client.fetch(req))
                    }

                    val item = r.items().single()
                    assertEquals(appServer.url("/timing-mid").toString(), item["name"])
                    assertFalse(item.containsKey("requestHeaders"))
                    assertFalse(item.containsKey("responseHeaders"))
                    assertFalse(item.containsKey("requestBody"))
                    assertFalse(item.containsKey("responseBody"))
                } finally {
                    appServer.shutdown()
                }
            }
        } finally {
            configServer.shutdown()
        }
    }

    @Test
    fun `authenticator retry unwraps original multipart body while retaining auth header and tag`() {
        withBodyRecording { r ->
            val upstreamBodies = Collections.synchronizedList(mutableListOf<RequestBody?>())
            val authAttempts = AtomicInteger(0)
            val authenticator =
                object : Authenticator {
                    override fun authenticate(
                        route: Route?,
                        response: Response,
                    ): Request? {
                        if (authAttempts.incrementAndGet() > 1) return null
                        return response.request.newBuilder()
                            .header("Authorization", "Bearer refreshed-token")
                            .build()
                    }
                }

            val client =
                OkHttpClient.Builder()
                    .authenticator(authenticator)
                    .addInterceptor { chain ->
                        val resp = chain.proceed(chain.request())
                        upstreamBodies.add(resp.request.body)
                        resp
                    }
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .build()

            try {
                val multipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("note", "hello")
                        .build()

                r.server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
                r.server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/plain")
                        .setBody("authenticated"),
                )

                val request =
                    Request.Builder()
                        .url(r.server.url("/upload"))
                        .tag(String::class.java, "upload-tag")
                        .post(multipart)
                        .build()

                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("authenticated", response.body?.string())
                    assertEquals("Bearer refreshed-token", response.request.header("Authorization"))
                    assertEquals("upload-tag", response.request.tag(String::class.java))
                    assertSame(multipart, response.request.body)
                }
                assertSame(multipart, upstreamBodies.single())
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun `307 body-preserving redirect unwraps original multipart body while retaining final URL and method`() {
        withBodyRecording { r ->
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .build()

            try {
                val multipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("part", "redirected")
                        .build()
                val targetUrl = r.server.url("/redirected-post")
                r.server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", targetUrl.toString()))
                r.server.enqueue(MockResponse().setResponseCode(200).setBody("ok-307"))

                val request =
                    Request.Builder()
                        .url(r.server.url("/start-307"))
                        .tag(String::class.java, "redirect-tag")
                        .post(multipart)
                        .build()

                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("ok-307", response.body?.string())
                    assertEquals("/redirected-post", response.request.url.encodedPath)
                    assertEquals("POST", response.request.method)
                    assertEquals("redirect-tag", response.request.tag(String::class.java))
                    assertSame(multipart, response.request.body)
                }
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun `MultipartBody with excluded part skips wrapping and omits requestBody while text multipart captures`() {
        withBodyRecording { r ->
            val downstreamBodies = mutableListOf<RequestBody?>()
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog))
                    .addInterceptor { chain ->
                        downstreamBodies.add(chain.request().body)
                        chain.proceed(chain.request())
                    }
                    .build()

            try {
                // 1. ASCII-only PDF part (would otherwise pass UTF-8 text decoding without control chars).
                val pdfMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("title", "Q4 report")
                        .addFormDataPart(
                            "file",
                            "report.pdf",
                            "%PDF-1.4\nConfidential document text\n%%EOF".toRequestBody("application/pdf".toMediaType()),
                        )
                        .build()

                // 2. Excluded application/octet-stream file part with ASCII-only bytes.
                val octetMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart(
                            "blob",
                            "raw.bin",
                            "plain-ascii-bytes".toRequestBody("application/octet-stream".toMediaType()),
                        )
                        .build()

                // 3. Nested MultipartBody containing an excluded image/* part.
                val nestedImageMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addPart(
                            MultipartBody.Builder()
                                .setType(MultipartBody.MIXED)
                                .addFormDataPart("avatar", "a.png", "ascii-png".toRequestBody("image/png".toMediaType()))
                                .build(),
                        )
                        .build()

                // 4. Part declaring non-identity Content-Encoding header.
                val gzipPartMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addPart(
                            Headers.headersOf("Content-Encoding", "gzip"),
                            "compressed-ascii".toRequestBody("text/plain".toMediaType()),
                        )
                        .build()

                // 5. Pure text/JSON multipart still captures normally.
                val textMultipart =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("meta", "ok.json", """{"ok":true}""".toRequestBody("application/json".toMediaType()))
                        .build()

                val excludedBodies =
                    listOf(
                        "/mp-pdf" to pdfMultipart,
                        "/mp-octet" to octetMultipart,
                        "/mp-nested" to nestedImageMultipart,
                        "/mp-gzip" to gzipPartMultipart,
                    )
                excludedBodies.forEach { (path, body) ->
                    r.server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
                    assertEquals(200, client.fetch(Request.Builder().url(r.server.url(path)).post(body).build()))
                }

                r.server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
                assertEquals(200, client.fetch(Request.Builder().url(r.server.url("/mp-text")).post(textMultipart).build()))

                val items = r.items()
                assertEquals(5, items.size)
                excludedBodies.forEachIndexed { index, (path, body) ->
                    assertSame(body, downstreamBodies[index], "Excluded multipart $path must not be wrapped")
                    assertFalse(items[index].containsKey("requestBody"), "Excluded multipart $path must omit requestBody")
                }
                assertTrue(
                    (items[4]["requestBody"] as? String)?.contains("""{"ok":true}""") == true,
                    "Pure text/JSON multipart must still capture requestBody, got ${items[4]["requestBody"]}",
                )
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun `disabling dynamic captureNetworkTelemetryProvider mid-flight before response headers arrive drops recording`() {
        val telemetryEnabled = AtomicBoolean(true)
        withBodyRecording { r ->
            r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("ok-body"))
            r.server.enqueue(MockResponse().setResponseCode(204))

            val disableBeforeHeaders =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath.startsWith("/drop-")) {
                        telemetryEnabled.set(false)
                    }
                    if (chain.request().url.encodedPath == "/drop-io-error") {
                        throw IOException("network failed after telemetry disabled")
                    }
                    chain.proceed(chain.request())
                }

            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(
                        PostHogOkHttpInterceptor(
                            captureNetworkTelemetryProvider = { telemetryEnabled.get() },
                            postHog = r.postHog,
                        ),
                    )
                    .addInterceptor(disableBeforeHeaders)
                    .build()

            try {
                client.newCall(r.get("/drop-with-body")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertFalse(response.body is PostHogNetworkTimingResponseBody)
                    assertEquals("ok-body", response.body?.string())
                }

                telemetryEnabled.set(true)
                client.newCall(r.get("/drop-no-body")).execute().use { response ->
                    assertEquals(204, response.code)
                }

                telemetryEnabled.set(true)
                assertFailsWith<IOException> {
                    client.fetch(r.get("/drop-io-error"))
                }
            } finally {
                client.shutdown()
            }

            assertTrue(r.items().isEmpty())
        }
    }

    @Test
    fun `disabling dynamic captureNetworkTelemetryProvider after headers stops mid-stream response body copy and drops on EOF`() {
        val telemetryEnabled = AtomicBoolean(true)
        val copierCalls = AtomicInteger(0)
        val chunk1 = "chunk1-".toByteArray(Charsets.UTF_8)
        val chunk2 = "chunk2-".toByteArray(Charsets.UTF_8)
        val chunk3 = "chunk3".toByteArray(Charsets.UTF_8)

        withBodyRecording { r ->
            val interceptor =
                PostHogOkHttpInterceptor(
                    captureNetworkTelemetryProvider = { telemetryEnabled.get() },
                    postHog = r.postHog,
                ).apply {
                    responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                }
            val threeChunkInterceptor =
                Interceptor { chain ->
                    var step = 0
                    val chunkedSource =
                        object : Source {
                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                return when (step++) {
                                    0 -> {
                                        sink.write(chunk1)
                                        chunk1.size.toLong()
                                    }
                                    1 -> {
                                        sink.write(chunk2)
                                        chunk2.size.toLong()
                                    }
                                    2 -> {
                                        sink.write(chunk3)
                                        chunk3.size.toLong()
                                    }
                                    else -> -1L
                                }
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() = Unit
                        }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "text/plain")
                        .body(chunkedSource.buffer().asResponseBody("text/plain".toMediaType(), -1L))
                        .build()
                }

            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(interceptor)
                    .addInterceptor(threeChunkInterceptor)
                    .build()

            try {
                client.newCall(r.get("/stream-mid-disable")).execute().use { response ->
                    val source = response.body!!.source()
                    val firstBuf = Buffer()
                    assertEquals(chunk1.size.toLong(), source.read(firstBuf, 64))
                    assertEquals("chunk1-", firstBuf.readUtf8())
                    assertEquals(1, copierCalls.get())

                    telemetryEnabled.set(false)

                    val rest = source.readUtf8()
                    assertEquals("chunk2-chunk3", rest)
                }
            } finally {
                client.shutdown()
            }

            assertEquals(1, copierCalls.get(), "Response body copying must stop once captureNetworkTelemetryProvider turns false")
            assertTrue(r.items().isEmpty())
        }
    }

    @Test
    fun `disabling dynamic captureNetworkTelemetryProvider before and during maskCapturedNetworkRequest drops both records`() {
        val telemetryEnabled = AtomicBoolean(true)
        val enteredBlocker = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val preMaskCallbackCalls = AtomicInteger(0)
        val duringMaskCallbackCalls = AtomicInteger(0)

        try {
            withBodyRecording(
                maskCallback =
                    PostHogMaskCapturedNetworkRequest { captured ->
                        when {
                            captured.url.endsWith("/blocker") -> {
                                enteredBlocker.countDown()
                                assertTrue(releaseBlocker.await(5, TimeUnit.SECONDS))
                            }
                            captured.url.endsWith("/queued-before-mask") -> {
                                preMaskCallbackCalls.incrementAndGet()
                            }
                            captured.url.endsWith("/flip-during-mask") -> {
                                duringMaskCallbackCalls.incrementAndGet()
                                telemetryEnabled.set(false)
                            }
                        }
                        captured
                    },
            ) { r ->
                r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("one"))
                r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("two"))
                r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("three"))

                val client =
                    OkHttpClient.Builder()
                        .dns(LOOPBACK_DNS)
                        .addInterceptor(
                            PostHogOkHttpInterceptor(
                                captureNetworkTelemetryProvider = { telemetryEnabled.get() },
                                postHog = r.postHog,
                            ),
                        )
                        .build()

                try {
                    assertEquals(200, client.fetch(r.get("/blocker")))
                    assertTrue(enteredBlocker.await(5, TimeUnit.SECONDS))

                    assertEquals(200, client.fetch(r.get("/queued-before-mask")))

                    // Flip false while /blocker is inside mask callback and /queued-before-mask has not entered it yet.
                    telemetryEnabled.set(false)
                    releaseBlocker.countDown()
                    r.awaitIdle()

                    assertEquals(0, preMaskCallbackCalls.get(), "Queued item must be dropped before maskCapturedNetworkRequest runs")
                    assertTrue(r.itemsWithoutAwait().isEmpty())

                    // Re-enable and verify flipping false inside maskCapturedNetworkRequest also drops the record.
                    telemetryEnabled.set(true)
                    assertEquals(200, client.fetch(r.get("/flip-during-mask")))
                    r.awaitIdle()

                    assertEquals(1, duringMaskCallbackCalls.get())
                    assertTrue(r.itemsWithoutAwait().isEmpty())
                } finally {
                    client.shutdown()
                }
            }
        } finally {
            releaseBlocker.countDown()
        }
    }

    @Test
    fun `enabling dynamic captureNetworkTelemetryProvider mid-flight skips in-flight request and records subsequent request`() {
        val telemetryEnabled = AtomicBoolean(false)
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { true }
            },
        ) { r ->
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("X-Server", "s1")
                    .setBody("""{"first":true}"""),
            )
            r.server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setHeader("X-Server", "s2")
                    .setBody("""{"second":true}"""),
            )

            val enableDuringFirstProceed =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/starts-false") {
                        telemetryEnabled.set(true)
                    }
                    chain.proceed(chain.request())
                }

            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(
                        PostHogOkHttpInterceptor(
                            captureNetworkTelemetryProvider = { telemetryEnabled.get() },
                            postHog = r.postHog,
                        ),
                    )
                    .addInterceptor(enableDuringFirstProceed)
                    .build()

            try {
                val firstReq =
                    Request.Builder()
                        .url(r.server.url("/starts-false"))
                        .header("X-Client", "c1")
                        .post("""{"req":1}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(firstReq))
                assertTrue(r.items().isEmpty())

                val secondReq =
                    Request.Builder()
                        .url(r.server.url("/starts-true"))
                        .header("X-Client", "c2")
                        .post("""{"req":2}""".toRequestBody("application/json".toMediaType()))
                        .build()
                assertEquals(200, client.fetch(secondReq))
            } finally {
                client.shutdown()
            }

            val item = r.items().single()
            assertEquals(r.server.url("/starts-true").toString(), item["name"])
            assertTrue(item.containsKey("requestHeaders"))
            assertTrue(item.containsKey("responseHeaders"))
            assertEquals("""{"req":2}""", item["requestBody"])
            assertEquals("""{"second":true}""", item["responseBody"])
        }
    }

    @Test
    fun `toggling captureNetworkTelemetryProvider true-false-true mid-flight drops request when off-generation bumps`() {
        val telemetryEnabled = AtomicBoolean(true)
        val offGeneration = AtomicLong(0L)

        fun setTelemetry(enabled: Boolean) {
            if (!enabled) {
                offGeneration.incrementAndGet()
            }
            telemetryEnabled.set(enabled)
        }

        withBodyRecording(
            maskCallback =
                PostHogMaskCapturedNetworkRequest { captured ->
                    if (captured.url.endsWith("/toggle-in-mask")) {
                        setTelemetry(false)
                        setTelemetry(true)
                    }
                    captured
                },
        ) { r ->
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"step":1}"""))
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"step":2}"""))
            r.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"step":3}"""))

            val toggleDuringProceed =
                Interceptor { chain ->
                    if (chain.request().url.encodedPath == "/toggle-in-proceed") {
                        setTelemetry(false)
                        setTelemetry(true)
                    }
                    chain.proceed(chain.request())
                }

            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(
                        PostHogOkHttpInterceptor(
                            captureNetworkTelemetryProvider = { telemetryEnabled.get() },
                            captureNetworkTelemetryOffGenerationProvider = { offGeneration.get() },
                            postHog = r.postHog,
                        ),
                    )
                    .addInterceptor(toggleDuringProceed)
                    .build()

            try {
                assertEquals(200, client.fetch(r.get("/toggle-in-proceed")))
                assertTrue(telemetryEnabled.get())
                assertEquals(1L, offGeneration.get())
                assertTrue(r.items().isEmpty())

                assertEquals(200, client.fetch(r.get("/toggle-in-mask")))
                r.awaitIdle()
                assertTrue(telemetryEnabled.get())
                assertEquals(2L, offGeneration.get())
                assertTrue(r.itemsWithoutAwait().isEmpty())

                assertEquals(200, client.fetch(r.get("/fresh-after-toggle")))
            } finally {
                client.shutdown()
            }

            val item = r.items().single()
            assertEquals(r.server.url("/fresh-after-toggle").toString(), item["name"])
            assertEquals("""{"step":3}""", item["responseBody"])
        }
    }

    @Test
    fun `throwing telemetry or off-generation provider fails closed without affecting HTTP response`() {
        val throwTelemetryAtStart = AtomicBoolean(true)
        val throwTelemetryMidFlight = AtomicBoolean(false)
        val throwGenerationAtStart = AtomicBoolean(false)
        val throwGenerationMidFlight = AtomicBoolean(false)

        withBodyRecording { r ->
            repeat(5) { index ->
                r.server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("resp-${index + 1}"),
                )
            }

            val flipMidFlightThrows =
                Interceptor { chain ->
                    when (chain.request().url.encodedPath) {
                        "/telemetry-throws-mid-flight" -> throwTelemetryMidFlight.set(true)
                        "/generation-throws-mid-flight" -> throwGenerationMidFlight.set(true)
                    }
                    chain.proceed(chain.request())
                }

            val client =
                OkHttpClient.Builder()
                    .dns(LOOPBACK_DNS)
                    .addInterceptor(
                        PostHogOkHttpInterceptor(
                            captureNetworkTelemetryProvider = {
                                if (throwTelemetryAtStart.get() || throwTelemetryMidFlight.get()) {
                                    throw IllegalStateException("telemetry provider boom")
                                }
                                true
                            },
                            captureNetworkTelemetryOffGenerationProvider = {
                                if (throwGenerationAtStart.get() || throwGenerationMidFlight.get()) {
                                    throw IllegalStateException("off-generation provider boom")
                                }
                                7L
                            },
                            postHog = r.postHog,
                        ),
                    )
                    .addInterceptor(flipMidFlightThrows)
                    .build()

            try {
                // 1. Telemetry provider throws at start
                client.newCall(r.get("/telemetry-throws-at-start")).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("resp-1", resp.body?.string())
                }
                throwTelemetryAtStart.set(false)

                // 2. Telemetry provider throws mid-flight
                client.newCall(r.get("/telemetry-throws-mid-flight")).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("resp-2", resp.body?.string())
                }
                throwTelemetryMidFlight.set(false)

                // 3. Off-generation provider throws at start
                throwGenerationAtStart.set(true)
                client.newCall(r.get("/generation-throws-at-start")).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("resp-3", resp.body?.string())
                }
                throwGenerationAtStart.set(false)

                // 4. Off-generation provider throws mid-flight
                client.newCall(r.get("/generation-throws-mid-flight")).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("resp-4", resp.body?.string())
                }
                throwGenerationMidFlight.set(false)

                assertTrue(r.items().isEmpty())

                // 5. Subsequent request when both providers succeed records normally
                client.newCall(r.get("/providers-healthy")).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("resp-5", resp.body?.string())
                }
            } finally {
                client.shutdown()
            }

            val item = r.items().single()
            assertEquals(r.server.url("/providers-healthy").toString(), item["name"])
            assertEquals("resp-5", item["responseBody"])
        }
    }

    private fun Recording.fetchText(
        client: OkHttpClient,
        body: String,
    ) {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody(body))
        assertEquals(200, client.fetch(get("/body")))
        awaitIdle()
    }

    private fun assertBodiesStopAtTheCapWhileTheReplayQueueIsBlocked(r: Recording) {
        r.withClient { client ->
            r.whileReplayQueueBlocked {
                repeat(40) { r.fetchText(client, "a".repeat(100)) }
                repeat(15) { r.fetchText(client, "a".repeat(1_000_000)) }
                r.fetchText(client, "a".repeat(996_000))
                r.assertRetained(records = 0, bytes = 16_000_000L)

                r.fetchText(client, "a")
                r.assertRetained(records = 0, bytes = 16_000_000L)
            }

            r.assertRetained(records = 0, bytes = 0L)
            r.whileReplayQueueBlocked {
                r.fetchText(client, "a")
                r.assertRetained(records = 0, bytes = 1L)
            }
        }
    }

    @Test
    fun `bodies taken by the replay handler stop at 16MB while the replay queue is blocked`() {
        withBodyRecording { r ->
            assertBodiesStopAtTheCapWhileTheReplayQueueIsBlocked(r)

            assertEquals(57, r.items().size)
        }
    }

    @Test
    fun `bodies captured directly stop at 16MB until the blocked replay queue has written them`() {
        withBodyRecording { r ->
            r.replay.batchesReplayEvents = false

            assertBodiesStopAtTheCapWhileTheReplayQueueIsBlocked(r)
        }
    }

    @Test
    fun `bodies captured through a PostHogInterface wrapper stop at 16MB until the replay queue has written them`() {
        withBodyRecording { r ->
            val wrapped = Recording(DelegatingPostHog(r.postHog), r.replay, r.clock, r.server, r.replayExecutor)

            assertBodiesStopAtTheCapWhileTheReplayQueueIsBlocked(wrapped)
        }
    }

    @Test
    fun `a body captured directly frees its bytes when it is written and not after the tasks behind it`() {
        withBodyRecording { r ->
            r.replay.batchesReplayEvents = false
            val processor = r.postHog.getConfig<PostHogConfig>()!!.replayNetworkCaptureProcessor
            val bytesBehindWrite = AtomicLong(-1L)
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    r.fetchText(client, "body")
                    r.assertRetained(records = 0, bytes = 4L)
                    r.replayExecutor.execute { bytesBehindWrite.set(processor.pendingBodyBytes) }
                }
            }

            assertEquals(0L, bytesBehindWrite.get())
        }
    }

    @Test
    fun `bodies captured directly free their bytes at once when beforeSend drops them`() {
        withBodyRecording { r ->
            r.replay.batchesReplayEvents = false
            r.postHog.getConfig<PostHogConfig>()!!.addBeforeSend { null }
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    r.fetchText(client, "body")
                    r.assertRetained(records = 0, bytes = 0L)
                }
            }
        }
    }

    @Test
    fun `requests without body bytes are recorded while bodies fill the 16MB cap`() {
        withBodyRecording { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    repeat(16) { r.fetchText(client, "a".repeat(1_000_000)) }

                    repeat(40) { r.fetchText(client, "") }

                    assertEquals(16 + 40, r.items().size)
                    r.assertRetained(records = 0, bytes = 16_000_000L)
                }
            }
        }
    }

    private fun Recording.fetchPlaceholders(client: OkHttpClient) {
        fetchText(client, "a".repeat(1_000_001))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("denied"))
        val url = server.url("/denied").newBuilder().host(DENIED_HOST).build()
        assertEquals(200, client.fetch(post(url, "denied".toRequestBody("text/plain".toMediaType()))))
        awaitIdle()
    }

    @Test
    fun `requests with only placeholder bodies are recorded while bodies fill the 16MB cap`() {
        withBodyRecording { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    repeat(16) { r.fetchText(client, "a".repeat(1_000_000)) }

                    r.fetchPlaceholders(client)

                    val items = r.items()
                    assertEquals(18, items.size)
                    assertEquals("[SessionReplay] Body too large to record (> 1000000 bytes)", items[16]["responseBody"])
                    assertEquals("$DENIED_HOST is in deny list", items[17]["requestBody"])
                    assertEquals("$DENIED_HOST is in deny list", items[17]["responseBody"])
                    r.assertRetained(records = 0, bytes = 16_000_000L)
                }
            }
        }
    }

    @Test
    fun `a placeholder body that the mask callback changed counts in full`() {
        val prefixBodies =
            PostHogMaskCapturedNetworkRequest { request ->
                request.apply { responseBody = responseBody?.let { if (it.length < 1_000_000) "x$it" else it } }
            }
        withBodyRecording(maskCallback = prefixBodies) { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    repeat(16) { r.fetchText(client, "a".repeat(1_000_000)) }

                    r.fetchPlaceholders(client)

                    assertEquals(16, r.items().size)
                    r.assertRetained(records = 0, bytes = 16_000_000L)
                }

                r.fetchPlaceholders(client)
                assertEquals(18, r.items().size)
            }
        }
    }

    @Test
    fun `body bytes are held until the replay queue ran when a wrapper does not pass the capture on`() {
        withBodyRecording { r ->
            val captured = AtomicInteger(0)
            val wrapper =
                object : PostHogInterface by r.postHog {
                    override fun capture(
                        event: String,
                        distinctId: String?,
                        properties: Map<String, Any>?,
                        userProperties: Map<String, Any>?,
                        userPropertiesSetOnce: Map<String, Any>?,
                        groups: Map<String, String>?,
                        timestamp: Date?,
                        options: Map<String, Any?>?,
                    ) {
                        captured.incrementAndGet()
                    }
                }
            Recording(wrapper, r.replay, r.clock, r.server, r.replayExecutor).withClient { client ->
                r.whileReplayQueueBlocked {
                    r.fetchText(client, "body")

                    assertEquals(1, captured.get())
                    r.assertRetained(records = 0, bytes = 4L)
                }
                r.assertRetained(records = 0, bytes = 0L)
            }
        }
    }

    @Test
    fun `body bytes are held until the replay queue ran when a wrapper captures another snapshot after the record`() {
        withBodyRecording { r ->
            r.postHog.getConfig<PostHogConfig>()!!.addBeforeSend {
                if (it.properties?.containsKey("dropped") == true) null else it
            }
            val wrapper =
                object : PostHogInterface by r.postHog {
                    override fun capture(
                        event: String,
                        distinctId: String?,
                        properties: Map<String, Any>?,
                        userProperties: Map<String, Any>?,
                        userPropertiesSetOnce: Map<String, Any>?,
                        groups: Map<String, String>?,
                        timestamp: Date?,
                        options: Map<String, Any?>?,
                    ) {
                        r.postHog.capture(event, properties = properties)
                        r.postHog.capture(event, properties = properties.orEmpty() + ("dropped" to true))
                    }
                }
            Recording(wrapper, r.replay, r.clock, r.server, r.replayExecutor).withClient { client ->
                r.whileReplayQueueBlocked {
                    r.fetchText(client, "body")
                    r.assertRetained(records = 0, bytes = 4L)
                }
                r.assertRetained(records = 0, bytes = 0L)
            }
        }
    }

    @Test
    fun `body bytes are freed at once when the mask callback drops the request`() {
        val masked = AtomicInteger(0)
        val dropAll =
            PostHogMaskCapturedNetworkRequest {
                masked.incrementAndGet()
                null
            }
        withBodyRecording(maskCallback = dropAll) { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    r.fetchText(client, "body")

                    assertEquals(1, masked.get())
                    r.assertRetained(records = 0, bytes = 0L)
                }
            }
        }
    }

    private fun Recording.heldBodies(): List<String> =
        items().flatMap { listOfNotNull(it["requestBody"], it["responseBody"]) }.map { it.toString() }

    @Test
    fun `redacted bodies hold only the size of what replaced them`() {
        withBodyRecording { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    repeat(17) { r.fetchText(client, "token=" + "a".repeat(999_994)) }

                    val held = r.heldBodies()
                    assertEquals(17, held.size)
                    assertTrue(held.all { it.length < 100 }, held.first().take(100))
                    r.assertRetained(records = 0, bytes = held.sumOf { it.utf8Size() })
                }
                r.assertRetained(records = 0, bytes = 0L)
            }
        }
    }

    @Test
    fun `bodies removed by the mask callback hold no bytes`() {
        val removeBodies = PostHogMaskCapturedNetworkRequest { it.apply { responseBody = null } }
        withBodyRecording(maskCallback = removeBodies) { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    repeat(17) { r.fetchText(client, "a".repeat(1_000_000)) }

                    assertEquals(17, r.items().size)
                    r.assertRetained(records = 0, bytes = 0L)
                }
            }
        }
    }

    @Test
    fun `a request whose bodies do not fit never reaches a mask callback that filters by body`() {
        val requestBodiesSeen = Collections.synchronizedList(mutableListOf<String?>())
        val dropLogins =
            PostHogMaskCapturedNetworkRequest { request ->
                if (request.method == "POST") requestBodiesSeen.add(request.requestBody)
                request.takeUnless { it.requestBody?.contains("mutation Login") == true }
            }
        withBodyRecording(maskCallback = dropLogins) { r ->
            r.withClient { client ->
                fun login() {
                    r.server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("ok"))
                    val body = "mutation Login { password }".toRequestBody("text/plain".toMediaType())
                    assertEquals(200, client.fetch(post(r.server.url("/graphql"), body)))
                    r.awaitIdle()
                }

                r.whileReplayQueueBlocked {
                    repeat(16) { r.fetchText(client, "a".repeat(1_000_000)) }
                    login()

                    assertEquals(16, r.items().size)
                    assertEquals(emptyList(), requestBodiesSeen)
                    r.assertRetained(records = 0, bytes = 16_000_000L)
                }

                login()
                assertEquals(listOf<String?>("mutation Login { password }"), requestBodiesSeen)
                assertEquals(16, r.items().size)
            }
        }
    }

    @Test
    fun `a record whose bodies grow past the limit in the mask callback is dropped and frees its reservation`() {
        val replacement = AtomicReference("")
        val replaceBodies =
            PostHogMaskCapturedNetworkRequest {
                it.apply {
                    requestBody = "\u20ac"
                    responseBody = replacement.get()
                }
            }
        withBodyRecording(maskCallback = replaceBodies) { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    replacement.set("\u20ac".repeat(5_000_000))
                    r.fetchText(client, "a")
                    r.assertRetained(records = 0, bytes = 15_000_003L)

                    replacement.set("a".repeat(999_995))
                    r.fetchText(client, "a")
                    r.assertRetained(records = 0, bytes = 15_000_003L)
                    assertEquals(1, r.items().size)

                    replacement.set("a".repeat(999_994))
                    r.fetchText(client, "a")
                    r.assertRetained(records = 0, bytes = 16_000_000L)
                    assertEquals(listOf(5_000_000, 999_994), r.items().map { it["responseBody"].toString().length })
                    assertTrue(r.items().all { it["requestBody"] == "\u20ac" })
                }
                r.assertRetained(records = 0, bytes = 0L)
            }
        }
    }

    @Test
    fun `body bytes are held until the replay queue ran when the replay handler throws`() {
        val calls = AtomicInteger(0)
        val fake = PostHogSessionReplayHandlerFake(true)
        val throwing =
            object : PostHogIntegration by fake, PostHogSessionReplayHandler by fake {
                override fun captureReplayEvents(
                    events: List<RREvent>,
                    sessionId: String?,
                    dropOnNonExplicitStop: Boolean,
                    onConsumed: (() -> Unit)?,
                    expectedStopGeneration: Long?,
                    countsTowardRecordCap: Boolean,
                ): Boolean {
                    calls.incrementAndGet()
                    throw IllegalStateException("handler failed")
                }
            }
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordBody" to true)),
                )
                captureNetworkBodiesProvider = { true }
                addIntegration(throwing)
            },
        ) { r ->
            r.withClient { client ->
                r.whileReplayQueueBlocked {
                    r.fetchText(client, "body")

                    assertEquals(1, calls.get())
                    r.assertRetained(records = 0, bytes = 4L)
                }
                r.assertRetained(records = 0, bytes = 0L)
            }
        }
    }

    @Test
    fun `headers-only requests count toward 32-record pending cap when processor is backed up`() {
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to false)),
                )
                captureNetworkHeadersProvider = { true }
                captureNetworkBodiesProvider = { false }
            },
        ) { r ->
            val processor = r.postHog.getConfig<PostHogConfig>()!!.replayNetworkCaptureProcessor
            val blockerStarted = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            assertTrue(
                processor.enqueue(0L, countsTowardRecordCap = false) {
                    blockerStarted.countDown()
                    assertTrue(releaseBlocker.await(5, TimeUnit.SECONDS))
                },
            )
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

            try {
                r.withClient { client ->
                    repeat(33) { index ->
                        r.server.enqueue(
                            MockResponse()
                                .setHeader("X-Req-Index", "$index")
                                .setBody("ok-$index"),
                        )
                        assertEquals(200, client.fetch(r.get("/headers-cap-$index")))
                    }
                }
            } finally {
                releaseBlocker.countDown()
            }

            val items = r.items()
            assertEquals(32, items.size)
            assertEquals(0, processor.pendingRecordCount)
        }
    }

    @Test
    fun `mask-callback-configured requests count toward 32-record pending cap when processor is backed up`() {
        val firstCallbackStarted = CountDownLatch(1)
        val releaseFirstCallback = CountDownLatch(1)
        val pausedFirst = AtomicBoolean(false)

        withRecording(
            configure = {
                captureNetworkHeadersProvider = { false }
                captureNetworkBodiesProvider = { false }
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { req ->
                        if (pausedFirst.compareAndSet(false, true)) {
                            firstCallbackStarted.countDown()
                            assertTrue(releaseFirstCallback.await(5, TimeUnit.SECONDS))
                        }
                        req
                    }
                }
            },
        ) { r ->
            val processor = r.postHog.getConfig<PostHogConfig>()!!.replayNetworkCaptureProcessor
            try {
                r.withClient { client ->
                    r.server.enqueue(MockResponse().setBody("ok-0"))
                    assertEquals(200, client.fetch(r.get("/mask-cap-0")))
                    assertTrue(firstCallbackStarted.await(5, TimeUnit.SECONDS))

                    // First request occupies 1 of the 32 payload slots; 31 more fit and the 33rd drops.
                    repeat(32) { index ->
                        r.server.enqueue(MockResponse().setBody("ok-${index + 1}"))
                        assertEquals(200, client.fetch(r.get("/mask-cap-${index + 1}")))
                    }
                }
            } finally {
                releaseFirstCallback.countDown()
            }

            val items = r.items()
            assertEquals(32, items.size)
            assertEquals(0, processor.pendingRecordCount)
        }
    }

    @Test
    fun `timing-only requests bypass 32-record payload cap when processor is backed up`() {
        withRecording { r ->
            val processor = r.postHog.getConfig<PostHogConfig>()!!.replayNetworkCaptureProcessor
            val blockerStarted = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            assertTrue(
                processor.enqueue(0L, countsTowardRecordCap = false) {
                    blockerStarted.countDown()
                    assertTrue(releaseBlocker.await(5, TimeUnit.SECONDS))
                },
            )
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

            try {
                r.withClient { client ->
                    repeat(60) { index ->
                        r.server.enqueue(MockResponse().setBody("ok-$index"))
                        assertEquals(200, client.fetch(r.get("/timing-cap-$index")))
                    }
                }
            } finally {
                releaseBlocker.countDown()
            }

            val items = r.items()
            assertEquals(60, items.size)
            assertEquals(0, processor.pendingRecordCount)
        }
    }

    @Test
    fun `request rewritten to HEAD by network interceptor records immediately without body or transferSize`() =
        withBodyRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", "2048")
                    .setHeader("Content-Type", "application/json"),
            )
            val copierCalls = AtomicInteger(0)
            val interceptor =
                PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog).apply {
                    responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(interceptor)
                    .addNetworkInterceptor { chain ->
                        chain.proceed(chain.request().newBuilder().method("HEAD", null).build())
                    }
                    .build()

            try {
                client.newCall(r.get("/rewritten-head")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("HEAD", response.networkResponse?.request?.method)
                    val item = r.items().single()
                    assertEquals(200, item["responseStatus"])
                    assertFalse(item.containsKey("transferSize"), "Expected transferSize omitted for HEAD rewrite: $item")
                    assertFalse(item.containsKey("responseBody"), "Expected responseBody omitted for HEAD rewrite: $item")
                    assertEquals(0, copierCalls.get(), "Expected response body copier not to run for HEAD rewrite")
                }
                assertEquals(1, r.items().size)
                assertEquals(0, copierCalls.get())
            } finally {
                client.shutdown()
            }
        }

    @Test
    fun `request rewritten to HEAD by downstream application interceptor records immediately without body or transferSize`() =
        withBodyRecording { r ->
            r.server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", "2048")
                    .setHeader("Content-Type", "application/json"),
            )
            val copierCalls = AtomicInteger(0)
            val interceptor =
                PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = r.postHog).apply {
                    responseBodyChunkCopier = { source, target, offset, byteCount ->
                        copierCalls.incrementAndGet()
                        source.copyTo(target, offset, byteCount)
                    }
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(interceptor)
                    .addInterceptor { chain ->
                        chain.proceed(chain.request().newBuilder().method("HEAD", null).build())
                    }
                    .build()

            try {
                client.newCall(r.get("/rewritten-head-app")).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("HEAD", response.request.method)
                    val item = r.items().single()
                    assertEquals(200, item["responseStatus"])
                    assertFalse(item.containsKey("transferSize"), "Expected transferSize omitted for HEAD rewrite: $item")
                    assertFalse(item.containsKey("responseBody"), "Expected responseBody omitted for HEAD rewrite: $item")
                    assertEquals(0, copierCalls.get(), "Expected response body copier not to run for HEAD rewrite")
                }
                assertEquals(1, r.items().size)
                assertEquals(0, copierCalls.get())
            } finally {
                client.shutdown()
            }
        }

    private fun withBodyRecording(
        maskCallback: PostHogMaskCapturedNetworkRequest? = null,
        block: (Recording) -> Unit,
    ) {
        withRecording(
            configure = {
                cachePreferences?.setValue(
                    SESSION_REPLAY,
                    mapOf("networkPayloadCapture" to mapOf("recordBody" to true)),
                )
                captureNetworkBodiesProvider = { true }
                if (maskCallback != null) {
                    maskCapturedNetworkRequestProvider = { maskCallback }
                }
            },
            block = block,
        )
    }

    private class CountingRequestBody(
        private val bytes: ByteArray,
        private val mediaType: MediaType?,
    ) : RequestBody() {
        constructor(
            text: String,
            mediaType: MediaType?,
        ) : this(text.toByteArray(Charsets.UTF_8), mediaType)

        val writeToCount: AtomicInteger = AtomicInteger(0)

        override fun contentType(): MediaType? = mediaType

        override fun contentLength(): Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
            writeToCount.incrementAndGet()
            sink.write(bytes)
        }
    }

    private fun withChunkedStreamingServer(
        contentType: String,
        firstChunk: String,
        secondChunk: String,
        allowSecondChunk: CountDownLatch,
        onFirstChunkFlushed: () -> Unit = {},
        onSecondChunkReleased: () -> Unit = {},
        block: (HttpUrl) -> Unit,
    ) {
        val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val executor = scheduledExecutor("ChunkedStreamingTestServer")
        val firstBytes = firstChunk.toByteArray(Charsets.UTF_8)
        val secondBytes = secondChunk.toByteArray(Charsets.UTF_8)
        val worker: Future<*> =
            executor.submit {
                serverSocket.accept().use { socket ->
                    val input = socket.getInputStream()
                    val headerBytes = Buffer()
                    var matched = 0
                    val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
                    while (matched < terminator.size) {
                        val next = input.read()
                        if (next == -1) {
                            break
                        }
                        headerBytes.writeByte(next)
                        matched =
                            if (next.toByte() == terminator[matched]) {
                                matched + 1
                            } else if (next.toByte() == terminator[0]) {
                                1
                            } else {
                                0
                            }
                    }
                    val reqContentLength =
                        headerBytes
                            .readUtf8()
                            .lineSequence()
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(':')
                            ?.trim()
                            ?.toIntOrNull() ?: 0
                    var remainingReqBody = reqContentLength
                    val discard = ByteArray(1_024)
                    while (remainingReqBody > 0) {
                        val read = input.read(discard, 0, minOf(discard.size, remainingReqBody))
                        if (read <= 0) {
                            break
                        }
                        remainingReqBody -= read
                    }

                    val output = socket.getOutputStream()
                    val headers =
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: $contentType\r\n" +
                            "Transfer-Encoding: chunked\r\n" +
                            "Connection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    output.write("${firstBytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                    output.write(firstBytes)
                    output.write("\r\n".toByteArray(Charsets.US_ASCII))
                    onFirstChunkFlushed()
                    output.flush()

                    if (allowSecondChunk.await(5, TimeUnit.SECONDS)) {
                        onSecondChunkReleased()
                        output.write("${secondBytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                        output.write(secondBytes)
                        output.write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        output.flush()
                    }
                }
            }
        try {
            val url =
                HttpUrl.Builder()
                    .scheme("http")
                    .host("127.0.0.1")
                    .port(serverSocket.localPort)
                    .addPathSegment("stream")
                    .build()
            block(url)
        } finally {
            allowSecondChunk.countDown()
            runCatching { serverSocket.close() }
            runCatching { worker.get(5, TimeUnit.SECONDS) }
            executor.shutdownAndAwaitTermination()
        }
    }

    private fun Recording.get(path: String): Request = Request.Builder().url(server.url(path)).build()

    private fun Recording.withClient(
        captureNetworkTelemetry: Boolean = true,
        followRedirects: Boolean = true,
        httpCache: Cache? = null,
        inner: Interceptor? = null,
        network: Interceptor? = null,
        interceptorConfigure: (PostHogOkHttpInterceptor) -> Unit = {},
        block: (OkHttpClient) -> Unit,
    ) {
        val interceptor =
            PostHogOkHttpInterceptor(captureNetworkTelemetry = captureNetworkTelemetry, postHog = postHog).also(
                interceptorConfigure,
            )
        val client =
            OkHttpClient.Builder()
                .dns(LOOPBACK_DNS)
                .followRedirects(followRedirects)
                .apply { httpCache?.let { cache(it) } }
                .addInterceptor(interceptor)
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
                block(Recording(postHog, replay, clock, server, executors.replay))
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
        private const val DENIED_HOST = "api.segment.io"
        private const val DENIED_AUTH_SUBDOMAIN_HOST = "auth.segment.io"
        private const val DENIED_GA_HOST = "www.google-analytics.com"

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
                    return when (hostname.lowercase()) {
                        PRIMARY_HOST,
                        OTHER_HOST,
                        SUBDOMAIN_HOST,
                        DENIED_HOST,
                        DENIED_AUTH_SUBDOMAIN_HOST,
                        DENIED_GA_HOST,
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

private fun PostHogInterface.awaitNetworkProcessorIdle() {
    getConfig<PostHogConfig>()?.replayNetworkCaptureProcessor?.awaitIdle()
}

private class Recording(
    val postHog: PostHogInterface,
    val replay: PostHogSessionReplayHandlerFake,
    val clock: SettableDateProvider,
    val server: MockWebServer,
    val replayExecutor: ExecutorService,
) {
    fun whileReplayQueueBlocked(block: () -> Unit) = replayExecutor.whileReplayQueueBlocked(block = block)

    fun assertRetained(
        records: Int,
        bytes: Long,
    ) {
        awaitIdle()
        assertRetained(postHog.getConfig<PostHogConfig>()!!.replayNetworkCaptureProcessor, records, bytes)
    }

    fun awaitIdle() {
        postHog.awaitNetworkProcessorIdle()
    }

    fun clearRecorded() {
        awaitIdle()
        replay.replayEvents.clear()
    }

    fun items(): List<Map<String, Any?>> {
        awaitIdle()
        return itemsWithoutAwait()
    }

    fun itemsWithoutAwait(): List<Map<String, Any?>> {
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

    fun recorded(): String {
        awaitIdle()
        return replay.replayEvents.toList().map { it.data }.toString()
    }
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

private fun PostHogCapturedNetworkRequest.cloneForTest(
    url: String = this.url,
    method: String = this.method,
    statusCode: Int? = this.statusCode,
    requestHeaders: MutableMap<String, String>? = this.requestHeaders,
    responseHeaders: MutableMap<String, String>? = this.responseHeaders,
    requestBody: String? = this.requestBody,
    responseBody: String? = this.responseBody,
    timestamp: Long = this.timestamp,
    duration: Long = this.duration,
    transferSize: Long? = this.transferSize,
): PostHogCapturedNetworkRequest =
    PostHogCapturedNetworkRequest(
        url = url,
        method = method,
        statusCode = statusCode,
        requestHeaders = requestHeaders,
        responseHeaders = responseHeaders,
        requestBody = requestBody,
        responseBody = responseBody,
        timestamp = timestamp,
        duration = duration,
        transferSize = transferSize,
    )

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
