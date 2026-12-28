package com.posthog.server.internal

import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogDateProvider
import com.posthog.server.CountingDispatcher
import com.posthog.server.PostHogBlockingFlagDefinitionCacheProvider
import com.posthog.server.PostHogFlagDefinitionCacheProvider
import com.posthog.server.PostHogUnresolvedFlagReason
import com.posthog.server.TestLogger
import com.posthog.server.conclusiveFlagDefinition
import com.posthog.server.createEmptyFlagsResponse
import com.posthog.server.createFlagsResponse
import com.posthog.server.createFlagsResponseWithErrors
import com.posthog.server.createFlagsResponseWithQuotaLimited
import com.posthog.server.createLocalEvaluationResponse
import com.posthog.server.createLocalEvaluationResponseFrom
import com.posthog.server.createMockHttp
import com.posthog.server.createMultipleFlagsResponse
import com.posthog.server.createTestConfig
import com.posthog.server.errorResponse
import com.posthog.server.jsonResponse
import com.posthog.server.jsonResponseWithEtag
import com.posthog.server.notModifiedResponse
import com.posthog.server.throwingFlagDefinition
import com.posthog.server.unGzip
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.StringReader
import java.io.StringWriter
import java.util.Collections
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogFeatureFlagsTest {
    private val workers = mutableListOf<Thread>()
    private val workerErrors = Collections.synchronizedList(mutableListOf<Throwable>())
    private val gates = mutableListOf<CountDownLatch>()
    private val cleanup = mutableListOf<() -> Unit>()

    private fun worker(block: () -> Unit): Thread =
        Thread {
            try {
                block()
            } catch (error: Throwable) {
                workerErrors.add(error)
            }
        }.also { workers.add(it) }

    private fun gate(): CountDownLatch = CountDownLatch(1).also { gates.add(it) }

    private fun awaitWaiting(
        thread: Thread,
        method: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state in listOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) &&
                thread.stackTrace.any { it.methodName == method }
            ) {
                return
            }
            if (!thread.isAlive) break
            Thread.yield()
        }
        assertTrue(false, "Worker did not wait inside $method: ${thread.stackTrace.toList()}")
    }

    @org.junit.After
    fun cleanUpWorkers() {
        gates.forEach { it.countDown() }
        try {
            workers.forEach { it.join(5_000) }
            assertTrue(workers.none { it.isAlive }, "Workers must terminate")
            assertTrue(workerErrors.isEmpty(), "Worker failures: $workerErrors")
        } finally {
            workers.filter { it.isAlive }.forEach { it.interrupt() }
            cleanup.asReversed().forEach { it() }
        }
    }

    @Test
    fun `failed remote records are not direct or bulk decisions`() {
        for (errorBit in listOf("true", "false", null)) {
            val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
            val server =
                createMockHttp(
                    jsonResponse(
                        """{$global"flags":{
                    "checkout":{"key":"checkout","enabled":false,"variant":"placeholder","failed":true,
                        "metadata":{"id":1,"version":1,"payload":"\"remote\""}},
                    "disabled":{"key":"disabled","enabled":false,"failed":false,"metadata":{"id":2,"version":1}}
                }}""",
                    ),
                )
            val config = createTestConfig(host = server.url("/").toString())
            val sut = PostHogFeatureFlags(config, PostHogApi(config), 60000, 100)
            try {
                repeat(2) {
                    val snapshot = sut.evaluateFlags("user", null, null, null, null, false, false)
                    assertEquals(setOf("disabled"), snapshot.flags.keys)
                }
                assertNull(sut.getFeatureFlagResult("checkout", "user", null, null, null))
                assertEquals(true, sut.getFeatureFlag("checkout", defaultValue = true, distinctId = "user"))
                assertNull(sut.getFeatureFlagPayload("checkout", distinctId = "user"))
                assertEquals(false, sut.getFeatureFlagResult("disabled", "user", null, null, null)?.enabled)
                assertEquals(setOf("disabled"), sut.getFeatureFlags("user", null, null, null)?.keys)
                val errors = sut.getFeatureFlagError("checkout", "user", null, null, null)?.split(",").orEmpty()
                assertTrue("evaluation_failed" in errors)
                assertFalse("flag_missing" in errors)
                assertEquals(errorBit == "true", "errors_while_computing_flags" in errors)
            } finally {
                sut.shutDown()
                server.shutdown()
            }
        }
    }

    @Test
    fun `typed remote records read as their legacy values`() {
        val server =
            createMockHttp(
                jsonResponse(
                    """{"flags":{
                    "string":{"key":"string","value":"blue","metadata":{"id":1,"version":1,"config_version":2}},
                    "number":{"key":"number","value":5,"metadata":{"id":2,"version":1,"config_version":2}},
                    "object":{"key":"object","value":{"a": 1},"metadata":{"id":3,"version":1,"config_version":2}},
                    "none":{"key":"none","value":null,"metadata":{"id":4,"version":1,"config_version":2}},
                    "bare":{"key":"bare","value":true},
                    "failed":{"key":"failed","value":true,"failed":true,"metadata":{"id":5,"version":1,"config_version":2,"payload":"1"}},
                    "unreadable":{"key":"unreadable","value":[],"metadata":{"id":6,"version":1,"config_version":2}}
                }}""",
                ),
            )
        val config = createTestConfig(host = server.url("/").toString())
        val sut = PostHogFeatureFlags(config, PostHogApi(config), 60000, 100)
        try {
            val expected =
                mapOf(
                    "string" to ("blue" to null),
                    "number" to (true to "5"),
                    "object" to (true to """{"a":1}"""),
                    "none" to (false to null),
                    "bare" to (true to null),
                    "unreadable" to (false to null),
                )
            for ((key, result) in expected) {
                assertEquals<Any?>(result.first, sut.getFeatureFlag(key, distinctId = "user"), key)
                assertEquals<Any?>(result.second, sut.getFeatureFlagPayload(key, distinctId = "user"), key)
            }
            assertNull(sut.getFeatureFlagResult("failed", "user", null, null, null))
            assertEquals(expected.keys, sut.getFeatureFlags("user", null, null, null)?.keys)
            assertEquals(expected.keys, sut.evaluateFlags("user", null, null, null, null, false, false).flags.keys)
            assertEquals("unknown_error", sut.getFeatureFlagError("unreadable", "user", null, null, null))
            assertNull(sut.getFeatureFlagError("none", "user", null, null, null))
            assertEquals("/flags/?v=4", server.takeRequest().path)
        } finally {
            sut.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `an unreadable remote record does not replace a locally evaluated value`() {
        val definitions =
            createLocalEvaluationResponseFrom(
                conclusiveFlagDefinition("local"),
                *listOf("needs-server", "unreadable").map { key ->
                    """{"id":2,"key":"$key","active":true,"filters":{"groups":[{
                        "properties":[{"key":"email","value":"test","operator":"exact","type":"person"}],"rollout_percentage":100
                    }]}}"""
                }.toTypedArray(),
            )
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(definitions) },
                {
                    jsonResponse(
                        """{"flags":{"local":{"value":[]},"unreadable":{"value":[]},"needs-server":{"value":"remote"}}}""",
                    )
                },
            )
        val server = MockWebServer()
        server.dispatcher = dispatcher
        server.start()
        val config = createTestConfig(host = server.url("/").toString())
        val sut =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "personal-key",
                pollerEnabled = false,
            )
        try {
            repeat(2) {
                val flags = sut.getFeatureFlags("user", null, null, null).orEmpty()
                assertEquals(true, flags["local"]?.enabled)
                assertEquals("remote", flags["needs-server"]?.variant)
                assertEquals(true, sut.getFeatureFlag("local", distinctId = "user"))
                // Inconclusive locally, so the cached record is read without another request.
                assertEquals(false, sut.getFeatureFlag("unreadable", distinctId = "user"))
                assertEquals(1, dispatcher.flagsCalls.get())
            }
        } finally {
            sut.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `all failed remote records yield empty server bulk and snapshot values`() {
        val server =
            createMockHttp(
                jsonResponse(
                    """{"flags":{"checkout":{"key":"checkout","enabled":true,"variant":"placeholder","failed":true,
                "metadata":{"id":1,"version":1,"payload":"\"placeholder\""}}}}""",
                ),
            )
        val config = createTestConfig(host = server.url("/").toString())
        val sut = PostHogFeatureFlags(config, PostHogApi(config), 60000, 100)
        try {
            assertEquals(emptySet(), sut.getFeatureFlags("user", null, null, null)?.keys)
            assertTrue(sut.evaluateFlags("user", null, null, null, null, false, false).flags.isEmpty())
            assertNull(sut.getFeatureFlagResult("checkout", "user", null, null, null))
        } finally {
            sut.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `cached failed bulk records do not reload unavailable definitions`() {
        val definitionsAvailable = AtomicBoolean(false)
        val definitions =
            createLocalEvaluationResponseFrom(
                """{"id":1,"key":"checkout","active":true,"filters":{
                    "groups":[{"properties":[],"rollout_percentage":100}],"payloads":{"true":"\"local\""}}}""",
                conclusiveFlagDefinition("disabled"),
            )
        val dispatcher =
            CountingDispatcher(
                { if (definitionsAvailable.get()) jsonResponse(definitions) else errorResponse(401, "Unauthorized") },
                {
                    jsonResponse(
                        """{"requestId":"failed-request","evaluatedAt":123,"flags":{
                            "checkout":{"key":"checkout","enabled":false,"failed":true,
                                "metadata":{"id":1,"version":2,"payload":"\"placeholder\""}},
                            "disabled":{"key":"disabled","enabled":false,
                                "metadata":{"id":2,"version":3,"payload":"\"remote\""}}
                        }}""",
                    )
                },
            )
        val server = MockWebServer()
        server.dispatcher = dispatcher
        server.start()
        val config = createTestConfig(host = server.url("/").toString())
        val sut =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "personal-key",
                pollerEnabled = false,
            )
        try {
            repeat(3) {
                val flags = sut.getFeatureFlags("user", null, null, null).orEmpty()
                assertEquals(setOf("disabled"), flags.keys)
                assertEquals(false, flags["disabled"]?.enabled)
                assertEquals("\"remote\"", flags["disabled"]?.metadata?.payload)
                assertEquals(1, dispatcher.localEvaluationCalls.get(), "Cached bulk reads must not reload definitions")
                assertEquals(1, dispatcher.flagsCalls.get())
                assertEquals("evaluation_failed", sut.getFeatureFlagError("checkout", "user", null, null, null))
                assertEquals(true, sut.getFeatureFlagDetails("checkout", "user", null, null, null)?.failed)
                assertEquals("failed-request", sut.getRequestId("user", null, null, null))
                assertEquals(123L, sut.getEvaluatedAt("user", null, null, null))
            }

            sut.getFeatureFlags("another-user", null, null, null)
            assertEquals(2, dispatcher.localEvaluationCalls.get(), "A cold context still attempts definition loading")
            assertEquals(2, dispatcher.flagsCalls.get())

            definitionsAvailable.set(true)
            sut.loadFeatureFlagDefinitions()
            assertEquals(3, dispatcher.localEvaluationCalls.get(), "Manual refresh must still recover")
            val recovered = sut.getFeatureFlags("user", null, null, null).orEmpty()
            assertEquals(true, recovered["checkout"]?.enabled)
            assertEquals("\"local\"", recovered["checkout"]?.metadata?.payload)
            assertEquals(true, recovered["disabled"]?.enabled, "Changed definitions replace the old response cache")
            assertEquals(3, dispatcher.localEvaluationCalls.get())
            assertEquals(2, dispatcher.flagsCalls.get(), "Loaded definitions recover without another remote evaluation")
            assertNull(sut.getFeatureFlagDetails("checkout", "user", null, null, null))
        } finally {
            sut.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `deprecated fallback preserves successful local pairs when remote records fail`() {
        for (errorBit in listOf("true", "false", null)) {
            for (value in listOf("true", "false", "\"blue\"")) {
                val variant = if (value == "\"blue\"") """, "multivariate":{"variants":[{"key":"blue","rollout_percentage":100}]}""" else ""
                val active = value != "false"
                val definition =
                    """{"id":1,"key":"local","active":$active,"filters":{
                        "groups":[{"properties":[],"rollout_percentage":100}]$variant,
                        "payloads":{"true":"\"local\"","false":"\"local\"","blue":"\"local\""}
                    }}"""
                val definitions =
                    localEvalResponseWithResolvableAndInconclusiveFlags()
                        .replace("\"flags\": [", "\"flags\": [$definition,")
                val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
                val server =
                    createMockHttp(
                        jsonResponse(definitions),
                        jsonResponse(
                            """{$global"flags":{
                        "local":{"key":"local","enabled":false,"variant":"placeholder","failed":true,
                            "metadata":{"id":1,"version":1,"payload":"\"remote\""}},
                        "needs-server":{"key":"needs-server","enabled":false,"failed":true,"metadata":{"id":2,"version":1}}
                    }}""",
                        ),
                    )
                val sut = manuallyLoadedFeatureFlags(server)
                val expected: Any =
                    when (value) {
                        "true" -> true
                        "false" -> false
                        else -> "blue"
                    }
                repeat(3) {
                    val flags = sut.getFeatureFlags("user", null, null, null).orEmpty()
                    assertEquals<Any?>(expected, flags["local"]?.let { it.variant ?: it.enabled }, "call=$it global=$errorBit")
                    assertEquals("\"local\"", flags["local"]?.metadata?.payload)
                    assertFalse("needs-server" in flags)
                }
                assertEquals(2, server.requestCount, "Repeated bulk reads must reuse the remote cache")
                val snapshot = sut.evaluateFlags("user", null, null, null, null, false, false)
                assertEquals<Any?>(expected, snapshot.flags["local"]?.let { it.variant ?: it.enabled })
                assertEquals("\"local\"", snapshot.flags["local"]?.metadata?.payload)
                assertFalse("needs-server" in snapshot.flags)
            }
        }
    }

    @Test
    fun `consecutive deprecated bulk calls keep healthy remote and absent key precedence`() {
        for (errorBit in listOf("true", "false", null)) {
            for (healthy in listOf(true, false)) {
                val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
                val remoteLocal =
                    if (healthy) {
                        """
                    "resolves-locally":{"key":"resolves-locally","enabled":true,"variant":"remote","failed":false,
                        "metadata":{"id":1,"version":1,"payload":"\"remote-payload\""}},
                """
                    } else {
                        ""
                    }
                val server =
                    createMockHttp(
                        jsonResponse(localEvalResponseWithResolvableAndInconclusiveFlags()),
                        jsonResponse(
                            """{$global"flags":{$remoteLocal
                        "needs-server":{"key":"needs-server","enabled":false,"failed":true,"metadata":{"id":2,"version":1}}
                    }}""",
                        ),
                    )
                val sut = manuallyLoadedFeatureFlags(server)
                repeat(3) {
                    val flags = sut.getFeatureFlags("user", null, null, null).orEmpty()
                    if (healthy) {
                        assertEquals("remote", flags["resolves-locally"]?.variant)
                        assertEquals("\"remote-payload\"", flags["resolves-locally"]?.metadata?.payload)
                    } else {
                        assertFalse("resolves-locally" in flags)
                    }
                    assertFalse("needs-server" in flags)
                }
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun `fetched regex definitions use remote fallback only when unresolved`() {
        data class Case(
            val pattern: String,
            val input: String?,
            val cohort: Boolean,
            val local: Boolean?,
            val nestedNegation: Boolean = false,
        )

        val cases =
            listOf(
                Case("a(?=b)", "ab", false, null),
                Case("^\\d+$", "١", false, null),
                Case(".*\\bbot\\b.*", "a".repeat(140), false, null),
                Case("a(?=b)", "ab", true, null),
                Case("[", "present", true, null),
                Case("[", "present", true, null, nestedNegation = true),
                Case("[", "present", false, false),
                Case("^pro$", "pro", false, true),
                Case("^pro$", "free", false, false),
                Case("^pro$", "free", true, true),
                Case("", "é", false, true),
                Case("^pro$", null, false, null),
            )
        for (operator in listOf("regex", "not_regex")) {
            for (case in cases) {
                val patternJson = createTestConfig().serializer.gson.toJson(case.pattern)
                val leaf =
                    """
                    {"key":"value","value":$patternJson,"operator":"$operator","type":"person",
                     "negation":${case.cohort && !case.nestedNegation}}
                    """.trimIndent()
                val condition =
                    if (case.cohort) {
                        """{"key":"id","value":${if (case.nestedNegation) 2 else 1},"type":"cohort","operator":"in"}"""
                    } else {
                        leaf
                    }
                val definitions =
                    """
                    {
                      "flags":[{"id":1,"key":"regex-flag","active":true,"filters":{
                        "groups":[{"properties":[$condition],"rollout_percentage":100}]
                      }}],
                      "group_type_mapping":{},
                      "cohorts":{
                        "1":{"type":"AND","values":[$leaf]},
                        "2":{"type":"AND","values":[{"key":"id","value":1,"type":"cohort","negation":true}]}
                      }
                    }
                    """.trimIndent()
                val server =
                    createMockHttp(
                        jsonResponse(definitions),
                        jsonResponse(createFlagsResponse("regex-flag", enabled = true, variant = "remote-result")),
                    )
                val config = createTestConfig(host = server.url("/").toString())
                val flags =
                    PostHogFeatureFlags(
                        config,
                        PostHogApi(config),
                        60000,
                        100,
                        localEvaluation = true,
                        personalApiKey = "test-personal-key",
                        pollerEnabled = false,
                    )
                try {
                    flags.loadFeatureFlagDefinitions()
                    val props = case.input?.let { mapOf("value" to it) } ?: emptyMap()
                    val snapshot =
                        flags.evaluateFlags(
                            distinctId = "test-user",
                            groups = null,
                            personProperties = props,
                            groupProperties = null,
                            flagKeys = listOf("regex-flag"),
                            onlyEvaluateLocally = true,
                            disableGeoip = false,
                        )
                    val label = "$operator $case"
                    if (case.local == null) {
                        assertTrue(snapshot.flags.isEmpty(), label)
                    } else {
                        assertEquals(setOf("regex-flag"), snapshot.flags.keys, label)
                    }
                    assertEquals(1, server.requestCount, "Local-only must not request /flags: $label")
                    val expected =
                        if (case.local == null) {
                            "remote-result"
                        } else if (case.pattern == "[") {
                            false
                        } else if (operator == "regex") {
                            case.local
                        } else {
                            !case.local
                        }
                    assertEquals(
                        expected,
                        flags.getFeatureFlag("regex-flag", distinctId = "test-user", personProperties = props),
                        label,
                    )
                    assertEquals(if (case.local == null) 2 else 1, server.requestCount, label)
                    assertTrue(server.takeRequest(5, TimeUnit.SECONDS)?.path?.contains("/local_evaluation") == true)
                    if (case.local == null) {
                        val request = server.takeRequest(5, TimeUnit.SECONDS)
                        assertTrue(request?.path?.startsWith("/flags/") == true, label)
                        val body = request?.body?.unGzip().orEmpty()
                        assertEquals(props.isNotEmpty(), body.contains("person_properties"), label)
                    }
                } finally {
                    flags.shutDown()
                    server.shutdown()
                }
            }
        }
    }

    @Test
    fun `getFeatureFlag returns variant when available via API`() {
        val flagsResponse = createFlagsResponse("test-flag", enabled = true, variant = "variant-a")
        val mockServer = createMockHttp(jsonResponse(flagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result =
            remoteConfig.getFeatureFlag(
                key = "test-flag",
                defaultValue = "default",
                distinctId = "test-user",
            )

        assertEquals("variant-a", result)
        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlag returns enabled when variant is null`() {
        val flagsResponse = createFlagsResponse("test-flag", enabled = true, variant = null)
        val mockServer = createMockHttp(jsonResponse(flagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result =
            remoteConfig.getFeatureFlag(
                key = "test-flag",
                defaultValue = "default",
                distinctId = "test-user",
            )

        assertEquals(true, result)
        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlag returns default value when flag not found`() {
        val flagsResponse = createEmptyFlagsResponse()
        val mockServer = createMockHttp(jsonResponse(flagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result =
            remoteConfig.getFeatureFlag(
                key = "missing-flag",
                defaultValue = "default",
                distinctId = "test-user",
            )

        assertEquals("default", result)
        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlag returns default value when getFeatureFlags returns null`() {
        val config = createTestConfig()
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        // The null distinctId will cause getFeatureFlags to return null
        val result =
            remoteConfig.getFeatureFlag(
                key = "test-flag",
                defaultValue = "default",
                distinctId = null,
            )

        assertEquals("default", result)
    }

    @Test
    fun `getFeatureFlags returns null when success response is not JSON`() {
        val mockServer = createMockHttp(MockResponse().setBody("<html>upstream error</html>"))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result = remoteConfig.getFeatureFlags(distinctId = "test-user")

        assertNull(result)
        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlagPayload returns payload when available`() {
        val flagsResponse = createFlagsResponse("test-flag", payload = "test-payload")
        val mockServer = createMockHttp(jsonResponse(flagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result =
            remoteConfig.getFeatureFlagPayload(
                key = "test-flag",
                defaultValue = "default",
                distinctId = "test-user",
            )

        assertEquals("test-payload", result)
        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlagPayload returns default value when payload is null`() {
        val flagsResponse = createFlagsResponse("test-flag", payload = null)
        val mockServer = createMockHttp(jsonResponse(flagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result =
            remoteConfig.getFeatureFlagPayload(
                key = "test-flag",
                defaultValue = "default",
                distinctId = "test-user",
            )

        assertEquals("default", result)
        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlagPayload returns default value when getFeatureFlags returns null`() {
        val config = createTestConfig()
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        // The null distinctId will cause getFeatureFlagPayload to return null
        val result =
            remoteConfig.getFeatureFlagPayload(
                key = "test-flag",
                defaultValue = "default",
                distinctId = null,
            )

        assertEquals("default", result)
    }

    @Test
    fun `getFeatureFlags returns null when distinctId is null`() {
        val logger = TestLogger()
        val config = createTestConfig(logger)
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result = remoteConfig.getFeatureFlags()

        assertNull(result)
        assertTrue(logger.containsLog("getFeatureFlags called but no distinctId available"))
    }

    @Test
    fun `getFeatureFlags returns cached flags on cache hit`() {
        val logger = TestLogger()
        val flagsResponse = createFlagsResponse("test-flag")
        val mockServer = createMockHttp(jsonResponse(flagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        // First call should fetch from API and cache
        val result1 =
            remoteConfig.getFeatureFlags(
                distinctId = "test-user",
            )

        // Second call should use cache (won't make API call)
        val result2 =
            remoteConfig.getFeatureFlags(
                distinctId = "test-user",
            )

        assertTrue(result1?.isNotEmpty() == true)
        assertEquals(result1, result2)
        assertEquals(1, mockServer.requestCount) // Only one API call should be made

        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlags handles API errors gracefully`() {
        val logger = TestLogger()
        val mockServer = createMockHttp(errorResponse(500, "Internal Server Error"))
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val result =
            remoteConfig.getFeatureFlags(
                distinctId = "test-user",
            )

        assertNull(result)
        assertTrue(logger.containsLog("Loading remote feature flags API error"))
        mockServer.shutdown()
    }

    @Test
    fun `clear logs message and empties cache`() {
        val logger = TestLogger()
        val flagsResponse = createFlagsResponse("test-flag")

        val mockServer =
            createMockHttp(
                jsonResponse(flagsResponse),
                jsonResponse(flagsResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        // Populate cache
        remoteConfig.getFeatureFlags("test-user")
        assertEquals(1, mockServer.requestCount) // One API call made

        // Clear cache
        remoteConfig.clear()
        assertTrue(logger.containsLog("Feature flags cache cleared"))

        // Next call should be cache miss again
        logger.clear()
        remoteConfig.getFeatureFlags("test-user")
        assertEquals(2, mockServer.requestCount) // Second API call made

        mockServer.shutdown()
    }

    @Test
    fun `cache differentiates between different distinctIds`() {
        val logger = TestLogger()
        val flagsResponse = createFlagsResponse("test-flag")

        val mockServer =
            createMockHttp(
                jsonResponse(flagsResponse),
                jsonResponse(flagsResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        // Different distinctIds should result in different cache entries
        val result1 = remoteConfig.getFeatureFlags("user1")
        val result2 = remoteConfig.getFeatureFlags("user2")

        assertTrue(result1?.isNotEmpty() == true)
        assertTrue(result2?.isNotEmpty() == true)
        assertEquals(2, mockServer.requestCount)

        mockServer.shutdown()
    }

    @Test
    fun `cache handles different parameter combinations`() {
        val flagsResponse = createFlagsResponse("test-flag")

        val mockServer =
            createMockHttp(
                jsonResponse(flagsResponse),
                jsonResponse(flagsResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        // Test with all parameters
        val result1 =
            remoteConfig.getFeatureFlags(
                distinctId = "test-user",
                groups = mapOf("org" to "test-org"),
                personProperties = mapOf("plan" to "premium"),
                groupProperties = mapOf("test-org" to mapOf("size" to "large")),
            )

        // Test with null parameters (different cache key)
        val result2 =
            remoteConfig.getFeatureFlags(
                distinctId = "test-user",
                groups = null,
                personProperties = null,
                groupProperties = null,
            )

        assertTrue(result1?.isNotEmpty() == true)
        assertTrue(result2?.isNotEmpty() == true)
        assertEquals(
            2,
            mockServer.requestCount,
        ) // Should have made 2 API calls for different cache keys

        mockServer.shutdown()
    }

    @Test
    fun `getFeatureFlag handles different value types correctly`() {
        // Need to manually construct this one since we need different variants
        val customFlagsResponse =
            """
            {
                "flags": {
                    "string-flag": {
                        "key": "string-flag",
                        "enabled": true,
                        "variant": "string-value",
                        "metadata": { "version": 1, "payload": null, "id": 1 },
                        "reason": { "kind": "condition_match", "condition_match_type": "Test", "condition_index": 0 }
                    },
                    "boolean-flag": {
                        "key": "boolean-flag",
                        "enabled": true,
                        "variant": null,
                        "metadata": { "version": 1, "payload": null, "id": 1 },
                        "reason": { "kind": "condition_match", "condition_match_type": "Test", "condition_index": 0 }
                    },
                    "disabled-flag": {
                        "key": "disabled-flag",
                        "enabled": false,
                        "variant": null,
                        "metadata": { "version": 1, "payload": null, "id": 1 },
                        "reason": { "kind": "condition_match", "condition_match_type": "Test", "condition_index": 0 }
                    }
                }
            }
            """.trimIndent()

        val mockServer = createMockHttp(jsonResponse(customFlagsResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val remoteConfig = PostHogFeatureFlags(config, api, 60000, 100)

        val stringResult =
            remoteConfig.getFeatureFlag("string-flag", "default", "test-user")
        val booleanResult =
            remoteConfig.getFeatureFlag("boolean-flag", false, "test-user")
        val disabledResult =
            remoteConfig.getFeatureFlag("disabled-flag", true, "test-user")

        assertEquals("string-value", stringResult)
        assertEquals(true, booleanResult)
        assertEquals(false, disabledResult)

        mockServer.shutdown()
    }

    @Test
    fun `local evaluation poller loads flag definitions`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val loadedLatch = CountDownLatch(1)
        val remoteConfig =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 30,
                onFeatureFlags = { loadedLatch.countDown() },
            )

        // Wait for poller to call onFeatureFlags callback
        val loaded = loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertTrue(loaded, "Expected onFeatureFlags callback to be called by poller")

        // Check that we made the API call
        assertTrue(
            mockServer.requestCount >= 1,
            "Expected at least 1 request, got ${mockServer.requestCount}",
        )
        assertTrue(logger.containsLog("Loading feature flags for local evaluation"))
        assertTrue(logger.containsLog("Loaded 1 feature flags for local evaluation"))

        remoteConfig.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `local evaluation carries has_experiment from flag definitions into flag details`() {
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "experiment-flag",
                hasExperiment = true,
            )

        val mockServer = createMockHttp(jsonResponse(localEvalResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val loadedLatch = CountDownLatch(1)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 30,
                onFeatureFlags = { loadedLatch.countDown() },
            )
        assertTrue(loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS))

        val result =
            featureFlags.evaluateFlags(
                distinctId = "test-user",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = true,
                disableGeoip = false,
            )

        assertEquals(true, result.flags["experiment-flag"]?.metadata?.hasExperiment)

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `local evaluation leaves has_experiment null when definitions omit it`() {
        val localEvalResponse = createLocalEvaluationResponse(flagKey = "plain-flag")

        val mockServer = createMockHttp(jsonResponse(localEvalResponse))
        val url = mockServer.url("/")

        val config = createTestConfig(host = url.toString())
        val api = PostHogApi(config)
        val loadedLatch = CountDownLatch(1)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 30,
                onFeatureFlags = { loadedLatch.countDown() },
            )
        assertTrue(loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS))

        val result =
            featureFlags.evaluateFlags(
                distinctId = "test-user",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = true,
                disableGeoip = false,
            )

        assertNull(result.flags.getValue("plain-flag").metadata.hasExperiment)

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    /**
     * Local-evaluation definitions with one flag that resolves locally (no property filters) and one
     * that is inconclusive locally (a person-property filter with no value supplied).
     */
    private fun localEvalResponseWithResolvableAndInconclusiveFlags(): String =
        """
        {
            "flags": [
                {
                    "id": 1,
                    "name": "resolves-locally",
                    "key": "resolves-locally",
                    "active": true,
                    "filters": {
                        "groups": [
                            { "properties": [], "rollout_percentage": 100 }
                        ]
                    },
                    "version": 1
                },
                {
                    "id": 2,
                    "name": "needs-server",
                    "key": "needs-server",
                    "active": true,
                    "filters": {
                        "groups": [
                            {
                                "properties": [
                                    {
                                        "key": "email",
                                        "operator": "exact",
                                        "value": "match@example.com",
                                        "type": "person"
                                    }
                                ],
                                "rollout_percentage": 100
                            }
                        ]
                    },
                    "version": 1
                }
            ],
            "group_type_mapping": {},
            "cohorts": {}
        }
        """.trimIndent()

    private fun localEvalFeatureFlags(
        mockServer: MockWebServer,
        loadedLatch: CountDownLatch,
    ): PostHogFeatureFlags {
        val config = createTestConfig(host = mockServer.url("/").toString())
        return PostHogFeatureFlags(
            config,
            PostHogApi(config),
            60000,
            100,
            localEvaluation = true,
            personalApiKey = "test-personal-key",
            pollIntervalSeconds = 3600,
            onFeatureFlags = { loadedLatch.countDown() },
        )
    }

    private fun manuallyLoadedFeatureFlags(
        mockServer: MockWebServer,
        missingFlagKeysMaxSize: Int = 1_000,
        missingFlagProbeWaitTimeoutMs: Long = 10_000,
    ): PostHogFeatureFlags {
        val config = createTestConfig(host = mockServer.url("/").toString())
        return PostHogFeatureFlags(
            config,
            PostHogApi(config),
            60000,
            100,
            localEvaluation = true,
            personalApiKey = "test-personal-key",
            pollerEnabled = false,
            missingFlagKeysMaxSize = missingFlagKeysMaxSize,
            missingFlagProbeWaitTimeoutMs = missingFlagProbeWaitTimeoutMs,
        ).also { featureFlags ->
            cleanup.add { mockServer.shutdown() }
            cleanup.add { featureFlags.shutDown() }
            featureFlags.loadFeatureFlagDefinitions()
        }
    }

    private fun evaluateMissingFlag(
        featureFlags: PostHogFeatureFlags,
        distinctId: String,
        onlyEvaluateLocally: Boolean = false,
        missingKey: String = "missing-flag",
    ): EvaluateFlagsResult =
        featureFlags.evaluateFlags(
            distinctId = distinctId,
            groups = null,
            personProperties = null,
            groupProperties = null,
            flagKeys = listOf("known-flag", missingKey),
            onlyEvaluateLocally = onlyEvaluateLocally,
            disableGeoip = false,
        )

    @Test
    fun `empty flagKeys skips caches local definitions and remote work while other scopes still evaluate`() {
        val dispatcher =
            CountingDispatcher(
                {
                    jsonResponse(
                        createLocalEvaluationResponseFrom(
                            conclusiveFlagDefinition("first-flag"),
                            conclusiveFlagDefinition("second-flag"),
                        ),
                    )
                },
                { jsonResponse(createFlagsResponse("unexpected", enabled = true)) },
            )
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()

        val config = createTestConfig(host = mockServer.url("/").toString())
        val definitionCache = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = definitionCache,
            )

        val empty =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = emptyList(),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        assertTrue(empty.flags.isEmpty())
        assertTrue(empty.locallyEvaluated.isEmpty())
        assertNull(empty.requestId)
        assertNull(empty.evaluatedAt)
        assertNull(empty.definitionsLoadedAt)
        assertNull(empty.responseError)
        assertEquals(0, definitionCache.shouldFetchCalls, "must not consult the definition cache")
        assertEquals(0, definitionCache.getCalls, "must not read cached definitions")
        assertEquals(0, dispatcher.localEvaluationCalls.get(), "must not load local definitions")
        assertEquals(0, dispatcher.flagsCalls.get(), "must not consult /flags")
        assertEquals(0, mockServer.requestCount, "must do no request-time network work")

        val all =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        val scoped =
            featureFlags.evaluateFlags(
                distinctId = "user-2",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("second-flag"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        assertEquals(setOf("first-flag", "second-flag"), all.flags.keys, "null still evaluates all flags")
        assertEquals(setOf("second-flag"), scoped.flags.keys, "a non-empty list remains exactly scoped")
        assertEquals(1, definitionCache.shouldFetchCalls, "null uses the normal definition-cache path")
        assertEquals(1, dispatcher.localEvaluationCalls.get(), "definitions load once through the normal path")
        assertEquals(0, dispatcher.flagsCalls.get(), "both normal-path evaluations resolve locally")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `evaluateFlags forwards the original scope and keeps locally resolved flags`() {
        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponseWithResolvableAndInconclusiveFlags()),
                jsonResponse(createFlagsResponse("needs-server", enabled = true)),
            )
        val loadedLatch = CountDownLatch(1)
        val featureFlags = localEvalFeatureFlags(mockServer, loadedLatch)
        assertTrue(loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS))

        val result =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("resolves-locally", "needs-server"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        // The flag that resolved in-process survives instead of being discarded on the first miss...
        assertEquals(true, result.flags["resolves-locally"]?.enabled)
        assertEquals(true, result.locallyEvaluated["resolves-locally"])
        // ...and the inconclusive flag is filled in from the /flags response.
        assertEquals(true, result.flags["needs-server"]?.enabled)
        assertEquals(false, result.locallyEvaluated["needs-server"])

        // A cached raw remote response is merged with a fresh local pass in the same way.
        val cached =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("resolves-locally", "needs-server"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        assertEquals(true, cached.locallyEvaluated["resolves-locally"])
        assertEquals(false, cached.locallyEvaluated["needs-server"])
        assertEquals(2, mockServer.requestCount)

        mockServer.takeRequest() // local_evaluation request
        val flagsRequestBody = mockServer.takeRequest().body.unGzip()
        assertTrue(flagsRequestBody.contains("\"needs-server\""))
        assertTrue(flagsRequestBody.contains("\"resolves-locally\""))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `evaluateFlags fetches requested keys missing from local definitions`() {
        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponseWithResolvableAndInconclusiveFlags()),
                jsonResponse(createFlagsResponse("remote-only", enabled = true)),
            )
        val loadedLatch = CountDownLatch(1)
        val featureFlags = localEvalFeatureFlags(mockServer, loadedLatch)
        assertTrue(loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS))

        val result =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("resolves-locally", "remote-only"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        assertEquals(true, result.flags["resolves-locally"]?.enabled)
        assertEquals(true, result.locallyEvaluated["resolves-locally"])
        assertEquals(true, result.flags["remote-only"]?.enabled)
        assertEquals(false, result.locallyEvaluated["remote-only"])

        mockServer.takeRequest() // local_evaluation request
        val flagsRequestBody = mockServer.takeRequest().body.unGzip()
        assertTrue(flagsRequestBody.contains("\"remote-only\""))
        assertTrue(flagsRequestBody.contains("\"resolves-locally\""))
        assertFalse(flagsRequestBody.contains("\"needs-server\""))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `a failed partial fallback does not suppress the legacy retry`() {
        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponseWithResolvableAndInconclusiveFlags()),
                errorResponse(500, "Internal Server Error"),
                jsonResponse(createFlagsResponse("needs-server", enabled = true)),
            )
        val loadedLatch = CountDownLatch(1)
        val featureFlags = localEvalFeatureFlags(mockServer, loadedLatch)
        assertTrue(loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS))

        val evaluation =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        assertEquals(setOf("resolves-locally"), evaluation.flags.keys)

        val legacyFlags =
            featureFlags.getFeatureFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
            )
        assertEquals(setOf("needs-server"), legacyFlags?.keys)
        assertEquals(3, mockServer.requestCount, "legacy evaluation must retry the failed fallback")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `successful partial fallback caches the raw remote response for legacy callers`() {
        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponseWithResolvableAndInconclusiveFlags()),
                jsonResponse(
                    createMultipleFlagsResponse(
                        "resolves-locally" to false,
                        "needs-server" to true,
                    ),
                ),
            )
        val loadedLatch = CountDownLatch(1)
        val featureFlags = localEvalFeatureFlags(mockServer, loadedLatch)
        assertTrue(loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS))

        val evaluation =
            featureFlags.evaluateFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        assertEquals(true, evaluation.flags["resolves-locally"]?.enabled)
        assertEquals(true, evaluation.flags["needs-server"]?.enabled)

        val legacyFlags =
            featureFlags.getFeatureFlags(
                distinctId = "user-1",
                groups = null,
                personProperties = null,
                groupProperties = null,
            )
        assertEquals(false, legacyFlags?.get("resolves-locally")?.enabled)
        assertEquals(true, legacyFlags?.get("needs-server")?.enabled)
        assertEquals(2, mockServer.requestCount, "legacy evaluation must reuse the raw remote entry")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `poller does not start when pollerEnabled is false`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 1,
                pollerEnabled = false,
            )

        // Wait to ensure poller doesn't start
        Thread.sleep(1000)

        // Verify poller did NOT start (no automatic API calls)
        assertEquals(
            0,
            mockServer.requestCount,
            "Expected poller to not start (0 requests), but got ${mockServer.requestCount}",
        )
        assertFalse(logger.containsLog("Loading feature flags for local evaluation"))

        // Manual load should still work
        featureFlags.loadFeatureFlagDefinitions()
        assertEquals(1, mockServer.requestCount, "Manual load should work when poller is disabled")
        assertTrue(logger.containsLog("Loading feature flags for local evaluation"))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions no-ops and logs without personal api key`() {
        val logger = TestLogger()
        val mockServer = createMockHttp(jsonResponse(createLocalEvaluationResponse("test-flag")))
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = null,
                pollerEnabled = false,
            )

        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(0, mockServer.requestCount)
        assertTrue(logger.containsLog("Fetching feature flag definitions requires a personal API key"))

        mockServer.shutdown()
    }

    @Test
    fun `evaluateFlags local only no-ops and logs without personal api key`() {
        val logger = TestLogger()
        val mockServer = createMockHttp(jsonResponse(createFlagsResponse("test-flag")))
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = false,
                personalApiKey = null,
            )

        val result =
            featureFlags.evaluateFlags(
                distinctId = "test-user",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = true,
                disableGeoip = false,
            )

        assertTrue(result.flags.isEmpty())
        assertEquals(0, mockServer.requestCount)
        assertTrue(logger.containsLog("Fetching feature flag definitions requires a personal API key"))

        mockServer.shutdown()
    }

    @Test
    fun `evaluateFlags falls back for requested keys with no local definition`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("known-flag")),
                jsonResponse(createFlagsResponse("typo-flag", enabled = true)),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        val result =
            featureFlags.evaluateFlags(
                distinctId = "user-123",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("known-flag", "typo-flag"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        assertEquals(setOf("known-flag", "typo-flag"), result.flags.keys)
        assertTrue(logger.containsLog("No local definition for requested flag(s) typo-flag"))
        assertEquals(2, mockServer.requestCount, "the undefined key falls back to /flags")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `clean remote omission suppresses missing key probes across identities`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("known-flag")),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        assertEquals(setOf("known-flag"), evaluateMissingFlag(featureFlags, "user-1").flags.keys)
        assertEquals(setOf("known-flag"), evaluateMissingFlag(featureFlags, "user-2").flags.keys)
        assertEquals(2, mockServer.requestCount, "only the definitions load and first probe are allowed")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `missing key knowledge evicts at capacity`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("known-flag")),
                jsonResponse(createEmptyFlagsResponse()),
                jsonResponse(createEmptyFlagsResponse()),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer, missingFlagKeysMaxSize = 1)

        evaluateMissingFlag(featureFlags, "user-1", missingKey = "missing-a")
        evaluateMissingFlag(featureFlags, "user-2", missingKey = "missing-b")
        evaluateMissingFlag(featureFlags, "user-3", missingKey = "missing-a")

        assertEquals(4, mockServer.requestCount, "the evicted key must become probe-eligible")
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `mixed scope positive response clears retained omission`() {
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    when (responseNumber.incrementAndGet()) {
                        1 -> jsonResponse(createEmptyFlagsResponse())
                        2 ->
                            jsonResponse(
                                createMultipleFlagsResponse(
                                    "previously-missing" to true,
                                    "other-missing" to true,
                                ),
                            )
                        else -> jsonResponse(createFlagsResponse("previously-missing", enabled = false))
                    }
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        evaluateMissingFlag(featureFlags, "user-1", missingKey = "previously-missing")
        val mixed =
            featureFlags.evaluateFlags(
                distinctId = "user-2",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("known-flag", "previously-missing", "other-missing"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        val afterPositive = evaluateMissingFlag(featureFlags, "user-3", missingKey = "previously-missing")

        assertEquals(true, mixed.flags["previously-missing"]?.enabled)
        assertEquals(false, afterPositive.flags["previously-missing"]?.enabled)
        assertEquals(3, dispatcher.flagsCalls.get(), "positive evidence must permit the next evaluation")
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `unscoped positive response clears retained omission`() {
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(localEvalResponseWithResolvableAndInconclusiveFlags()) },
                {
                    when (responseNumber.incrementAndGet()) {
                        1 -> jsonResponse(createEmptyFlagsResponse())
                        2 ->
                            jsonResponse(
                                createMultipleFlagsResponse(
                                    "previously-missing" to true,
                                    "needs-server" to true,
                                ),
                            )
                        else -> jsonResponse(createFlagsResponse("previously-missing", enabled = false))
                    }
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        featureFlags.evaluateFlags(
            distinctId = "user-1",
            groups = null,
            personProperties = null,
            groupProperties = null,
            flagKeys = listOf("resolves-locally", "previously-missing"),
            onlyEvaluateLocally = false,
            disableGeoip = false,
        )
        val unscoped =
            featureFlags.evaluateFlags(
                distinctId = "user-2",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        val afterPositive =
            featureFlags.evaluateFlags(
                distinctId = "user-3",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("previously-missing"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        assertEquals(true, unscoped.flags["previously-missing"]?.enabled)
        assertEquals(false, afterPositive.flags["previously-missing"]?.enabled)
        assertEquals(3, dispatcher.flagsCalls.get(), "unscoped positive evidence must permit the next evaluation")
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `delayed non-owned omission does not overwrite newer positive evidence`() {
        val delayedProbeStarted = CountDownLatch(1)
        val releaseDelayedProbe = gate()
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    when (responseNumber.incrementAndGet()) {
                        1 -> jsonResponse(createEmptyFlagsResponse())
                        2 -> {
                            delayedProbeStarted.countDown()
                            releaseDelayedProbe.await()
                            jsonResponse(createEmptyFlagsResponse())
                        }
                        3 ->
                            jsonResponse(
                                createMultipleFlagsResponse(
                                    "previously-missing" to true,
                                    "missing-b" to true,
                                ),
                            )
                        else -> jsonResponse(createFlagsResponse("previously-missing", enabled = false))
                    }
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        evaluateMissingFlag(featureFlags, "user-1", missingKey = "previously-missing")
        val delayed =
            worker {
                featureFlags.evaluateFlags(
                    distinctId = "user-2",
                    groups = null,
                    personProperties = null,
                    groupProperties = null,
                    flagKeys = listOf("known-flag", "previously-missing", "missing-a"),
                    onlyEvaluateLocally = false,
                    disableGeoip = false,
                )
            }.also { it.start() }
        assertTrue(delayedProbeStarted.await(5, TimeUnit.SECONDS))

        val positive =
            featureFlags.evaluateFlags(
                distinctId = "user-3",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("known-flag", "previously-missing", "missing-b"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        releaseDelayedProbe.countDown()
        delayed.join(5_000)
        val afterPositive = evaluateMissingFlag(featureFlags, "user-4", missingKey = "previously-missing")

        assertEquals(true, positive.flags["previously-missing"]?.enabled)
        assertFalse(delayed.isAlive)
        assertEquals(false, afterPositive.flags["previously-missing"]?.enabled)
        assertEquals(4, dispatcher.flagsCalls.get())
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `concurrent missing key calls share one clean probe`() {
        val firstProbeStarted = CountDownLatch(1)
        val releaseProbe = gate()
        val duplicateProbe = CountDownLatch(1)
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    if (responseNumber.incrementAndGet() == 1) {
                        firstProbeStarted.countDown()
                    } else {
                        duplicateProbe.countDown()
                    }
                    releaseProbe.await()
                    jsonResponse(createEmptyFlagsResponse())
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val owner = worker { runCatching { evaluateMissingFlag(featureFlags, "owner") }.exceptionOrNull()?.let(errors::add) }
        owner.start()
        assertTrue(firstProbeStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val entered = CountDownLatch(10)
        val waiters =
            (1..10).map { index ->
                worker {
                    entered.countDown()
                    runCatching { evaluateMissingFlag(featureFlags, "waiter-$index") }.exceptionOrNull()?.let(errors::add)
                }.also { it.start() }
            }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        waiters.forEach { awaitWaiting(it, "evaluateMissingFlagsRemotely") }
        val sawDuplicate = duplicateProbe.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        releaseProbe.countDown()
        (waiters + owner).forEach { it.join(5_000) }

        assertFalse(sawDuplicate)
        assertTrue(errors.isEmpty(), "unexpected errors: $errors")
        assertTrue((waiters + owner).none { it.isAlive })
        assertEquals(1, dispatcher.flagsCalls.get())
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `interrupted waiter does not start a duplicate probe`() {
        val firstProbeStarted = CountDownLatch(1)
        val releaseFirstProbe = gate()
        val duplicateProbe = CountDownLatch(1)
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    if (responseNumber.incrementAndGet() == 1) {
                        firstProbeStarted.countDown()
                        releaseFirstProbe.await()
                    } else {
                        duplicateProbe.countDown()
                    }
                    jsonResponse(createEmptyFlagsResponse())
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)
        val owner = worker { evaluateMissingFlag(featureFlags, "owner") }.also { it.start() }
        assertTrue(firstProbeStarted.await(5, TimeUnit.SECONDS))
        val waiterEntered = CountDownLatch(1)
        val waiter =
            worker {
                waiterEntered.countDown()
                val result = evaluateMissingFlag(featureFlags, "waiter")
                assertEquals(setOf("known-flag"), result.flags.keys)
                assertTrue(Thread.currentThread().isInterrupted)
            }.also { it.start() }
        assertTrue(waiterEntered.await(5, TimeUnit.SECONDS))
        awaitWaiting(waiter, "evaluateMissingFlagsRemotely")

        waiter.interrupt()
        waiter.join(5_000)
        val startedDuplicate = duplicateProbe.await(500, TimeUnit.MILLISECONDS)
        releaseFirstProbe.countDown()
        owner.join(5_000)

        assertFalse(startedDuplicate)
        assertFalse(waiter.isAlive)
        assertFalse(owner.isAlive)
        assertEquals(1, dispatcher.flagsCalls.get())
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `timed out waiter does not block indefinitely or start a duplicate probe`() {
        val firstProbeStarted = CountDownLatch(1)
        val releaseFirstProbe = gate()
        val duplicateProbe = CountDownLatch(1)
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    if (responseNumber.incrementAndGet() == 1) {
                        firstProbeStarted.countDown()
                        releaseFirstProbe.await()
                    } else {
                        duplicateProbe.countDown()
                    }
                    jsonResponse(createEmptyFlagsResponse())
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer, missingFlagProbeWaitTimeoutMs = 100)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val owner =
            worker {
                runCatching { evaluateMissingFlag(featureFlags, "owner") }.exceptionOrNull()?.let(errors::add)
            }.also { it.start() }
        assertTrue(firstProbeStarted.await(5, TimeUnit.SECONDS))
        val waiter =
            worker {
                runCatching { evaluateMissingFlag(featureFlags, "waiter") }.exceptionOrNull()?.let(errors::add)
            }.also { it.start() }

        waiter.join(5_000)
        val ownerWasStillInFlight = owner.isAlive
        val startedDuplicate = duplicateProbe.await(500, TimeUnit.MILLISECONDS)
        releaseFirstProbe.countDown()
        owner.join(5_000)

        assertFalse(waiter.isAlive)
        assertTrue(ownerWasStillInFlight)
        assertFalse(startedDuplicate)
        assertFalse(owner.isAlive)
        assertTrue(errors.isEmpty(), "unexpected errors: $errors")
        assertEquals(1, dispatcher.flagsCalls.get())
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `unrelated missing keys probe concurrently`() {
        val probesStarted = CountDownLatch(2)
        val releaseProbes = gate()
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    probesStarted.countDown()
                    releaseProbes.await()
                    jsonResponse(createEmptyFlagsResponse())
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)
        val callers =
            listOf("missing-a", "missing-b").map { key ->
                worker { evaluateMissingFlag(featureFlags, "user-$key", missingKey = key) }.also { it.start() }
            }

        val ranConcurrently = probesStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)
        releaseProbes.countDown()
        callers.forEach { it.join(5_000) }

        assertTrue(ranConcurrently)
        assertTrue(callers.none { it.isAlive })
        assertEquals(2, dispatcher.flagsCalls.get())
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `failed owner coalesces waiters behind one retry`() {
        val firstProbeStarted = CountDownLatch(1)
        val releaseFirst = gate()
        val retryStarted = CountDownLatch(1)
        val extraRetry = CountDownLatch(1)
        val releaseRetry = gate()
        val responseNumber = AtomicInteger(0)
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(createLocalEvaluationResponse("known-flag")) },
                {
                    when (responseNumber.incrementAndGet()) {
                        1 -> {
                            firstProbeStarted.countDown()
                            releaseFirst.await()
                            errorResponse(500, "Internal Server Error")
                        }
                        2 -> {
                            retryStarted.countDown()
                            releaseRetry.await()
                            jsonResponse(createEmptyFlagsResponse())
                        }
                        else -> {
                            extraRetry.countDown()
                            jsonResponse(createEmptyFlagsResponse())
                        }
                    }
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)
        val owner = worker { evaluateMissingFlag(featureFlags, "failed-owner") }.also { it.start() }
        assertTrue(firstProbeStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val entered = CountDownLatch(8)
        val waiters =
            (1..8).map { index ->
                worker {
                    entered.countDown()
                    evaluateMissingFlag(featureFlags, "retry-waiter-$index")
                }.also { it.start() }
            }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        waiters.forEach { awaitWaiting(it, "evaluateMissingFlagsRemotely") }

        releaseFirst.countDown()
        val retried = retryStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)
        val sawExtraRetry = extraRetry.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        releaseRetry.countDown()
        (waiters + owner).forEach { it.join(5_000) }

        assertTrue(retried)
        assertFalse(sawExtraRetry)
        assertTrue((waiters + owner).none { it.isAlive })
        assertEquals(2, dispatcher.flagsCalls.get())
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `refresh invalidates an in-flight probe generation`() {
        val oldProbeStarted = CountDownLatch(1)
        val releaseOldProbe = gate()
        val newProbeStarted = CountDownLatch(1)
        val releaseNewProbe = gate()
        val flagsCalls = AtomicInteger(0)
        val definitions = createLocalEvaluationResponse("known-flag")
        val dispatcher =
            CountingDispatcher(
                { jsonResponse(definitions) },
                {
                    if (flagsCalls.incrementAndGet() == 1) {
                        oldProbeStarted.countDown()
                        releaseOldProbe.await()
                    } else {
                        newProbeStarted.countDown()
                        releaseNewProbe.await()
                    }
                    jsonResponse(createEmptyFlagsResponse())
                },
            )
        val mockServer =
            MockWebServer().apply {
                this.dispatcher = dispatcher
                start()
            }
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)
        val owner = worker { evaluateMissingFlag(featureFlags, "old-owner") }.also { it.start() }
        assertTrue(oldProbeStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val waiter = worker { evaluateMissingFlag(featureFlags, "new-waiter") }.also { it.start() }
        awaitWaiting(waiter, "evaluateMissingFlagsRemotely")

        featureFlags.loadFeatureFlagDefinitions()
        val newGenerationProbed = newProbeStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)
        releaseNewProbe.countDown()
        releaseOldProbe.countDown()
        owner.join(5_000)
        waiter.join(5_000)

        assertTrue(newGenerationProbed)
        assertTrue(owner.isAlive.not() && waiter.isAlive.not())
        assertEquals(2, flagsCalls.get())
        evaluateMissingFlag(featureFlags, "after-refresh")
        assertEquals(2, flagsCalls.get(), "the new generation should retain its clean omission")
        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `modified definitions refresh clears missing key suppression and bypasses identity cache`() {
        val definitions = createLocalEvaluationResponse("known-flag")
        val mockServer =
            createMockHttp(
                jsonResponse(definitions),
                jsonResponse(createEmptyFlagsResponse()),
                jsonResponse(definitions),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        evaluateMissingFlag(featureFlags, "user-1")
        featureFlags.loadFeatureFlagDefinitions()
        evaluateMissingFlag(featureFlags, "user-1")

        assertEquals(4, mockServer.requestCount, "the first call after refresh must make a new probe")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `not modified definitions refresh clears missing key suppression`() {
        val definitions = createLocalEvaluationResponse("known-flag")
        val mockServer =
            createMockHttp(
                jsonResponseWithEtag(definitions, "\"etag-v1\""),
                jsonResponse(createEmptyFlagsResponse()),
                notModifiedResponse("\"etag-v1\""),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        evaluateMissingFlag(featureFlags, "user-1")
        featureFlags.loadFeatureFlagDefinitions()
        evaluateMissingFlag(featureFlags, "user-1")

        assertEquals(4, mockServer.requestCount, "a 304 must permit a new probe")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `failed definitions refresh preserves missing key suppression`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("known-flag")),
                jsonResponse(createEmptyFlagsResponse()),
                errorResponse(500, "Internal Server Error"),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        val first = evaluateMissingFlag(featureFlags, "user-1")
        featureFlags.loadFeatureFlagDefinitions()
        evaluateMissingFlag(featureFlags, "user-2")

        assertEquals(setOf("known-flag"), first.flags.keys)
        assertEquals(3, mockServer.requestCount, "a failed refresh must not permit another probe")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `failed and inconclusive responses allow the same identity to retry`() {
        val responses =
            listOf(
                "HTTP failure" to errorResponse(500, "Internal Server Error"),
                "quota limit" to jsonResponse(createFlagsResponseWithQuotaLimited()),
                "computation error" to jsonResponse(createFlagsResponseWithErrors()),
            )

        for ((name, firstResponse) in responses) {
            val mockServer =
                createMockHttp(
                    jsonResponse(createLocalEvaluationResponse("known-flag")),
                    firstResponse,
                    jsonResponse(createFlagsResponse("missing-flag", enabled = true)),
                )
            val featureFlags = manuallyLoadedFeatureFlags(mockServer)

            val first = evaluateMissingFlag(featureFlags, "user-1")
            val retried = evaluateMissingFlag(featureFlags, "user-1")

            assertFalse(first.flags.containsKey("missing-flag"))
            assertEquals(true, retried.flags["missing-flag"]?.enabled, "$name must not suppress the retry")
            assertEquals(3, mockServer.requestCount, "$name must allow the same identity to retry")
            featureFlags.shutDown()
            mockServer.shutdown()
        }
    }

    @Test
    fun `remotely returned key uses the identity cache until a clean response omits it`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("known-flag")),
                jsonResponse(createFlagsResponse("remote-only", enabled = true)),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)

        val first = evaluateMissingFlag(featureFlags, "user-1", missingKey = "remote-only")
        val cached = evaluateMissingFlag(featureFlags, "user-1", missingKey = "remote-only")
        assertEquals(2, mockServer.requestCount, "the same identity should reuse the returned flag")

        val second = evaluateMissingFlag(featureFlags, "user-2", missingKey = "remote-only")
        val suppressed = evaluateMissingFlag(featureFlags, "user-3", missingKey = "remote-only")

        assertEquals(true, first.flags["remote-only"]?.enabled)
        assertEquals(true, cached.flags["remote-only"]?.enabled)
        assertFalse(second.flags.containsKey("remote-only"))
        assertFalse(suppressed.flags.containsKey("remote-only"))
        assertEquals(3, mockServer.requestCount, "the clean omission should suppress later probes")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `known remote and brand new keys share one scoped fallback`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("known-flag")),
                jsonResponse(createFlagsResponse("remote-only", enabled = true)),
                jsonResponse(
                    createMultipleFlagsResponse(
                        "remote-only" to true,
                        "brand-new" to true,
                    ),
                ),
            )
        val featureFlags = manuallyLoadedFeatureFlags(mockServer)
        evaluateMissingFlag(featureFlags, "user-1", missingKey = "remote-only")

        val mixed =
            featureFlags.evaluateFlags(
                distinctId = "user-2",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("known-flag", "remote-only", "brand-new"),
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )

        assertEquals(setOf("known-flag", "remote-only", "brand-new"), mixed.flags.keys)
        assertEquals(3, mockServer.requestCount, "both missing keys should share one fallback")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `shared definition cache refresh clears missing key suppression`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createEmptyFlagsResponse()),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val config = createTestConfig(host = mockServer.url("/").toString())
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "known-flag"),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        evaluateMissingFlag(featureFlags, "user-1")
        featureFlags.loadFeatureFlagDefinitions()
        evaluateMissingFlag(featureFlags, "user-1")

        assertEquals(2, mockServer.requestCount, "a shared-cache refresh must permit a new probe")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `local only evaluation omits missing requested keys without remote fallback`() {
        val mockServer = createMockHttp(jsonResponse(createLocalEvaluationResponse("known-flag")))
        val config = createTestConfig(host = mockServer.url("/").toString())
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        val result =
            featureFlags.evaluateFlags(
                distinctId = "user-123",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = listOf("known-flag", "typo-flag"),
                onlyEvaluateLocally = true,
                disableGeoip = false,
            )

        assertEquals(setOf("known-flag"), result.flags.keys)
        assertEquals(1, mockServer.requestCount, "only the definitions load is allowed")

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `local only evaluation logs the experience continuity flags it omits`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(
                jsonResponse(
                    createLocalEvaluationResponseFrom(
                        conclusiveFlagDefinition("local-flag"),
                        conclusiveFlagDefinition("continuity-flag", ensureExperienceContinuity = true),
                    ),
                ),
            )
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        val result =
            featureFlags.evaluateFlags(
                distinctId = "user-123",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = true,
                disableGeoip = false,
            )

        assertEquals(setOf("local-flag"), result.flags.keys)
        assertEquals(1, mockServer.requestCount, "only the definitions load is allowed")
        assertTrue(logger.containsLog("Local-only evaluation omitted flag(s) continuity-flag"))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `definitions that fail to load are not re-fetched on every evaluateFlags call`() {
        // A personal API key that always fails never sets `definitionsLoaded`, so nothing but the
        // cached result stops every call re-attempting a blocking /local_evaluation load. The
        // poller is off so the only requests counted are the ones evaluateFlags itself makes.
        val dispatcher =
            CountingDispatcher(
                { errorResponse(401, "Unauthorized") },
                { jsonResponse(createFlagsResponse("remote-flag", enabled = true)) },
            )
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()

        val config = createTestConfig(TestLogger(), mockServer.url("/").toString())
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        fun evaluate(onlyEvaluateLocally: Boolean) =
            featureFlags.evaluateFlags(
                distinctId = "user-123",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = onlyEvaluateLocally,
                disableGeoip = false,
            )

        evaluate(onlyEvaluateLocally = false)
        val definitionRequestsAfterFirstCall = dispatcher.localEvaluationCalls.get()
        assertEquals(1, definitionRequestsAfterFirstCall)

        // Both modes must be shielded, since callers interleave them for one identity.
        repeat(4) {
            evaluate(onlyEvaluateLocally = true)
            evaluate(onlyEvaluateLocally = false)
        }

        assertEquals(
            definitionRequestsAfterFirstCall,
            dispatcher.localEvaluationCalls.get(),
            "repeat calls must not each re-attempt a blocking definitions load",
        )
        assertEquals(1, dispatcher.flagsCalls.get())

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `onlyEvaluateLocally returns empty rather than cached remote flags when definitions are unavailable`() {
        // Skipping the definitions re-load must not turn into serving the cache entry, or a
        // local-only pass would answer with remote values.
        val dispatcher =
            CountingDispatcher(
                { errorResponse(401, "Unauthorized") },
                { jsonResponse(createFlagsResponse("remote-flag", enabled = true)) },
            )
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()

        val config = createTestConfig(TestLogger(), mockServer.url("/").toString())
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        val remote =
            featureFlags.evaluateFlags(
                distinctId = "user-123",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = false,
                disableGeoip = false,
            )
        assertEquals(setOf("remote-flag"), remote.flags.keys, "the cache now holds a remote success")

        val localOnly =
            featureFlags.evaluateFlags(
                distinctId = "user-123",
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = true,
                disableGeoip = false,
            )

        assertTrue(localOnly.flags.isEmpty(), "a local-only snapshot must never carry remote values")
        assertEquals(
            1,
            dispatcher.localEvaluationCalls.get(),
            "the cache entry must also stop the local-only call re-attempting a definitions load",
        )

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `poller starts when pollerEnabled is true (default)`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val loadedLatch = CountDownLatch(1)

        // Create with default pollerEnabled (should be true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 1,
                onFeatureFlags = { loadedLatch.countDown() },
                // pollerEnabled defaults to true - not specified
            )

        // Wait for poller to call onFeatureFlags callback
        val loaded = loadedLatch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertTrue(loaded, "Expected onFeatureFlags callback to be called by poller")

        // Verify poller started and made API call
        assertTrue(
            mockServer.requestCount >= 1,
            "Expected poller to start and make at least 1 request, got ${mockServer.requestCount}",
        )
        assertTrue(logger.containsLog("Loading feature flags for local evaluation"))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `group-based flag evaluates correctly when group is provided`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "org-feature",
                aggregationGroupTypeIndex = 2,
            )

        // Mock both local evaluation endpoint and regular flags endpoint
        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
            )

        val result =
            featureFlags.getFeatureFlag(
                key = "org-feature",
                defaultValue = false,
                distinctId = "user-123",
                groups = mapOf("organization" to "org-456"),
            )

        // This fixture has no property filters: it tests group presence and mapping only.
        // Debug logging
        if (result != true) {
            println("Logger output: ${logger.logs.joinToString("\n")}")
        }

        assertEquals(true, result)
        assertTrue(logger.containsLog("Local evaluation successful"))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `group presence operators use properties for the matching group type`() {
        for ((operator, expected) in mapOf("is_set" to true, "is_not_set" to false)) {
            val flagKey = "group-$operator"
            val localEvalResponse =
                """
                {
                    "flags": [
                        {
                            "id": 1,
                            "name": "$flagKey",
                            "key": "$flagKey",
                            "active": true,
                            "filters": {
                                "aggregation_group_type_index": 2,
                                "groups": [
                                    {
                                        "properties": [
                                            {
                                                "key": "plan",
                                                "value": "$operator",
                                                "operator": "$operator",
                                                "type": "person",
                                                "negation": false
                                            }
                                        ],
                                        "rollout_percentage": 100
                                    }
                                ]
                            },
                            "version": 1
                        }
                    ],
                    "group_type_mapping": { "2": "organization" },
                    "cohorts": {}
                }
                """.trimIndent()
            val logger = TestLogger()
            val mockServer =
                createMockHttp(
                    jsonResponse(localEvalResponse),
                    jsonResponse(createEmptyFlagsResponse()),
                )
            val config = createTestConfig(logger, mockServer.url("/").toString())
            val featureFlags =
                PostHogFeatureFlags(
                    config,
                    PostHogApi(config),
                    60000,
                    100,
                    localEvaluation = true,
                    personalApiKey = "test-personal-key",
                )

            val result =
                featureFlags.getFeatureFlag(
                    key = flagKey,
                    defaultValue = null,
                    distinctId = "user-123",
                    groups = mapOf("organization" to "org-456"),
                    groupProperties = mapOf("organization" to mapOf("plan" to null)),
                )

            assertEquals(expected, result)
            assertTrue(logger.containsLog("Local evaluation successful"))

            featureFlags.shutDown()
            mockServer.shutdown()
        }
    }

    @Test
    fun `group-based flag returns false when required group is missing`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "org-feature",
                aggregationGroupTypeIndex = 2,
            )

        // Add fallback response in case local evaluation fails
        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
            )

        // Call without the required "organization" group
        val result =
            featureFlags.getFeatureFlag(
                key = "org-feature",
                defaultValue = "default",
                distinctId = "user-123",
                groups = null,
            )

        // Debug logging
        if (result != false) {
            println("Logger output: ${logger.logs.joinToString("\n")}")
        }

        assertEquals(false, result)
        assertTrue(logger.containsLog("Can't compute group flag 'org-feature' without group 'organization'"))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `group-based flag falls back to API when group type index is unknown`() {
        val logger = TestLogger()
        // Create flag with unknown group type index (99 doesn't exist in groupTypeMapping)
        val localEvalResponse =
            """
            {
                "flags": [
                    {
                        "id": 1,
                        "name": "org-feature",
                        "key": "org-feature",
                        "active": true,
                        "filters": {
                            "aggregation_group_type_index": 99,
                            "groups": [
                                {
                                    "properties": [],
                                    "rollout_percentage": 100
                                }
                            ]
                        },
                        "version": 1
                    }
                ],
                "group_type_mapping": {
                    "0": "account",
                    "2": "organization"
                },
                "cohorts": {}
            }
            """.trimIndent()

        val apiFlagsResponse = createFlagsResponse("org-feature", enabled = true)

        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
                jsonResponse(apiFlagsResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        cleanup.add { mockServer.shutdown() }
        cleanup.add { remoteConfig.shutDown() }
        remoteConfig.loadFeatureFlagDefinitions()

        val result =
            remoteConfig.getFeatureFlag(
                key = "org-feature",
                defaultValue = false,
                distinctId = "user-123",
            )

        // Should fall back to API and get true
        assertEquals(true, result)
        assertTrue(logger.containsLog("Unknown group type index 99"))
        assertTrue(logger.containsLog("Local evaluation inconclusive"))

        remoteConfig.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `person-based flag still works with local evaluation`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "person-feature",
                aggregationGroupTypeIndex = null,
            )

        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        cleanup.add { mockServer.shutdown() }
        cleanup.add { remoteConfig.shutDown() }
        remoteConfig.loadFeatureFlagDefinitions()

        val result =
            remoteConfig.getFeatureFlag(
                key = "person-feature",
                defaultValue = false,
                distinctId = "user-123",
                personProperties = mapOf("email" to "test@example.com"),
            )

        assertEquals(true, result)
        assertTrue(logger.containsLog("Local evaluation successful"))

        remoteConfig.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `distinct_id is available for local evaluation only`() {
        val logger = TestLogger()
        val localEvalResponse =
            """
            {
                "flags": [
                    {
                        "id": 1,
                        "name": "distinct-id-feature",
                        "key": "distinct-id-feature",
                        "active": true,
                        "filters": {
                            "groups": [
                                {
                                    "properties": [
                                        {
                                            "key": "distinct_id",
                                            "operator": "exact",
                                            "value": "user-123",
                                            "type": "person"
                                        }
                                    ],
                                    "rollout_percentage": 100
                                }
                            ]
                        },
                        "version": 1
                    }
                ],
                "group_type_mapping": {},
                "cohorts": {}
            }
            """.trimIndent()

        val mockServer =
            createMockHttp(
                jsonResponse(localEvalResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val remoteConfig =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        cleanup.add { mockServer.shutdown() }
        cleanup.add { remoteConfig.shutDown() }
        remoteConfig.loadFeatureFlagDefinitions()

        val personProperties = mapOf<String, Any?>("region" to "USA")
        val result =
            remoteConfig.getFeatureFlag(
                key = "distinct-id-feature",
                defaultValue = false,
                distinctId = "user-123",
                personProperties = personProperties,
            )

        assertEquals(true, result)
        assertEquals(mapOf("region" to "USA"), personProperties)
        assertEquals(1, mockServer.requestCount, "local evaluation should not fall back to /flags")

        remoteConfig.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions overwrites existing definitions on reload`() {
        val logger = TestLogger()

        // Create first response with "flag-v1"
        val firstResponse =
            createLocalEvaluationResponse(
                flagKey = "flag-v1",
                aggregationGroupTypeIndex = null,
            )

        // Create second response with "flag-v2" only (no flag-v1)
        val secondResponse =
            createLocalEvaluationResponse(
                flagKey = "flag-v2",
                aggregationGroupTypeIndex = null,
            )

        val mockServer =
            createMockHttp(
                jsonResponse(firstResponse),
                jsonResponse(secondResponse),
                jsonResponse(secondResponse),
            )
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        cleanup.add { mockServer.shutdown() }
        cleanup.add { featureFlags.shutDown() }
        featureFlags.loadFeatureFlagDefinitions()

        // Verify first flag is available before reload
        val firstResult =
            featureFlags.getFeatureFlag(
                key = "flag-v1",
                defaultValue = false,
                distinctId = "test-user",
            )
        assertEquals(true, firstResult)

        // Load second set of definitions (should overwrite first with flag-v2)
        featureFlags.loadFeatureFlagDefinitions()

        // Verify second flag is now available
        val secondResult =
            featureFlags.getFeatureFlag(
                key = "flag-v2",
                defaultValue = false,
                distinctId = "test-user",
            )
        assertEquals(true, secondResult)

        // Verify first flag is no longer available (was overwritten)
        val firstResultAfterReload =
            featureFlags.getFeatureFlag(
                key = "flag-v1",
                defaultValue = false,
                distinctId = "test-user",
            )
        assertEquals(false, firstResultAfterReload)

        // Initial load and explicit reload must both fetch definitions.
        assertTrue(
            mockServer.requestCount >= 2,
            "Expected at least 2 requests, got ${mockServer.requestCount}",
        )
        assertTrue(logger.containsLog("Loading feature flags for local evaluation"))
        assertTrue(logger.containsLog("Loaded 1 feature flags for local evaluation"))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `concurrent initial loads only make one API request`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val requestStarted = CountDownLatch(1)
        val releaseResponse = gate()
        val mockServer = MockWebServer()
        mockServer.dispatcher =
            CountingDispatcher({
                requestStarted.countDown()
                check(releaseResponse.await(10, TimeUnit.SECONDS))
                jsonResponse(localEvalResponse)
            }, { jsonResponse(createEmptyFlagsResponse()) })
        mockServer.start()
        cleanup.add { mockServer.shutdown() }
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)

        // Create instance and immediately try to use it
        // This simulates the race condition where poller (starts immediately at delay=0)
        // and first flag evaluation both try to load definitions concurrently
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
            )

        cleanup.add { featureFlags.shutDown() }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS), "Poller must own the initial load")
        val caller =
            worker {
                assertEquals(true, featureFlags.getFeatureFlag("test-flag", false, "test-user"))
            }.also { it.start() }
        awaitWaiting(caller, "loadFeatureFlagDefinitions")
        releaseResponse.countDown()
        caller.join(5_000)
        assertFalse(caller.isAlive)

        // Critical assertion: only 1 API request should have been made
        // The second thread should have waited for the first to complete
        assertEquals(
            1,
            mockServer.requestCount,
            "Expected exactly 1 API request due to concurrent load deduplication, got ${mockServer.requestCount}",
        )

        assertTrue(logger.containsLog("Definitions loaded by another thread, skipping duplicate request"))

        featureFlags.shutDown()
        mockServer.shutdown()
    }

    @Test
    fun `multiple concurrent loadFeatureFlagDefinitions calls make only one API request`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val requestStarted = CountDownLatch(1)
        val releaseResponse = gate()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestStarted.countDown()
                    check(releaseResponse.await(10, TimeUnit.SECONDS))
                    return MockResponse()
                        .setResponseCode(200)
                        .setBody(localEvalResponse)
                }
            }
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()
        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        cleanup.add { mockServer.shutdown() }
        cleanup.add { featureFlags.shutDown() }
        val threadCount = 5
        val owner = worker { featureFlags.loadFeatureFlagDefinitions() }.also { it.start() }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        val waiters =
            List(threadCount - 1) {
                worker { featureFlags.loadFeatureFlagDefinitions() }.also { it.start() }
            }
        waiters.forEach { awaitWaiting(it, "loadFeatureFlagDefinitions") }
        releaseResponse.countDown()
        val threads = waiters + owner
        threads.forEach { it.join(5_000) }

        // All threads should have completed successfully
        threads.forEach { thread ->
            assertFalse(
                thread.isAlive,
                "Thread should have completed",
            )
        }

        // Critical assertion: only 1 API request despite 5 concurrent calls
        assertEquals(
            1,
            mockServer.requestCount,
            "Expected exactly 1 API request from $threadCount concurrent calls, got ${mockServer.requestCount}",
        )

        // Verify definitions were loaded
        val result = featureFlags.getFeatureFlag("test-flag", false, "test-user")
        assertEquals(true, result)

        // Verify logging shows threads waited
        val skipCount = logger.logs.count { it.contains("Definitions loaded by another thread") }
        assertTrue(
            skipCount >= threadCount - 1,
            "Expected at least ${threadCount - 1} threads to skip duplicate request, but only $skipCount did",
        )

        mockServer.shutdown()
    }

    @Test
    fun `local evaluation sends ETag on subsequent requests`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer = MockWebServer()
        mockServer.start()

        // First response with ETag
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"abc123\""))
        // Second response is 304 Not Modified
        mockServer.enqueue(notModifiedResponse("\"abc123\""))

        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        // First load - should receive ETag
        featureFlags.loadFeatureFlagDefinitions()

        // Second load - should send If-None-Match and receive 304
        featureFlags.loadFeatureFlagDefinitions()

        // Verify we made 2 requests
        assertEquals(2, mockServer.requestCount)

        // Verify the second request included the If-None-Match header
        mockServer.takeRequest() // First request
        val secondRequest = mockServer.takeRequest()
        assertEquals("\"abc123\"", secondRequest.getHeader("If-None-Match"))

        // Verify we logged the 304 response
        assertTrue(logger.containsLog("Feature flags not modified"))

        mockServer.shutdown()
    }

    @Test
    fun `local evaluation uses cached data on 304 Not Modified`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer = MockWebServer()
        mockServer.start()

        // First response with ETag
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"abc123\""))
        // Second response is 304 Not Modified
        mockServer.enqueue(notModifiedResponse("\"abc123\""))

        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        // First load
        featureFlags.loadFeatureFlagDefinitions()

        // Verify flag works after first load
        val result1 =
            featureFlags.getFeatureFlag(
                key = "test-flag",
                defaultValue = false,
                distinctId = "test-user",
            )
        assertEquals(true, result1)

        // Second load - gets 304, should still use cached data
        featureFlags.loadFeatureFlagDefinitions()

        // Verify flag still works after 304
        val result2 =
            featureFlags.getFeatureFlag(
                key = "test-flag",
                defaultValue = false,
                distinctId = "test-user",
            )
        assertEquals(true, result2)

        mockServer.shutdown()
    }

    @Test
    fun `local evaluation clears ETag on error`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer = MockWebServer()
        mockServer.start()

        // First response with ETag
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"abc123\""))
        // Second response is an error
        mockServer.enqueue(errorResponse(500, "Internal Server Error"))
        // Third response - should NOT have If-None-Match since ETag was cleared
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"def456\""))

        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        // First load - gets ETag
        featureFlags.loadFeatureFlagDefinitions()

        // Second load - gets error, should clear ETag
        featureFlags.loadFeatureFlagDefinitions()

        // Third load - should NOT send If-None-Match
        featureFlags.loadFeatureFlagDefinitions()

        // Verify we made 3 requests
        assertEquals(3, mockServer.requestCount)

        // Verify the third request did NOT include If-None-Match (ETag was cleared on error)
        mockServer.takeRequest() // First request
        mockServer.takeRequest() // Second request (error)
        val thirdRequest = mockServer.takeRequest()
        assertNull(thirdRequest.getHeader("If-None-Match"))

        mockServer.shutdown()
    }

    @Test
    fun `clear also clears ETag`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer = MockWebServer()
        mockServer.start()

        // First response with ETag
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"abc123\""))
        // Second response after clear - should NOT have If-None-Match
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"def456\""))

        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        // First load - gets ETag
        featureFlags.loadFeatureFlagDefinitions()

        // Clear cache and ETag
        featureFlags.clear()

        // Second load - should NOT send If-None-Match
        featureFlags.loadFeatureFlagDefinitions()

        // Verify we made 2 requests
        assertEquals(2, mockServer.requestCount)

        // Verify the second request did NOT include If-None-Match (ETag was cleared)
        mockServer.takeRequest() // First request
        val secondRequest = mockServer.takeRequest()
        assertNull(secondRequest.getHeader("If-None-Match"))

        mockServer.shutdown()
    }

    @Test
    fun `ETag polling reduces bandwidth when flags unchanged`() {
        val logger = TestLogger()
        val localEvalResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag",
                aggregationGroupTypeIndex = null,
            )

        val mockServer = MockWebServer()
        mockServer.start()

        // First response with ETag and full body
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"etag-v1\""))
        // Subsequent responses are 304 Not Modified (no body, minimal bandwidth)
        mockServer.enqueue(notModifiedResponse("\"etag-v1\""))
        mockServer.enqueue(notModifiedResponse("\"etag-v1\""))
        mockServer.enqueue(notModifiedResponse("\"etag-v1\""))

        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        // Load multiple times
        repeat(4) {
            featureFlags.loadFeatureFlagDefinitions()
        }

        // Verify we made 4 requests
        assertEquals(4, mockServer.requestCount)

        // First request has no If-None-Match
        val firstRequest = mockServer.takeRequest()
        assertNull(firstRequest.getHeader("If-None-Match"))

        // Subsequent requests have If-None-Match with ETag
        repeat(3) {
            val request = mockServer.takeRequest()
            assertEquals("\"etag-v1\"", request.getHeader("If-None-Match"))
        }

        // Verify flag still works
        val result =
            featureFlags.getFeatureFlag(
                key = "test-flag",
                defaultValue = false,
                distinctId = "test-user",
            )
        assertEquals(true, result)

        // Verify we logged the not modified messages (both API and feature flags layer log)
        val apiNotModifiedCount = logger.countLogs("Feature flags not modified (304)")
        val featureFlagsNotModifiedCount = logger.countLogs("using cached definitions")
        assertEquals(3, apiNotModifiedCount, "Expected 3 API-level 'not modified' log messages")
        assertEquals(3, featureFlagsNotModifiedCount, "Expected 3 feature flags 'cached definitions' log messages")

        mockServer.shutdown()
    }

    @Test
    fun `local evaluation updates ETag when flags change`() {
        val logger = TestLogger()
        val firstResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag-v1",
                aggregationGroupTypeIndex = null,
            )
        val secondResponse =
            createLocalEvaluationResponse(
                flagKey = "test-flag-v2",
                aggregationGroupTypeIndex = null,
            )

        val mockServer = MockWebServer()
        mockServer.start()

        // First response with ETag v1
        mockServer.enqueue(jsonResponseWithEtag(firstResponse, "\"etag-v1\""))
        // Second response: flags changed, new ETag v2
        mockServer.enqueue(jsonResponseWithEtag(secondResponse, "\"etag-v2\""))
        // Third response: 304 with the new ETag
        mockServer.enqueue(notModifiedResponse("\"etag-v2\""))

        val url = mockServer.url("/")

        val config = createTestConfig(logger, url.toString())
        val api = PostHogApi(config)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )

        // First load - gets etag-v1
        featureFlags.loadFeatureFlagDefinitions()

        // Verify first request has no If-None-Match
        val firstRequest = mockServer.takeRequest()
        assertNull(firstRequest.getHeader("If-None-Match"))

        // Second load - gets new data and etag-v2
        featureFlags.loadFeatureFlagDefinitions()

        // Verify second request sent old ETag
        val secondRequest = mockServer.takeRequest()
        assertEquals("\"etag-v1\"", secondRequest.getHeader("If-None-Match"))

        // Third load - should send new ETag and get 304
        featureFlags.loadFeatureFlagDefinitions()

        // Verify third request sent new ETag
        val thirdRequest = mockServer.takeRequest()
        assertEquals("\"etag-v2\"", thirdRequest.getHeader("If-None-Match"))

        // Verify the new flag is available
        val result = featureFlags.getFeatureFlag("test-flag-v2", false, "test-user")
        assertEquals(true, result)

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions uses cached definitions when provider skips fetch`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "cached-flag"),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(0, mockServer.requestCount)
        assertEquals(1, provider.shouldFetchCalls)
        assertEquals(1, provider.getCalls)
        assertEquals(0, provider.onReceivedCalls)
        assertEquals(true, featureFlags.getFeatureFlag("cached-flag", false, "test-user"))
        assertTrue(logger.containsLog("Loaded 1 feature flags from flag definition cache"))

        mockServer.shutdown()
    }

    @Test
    fun `cache-only reader loads lazily and releases the load lock after empty reads`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "cached-flag"),
                shouldFetch = true,
                throwOnShouldFetch = true,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = null,
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        try {
            assertEquals(true, featureFlags.getFeatureFlag("cached-flag", false, "test-user"))
            provider.cacheData = null
            featureFlags.loadFeatureFlagDefinitions()
            featureFlags.loadFeatureFlagDefinitions()
            assertEquals(0, provider.shouldFetchCalls)
            assertEquals(3, provider.getCalls)
            assertEquals(0, provider.onReceivedCalls)
            assertEquals(0, mockServer.requestCount)
            assertEquals(true, featureFlags.getFeatureFlag("cached-flag", false, "test-user"))
            assertTrue(logger.containsLog("Flag definition cache empty, keeping existing definitions"))
        } finally {
            featureFlags.shutDown()
            mockServer.shutdown()
        }
    }

    @Test
    fun `cache-only reader cannot claim shared leadership before keyed publisher refreshes`() {
        val logger = TestLogger()
        val mockServer = createMockHttp(jsonResponse(createLocalEvaluationResponse("published-flag")))
        val config = createTestConfig(logger, mockServer.url("/").toString())
        var sharedData: Map<String, Any?> = createFlagDefinitionCacheData(config, "cached-flag")
        var fetchClaimed = false
        var decisionCalls = 0
        var storeCalls = 0
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?> = sharedData

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean {
                    decisionCalls++
                    if (fetchClaimed) return false
                    fetchClaimed = true
                    return true
                }

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {
                    storeCalls++
                    sharedData = data
                }
            }
        val reader =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        val publisher =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        try {
            reader.loadFeatureFlagDefinitions()
            publisher.loadFeatureFlagDefinitions()
            assertEquals(1, mockServer.requestCount, "reader must leave fetch leadership available to the keyed publisher")
            assertTrue(fetchClaimed)
            assertEquals(1, decisionCalls)
            assertEquals(1, storeCalls)
            assertEquals(true, publisher.getFeatureFlag("published-flag", false, "test-user"))

            reader.loadFeatureFlagDefinitions()
            assertEquals(true, reader.getFeatureFlag("published-flag", false, "test-user"))
            assertEquals(1, decisionCalls, "reader must not claim or renew leadership")
            assertEquals(1, storeCalls, "only the keyed publisher stores definitions")
            assertEquals(1, mockServer.requestCount)
        } finally {
            reader.shutDown()
            publisher.shutDown()
            mockServer.shutdown()
        }
    }

    @Test
    fun `loadFeatureFlagDefinitions awaits async cached definitions when provider skips fetch`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val delegate =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "async-cached-flag"),
                shouldFetch = false,
                delayOnGetMs = 50,
            )
        val provider = AsyncTestFlagDefinitionCacheProvider(delegate)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(0, mockServer.requestCount)
        assertEquals(1, delegate.shouldFetchCalls)
        assertEquals(1, delegate.getCalls)
        assertEquals(true, featureFlags.getFeatureFlag("async-cached-flag", false, "test-user"))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions awaits async store when provider should fetch`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("async-api-flag")),
            )
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val delegate = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val provider = AsyncTestFlagDefinitionCacheProvider(delegate)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(1, mockServer.requestCount)
        assertEquals(1, delegate.shouldFetchCalls)
        assertEquals(0, delegate.getCalls)
        assertEquals(1, delegate.onReceivedCalls)
        assertTrue(serializeFlagDefinitionCacheData(config, delegate.lastReceivedData).contains("\"key\":\"async-api-flag\""))
        assertEquals(true, featureFlags.getFeatureFlag("async-api-flag", false, "test-user"))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions fetches and stores definitions when provider should fetch`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("api-flag")),
            )
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(1, mockServer.requestCount)
        assertEquals(1, provider.shouldFetchCalls)
        assertEquals(0, provider.getCalls)
        assertEquals(1, provider.onReceivedCalls)
        assertTrue(serializeFlagDefinitionCacheData(config, provider.lastReceivedData).contains("\"key\":\"api-flag\""))
        assertEquals(true, featureFlags.getFeatureFlag("api-flag", false, "test-user"))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions API fallback cases keep local evaluation available`() {
        flagDefinitionCacheApiFallbackCases.forEach { testCase ->
            val logger = TestLogger()
            val mockServer =
                createMockHttp(
                    jsonResponse(createLocalEvaluationResponse(testCase.flagKey)),
                )
            val config = createTestConfig(logger, mockServer.url("/").toString())
            val api = PostHogApi(config)
            val provider = TestFlagDefinitionCacheProvider().apply(testCase.configureProvider)
            val featureFlags =
                PostHogFeatureFlags(
                    config,
                    api,
                    60000,
                    100,
                    localEvaluation = true,
                    personalApiKey = "test-personal-key",
                    pollerEnabled = false,
                    flagDefinitionCacheProvider = provider,
                )

            featureFlags.loadFeatureFlagDefinitions()

            assertEquals(1, mockServer.requestCount, "${testCase.name}: request count")
            assertEquals(1, provider.shouldFetchCalls, "${testCase.name}: shouldFetch calls")
            assertEquals(testCase.expectedGetCalls, provider.getCalls, "${testCase.name}: get calls")
            assertEquals(testCase.expectedOnReceivedCalls, provider.onReceivedCalls, "${testCase.name}: onReceived calls")
            assertEquals(true, featureFlags.getFeatureFlag(testCase.flagKey, false, "test-user"), "${testCase.name}: flag result")
            assertTrue(logger.containsLog(testCase.expectedLog), "${testCase.name}: expected log")

            mockServer.shutdown()
        }
    }

    @Test
    fun `loadFeatureFlagDefinitions keeps existing definitions when follower cache is unavailable`() {
        flagDefinitionCacheKeepExistingCases.forEach { testCase ->
            val logger = TestLogger()
            val mockServer =
                createMockHttp(
                    jsonResponse(createLocalEvaluationResponse(testCase.flagKey)),
                )
            val config = createTestConfig(logger, mockServer.url("/").toString())
            val api = PostHogApi(config)
            val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
            val featureFlags =
                PostHogFeatureFlags(
                    config,
                    api,
                    60000,
                    100,
                    localEvaluation = true,
                    personalApiKey = "test-personal-key",
                    pollerEnabled = false,
                    flagDefinitionCacheProvider = provider,
                )

            featureFlags.loadFeatureFlagDefinitions()
            provider.apply(testCase.configureProviderAfterWarmLoad)
            featureFlags.loadFeatureFlagDefinitions()

            assertEquals(1, mockServer.requestCount, "${testCase.name}: request count")
            assertEquals(2, provider.shouldFetchCalls, "${testCase.name}: shouldFetch calls")
            assertEquals(1, provider.getCalls, "${testCase.name}: get calls")
            assertEquals(1, provider.onReceivedCalls, "${testCase.name}: onReceived calls")
            assertEquals(true, featureFlags.getFeatureFlag(testCase.flagKey, false, "test-user"), "${testCase.name}: flag result")
            assertTrue(logger.containsLog("keeping existing definitions"), "${testCase.name}: expected stale-definition log")
            testCase.expectedAdditionalLog?.let {
                assertTrue(logger.containsLog(it), "${testCase.name}: expected additional log")
            }

            mockServer.shutdown()
        }
    }

    @Test
    fun `loadFeatureFlagDefinitions does not store definitions on 304 Not Modified`() {
        val logger = TestLogger()
        val localEvalResponse = createLocalEvaluationResponse("etag-cache-flag")
        val mockServer = MockWebServer()
        mockServer.start()
        mockServer.enqueue(jsonResponseWithEtag(localEvalResponse, "\"etag-cache\""))
        mockServer.enqueue(notModifiedResponse("\"etag-cache\""))

        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(2, mockServer.requestCount)
        assertEquals(1, provider.onReceivedCalls)

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions retries a failed cache write on the next poll`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        mockServer.enqueue(jsonResponseWithEtag(createLocalEvaluationResponse("write-retry-flag-v1"), "\"rev-1\""))
        mockServer.enqueue(jsonResponseWithEtag(createLocalEvaluationResponse("write-retry-flag-v2"), "\"rev-2\""))

        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true, throwOnReceived = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        provider.throwOnReceived = false
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(2, mockServer.requestCount)
        mockServer.takeRequest()
        assertNull(mockServer.takeRequest().getHeader("If-None-Match"))
        assertEquals(2, provider.onReceivedCalls)
        assertTrue(serializeFlagDefinitionCacheData(config, provider.cacheData).contains("\"key\":\"write-retry-flag-v2\""))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions seeds the cache after a cold API fallback becomes leader`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        mockServer.enqueue(jsonResponseWithEtag(createLocalEvaluationResponse("seed-flag"), "\"rev-1\""))
        mockServer.enqueue(jsonResponseWithEtag(createLocalEvaluationResponse("seed-flag"), "\"rev-1\""))

        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = false)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        assertEquals(0, provider.onReceivedCalls)

        provider.shouldFetch = true
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(2, mockServer.requestCount)
        mockServer.takeRequest()
        assertNull(mockServer.takeRequest().getHeader("If-None-Match"))
        assertEquals(1, provider.onReceivedCalls)
        assertTrue(serializeFlagDefinitionCacheData(config, provider.cacheData).contains("\"key\":\"seed-flag\""))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions republishes definitions when the cache key is gone on 304`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        mockServer.enqueue(jsonResponseWithEtag(createLocalEvaluationResponse("evicted-flag"), "\"rev-1\""))
        mockServer.enqueue(notModifiedResponse("\"rev-1\""))

        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        provider.cacheData = null
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(2, mockServer.requestCount)
        assertEquals(2, provider.onReceivedCalls)
        assertTrue(logger.containsLog("republishing definitions"))
        assertTrue(serializeFlagDefinitionCacheData(config, provider.cacheData).contains("\"key\":\"evicted-flag\""))

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions does not republish definitions when the cache read fails on 304`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        mockServer.enqueue(jsonResponseWithEtag(createLocalEvaluationResponse("kept-flag"), "\"rev-1\""))
        mockServer.enqueue(notModifiedResponse("\"rev-1\""))

        val config = createTestConfig(logger, mockServer.url("/").toString())
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        provider.throwOnGet = true
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(2, mockServer.requestCount)
        assertEquals(1, provider.getCalls)
        assertEquals(1, provider.onReceivedCalls, "a failed cache read must not look like an empty cache")
        assertFalse(logger.containsLog("republishing definitions"))
        assertTrue(logger.warnings.any { it.contains("Error reading feature flag definitions from cache provider") })

        mockServer.shutdown()
    }

    @Test
    fun `loadFeatureFlagDefinitions picks up updated cached definitions on subsequent polls`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "cached-flag-v1"),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        provider.cacheData = createFlagDefinitionCacheData(config, "cached-flag-v2")
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(0, mockServer.requestCount)
        assertEquals(2, provider.shouldFetchCalls)
        assertEquals(2, provider.getCalls)
        assertEquals(true, featureFlags.getFeatureFlag("cached-flag-v2", false, "test-user"))

        mockServer.shutdown()
    }

    @Test
    fun `cached group flag uses group type mapping from provider`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "cached-group-flag", aggregationGroupTypeIndex = 2),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        val result =
            featureFlags.getFeatureFlag(
                key = "cached-group-flag",
                defaultValue = false,
                distinctId = "user-123",
                groups = mapOf("organization" to "org-456"),
            )

        assertEquals(true, result)
        assertEquals(0, mockServer.requestCount)

        mockServer.shutdown()
    }

    @Test
    fun `cached inactive flag evaluates false without remote fallback`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val inactiveFlagJson = createLocalEvaluationResponse("inactive-cache-flag").replace("\"active\": true", "\"active\": false")
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheDataFromJson(config, inactiveFlagJson),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        val result = featureFlags.getFeatureFlag("inactive-cache-flag", true, "test-user")

        assertEquals(false, result)
        assertEquals(0, mockServer.requestCount)

        mockServer.shutdown()
    }

    @Test
    fun `cached cohort flag uses cohorts from provider`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheDataFromJson(config, createCohortLocalEvaluationResponse()),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        val result =
            featureFlags.getFeatureFlag(
                key = "cohort-member",
                defaultValue = false,
                distinctId = "user-123",
                personProperties = mapOf("email" to "example@example.com"),
            )

        assertEquals(true, result)
        assertEquals(0, mockServer.requestCount)

        mockServer.shutdown()
    }

    @Test
    fun `stored flag definition cache JSON preserves complex endpoint shape`() {
        val logger = TestLogger()
        val mockServer = createMockHttp(jsonResponse(createCohortLocalEvaluationResponse()))
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()

        val cachedData = provider.lastReceivedData
        val cachedJson = serializeFlagDefinitionCacheData(config, cachedData)
        assertTrue(cachedJson.contains("\"group_type_mapping\":"))
        assertTrue(cachedJson.contains("\"operator\":\"not_regex\""))
        assertTrue(cachedJson.contains("\"type\":\"person\""))
        assertTrue(cachedJson.contains("\"type\":\"cohort\""))
        assertFalse(cachedJson.contains("NOT_REGEX"))
        assertFalse(cachedJson.contains("\"values\":{\"values\""))

        val cacheProvider =
            TestFlagDefinitionCacheProvider(
                cacheData = roundTripFlagDefinitionCacheData(config, cachedData),
                shouldFetch = false,
            )
        val cacheFeatureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = cacheProvider,
            )

        cacheFeatureFlags.loadFeatureFlagDefinitions()
        val cachedResult =
            cacheFeatureFlags.getFeatureFlag(
                key = "cohort-member",
                defaultValue = false,
                distinctId = "user-123",
                personProperties = mapOf("email" to "example@example.com"),
            )

        assertEquals(true, cachedResult)
        assertEquals(1, mockServer.requestCount)

        mockServer.shutdown()
    }

    @Test
    fun `flag definition cache data uses endpoint JSON with snake case group mapping`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        mockServer.enqueue(jsonResponse(createLocalEvaluationResponse("roundtrip-cache-flag", aggregationGroupTypeIndex = 2)))
        val api = PostHogApi(config)
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        cleanup.add { mockServer.shutdown() }
        cleanup.add { featureFlags.shutDown() }
        featureFlags.loadFeatureFlagDefinitions()
        val stored = kotlin.test.assertNotNull(provider.lastReceivedData)
        assertEquals(mapOf("0" to "account", "1" to "instance", "2" to "organization", "3" to "project"), stored["group_type_mapping"])
        assertFalse(stored.containsKey("groupTypeMapping"))
        provider.cacheData = roundTripFlagDefinitionCacheData(config, stored)
        provider.shouldFetch = false
        val follower =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        cleanup.add { follower.shutDown() }
        follower.loadFeatureFlagDefinitions()
        assertEquals(true, follower.getFeatureFlag("roundtrip-cache-flag", false, "test-user", groups = mapOf("organization" to "org-456")))
        assertEquals(1, mockServer.requestCount, "Follower must use the producer's stored mapping without HTTP")
    }

    @Test
    fun `concurrent cache loads share one provider read`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val readStarted = CountDownLatch(1)
        val releaseRead = gate()
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "concurrent-cache-flag"),
                shouldFetch = false,
                onGet = {
                    readStarted.countDown()
                    check(releaseRead.await(10, TimeUnit.SECONDS))
                },
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        cleanup.add { mockServer.shutdown() }
        cleanup.add { featureFlags.shutDown() }
        val owner = worker { featureFlags.loadFeatureFlagDefinitions() }.also { it.start() }
        assertTrue(readStarted.await(5, TimeUnit.SECONDS))
        val waiters = List(4) { worker { featureFlags.loadFeatureFlagDefinitions() }.also { it.start() } }
        waiters.forEach { awaitWaiting(it, "loadFeatureFlagDefinitions") }
        releaseRead.countDown()
        (waiters + owner).forEach { it.join(5_000) }
        assertTrue((waiters + owner).none { it.isAlive })
        assertEquals(0, mockServer.requestCount)
        assertEquals(1, provider.shouldFetchCalls)
        assertEquals(1, provider.getCalls)
        assertEquals(true, featureFlags.getFeatureFlag("concurrent-cache-flag", false, "test-user"))

        mockServer.shutdown()
    }

    @Test
    fun `shutdown calls provider after definitions loaded from cache`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider =
            TestFlagDefinitionCacheProvider(
                cacheData = createFlagDefinitionCacheData(config, "shutdown-cache-flag"),
                shouldFetch = false,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.shutDown()

        assertEquals(0, mockServer.requestCount)
        assertEquals(1, provider.shutdownCalls)

        mockServer.shutdown()
    }

    @Test
    fun `cache data without a flags list or string flag keys keeps existing definitions`() {
        val malformedCases: List<Pair<String, Map<String, Any?>>> =
            listOf(
                "empty object" to emptyMap(),
                "null flags" to
                    mapOf(
                        "flags" to null,
                        "group_type_mapping" to emptyMap<String, String>(),
                        "cohorts" to emptyMap<String, Any>(),
                    ),
                "flag without key" to
                    mapOf(
                        "flags" to listOf(mapOf("id" to 1, "name" to "no-key", "active" to true, "filters" to emptyMap<String, Any>())),
                    ),
                "flag with a blank key" to
                    mapOf(
                        "flags" to
                            listOf(
                                mapOf(
                                    "id" to 1,
                                    "name" to "blank-key",
                                    "key" to "",
                                    "active" to true,
                                    "filters" to emptyMap<String, Any>(),
                                ),
                            ),
                    ),
                "flag without filters" to
                    mapOf(
                        "flags" to listOf(mapOf("id" to 1, "name" to "no-filters", "key" to "broken-flag", "active" to true)),
                    ),
                "flag with a whitespace-only key" to
                    mapOf(
                        "flags" to listOf(mapOf("name" to "blank", "key" to "  ", "active" to true, "filters" to emptyMap<String, Any>())),
                    ),
                "flag with a numeric key" to
                    mapOf(
                        "flags" to listOf(mapOf("name" to "numeric", "key" to 123, "active" to true, "filters" to emptyMap<String, Any>())),
                    ),
                "flag with a numeric key in a Gson object" to
                    mapOf(
                        "flags" to
                            listOf(
                                com.google.gson.JsonParser.parseString(
                                    """{"name": "json-object", "key": 123, "active": true, "filters": {}}""",
                                ),
                            ),
                    ),
                "fractional property_matching_version" to
                    mapOf(
                        "flags" to
                            listOf(
                                mapOf("name" to "other", "key" to "other-flag", "active" to true, "filters" to emptyMap<String, Any>()),
                            ),
                        "property_matching_version" to 2.5,
                    ),
                "flag with a boolean key" to
                    mapOf(
                        "flags" to
                            listOf(
                                mapOf("name" to "boolean", "key" to true, "active" to true, "filters" to emptyMap<String, Any>()),
                            ),
                    ),
            )
        malformedCases.forEach { (name, malformed) ->
            val logger = TestLogger()
            val mockServer = createMockHttp(jsonResponse(createLocalEvaluationResponse("existing-flag")))
            val config = createTestConfig(logger, mockServer.url("/").toString())
            val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
            val featureFlags =
                PostHogFeatureFlags(
                    config,
                    PostHogApi(config),
                    60000,
                    100,
                    localEvaluation = true,
                    personalApiKey = "test-personal-key",
                    pollerEnabled = false,
                    flagDefinitionCacheProvider = provider,
                )
            try {
                featureFlags.loadFeatureFlagDefinitions()
                provider.shouldFetch = false
                provider.cacheData = malformed
                featureFlags.loadFeatureFlagDefinitions()

                assertEquals(1, mockServer.requestCount, "$name: request count")
                assertEquals(true, featureFlags.getFeatureFlag("existing-flag", false, "test-user"), "$name: flag result")
                assertTrue(logger.containsLog("keeping existing definitions"), "$name: keep log")
                assertTrue(
                    logger.warnings.any { it.contains("Ignoring malformed feature flag definitions from cache provider") },
                    "$name: malformed warning, got ${logger.warnings}",
                )
            } finally {
                featureFlags.shutDown()
                mockServer.shutdown()
            }
        }
    }

    @Test
    fun `flag definition cache data carries minimal_flag_called_events`() {
        val logger = TestLogger()
        val response =
            createLocalEvaluationResponse("minimal-flag").replaceFirst("{", "{\"minimal_flag_called_events\": true,")
        val mockServer = createMockHttp(jsonResponse(response))
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val leader =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        cleanup.add { mockServer.shutdown() }
        cleanup.add { leader.shutDown() }

        leader.loadFeatureFlagDefinitions()
        val stored = kotlin.test.assertNotNull(provider.lastReceivedData)
        assertEquals(true, stored["minimal_flag_called_events"])

        // A reader hydrated from another SDK's payload republishes the field after the cache key is evicted.
        val readerProvider =
            TestFlagDefinitionCacheProvider(
                cacheData = roundTripFlagDefinitionCacheData(config, stored),
                shouldFetch = false,
            )
        val reader =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = readerProvider,
            )
        cleanup.add { reader.shutDown() }
        reader.loadFeatureFlagDefinitions()
        mockServer.enqueue(notModifiedResponse())
        readerProvider.shouldFetch = true
        readerProvider.cacheData = null
        reader.loadFeatureFlagDefinitions()
        assertEquals(true, kotlin.test.assertNotNull(readerProvider.lastReceivedData)["minimal_flag_called_events"])
    }

    @Test
    fun `provider decision read store and shutdown failures are warnings`() {
        val logger = TestLogger()
        val mockServer = createMockHttp(jsonResponse(createLocalEvaluationResponse("warned-flag")))
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val provider =
            TestFlagDefinitionCacheProvider(
                throwOnShouldFetch = true,
                throwOnReceived = true,
                throwOnShutdown = true,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        cleanup.add { mockServer.shutdown() }

        featureFlags.loadFeatureFlagDefinitions()
        provider.throwOnShouldFetch = false
        provider.shouldFetch = false
        provider.throwOnGet = true
        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.shutDown()

        assertEquals(true, featureFlags.getFeatureFlag("warned-flag", false, "test-user"))
        listOf(
            "Error in flag definition cache provider shouldFetchFlagDefinitions",
            "Error storing feature flag definitions in cache provider",
            "Error loading feature flag definitions from cache provider",
            "Error shutting down flag definition cache provider",
        ).forEach { expected ->
            assertTrue(logger.warnings.any { it.contains(expected) }, "missing warning '$expected' in ${logger.warnings}")
        }
    }

    @Test
    fun `blocking provider calls time out and interrupt while shutdown still runs`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val releaseGet = gate()
        val getInterrupted = CountDownLatch(1)
        val getThreadIsDaemon = AtomicBoolean(false)
        val shutdownCalls = AtomicInteger(0)
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?>? {
                    getThreadIsDaemon.set(Thread.currentThread().isDaemon)
                    try {
                        releaseGet.await(5, TimeUnit.SECONDS)
                    } catch (e: InterruptedException) {
                        getInterrupted.countDown()
                    }
                    return null
                }

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}

                override fun shutdownBlocking() {
                    shutdownCalls.incrementAndGet()
                }
            }
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = null,
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
                flagDefinitionCacheProviderTimeoutMs = 100,
            )
        cleanup.add { mockServer.shutdown() }

        val startedAt = System.nanoTime()
        featureFlags.loadFeatureFlagDefinitions()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertTrue(elapsedMs < 2_000, "blocking read must be bounded by the provider timeout, took ${elapsedMs}ms")
        assertTrue(getInterrupted.await(5, TimeUnit.SECONDS), "timed-out blocking read must be interrupted")
        assertTrue(getThreadIsDaemon.get(), "blocking provider calls must run on a daemon thread")
        assertTrue(logger.warnings.any { it.contains("timed out after 100ms") }, "missing timeout warning in ${logger.warnings}")

        featureFlags.shutDown()
        assertEquals(1, shutdownCalls.get())
        assertEquals(0, mockServer.requestCount)
    }

    @Test
    fun `blocking provider shutdown runs while an earlier call ignores interrupts`() {
        val logger = TestLogger()
        val config = createTestConfig(logger)
        val releaseGet = gate()
        val getStarted = CountDownLatch(1)
        val shutdownCalls = AtomicInteger(0)
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?>? {
                    getStarted.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (releaseGet.count > 0 && System.nanoTime() < deadline) {
                        try {
                            releaseGet.await(50, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            // Simulates a backend client that swallows interrupts.
                        }
                    }
                    return null
                }

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}

                override fun shutdownBlocking() {
                    shutdownCalls.incrementAndGet()
                }
            }
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = null,
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
                flagDefinitionCacheProviderTimeoutMs = 100,
            )

        featureFlags.loadFeatureFlagDefinitions()
        assertTrue(getStarted.await(5, TimeUnit.SECONDS))
        val startedAt = System.nanoTime()
        featureFlags.shutDown()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertEquals(1, shutdownCalls.get(), "shutdownBlocking must run while an earlier call is still stuck")
        assertTrue(elapsedMs < 2_000, "shutdown must not wait for the stuck call, took ${elapsedMs}ms")
    }

    @Test
    fun `blocking provider fails calls fast while an abandoned call ignores interrupts`() {
        val releaseFirst = gate()
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val threads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?>? = null

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = true

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {
                    val running = active.incrementAndGet()
                    maxActive.accumulateAndGet(running) { a, b -> maxOf(a, b) }
                    threads.add(Thread.currentThread().name)
                    val version = data["version"] as Int
                    if (version == 1) {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (releaseFirst.count > 0 && System.nanoTime() < deadline) {
                            try {
                                releaseFirst.await(50, TimeUnit.MILLISECONDS)
                            } catch (e: InterruptedException) {
                                // Simulates a backend client that swallows interrupts.
                            }
                        }
                    }
                    order.add(version)
                    active.decrementAndGet()
                }
            }

        val first = provider.onFlagDefinitionsReceived(mapOf("version" to 1)).toCompletableFuture()
        assertFailsWith<java.util.concurrent.TimeoutException> { first.get(100, TimeUnit.MILLISECONDS) }
        first.cancel(true)
        val startedAt = System.nanoTime()
        val second = provider.onFlagDefinitionsReceived(mapOf("version" to 2)).toCompletableFuture()
        val failure = assertFailsWith<java.util.concurrent.ExecutionException> { second.get(5, TimeUnit.SECONDS) }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue(elapsedMs < 1_000, "a call behind a stuck abandoned call must fail right away, took ${elapsedMs}ms")
        assertTrue(failure.cause?.message.orEmpty().contains("still running"), "cause: ${failure.cause}")

        releaseFirst.countDown()
        awaitBlockingProviderCall { provider.onFlagDefinitionsReceived(mapOf("version" to 3)) }

        assertEquals(listOf(1, 3), order.toList(), "a newer write must not run before a stuck older one finishes")
        assertEquals(1, maxActive.get())
        assertEquals(1, threads.size, "a stuck call must not cause more threads to start")
    }

    @Test
    fun `blocking provider removes a cancelled queued call from its queue right away`() {
        val releaseFirst = gate()
        val firstStarted = CountDownLatch(1)
        val secondRan = AtomicInteger(0)
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?>? = null

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = true

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {
                    if (data["version"] == 1) {
                        firstStarted.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                    } else {
                        secondRan.incrementAndGet()
                    }
                }
            }
        val executorField = PostHogBlockingFlagDefinitionCacheProvider::class.java.getDeclaredField("executor")
        executorField.isAccessible = true
        val executor = executorField.get(provider) as java.util.concurrent.ThreadPoolExecutor

        val first = provider.onFlagDefinitionsReceived(mapOf("version" to 1)).toCompletableFuture()
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        val second = provider.onFlagDefinitionsReceived(mapOf("version" to 2)).toCompletableFuture()
        assertEquals(1, executor.queue.size)

        second.cancel(false)

        assertEquals(0, executor.queue.size, "a cancelled call must leave the queue when it is cancelled")
        releaseFirst.countDown()
        first.get(5, TimeUnit.SECONDS)
        assertEquals(0, secondRan.get())
    }

    @Test
    fun `interrupting a load cancels the blocking provider call`() {
        val logger = TestLogger()
        val config = createTestConfig(logger)
        val getStarted = CountDownLatch(1)
        val getInterrupted = CountDownLatch(1)
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?>? {
                    getStarted.countDown()
                    try {
                        Thread.sleep(TimeUnit.SECONDS.toMillis(30))
                    } catch (e: InterruptedException) {
                        getInterrupted.countDown()
                    }
                    return null
                }

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}
            }
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = null,
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
                flagDefinitionCacheProviderTimeoutMs = 30_000,
            )

        val loader = Thread { featureFlags.loadFeatureFlagDefinitions() }
        loader.start()
        assertTrue(getStarted.await(5, TimeUnit.SECONDS))
        loader.interrupt()

        assertTrue(getInterrupted.await(5, TimeUnit.SECONDS), "the provider call must be interrupted with its caller")
        loader.join(5_000)
        featureFlags.shutDown()
    }

    @Test
    fun `non-interrupting cancel leaves a running blocking provider call alone`() {
        val started = CountDownLatch(1)
        val release = gate()
        val interrupted = AtomicBoolean(false)
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?>? {
                    started.countDown()
                    try {
                        release.await(5, TimeUnit.SECONDS)
                    } catch (e: InterruptedException) {
                        interrupted.set(true)
                    }
                    return null
                }

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}
            }

        val future = provider.getFlagDefinitions().toCompletableFuture()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        future.cancel(false)
        release.countDown()
        awaitBlockingProviderCall { provider.shouldFetchFlagDefinitions() }

        assertFalse(interrupted.get())
    }

    @Test
    fun `keyless cold cache miss does not try the API or log key messages`() {
        val logger = TestLogger()
        val mockServer = MockWebServer()
        mockServer.start()
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val provider = TestFlagDefinitionCacheProvider(cacheData = null, shouldFetch = true)
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = null,
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )
        cleanup.add { mockServer.shutdown() }
        cleanup.add { featureFlags.shutDown() }

        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(0, mockServer.requestCount)
        assertEquals(1, provider.getCalls)
        assertEquals(0, provider.shouldFetchCalls)
        assertFalse(logger.containsLog("falling back to API"), "logs: ${logger.logs}")
        assertFalse(logger.containsLog("personal API key"), "logs: ${logger.logs}")
        assertTrue(logger.warnings.isEmpty(), "warnings: ${logger.warnings}")
    }

    @Test
    fun `provider write and shutdown errors are logged without clearing definitions`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponse("resilient-flag")),
            )
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val api = PostHogApi(config)
        val provider =
            TestFlagDefinitionCacheProvider(
                shouldFetch = true,
                throwOnReceived = true,
                throwOnShutdown = true,
            )
        val featureFlags =
            PostHogFeatureFlags(
                config,
                api,
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
                flagDefinitionCacheProvider = provider,
            )

        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.shutDown()

        assertEquals(true, featureFlags.getFeatureFlag("resilient-flag", false, "test-user"))
        assertEquals(1, provider.onReceivedCalls)
        assertEquals(1, provider.shutdownCalls)
        assertTrue(logger.containsLog("Error storing feature flag definitions in cache provider"))
        assertTrue(logger.containsLog("Error shutting down flag definition cache provider"))

        mockServer.shutdown()
    }

    // A blocking provider fails calls fast until a cancelled call has left its thread, so this retries.
    private fun awaitBlockingProviderCall(call: () -> java.util.concurrent.CompletionStage<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (runCatching { call().toCompletableFuture().get(5, TimeUnit.SECONDS) }.isFailure) {
            assertTrue(System.nanoTime() < deadline, "calls must run again once the cancelled call returns")
            Thread.sleep(10)
        }
    }

    private fun createFlagDefinitionCacheData(
        config: com.posthog.PostHogConfig,
        flagKey: String,
        aggregationGroupTypeIndex: Int? = null,
    ): Map<String, Any?> =
        createFlagDefinitionCacheDataFromJson(
            config,
            createLocalEvaluationResponse(flagKey, aggregationGroupTypeIndex = aggregationGroupTypeIndex),
        )

    private fun createFlagDefinitionCacheDataFromJson(
        config: com.posthog.PostHogConfig,
        json: String,
    ): Map<String, Any?> = config.serializer.deserialize(StringReader(json))

    private fun serializeFlagDefinitionCacheData(
        config: com.posthog.PostHogConfig,
        data: Map<String, Any?>?,
    ): String {
        val writer = StringWriter()
        config.serializer.serialize(data ?: emptyMap<String, Any?>(), writer)
        return writer.toString()
    }

    private fun roundTripFlagDefinitionCacheData(
        config: com.posthog.PostHogConfig,
        data: Map<String, Any?>?,
    ): Map<String, Any?> = config.serializer.deserialize(StringReader(serializeFlagDefinitionCacheData(config, data)))

    private fun createCohortLocalEvaluationResponse(): String =
        """
        {
            "flags": [
                {
                    "id": 26,
                    "name": "Cohort Member",
                    "key": "cohort-member",
                    "active": true,
                    "filters": {
                        "groups": [
                            {
                                "properties": [
                                    {
                                        "key": "id",
                                        "value": 2,
                                        "operator": "in",
                                        "type": "cohort",
                                        "negation": false
                                    }
                                ],
                                "rollout_percentage": 100
                            }
                        ]
                    },
                    "version": 2
                }
            ],
            "group_type_mapping": {},
            "cohorts": {
                "2": {
                    "type": "AND",
                    "values": [
                        {
                            "type": "AND",
                            "values": [
                                {
                                    "key": "email",
                                    "operator": "not_regex",
                                    "type": "person",
                                    "value": "@hedgebox.net$"
                                }
                            ]
                        },
                        {
                            "type": "AND",
                            "values": [
                                {
                                    "key": "id",
                                    "type": "cohort",
                                    "negation": true,
                                    "value": 3
                                },
                                {
                                    "key": "email",
                                    "operator": "is_set",
                                    "type": "person",
                                    "negation": false,
                                    "value": "is_set"
                                }
                            ]
                        }
                    ]
                },
                "3": {
                    "type": "OR",
                    "values": [
                        {
                            "type": "AND",
                            "values": [
                                {
                                    "key": "email",
                                    "operator": "regex",
                                    "type": "person",
                                    "negation": false,
                                    "value": "@gmail.com"
                                }
                            ]
                        }
                    ]
                }
            }
        }
        """.trimIndent()

    private data class FlagDefinitionCacheApiFallbackCase(
        val name: String,
        val flagKey: String,
        val configureProvider: TestFlagDefinitionCacheProvider.() -> Unit,
        val expectedGetCalls: Int,
        val expectedOnReceivedCalls: Int,
        val expectedLog: String,
    )

    private data class FlagDefinitionCacheKeepExistingCase(
        val name: String,
        val flagKey: String,
        val configureProviderAfterWarmLoad: TestFlagDefinitionCacheProvider.() -> Unit,
        val expectedAdditionalLog: String? = null,
    )

    private val flagDefinitionCacheApiFallbackCases =
        listOf(
            FlagDefinitionCacheApiFallbackCase(
                name = "cold cache miss",
                flagKey = "fallback-flag",
                configureProvider = { shouldFetch = false },
                expectedGetCalls = 1,
                expectedOnReceivedCalls = 0,
                expectedLog = "falling back to API",
            ),
            FlagDefinitionCacheApiFallbackCase(
                name = "shouldFetch throws",
                flagKey = "api-flag",
                configureProvider = { throwOnShouldFetch = true },
                expectedGetCalls = 0,
                expectedOnReceivedCalls = 1,
                expectedLog = "shouldFetchFlagDefinitions",
            ),
            FlagDefinitionCacheApiFallbackCase(
                name = "cache read throws on cold load",
                flagKey = "get-error-fallback-flag",
                configureProvider = {
                    shouldFetch = false
                    throwOnGet = true
                },
                expectedGetCalls = 1,
                expectedOnReceivedCalls = 0,
                expectedLog = "Error loading feature flag definitions from cache provider",
            ),
        )

    private val flagDefinitionCacheKeepExistingCases =
        listOf(
            FlagDefinitionCacheKeepExistingCase(
                name = "cache miss after warm load",
                flagKey = "existing-flag",
                configureProviderAfterWarmLoad = {
                    shouldFetch = false
                    cacheData = null
                },
            ),
            FlagDefinitionCacheKeepExistingCase(
                name = "cache read throws after warm load",
                flagKey = "existing-after-get-error-flag",
                configureProviderAfterWarmLoad = {
                    shouldFetch = false
                    throwOnGet = true
                },
                expectedAdditionalLog = "Error loading feature flag definitions from cache provider",
            ),
        )

    private class AsyncTestFlagDefinitionCacheProvider(
        private val delegate: TestFlagDefinitionCacheProvider,
    ) : PostHogFlagDefinitionCacheProvider {
        override fun getFlagDefinitions(): CompletionStage<Map<String, Any?>?> =
            CompletableFuture.supplyAsync<Map<String, Any?>?> {
                delegate.getFlagDefinitionsBlocking()
            }

        override fun shouldFetchFlagDefinitions(): CompletionStage<Boolean> =
            CompletableFuture.supplyAsync<Boolean> {
                delegate.shouldFetchFlagDefinitionsBlocking()
            }

        override fun onFlagDefinitionsReceived(data: Map<String, Any?>): CompletionStage<Void?> =
            CompletableFuture.supplyAsync<Void?> {
                delegate.onFlagDefinitionsReceivedBlocking(data)
                null
            }

        override fun shutdown(): CompletionStage<Void?> =
            CompletableFuture.supplyAsync<Void?> {
                delegate.shutdownBlocking()
                null
            }
    }

    private class TestFlagDefinitionCacheProvider(
        var cacheData: Map<String, Any?>? = null,
        var shouldFetch: Boolean = true,
        var throwOnShouldFetch: Boolean = false,
        var throwOnGet: Boolean = false,
        var throwOnReceived: Boolean = false,
        var throwOnShutdown: Boolean = false,
        var delayOnGetMs: Long = 0,
        val onGet: () -> Unit = {},
    ) : PostHogBlockingFlagDefinitionCacheProvider() {
        var shouldFetchCalls = 0
        var getCalls = 0
        var onReceivedCalls = 0
        var shutdownCalls = 0
        var lastReceivedData: Map<String, Any?>? = null

        override fun getFlagDefinitionsBlocking(): Map<String, Any?>? {
            onGet()
            getCalls += 1
            if (delayOnGetMs > 0) {
                Thread.sleep(delayOnGetMs)
            }
            if (throwOnGet) {
                throw IllegalStateException("get failed")
            }
            return cacheData
        }

        override fun shouldFetchFlagDefinitionsBlocking(): Boolean {
            shouldFetchCalls += 1
            if (throwOnShouldFetch) {
                throw IllegalStateException("should fetch failed")
            }
            return shouldFetch
        }

        override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {
            onReceivedCalls += 1
            lastReceivedData = data
            if (throwOnReceived) {
                throw IllegalStateException("write failed")
            }
            cacheData = data
        }

        override fun shutdownBlocking() {
            shutdownCalls += 1
            if (throwOnShutdown) {
                throw IllegalStateException("shutdown failed")
            }
        }
    }

    private fun unresolvedTestFlag(
        key: String,
        properties: String = "[]",
        continuity: Boolean = false,
        active: Boolean = true,
        version: Int = 1,
        rolloutPercentage: Int = 100,
        runtimeJson: String? = null,
        holdoutJson: String? = null,
    ): String =
        """
        {
            "id": 1,
            "name": "$key",
            "key": "$key",
            "active": $active,
            "ensure_experience_continuity": $continuity,
            ${runtimeJson?.let { "\"evaluation_runtime\": $it," } ?: ""}
            "filters": {${holdoutJson?.let { "\"holdout\": $it," } ?: ""}"groups": [{"properties": $properties, "rollout_percentage": $rolloutPercentage}]},
            "version": $version
        }
        """.trimIndent()

    private fun dependsOn(key: String): String =
        """{"key": "$key", "type": "flag", "value": true, "operator": "flag_evaluates_to", "dependency_chain": ["$key"]}"""

    private val planIsPro = """{"key": "plan", "value": "pro", "operator": "exact", "type": "person"}"""
    private val staticCohort = """{"key": "id", "value": 99, "operator": "in", "type": "cohort"}"""

    private fun localFeatureFlags(
        mockServer: MockWebServer,
        logger: TestLogger = TestLogger(),
        provider: PostHogFlagDefinitionCacheProvider? = null,
    ): PostHogFeatureFlags {
        val config = createTestConfig(logger, mockServer.url("/").toString())
        cleanup.add { mockServer.shutdown() }
        return PostHogFeatureFlags(
            config,
            PostHogApi(config),
            60000,
            100,
            localEvaluation = true,
            personalApiKey = "test-personal-key",
            pollerEnabled = false,
            flagDefinitionCacheProvider = provider,
        ).also { cleanup.add { it.shutDown() } }
    }

    private fun PostHogFeatureFlags.evaluate(
        onlyEvaluateLocally: Boolean,
        flagKeys: List<String>? = null,
        personProperties: Map<String, Any?>? = null,
    ): EvaluateFlagsResult =
        evaluateFlags(
            distinctId = "user-123",
            groups = null,
            personProperties = personProperties,
            groupProperties = null,
            flagKeys = flagKeys,
            onlyEvaluateLocally = onlyEvaluateLocally,
            disableGeoip = false,
        )

    @Test
    fun `local only evaluation reports an experience continuity flag as unresolved`() {
        val mockServer =
            createMockHttp(
                jsonResponse(
                    createLocalEvaluationResponseFrom(
                        unresolvedTestFlag("beta-ui"),
                        unresolvedTestFlag("checkout", continuity = true),
                    ),
                ),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = true)

        assertEquals(setOf("beta-ui"), result.flags.keys)
        assertEquals(true, result.flags["beta-ui"]?.enabled)
        assertEquals(mapOf("checkout" to PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY), result.unresolvedFlags)
        assertEquals(1, mockServer.requestCount, "only the definitions load is allowed")
    }

    @Test
    fun `each inconclusive cause reports its unresolved reason`() {
        // The spec's device-id row does not apply: this SDK has no device-id bucketing.
        data class Row(
            val name: String,
            val properties: String,
            val personProperties: Map<String, Any?>?,
            val reason: PostHogUnresolvedFlagReason,
        )
        val rows =
            listOf(
                Row("missing person property", "[$planIsPro]", emptyMap(), PostHogUnresolvedFlagReason.MISSING_CONTEXT),
                Row(
                    "unknown operator",
                    """[{"key": "plan", "value": "pro", "operator": "some_future_operator", "type": "person"}]""",
                    mapOf("plan" to "enterprise"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "unknown operator on a missing person property",
                    """[{"key": "plan", "value": "pro", "operator": "some_future_operator", "type": "person"}]""",
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row("static cohort", "[$staticCohort]", null, PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION),
                Row(
                    "static cohort and missing person property",
                    "[$staticCohort, $planIsPro]",
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "missing person property and static cohort",
                    "[$planIsPro, $staticCohort]",
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
            )

        for (row in rows) {
            val mockServer =
                createMockHttp(jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", row.properties))))
            val featureFlags = localFeatureFlags(mockServer)

            val result = featureFlags.evaluate(onlyEvaluateLocally = true, personProperties = row.personProperties)

            assertNull(result.flags["checkout"], row.name)
            assertEquals(mapOf("checkout" to row.reason), result.unresolvedFlags, row.name)
        }
    }

    @Test
    fun `a flag blocked by an unresolved dependency reports the dependency`() {
        val mockServer =
            createMockHttp(
                jsonResponse(
                    createLocalEvaluationResponseFrom(
                        unresolvedTestFlag("checkout", continuity = true),
                        unresolvedTestFlag("beta-ui", "[${dependsOn("checkout")}]"),
                    ),
                ),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = true, flagKeys = listOf("beta-ui"))

        assertNull(result.flags["beta-ui"])
        assertEquals(mapOf("beta-ui" to PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY), result.unresolvedFlags)
    }

    @Test
    fun `a flag that depends on a flag with no loaded definition reports an unsupported definition`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("beta-ui", "[${dependsOn("checkout")}]"))),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = true, flagKeys = listOf("beta-ui"))

        assertNull(result.flags["beta-ui"])
        assertEquals(mapOf("beta-ui" to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION), result.unresolvedFlags)
    }

    @Test
    fun `a group flag with experience continuity and an unknown group type reports experience continuity`() {
        val flag =
            """
            {
                "id": 1,
                "name": "org-feature",
                "key": "org-feature",
                "active": true,
                "ensure_experience_continuity": true,
                "filters": {"aggregation_group_type_index": 99, "groups": [{"properties": [], "rollout_percentage": 100}]},
                "version": 1
            }
            """.trimIndent()
        val mockServer = createMockHttp(jsonResponse(createLocalEvaluationResponseFrom(flag)))
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = true)

        assertEquals(mapOf("org-feature" to PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY), result.unresolvedFlags)
    }

    @Test
    fun `a flag resolved by remote fallback is not unresolved`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true))),
                jsonResponse(createFlagsResponse("checkout", enabled = true)),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = false)

        assertEquals(true, result.flags["checkout"]?.enabled)
        assertTrue(result.unresolvedFlags.isEmpty())
    }

    @Test
    fun `a remote fallback that does not resolve the flag leaves it unresolved`() {
        val definitions = createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true))
        for (fallback in listOf(errorResponse(500), jsonResponse(createEmptyFlagsResponse()))) {
            val mockServer = createMockHttp(jsonResponse(definitions), fallback)
            val featureFlags = localFeatureFlags(mockServer)

            val result = featureFlags.evaluate(onlyEvaluateLocally = false)

            assertNull(result.flags["checkout"])
            assertEquals(mapOf("checkout" to PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY), result.unresolvedFlags)
            assertEquals(2, mockServer.requestCount, "the fallback was attempted")
        }
    }

    @Test
    fun `a key without a local definition is missing, not unresolved`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("beta-ui"))),
                jsonResponse(createEmptyFlagsResponse()),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = false, flagKeys = listOf("beta-ui", "typo-flag"))

        assertEquals(true, result.flags["beta-ui"]?.enabled)
        assertTrue(result.unresolvedFlags.isEmpty())
    }

    @Test
    fun `a flag outside the requested keys is not unresolved`() {
        val mockServer =
            createMockHttp(
                jsonResponse(
                    createLocalEvaluationResponseFrom(
                        unresolvedTestFlag("beta-ui"),
                        unresolvedTestFlag("checkout", continuity = true),
                    ),
                ),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = false, flagKeys = listOf("beta-ui"))

        assertEquals(setOf("beta-ui"), result.flags.keys)
        assertTrue(result.unresolvedFlags.isEmpty())
        assertEquals(1, mockServer.requestCount, "no remote feature flag evaluation request")
    }

    @Test
    fun `an inactive flag is resolved as false, not unresolved`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true, active = false))),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = true)

        assertEquals(false, result.flags["checkout"]?.enabled)
        assertTrue(result.unresolvedFlags.isEmpty())
    }

    @Test
    fun `an unexpected evaluation error leaves the flag missing, not unresolved`() {
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("beta-ui"), throwingFlagDefinition("broken"))),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = true)

        assertEquals(setOf("beta-ui"), result.flags.keys)
        assertTrue(result.unresolvedFlags.isEmpty())
    }

    @Test
    fun `a condition with an uncheckable filter and a filter that does not match resolves locally`() {
        val planIsFree = """{"key": "plan", "value": "free", "operator": "exact", "type": "person"}"""
        val email = """{"key": "email", "value": "@acme.com", "operator": "icontains", "type": "person"}"""
        val mockServer =
            createMockHttp(
                jsonResponse(
                    createLocalEvaluationResponseFrom(
                        unresolvedTestFlag("static-cohort-first", "[$staticCohort, $planIsFree]"),
                        unresolvedTestFlag("missing-property-first", "[$email, $planIsFree]"),
                        unresolvedTestFlag("matching-filter", "[$email, $planIsPro]"),
                    ),
                ),
                jsonResponse(createFlagsResponse("matching-filter", enabled = true)),
            )
        val featureFlags = localFeatureFlags(mockServer)

        val result = featureFlags.evaluate(onlyEvaluateLocally = false, personProperties = mapOf("plan" to "pro"))

        assertEquals(false, result.flags["static-cohort-first"]?.enabled)
        assertEquals(false, result.flags["missing-property-first"]?.enabled)
        assertEquals(true, result.locallyEvaluated["static-cohort-first"])
        assertEquals(true, result.locallyEvaluated["missing-property-first"])
        assertEquals(false, result.locallyEvaluated["matching-filter"], "the filters that match leave it inconclusive")
        assertTrue(result.unresolvedFlags.isEmpty())
    }

    private fun TestLogger.unresolvableWarnings(
        key: String,
        reason: PostHogUnresolvedFlagReason,
    ): Int = warnings.count { it.contains(key) && it.contains("(reason: ${reason.value})") }

    @Test
    fun `client runtime warnings exclude only client on API loads`() {
        checkRuntimeWarnings(fromCache = false)
    }

    @Test
    fun `client runtime warnings exclude only client on serialized cache loads`() {
        checkRuntimeWarnings(fromCache = true)
    }

    private val warningRuntimes =
        linkedMapOf("client" to "\"client\"", "server" to "\"server\"", "all" to "\"all\"", "null" to "null", "absent" to null)

    private val warningReasons =
        listOf(PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY, PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION)

    private fun runtimeWarningFlag(
        key: String,
        reason: PostHogUnresolvedFlagReason,
        runtimeJson: String?,
        active: Boolean = true,
    ): String =
        unresolvedTestFlag(
            key,
            properties = if (reason == PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION) "[$staticCohort]" else "[]",
            continuity = reason == PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY,
            runtimeJson = runtimeJson,
            active = active,
        )

    private fun serializedDefinitions(json: String): Map<String, Any?> {
        val config = createTestConfig()
        return roundTripFlagDefinitionCacheData(config, config.serializer.deserialize<Map<String, Any?>>(StringReader(json)))!!
    }

    private fun checkRuntimeWarnings(fromCache: Boolean) {
        val flags =
            warningReasons.flatMap { reason ->
                warningRuntimes.map { (runtime, json) -> runtimeWarningFlag("${reason.value}-$runtime", reason, json) }
            } +
                listOf(
                    unresolvedTestFlag("client-value", runtimeJson = "\"client\""),
                    unresolvedTestFlag("client-context", "[$planIsPro]", runtimeJson = "\"client\""),
                    unresolvedTestFlag("client-inactive", "[$staticCohort]", active = false, runtimeJson = "\"client\""),
                )
        val definitions = createLocalEvaluationResponseFrom(*flags.toTypedArray())
        val logger = TestLogger()
        val server =
            createMockHttp(
                jsonResponseWithEtag(definitions, "\"runtime-v1\""),
                jsonResponseWithEtag(definitions, "\"runtime-v1\""),
                notModifiedResponse("\"runtime-v1\""),
            )
        val provider = TestFlagDefinitionCacheProvider(cacheData = serializedDefinitions(definitions), shouldFetch = !fromCache)
        val featureFlags = localFeatureFlags(server, logger, provider)

        repeat(3) { featureFlags.loadFeatureFlagDefinitions() }

        assertEquals(2, logger.warnings.size)
        for (reason in warningReasons) {
            val marker = "(reason: ${reason.value}): "
            val warning = logger.warnings.single { marker in it }
            val expected = warningRuntimes.keys.filter { it != "client" }.map { "${reason.value}-$it" }.toSet()
            assertEquals(expected, warning.substringAfter(marker).substringBefore(". ").split(", ").toSet())
            assertTrue("4 flag(s)" in warning)
        }

        val result = featureFlags.evaluate(onlyEvaluateLocally = true)
        assertEquals(true, result.flags["client-value"]?.enabled)
        assertEquals(false, result.flags["client-inactive"]?.enabled)
        for (reason in warningReasons) {
            for (runtime in warningRuntimes.keys) {
                assertEquals(reason, result.unresolvedFlags["${reason.value}-$runtime"])
            }
        }
        assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, result.unresolvedFlags["client-context"])

        // The warning scan also preclassifies supported filters, including client-only flags.
        val snapshotField = PostHogFeatureFlags::class.java.getDeclaredField("definitionSnapshot").apply { isAccessible = true }
        val snapshot = snapshotField.get(featureFlags)
        val evaluatorField = snapshot.javaClass.getDeclaredField("evaluator").apply { isAccessible = true }
        val evaluator = evaluatorField.get(snapshot) as FlagEvaluator
        assertEquals(setOf("client-value", "client-context"), evaluator.flagsWithSupportedFilters)

        if (!fromCache) {
            // Hydrate a fresh follower from the serialized API publication, not the original JSON.
            provider.cacheData = roundTripFlagDefinitionCacheData(createTestConfig(), provider.lastReceivedData)
            provider.shouldFetch = false
            val warningsBeforeCacheLoad = logger.warnings.toList()
            repeat(2) { featureFlags.loadFeatureFlagDefinitions() }
            assertEquals(warningsBeforeCacheLoad, logger.warnings, "the API loader also deduplicates shared-cache refreshes")
            val followerLogger = TestLogger()
            val followerServer = MockWebServer().apply { start() }
            val follower = localFeatureFlags(followerServer, followerLogger, provider)
            repeat(2) { follower.loadFeatureFlagDefinitions() }
            assertEquals(logger.warnings, followerLogger.warnings)
            assertEquals(result.unresolvedFlags, follower.evaluate(onlyEvaluateLocally = true).unresolvedFlags)
            assertEquals(true, follower.evaluate(onlyEvaluateLocally = true).flags["client-value"]?.enabled)
            assertEquals(0, followerServer.requestCount, "cache follower makes no requests")
        }
        assertEquals(if (fromCache) 0 else 3, server.requestCount, "only definition requests, never /flags")
        repeat(server.requestCount) {
            assertTrue(server.takeRequest().path!!.startsWith("/api/feature_flag/local_evaluation"))
        }
    }

    @Test
    fun `client runtime warning history resets on API transitions without version changes`() {
        checkRuntimeWarningHistory(fromCache = false)
    }

    @Test
    fun `client runtime warning history resets on serialized cache transitions without version changes`() {
        checkRuntimeWarningHistory(fromCache = true)
    }

    private fun checkRuntimeWarningHistory(fromCache: Boolean) {
        for ((runtime, runtimeJson) in warningRuntimes.filterKeys { it != "client" }) {
            for (clientForm in listOf("unresolvable", "resolvable", "inactive")) {
                val original =
                    createLocalEvaluationResponseFrom(
                        *warningReasons.map { runtimeWarningFlag(it.value, it, runtimeJson) }.toTypedArray(),
                    )
                val serverDefinitions =
                    createLocalEvaluationResponseFrom(
                        *warningReasons.map { runtimeWarningFlag(it.value, it, "\"server\"") }.toTypedArray(),
                    )
                val clientDefinitions =
                    createLocalEvaluationResponseFrom(
                        *warningReasons.map {
                            if (clientForm == "resolvable") {
                                unresolvedTestFlag(it.value, runtimeJson = "\"client\"")
                            } else {
                                runtimeWarningFlag(it.value, it, "\"client\"", active = clientForm != "inactive")
                            }
                        }.toTypedArray(),
                    )
                val definitions = listOf(original, serverDefinitions, clientDefinitions, original, original)
                val server = createMockHttp(*definitions.map { jsonResponse(it) }.toTypedArray(), notModifiedResponse())
                val logger = TestLogger()
                val provider = TestFlagDefinitionCacheProvider(shouldFetch = !fromCache)
                val featureFlags = localFeatureFlags(server, logger, provider)
                val beforeClient = if (runtime == "server") 1 else 2
                val expectedCounts = listOf(1, beforeClient, beforeClient, beforeClient + 1, beforeClient + 1)
                for ((index, json) in definitions.withIndex()) {
                    if (fromCache) provider.cacheData = serializedDefinitions(json)
                    featureFlags.loadFeatureFlagDefinitions()
                    for (reason in warningReasons) {
                        assertEquals(
                            expectedCounts[index],
                            logger.unresolvableWarnings(reason.value, reason),
                            "$runtime / $clientForm / load $index / $reason",
                        )
                    }
                }
                featureFlags.loadFeatureFlagDefinitions()
                assertEquals(2 * (beforeClient + 1), logger.warnings.size, "unchanged cache or 304 does not repeat warnings")
                assertEquals(if (fromCache) 0 else 6, server.requestCount, "no remote evaluation from the scan")
            }
        }
    }

    @Test
    fun `loading a definition local evaluation never resolves logs one warning`() {
        val definitions = createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true))
        val refreshes =
            listOf(
                "unchanged definitions" to listOf(jsonResponse(definitions), jsonResponse(definitions)),
                "304 not modified" to listOf(jsonResponseWithEtag(definitions, "\"v1\""), notModifiedResponse("\"v1\"")),
            )
        for ((name, responses) in refreshes) {
            val logger = TestLogger()
            val mockServer = createMockHttp(*responses.toTypedArray())
            val featureFlags = localFeatureFlags(mockServer, logger)

            featureFlags.loadFeatureFlagDefinitions()
            featureFlags.loadFeatureFlagDefinitions()

            assertEquals(1, logger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY), name)
            assertEquals(2, mockServer.requestCount, "$name: only the definitions loads")
        }
    }

    @Test
    fun `a shared-cache load of the same definition does not repeat the warning`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true))))
        val provider = TestFlagDefinitionCacheProvider(shouldFetch = true)
        val featureFlags = localFeatureFlags(mockServer, logger, provider)

        featureFlags.loadFeatureFlagDefinitions()
        provider.cacheData = roundTripFlagDefinitionCacheData(createTestConfig(), provider.cacheData)
        provider.shouldFetch = false
        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.loadFeatureFlagDefinitions()

        assertEquals(2, provider.getCalls, "both refreshes loaded from the shared cache")
        assertEquals(1, logger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY))
        assertEquals(1, mockServer.requestCount, "no remote feature flag evaluation request")

        val followerLogger = TestLogger()
        val follower = localFeatureFlags(MockWebServer().apply { start() }, followerLogger, provider)
        follower.loadFeatureFlagDefinitions()
        follower.loadFeatureFlagDefinitions()
        assertEquals(1, followerLogger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY))
    }

    @Test
    fun `a changed definition local evaluation never resolves logs the warning again`() {
        val logger = TestLogger()
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true))),
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true, version = 2))),
                jsonResponse(
                    createLocalEvaluationResponseFrom(
                        unresolvedTestFlag("checkout", continuity = true, version = 2, rolloutPercentage = 50),
                    ),
                ),
            )
        val featureFlags = localFeatureFlags(mockServer, logger)

        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.loadFeatureFlagDefinitions()
        assertEquals(2, logger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY))

        featureFlags.loadFeatureFlagDefinitions()
        assertEquals(
            3,
            logger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY),
            "a changed definition warns again even when the version is the same",
        )
    }

    @Test
    fun `loading definitions local evaluation does not support logs one unsupported_definition warning`() {
        val logger = TestLogger()
        val definitions =
            createLocalEvaluationResponseFrom(
                unresolvedTestFlag("static-cohort", "[$staticCohort]"),
                unresolvedTestFlag(
                    "unknown-operator",
                    """[{"key": "plan", "value": "pro", "operator": "some_future_operator", "type": "person"}]""",
                ),
                unresolvedTestFlag(
                    "malformed-value",
                    """[{"key": "version", "value": "not-a-version", "operator": "semver_gt", "type": "person"}]""",
                ),
                unresolvedTestFlag("missing-dependency", "[${dependsOn("gone")}]"),
                unresolvedTestFlag(
                    "circular-dependency",
                    """[{"key": "x", "type": "flag", "value": true, "operator": "flag_evaluates_to", "dependency_chain": []}]""",
                ),
                unresolvedTestFlag("continuity", continuity = true),
                unresolvedTestFlag("needs-context", "[$planIsPro]"),
                unresolvedTestFlag("needs-dependency", "[${dependsOn("continuity")}]"),
                unresolvedTestFlag("holdout", holdoutJson = """{"id": 1, "exclusion_percentage": 50}"""),
                unresolvedTestFlag("zero-holdout", holdoutJson = """{"id": 2, "exclusion_percentage": 0}"""),
                unresolvedTestFlag("disabled", "[$staticCohort]", active = false),
                unresolvedTestFlag("resolvable"),
            )
        val mockServer = createMockHttp(jsonResponse(definitions), jsonResponse(definitions))
        val featureFlags = localFeatureFlags(mockServer, logger)

        featureFlags.loadFeatureFlagDefinitions()
        featureFlags.loadFeatureFlagDefinitions()

        val unsupported = "(reason: ${PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION.value}): "
        val warning = logger.warnings.single { it.contains(unsupported) }
        assertEquals(
            setOf("static-cohort", "unknown-operator", "malformed-value", "missing-dependency", "circular-dependency"),
            warning.substringAfter(unsupported).substringBefore(". ").split(", ").toSet(),
        )
        assertEquals(1, logger.unresolvableWarnings("continuity", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY))
        assertEquals(2, logger.warnings.size)
    }

    @Test
    fun `a flag that is inactive for one load does not warn again, a removed flag does when it returns`() {
        val logger = TestLogger()
        val checkout = unresolvedTestFlag("checkout", continuity = true)
        val mockServer =
            createMockHttp(
                jsonResponse(createLocalEvaluationResponseFrom(checkout)),
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("checkout", continuity = true, active = false))),
                jsonResponse(createLocalEvaluationResponseFrom(checkout)),
                jsonResponse(createLocalEvaluationResponseFrom(unresolvedTestFlag("beta-ui"))),
                jsonResponse(createLocalEvaluationResponseFrom(checkout)),
            )
        val featureFlags = localFeatureFlags(mockServer, logger)

        repeat(3) { featureFlags.loadFeatureFlagDefinitions() }
        assertEquals(1, logger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY))

        // Removed keys are forgotten, so the warning history stays bounded by the loaded definitions.
        repeat(2) { featureFlags.loadFeatureFlagDefinitions() }
        assertEquals(2, logger.unresolvableWarnings("checkout", PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY))
    }

    private class ReadRetryClock(var nowMillis: Long = 1_000_000L) : PostHogDateProvider {
        override fun currentDate(): Date = Date(nowMillis)

        override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMillis + seconds * 1000L)

        override fun currentTimeMillis(): Long = nowMillis

        override fun nanoTime(): Long = nowMillis * 1_000_000L
    }

    private class ReadRetryRun(
        val featureFlags: PostHogFeatureFlags,
        val dispatcher: CountingDispatcher,
        val clock: ReadRetryClock,
        val definitionsAvailable: AtomicBoolean,
    ) {
        private var reads = 0

        fun read(): Any? = featureFlags.getFeatureFlag("beta-ui", defaultValue = "default", distinctId = "user-${reads++}")

        fun evaluateFlags(
            distinctId: String,
            onlyEvaluateLocally: Boolean,
        ): EvaluateFlagsResult =
            featureFlags.evaluateFlags(
                distinctId = distinctId,
                groups = null,
                personProperties = null,
                groupProperties = null,
                flagKeys = null,
                onlyEvaluateLocally = onlyEvaluateLocally,
                disableGeoip = false,
            )

        fun advanceAndRead(millis: Long): Any? {
            clock.nowMillis += millis
            return read()
        }

        val definitionRequests: Int get() = dispatcher.localEvaluationCalls.get()
    }

    // The poller is off so the initial load runs synchronously here, as the poller's startup load would.
    // With loadAtStartup false, no initial load runs, as when a read wins the race with the startup task.
    private fun readRetryRun(
        pollIntervalSeconds: Int,
        loadAtStartup: Boolean = true,
    ): ReadRetryRun {
        val definitionsAvailable = AtomicBoolean(false)
        val dispatcher =
            CountingDispatcher(
                {
                    if (definitionsAvailable.get()) {
                        jsonResponse(createLocalEvaluationResponse("beta-ui"))
                    } else {
                        errorResponse(503)
                    }
                },
                { jsonResponse(createFlagsResponse("beta-ui", enabled = false)) },
            )
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()
        cleanup.add { mockServer.shutdown() }
        val clock = ReadRetryClock()
        val config = createTestConfig(host = mockServer.url("/").toString()).apply { dateProvider = clock }
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = pollIntervalSeconds,
                pollerEnabled = false,
            ).also { cleanup.add { it.shutDown() } }
        if (loadAtStartup) {
            featureFlags.loadFeatureFlagDefinitions()
            assertEquals(1, dispatcher.localEvaluationCalls.get(), "initial load must fail once")
        }
        return ReadRetryRun(featureFlags, dispatcher, clock, definitionsAvailable)
    }

    @Test
    fun `polling disabled retries a failed initial load on reads with a doubling backoff capped at 60s`() {
        val run = readRetryRun(pollIntervalSeconds = 0)

        repeat(20) { assertEquals(false, run.read()) }
        assertEquals(1, run.definitionRequests, "reads during the 5s backoff must not request definitions")

        run.advanceAndRead(5_000)
        assertEquals(2, run.definitionRequests)
        run.advanceAndRead(5_000)
        assertEquals(2, run.definitionRequests, "backoff doubles to 10s")
        run.advanceAndRead(5_000)
        assertEquals(3, run.definitionRequests)

        run.advanceAndRead(20_000)
        assertEquals(4, run.definitionRequests)
        run.advanceAndRead(40_000)
        assertEquals(5, run.definitionRequests)
        run.advanceAndRead(60_000)
        assertEquals(6, run.definitionRequests)
        run.advanceAndRead(59_999)
        assertEquals(6, run.definitionRequests, "backoff is capped at 60s")
        run.advanceAndRead(1)
        assertEquals(7, run.definitionRequests)
    }

    private fun assertEvaluateFlagsRetriesAfterBackoffForRepeatedDistinctId(onlyEvaluateLocally: Boolean) {
        val run = readRetryRun(pollIntervalSeconds = 0)

        // A read during the 5s backoff falls back to /flags and caches the result for user-1.
        run.evaluateFlags("user-1", onlyEvaluateLocally = false)
        assertEquals(1, run.dispatcher.flagsCalls.get())
        assertEquals(1, run.definitionRequests)

        run.definitionsAvailable.set(true)
        run.clock.nowMillis += 5_000

        val recovered = run.evaluateFlags("user-1", onlyEvaluateLocally = onlyEvaluateLocally)
        assertEquals(2, run.definitionRequests, "evaluateFlags must retry the load once the backoff passed")
        assertEquals(true, recovered.flags["beta-ui"]?.enabled)
        assertEquals(1, run.dispatcher.flagsCalls.get(), "the flag must evaluate locally")
    }

    @Test
    fun `polling disabled evaluateFlags retries a failed initial load after backoff for a cached distinctId`() {
        assertEvaluateFlagsRetriesAfterBackoffForRepeatedDistinctId(onlyEvaluateLocally = false)
    }

    @Test
    fun `polling disabled local-only evaluateFlags retries a failed initial load after backoff for a cached distinctId`() {
        assertEvaluateFlagsRetriesAfterBackoffForRepeatedDistinctId(onlyEvaluateLocally = true)
    }

    @Test
    fun `polling disabled evaluateFlags does not retry the load during the backoff`() {
        val run = readRetryRun(pollIntervalSeconds = 0)

        repeat(3) { run.evaluateFlags("user-1", onlyEvaluateLocally = false) }
        assertEquals(1, run.definitionRequests)
        assertEquals(1, run.dispatcher.flagsCalls.get(), "the cached /flags result must be reused")
    }

    @Test
    fun `polling disabled stops read retries once a retry succeeds`() {
        val run = readRetryRun(pollIntervalSeconds = 0)
        run.definitionsAvailable.set(true)

        assertEquals(true, run.advanceAndRead(5_000))
        assertEquals(2, run.definitionRequests)
        assertEquals(0, run.dispatcher.flagsCalls.get(), "the flag must evaluate locally")

        assertEquals(true, run.advanceAndRead(30 * 60 * 1000L))
        assertEquals(2, run.definitionRequests)
    }

    @Test
    fun `polling disabled manual reload ignores the read retry backoff and its success ends retries`() {
        val run = readRetryRun(pollIntervalSeconds = 0)
        run.definitionsAvailable.set(true)

        run.featureFlags.loadFeatureFlagDefinitions()
        assertEquals(2, run.definitionRequests, "manual reload must fetch during the backoff")

        assertEquals(true, run.advanceAndRead(60_000))
        assertEquals(2, run.definitionRequests)
    }

    @Test
    fun `polling disabled read retry that passed the unloaded check skips the load once another load succeeded`() {
        val run = readRetryRun(pollIntervalSeconds = 0)
        run.definitionsAvailable.set(true)
        run.featureFlags.loadFeatureFlagDefinitions()
        assertEquals(2, run.definitionRequests)
        run.clock.nowMillis += 5_000

        // A read that saw no definitions just before the load above succeeded reaches this path afterwards.
        run.featureFlags.loadFlagDefinitionsForPoller()

        assertEquals(2, run.definitionRequests, "a read retry must not fetch once definitions are loaded")
    }

    @Test
    fun `polling disabled startup load after a failed read waits for the retry backoff`() {
        val run = readRetryRun(pollIntervalSeconds = 0, loadAtStartup = false)

        // The read wins the race with the asynchronous startup task and fails.
        assertEquals(false, run.read())
        assertEquals(1, run.definitionRequests)

        run.featureFlags.loadFlagDefinitionsForPoller()
        assertEquals(1, run.definitionRequests, "the startup load must respect the backoff after the failed read")
    }

    @Test
    fun `polling disabled startup load after a successful read does not fetch again`() {
        val run = readRetryRun(pollIntervalSeconds = 0, loadAtStartup = false)
        run.definitionsAvailable.set(true)

        // The read wins the race with the asynchronous startup task and loads the definitions.
        assertEquals(true, run.read())
        assertEquals(1, run.definitionRequests)

        run.featureFlags.loadFlagDefinitionsForPoller()
        assertEquals(1, run.definitionRequests, "the startup load must skip once definitions are loaded")
    }

    @Test
    fun `polling disabled read waiting on a failing in-flight load does not start another load`() {
        val logger = TestLogger()
        val requestStarted = CountDownLatch(1)
        val releaseResponse = gate()
        val dispatcher =
            CountingDispatcher(
                {
                    requestStarted.countDown()
                    check(releaseResponse.await(10, TimeUnit.SECONDS))
                    errorResponse(503)
                },
                { jsonResponse(createFlagsResponse("beta-ui", enabled = false)) },
            )
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()
        cleanup.add { mockServer.shutdown() }
        val config = createTestConfig(logger, mockServer.url("/").toString())
        val featureFlags =
            PostHogFeatureFlags(
                config,
                PostHogApi(config),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollIntervalSeconds = 0,
                pollerEnabled = false,
            ).also { cleanup.add { it.shutDown() } }

        val owner = worker { featureFlags.loadFlagDefinitionsForPoller() }.also { it.start() }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        val reader =
            worker {
                assertEquals(false, featureFlags.getFeatureFlag("beta-ui", defaultValue = "default", distinctId = "user-1"))
            }.also { it.start() }
        awaitWaiting(reader, "loadFeatureFlagDefinitions")
        releaseResponse.countDown()
        listOf(owner, reader).forEach { it.join(5_000) }
        assertFalse(owner.isAlive)
        assertFalse(reader.isAlive)

        assertEquals(1, dispatcher.localEvaluationCalls.get(), "the waiting read must not retry the failed load")
        assertTrue(logger.containsLog("In-flight definitions load failed, skipping duplicate request"))
        assertFalse(logger.containsLog("Definitions loaded by another thread"))
    }

    @Test
    fun `polling enabled keeps retrying a failed initial load on every read`() {
        val run = readRetryRun(pollIntervalSeconds = 30)

        repeat(3) { run.read() }
        assertEquals(4, run.definitionRequests)
    }
}
