package com.posthog.internal

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.posthog.PROJECT_TOKEN
import com.posthog.PostHogConfig
import com.posthog.TestHttpServers
import com.posthog.shutdownAndAwaitTermination
import okhttp3.mockwebserver.MockResponse
import org.junit.Rule
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading of `/flags?v=4` records, and of the records older servers answer the same request with. */
internal class FeatureFlagsV4ResponseTest {
    @get:Rule
    val servers = TestHttpServers()

    private val executor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("Test"))
    private val clients = mutableListOf<PostHogRemoteConfig>()
    private val fixtures = File("src/test/resources/json/feature_flag_rules_v2")
    private val serializer = PostHogSerializer(PostHogConfig(PROJECT_TOKEN))

    @AfterTest
    fun cleanup() {
        executor.shutdownAndAwaitTermination()
        clients.forEach { it.clear() }
    }

    private fun json(text: String): JsonElement = JsonParser.parseString(text)

    private fun readFlags(flags: String): Map<String, FeatureFlag> {
        val response: PostHogFlagsResponse = serializer.deserialize("""{"flags":$flags}""".reader())
        return assertNotNull(response.flags)
    }

    private fun readFlag(record: String): FeatureFlag = readFlags("""{"flag":$record}""").getValue("flag")

    private fun typed(
        value: String,
        metadata: String = "",
        extra: String = "",
    ) = """{"key":"flag","value":$value,$extra"reason":{"code":"targeting_match","condition_index":0,"description":"Matched"},
        "metadata":{"id":7,"version":3,"config_version":2,"has_experiment":false,"payload":null$metadata}}"""

    private fun sut(
        cache: PostHogPreferences,
        vararg bodies: String,
        logger: PostHogLogger? = null,
    ): PostHogRemoteConfig {
        val http = servers.create()
        bodies.forEach { http.enqueue(MockResponse().setBody(it)) }
        http.start()
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                this.cachePreferences = cache
                logger?.let { this.logger = it }
            }
        return PostHogRemoteConfig(
            config,
            PostHogApi(config),
            executor = executor,
            defaultPersonPropertiesProvider = { emptyMap() },
            featureFlagCalledProvider = { _, _ -> },
        ).also { clients.add(it) }
    }

    private fun PostHogRemoteConfig.load() {
        val loaded = CountDownLatch(1)
        loadFeatureFlags("user", null, null, onFeatureFlags = { loaded.countDown() })
        assertTrue(loaded.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `vendored contract fixtures match their recorded digests`() {
        val files = json(File(fixtures, "SOURCE.json").readText()).asJsonObject.getAsJsonObject("files")
        assertEquals(setOf("readers.json", "v2_value_evaluation.json"), files.keySet())
        files.entrySet().forEach { (name, source) ->
            val digest = MessageDigest.getInstance("SHA-256").digest(File(fixtures, name).readBytes())
            val hex = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(source.asJsonObject.get("sha256").asString, hex, name)
        }
    }

    @Test
    fun `reader fixtures read as the contract says`() {
        val readers = json(File(fixtures, "readers.json").readText()).asJsonObject
        val cases = readers.getAsJsonArray("cases").map { it.asJsonObject }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val id = case.get("id").asString
            val body = readers.getAsJsonObject("templates").get(case.get("template").asString).deepCopy()
            case.getAsJsonArray("remove")?.forEach { edit(body, it.asString, null) }
            case.getAsJsonObject("set")?.entrySet()?.forEach { (path, value) -> edit(body, path, value) }
            val expected = case.getAsJsonObject("reader")
            val key = expected.get("requested_key").asString
            val error = expected.get("error_code").takeUnless { it.isJsonNull }?.asString

            val response: PostHogFlagsResponse = serializer.deserialize(body.toString().reader())
            val flag = response.flags?.get(key)
            if (error == "FLAG_NOT_FOUND") {
                assertNull(flag, id)
                continue
            }
            assertNotNull(flag, id)
            assertEquals(error == "PARSE_ERROR", flag.isUnreadable(), id)
            assertEquals(error == "GENERAL", flag.failed == true, id)
            if (error == null) {
                assertEquals(expected.get("value"), primitive(flag.variant ?: flag.enabled), id)
            } else {
                assertEquals(false, flag.enabled, id)
                assertNull(flag.variant, id)
                assertNull(flag.metadata?.payload, id)
            }
            if (!flag.isUnreadable()) {
                val configVersion = expected.get("config_version").takeUnless { it.isJsonNull }?.asInt
                val record = flag.record
                assertEquals(configVersion, if (record == null) 1 else record.configVersion, id)
            }
            expected.get("legacy_payload")?.let {
                assertEquals(it, flag.metadata?.payload?.let(::json) ?: JsonNull.INSTANCE, id)
            }
            case.getAsJsonObject("sibling_expectations")?.entrySet()?.forEach { (sibling, sibExpected) ->
                assertEquals("PARSE_ERROR", sibExpected.asJsonObject.get("error_code").asString)
                assertTrue(response.flags!!.getValue(sibling).isUnreadable(), "$id $sibling")
            }
        }
    }

    private fun primitive(value: Any): JsonPrimitive = if (value is String) JsonPrimitive(value) else JsonPrimitive(value as Boolean)

    private fun edit(
        body: JsonElement,
        path: String,
        value: JsonElement?,
    ) {
        val parts = path.removePrefix("/").split("/")
        val parent = parts.dropLast(1).fold(body.asJsonObject) { json, part -> json.getAsJsonObject(part) }
        if (value == null) parent.remove(parts.last()) else parent.add(parts.last(), value)
    }

    @Test
    fun `typed values render the legacy values of the contract corpus`() {
        val corpus = json(File(fixtures, "v2_value_evaluation.json").readText()).asJsonObject.getAsJsonArray("cases")
        var checked = 0
        for (case in corpus.map { it.asJsonObject }) {
            val expected = case.getAsJsonObject("expected")
            if (expected.get("status").asString != "success") continue
            val id = case.get("id").asString
            val legacy = case.getAsJsonObject("legacy")
            val flag = readFlag(typed(expected.get("value").toString()))
            assertFalse(flag.isUnreadable(), id)
            assertEquals(legacy.get("value"), primitive(flag.variant ?: flag.enabled), id)
            assertEquals(legacy.get("enabled").asBoolean, flag.enabled, id)
            val payload = legacy.get("payload")
            val expectedPayload = if (payload.isJsonPrimitive && payload.asJsonPrimitive.isString) json(payload.asString) else payload
            assertEquals(expectedPayload, flag.metadata.payload?.let(::json) ?: JsonNull.INSTANCE, id)
            checked++
        }
        assertTrue(checked > 0)
    }

    @Test
    fun `a typed record keeps its rule and reason internally`() {
        val flag =
            readFlag(
                typed(
                    "\"blue\"",
                    metadata = ""","rule_type":"experiment","rule_id":"r1","variant_key":"arm_a","forced_variant":true,"experiment_id":4""",
                ),
            )
        assertEquals(FeatureFlagRecord("string", 2, "experiment", "r1", "arm_a", true), flag.record)
        assertEquals(EvaluationReason("targeting_match", "Matched", 0), flag.reason)
        assertEquals(FeatureFlagMetadata(7, null, 3, false), flag.metadata)

        val copy = flag.withEvaluationRuntime("server")
        assertEquals("server", copy.metadata.evaluationRuntime)
        assertEquals(flag.record, copy.record)
    }

    @Test
    fun `number and object values are their own compact payload in wire order`() {
        for ((value, payload) in listOf(
            "5" to "5",
            "0" to "0",
            "2.50" to "2.50",
            """{ "b": 1, "a": [null, {"c": "<é>"}] }""" to """{"b":1,"a":[null,{"c":"<é>"}]}""",
            "{}" to "{}",
        )) {
            val flag = readFlag(typed(value).replace("\"payload\":null", "\"payload\":\"\\\"ignored\\\"\""))
            assertEquals(true, flag.enabled, value)
            assertNull(flag.variant, value)
            assertEquals(payload, flag.metadata.payload, value)
        }
        assertEquals("5", readFlag("""{"value":5}""").metadata.payload)
    }

    @Test
    fun `null and empty string are values`() {
        val noValue = readFlag(typed("null"))
        assertEquals(false, noValue.enabled)
        assertNull(noValue.failed)
        assertEquals("null", noValue.record?.valueType)
        val empty = readFlag(typed("\"\""))
        assertEquals("", empty.variant)
        assertEquals(true, empty.enabled)
    }

    @Test
    fun `a known field with the wrong type fails only its own record`() {
        val typedPaths =
            mapOf(
                "key" to "5",
                "value" to "[]",
                "failed" to "\"true\"",
                "reason" to "[]",
                "metadata" to "\"x\"",
                "reason.code" to "1",
                "reason.description" to "{}",
                "reason.condition_index" to "1.5",
                "metadata.id" to "\"7\"",
                "metadata.version" to "true",
                "metadata.description" to "1",
                "metadata.has_experiment" to "\"true\"",
                "metadata.config_version" to "\"2\"",
                "metadata.rule_type" to "2",
                "metadata.rule_id" to "3",
                "metadata.variant_key" to "true",
                "metadata.forced_variant" to "\"false\"",
                "metadata.experiment_id" to "\"301\"",
            )
        val olderPaths =
            mapOf("enabled" to "\"true\"", "variant" to "5") +
                typedPaths.filterKeys {
                    it in setOf("key", "failed", "reason", "metadata", "metadata.id", "metadata.version", "metadata.has_experiment") ||
                        it.startsWith("reason.")
                }
        val older = """{"key":"flag","enabled":true,"reason":{"code":"x"},"metadata":{"id":1,"version":1}}"""
        for ((record, paths) in listOf(typed("true") to typedPaths, older to olderPaths)) {
            for ((path, wrong) in paths) {
                val body = json(record).asJsonObject
                edit(body, "/" + path.replace(".", "/"), json(wrong))
                val flags = readFlags("""{"flag":$body,"sibling":$record}""")
                val flag = flags.getValue("flag")
                assertEquals(path, flag.record?.unreadableField)
                assertFalse(flag.enabled, path)
                assertNull(flag.variant, path)
                assertFalse(flags.getValue("sibling").isUnreadable(), path)
                assertTrue(flags.getValue("sibling").enabled, path)
            }
        }
        for (record in listOf("[]", "true", "null", "\"x\"")) {
            assertEquals("record", readFlag(record).record?.unreadableField, record)
        }
    }

    @Test
    fun `an older record ignores rule context and reads as before`() {
        val flag =
            readFlag(
                """{"key":"other","enabled":true,"variant":"blue","record":{"rule_id":"x"},"reason":{"code":"condition_match",
                "description":"Matched","condition_index":2.0},"metadata":{"id":1.0,"version":2,"payload":"\"p\"",
                "config_version":"2","rule_id":5,"experiment_id":"x"}}""",
            )
        assertEquals(
            FeatureFlag(
                "flag",
                true,
                "blue",
                FeatureFlagMetadata(1, "\"p\"", 2),
                EvaluationReason("condition_match", "Matched", 2),
            ),
            flag,
        )
        assertNull(flag.record)
    }

    @Test
    fun `a failed record has no value or payload whatever it carries`() {
        val flag = readFlag(typed("{\"a\":1}", extra = "\"failed\":true,").replace("\"payload\":null", "\"payload\":\"1\""))
        assertEquals(true, flag.failed)
        assertFalse(flag.enabled)
        assertNull(flag.metadata.payload)
        assertEquals("null", flag.record?.valueType)
        assertFalse(flag.isUnreadable())
    }

    @Test
    fun `typed flags are served and survive a restart with their details`() {
        val cache = PostHogMemoryPreferences()
        val body =
            """{"flags":{
                "string":${typed("\"blue\"", metadata = ""","rule_id":"r1"""")},
                "number":${typed("5")},
                "object":${typed("{\"a\":1}")},
                "none":${typed("null")},
                "bare":{"key":"bare","value":true}
            }}"""
        val sut = sut(cache, body)
        sut.load()

        // What a persistent store returns after a restart: maps, not FeatureFlag objects.
        val details = assertNotNull(cache.getValue(PostHogPreferences.FLAGS))
        cache.setValue(PostHogPreferences.FLAGS, serializer.deserializeString(serializer.serializeObject(details)!!)!!)

        for (client in listOf(sut, sut(cache))) {
            assertEquals(
                mapOf("string" to "blue", "number" to true, "object" to true, "none" to false, "bare" to true),
                client.getFeatureFlags(),
            )
            assertEquals(5, client.getFeatureFlagPayload("number"))
            assertEquals(mapOf("a" to 1), client.getFeatureFlagPayload("object"))
            assertNull(client.getFeatureFlagPayload("string"))
            assertEquals("r1", client.getFlagDetails("string")?.record?.ruleId)
            assertEquals(2, client.getFlagDetails("number")?.record?.configVersion)
            assertNull(client.getFlagError("none"))
        }
    }

    @Test
    fun `config version 1 flags are cached as they were from v2 responses`() {
        val older = """{"key":"flag","enabled":true,"variant":"blue","reason":{"code":"condition_match","condition_index":0},
            "metadata":{"id":1,"version":2,"has_experiment":true,"payload":"\"p\""}}"""
        val v4 = """{"key":"flag","value":"blue","reason":{"code":"condition_match","condition_index":0},
            "metadata":{"id":1,"version":2,"config_version":1,"has_experiment":true,"payload":"\"p\""}}"""
        assertEquals(json(serializer.serializeObject(readFlag(older))!!), json(serializer.serializeObject(readFlag(v4))!!))
    }

    @Test
    fun `an unreadable record reads as disabled and replaces a cached value`() {
        val good = """{"flags":{"flag":${typed("{\"a\":1}")}}}"""
        for (errors in listOf(false, true)) {
            val cache = PostHogMemoryPreferences()
            val response = """{"errorsWhileComputingFlags":$errors,"flags":{"flag":${typed("[]")},"new":${typed("true")}}}"""
            val sut = sut(cache, good, response)
            sut.load()
            assertEquals(true, sut.getFeatureFlag("flag"))
            sut.load()
            for (client in listOf(sut, sut(cache))) {
                assertEquals(false, client.getFeatureFlag("flag"), "errors=$errors")
                assertNull(client.getFeatureFlagPayload("flag"), "errors=$errors")
                assertEquals(true, client.getFeatureFlag("new"), "errors=$errors")
                assertEquals(if (errors) "errors_while_computing_flags" else null, client.getFlagError("flag"))
            }
        }
    }

    @Test
    fun `a failed typed record keeps a cached value on a partial response`() {
        val cache = PostHogMemoryPreferences()
        val failed = typed("null", extra = "\"failed\":true,")
        val sut =
            sut(cache, """{"flags":{"flag":${typed("{\"a\":1}")}}}""", """{"errorsWhileComputingFlags":true,"flags":{"flag":$failed}}""")
        repeat(2) { sut.load() }
        assertEquals(true, sut.getFeatureFlag("flag"))
        assertEquals(mapOf("a" to 1), sut.getFeatureFlagPayload("flag"))
    }

    @Test
    fun `records without typed values are logged once per client`() {
        val older = """{"flags":{"flag":{"key":"flag","enabled":true,"metadata":{"id":1,"version":1}}}}"""
        val legacy = """{"featureFlags":{"flag":true}}"""
        for ((body, expected) in listOf(older to 1, legacy to 1, """{"flags":{"flag":${typed("true")}}}""" to 0, """{"flags":{}}""" to 0)) {
            val messages = CopyOnWriteArrayList<String>()
            val logger =
                object : PostHogLogger {
                    override fun log(message: String) {
                        messages.add(message)
                    }

                    override fun isEnabled(): Boolean = true
                }
            val sut = sut(PostHogMemoryPreferences(), body, body, logger = logger)
            repeat(2) { sut.load() }
            assertEquals(expected, messages.count { "no typed flag values" in it }, body)
        }
    }

    @Test
    fun `a value too deeply nested to encode fails only its own record`() {
        val value = (1..100_000).fold<Int, JsonElement>(JsonObject()) { inner, _ -> JsonArray().apply { add(inner) } }
        val record =
            JsonObject().apply {
                add("value", JsonObject().apply { add("deep", value) })
            }
        val flags =
            serializer.gson.getAdapter(PostHogFlagsResponse::class.java).fromJsonTree(
                JsonObject().apply {
                    add(
                        "flags",
                        JsonObject().apply {
                            add("flag", record)
                            add("sibling", json(typed("true")))
                        },
                    )
                },
            ).flags!!
        assertEquals("value", flags.getValue("flag").record?.unreadableField)
        assertEquals(true, flags.getValue("sibling").enabled)
    }
}
