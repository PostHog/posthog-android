package com.posthog.server

import com.posthog.PostHogBeforeSend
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
    ): PostHogInterface {
        val server = MockWebServer()
        server.dispatcher =
            CountingDispatcher(
                { definitionsResponse?.let { jsonResponse(it) } ?: MockResponse().setResponseCode(503) },
                { MockResponse().setResponseCode(503) },
            )
        server.start()
        cleanup.add { server.shutdown() }

        val builder =
            PostHogConfig.builder(TEST_PROJECT_TOKEN)
                .host(server.url("/").toString())
                .localEvaluation(true)
                .pollIntervalSeconds(3600)
                .flushIntervalSeconds(3600)
        if (definitionsResponse != null) builder.personalApiKey("phx_test_personal_api_key")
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
    ): Map<String, Any> {
        val before = flagCalledProperties.size
        assertTrue(client.evaluateFlags(distinctId, onlyEvaluateLocally = true).isEnabled("beta-ui"))
        assertEquals(before + 1, flagCalledProperties.size)
        val props = flagCalledProperties.last()
        assertEquals("beta-ui", props["\$feature_flag"])
        assertEquals(true, props["\$feature_flag_response"])
        assertEquals(true, props["locally_evaluated"])
        return props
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

        provider.data = parse(definitions(minimalFlagCalledEvents = null).replace("\"version\": 1", "\"version\": 2"))
        client.reloadFeatureFlags()

        assertFull(evaluateBetaUi(client, "user-2"))
    }

    private class CacheProvider(definitions: String) : PostHogBlockingFlagDefinitionCacheProvider() {
        @Volatile var data: Map<String, Any?>? = parse(definitions)

        override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

        override fun getFlagDefinitionsBlocking(): Map<String, Any?>? = data

        override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}

        override fun shutdownBlocking() {}
    }

    private companion object {
        fun parse(json: String): Map<String, Any?> =
            com.posthog.PostHogConfig(TEST_PROJECT_TOKEN).serializer.deserialize(StringReader(json))
    }
}
