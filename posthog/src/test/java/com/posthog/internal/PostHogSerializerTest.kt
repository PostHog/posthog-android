package com.posthog.internal

import com.google.gson.JsonParser
import com.posthog.PROJECT_TOKEN
import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.TestLogger
import com.posthog.date
import com.posthog.generateEvent
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Date
import java.util.TimeZone
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class PostHogSerializerTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private fun getSut(): PostHogSerializer {
        val config = PostHogConfig(PROJECT_TOKEN)
        return PostHogSerializer(config)
    }

    private fun assertEvent(event: PostHogEvent) {
        assertEquals("event", event.event)
        assertEquals("distinctId", event.distinctId)
        assertEquals("value", event.properties!!["prop"])
        assertEquals("8c04e5c1-8f6e-4002-96fd-1804799b6ffe", event.uuid.toString())

        val date = parseISO8601Date("2023-09-20T11:58:49.000Z")!!
        assertTrue(event.timestamp.compareTo(date) == 0)
    }

    @AfterTest
    fun `set down`() {
        tmpDir.root.deleteRecursively()
    }

    @Test
    fun `serializes event to disk`() {
        val sut = getSut()

        val event = generateEvent()

        val file = tmpDir.newFile()
        sut.serialize(event, file.outputStream().writer().buffered())

        val expectedJson =
            """
            {
              "event": "event",
              "distinct_id": "distinctId",
              "properties": {
                "prop": "value"
              },
              "timestamp": "2023-09-20T11:58:49.000Z",
              "uuid": "8c04e5c1-8f6e-4002-96fd-1804799b6ffe"
            }
            """.replace(" ", "").replace("\n", "")

        assertEquals(expectedJson, file.readText())
    }

    @Test
    fun `deserializes event from disk`() {
        val sut = getSut()

        val event = generateEvent()

        val file = tmpDir.newFile()
        sut.serialize(event, file.outputStream().writer().buffered())

        val theEvent = sut.deserialize<PostHogEvent?>(file.inputStream().reader().buffered())

        assertEvent(theEvent!!)
    }

    @Test
    fun `serializes batch api`() {
        val sut = getSut()

        val event = generateEvent()
        val batch = PostHogBatchEvent(PROJECT_TOKEN, listOf(event), sentAt = date)

        val file = tmpDir.newFile()
        sut.serialize(batch, file.outputStream().writer().buffered())

        val expectedJson =
            """
            {
              "api_key": "_6SG-F7I1vCuZ-HdJL3VZQqjBlaSb1_20hDPwqMNnGI",
              "batch": [
                {
                  "event": "event",
                  "distinct_id": "distinctId",
                  "properties": {
                    "prop": "value"
                  },
                  "timestamp": "2023-09-20T11:58:49.000Z",
                  "uuid": "8c04e5c1-8f6e-4002-96fd-1804799b6ffe"
                }
              ],
              "sent_at": "2023-09-20T11:58:49.000Z"
            }
            """.replace(" ", "").replace("\n", "")

        assertEquals(expectedJson, file.readText())
    }

    @Test
    fun `serializes canonical and SDK batch timestamps in UTC`() {
        val originalTimeZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val sut = getSut()
            val instant = parseISO8601Date("2024-03-10T01:30:00.123-05:00")!!
            val event = generateEvent().copy(timestamp = instant)
            val batch = PostHogBatchEvent(PROJECT_TOKEN, listOf(event), sentAt = instant)
            val serialized = StringWriter()

            sut.serialize(batch, serialized)

            val json = serialized.toString()
            assertTrue(json.contains("\"timestamp\":\"2024-03-10T06:30:00.123Z\""))
            assertTrue(json.contains("\"sent_at\":\"2024-03-10T06:30:00.123Z\""))
            assertEquals(1710052200123L, event.timestamp.time)
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun `round trips prefix and suffix property operators`() {
        val sut = getSut()
        val operators =
            mapOf(
                PropertyOperator.STARTS_WITH to "starts_with",
                PropertyOperator.NOT_STARTS_WITH to "not_starts_with",
                PropertyOperator.ENDS_WITH to "ends_with",
                PropertyOperator.NOT_ENDS_WITH to "not_ends_with",
            )

        operators.forEach { (operator, wireValue) ->
            val serialized = StringWriter()
            sut.serialize(operator, serialized)

            assertEquals("\"$wireValue\"", serialized.toString())
            assertEquals(operator, sut.deserialize<PropertyOperator>(serialized.toString().reader()))
        }
    }

    @Test
    fun `serializes legacy file`() {
        val sut = getSut()

        val events = readLegacyEvents(sut, "_6SG-F7I1vCuZ-HdJL3VZQqjBlaSb1_20hDPwqMNnGI")
        assertEquals(19, events.size)
        assertEquals(
            mapOf("theEvent" to 7, "\$identify" to 4, "\$create_alias" to 4, "\$screen" to 4),
            events.groupingBy { it.event }.eachCount(),
        )
        assertEquals("theEvent", events.first().event)
        assertEquals("c9a96833-e10c-49b9-ac2a-408b5821c3a3", events.first().distinctId)
        assertEquals(parseISO8601Date("2023-10-03T08:39:27.475Z"), events.first().timestamp)
        assertEquals("theNewDistinct", events.last().distinctId)
        assertEquals("propValue", events.first().properties?.get("propKey"))
    }

    @Test
    fun `serializes legacy file 2`() {
        val sut = getSut()

        val events = readLegacyEvents(sut, "_6SG-F7I1vCuZ-HdJL3VZQqjBlaSb1_20hDPwqMNnGI2")
        assertEquals(16, events.size)
        assertEquals(List(4) { listOf("\$identify", "\$create_alias", "\$screen", "theEvent") }.flatten(), events.map { it.event })
        assertEquals(setOf("theNewDistinct"), events.map { it.distinctId }.toSet())
        assertEquals(parseISO8601Date("2023-10-03T09:10:29.614Z"), events.first().timestamp)
        assertEquals("propValue", events.last().properties?.get("propKey"))
    }

    private fun readLegacyEvents(
        serializer: PostHogSerializer,
        name: String,
    ): List<PostHogEvent> {
        val copy = File("src/test/resources/legacy/$name").copyTo(tmpDir.newFile(), overwrite = true)
        return QueueFile.Builder(copy).forceLegacy(true).build().use { queue ->
            queue.map { bytes -> bytes.inputStream().reader().buffered().use { serializer.deserialize<PostHogEvent>(it) } }
        }
    }

    @Test
    fun `serializes different types in personProperties`() {
        class CustomTestData(val field1: String, val field2: Int)

        val sut = getSut()
        val personProperties =
            mapOf<String, Any?>(
                "string_prop" to "test_value",
                "int_prop" to 42,
                "long_prop" to 1234567890L,
                "double_prop" to 3.14159,
                "boolean_prop" to true,
                "date_prop" to Date(1234567890000L),
                "uuid_prop" to UUID.fromString("12345678-90ab-cdef-1234-567890abcdef"),
                "bigint_prop" to BigInteger.valueOf(9223372036854775807L),
                "bigdecimal_prop" to BigDecimal("123.456"),
                "custom_prop" to CustomTestData("custom", 999),
                "null_prop" to null,
            )

        val flagsRequest =
            PostHogFlagsRequest(
                projectToken = PROJECT_TOKEN,
                distinctId = "test_user",
                personProperties = personProperties,
            )

        val serialized = StringWriter()
        sut.serialize(flagsRequest, serialized)
        val actualJson = serialized.toString()
        val timezone = java.util.TimeZone.getDefault().id
        val expectedJson =
            """
            {
                "geoip_disable": false,
                "api_key": "_6SG-F7I1vCuZ-HdJL3VZQqjBlaSb1_20hDPwqMNnGI",
                "group_properties": {},
                "distinct_id": "test_user",
                "timezone": "$timezone",
                "person_properties": {
                    "string_prop": "test_value",
                    "int_prop": 42,
                    "long_prop": 1234567890,
                    "double_prop": 3.14159,
                    "boolean_prop": true,
                    "date_prop": "2009-02-13T23:31:30.000Z",
                    "uuid_prop": "12345678-90ab-cdef-1234-567890abcdef",
                    "bigint_prop": 9223372036854775807,
                    "bigdecimal_prop": 123.456,
                    "custom_prop": {
                        "field1": "custom",
                        "field2": 999
                    }
                },
                "groups": {}
            }
            """.replace(" ", "").replace("\n", "")

        assertEquals(expectedJson, actualJson)
    }

    @Test
    fun `filters unserializable values in nested maps while preserving structure`() {
        val sut = getSut()

        // Create a nested map with an unserializable value deep in the tree
        val unserializableValue = Thread.currentThread()
        val properties =
            mapOf<String, Any>(
                "good" to "yes",
                "bad" to
                    mapOf<String, Any>(
                        "good" to "yes",
                        "bad" to unserializableValue,
                    ),
                "in_an_array" to
                    listOf<Any>(
                        "good",
                        unserializableValue,
                    ),
            )

        val eventUuid = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef")
        val event =
            PostHogEvent(
                event = "test_event",
                distinctId = "user123",
                properties = properties.toMutableMap(),
                timestamp = Date(1234567890000L),
                uuid = eventUuid,
            )

        val serialized = StringWriter()
        sut.serialize(event, serialized)
        val actualJson = serialized.toString()

        // The result should preserve the nested "bad" map but only drop the unserializable leaf value;
        // in an array it becomes null so later elements keep their index
        val expectedJson =
            """
            {
                "event": "test_event",
                "distinct_id": "user123",
                "properties": {
                    "good": "yes",
                    "bad": {
                        "good": "yes"
                    },
                    "in_an_array": [
                        "good",
                        null
                    ]
                },
                "timestamp": "2009-02-13T23:31:30.000Z",
                "uuid": "12345678-90ab-cdef-1234-567890abcdef"
            }
            """.replace(" ", "").replace("\n", "")

        assertEquals(expectedJson, actualJson)
    }

    // not a data class: its generated hashCode calls Double.hashCode(double), missing on API 23.
    // toString carries the prompt so logging the value would leak it
    private class Turn(val prompt: String, val score: Double) {
        override fun toString(): String = "Turn(prompt=$prompt)"
    }

    @Test
    fun `converts scalar map keys, drops and logs other keys by type and keeps the event`() {
        val logger = TestLogger()
        val config = PostHogConfig(PROJECT_TOKEN).apply { this.logger = logger }
        val nested =
            mapOf(1 to "int", 1.5 to "float", true to "bool", null to "null", listOf("SECRET-KEY") to "dropped", "text" to "string")
        val event = generateEvent().copy(properties = mutableMapOf("nested" to nested))

        val writer = StringWriter()
        config.serializer.serialize(event, writer)

        val properties = JsonParser.parseString(writer.toString()).asJsonObject["properties"].asJsonObject
        val sent = properties["nested"].asJsonObject
        assertEquals(setOf("1", "1.5", "true", "null", "text"), sent.keySet())
        assertEquals("int", sent["1"].asString)
        val message = logger.messages.single { it.contains("cannot be serialized") }
        assertTrue(message.contains("Property key of type java.util.Collections\$SingletonList"), message)
        assertTrue(logger.messages.none { it.contains("SECRET-KEY") })
    }

    @Test
    fun `an unserializable property is logged by key and type, never by value`() {
        val logger = TestLogger()
        val config = PostHogConfig(PROJECT_TOKEN).apply { this.logger = logger }
        val event = generateEvent().copy(properties = mutableMapOf("turn" to Turn("SECRET-PROMPT", Double.NaN)))

        config.serializer.serialize(event, StringWriter())

        val message = logger.messages.single { it.contains("cannot be serialized") }
        assertTrue(message.contains("'turn'"), message)
        assertTrue(logger.messages.none { it.contains("SECRET-PROMPT") })
    }

    @Test
    fun `serializedSize stops counting past its bound`() {
        val config = PostHogConfig(PROJECT_TOKEN)
        val event = generateEvent().copy(properties = mutableMapOf("big" to "a".repeat(1_000_000)))

        assertEquals(1_001L, config.serializedSize(event, stopAfter = 1_000))
        assertTrue(config.serializedSize(event) > 1_000_000)
    }

    @Test
    fun `minimal flag called events gate is on only for a JSON boolean true`() {
        val sut = getSut()
        val cases =
            mapOf(
                "true" to true,
                "false" to false,
                "null" to null,
                "\"true\"" to null,
                "1" to null,
                "0" to null,
                "{}" to null,
                "[]" to null,
                "[true]" to null,
                "{\"a\": [true, {\"b\": 1}]}" to null,
            )
        cases.forEach { (raw, expected) ->
            val definitions =
                sut.deserialize<LocalEvaluationResponse>(
                    """{"flags": [], "minimal_flag_called_events": $raw, "property_matching_version": 2}""".reader(),
                )
            assertEquals(expected, definitions.minimalFlagCalledEvents, "local evaluation response with $raw")
            assertEquals(2, definitions.propertyMatchingVersion, "fields after $raw still parse")

            val flags =
                sut.deserialize<PostHogFlagsResponse>(
                    """{"flags": {}, "minimalFlagCalledEvents": $raw, "requestId": "request-1"}""".reader(),
                )
            assertEquals(expected, flags.minimalFlagCalledEvents, "flags response with $raw")
            assertEquals("request-1", flags.requestId, "fields after $raw still parse")
        }
    }
}
