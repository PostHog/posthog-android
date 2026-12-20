package com.posthog.server

import com.posthog.PostHogBeforeSend
import com.posthog.PostHogStateless
import com.posthog.internal.FeatureFlag
import com.posthog.internal.FeatureFlagMetadata
import com.posthog.server.internal.FeatureFlagCacheKey
import com.posthog.server.internal.PostHogFeatureFlagCache
import com.posthog.server.internal.PostHogFeatureFlags
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.StringReader
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class PostHogMinimalFlagCalledEventsTest {
    private val cleanup = mutableListOf<() -> Unit>()
    private val flagCalledProperties = CopyOnWriteArrayList<Map<String, Any>>()

    @AfterTest
    fun tearDown() {
        cleanup.asReversed().forEach { it() }
    }

    private fun definitions(
        minimalFlagCalledEvents: Boolean?,
        hasExperiment: Boolean? = false,
    ): String {
        val response = createLocalEvaluationResponse("beta-ui", hasExperiment = hasExperiment)
        return if (minimalFlagCalledEvents == null) {
            response
        } else {
            response.replaceFirst("{", "{\"minimal_flag_called_events\": $minimalFlagCalledEvents,")
        }
    }

    private fun client(
        definitionsResponse: String? = null,
        cacheProvider: PostHogFlagDefinitionCacheProvider? = null,
        flagsResponse: String? = null,
        definitionsResponses: (() -> MockResponse)? = null,
    ): PostHogInterface {
        val server = MockWebServer()
        server.dispatcher =
            CountingDispatcher(
                definitionsResponses
                    ?: { definitionsResponse?.let { jsonResponse(it) } ?: MockResponse().setResponseCode(503) },
                { flagsResponse?.let { jsonResponse(it) } ?: MockResponse().setResponseCode(503) },
            )
        server.start()
        cleanup.add { server.shutdown() }

        val builder =
            PostHogConfig.builder(TEST_PROJECT_TOKEN)
                .host(server.url("/").toString())
                .localEvaluation(true)
                .pollIntervalSeconds(3600)
                .flushIntervalSeconds(3600)
        if (definitionsResponse != null || definitionsResponses != null) builder.personalApiKey("phx_test_personal_api_key")
        cacheProvider?.let { builder.flagDefinitionCacheProvider(it) }
        val config = builder.build()
        config.addBeforeSend(
            PostHogBeforeSend { event ->
                if (event.event == "\$feature_flag_called") {
                    flagCalledProperties.add(event.properties.orEmpty().toMap())
                }
                null
            },
        )
        val client = PostHog.with(config)
        cleanup.add { client.close() }
        return client
    }

    private fun evaluateBetaUi(
        client: PostHogInterface,
        distinctId: String,
    ): Map<String, Any> = readBetaUi(client.evaluateFlags(distinctId, onlyEvaluateLocally = true))

    private fun readBetaUi(evaluations: PostHogFeatureFlagEvaluations): Map<String, Any> {
        val before = flagCalledProperties.size
        assertTrue(evaluations.isEnabled("beta-ui"))
        assertEquals(before + 1, flagCalledProperties.size)
        val props = flagCalledProperties.last()
        assertEquals("beta-ui", props["\$feature_flag"])
        assertEquals(true, props["\$feature_flag_response"])
        assertEquals(true, props["locally_evaluated"])
        return props
    }

    private fun remoteFlags(
        minimalFlagCalledEvents: Boolean?,
        key: String = "remote-flag",
    ): String {
        val gate = minimalFlagCalledEvents?.let { ",\"minimalFlagCalledEvents\": $it" } ?: ""
        return """
            {
                "flags": {
                    "$key": {
                        "key": "$key",
                        "enabled": true,
                        "variant": null,
                        "metadata": {"id": 2, "version": 1, "payload": null, "has_experiment": false},
                        "reason": {"code": "condition_match", "description": "Matched condition set 1", "condition_index": 0}
                    }
                },
                "requestId": "request-1"
                $gate
            }
            """.trimIndent()
    }

    private fun assertMinimal(props: Map<String, Any>) {
        assertEquals(false, props["\$feature_flag_has_experiment"])
        assertFalse(props.containsKey("\$feature_flag_definitions_loaded_at"), "minimal events strip non-allowlisted properties")
    }

    private fun assertFull(props: Map<String, Any>) {
        assertTrue(props.containsKey("\$feature_flag_definitions_loaded_at"), "full events keep every property")
    }

    @Test
    fun `minimal_flag_called_events from API definitions minimizes locally evaluated flag called events`() {
        val client = client(definitionsResponse = definitions(minimalFlagCalledEvents = true))

        assertMinimal(evaluateBetaUi(client, "user-1"))
    }

    @Test
    fun `minimal_flag_called_events from cache provider minimizes locally evaluated flag called events`() {
        val client = client(cacheProvider = CacheProvider(definitions(minimalFlagCalledEvents = true)))

        assertMinimal(evaluateBetaUi(client, "user-1"))
    }

    @Test
    fun `cached definitions with a non-boolean minimal_flag_called_events load with full flag called events`() {
        listOf("\"true\"", "1", "0", "{}", "[]").forEachIndexed { index, raw ->
            val cached =
                createLocalEvaluationResponse(
                    "beta-ui",
                    hasExperiment = false,
                ).replaceFirst("{", "{\"minimal_flag_called_events\": $raw,")
            val client = client(cacheProvider = CacheProvider(cached))

            assertFull(evaluateBetaUi(client, "user-$index"))
        }
    }

    @Test
    fun `definitions without minimal_flag_called_events keep full flag called events`() {
        val client = client(definitionsResponse = definitions(minimalFlagCalledEvents = null))

        assertFull(evaluateBetaUi(client, "user-1"))
    }

    @Test
    fun `experiment linked flag keeps full flag called events when minimal_flag_called_events is on`() {
        val client = client(definitionsResponse = definitions(minimalFlagCalledEvents = true, hasExperiment = true))

        val props = evaluateBetaUi(client, "user-1")
        assertEquals(true, props["\$feature_flag_has_experiment"])
        assertFull(props)
    }

    @Test
    fun `new definitions without minimal_flag_called_events reset the gate`() {
        val provider = CacheProvider(definitions(minimalFlagCalledEvents = true))
        val client = client(cacheProvider = provider)
        assertMinimal(evaluateBetaUi(client, "user-1"))

        provider.data = parse(definitions(minimalFlagCalledEvents = null))
        client.reloadFeatureFlags()

        assertFull(evaluateBetaUi(client, "user-2"))
    }

    @Test
    fun `unknown experiment linkage keeps full flag called events when minimal_flag_called_events is on`() {
        val client = client(definitionsResponse = definitions(minimalFlagCalledEvents = true, hasExperiment = null))

        val props = evaluateBetaUi(client, "user-1")
        assertFalse(props.containsKey("\$feature_flag_has_experiment"))
        assertFull(props)
    }

    @Test
    fun `not modified definitions response keeps minimal_flag_called_events`() {
        var calls = 0
        val client =
            client(
                definitionsResponses = {
                    if (calls++ == 0) {
                        jsonResponseWithEtag(definitions(minimalFlagCalledEvents = true), "\"v1\"")
                    } else {
                        notModifiedResponse("\"v1\"")
                    }
                },
            )
        assertMinimal(evaluateBetaUi(client, "user-1"))

        client.reloadFeatureFlags()

        assertEquals(2, calls)
        assertMinimal(evaluateBetaUi(client, "user-2"))
    }

    @Test
    fun `evaluations snapshot keeps the minimal_flag_called_events gate after a reload clears it`() {
        val provider = CacheProvider(definitions(minimalFlagCalledEvents = true))
        val client = client(cacheProvider = provider)
        val evaluations = client.evaluateFlags("user-1", onlyEvaluateLocally = true)

        provider.data = parse(definitions(minimalFlagCalledEvents = null))
        client.reloadFeatureFlags()

        assertMinimal(readBetaUi(evaluations))
    }

    @Test
    fun `evaluations snapshot keeps full events after a reload turns minimal_flag_called_events on`() {
        val provider = CacheProvider(definitions(minimalFlagCalledEvents = null))
        val client = client(cacheProvider = provider)
        val evaluations = client.evaluateFlags("user-1", onlyEvaluateLocally = true)

        provider.data = parse(definitions(minimalFlagCalledEvents = true))
        client.reloadFeatureFlags()

        assertFull(readBetaUi(evaluations))
    }

    @Test
    fun `remote fallback without minimalFlagCalledEvents keeps full flag called event`() {
        val client =
            client(
                definitionsResponse = definitions(minimalFlagCalledEvents = true),
                flagsResponse = remoteFlags(minimalFlagCalledEvents = null),
            )

        val evaluations = client.evaluateFlags("user-1", flagKeys = listOf("remote-flag"))
        assertTrue(evaluations.isEnabled("remote-flag"))

        val props = flagCalledProperties.single()
        assertEquals(null, props["locally_evaluated"])
        assertEquals(false, props["\$feature_flag_has_experiment"])
        assertFull(props)
    }

    @Test
    fun `remote fallback with minimalFlagCalledEvents minimizes flag called event`() {
        val client =
            client(
                definitionsResponse = definitions(minimalFlagCalledEvents = null),
                flagsResponse = remoteFlags(minimalFlagCalledEvents = true),
            )

        val evaluations = client.evaluateFlags("user-1", flagKeys = listOf("remote-flag"))
        assertTrue(evaluations.isEnabled("remote-flag"))

        val props = flagCalledProperties.single()
        assertEquals(null, props["locally_evaluated"])
        assertEquals("request-1", props["\$feature_flag_request_id"])
        assertMinimal(props)
    }

    private fun readFlag(
        evaluations: PostHogFeatureFlagEvaluations,
        key: String,
    ): Map<String, Any> {
        val before = flagCalledProperties.size
        assertTrue(evaluations.isEnabled(key), key)
        assertEquals(before + 1, flagCalledProperties.size, "one event for $key")
        return flagCalledProperties.last().also { assertEquals(key, it["\$feature_flag"]) }
    }

    private fun assertGate(
        minimal: Boolean,
        props: Map<String, Any>,
    ) = if (minimal) assertMinimal(props) else assertFull(props)

    private fun mixedEvaluations(
        client: PostHogInterface,
        distinctId: String,
    ): PostHogFeatureFlagEvaluations = client.evaluateFlags(distinctId, flagKeys = listOf("beta-ui", "remote-flag"))

    @Suppress("UNCHECKED_CAST")
    private fun clearFlagCalledDedup(client: PostHogInterface) {
        val dedup = PostHogStateless::class.java.getDeclaredField("featureFlagsCalled").apply { isAccessible = true }.get(client)
        dedup.javaClass.getDeclaredMethod("clear").apply { isAccessible = true }.invoke(dedup)
    }

    @Test
    fun `mixed evaluations snapshot uses the local gate for local flags and the flags gate for remote flags`() {
        listOf(true to false, false to true).forEach { (localGate, remoteGate) ->
            flagCalledProperties.clear()
            val client =
                client(
                    cacheProvider = CacheProvider(definitions(minimalFlagCalledEvents = localGate)),
                    flagsResponse = remoteFlags(minimalFlagCalledEvents = remoteGate),
                )
            val evaluations = mixedEvaluations(client, "user-1")

            val local = readFlag(evaluations, "beta-ui")
            assertEquals(true, local["locally_evaluated"])
            assertGate(localGate, local)
            val remote = readFlag(evaluations, "remote-flag")
            assertEquals(null, remote["locally_evaluated"])
            assertGate(remoteGate, remote)
        }
    }

    @Test
    fun `only and onlyAccessed keep both gates after a reload with the opposite gate`() {
        val provider = CacheProvider(definitions(minimalFlagCalledEvents = true))
        val client = client(cacheProvider = provider, flagsResponse = remoteFlags(minimalFlagCalledEvents = false))
        val evaluations = mixedEvaluations(client, "user-1")
        readFlag(evaluations, "beta-ui")
        readFlag(evaluations, "remote-flag")
        val filtered = evaluations.only("beta-ui", "remote-flag")
        val accessed = evaluations.onlyAccessed()

        provider.data = parse(definitions(minimalFlagCalledEvents = false))
        client.reloadFeatureFlags()

        listOf(filtered, accessed).forEach { clone ->
            clearFlagCalledDedup(client)
            assertMinimal(readFlag(clone, "beta-ui"))
            assertFull(readFlag(clone, "remote-flag"))
        }
    }

    @Test
    fun `inconclusive local flag that falls back to flags uses the flags gate`() {
        listOf(true to false, false to true).forEach { (localGate, remoteGate) ->
            flagCalledProperties.clear()
            val definitions =
                createLocalEvaluationResponseFrom(emailGatedFlagDefinition("gated-flag"))
                    .replaceFirst("{", "{\"minimal_flag_called_events\": $localGate,")
            val client =
                client(
                    cacheProvider = CacheProvider(definitions),
                    flagsResponse = remoteFlags(minimalFlagCalledEvents = remoteGate, key = "gated-flag"),
                )
            val evaluations = client.evaluateFlags("user-1", flagKeys = listOf("gated-flag"))

            val props = readFlag(evaluations, "gated-flag")
            assertEquals(null, props["locally_evaluated"], "the value came from /flags")
            assertGate(remoteGate, props)
        }
    }

    @Test
    fun `single flag remote fallback uses the minimalFlagCalledEvents gate of its response`() {
        val minimalClient =
            client(
                definitionsResponse = definitions(minimalFlagCalledEvents = null),
                flagsResponse = remoteFlags(minimalFlagCalledEvents = true),
            )
        assertEquals(true, getFlagInRequestContext(minimalClient, "remote-flag"))
        assertFalse(flagCalledProperties.single().containsKey(REQUEST_MARKER), "minimal events strip request properties")

        flagCalledProperties.clear()
        val fullClient =
            client(
                definitionsResponse = definitions(minimalFlagCalledEvents = true),
                flagsResponse = remoteFlags(minimalFlagCalledEvents = null),
            )
        assertEquals(true, getFlagInRequestContext(fullClient, "remote-flag"))
        assertTrue(flagCalledProperties.single().containsKey(REQUEST_MARKER), "full events keep request properties")
    }

    @Test
    fun `single flag event takes its properties and minimal gate from the same cache entry`() {
        val server = MockWebServer()
        server.dispatcher = CountingDispatcher({ MockResponse().setResponseCode(503) }, { MockResponse().setResponseCode(503) })
        server.start()
        cleanup.add { server.shutdown() }
        val config =
            PostHogConfig.builder(TEST_PROJECT_TOKEN)
                .host(server.url("/").toString())
                .flushIntervalSeconds(3600)
                .build()
        config.addBeforeSend(
            PostHogBeforeSend { event ->
                if (event.event == "\$feature_flag_called") flagCalledProperties.add(event.properties.orEmpty().toMap())
                null
            },
        )
        val client = PostHog.with(config)
        cleanup.add { client.close() }
        val featureFlags = PostHogStateless::class.java.getDeclaredField("featureFlags").apply { isAccessible = true }.get(client)
        val cache =
            PostHogFeatureFlags::class.java.getDeclaredField("cache").apply { isAccessible = true }
                .get(featureFlags) as PostHogFeatureFlagCache
        val cacheKey = FeatureFlagCacheKey("user-1", null, null, null)
        // A concurrent /flags response replaces the entry while the event reads it: the newer entry
        // turns minimal events on and carries a different flag id.
        val olderFlags =
            object : HashMap<String, FeatureFlag>(mapOf("remote-flag" to remoteFlag(flagId = 1))) {
                override fun get(key: String): FeatureFlag? {
                    if (Thread.currentThread().stackTrace.any { it.methodName.startsWith("sendFeatureFlagCalled") }) {
                        cache.put(cacheKey, mapOf("remote-flag" to remoteFlag(flagId = 2)), minimalFlagCalledEvents = true)
                    }
                    return super.get(key)
                }
            }
        cache.put(cacheKey, olderFlags, minimalFlagCalledEvents = false)

        PostHogRequestContext.withContext(PostHogRequestContextData(properties = mapOf(REQUEST_MARKER to "1"))) {
            @Suppress("DEPRECATION")
            client.getFeatureFlag("user-1", "remote-flag")
        }

        val props = flagCalledProperties.single()
        assertEquals(1, props["\$feature_flag_id"])
        assertTrue(props.containsKey(REQUEST_MARKER), "the older entry's gate keeps the event full: $props")
    }

    private fun remoteFlag(flagId: Int): FeatureFlag =
        FeatureFlag(
            key = "remote-flag",
            enabled = true,
            variant = null,
            metadata = FeatureFlagMetadata(id = flagId, payload = null, version = 1, hasExperiment = false),
            reason = null,
        )

    @Suppress("DEPRECATION")
    private fun getFlagInRequestContext(
        client: PostHogInterface,
        key: String,
    ): Any? =
        PostHogRequestContext.withContext(PostHogRequestContextData(properties = mapOf(REQUEST_MARKER to "1"))) {
            client.getFeatureFlag("user-1", key)
        }

    private class CacheProvider(definitions: String) : PostHogBlockingFlagDefinitionCacheProvider() {
        @Volatile var data: Map<String, Any?>? = parse(definitions)

        override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

        override fun getFlagDefinitionsBlocking(): Map<String, Any?>? = data

        override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}

        override fun shutdownBlocking() {}
    }

    private companion object {
        const val REQUEST_MARKER = "request_marker"

        fun parse(json: String): Map<String, Any?> =
            com.posthog.PostHogConfig(TEST_PROJECT_TOKEN).serializer.deserialize(StringReader(json))
    }
}
