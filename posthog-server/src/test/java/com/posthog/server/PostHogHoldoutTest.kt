package com.posthog.server

import com.google.gson.Gson
import com.posthog.PostHogOnFeatureFlags
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Experiment holdouts evaluated locally (sdk-specs local-feature-flag-evaluator, "Experiment
 * holdouts precede release conditions" and "Holdout membership uses backend-compatible bucketing").
 *
 * Holdout hashes used below, as `sha1("holdout-<identifier>")` scaled to [0, 1]:
 * user-1 0.17805599206573022, user-5 0.6563813925994418.
 */
@Suppress("DEPRECATION")
internal class PostHogHoldoutTest {
    private class CountingDispatcher(private val definitions: String) : Dispatcher() {
        val flagsRequests = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.contains("local_evaluation") -> jsonResponse(definitions)
                path.contains("/flags") -> {
                    flagsRequests.incrementAndGet()
                    jsonResponse(createEmptyFlagsResponse())
                }
                else -> MockResponse().setResponseCode(200)
            }
        }
    }

    private fun withPostHog(
        vararg flags: String,
        block: (PostHogInterface, CountingDispatcher) -> Unit,
    ) {
        val dispatcher =
            CountingDispatcher(
                """{"flags": [${flags.joinToString(",")}], "group_type_mapping": {"0": "company"}, "cohorts": {}}""",
            )
        val mockServer = MockWebServer()
        mockServer.dispatcher = dispatcher
        mockServer.start()
        val postHog =
            PostHog.with(
                PostHogConfig.builder(TEST_PROJECT_TOKEN)
                    .host(mockServer.url("/").toString())
                    .personalApiKey("phx_test_personal_api_key")
                    .sendFeatureFlagEvent(false)
                    .build(),
            )
        try {
            block(postHog, dispatcher)
        } finally {
            postHog.close()
            mockServer.shutdown()
        }
    }

    private fun holdoutFlag(
        holdout: String?,
        key: String = "checkout",
        conditions: String = """[{"properties": [], "rollout_percentage": 100}]""",
        active: Boolean = true,
        extraFilters: String = "",
        extraFlag: String = "",
    ): String =
        """
        {"id": 1, "key": "$key", "name": "$key", "active": $active, "version": 1, $extraFlag
         "filters": {${holdout?.let { "\"holdout\": $it," } ?: ""} $extraFilters
           "groups": $conditions,
           "multivariate": {"variants": [{"key": "control", "rollout_percentage": 100}, {"key": "test", "rollout_percentage": 0}]},
           "payloads": {"holdout-727": "\"held out\"", "control": "\"control payload\""}}}
        """.trimIndent()

    private fun holdout(percentage: Any): String = """{"id": 727, "exclusion_percentage": $percentage}"""

    private fun localOnly(
        groups: Map<String, String> = emptyMap(),
        deviceId: String? = null,
        personProperties: Map<String, Any?> = emptyMap(),
    ): PostHogEvaluateFlagsOptions =
        PostHogEvaluateFlagsOptions.builder()
            .groups(groups)
            .personProperties(personProperties)
            .onlyEvaluateLocally(true)
            .apply { if (deviceId != null) deviceId(deviceId) }
            .build()

    @Test
    fun `partial membership hashes holdout- and the distinct id`() {
        withPostHog(holdoutFlag(holdout(20))) { postHog, dispatcher ->
            assertEquals("holdout-727", postHog.evaluateFlags("user-1", localOnly()).getFlag("checkout"))
            assertEquals("control", postHog.evaluateFlags("user-5", localOnly()).getFlag("checkout"))
            // Without onlyEvaluateLocally, a holdout no longer falls back to /flags.
            assertEquals("holdout-727", postHog.getFeatureFlag("user-1", "checkout"))
            assertEquals("control", postHog.getFeatureFlag("user-5", "checkout"))
            assertEquals(0, dispatcher.flagsRequests.get())
        }
    }

    @Test
    fun `a full holdout wins over targeting, a 0 rollout and a variant override`() {
        val conditions =
            """[{"properties": [{"key": "plan", "type": "person", "operator": "exact", "value": ["pro"]}],
                 "rollout_percentage": 0, "variant": "test"}]"""
        withPostHog(holdoutFlag(holdout(100), conditions = conditions)) { postHog, dispatcher ->
            // No plan is passed, so reaching the conditions would be missing context.
            val local = postHog.evaluateFlags("user-5", localOnly())
            assertEquals("holdout-727", local.getFlag("checkout"))
            assertEquals(emptyMap(), local.unresolvedFlags)
            assertEquals(0, dispatcher.flagsRequests.get())
        }
    }

    @Test
    fun `an inactive flag with a holdout is false`() {
        withPostHog(holdoutFlag(holdout(100), active = false)) { postHog, _ ->
            assertEquals(false, postHog.evaluateFlags("user-1", localOnly()).getFlag("checkout"))
        }
    }

    @Test
    fun `the exclusion percentage is clamped`() {
        for ((percentage, expected) in listOf(150 to "holdout-727", -10 to "control", 0 to "control")) {
            withPostHog(holdoutFlag(holdout(percentage))) { postHog, _ ->
                assertEquals(expected, postHog.evaluateFlags("user-1", localOnly()).getFlag("checkout"), "$percentage")
            }
        }
    }

    @Test
    fun `the holdout boundary is inclusive`() {
        // user-1 hashes to 0.17805599206573022: 17.80559920657303 / 100 is just above it, 17.80559920657302 / 100 just below.
        for ((percentage, expected) in listOf("17.80559920657303" to "holdout-727", "17.80559920657302" to "control")) {
            withPostHog(holdoutFlag(holdout(percentage))) { postHog, _ ->
                assertEquals(expected, postHog.evaluateFlags("user-1", localOnly()).getFlag("checkout"), percentage)
            }
        }
    }

    @Test
    fun `an incomplete or malformed holdout is no holdout`() {
        val malformed =
            listOf(
                "null",
                "\"bad\"",
                "[]",
                """{"exclusion_percentage": 100}""",
                """{"id": null, "exclusion_percentage": 100}""",
                """{"id": "727", "exclusion_percentage": 100}""",
                """{"id": 7.5, "exclusion_percentage": 100}""",
                """{"id": 727}""",
                """{"id": 727, "exclusion_percentage": null}""",
                """{"id": 727, "exclusion_percentage": "100"}""",
            )
        for (holdout in malformed) {
            withPostHog(holdoutFlag(holdout)) { postHog, dispatcher ->
                assertEquals("control", postHog.evaluateFlags("user-1", localOnly()).getFlag("checkout"), holdout)
                assertEquals(0, dispatcher.flagsRequests.get(), holdout)
            }
        }
    }

    @Test
    fun `a group flag hashes the flag-level group key`() {
        withPostHog(holdoutFlag(holdout(20), extraFilters = "\"aggregation_group_type_index\": 0,")) { postHog, dispatcher ->
            assertEquals("holdout-727", postHog.evaluateFlags("user-5", localOnly(mapOf("company" to "user-1"))).getFlag("checkout"))
            assertEquals("control", postHog.evaluateFlags("user-1", localOnly(mapOf("company" to "user-5"))).getFlag("checkout"))
            assertEquals(0, dispatcher.flagsRequests.get())
        }
    }

    @Test
    fun `a group flag without a key is missing context unless the holdout is 0`() {
        for (percentage in listOf(20, 100)) {
            withPostHog(holdoutFlag(holdout(percentage), extraFilters = "\"aggregation_group_type_index\": 0,")) { postHog, _ ->
                val local = postHog.evaluateFlags("user-1", localOnly())
                assertFalse(local.keys.contains("checkout"), "$percentage")
                assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, local.unresolvedFlags["checkout"], "$percentage")
            }
        }
        withPostHog(holdoutFlag(holdout(0), extraFilters = "\"aggregation_group_type_index\": 0,")) { postHog, _ ->
            assertEquals(false, postHog.evaluateFlags("user-1", localOnly()).getFlag("checkout"))
        }
    }

    @Test
    fun `a device-bucketed person flag hashes the device id`() {
        val deviceBucketed = "\"bucketing_identifier\": \"device_id\","
        withPostHog(holdoutFlag(holdout(20), extraFlag = deviceBucketed)) { postHog, dispatcher ->
            assertEquals("holdout-727", postHog.evaluateFlags("user-5", localOnly(deviceId = "user-1")).getFlag("checkout"))
            assertEquals("control", postHog.evaluateFlags("user-1", localOnly(deviceId = "user-5")).getFlag("checkout"))

            val withoutDevice = postHog.evaluateFlags("user-1", localOnly())
            assertFalse(withoutDevice.keys.contains("checkout"))
            assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, withoutDevice.unresolvedFlags["checkout"])
            assertEquals(0, dispatcher.flagsRequests.get())
        }
        withPostHog(holdoutFlag(holdout(100), extraFlag = deviceBucketed)) { postHog, _ ->
            assertEquals("holdout-727", postHog.evaluateFlags("user-5", localOnly(deviceId = "user-5")).getFlag("checkout"))
            // Like a group flag without its key, a full holdout still needs the device id.
            val withoutDevice = postHog.evaluateFlags("user-5", localOnly())
            assertFalse(withoutDevice.keys.contains("checkout"))
            assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, withoutDevice.unresolvedFlags["checkout"])
        }
        // A 0% holdout needs no device id, so a condition filter that doesn't match decides the flag.
        val proOnly =
            """[{"properties": [{"key": "plan", "type": "person", "operator": "exact", "value": "pro"}],
                 "rollout_percentage": 100}]"""
        withPostHog(holdoutFlag(holdout(0), conditions = proOnly, extraFlag = deviceBucketed)) { postHog, _ ->
            val local = postHog.evaluateFlags("user-1", localOnly(personProperties = mapOf("plan" to "free")))
            assertEquals(false, local.getFlag("checkout"))
            assertEquals(emptyMap(), local.unresolvedFlags)
        }
    }

    @Test
    fun `a holdout without its identity keeps a higher definition reason`() {
        val futureOperator =
            """[{"properties": [{"key": "plan", "type": "person", "operator": "operator_from_the_future", "value": "pro"}],
                 "rollout_percentage": 100}]"""
        val definitions =
            listOf(
                holdoutFlag(holdout(20), conditions = futureOperator, extraFlag = "\"bucketing_identifier\": \"device_id\","),
                holdoutFlag(
                    holdout(20),
                    key = "group-checkout",
                    conditions = futureOperator,
                    extraFilters = "\"aggregation_group_type_index\": 0,",
                ),
            )
        withPostHog(*definitions.toTypedArray()) { postHog, _ ->
            val local = postHog.evaluateFlags("user-1", localOnly(personProperties = mapOf("plan" to "pro")))
            assertEquals(
                mapOf(
                    "checkout" to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    "group-checkout" to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                local.unresolvedFlags,
            )
        }
    }

    @Test
    fun `feature enrollment wins over a full holdout`() {
        withPostHog(holdoutFlag(holdout(100), extraFilters = "\"feature_enrollment\": true,")) { postHog, _ ->
            for ((enrollment, expected) in listOf(true to true, "false" to false)) {
                val properties = mapOf("\$feature_enrollment/checkout" to enrollment)
                assertEquals(expected, postHog.evaluateFlags("user-1", localOnly(personProperties = properties)).getFlag("checkout"))
            }
        }
    }

    @Test
    fun `bulk and dependency evaluation see the holdout variant`() {
        fun dependent(
            key: String,
            value: String,
        ): String =
            """
            {"id": 2, "key": "$key", "name": "$key", "active": true, "version": 1,
             "filters": {"groups": [{"properties": [
               {"key": "checkout", "type": "flag", "operator": "flag_evaluates_to", "value": "$value", "dependency_chain": ["checkout"]}
             ], "rollout_percentage": 100}]}}
            """.trimIndent()
        withPostHog(
            holdoutFlag(holdout(100)),
            dependent("needs-holdout", "holdout-727"),
            dependent("needs-control", "control"),
        ) { postHog, dispatcher ->
            val all = postHog.evaluateFlags("user-1", localOnly())
            assertEquals("holdout-727", all.getFlag("checkout"))
            assertEquals(true, all.getFlag("needs-holdout"))
            assertEquals(false, all.getFlag("needs-control"))
            assertEquals(true, postHog.getFeatureFlag("user-1", "needs-holdout"))
            assertEquals(0, dispatcher.flagsRequests.get())
        }
    }

    @Test
    fun `a holdout survives a cache provider that stores definitions with default Gson`() {
        val definitions =
            """{"flags": [${holdoutFlag(holdout(100))}], "group_type_mapping": {}, "cohorts": {}}"""
        // Default Gson reads every JSON number as a Double, so the holdout id is written back as 727.0.
        val cached = Gson().toJson(Gson().fromJson(definitions, Map::class.java))

        @Suppress("UNCHECKED_CAST")
        val provider =
            object : PostHogBlockingFlagDefinitionCacheProvider() {
                override fun getFlagDefinitionsBlocking(): Map<String, Any?> = Gson().fromJson(cached, Map::class.java) as Map<String, Any?>

                override fun shouldFetchFlagDefinitionsBlocking(): Boolean = false

                override fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>) {}
            }
        val mockServer = MockWebServer()
        mockServer.start()
        val loaded = CountDownLatch(1)
        val config =
            PostHogConfig.builder(TEST_PROJECT_TOKEN)
                .host(mockServer.url("/").toString())
                .localEvaluation(true)
                .flagDefinitionCacheProvider(provider)
                .sendFeatureFlagEvent(false)
                .build()
        config.onFeatureFlags = PostHogOnFeatureFlags { loaded.countDown() }
        val postHog = PostHog.with(config)
        try {
            assertTrue(loaded.await(5, TimeUnit.SECONDS))
            assertEquals("holdout-727", postHog.evaluateFlags("user-5", localOnly()).getFlag("checkout"))
        } finally {
            postHog.close()
            mockServer.shutdown()
        }
    }

    @Test
    fun `a held-out flag reads the holdout payload`() {
        withPostHog(holdoutFlag(holdout(20))) { postHog, _ ->
            assertEquals("\"held out\"", postHog.evaluateFlags("user-1", localOnly()).getFlagPayload("checkout"))
            assertEquals("\"control payload\"", postHog.evaluateFlags("user-5", localOnly()).getFlagPayload("checkout"))
        }
    }
}
