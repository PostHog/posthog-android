package com.posthog

import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogPreferences.Companion.AI_EVENT_CAP
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.replay.PostHogSessionReplayHandler
import com.posthog.internal.surveys.PostHogSurveysHandler
import com.posthog.surveys.Survey
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogCaptureAiTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    @get:Rule
    val httpServers = TestHttpServers()

    private val queueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestQueue"))
    private val replayQueueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestReplayQueue"))
    private val logsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestLogsQueue"))
    private val aiExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestAiQueue"))
    private val remoteConfigExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestRemoteConfig"))
    private val cachedEventsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestCachedEvents"))
    private val logger = TestLogger()
    private val clients = mutableListOf<PostHogInterface>()
    private lateinit var config: PostHogConfig

    private fun getSut(
        http: MockWebServer,
        configure: PostHogConfig.() -> Unit = {},
    ): PostHogInterface {
        val storage = tmpDir.newFolder().absolutePath
        config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                flushAt = 1
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = PostHogMemoryPreferences()
                context = TestPostHogContext()
                logger = this@PostHogCaptureAiTest.logger
                configure()
            }
        return PostHog.withInternal(
            config,
            queueExecutor,
            replayQueueExecutor,
            remoteConfigExecutor,
            cachedEventsExecutor,
            reloadFeatureFlags = false,
            logsExecutor = logsExecutor,
            aiExecutor = aiExecutor,
        ).also { clients.add(it) }
    }

    @AfterTest
    fun cleanup() {
        clients.forEach { it.close() }
        listOf(queueExecutor, replayQueueExecutor, logsExecutor, aiExecutor, remoteConfigExecutor, cachedEventsExecutor).forEach {
            it.shutdownAndAwaitTermination()
        }
        tmpDir.root.deleteRecursively()
    }

    private fun aiQueueFiles(): List<File> = File(config.aiStoragePrefix!!, PROJECT_TOKEN).listFiles()?.toList() ?: emptyList()

    private fun takeRequest(http: MockWebServer): RecordedRequest = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))

    private fun events(request: RecordedRequest): List<Map<String, Any?>> = captureV1Events(request.body.unGzip())

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.properties(): Map<String, Any?> = this["properties"] as Map<String, Any?>

    // writes every byte twice, so the stored event is double its JSON size
    private fun doublingEncryption(): PostHogEncryption =
        object : PostHogEncryption {
            override fun encrypt(outputStream: OutputStream): OutputStream =
                object : FilterOutputStream(outputStream) {
                    override fun write(b: Int) {
                        out.write(b)
                        out.write(b)
                    }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        val doubled = ByteArray(len * 2)
                        for (i in 0 until len) {
                            doubled[2 * i] = b[off + i]
                            doubled[2 * i + 1] = b[off + i]
                        }
                        out.write(doubled)
                    }
                }

            override fun decrypt(inputStream: InputStream): InputStream =
                object : FilterInputStream(inputStream) {
                    override fun read(): Int = super.read().also { super.read() }

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        var n = 0
                        while (n < len) {
                            val c = read()
                            if (c < 0) break
                            b[off + n++] = c.toByte()
                        }
                        return if (n == 0 && len > 0) -1 else n
                    }
                }
        }

    @Test
    fun `captureAi keeps the newest events while captureAiMaxQueueSize events wait to be written`() {
        val http = httpServers.mockHttp(total = 3)
        val sut = getSut(http) { captureAiMaxQueueSize = 2 }
        val release = CountDownLatch(1)
        aiExecutor.execute { release.await() }

        assertNotNull(sut.captureAi("\$ai_generation"))
        assertNotNull(sut.captureAi("\$ai_generation"))
        assertNotNull(sut.captureAi("\$ai_generation"))
        assertTrue(logger.messages.any { it.contains("the oldest 1 are dropped") })

        release.countDown()
        aiExecutor.awaitExecution()
    }

    @Test
    fun `captureAi posts to the AI endpoint and returns the uuid on the wire`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http)

        val uuid = sut.captureAi("\$ai_generation", properties = mapOf("\$ai_model" to "gpt-5"))

        aiExecutor.awaitExecution()
        val request = takeRequest(http)
        assertEquals("/i/v1/ai/events", request.path)
        assertEquals("Bearer $PROJECT_TOKEN", request.headers["Authorization"])
        assertEquals("1", request.headers["PostHog-Attempt"])
        val event = events(request).single()
        assertEquals("\$ai_generation", event["event"])
        assertEquals(assertNotNull(uuid).toString(), event["uuid"])
        assertEquals(sut.distinctId(), event["distinct_id"])
        // same enrichment as capture: SDK context and the caller's properties
        assertEquals("gpt-5", event.properties()["\$ai_model"])
        assertEquals("Android", event.properties()["\$os_name"])
        queueExecutor.awaitExecution()
        assertEquals(1, http.requestCount)
    }

    @Test
    fun `captureAi sends the payload admitted by the size check`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http) { captureAiMaxEventBytes = 4096 }
        val messages = mutableListOf("first")
        val release = CountDownLatch(1)
        aiExecutor.execute { release.await() }
        try {
            assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("messages" to messages)))
            messages.add("x".repeat(80_000))
        } finally {
            release.countDown()
        }

        aiExecutor.awaitExecution()
        assertEquals(listOf("first"), events(takeRequest(http)).single().properties()["messages"])
    }

    @Test
    fun `capture keeps an ai-named event on the analytics endpoint`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http)

        sut.capture("\$ai_generation")

        queueExecutor.awaitExecution()
        aiExecutor.awaitExecution()
        assertEquals("/i/v1/analytics/events", takeRequest(http).path)
        assertEquals(1, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `beforeSend, options and the personless default apply to AI events`() {
        val http = httpServers.mockHttp()
        val sut =
            getSut(http) {
                addBeforeSend { event ->
                    event.properties?.remove("\$ai_input")
                    event.properties?.put("redacted", true)
                    event
                }
            }

        sut.captureAi(
            "\$ai_generation",
            properties = mapOf("\$ai_input" to "secret prompt"),
            options = mapOf("cookieless_mode" to true),
        )

        aiExecutor.awaitExecution()
        val event = events(takeRequest(http)).single()
        assertEquals(true, event.properties()["redacted"])
        assertTrue("\$ai_input" !in event.properties())
        // identified-only without an identify: the SDK adds the personless option
        assertEquals(mapOf("cookieless_mode" to true, "process_person_profile" to false), event["options"])
    }

    @Test
    fun `captureAi returns null when disabled, opted out or rejected by beforeSend`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http) { addBeforeSend { event -> if (event.event == "\$ai_rejected") null else event } }

        assertNull(sut.captureAi("\$ai_rejected"))
        sut.optOut()
        assertNull(sut.captureAi("\$ai_generation"))
        sut.optIn()
        sut.close()
        assertNull(sut.captureAi("\$ai_generation"))

        aiExecutor.awaitExecution()
        assertEquals(0, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `captureAi keeps the uuid and notifies replay when event handlers throw`() {
        var replayNotified = false
        val surveys =
            object : PostHogIntegration, PostHogSurveysHandler {
                override fun onReset() {}

                override fun onEvent(
                    event: String,
                    properties: Map<String, Any>?,
                ): Unit = throw IllegalStateException("surveys")

                override fun onSurveysLoaded(surveys: List<Survey>) {}
            }
        val replay =
            object : PostHogIntegration, PostHogSessionReplayHandler {
                override fun start(resumeCurrent: Boolean) {}

                override fun stop() {}

                override fun isActive(): Boolean = false

                override fun debugProperties(): Map<String, Any> = emptyMap()

                override fun onEvent(
                    event: String,
                    properties: Map<String, Any>?,
                ) {
                    replayNotified = true
                    throw IllegalStateException("replay")
                }

                override fun onSessionIdChanged() {}
            }
        val sut =
            getSut(httpServers.mockHttp()) {
                addIntegration(surveys)
                addIntegration(replay)
            }

        assertNotNull(sut.captureAi("\$ai_generation"))
        assertTrue(replayNotified)
    }

    @Test
    fun `a 404 from the AI endpoint keeps the event queued`() {
        val http = httpServers.mockHttp(response = MockResponse().setResponseCode(404))
        val sut = getSut(http)

        sut.captureAi("\$ai_generation")
        aiExecutor.awaitExecution()

        assertEquals(1, http.requestCount)
        assertEquals("/i/v1/ai/events", takeRequest(http).path)
        assertEquals(1, aiQueueFiles().size)
    }

    @Test
    fun `an AI event over captureAiMaxEventBytes is sent without its content`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http) { captureAiMaxEventBytes = 1 }
        val prompt = "p".repeat(70_000)

        val uuid = sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to prompt, "\$ai_model" to "gpt-5"))

        aiExecutor.awaitExecution()
        val event = events(takeRequest(http)).single()
        assertEquals(assertNotNull(uuid).toString(), event["uuid"])
        assertEquals("gpt-5", event.properties()["\$ai_model"])
        assertNull(event.properties()["\$ai_input"])
        assertEquals("event_too_large", event.properties()["\$ai_content_removal_reason"])
        assertTrue((event.properties()["\$ai_event_bytes_before_removal"] as Number).toLong() > 70_000)
        assertTrue(logger.messages.none { it.contains("pppp") })
    }

    @Test
    fun `an AI event still over captureAiMaxEventBytes without its content returns null and logs only its name and size`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http) { captureAiMaxEventBytes = 1 }
        val metadata = "m".repeat(70_000)

        val uuid = sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "p", "metadata" to metadata))

        assertNull(uuid)
        aiExecutor.awaitExecution()
        sut.flush()
        aiExecutor.awaitExecution()
        assertEquals(0, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
        val dropped = logger.messages.single { it.startsWith("Dropping AI event") }
        assertTrue(
            dropped.matches(Regex("Dropping AI event \\\$ai_generation of more than 65537 bytes, over the limit\\.")),
            dropped,
        )
        assertTrue(logger.messages.none { it.contains("mmmm") })
    }

    @Test
    fun `a captureAiMaxEventBytes over the ceiling logs a warning`() {
        getSut(httpServers.mockHttp()) { captureAiMaxEventBytes = 50_000_000 }

        assertTrue(
            logger.messages.any {
                it == "captureAiMaxEventBytes 50000000 is over the 48000000 byte ceiling, using 48000000."
            },
            logger.messages.toString(),
        )
    }

    @Test
    fun `an AI event whose properties are exactly 8 MiB is sent`() {
        val ceiling = 8 * 1024 * 1024
        val http = httpServers.mockHttp()
        val sut =
            getSut(http) {
                captureAiCompression = PostHogCompression.NONE
                // pin the properties after the SDK's enrichment; {"$ai_input":"…"} is 16 bytes around the value
                addBeforeSend { event -> event.copy(properties = mutableMapOf("\$ai_input" to "a".repeat(ceiling - 16))) }
            }

        assertNotNull(sut.captureAi("\$ai_generation"))

        aiExecutor.awaitExecution()
        val body = takeRequest(http).body.readUtf8()
        // the properties object is the event's last field, closed by the event, batch and body
        val properties = body.substring(body.indexOf("\"properties\":") + "\"properties\":".length, body.length - "}]}".length)
        assertEquals(ceiling, properties.toByteArray(Charsets.UTF_8).size)
        assertEquals("\$ai_generation", captureV1Events(body).single()["event"])
        assertTrue(logger.messages.none { it.startsWith("Dropping AI event") })
    }

    @Test
    fun `the AI event limit is measured before encryption`() {
        val http = httpServers.mockHttp()
        val sut =
            getSut(http) {
                captureAiMaxEventBytes = 40_000
                encryption = doublingEncryption()
            }
        // under the 40,000 + 64 KiB byte limit as JSON, over it once encrypted
        val prompt = "p".repeat(60_000)

        val uuid = sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to prompt))

        assertNotNull(uuid)
        aiExecutor.awaitExecution()
        assertEquals(uuid.toString(), events(takeRequest(http)).single()["uuid"])
    }

    @Test
    fun `a name that doesn't start with ai is logged and sent unchanged`() {
        val http = httpServers.mockHttp()
        val sut = getSut(http)

        sut.captureAi("not_ai")

        aiExecutor.awaitExecution()
        val request = takeRequest(http)
        assertEquals("/i/v1/ai/events", request.path)
        assertEquals("not_ai", events(request).single()["event"])
        assertTrue(logger.messages.any { it.startsWith("captureAi event not_ai doesn't start with \$ai_") })
    }

    @Test
    fun `flush and close drain the AI queue`() {
        val http = httpServers.mockHttp(total = 2)
        val sut = getSut(http) { flushAt = 10 }

        sut.captureAi("\$ai_generation")
        aiExecutor.awaitExecution()
        assertEquals(0, http.requestCount)

        sut.flush()
        aiExecutor.awaitExecution()
        assertEquals(1, http.requestCount)

        sut.captureAi("\$ai_span")
        aiExecutor.awaitExecution()
        sut.close()
        aiExecutor.awaitExecution()
        assertEquals(2, http.requestCount)
        assertEquals(listOf("/i/v1/ai/events", "/i/v1/ai/events"), List(2) { takeRequest(http).path })
    }

    @Test
    fun `compression is set per lane`() {
        val http = httpServers.mockHttp(total = 2)
        val sut =
            getSut(http) {
                compression = PostHogCompression.NONE
                captureAiCompression = PostHogCompression.GZIP
            }

        sut.capture("event")
        sut.captureAi("\$ai_generation")

        queueExecutor.awaitExecution()
        aiExecutor.awaitExecution()
        val requests = List(2) { takeRequest(http) }.associateBy { it.path }
        val analytics = assertNotNull(requests["/i/v1/analytics/events"])
        val ai = assertNotNull(requests["/i/v1/ai/events"])
        assertNull(analytics.headers["Content-Encoding"])
        assertTrue(analytics.body.readUtf8().contains("\"event\":\"event\""))
        assertEquals("gzip", ai.headers["Content-Encoding"])
        assertEquals("\$ai_generation", events(ai).single()["event"])
    }

    @Test
    fun `captureAiCompression off sends the AI request uncompressed while analytics stay gzipped`() {
        val http = httpServers.mockHttp(total = 2)
        val sut = getSut(http) { captureAiCompression = PostHogCompression.NONE }

        sut.capture("event")
        sut.captureAi("\$ai_generation")

        queueExecutor.awaitExecution()
        aiExecutor.awaitExecution()
        val requests = List(2) { takeRequest(http) }.associateBy { it.path }
        assertEquals("gzip", assertNotNull(requests["/i/v1/analytics/events"]).headers["Content-Encoding"])
        val ai = assertNotNull(requests["/i/v1/ai/events"])
        assertNull(ai.headers["Content-Encoding"])
        assertEquals("\$ai_generation", captureV1Events(ai.body.readUtf8()).single()["event"])
    }

    @Test
    fun `AI requests time out after captureAiTimeout and keep the event for retry`() {
        val http = httpServers.mockHttp(response = MockResponse().setHeadersDelay(3, TimeUnit.SECONDS))
        val sut = getSut(http) { captureAiTimeout = 1 }

        sut.captureAi("\$ai_generation")
        aiExecutor.awaitExecution()

        assertEquals(1, http.requestCount)
        assertEquals(1, aiQueueFiles().size)
        assertTrue(logger.messages.any { it.contains("network error") })
    }

    private fun tooBig(
        limit: Long,
        size: Long,
    ) = "{\"result\":\"drop\",\"details\":\"ai_event_too_big\",\"limit\":$limit,\"size\":$size}"

    private fun aiResponse(
        cap: String? = null,
        code: Int = 200,
        vararg entries: Pair<UUID, String>,
    ): MockResponse {
        val results = entries.joinToString(",") { (uuid, json) -> "\"$uuid\":$json" }
        return MockResponse().setResponseCode(code).setBody("{\"results\":{$results}}").apply {
            cap?.let { addHeader("PostHog-Max-Event-Bytes", it) }
        }
    }

    private fun learnedCap(): Any? =
        (config.cachePreferences!!.getValue(AI_EVENT_CAP) as? Collection<*>)
            ?.filterIsInstance<String>()
            ?.firstOrNull { it.startsWith("$PROJECT_TOKEN:") }
            ?.removePrefix("$PROJECT_TOKEN:")
            ?.toInt()

    private fun aiHttp(vararg responses: MockResponse): MockWebServer =
        httpServers.mockHttp(total = 0).also { server -> responses.forEach { server.enqueue(it) } }

    private fun flushAi(sut: PostHogInterface) {
        sut.flush()
        aiExecutor.awaitExecution()
    }

    private fun content(bytes: Int) = "c".repeat(bytes)

    @Test
    fun `a header above the starting limit lets a larger AI event keep its content`() {
        val http = aiHttp(aiResponse(cap = "13000000"), aiResponse())
        val sut = getSut(http) { flushAt = 100 }
        sut.captureAi("\$ai_generation")
        flushAi(sut)
        takeRequest(http)

        assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to content(12_500_000))))
        flushAi(sut)

        val event = events(takeRequest(http)).single()
        assertEquals(12_500_000, (event.properties()["\$ai_input"] as String).length)
        assertEquals(13_000_000, learnedCap())
    }

    @Test
    fun `a header below the starting limit strips a larger AI event before it is sent`() {
        val http = aiHttp(aiResponse(cap = "5000000"), aiResponse())
        val sut = getSut(http) { flushAt = 100 }
        sut.captureAi("\$ai_generation")
        flushAi(sut)
        takeRequest(http)

        val uuid = sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to content(6_000_000), "\$ai_model" to "gpt-5"))
        flushAi(sut)

        val event = events(takeRequest(http)).single()
        assertEquals(assertNotNull(uuid).toString(), event["uuid"])
        assertNull(event.properties()["\$ai_input"])
        assertEquals("gpt-5", event.properties()["\$ai_model"])
        assertEquals("event_too_large", event.properties()["\$ai_content_removal_reason"])
        assertTrue((event.properties()["\$ai_event_bytes_before_removal"] as Number).toLong() > 6_000_000)
    }

    @Test
    fun `a header on an error status updates the cap and the error is handled as before`() {
        listOf(400, 402, 503).forEach { status ->
            val http = aiHttp(aiResponse(cap = "5000000", code = status))
            val sut = getSut(http) { flushAt = 100 }
            sut.captureAi("\$ai_generation")
            flushAi(sut)
            takeRequest(http)

            assertEquals(5_000_000, learnedCap(), "status $status")
            // a 503 keeps the event queued for retry, the other statuses drop it
            assertEquals(if (status == 503) 1 else 0, aiQueueFiles().size, "status $status")
            sut.close()
        }
    }

    @Test
    fun `a malformed header leaves the learned cap unchanged and a missing header keeps it`() {
        val malformed = listOf("", "12MB", "-1", "0", "48000001", "1e7", "999999")
        val http = aiHttp(aiResponse(cap = "13000000"))
        malformed.forEach { http.enqueue(aiResponse(cap = it)) }
        http.enqueue(aiResponse())
        val sut = getSut(http) { flushAt = 100 }

        (listOf("13000000") + malformed + "none").forEach { _ ->
            sut.captureAi("\$ai_generation")
            flushAi(sut)
        }

        assertEquals(malformed.size + 2, http.requestCount)
        assertEquals(13_000_000, learnedCap())
    }

    @Test
    fun `the option wins over a larger learned cap`() {
        val http = aiHttp(aiResponse(cap = "12000000"), aiResponse())
        val sut =
            getSut(http) {
                flushAt = 100
                captureAiMaxEventBytes = 2_000_000
            }
        sut.captureAi("\$ai_generation")
        flushAi(sut)
        takeRequest(http)

        sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to content(3_000_000)))
        flushAi(sut)

        assertNull(events(takeRequest(http)).single().properties()["\$ai_input"])
        assertTrue(logger.warnings.none { it.contains("this project's cap") })
    }

    @Test
    fun `an option above the starting limit is used until a lower cap is learned, with one warning`() {
        val http = aiHttp(aiResponse(cap = "12000000"), aiResponse(cap = "12000000"), aiResponse())
        val sut =
            getSut(http) {
                flushAt = 100
                captureAiMaxEventBytes = 30_000_000
            }

        sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to content(20_000_000)))
        flushAi(sut)
        assertEquals(20_000_000, (events(takeRequest(http)).single().properties()["\$ai_input"] as String).length)

        sut.captureAi("\$ai_generation")
        flushAi(sut)
        takeRequest(http)
        sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to content(13_000_000)))
        flushAi(sut)

        assertNull(events(takeRequest(http)).single().properties()["\$ai_input"])
        val warnings = logger.warnings.filter { it.contains("this project's cap") }
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().contains("30000000") && warnings.single().contains("12000000"))
    }

    @Test
    fun `a queued event is sized against a cap learned before its batch is built`() {
        val http = aiHttp(aiResponse(cap = "5000000"), aiResponse())
        val sut = getSut(http) { flushAt = 100 }
        sut.captureAi("\$ai_generation")
        val uuid = sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to content(6_000_000)))

        flushAi(sut)

        takeRequest(http)
        val event = events(takeRequest(http)).single()
        assertEquals(assertNotNull(uuid).toString(), event["uuid"])
        assertNull(event.properties()["\$ai_input"])
        assertEquals("event_too_large", event.properties()["\$ai_content_removal_reason"])
    }

    @Test
    fun `an event refused for size is sent once more without its content and reported delivered`() {
        val http = httpServers.mockHttp(total = 0)
        val sut = getSut(http) { flushAt = 100 }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt", "\$ai_model" to "gpt-5")))
        http.enqueue(aiResponse(code = 200, entries = arrayOf(uuid to tooBig(limit = 5_000_000, size = 5_100_000))))
        http.enqueue(aiResponse(entries = arrayOf(uuid to "{\"result\":\"ok\"}")))

        flushAi(sut)

        val firstRequest = takeRequest(http)
        val secondRequest = takeRequest(http)
        val first = events(firstRequest).single()
        val second = events(secondRequest).single()
        assertEquals("prompt", first.properties()["\$ai_input"])
        assertEquals(uuid.toString(), second["uuid"])
        assertEquals(firstRequest.headers["PostHog-Request-Id"], secondRequest.headers["PostHog-Request-Id"])
        assertEquals("2", secondRequest.headers["PostHog-Attempt"])
        assertNull(second.properties()["\$ai_input"])
        assertEquals("gpt-5", second.properties()["\$ai_model"])
        assertEquals("event_too_large", second.properties()["\$ai_content_removal_reason"])
        assertNotNull(second.properties()["\$ai_event_bytes_before_removal"])
        assertEquals(2, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
        assertTrue(logger.messages.none { it.startsWith("Flushing failed") })
        assertTrue(logger.messages.none { it.contains("dropped") && it.contains("ai_event_too_big") }, logger.messages.toString())
        assertEquals(5_000_000, learnedCap())
    }

    @Test
    fun `an event refused for size that cannot be resent is still logged as dropped`() {
        val http = httpServers.mockHttp(total = 0)
        val sut = getSut(http) { flushAt = 100 }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_model" to "gpt-5")))
        http.enqueue(aiResponse(code = 200, entries = arrayOf(uuid to tooBig(limit = 100, size = 200))))

        flushAi(sut)

        assertEquals(1, http.requestCount)
        assertTrue(logger.messages.any { it.contains("1 dropped") && it.contains("ai_event_too_big: 1") }, logger.messages.toString())
    }

    // succeeds for the event's first write and fails every rewrite
    private fun failingRewriteEncryption(): PostHogEncryption {
        var encryptCalls = 0
        return object : PostHogEncryption {
            override fun encrypt(outputStream: OutputStream): OutputStream {
                if (++encryptCalls > 1) throw IOException("No space left on device")
                return outputStream
            }

            override fun decrypt(inputStream: InputStream): InputStream = inputStream
        }
    }

    @Test
    fun `an event refused for size is still sent without its content when its file can't be rewritten`() {
        val http = httpServers.mockHttp(total = 0)
        val sut =
            getSut(http) {
                flushAt = 100
                encryption = failingRewriteEncryption()
            }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt", "\$ai_model" to "gpt-5")))
        aiExecutor.awaitExecution()
        http.enqueue(aiResponse(code = 200, entries = arrayOf(uuid to tooBig(limit = 5_000_000, size = 5_100_000))))
        http.enqueue(aiResponse(entries = arrayOf(uuid to "{\"result\":\"ok\"}")))

        flushAi(sut)

        assertEquals(2, http.requestCount, "queue files left: ${aiQueueFiles().size}")
        takeRequest(http)
        val resent = events(takeRequest(http)).single()
        assertEquals(uuid.toString(), resent["uuid"])
        assertNull(resent.properties()["\$ai_input"])
        assertEquals("event_too_large", resent.properties()["\$ai_content_removal_reason"])
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `a 413 for one AI event still sends it without its content when its file can't be rewritten`() {
        val http = httpServers.mockHttp(total = 0)
        val sut =
            getSut(http) {
                flushAt = 100
                encryption = failingRewriteEncryption()
            }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt", "\$ai_model" to "gpt-5")))
        aiExecutor.awaitExecution()
        http.enqueue(MockResponse().setResponseCode(413))
        http.enqueue(aiResponse(entries = arrayOf(uuid to "{\"result\":\"ok\"}")))

        flushAi(sut)

        assertEquals(2, http.requestCount, "queue files left: ${aiQueueFiles().size}")
        takeRequest(http)
        val resent = events(takeRequest(http)).single()
        assertEquals(uuid.toString(), resent["uuid"])
        assertNull(resent.properties()["\$ai_input"])
        assertEquals("event_too_large", resent.properties()["\$ai_content_removal_reason"])
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `a stripped event refused for size again is dropped after exactly two sends`() {
        val http = httpServers.mockHttp(total = 0)
        val sut = getSut(http) { flushAt = 100 }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt")))
        repeat(3) { http.enqueue(aiResponse(entries = arrayOf(uuid to tooBig(limit = 100, size = 200)))) }

        flushAi(sut)
        flushAi(sut)

        assertEquals(2, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `an event without content refused for size is dropped without a resend`() {
        val http = httpServers.mockHttp(total = 0)
        val sut = getSut(http) { flushAt = 100 }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_model" to "gpt-5")))
        http.enqueue(aiResponse(entries = arrayOf(uuid to tooBig(limit = 100, size = 200))))

        flushAi(sut)
        flushAi(sut)

        assertEquals(1, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `an event refused for size and still over the limit without its content is dropped without a resend`() {
        val http = httpServers.mockHttp(total = 0)
        val sut = getSut(http) { flushAt = 100 }
        val uuid =
            assertNotNull(
                sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt", "blob" to content(1_100_000))),
            )
        http.enqueue(aiResponse(entries = arrayOf(uuid to tooBig(limit = 1_000_000, size = 1_100_100))))

        flushAi(sut)
        flushAi(sut)

        assertEquals(1, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `a 413 for one AI event sends it once more without its content`() {
        val http = aiHttp(MockResponse().setResponseCode(413), aiResponse(), MockResponse().setResponseCode(413))
        val sut = getSut(http) { flushAt = 100 }
        val uuid = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt")))

        flushAi(sut)
        val firstRequest = takeRequest(http)
        assertEquals("/i/v1/ai/events", firstRequest.path)
        assertEquals(uuid.toString(), events(firstRequest).single()["uuid"])
        val secondRequest = takeRequest(http)
        assertEquals(firstRequest.headers["PostHog-Request-Id"], secondRequest.headers["PostHog-Request-Id"])
        assertEquals("2", secondRequest.headers["PostHog-Attempt"])
        val second = events(secondRequest).single()
        assertEquals(uuid.toString(), second["uuid"])
        assertNull(second.properties()["\$ai_input"])
        assertEquals(2, http.requestCount)
        assertTrue(aiQueueFiles().isEmpty())
        assertNull(learnedCap())
    }

    @Test
    fun `a 413 for several AI events keeps their content and halves the batch as before`() {
        val http = aiHttp(MockResponse().setResponseCode(413))
        val sut = getSut(http) { flushAt = 100 }
        sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt"))
        sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt"))

        flushAi(sut)

        assertEquals(2, events(takeRequest(http)).size)
        assertEquals(1, http.requestCount)
        assertEquals(2, aiQueueFiles().size)
        assertTrue(aiQueueFiles().all { it.readText().contains("prompt") })
    }

    @Test
    fun `an event refused for size goes again with the retried events, under their request identity`() =
        mixedRetryAndRefusal(
            encrypted = false,
        )

    @Test
    fun `an encrypted event refused for size is rewritten and sent again without its content`() = mixedRetryAndRefusal(encrypted = true)

    private fun mixedRetryAndRefusal(encrypted: Boolean) {
        val http = httpServers.mockHttp(total = 0)
        val sut =
            getSut(http) {
                flushAt = 100
                if (encrypted) encryption = doublingEncryption()
            }
        val refused = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "prompt")))
        val retried = assertNotNull(sut.captureAi("\$ai_generation", properties = mapOf("\$ai_input" to "other")))
        http.enqueue(aiResponse(entries = arrayOf(refused to tooBig(limit = 100, size = 200), retried to "{\"result\":\"retry\"}")))
        http.enqueue(aiResponse(entries = arrayOf(retried to "{\"result\":\"ok\"}", refused to "{\"result\":\"ok\"}")))

        flushAi(sut)

        val first = takeRequest(http)
        assertEquals(1, http.requestCount)
        assertEquals(2, aiQueueFiles().size)
        assertTrue(logger.messages.contains("Flushed 0 of 2 AI events, keeping 2 for retry."))
        if (!encrypted) {
            val stored = aiQueueFiles().map { it.readText() }
            assertEquals(1, stored.count { it.contains("event_too_large") })
            assertTrue(stored.none { it.contains("prompt") })
        }

        // outlast the retry backoff (at most 1.25 s)
        Thread.sleep(1500)
        flushAi(sut)

        val second = takeRequest(http)
        val sent = events(second)
        assertEquals(2, http.requestCount)
        assertEquals(setOf(refused.toString(), retried.toString()), sent.map { it["uuid"] }.toSet())
        assertEquals(first.headers["PostHog-Request-Id"], second.headers["PostHog-Request-Id"])
        assertEquals("2", second.headers["PostHog-Attempt"])
        val resent = sent.single { it["uuid"] == refused.toString() }
        assertNull(resent.properties()["\$ai_input"])
        assertEquals("event_too_large", resent.properties()["\$ai_content_removal_reason"])
        assertTrue(aiQueueFiles().isEmpty())
    }

    @Test
    fun `the learned cap is not an event property and survives reset`() {
        val http = aiHttp(aiResponse(cap = "5000000"), aiResponse())
        val sut = getSut(http) { flushAt = 100 }
        sut.captureAi("\$ai_generation")
        flushAi(sut)
        takeRequest(http)

        sut.reset()
        sut.captureAi("\$ai_generation")
        flushAi(sut)

        val properties = events(takeRequest(http)).single().properties()
        assertTrue(properties.keys.none { it.contains("aiEventCap") || it.contains(PROJECT_TOKEN) })
        assertEquals(5_000_000, learnedCap())
    }
}
