package com.posthog.server

import com.google.gson.Gson
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Flag hashes used below, as `sha1("<flag key>.<identifier><salt>")` scaled to [0, 1):
 * - `device-rollout`: distinct-1 0.0544, distinct-2 0.5984, device-1 0.8543, device-3 0.1104
 * - `device-variant` variant salt: distinct-1 0.3410, device-1 0.4967, device-3 0.7275
 * - `device-group`: globex 0.1815, acme 0.9297, device-1 0.6100, device-3 0.2966
 */
@Suppress("DEPRECATION")
internal class PostHogDeviceIdBucketingTest {
    private class FlagsBodyDispatcher(
        private val definitions: String,
        private val flagsResponse: String,
    ) : Dispatcher() {
        val flagsBodies: MutableList<Map<String, Any?>> = CopyOnWriteArrayList()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.contains("local_evaluation") -> jsonResponse(definitions)
                path.contains("/flags") -> {
                    @Suppress("UNCHECKED_CAST")
                    flagsBodies.add(Gson().fromJson(request.body.unGzip(), Map::class.java) as Map<String, Any?>)
                    jsonResponse(flagsResponse)
                }
                else -> MockResponse().setResponseCode(200)
            }
        }
    }

    private fun withPostHog(
        definitions: String,
        flagsResponse: String = createEmptyFlagsResponse(),
        block: (PostHogInterface, FlagsBodyDispatcher) -> Unit,
    ) {
        val dispatcher = FlagsBodyDispatcher(definitions, flagsResponse)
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

    private fun definitions(vararg flags: String): String =
        """
        {"flags": [${flags.joinToString(",")}],
         "group_type_mapping": {"0": "company"},
         "cohorts": {}}
        """.trimIndent()

    private fun bucketingField(bucketingIdentifier: String?): String =
        if (bucketingIdentifier == null) "" else "\"bucketing_identifier\": \"$bucketingIdentifier\","

    private fun rolloutFlag(
        key: String = "device-rollout",
        rollout: Int = 50,
        bucketingIdentifier: String? = "device_id",
        filtersBucketingIdentifier: String? = null,
        aggregationGroupTypeIndex: Int? = null,
    ): String =
        """
        {"id": 1, "key": "$key", "name": "$key", "active": true, "version": 1, ${bucketingField(bucketingIdentifier)}
         "filters": {${bucketingField(filtersBucketingIdentifier)}
           ${if (aggregationGroupTypeIndex == null) "" else "\"aggregation_group_type_index\": $aggregationGroupTypeIndex,"}
           "groups": [{"properties": [], "rollout_percentage": $rollout}]}}
        """.trimIndent()

    private fun variantFlag(
        conditions: String = """[{"properties": [], "rollout_percentage": 100}]""",
        variants: String = """[{"key": "control", "rollout_percentage": 50}, {"key": "test", "rollout_percentage": 50}]""",
    ): String =
        """
        {"id": 2, "key": "device-variant", "name": "device-variant", "active": true, "version": 1,
         "bucketing_identifier": "device_id",
         "filters": {"groups": $conditions, "multivariate": {"variants": $variants}}}
        """.trimIndent()

    private fun options(
        deviceId: String? = null,
        localOnly: Boolean = true,
    ): PostHogEvaluateFlagsOptions.Builder =
        PostHogEvaluateFlagsOptions.builder()
            .onlyEvaluateLocally(localOnly)
            .apply { if (deviceId != null) deviceId(deviceId) }

    @Test
    fun `a device-bucketed person condition hashes the device id for its rollout`() {
        withPostHog(definitions(rolloutFlag())) { postHog, dispatcher ->
            assertFalse(postHog.evaluateFlags("distinct-1", options("device-1").build()).isEnabled("device-rollout"))
            assertTrue(postHog.evaluateFlags("distinct-2", options("device-3").build()).isEnabled("device-rollout"))
            assertEquals(0, dispatcher.flagsBodies.size)
        }
    }

    @Test
    fun `a device-bucketed person condition hashes the device id for its variant`() {
        withPostHog(definitions(variantFlag())) { postHog, _ ->
            assertEquals("test", postHog.evaluateFlags("distinct-1", options("device-3").build()).getFlag("device-variant"))
            assertEquals("control", postHog.evaluateFlags("distinct-1", options("device-1").build()).getFlag("device-variant"))
        }
    }

    @Test
    fun `the $device_id person property is used when no device id is passed`() {
        withPostHog(definitions(rolloutFlag(), variantFlag())) { postHog, _ ->
            val fromProperty = postHog.evaluateFlags("distinct-2", options().personProperty("\$device_id", "device-3").build())
            assertTrue(fromProperty.isEnabled("device-rollout"))
            val variant = postHog.evaluateFlags("distinct-1", options().personProperty("\$device_id", "device-3").build())
            assertEquals("test", variant.getFlag("device-variant"))

            val explicitWins = postHog.evaluateFlags("distinct-2", options("device-1").personProperty("\$device_id", "device-3").build())
            assertFalse(explicitWins.isEnabled("device-rollout"))

            val emptyExplicit = postHog.evaluateFlags("distinct-2", options("").personProperty("\$device_id", "device-3").build())
            assertTrue(emptyExplicit.isEnabled("device-rollout"))
        }
    }

    @Test
    fun `an empty or non-string device id counts as missing`() {
        withPostHog(definitions(rolloutFlag())) { postHog, _ ->
            val inputs =
                listOf(
                    options(""),
                    options().personProperty("\$device_id", ""),
                    options().personProperty("\$device_id", 42),
                    options().personProperty("\$device_id", null),
                    options(" "),
                    options().personProperty("\$device_id", " "),
                )
            for (input in inputs) {
                val snapshot = postHog.evaluateFlags("distinct-1", input.build())
                assertEquals(mapOf("device-rollout" to PostHogUnresolvedFlagReason.MISSING_CONTEXT), snapshot.unresolvedFlags)
            }
        }
    }

    @Test
    fun `a hash-dependent person condition without a device id is inconclusive and falls back to flags`() {
        withPostHog(definitions(rolloutFlag()), createMultipleFlagsResponse("device-rollout" to true)) { postHog, dispatcher ->
            val localOnly = postHog.evaluateFlags("distinct-1", options().build())
            assertEquals(mapOf("device-rollout" to PostHogUnresolvedFlagReason.MISSING_CONTEXT), localOnly.unresolvedFlags)
            assertEquals(0, dispatcher.flagsBodies.size)

            assertTrue(postHog.evaluateFlags("distinct-1").isEnabled("device-rollout"))
            assertEquals(1, dispatcher.flagsBodies.size)
            assertFalse(dispatcher.flagsBodies[0].containsKey("\$device_id"))
        }
    }

    @Test
    fun `a person condition the hash cannot change resolves without a device id`() {
        val resolvable =
            listOf(
                rolloutFlag(rollout = 100),
                """
                {"id": 3, "key": "no-rollout", "name": "no-rollout", "active": true, "version": 1, "bucketing_identifier": "device_id",
                 "filters": {"groups": [{"properties": [{"key": "plan", "type": "person", "operator": "exact", "value": "pro"}]}]}}
                """.trimIndent(),
            )
        withPostHog(definitions(*resolvable.toTypedArray())) { postHog, dispatcher ->
            val snapshot = postHog.evaluateFlags("distinct-1", options().personProperty("plan", "pro").build())
            assertTrue(snapshot.isEnabled("device-rollout"))
            assertTrue(snapshot.isEnabled("no-rollout"))
            assertEquals(emptyMap(), snapshot.unresolvedFlags)
            assertEquals(0, dispatcher.flagsBodies.size)
        }
    }

    @Test
    fun `a multivariate person condition needs a device id only when the hash picks the variant`() {
        val cases =
            listOf(
                Triple("""[{"properties": [], "rollout_percentage": 100}]""", null, null),
                Triple("""[{"properties": [], "rollout_percentage": 100, "variant": "test"}]""", null, "test"),
                Triple("""[{"properties": [], "rollout_percentage": 100, "variant": "missing"}]""", null, null),
                Triple(
                    """[{"properties": [], "rollout_percentage": 100}]""",
                    """[{"key": "off", "rollout_percentage": 0}, {"key": "all", "rollout_percentage": 100}]""",
                    "all",
                ),
                Triple(
                    """[{"properties": [], "rollout_percentage": 50, "variant": "test"}]""",
                    null,
                    null,
                ),
            )
        for ((conditions, variants, expected) in cases) {
            val flag = if (variants == null) variantFlag(conditions) else variantFlag(conditions, variants)
            withPostHog(definitions(flag)) { postHog, _ ->
                val snapshot = postHog.evaluateFlags("distinct-1", options().build())
                if (expected == null) {
                    assertEquals(
                        mapOf("device-variant" to PostHogUnresolvedFlagReason.MISSING_CONTEXT),
                        snapshot.unresolvedFlags,
                        conditions,
                    )
                } else {
                    assertEquals(expected, snapshot.getFlag("device-variant"), conditions)
                }
            }
        }
    }

    @Test
    fun `an inconclusive device condition lets a later condition match`() {
        val flag =
            """
            {"id": 4, "key": "device-mixed", "name": "device-mixed", "active": true, "version": 1, "bucketing_identifier": "device_id",
             "filters": {"groups": [
               {"properties": [], "rollout_percentage": 50},
               {"properties": [{"key": "plan", "type": "person", "operator": "exact", "value": "pro"}], "rollout_percentage": 100}
             ]}}
            """.trimIndent()
        withPostHog(definitions(flag)) { postHog, _ ->
            assertTrue(postHog.evaluateFlags("distinct-1", options().personProperty("plan", "pro").build()).isEnabled("device-mixed"))
            val noMatch = postHog.evaluateFlags("distinct-1", options().personProperty("plan", "free").build())
            assertEquals(mapOf("device-mixed" to PostHogUnresolvedFlagReason.MISSING_CONTEXT), noMatch.unresolvedFlags)
        }
    }

    @Test
    fun `a group-aggregated flag keeps bucketing on the group key`() {
        val flag = rolloutFlag(key = "device-group", aggregationGroupTypeIndex = 0)
        withPostHog(definitions(flag)) { postHog, dispatcher ->
            assertTrue(
                postHog.evaluateFlags("distinct-1", options("device-1").group("company", "globex").build()).isEnabled("device-group"),
            )
            assertFalse(postHog.evaluateFlags("distinct-1", options("device-3").group("company", "acme").build()).isEnabled("device-group"))
            val noDevice = postHog.evaluateFlags("distinct-1", options().group("company", "globex").build())
            assertTrue(noDevice.isEnabled("device-group"))
            assertEquals(emptyMap(), noDevice.unresolvedFlags)
            assertEquals(0, dispatcher.flagsBodies.size)
        }
    }

    @Test
    fun `only the device_id bucketing identifier enables device bucketing`() {
        for (identifier in listOf(null, "distinct_id", "DEVICE_ID", "unknown")) {
            withPostHog(definitions(rolloutFlag(bucketingIdentifier = identifier))) { postHog, _ ->
                assertTrue(postHog.evaluateFlags("distinct-1", options("device-1").build()).isEnabled("device-rollout"), "$identifier")
                assertTrue(postHog.evaluateFlags("distinct-1", options().build()).isEnabled("device-rollout"), "$identifier")
            }
        }
    }

    @Test
    fun `the filters bucketing identifier is read when the flag has none`() {
        withPostHog(definitions(rolloutFlag(bucketingIdentifier = null, filtersBucketingIdentifier = "device_id"))) { postHog, _ ->
            assertFalse(postHog.evaluateFlags("distinct-1", options("device-1").build()).isEnabled("device-rollout"))
        }
    }

    @Test
    fun `a flag dependency is evaluated with the same device id`() {
        val parent =
            """
            {"id": 5, "key": "parent", "name": "parent", "active": true, "version": 1,
             "filters": {"groups": [{"properties": [
               {"key": "device-rollout", "type": "flag", "operator": "flag_evaluates_to", "value": true, "dependency_chain": ["device-rollout"]}
             ], "rollout_percentage": 100}]}}
            """.trimIndent()
        withPostHog(definitions(rolloutFlag(), parent)) { postHog, _ ->
            val keys = listOf("parent")
            assertFalse(postHog.evaluateFlags("distinct-1", options("device-1").flagKeys(keys).build()).isEnabled("parent"))
            assertTrue(postHog.evaluateFlags("distinct-2", options("device-3").flagKeys(keys).build()).isEnabled("parent"))
            assertEquals(
                mapOf("parent" to PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY),
                postHog.evaluateFlags("distinct-1", options().flagKeys(keys).build()).unresolvedFlags,
            )
        }
    }

    @Test
    fun `the flags fallback sends the explicit device id and caches per device id`() {
        withPostHog(definitions(emailGatedFlagDefinition("gated")), createMultipleFlagsResponse("gated" to true)) { postHog, dispatcher ->
            assertTrue(postHog.evaluateFlags("distinct-1", options("device-1", localOnly = false).build()).isEnabled("gated"))
            assertTrue(postHog.evaluateFlags("distinct-1", options("device-3", localOnly = false).build()).isEnabled("gated"))
            assertTrue(postHog.evaluateFlags("distinct-1", options(localOnly = false).build()).isEnabled("gated"))

            assertEquals(3, dispatcher.flagsBodies.size)
            assertEquals("device-1", dispatcher.flagsBodies[0]["\$device_id"])
            assertEquals("device-3", dispatcher.flagsBodies[1]["\$device_id"])
            assertFalse(dispatcher.flagsBodies[2].containsKey("\$device_id"))
            assertFalse(dispatcher.flagsBodies[0].containsKey("device_id"))
        }
    }

    @Test
    fun `single flag lookups use the device id from their options`() {
        withPostHog(definitions(rolloutFlag(), variantFlag())) { postHog, dispatcher ->
            val device1 = PostHogFeatureFlagOptions.builder().deviceId("device-1").build()
            val device3 = PostHogFeatureFlagOptions.builder().deviceId("device-3").build()
            assertEquals(false, postHog.getFeatureFlag("distinct-1", "device-rollout", device1))
            assertFalse(postHog.isFeatureEnabled("distinct-1", "device-rollout", device1))
            assertTrue(postHog.isFeatureEnabled("distinct-2", "device-rollout", device3))
            assertEquals("test", postHog.getFeatureFlag("distinct-1", "device-variant", device3))

            val result = PostHogFeatureFlagResultOptions.builder().deviceId("device-3").build()
            assertEquals("test", postHog.getFeatureFlagResult("distinct-1", "device-variant", result)?.variant)
            assertEquals(0, dispatcher.flagsBodies.size)
        }
    }

    @Test
    fun `single flag lookups send the explicit device id on fallback`() {
        withPostHog(definitions(emailGatedFlagDefinition("gated")), createMultipleFlagsResponse("gated" to true)) { postHog, dispatcher ->
            val options = PostHogFeatureFlagOptions.builder().deviceId("device-1").build()
            assertEquals(true, postHog.getFeatureFlag("distinct-1", "gated", options))
            assertEquals(true, postHog.getFeatureFlag("distinct-1", "gated"))

            assertEquals(2, dispatcher.flagsBodies.size, "the device id is part of the cache key")
            assertEquals("device-1", dispatcher.flagsBodies[0]["\$device_id"])
            assertFalse(dispatcher.flagsBodies[1].containsKey("\$device_id"))
        }
    }

    private fun gatedRolloutFlag(operator: String = "exact"): String =
        """
        {"id": 3, "key": "device-gated", "name": "device-gated", "active": true, "version": 1,
         "bucketing_identifier": "device_id",
         "filters": {"groups": [{"properties": [
           {"key": "plan", "value": "pro", "operator": "$operator", "type": "person"}
         ], "rollout_percentage": 50}]}}
        """.trimIndent()

    @Test
    fun `without a device id the condition filters are read first`() {
        withPostHog(definitions(gatedRolloutFlag())) { postHog, _ ->
            val excluded = postHog.evaluateFlags("distinct-1", options().personProperty("plan", "free").build())
            assertFalse(excluded.isEnabled("device-gated"))
            assertEquals(emptyMap(), excluded.unresolvedFlags)

            val included = postHog.evaluateFlags("distinct-1", options().personProperty("plan", "pro").build())
            assertEquals(mapOf("device-gated" to PostHogUnresolvedFlagReason.MISSING_CONTEXT), included.unresolvedFlags)
        }
    }

    @Test
    fun `without a device id a higher definition reason is kept`() {
        withPostHog(definitions(gatedRolloutFlag("operator_from_the_future"))) { postHog, _ ->
            val snapshot = postHog.evaluateFlags("distinct-1", options().personProperty("plan", "pro").build())
            assertEquals(mapOf("device-gated" to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION), snapshot.unresolvedFlags)
        }
    }

    @Test
    fun `a whitespace device id is not sent to flags`() {
        withPostHog(definitions(emailGatedFlagDefinition("gated")), createMultipleFlagsResponse("gated" to true)) { postHog, dispatcher ->
            assertTrue(postHog.evaluateFlags("distinct-1", options(" ", localOnly = false).build()).isEnabled("gated"))
            assertEquals(1, dispatcher.flagsBodies.size)
            assertFalse(dispatcher.flagsBodies[0].containsKey("\$device_id"))
        }
    }
}
