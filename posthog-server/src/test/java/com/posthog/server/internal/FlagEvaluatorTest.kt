package com.posthog.server.internal

import com.google.gson.reflect.TypeToken
import com.posthog.PostHogConfig
import com.posthog.internal.FlagDefinition
import com.posthog.internal.FlagProperty
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PropertyGroup
import com.posthog.internal.PropertyOperator
import com.posthog.internal.PropertyType
import com.posthog.server.PostHogUnresolvedFlagReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZonedDateTime
import java.util.Date
import java.util.TimeZone

internal class FlagEvaluatorTest {
    private lateinit var config: PostHogConfig
    private lateinit var evaluator: FlagEvaluator

    @Before
    internal fun setUp() {
        config = PostHogConfig(projectToken = "test-key")
        evaluator = FlagEvaluator(config)
    }

    @Test
    internal fun testVersionedExactAndIsNotMatching() {
        data class Row(val filter: Any?, val value: Any?, val legacy: Boolean, val explicit: Boolean)

        val rows =
            listOf(
                Row(false, "banana", true, false),
                Row(false, 0, true, false),
                Row(listOf("true", "false"), "true", false, true),
                Row(listOf("true", "false"), "pro", true, false),
                Row(emptyList<Any>(), true, true, true),
                Row(emptyList<Any>(), emptyList<Any>(), true, true),
                Row(true, listOf(true), true, false),
                Row(false, "FALSE", true, true),
                Row(false, null, true, false),
                Row(false, "", true, false),
                Row(emptyList<Any>(), listOf(true, listOf("TRUE", emptyList<Any>())), true, true),
                Row(emptyList<Any>(), false, false, false),
                Row(emptyList<Any>(), 1, false, false),
                Row(emptyList<Any>(), "banana", false, false),
                Row(emptyList<Any>(), null, false, false),
                Row(listOf(true, "x"), "TRUE", true, true),
                Row(listOf("FREE", "PRO"), "pro", true, true),
                Row(listOf(null, "x"), null, true, true),
                Row(listOf(listOf(true)), true, true, false),
                Row("İ", "i\u0307", true, true),
            )
        for (version in listOf(null, 1, 2, 3)) {
            val matcher = FlagEvaluator(config, version)
            for (row in rows) {
                for (operator in listOf(PropertyOperator.EXACT, PropertyOperator.IS_NOT)) {
                    val expected = if (version == 2) row.explicit else row.legacy
                    val property = FlagProperty("value", row.filter, operator, PropertyType.PERSON, false, null)
                    assertEquals(
                        "version=$version operator=$operator row=$row",
                        if (operator == PropertyOperator.EXACT) expected else !expected,
                        matcher.matchProperty(property, mapOf("value" to row.value)),
                    )
                    kotlin.test.assertFailsWith<InconclusiveMatchException> {
                        matcher.matchProperty(property, emptyMap())
                    }
                }
            }
            kotlin.test.assertFailsWith<InconclusiveMatchException> {
                matcher.matchProperty(
                    FlagProperty("value", "1.5", PropertyOperator.EXACT, PropertyType.PERSON, false, null),
                    mapOf("value" to 1.5),
                )
            }
        }
        // Existing callers that do not select a version retain service legacy behavior.
        assertTrue(evaluator.matchProperty(FlagProperty("value", false, null, null, null, null), mapOf("value" to "banana")))
    }

    @Test
    internal fun testInvalidRegexDoesNotMatchEitherOperator() {
        for (operator in listOf(PropertyOperator.REGEX, PropertyOperator.NOT_REGEX)) {
            for (pattern in listOf("[", "(", "*", "?*")) {
                val property = FlagProperty("value", pattern, operator, PropertyType.PERSON, false, null)
                for (input in listOf("present", "é", "\r")) {
                    assertFalse("$operator $pattern input=$input", evaluator.matchProperty(property, mapOf("value" to input)))
                }
            }
        }
    }

    @Test
    internal fun testRegexCompatibilityRequiresRemoteEvaluation() {
        val cases =
            listOf(
                "^\\d+$" to "١",
                "^\\w+$" to "é",
                "^\\s$" to "\u00a0",
                "^\\s$" to "\ufeff",
                "^.$" to "😀",
                "(?i)^null$" to "NULL",
                "(?m)^foo$" to "bar\nfoo\nbaz",
                "^\\p{L}+$" to "null",
                "\\Afoo\\z" to "foo",
                "^[[:alpha:]]+$" to "foo",
                "^[a-z&&[^aeiou]]+$" to "bcdf",
                "^[a&&b]$" to "a",
                "^[a-z--b]$" to "b",
                "^[a~~b]$" to "~",
                "a(?=b)" to "ab",
                "(?<=a+)b" to "aab",
                "(a)\\1" to "aa",
                "a++" to "aa",
                "a{,2}" to "aa",
                "a*{2}" to "aa",
                "{foo}" to "{foo}",
                "[\\s-9]" to "-",
                "[a-\\d]" to "-",
                "^?https?://" to "https://a",
                "$?" to "x",
                "{2}" to "x",
                "a|{2}" to "x",
                "({2})" to "x",
                "(?:{2})" to "x",
                "(?:)*" to "x",
                "()+" to "x",
                "(?:){2}" to "x",
                "a{0,4294967296}" to "x",
                "a{4294967296,}" to "x",
                ".*\\bbot\\b.*" to "a".repeat(140),
                ".*\\Bbot\\B.*" to "a".repeat(140),
                "[\\B]" to "B",
                "[\\b]" to "\b",
                "[\\b]" to "abc",
                "\\<foo\\>" to "foo",
                "^\\<$" to "<",
                "^\\>$" to ">",
                "\\q" to "q",
                "\\141" to "a",
                "^\\x{41}$" to "A",
                "[]" to "a",
                "[^]" to "a",
            )
        for (operator in listOf(PropertyOperator.REGEX, PropertyOperator.NOT_REGEX)) {
            for ((pattern, input) in cases) {
                val property = FlagProperty("value", pattern, operator, PropertyType.PERSON, false, null)
                kotlin.test.assertFailsWith<InconclusiveMatchException>("$operator $pattern") {
                    evaluator.matchProperty(property, mapOf("value" to input))
                }
            }
        }
    }

    @Test
    internal fun testRegexVeryLargeBoundedRepetitionsRequireRemoteEvaluation() {
        val cases =
            listOf(1000000, 1000000000).flatMap { count ->
                listOf(
                    "^a{0,$count}.$" to "\r",
                    "^(?:a{0,$count}){1}.$" to "\r",
                    "^a{0,$count}$" to "",
                    "^(?:a{0,$count}){1}$" to "",
                )
            } +
                listOf(
                    "^a{0,1001}$" to "",
                    "^a{1001}$" to "",
                    "^a{1001,}$" to "",
                    "^(?:(?:a{0,1000}){1000}){1000}.$" to "\r",
                    "^(?:(?:a{0,1000}){1000}){1000}$" to "",
                    "^(?:a{2}){2}$" to "aaaa",
                )
        for (operator in listOf(PropertyOperator.REGEX, PropertyOperator.NOT_REGEX)) {
            for ((pattern, input) in cases) {
                val property = FlagProperty("value", pattern, operator, PropertyType.PERSON, false, null)
                kotlin.test.assertFailsWith<InconclusiveMatchException>("$operator $pattern") {
                    evaluator.matchProperty(property, mapOf("value" to input))
                }
            }
        }
    }

    @Test
    internal fun testRegexPortableSearchStaysLocal() {
        val cases =
            listOf(
                Triple("pro", "a pro plan", true),
                Triple("^pro$", "PRO", false),
                Triple("^pro$", "a pro plan", false),
                Triple("^\\d+$", "123", true),
                Triple("^[\\w.+-]+@example\\.com$", "a.b+tag@example.com", true),
                Triple("^(?:ab|cd){2,3}$", "abcdab", true),
                Triple("^foo$", "foo\n", false),
                Triple("^foo$", "bar\nfoo\nbaz", false),
                Triple("^.$", "\r", true),
                Triple("^a{0,1000}.$", "\r", true),
                Triple("^a{2}$", "aa", true),
                Triple("^a{2,}$", "aaa", true),
                Triple("^a*.$", "\r", true),
                Triple("^(?:ab){2,3}.$", "abab\r", true),
                Triple("^(?:(?:ab)){2,3}.$", "abab\r", true),
                Triple("^a{2}$", "a", false),
                Triple("^a\\{1001\\}$", "a{1001}", true),
                Triple("^[a{1001}]+$", "a{1001}", true),
                Triple("^\\x41+$", "AA", true),
                Triple("^\\\\p\\{L\\}$", "\\p{L}", true),
                Triple("^\\(\\?i\\)$", "(?i)", true),
                Triple("[\\x08]", "\b", true),
                Triple("[\\<\\>]", "<", true),
                Triple("^a<b>$", "a<b>", true),
                Triple("\\v", "\n", false),
                Triple("\\v", "\u000b", true),
                Triple("^\\^?$", "", true),
                Triple("^\\\${2}$", "$$", true),
                Triple("^\\({2}$", "((", true),
                Triple("^\\|{2}$", "||", true),
                Triple("^[\\^$?]+$", "$?^", true),
                Triple("^[\\w-]+$", "a-b", true),
                Triple("", "", true),
                Triple("", "é\r", true),
            ) +
                listOf('-', '@', ':', '_', '=', ' ', '!', '"', '#', '%', '&', '\'', ',', '/', ';', '`', '~').map {
                    Triple("^a\\${it}b$", "a${it}b", true)
                }
        for (operator in listOf(PropertyOperator.REGEX, PropertyOperator.NOT_REGEX)) {
            for ((pattern, input, expected) in cases) {
                val property = FlagProperty("value", pattern, operator, PropertyType.PERSON, false, null)
                assertEquals(
                    "$operator $pattern input=$input",
                    if (operator == PropertyOperator.REGEX) expected else !expected,
                    evaluator.matchProperty(property, mapOf("value" to input)),
                )
            }
            kotlin.test.assertFailsWith<InconclusiveMatchException> {
                evaluator.matchProperty(FlagProperty("value", "", operator, null, false, null), emptyMap())
            }
        }
    }

    @Test
    internal fun testRegexErrorsCannotBecomeTrueThroughCohortLeafNegation() {
        for (operator in listOf("regex", "not_regex")) {
            for (pattern in listOf("[", "a(?=b)", ".*\\bbot\\b.*", "[\\b]")) {
                for (groupType in listOf("AND", "OR")) {
                    val patternJson = config.serializer.gson.toJson(pattern)
                    val group =
                        config.serializer.gson.fromJson(
                            """
                            {"type":"$groupType","values":[
                              {"key":"value","value":$patternJson,"operator":"$operator","type":"person","negation":true}
                            ]}
                            """.trimIndent(),
                            PropertyGroup::class.java,
                        )
                    kotlin.test.assertFailsWith<InconclusiveMatchException>("$operator $pattern $groupType") {
                        evaluator.matchPropertyGroup(group, mapOf("value" to "a".repeat(140)), emptyMap(), null, null, null)
                    }
                }
            }
        }
    }

    @Test
    internal fun testInvalidRegexInNestedCohortCannotBeNegatedIntoAMatch() {
        for (operator in listOf("regex", "not_regex")) {
            val leaf =
                config.serializer.gson.fromJson(
                    """{"type":"AND","values":[{"key":"value","value":"[","operator":"$operator","type":"person"}]}""",
                    PropertyGroup::class.java,
                )
            val outer =
                config.serializer.gson.fromJson(
                    """{"type":"AND","values":[{"key":"id","value":1,"type":"cohort","negation":true}]}""",
                    PropertyGroup::class.java,
                )
            kotlin.test.assertFailsWith<InconclusiveMatchException> {
                evaluator.matchPropertyGroup(outer, mapOf("value" to "present"), mapOf("1" to leaf), null, null, null)
            }
        }
    }

    @Test
    internal fun testHashConsistency() {
        // Test that hash function returns consistent values for same inputs
        val hash1 = evaluator.getMatchingVariant(createSimpleFlag(), "user-123")
        val hash2 = evaluator.getMatchingVariant(createSimpleFlag(), "user-123")
        assertEquals(hash1, hash2)
    }

    @Test
    internal fun testMatchPropertyExact() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "test@example.com",
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@example.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyExactCaseInsensitive() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "TEST@EXAMPLE.COM",
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@example.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyExactUsesUnicodeLowercase() {
        fun match(
            operator: PropertyOperator,
            filterValue: String,
            propertyValue: String,
        ): Boolean {
            val property =
                FlagProperty(
                    key = "value",
                    propertyValue = filterValue,
                    propertyOperator = operator,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            return evaluator.matchProperty(property, mapOf("value" to propertyValue))
        }

        val comparisons =
            listOf(
                Triple("Ä", "ä", true),
                Triple("É", "e", false),
                Triple("ß", "ss", false),
                Triple("Σ", "ς", false),
                Triple("ΟΣ", "ος", true),
                Triple("ΟΣ", "οσ", false),
                Triple("ΟΔΟΣ", "οδος", true),
                Triple("ΟΔΟΣ", "οδοσ", false),
                Triple("İ", "i\u0307", true),
                Triple("İ", "i", false),
            )
        for ((filterValue, propertyValue, expected) in comparisons) {
            assertEquals(expected, match(PropertyOperator.EXACT, filterValue, propertyValue))
            assertEquals(!expected, match(PropertyOperator.IS_NOT, filterValue, propertyValue))
        }
    }

    @Test
    internal fun testMatchPropertyExactUnicodeLowercaseWithList() {
        val property =
            FlagProperty(
                key = "location",
                propertyValue = listOf("Straße", "München"),
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("location" to "straße")))
        assertTrue(evaluator.matchProperty(property, mapOf("location" to "münchen")))
        assertFalse(evaluator.matchProperty(property, mapOf("location" to "strasse")))
        assertFalse(evaluator.matchProperty(property, mapOf("location" to "munchen")))
    }

    @Test
    internal fun testMatchPropertyExactUsesBackendBooleanCoercion() {
        val comparisons =
            listOf(
                Triple(false, "banana", true),
                Triple("false", 0, true),
                Triple("FaLsE", false, true),
                Triple("falſe", "banana", false),
                Triple(listOf("false"), "pro", true),
                Triple(listOf("true", "false"), "true", false),
                Triple(emptyList<String>(), true, true),
                Triple(emptyList<String>(), emptyList<String>(), true),
            )

        for ((filterValue, propertyValue, expected) in comparisons) {
            for (operator in listOf(PropertyOperator.EXACT, PropertyOperator.IS_NOT)) {
                val property =
                    FlagProperty(
                        key = "value",
                        propertyValue = filterValue,
                        propertyOperator = operator,
                        type = PropertyType.PERSON,
                        negation = false,
                        dependencyChain = null,
                    )
                val actual = evaluator.matchProperty(property, mapOf("value" to propertyValue))
                assertEquals(if (operator == PropertyOperator.EXACT) expected else !expected, actual)
            }
        }

        val falseFilter =
            FlagProperty(
                key = "value",
                propertyValue = false,
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(falseFilter, mapOf("value" to null)))
    }

    @Test
    internal fun testMatchPropertyExactUsesBackendJsonStringification() {
        val comparisons =
            listOf(
                Triple("[1,2]", listOf(1, 2), true),
                Triple("[1, 2]", listOf(1, 2), false),
                Triple("[\"<script>\",\"line\u2028separator\"]", listOf("<script>", "line\u2028separator"), true),
                Triple("{\"a\":2,\"b\":1}", linkedMapOf("b" to 1, "a" to 2), true),
                Triple("{\"\uE000\":1,\"\uD800\uDC00\":2}", linkedMapOf("\uD800\uDC00" to 2, "\uE000" to 1), true),
                Triple("{\"b\":1,\"a\":2}", linkedMapOf("b" to 1, "a" to 2), false),
                Triple("{\"a\":null}", mapOf("a" to null), true),
                Triple(
                    "{\"a\":{\"c\":3,\"d\":4},\"z\":[{\"a\":2,\"b\":1}]}",
                    linkedMapOf(
                        "z" to listOf(linkedMapOf("b" to 1, "a" to 2)),
                        "a" to linkedMapOf("d" to 4, "c" to 3),
                    ),
                    true,
                ),
                Triple("323", 323, true),
                Triple("9223372036854775807", Long.MAX_VALUE, true),
            )

        for ((filterValue, propertyValue, expected) in comparisons) {
            val property =
                FlagProperty(
                    key = "value",
                    propertyValue = filterValue,
                    propertyOperator = PropertyOperator.EXACT,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            assertEquals(
                "filter=$filterValue property=$propertyValue",
                expected,
                evaluator.matchProperty(property, mapOf("value" to propertyValue)),
            )
        }
    }

    @Test
    internal fun testMatchPropertyFloatingPointStringificationFallsBackToServer() {
        for (
        number in
        listOf(
            323.0,
            -0.0,
            1e-7,
            1e16,
            1e-5,
            9.9e-5,
            Double.MIN_VALUE,
        )
        ) {
            val property =
                FlagProperty(
                    key = "value",
                    propertyValue = number.toString(),
                    propertyOperator = PropertyOperator.EXACT,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            try {
                evaluator.matchProperty(property, mapOf("value" to number))
                throw AssertionError("Expected floating-point exact matching to be inconclusive for $number")
            } catch (_: InconclusiveMatchException) {
                // The JVM formatter does not match serde_json for every finite double.
            }
        }

        val nestedNonFinite =
            FlagProperty(
                key = "value",
                propertyValue = "[NaN]",
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        try {
            evaluator.matchProperty(nestedNonFinite, mapOf("value" to listOf(Double.NaN)))
            throw AssertionError("Expected nested non-finite matching to be inconclusive")
        } catch (_: InconclusiveMatchException) {
            // Non-finite numbers cannot be represented by serde_json.
        }
    }

    @Test
    internal fun testMatchPropertyStringOperatorsUseBackendJsonStringification() {
        val comparisons =
            listOf(
                Triple(PropertyOperator.ICONTAINS, "\"a\":2", linkedMapOf("b" to 1, "a" to 2)),
                Triple(PropertyOperator.STARTS_WITH, "922", Long.MAX_VALUE),
                Triple(PropertyOperator.ENDS_WITH, "2]", listOf(1, 2)),
            )

        for ((operator, filterValue, propertyValue) in comparisons) {
            val property =
                FlagProperty(
                    key = "value",
                    propertyValue = filterValue,
                    propertyOperator = operator,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            assertTrue(evaluator.matchProperty(property, mapOf("value" to propertyValue)))
        }
    }

    @Test
    internal fun testMatchPropertyExactList() {
        val property =
            FlagProperty(
                key = "browser",
                propertyValue = listOf("chrome", "firefox"),
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("browser" to "chrome")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyIsNot() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "other@example.com",
                propertyOperator = PropertyOperator.IS_NOT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@example.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyIsSet() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = null,
                propertyOperator = PropertyOperator.IS_SET,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val propertiesWithout = mapOf("name" to "Test")
        try {
            evaluator.matchProperty(property, propertiesWithout)
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            // Expected
        }

        val presentValues =
            listOf(
                null,
                false,
                0,
                "",
                emptyList<Any?>(),
                emptyMap<String, Any?>(),
            )
        for (value in presentValues) {
            assertTrue(evaluator.matchProperty(property, mapOf("email" to value)))
        }
    }

    @Test
    internal fun testMatchPropertyIsNotSet() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = null,
                propertyOperator = PropertyOperator.IS_NOT_SET,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val propertiesWithout = mapOf("name" to "Test")
        try {
            evaluator.matchProperty(property, propertiesWithout)
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            // Expected
        }

        val presentValues =
            listOf(
                null,
                false,
                0,
                "",
                emptyList<Any?>(),
                emptyMap<String, Any?>(),
            )
        for (value in presentValues) {
            assertFalse(evaluator.matchProperty(property, mapOf("email" to value)))
        }
    }

    @Test
    internal fun testMatchPropertyIcontains() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "example",
                propertyOperator = PropertyOperator.ICONTAINS,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@EXAMPLE.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyIcontainsUsesAsciiCaseFolding() {
        val property =
            FlagProperty(
                key = "city",
                propertyValue = "Istanbul",
                propertyOperator = PropertyOperator.ICONTAINS,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("city" to "istanbul")))
        assertTrue(evaluator.matchProperty(property, mapOf("city" to "ISTANBUL")))
        assertFalse(evaluator.matchProperty(property, mapOf("city" to "İstanbul")))
    }

    @Test
    internal fun testMatchPropertyNotIcontains() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "gmail",
                propertyOperator = PropertyOperator.NOT_ICONTAINS,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@example.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyStartsWith() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "TEST",
                propertyOperator = PropertyOperator.STARTS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        // Case-insensitive prefix match
        assertTrue(evaluator.matchProperty(property, mapOf("email" to "test@example.com")))
        assertFalse(evaluator.matchProperty(property, mapOf("email" to "example@test.com")))
    }

    @Test
    internal fun testMatchPropertyStartsWithMissingPropertyIsInconclusive() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "test",
                propertyOperator = PropertyOperator.STARTS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        try {
            evaluator.matchProperty(property, mapOf("name" to "Test"))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            // Expected
        }
    }

    @Test
    internal fun testMatchPropertyNotStartsWith() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = "test",
                propertyOperator = PropertyOperator.NOT_STARTS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(property, mapOf("email" to "example@test.com")))
        assertFalse(evaluator.matchProperty(property, mapOf("email" to "TEST@example.com")))
    }

    @Test
    internal fun testMatchPropertyEndsWith() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = ".COM",
                propertyOperator = PropertyOperator.ENDS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        // Case-insensitive suffix match
        assertTrue(evaluator.matchProperty(property, mapOf("email" to "test@example.com")))
        assertFalse(evaluator.matchProperty(property, mapOf("email" to "test@example.org")))
    }

    @Test
    internal fun testMatchPropertyStringOperatorsUseAsciiCaseFolding() {
        val operators =
            mapOf(
                PropertyOperator.ICONTAINS to false,
                PropertyOperator.NOT_ICONTAINS to true,
                PropertyOperator.STARTS_WITH to false,
                PropertyOperator.NOT_STARTS_WITH to true,
                PropertyOperator.ENDS_WITH to false,
                PropertyOperator.NOT_ENDS_WITH to true,
            )

        for ((operator, expected) in operators) {
            val property =
                FlagProperty(
                    key = "value",
                    propertyValue = "ä",
                    propertyOperator = operator,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            assertEquals(expected, evaluator.matchProperty(property, mapOf("value" to "Ä")))
        }
    }

    @Test
    internal fun testMatchPropertyPrefixAndSuffixUseAsciiCasefolding() {
        val startsWithProperty =
            FlagProperty(
                key = "city",
                propertyValue = "istan",
                propertyOperator = PropertyOperator.STARTS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val endsWithProperty =
            FlagProperty(
                key = "street",
                propertyValue = "sse",
                propertyOperator = PropertyOperator.ENDS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertFalse(evaluator.matchProperty(startsWithProperty, mapOf("city" to "İstanbul")))
        assertFalse(evaluator.matchProperty(endsWithProperty, mapOf("street" to "Straße")))
    }

    @Test
    internal fun testMatchPropertyNotEndsWith() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = ".com",
                propertyOperator = PropertyOperator.NOT_ENDS_WITH,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(property, mapOf("email" to "test@example.org")))
        assertFalse(evaluator.matchProperty(property, mapOf("email" to "test@example.COM")))
    }

    @Test
    internal fun testMatchPropertyRegex() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = ".*@example\\.com",
                propertyOperator = PropertyOperator.REGEX,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@example.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyNotRegex() {
        val property =
            FlagProperty(
                key = "email",
                propertyValue = ".*@gmail\\.com",
                propertyOperator = PropertyOperator.NOT_REGEX,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("email" to "test@example.com")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyGreaterThan() {
        val property =
            FlagProperty(
                key = "age",
                propertyValue = "18",
                propertyOperator = PropertyOperator.GT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("age" to 25)
        assertTrue(evaluator.matchProperty(property, properties))

        val propertiesYounger = mapOf("age" to 15)
        assertFalse(evaluator.matchProperty(property, propertiesYounger))
    }

    @Test
    internal fun testMatchPropertyGreaterThanOrEqual() {
        val property =
            FlagProperty(
                key = "age",
                propertyValue = "18",
                propertyOperator = PropertyOperator.GTE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("age" to 18)
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyLessThan() {
        val property =
            FlagProperty(
                key = "age",
                propertyValue = "65",
                propertyOperator = PropertyOperator.LT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("age" to 25)
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyLessThanOrEqual() {
        val property =
            FlagProperty(
                key = "age",
                propertyValue = "65",
                propertyOperator = PropertyOperator.LTE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("age" to 65)
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testNumericOrderingIssueCases() {
        data class Row(val actual: String, val filter: Any, val operator: PropertyOperator, val expected: Boolean)

        val rows =
            listOf(
                Row("10", 2, PropertyOperator.GT, true),
                Row("100", 30, PropertyOperator.LT, false),
                Row("10", "5", PropertyOperator.GTE, true),
                Row("10", "5", PropertyOperator.LTE, false),
            )
        for (row in rows) {
            val property = FlagProperty("value", row.filter, row.operator, PropertyType.PERSON, false, null)
            assertEquals("$row", row.expected, evaluator.matchProperty(property, mapOf("value" to row.actual)))
        }
    }

    @Test
    internal fun testNumericOrderingUsesFiniteBinary64() {
        val pairs =
            listOf(
                Triple("10", "2", 1),
                Triple("100", "30", 1),
                Triple("10", "5", 1),
                Triple("5", "10", -1),
                Triple("+0010.", "1e1", 0),
                Triple("-.5", "-0.50", 0),
                Triple("+1.25e+2", "124.9", 1),
                Triple("-1.25E-2", "-.01", -1),
                Triple("-0", "+0.0", 0),
                Triple("1e-9999", "0", 0),
                Triple("9007199254740993", "9007199254740992", 0),
            )
        for ((actual, filter, comparison) in pairs) {
            for (actualValue in listOfNotNull(actual, actual.toDouble(), actual.toLongOrNull())) {
                for (filterValue in listOfNotNull(filter, filter.toDouble(), filter.toLongOrNull())) {
                    for (operator in listOf(PropertyOperator.GT, PropertyOperator.GTE, PropertyOperator.LT, PropertyOperator.LTE)) {
                        val expected =
                            when (operator) {
                                PropertyOperator.GT -> comparison > 0
                                PropertyOperator.GTE -> comparison >= 0
                                PropertyOperator.LT -> comparison < 0
                                else -> comparison <= 0
                            }
                        val property = FlagProperty("value", filterValue, operator, PropertyType.PERSON, false, null)
                        assertEquals(
                            "actual=$actualValue filter=$filterValue operator=$operator",
                            expected,
                            evaluator.matchProperty(property, mapOf("value" to actualValue)),
                        )
                    }
                }
            }
        }
    }

    @Test
    internal fun testNumericOrderingDistinguishesInvalidPropertyFromInvalidFilter() {
        val invalidValues =
            listOf(
                "", " ", " 10", "10 ", "10\n", "10\r\n", "\t10", "10px", "1_0", "1,000", "١٠", "１０",
                "+", ".", "1e", "0x10", "0x1.0p0", "10d", "NaN", "Infinity", "-Infinity", "1e309",
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                true, false, null, listOf(10), mapOf("value" to 10),
            )
        for (operator in listOf(PropertyOperator.GT, PropertyOperator.GTE, PropertyOperator.LT, PropertyOperator.LTE)) {
            for (validFilter in listOf("9", 9)) {
                val property = FlagProperty("value", validFilter, operator, PropertyType.PERSON, false, null)
                for (invalid in invalidValues) {
                    assertFalse("actual=$invalid operator=$operator", evaluator.matchProperty(property, mapOf("value" to invalid)))
                }
                kotlin.test.assertFailsWith<InconclusiveMatchException> {
                    evaluator.matchProperty(property, emptyMap())
                }
            }
            for (invalid in invalidValues) {
                val property = FlagProperty("value", invalid, operator, PropertyType.PERSON, false, null)
                for (actual in listOf(10, "10", null, "invalid")) {
                    kotlin.test.assertFailsWith<InconclusiveMatchException>("filter=$invalid operator=$operator actual=$actual") {
                        evaluator.matchProperty(property, mapOf("value" to actual))
                    }
                }
            }
        }
    }

    @Test
    internal fun testMatchPropertyDateBefore() {
        val property =
            FlagProperty(
                key = "signup_date",
                propertyValue = "2024-01-01T00:00:00Z",
                propertyOperator = PropertyOperator.IS_DATE_BEFORE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("signup_date" to "2023-06-01T00:00:00Z")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyDateBeforeVariousFormats() {
        // ISO date only (YYYY-MM-DD)
        val propertyIsoDate =
            FlagProperty(
                key = "signup_date",
                propertyValue = "2022-05-01",
                propertyOperator = PropertyOperator.IS_DATE_BEFORE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(propertyIsoDate, mapOf("signup_date" to "2022-03-01")))
        assertTrue(evaluator.matchProperty(propertyIsoDate, mapOf("signup_date" to "2022-04-30")))
        assertFalse(evaluator.matchProperty(propertyIsoDate, mapOf("signup_date" to "2022-05-30")))

        // ISO datetime with timezone offset (with space)
        val propertyWithSpace =
            FlagProperty(
                key = "key",
                propertyValue = "2022-04-05 12:34:12 +01:00",
                propertyOperator = PropertyOperator.IS_DATE_BEFORE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(
            evaluator.matchProperty(
                propertyWithSpace,
                mapOf("key" to "2022-04-05 12:34:11 +01:00"),
            ),
        )
        assertFalse(
            evaluator.matchProperty(
                propertyWithSpace,
                mapOf("key" to "2022-04-05 12:34:13 +01:00"),
            ),
        )

        // ISO datetime with timezone offset (without space)
        val propertyNoSpace =
            FlagProperty(
                key = "key",
                propertyValue = "2022-04-05 12:34:12+01:00",
                propertyOperator = PropertyOperator.IS_DATE_BEFORE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(
            evaluator.matchProperty(
                propertyNoSpace,
                mapOf("key" to "2022-04-05 12:34:11+01:00"),
            ),
        )

        // ISO datetime without timezone
        val propertyNoTz =
            FlagProperty(
                key = "key",
                propertyValue = "2022-05-01 00:00:00",
                propertyOperator = PropertyOperator.IS_DATE_BEFORE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(propertyNoTz, mapOf("key" to "2022-04-30 22:00:00")))
    }

    @Test
    internal fun testMatchPropertyDateAfter() {
        val property =
            FlagProperty(
                key = "signup_date",
                propertyValue = "2024-01-01T00:00:00Z",
                propertyOperator = PropertyOperator.IS_DATE_AFTER,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("signup_date" to "2024-06-01T00:00:00Z")
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testMatchPropertyRelativeDate() {
        val property =
            FlagProperty(
                key = "last_seen",
                propertyValue = "-7d",
                propertyOperator = PropertyOperator.IS_DATE_AFTER,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        // Date from yesterday should be after 7 days ago
        val yesterday = ZonedDateTime.now().minusDays(1)
        val properties = mapOf("last_seen" to yesterday)
        assertTrue(evaluator.matchProperty(property, properties))
    }

    @Test
    internal fun testDateOnlyConditionIsInterpretedAsUtc() {
        withDefaultTimeZone("America/New_York") {
            val property =
                FlagProperty("signup", "2024-06-01", PropertyOperator.IS_DATE_AFTER, PropertyType.PERSON, false, null)
            assertTrue(evaluator.matchProperty(property, mapOf("signup" to "2024-06-01T02:00:00Z")))
        }
    }

    @Test
    internal fun testNaiveDateTimeConditionIsInterpretedAsUtc() {
        withDefaultTimeZone("America/New_York") {
            val property =
                FlagProperty("signup", "2024-06-01 00:00:00", PropertyOperator.IS_DATE_AFTER, PropertyType.PERSON, false, null)
            assertTrue(evaluator.matchProperty(property, mapOf("signup" to "2024-06-01T02:00:00Z")))
        }
    }

    @Test
    internal fun testNaiveDateTimePropertyIsInterpretedAsUtc() {
        withDefaultTimeZone("America/New_York") {
            val property =
                FlagProperty("signup", "2024-06-01T03:00:00Z", PropertyOperator.IS_DATE_AFTER, PropertyType.PERSON, false, null)
            assertFalse(evaluator.matchProperty(property, mapOf("signup" to "2024-06-01 02:00:00")))
        }
    }

    @Test
    internal fun testRelativeDateSubtractsFromCurrentUtcTime() {
        withDefaultTimeZone("America/New_York") {
            config.dateProvider = FixedDateProvider(Date.from(Instant.parse("2025-03-31T02:00:00Z")))
            val property =
                FlagProperty("last_seen", "-1m", PropertyOperator.IS_DATE_AFTER, PropertyType.PERSON, false, null)
            // In UTC, one month before 2025-03-31T02:00Z is 2025-02-28T02:00Z.
            assertTrue(evaluator.matchProperty(property, mapOf("last_seen" to "2025-02-28T12:00:00Z")))
        }
    }

    @Test
    internal fun testRelativeDateClampsTheDayAfterEveryMonthAndYearStep() {
        // Each row: now, filter, and the instant just before / after the expected cutoff.
        // March 31 minus two months goes through February 28, so the cutoff is January 28.
        // February 29 minus any number of years is February 28, even into a leap year.
        val rows =
            listOf(
                Triple("2025-03-31T12:00:00Z", "-2m", "2025-01-28T12:00:00Z"),
                Triple("2025-05-31T12:00:00Z", "-3m", "2025-02-28T12:00:00Z"),
                Triple("2025-05-31T12:00:00Z", "-2m", "2025-03-30T12:00:00Z"),
                Triple("2025-03-31T12:00:00Z", "-1m", "2025-02-28T12:00:00Z"),
                Triple("2025-03-30T12:00:00Z", "-2m", "2025-01-28T12:00:00Z"),
                Triple("2024-03-31T12:00:00Z", "-2m", "2024-01-29T12:00:00Z"),
                Triple("2024-03-31T12:00:00Z", "-14m", "2023-01-28T12:00:00Z"),
                Triple("2025-03-31T12:00:00Z", "2m", "2025-01-28T12:00:00Z"),
                Triple("2024-02-29T12:00:00Z", "-4y", "2020-02-28T12:00:00Z"),
                Triple("2024-02-29T12:00:00Z", "-1y", "2023-02-28T12:00:00Z"),
                Triple("2024-02-29T12:00:00Z", "-0y", "2024-02-29T12:00:00Z"),
                Triple("2024-02-29T12:00:00Z", "-0m", "2024-02-29T12:00:00Z"),
                Triple("2024-03-01T12:00:00Z", "-4y", "2020-03-01T12:00:00Z"),
            )
        for ((now, filter, cutoff) in rows) {
            config.dateProvider = FixedDateProvider(Date.from(Instant.parse(now)))
            val after = FlagProperty("seen", filter, PropertyOperator.IS_DATE_AFTER, PropertyType.PERSON, false, null)
            val cutoffInstant = Instant.parse(cutoff)
            assertTrue(
                "$now $filter: one second after $cutoff",
                evaluator.matchProperty(after, mapOf("seen" to cutoffInstant.plusSeconds(1).toString())),
            )
            assertFalse(
                "$now $filter: one second before $cutoff",
                evaluator.matchProperty(after, mapOf("seen" to cutoffInstant.minusSeconds(1).toString())),
            )
        }
    }

    @Test
    internal fun testSemverWildcardRejectsNonAsciiDigits() {
        // '١' is the Arabic-Indic digit one. Char.isDigit() and toIntOrNull() accept it, so
        // "١.*" used to read as major 1 and match 1.x, while the flags service treats it as invalid.
        for (pattern in listOf("\u0661.*", "1.\u0662.*")) {
            val property =
                FlagProperty("version", pattern, PropertyOperator.SEMVER_WILDCARD, PropertyType.PERSON, false, null)
            val error =
                kotlin.test.assertFailsWith<InconclusiveMatchException>(pattern) {
                    evaluator.matchProperty(property, mapOf("version" to "1.2.3"))
                }
            assertEquals(PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION, error.reason)
        }
    }

    private fun withDefaultTimeZone(
        zoneId: String,
        block: () -> Unit,
    ) {
        synchronized(TimeZone::class.java) {
            val originalTimeZone = TimeZone.getDefault()
            try {
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                block()
            } finally {
                TimeZone.setDefault(originalTimeZone)
            }
        }
    }

    private class FixedDateProvider(private val date: Date) : PostHogDateProvider {
        override fun currentDate(): Date = date

        override fun addSecondsToCurrentDate(seconds: Int): Date = Date(date.time + seconds * 1000L)

        override fun currentTimeMillis(): Long = date.time

        override fun nanoTime(): Long = date.time * 1_000_000L
    }

    @Test
    internal fun testGetMatchingVariant() {
        val flag = createMultiVariateFlag()
        val variant1 = evaluator.getMatchingVariant(flag, "user-with-control")
        val variant2 = evaluator.getMatchingVariant(flag, "user-with-test")

        // Verify that we get consistent variants
        assertNotNull(variant1)
        assertNotNull(variant2)

        // Same user should always get same variant
        assertEquals(variant1, evaluator.getMatchingVariant(flag, "user-with-control"))
        assertEquals(variant2, evaluator.getMatchingVariant(flag, "user-with-test"))
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesSimpleMatch() {
        val json =
            """
            {
              "id": 1,
              "name": "Test Flag",
              "key": "test-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "email",
                        "value": "test@example.com",
                        "operator": "exact",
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
            """.trimIndent()

        val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

        val properties = mapOf("email" to "test@example.com")
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(true, result)
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesNoMatch() {
        val json =
            """
            {
              "id": 1,
              "name": "Test Flag",
              "key": "test-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "email",
                        "value": "test@example.com",
                        "operator": "exact",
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
            """.trimIndent()

        val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

        val properties = mapOf("email" to "other@example.com")
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesWithRollout() {
        val json =
            """
            {
              "id": 1,
              "name": "Test Flag",
              "key": "test-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 50
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

        // Test multiple users to verify some match and some don't
        var matchCount = 0
        for (i in 1..1000) {
            val result = evaluator.matchFeatureFlagProperties(flag, "user-$i", emptyMap())
            if (result == true) matchCount++
        }

        assertTrue("Expected ~500 matches, got $matchCount", matchCount in 400..600)
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesWithFractionalRollout() {
        val testCases =
            listOf(
                Triple(0.1, "user-2912", true),
                Triple(0.1, "user-212", false),
                Triple(0.5, "user-212", true),
                Triple(100.0, "user-2912", true),
                Triple(0.0, "user-2912", false),
                Triple(null, "user-2912", true),
            )

        for ((rolloutPercentage, distinctId, expected) in testCases) {
            val json =
                """
                {
                  "id": 1,
                  "name": "Fractional Rollout Flag",
                  "key": "fractional-rollout",
                  "active": true,
                  "filters": {
                    "groups": [
                      {
                        "properties": [],
                        "rollout_percentage": $rolloutPercentage
                      }
                    ]
                  },
                  "version": 1
                }
                """.trimIndent()

            val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)
            val result = evaluator.matchFeatureFlagProperties(flag, distinctId, emptyMap())

            assertEquals("rollout $rolloutPercentage for $distinctId", expected, result)
        }
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesWithVariant() {
        val flag = createMultiVariateFlag()
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", emptyMap())

        // Should return a variant string (control or test)
        assertTrue(result is String)
        assertTrue(result == "control" || result == "test")
    }

    @Test
    internal fun testMissingPropertyThrowsException() {
        val property =
            FlagProperty(
                key = "missing_key",
                propertyValue = "test",
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        val properties = mapOf("other_key" to "value")

        try {
            evaluator.matchProperty(property, properties)
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("without a given property value") ?: false)
        }
    }

    // Helper functions

    internal fun createSimpleFlag(): FlagDefinition {
        val json =
            """
            {
              "id": 1,
              "name": "Simple Flag",
              "key": "simple-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ],
                "multivariate": {
                  "variants": [
                    {
                      "key": "control",
                      "rollout_percentage": 50.0
                    },
                    {
                      "key": "test",
                      "rollout_percentage": 50.0
                    }
                  ]
                }
              },
              "version": 1
            }
            """.trimIndent()

        return config.serializer.gson.fromJson(json, FlagDefinition::class.java)
    }

    @Test
    internal fun testMixedConditionsFlag() {
        val flag = createMixedConditionsFlag()
        val withoutSpaces = matchingMixedProperties()
        val resultWithoutSpaces =
            evaluator.matchFeatureFlagProperties(flag, "user-123", withoutSpaces)
        assertEquals(true, resultWithoutSpaces)
    }

    @Test
    internal fun testAllConditionsFlagExactMismatch() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { put("exact", "other@example.com") }
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testAllConditionsFlagIsNotViolation() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { put("is_not", "not_example@example.com") }
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testAllConditionsFlagIcontainsMismatch() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { put("icontains", "test@test.com") }
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testAllConditionsFlagNotIcontainsViolation() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { put("not_icontains", "example@example.net") }
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testAllConditionsFlagRegexMismatch() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { put("regex", "invalid-email-format") }
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testAllConditionsFlagNotRegexViolation() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { put("not_regex", "example@example.com@yahoo.com") }
        val result = evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
        assertEquals(false, result)
    }

    @Test
    internal fun testAllConditionsFlagIsSetViolation() {
        val flag = createMixedConditionsFlag()

        val properties = matchingMixedProperties().apply { remove("is_set") }
        try {
            evaluator.matchFeatureFlagProperties(flag, "user-123", properties)
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            // Expected
        }
    }

    @Test
    internal fun testCohortMemberFlag() {
        val json =
            """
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
            """.trimIndent()

        val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

        val cohortProperties = createCohortProperties()

        // Positive case: user is in cohort 2 (not hedgebox.net, not gmail, email is set)
        val matchingProperties = mapOf("email" to "example@example.com")
        val result =
            evaluator.matchFeatureFlagProperties(
                flag,
                "user-123",
                matchingProperties,
                cohortProperties,
            )
        assertEquals(true, result)
    }

    @Test
    internal fun testCohortMemberFlagHedgeboxUser() {
        val flag = createCohortMemberFlag()
        val cohortProperties = createCohortProperties()

        // Negative case: user has hedgebox.net email (fails cohort 2 first condition)
        val properties = mapOf("email" to "mark.s@hedgebox.net")
        val result =
            evaluator.matchFeatureFlagProperties(flag, "user-123", properties, cohortProperties)
        assertEquals(false, result)
    }

    @Test
    internal fun testCohortMemberFlagGmailUser() {
        val flag = createCohortMemberFlag()
        val cohortProperties = createCohortProperties()

        // Negative case: user has gmail email (in cohort 3, fails cohort 2 negation)
        val properties = mapOf("email" to "user@gmail.com")
        val result =
            evaluator.matchFeatureFlagProperties(flag, "user-123", properties, cohortProperties)
        assertEquals(false, result)
    }

    @Test
    internal fun testCohortMemberFlagEmailNotSet() {
        val flag = createCohortMemberFlag()
        val cohortProperties = createCohortProperties()

        // Negative case: email is not set (fails cohort 2 second condition)
        val properties = mapOf("name" to "Test User")
        try {
            evaluator.matchFeatureFlagProperties(flag, "user-123", properties, cohortProperties)
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, e.reason)
        }
    }

    @Test
    internal fun testCohortMemberFlagYahooUser() {
        val flag = createCohortMemberFlag()
        val cohortProperties = createCohortProperties()

        // Positive case: yahoo user is not hedgebox, not gmail, and has email set
        val properties = mapOf("email" to "user@yahoo.com")
        val result =
            evaluator.matchFeatureFlagProperties(flag, "user-123", properties, cohortProperties)
        assertEquals(true, result)
    }

    @Test
    internal fun testCohortMemberFlagOutlookUser() {
        val flag = createCohortMemberFlag()
        val cohortProperties = createCohortProperties()

        // Positive case: outlook user is not hedgebox, not gmail, and has email set
        val properties = mapOf("email" to "user@outlook.com")
        val result =
            evaluator.matchFeatureFlagProperties(flag, "user-123", properties, cohortProperties)
        assertEquals(true, result)
    }

    private fun matchingMixedProperties(): MutableMap<String, Any?> =
        listOf("exact", "is_not", "icontains", "not_icontains", "regex", "not_regex", "is_set")
            .associateWith<String, Any?> { "example@example.com" }.toMutableMap()

    internal fun createMixedConditionsFlag(): FlagDefinition {
        val json =
            """
            {
              "id": 25,
              "name": "Mixed Conditions",
              "key": "mixed-conditions",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "email",
                        "value": ["example@example.com"],
                        "operator": "exact",
                        "type": "person",
                        "negation": false
                      },
                      {
                        "key": "email",
                        "value": ["not_example@example.com", "also_not_example@example.com"],
                        "operator": "is_not",
                        "type": "person",
                        "negation": false
                      },
                      {
                        "key": "email",
                        "value": "example",
                        "operator": "icontains",
                        "type": "person",
                        "negation": false
                      },
                      {
                        "key": "email",
                        "value": ".net",
                        "operator": "not_icontains",
                        "type": "person",
                        "negation": false
                      },
                      {
                        "key": "email",
                        "value": "\\w+@\\w+\\.\\w+",
                        "operator": "regex",
                        "type": "person",
                        "negation": false
                      },
                      {
                        "key": "email",
                        "value": "@yahoo.com$",
                        "operator": "not_regex",
                        "type": "person",
                        "negation": false
                      },
                      {
                        "key": "email",
                        "value": "is_set",
                        "operator": "is_set",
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
            """.trimIndent()

        // Give each ANDed criterion its own input so a negative case can fail only its target.
        val document = com.google.gson.JsonParser.parseString(json).asJsonObject
        val properties =
            document.getAsJsonObject("filters").getAsJsonArray("groups")[0]
                .asJsonObject.getAsJsonArray("properties")
        properties.forEach { property ->
            property.asJsonObject.addProperty("key", property.asJsonObject["operator"].asString)
        }
        return config.serializer.gson.fromJson(document, FlagDefinition::class.java)
    }

    internal fun createCohortMemberFlag(): FlagDefinition {
        val json =
            """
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
            """.trimIndent()

        return config.serializer.gson.fromJson(json, FlagDefinition::class.java)
    }

    internal fun createCohortProperties(): Map<String, PropertyGroup> {
        val json =
            """
            {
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
            """.trimIndent()

        val type = object : TypeToken<Map<String, PropertyGroup>>() {}.type
        return config.serializer.gson.fromJson(json, type)
    }

    internal fun createMultiVariateFlag(): FlagDefinition {
        val json =
            """
            {
              "id": 1,
              "name": "Multi Variate Flag",
              "key": "multi-variate-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ],
                "multivariate": {
                  "variants": [
                    {
                      "key": "control",
                      "rollout_percentage": 50.0
                    },
                    {
                      "key": "test",
                      "rollout_percentage": 50.0
                    }
                  ]
                }
              },
              "version": 1
            }
            """.trimIndent()

        return config.serializer.gson.fromJson(json, FlagDefinition::class.java)
    }

    // Flag Dependency Tests

    @Test
    internal fun testFlagDependencyMissingDependencyChain() {
        val property =
            FlagProperty(
                key = "dependent-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = null,
            )

        val flagsByKey = emptyMap<String, FlagDefinition>()
        val evaluationCache = mutableMapOf<String, Any?>()

        try {
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("missing required 'dependency_chain' field") ?: false)
        }
    }

    @Test
    internal fun testFlagDependencyCircularDependency() {
        val property =
            FlagProperty(
                key = "dependent-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = emptyList(),
            )

        val flagsByKey = emptyMap<String, FlagDefinition>()
        val evaluationCache = mutableMapOf<String, Any?>()

        try {
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("Circular dependency") ?: false)
        }
    }

    @Test
    internal fun testFlagDependencyMissingFlag() {
        val property =
            FlagProperty(
                key = "dependent-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("missing-flag"),
            )

        val flagsByKey = emptyMap<String, FlagDefinition>()
        val evaluationCache = mutableMapOf<String, Any?>()

        try {
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("flag not found in local flags") ?: false)
        }
    }

    @Test
    internal fun testFlagDependencyInactiveFlag() {
        val inactiveFlagJson =
            """
            {
              "id": 1,
              "name": "Inactive Flag",
              "key": "inactive-flag",
              "active": false,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val inactiveFlag = config.serializer.gson.fromJson(inactiveFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "inactive-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("inactive-flag"),
            )

        val flagsByKey = mapOf("inactive-flag" to inactiveFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertFalse(result)
        assertEquals(false, evaluationCache["inactive-flag"])
    }

    @Test
    internal fun testFlagDependencySimpleMatch() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "dependency-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("dependency-flag"),
            )

        val flagsByKey = mapOf("dependency-flag" to dependencyFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertTrue(result)
        assertEquals(true, evaluationCache["dependency-flag"])
    }

    @Test
    internal fun testFlagDependencyWithFalseValue() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 0
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "dependency-flag",
                propertyValue = false,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("dependency-flag"),
            )

        val flagsByKey = mapOf("dependency-flag" to dependencyFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        // When dependency evaluates to false and we expect false, the check should succeed
        assertTrue(result)
        assertEquals(false, evaluationCache["dependency-flag"])
    }

    @Test
    internal fun testFlagDependencyVariantMatch() {
        val multivariateFlagJson =
            """
            {
              "id": 1,
              "name": "Multivariate Flag",
              "key": "multivariate-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ],
                "multivariate": {
                  "variants": [
                    {
                      "key": "control",
                      "rollout_percentage": 100.0
                    }
                  ]
                }
              },
              "version": 1
            }
            """.trimIndent()

        val multivariateFlag = config.serializer.gson.fromJson(multivariateFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "multivariate-flag",
                propertyValue = "control",
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("multivariate-flag"),
            )

        val flagsByKey = mapOf("multivariate-flag" to multivariateFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertTrue(result)
        assertEquals("control", evaluationCache["multivariate-flag"])
    }

    @Test
    internal fun testFlagDependencyVariantMismatch() {
        val multivariateFlagJson =
            """
            {
              "id": 1,
              "name": "Multivariate Flag",
              "key": "multivariate-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ],
                "multivariate": {
                  "variants": [
                    {
                      "key": "control",
                      "rollout_percentage": 100.0
                    }
                  ]
                }
              },
              "version": 1
            }
            """.trimIndent()

        val multivariateFlag = config.serializer.gson.fromJson(multivariateFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "multivariate-flag",
                propertyValue = "test",
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("multivariate-flag"),
            )

        val flagsByKey = mapOf("multivariate-flag" to multivariateFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertFalse(result)
    }

    @Test
    internal fun testFlagDependencyVariantMatchesBoolean() {
        val multivariateFlagJson =
            """
            {
              "id": 1,
              "name": "Multivariate Flag",
              "key": "multivariate-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ],
                "multivariate": {
                  "variants": [
                    {
                      "key": "control",
                      "rollout_percentage": 100.0
                    }
                  ]
                }
              },
              "version": 1
            }
            """.trimIndent()

        val multivariateFlag = config.serializer.gson.fromJson(multivariateFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "multivariate-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("multivariate-flag"),
            )

        val flagsByKey = mapOf("multivariate-flag" to multivariateFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertTrue(result)
    }

    @Test
    internal fun testFlagDependencyChainedDependencies() {
        val flag1Json =
            """
            {
              "id": 1,
              "name": "Flag 1",
              "key": "flag-1",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flag2Json =
            """
            {
              "id": 2,
              "name": "Flag 2",
              "key": "flag-2",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flag1 = config.serializer.gson.fromJson(flag1Json, FlagDefinition::class.java)
        val flag2 = config.serializer.gson.fromJson(flag2Json, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "flag-2",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("flag-1", "flag-2"),
            )

        val flagsByKey = mapOf("flag-1" to flag1, "flag-2" to flag2)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertTrue(result)
        // Only the referenced flag is evaluated; flag-2 doesn't depend on flag-1 itself.
        assertFalse(evaluationCache.containsKey("flag-1"))
        assertEquals(true, evaluationCache["flag-2"])
    }

    @Test
    internal fun testFlagDependencyComparesOnlyTheReferencedFlag() {
        val flag1Json =
            """
            {
              "id": 1,
              "name": "Flag 1",
              "key": "flag-1",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 0
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flag2Json =
            """
            {
              "id": 2,
              "name": "Flag 2",
              "key": "flag-2",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flag1 = config.serializer.gson.fromJson(flag1Json, FlagDefinition::class.java)
        val flag2 = config.serializer.gson.fromJson(flag2Json, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "flag-2",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("flag-1", "flag-2"),
            )

        val flagsByKey = mapOf("flag-1" to flag1, "flag-2" to flag2)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        // Like the flags service, flag-1 being off doesn't decide a dependency on flag-2.
        assertTrue(result)
        assertFalse(evaluationCache.containsKey("flag-1"))
    }

    @Test
    internal fun testFlagDependencyNoExpectedValue() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "dependency-flag",
                propertyValue = null,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("dependency-flag"),
            )

        val flagsByKey = mapOf("dependency-flag" to dependencyFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )

        assertTrue(result)
        assertEquals(true, evaluationCache["dependency-flag"])
    }

    @Test
    internal fun testFlagDependencyInvalidOperator() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "dependency-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.EXACT,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("dependency-flag"),
            )

        val flagsByKey = mapOf("dependency-flag" to dependencyFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        try {
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                emptyMap(),
                emptyMap(),
            )
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("invalid operator") ?: false)
        }
    }

    @Test
    internal fun testFlagDependencyWithPropertyConditions() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "email",
                        "value": "test@example.com",
                        "operator": "exact",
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
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)

        val property =
            FlagProperty(
                key = "dependency-flag",
                propertyValue = true,
                propertyOperator = PropertyOperator.FLAG_EVALUATES_TO,
                type = PropertyType.FLAG,
                negation = false,
                dependencyChain = listOf("dependency-flag"),
            )

        val flagsByKey = mapOf("dependency-flag" to dependencyFlag)
        val evaluationCache = mutableMapOf<String, Any?>()
        val properties = mapOf("email" to "test@example.com")

        val result =
            evaluator.evaluateFlagDependency(
                property,
                flagsByKey,
                evaluationCache,
                "user-123",
                properties,
                emptyMap(),
            )

        assertTrue(result)
        assertEquals(true, evaluationCache["dependency-flag"])
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesWithFlagDependency() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val mainFlagJson =
            """
            {
              "id": 2,
              "name": "Main Flag",
              "key": "main-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "dependency-flag",
                        "value": true,
                        "operator": "flag_evaluates_to",
                        "type": "flag",
                        "negation": false,
                        "dependency_chain": ["dependency-flag"]
                      }
                    ],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)
        val mainFlag = config.serializer.gson.fromJson(mainFlagJson, FlagDefinition::class.java)
        val flagsByKey = mapOf("dependency-flag" to dependencyFlag, "main-flag" to mainFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.matchFeatureFlagProperties(
                mainFlag,
                "user-123",
                emptyMap(),
                emptyMap(),
                flagsByKey,
                evaluationCache,
            )

        assertEquals(true, result)
        assertEquals(true, evaluationCache["dependency-flag"])
    }

    @Test
    internal fun testMatchFeatureFlagPropertiesWithFailedFlagDependency() {
        val dependencyFlagJson =
            """
            {
              "id": 1,
              "name": "Dependency Flag",
              "key": "dependency-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 0
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val mainFlagJson =
            """
            {
              "id": 2,
              "name": "Main Flag",
              "key": "main-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "dependency-flag",
                        "value": true,
                        "operator": "flag_evaluates_to",
                        "type": "flag",
                        "negation": false,
                        "dependency_chain": ["dependency-flag"]
                      }
                    ],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependencyFlag = config.serializer.gson.fromJson(dependencyFlagJson, FlagDefinition::class.java)
        val mainFlag = config.serializer.gson.fromJson(mainFlagJson, FlagDefinition::class.java)
        val flagsByKey = mapOf("dependency-flag" to dependencyFlag, "main-flag" to mainFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.matchFeatureFlagProperties(
                mainFlag,
                "user-123",
                emptyMap(),
                emptyMap(),
                flagsByKey,
                evaluationCache,
            )

        assertEquals(false, result)
        assertEquals(false, evaluationCache["dependency-flag"])
    }

    @Test
    internal fun testEnsureExperienceContinuityEnabled() {
        val json =
            """
            {
              "id": 1,
              "name": "Experience Continuity Flag",
              "key": "experience-continuity-flag",
              "active": true,
              "ensure_experience_continuity": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

        try {
            evaluator.matchFeatureFlagProperties(flag, "user-123", emptyMap())
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("experience continuity enabled") ?: false)
            assertTrue(e.message?.contains("experience-continuity-flag") ?: false)
        }
    }

    @Test
    internal fun testEnsureExperienceContinuityDisabled() {
        // Test with ensure_experience_continuity explicitly set to false
        val jsonExplicitFalse =
            """
            {
              "id": 1,
              "name": "Normal Flag",
              "key": "normal-flag",
              "active": true,
              "ensure_experience_continuity": false,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flagExplicitFalse = config.serializer.gson.fromJson(jsonExplicitFalse, FlagDefinition::class.java)
        val resultExplicitFalse = evaluator.matchFeatureFlagProperties(flagExplicitFalse, "user-123", emptyMap())
        assertEquals(true, resultExplicitFalse)

        // Test with ensure_experience_continuity absent (should default to false)
        val jsonAbsent =
            """
            {
              "id": 2,
              "name": "Legacy Flag",
              "key": "legacy-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val flagAbsent = config.serializer.gson.fromJson(jsonAbsent, FlagDefinition::class.java)
        val resultAbsent = evaluator.matchFeatureFlagProperties(flagAbsent, "user-456", emptyMap())
        assertEquals(true, resultAbsent)
    }

    // Semver Operator Tests

    @Test
    internal fun testSemverEq() {
        // Exact match cases
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))

        // v-prefix handling
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "v1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "V1.2.3")))

        // Pre-release suffix stripping
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3-alpha")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3+build123")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3-beta.1+build")))

        // Whitespace handling
        assertTrue(evaluator.matchProperty(property, mapOf("version" to " 1.2.3 ")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "  v1.2.3  ")))
    }

    @Test
    internal fun testSemverNeq() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_NEQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))
    }

    @Test
    internal fun testSemverGt() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_GT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.1.9")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.9.9")))
    }

    @Test
    internal fun testSemverGte() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_GTE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.1.9")))
    }

    @Test
    internal fun testSemverLt() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_LT,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.1.9")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.9.9")))
    }

    @Test
    internal fun testSemverLte() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_LTE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.9.9")))
    }

    @Test
    internal fun testSemverTilde() {
        // ~1.2.3 means >=1.2.3 and <1.3.0
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_TILDE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // Lower boundary (inclusive)
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.99")))

        // Upper boundary (exclusive)
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.3.1")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))

        // Below range
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.1.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.9.9")))
    }

    @Test
    internal fun testSemverTildeWithZeroMinor() {
        // ~1.0.0 means >=1.0.0 and <1.1.0
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.0.0",
                propertyOperator = PropertyOperator.SEMVER_TILDE,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.0.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.0.5")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.1.0")))
    }

    @Test
    internal fun testSemverCaretMajorGreaterThanZero() {
        // ^1.2.3 means >=1.2.3 <2.0.0 (when major > 0)
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_CARET,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // Lower boundary (inclusive)
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.99.99")))

        // Upper boundary (exclusive)
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.1")))

        // Below range
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.2.2")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.1.0")))
    }

    @Test
    internal fun testSemverCaretMajorZeroMinorGreaterThanZero() {
        // ^0.2.3 means >=0.2.3 <0.3.0 (when major=0, minor>0)
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "0.2.3",
                propertyOperator = PropertyOperator.SEMVER_CARET,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // In range
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.2.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.2.99")))

        // Upper boundary (exclusive)
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.3.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.0.0")))

        // Below range
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.2.2")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.1.0")))
    }

    @Test
    internal fun testSemverCaretMajorAndMinorZero() {
        // ^0.0.3 means >=0.0.3 <0.0.4 (when major=0, minor=0)
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "0.0.3",
                propertyOperator = PropertyOperator.SEMVER_CARET,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // Only exact match (within the patch increment)
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.0.3")))

        // Upper boundary (exclusive)
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.0.4")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.1.0")))

        // Below range
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.0.2")))
    }

    @Test
    internal fun testSemverWildcardMajorOnly() {
        // 1.* means >=1.0.0 <2.0.0
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.*",
                propertyOperator = PropertyOperator.SEMVER_WILDCARD,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // In range
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.0.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.5.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.99.99")))

        // Upper boundary (exclusive)
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))

        // Below range
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "0.9.9")))
    }

    @Test
    internal fun testSemverWildcardMajorAndMinor() {
        // 1.2.* means >=1.2.0 <1.3.0
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.*",
                propertyOperator = PropertyOperator.SEMVER_WILDCARD,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // In range
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.5")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.99")))

        // Upper boundary (exclusive)
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.3.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))

        // Below range
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "1.1.9")))
    }

    @Test
    internal fun testSemverPartialVersions() {
        // "1.2" should be parsed as "1.2.0"
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.0",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.0")))

        // "1" should be parsed as "1.0.0"
        val propertySingle =
            FlagProperty(
                key = "version",
                propertyValue = "1.0.0",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(propertySingle, mapOf("version" to "1")))
        assertTrue(evaluator.matchProperty(propertySingle, mapOf("version" to "1.0")))
        assertTrue(evaluator.matchProperty(propertySingle, mapOf("version" to "1.0.0")))
    }

    @Test
    internal fun testSemverFourPartVersions() {
        // "1.2.3.4" should be parsed as "1.2.3" (extra parts ignored)
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3.4")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3.99")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3.0.0.0")))
    }

    @Test
    internal fun testSemverLeadingZerosRejected() {
        // Semver 2.0.0 §2: numeric identifiers MUST NOT include leading zeros.
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        val invalidOverrides =
            listOf("01.2.3", "1.02.3", "1.2.03", "1.07.3", "001.2.3", "01.02.03", "001.002.003")
        for (override in invalidOverrides) {
            try {
                evaluator.matchProperty(property, mapOf("version" to override))
                assertTrue("Expected InconclusiveMatchException for '$override'", false)
            } catch (e: InconclusiveMatchException) {
                assertTrue(e.message?.contains("not a valid semver") ?: false)
            }
        }
    }

    @Test
    internal fun testSemverLiteralZeroComponentsAllowed() {
        // A single "0" is a valid numeric identifier; only multi-digit leading zeros are rejected.
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "0.1.0",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "0.1.0")))

        val zeroZeroZero =
            FlagProperty(
                key = "version",
                propertyValue = "0.0.0",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(zeroZeroZero, mapOf("version" to "0.0.0")))

        val oneZeroZero =
            FlagProperty(
                key = "version",
                propertyValue = "1.0.0",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )
        assertTrue(evaluator.matchProperty(oneZeroZero, mapOf("version" to "1.0.0")))
    }

    @Test
    internal fun testSemverLeadingZerosRejectedAcrossOperators() {
        // Leading zeros must be rejected in flag condition values as well as override values,
        // and for every semver operator (gt, caret, tilde, wildcard).
        val operatorsWithFlagValue =
            listOf(
                PropertyOperator.SEMVER_GT to "1.07.0",
                PropertyOperator.SEMVER_CARET to "01.2.3",
                PropertyOperator.SEMVER_TILDE to "1.02.3",
                PropertyOperator.SEMVER_WILDCARD to "01.*",
            )

        for ((op, badConditionValue) in operatorsWithFlagValue) {
            val property =
                FlagProperty(
                    key = "version",
                    propertyValue = badConditionValue,
                    propertyOperator = op,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            try {
                evaluator.matchProperty(property, mapOf("version" to "1.2.3"))
                assertTrue("Expected InconclusiveMatchException for operator $op with '$badConditionValue'", false)
            } catch (e: InconclusiveMatchException) {
                assertTrue(e.message?.contains("not a valid semver") ?: false)
            }
        }

        // Override values with leading zeros must also be rejected across operators.
        val operatorsWithGoodConditionValue =
            listOf(
                PropertyOperator.SEMVER_GT to "1.0.0",
                PropertyOperator.SEMVER_CARET to "1.2.3",
                PropertyOperator.SEMVER_TILDE to "1.2.3",
                PropertyOperator.SEMVER_WILDCARD to "1.*",
            )

        for ((op, conditionValue) in operatorsWithGoodConditionValue) {
            val property =
                FlagProperty(
                    key = "version",
                    propertyValue = conditionValue,
                    propertyOperator = op,
                    type = PropertyType.PERSON,
                    negation = false,
                    dependencyChain = null,
                )
            try {
                evaluator.matchProperty(property, mapOf("version" to "1.07.3"))
                assertTrue("Expected InconclusiveMatchException for operator $op with override '1.07.3'", false)
            } catch (e: InconclusiveMatchException) {
                assertTrue(e.message?.contains("not a valid semver") ?: false)
            }
        }
    }

    @Test
    internal fun testSemverInvalidEmptyString() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        try {
            evaluator.matchProperty(property, mapOf("version" to ""))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("not a valid semver") ?: false)
        }
    }

    @Test
    internal fun testSemverInvalidLeadingDot() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        try {
            evaluator.matchProperty(property, mapOf("version" to ".1.2.3"))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("not a valid semver") ?: false)
        }
    }

    @Test
    internal fun testSemverInvalidNonNumeric() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        try {
            evaluator.matchProperty(property, mapOf("version" to "abc"))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("not a valid semver") ?: false)
        }

        try {
            evaluator.matchProperty(property, mapOf("version" to "1.x.3"))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("not a valid semver") ?: false)
        }
    }

    @Test
    internal fun testSemverInvalidConditionValue() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "invalid",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        try {
            evaluator.matchProperty(property, mapOf("version" to "1.2.3"))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("not a valid semver") ?: false)
        }
    }

    @Test
    internal fun testSemverMissingPropertyKey() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        try {
            evaluator.matchProperty(property, mapOf("other_key" to "1.2.3"))
            assertTrue("Should have thrown InconclusiveMatchException", false)
        } catch (e: InconclusiveMatchException) {
            assertTrue(e.message?.contains("without a given property value") ?: false)
        }
    }

    @Test
    internal fun testSemverNullPropertyValue() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        // Null values return false before reaching operator logic
        assertFalse(evaluator.matchProperty(property, mapOf("version" to null)))
    }

    @Test
    internal fun testSemverWithVPrefixInCondition() {
        // Condition value with v prefix should work
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "v1.2.3",
                propertyOperator = PropertyOperator.SEMVER_EQ,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.2.3")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "v1.2.3")))
    }

    @Test
    internal fun testSemverWildcardWithVPrefix() {
        val property =
            FlagProperty(
                key = "version",
                propertyValue = "v1.*",
                propertyOperator = PropertyOperator.SEMVER_WILDCARD,
                type = PropertyType.PERSON,
                negation = false,
                dependencyChain = null,
            )

        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.0.0")))
        assertTrue(evaluator.matchProperty(property, mapOf("version" to "1.5.0")))
        assertFalse(evaluator.matchProperty(property, mapOf("version" to "2.0.0")))
    }

    @Test
    internal fun testSemverInFeatureFlag() {
        // Test semver operator in a full flag evaluation
        val json =
            """
            {
              "id": 1,
              "name": "Semver Flag",
              "key": "semver-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "app_version",
                        "value": "2.0.0",
                        "operator": "semver_gte",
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
            """.trimIndent()

        val flag = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

        // User with version >= 2.0.0 should match
        val propsMatch = mapOf("app_version" to "2.1.0")
        val resultMatch = evaluator.matchFeatureFlagProperties(flag, "user-123", propsMatch)
        assertEquals(true, resultMatch)

        // User with version < 2.0.0 should not match
        val propsNoMatch = mapOf("app_version" to "1.9.9")
        val resultNoMatch = evaluator.matchFeatureFlagProperties(flag, "user-123", propsNoMatch)
        assertEquals(false, resultNoMatch)
    }

    @Test
    internal fun testBooleanFlagDependencyMatchesFalse() {
        // Regression test for bug: Boolean flag should match false expectation
        // This reproduces the scenario where:
        // - base-flag has 0% rollout (evaluates to false)
        // - dependent-flag checks if base-flag evaluates to false
        // - Expected: dependent-flag should be true (condition matches)

        val baseFlagJson =
            """
            {
              "id": 1,
              "name": "Base Flag",
              "key": "base-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "rollout_percentage": 0
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val dependentFlagJson =
            """
            {
              "id": 2,
              "name": "Dependent Flag",
              "key": "dependent-flag",
              "active": true,
              "filters": {
                "groups": [
                  {
                    "properties": [
                      {
                        "key": "base-flag",
                        "value": false,
                        "operator": "flag_evaluates_to",
                        "type": "flag",
                        "dependency_chain": ["base-flag"]
                      }
                    ],
                    "rollout_percentage": 100
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()

        val baseFlag = config.serializer.gson.fromJson(baseFlagJson, FlagDefinition::class.java)
        val dependentFlag = config.serializer.gson.fromJson(dependentFlagJson, FlagDefinition::class.java)
        val flagsByKey = mapOf("base-flag" to baseFlag, "dependent-flag" to dependentFlag)
        val evaluationCache = mutableMapOf<String, Any?>()

        val result =
            evaluator.matchFeatureFlagProperties(
                dependentFlag,
                "user-123",
                emptyMap(),
                emptyMap(),
                flagsByKey,
                evaluationCache,
            )

        assertEquals(true, result)
        assertEquals(false, evaluationCache["base-flag"])
    }

    private fun reasonFlag(
        key: String,
        groups: String,
        continuity: Boolean = false,
    ): FlagDefinition =
        config.serializer.gson.fromJson(
            """{"id": 1, "name": "$key", "key": "$key", "active": true, "ensure_experience_continuity": $continuity,
                "filters": {"groups": [$groups]}, "version": 1}""",
            FlagDefinition::class.java,
        )

    private fun reasonCondition(vararg properties: String): String =
        """{"properties": [${properties.joinToString(",")}], "rollout_percentage": 100}"""

    private fun reasonDependency(vararg chain: String): String =
        """{"key": "${chain.lastOrNull() ?: "x"}", "value": true, "operator": "flag_evaluates_to", "type": "flag",
            "dependency_chain": [${chain.joinToString(",") { "\"$it\"" }}]}"""

    private fun personFilter(
        key: String,
        operator: String,
        value: String,
    ): String = """{"key": "$key", "value": $value, "operator": "$operator", "type": "person"}"""

    private val staticCohortFilter = """{"key": "id", "value": 99, "operator": "in", "type": "cohort"}"""

    @Test
    internal fun testInconclusiveReasonSeparatesDefinitionFromCallerValues() {
        data class Row(
            val name: String,
            val groups: String,
            val properties: Map<String, Any?>,
            val reason: PostHogUnresolvedFlagReason,
            val otherFlags: List<FlagDefinition> = emptyList(),
            val cohorts: Map<String, PropertyGroup> = emptyMap(),
        )

        val unknownOperatorLeaf = personFilter("plan", "some_future_operator", "\"pro\"")
        val missingEmailLeaf = personFilter("email", "exact", "\"a@acme.com\"")
        val cohortFilter = """{"key": "id", "value": 5, "operator": "in", "type": "cohort"}"""
        val flatCohort =
            mapOf(
                "5" to
                    config.serializer.gson.fromJson(
                        """{"type": "OR", "values": [$unknownOperatorLeaf, $missingEmailLeaf]}""",
                        PropertyGroup::class.java,
                    ),
            )
        val nestedCohort =
            mapOf(
                "5" to
                    config.serializer.gson.fromJson(
                        """{"type": "OR", "values": [{"type": "OR", "values": [$unknownOperatorLeaf]},
                            {"type": "OR", "values": [$missingEmailLeaf]}]}""",
                        PropertyGroup::class.java,
                    ),
            )
        val continuityFlag = reasonFlag("continuity-dep", reasonCondition(), continuity = true)
        val contextFlag = reasonFlag("context-dep", reasonCondition(personFilter("plan", "exact", "\"pro\"")))
        val rows =
            listOf(
                Row(
                    "caller float",
                    reasonCondition(personFilter("n", "exact", "\"1\"")),
                    mapOf("n" to 1.5),
                    PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                ),
                Row(
                    "definition float",
                    reasonCondition(personFilter("n", "exact", "1.5")),
                    mapOf("n" to "x"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "caller and definition float",
                    reasonCondition(personFilter("n", "exact", "[1.5]")),
                    mapOf("n" to 2.5),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "caller date",
                    reasonCondition(personFilter("d", "is_date_before", "\"2024-01-01\"")),
                    mapOf("d" to "not-a-date"),
                    PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                ),
                Row(
                    "definition date",
                    reasonCondition(personFilter("d", "is_date_before", "\"not-a-date\"")),
                    mapOf("d" to "2024-01-01"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "caller semver",
                    reasonCondition(personFilter("v", "semver_gt", "\"1.2.3\"")),
                    mapOf("v" to "abc"),
                    PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                ),
                Row(
                    "definition semver",
                    reasonCondition(personFilter("v", "semver_gt", "\"abc\"")),
                    mapOf("v" to "1.2.3"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "caller and definition semver",
                    reasonCondition(personFilter("v", "semver_gt", "\"abc\"")),
                    mapOf("v" to "xyz"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "caller and definition wildcard",
                    reasonCondition(personFilter("v", "semver_wildcard", "\"1x.*\"")),
                    mapOf("v" to "xyz"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "caller tilde",
                    reasonCondition(personFilter("v", "semver_tilde", "\"1.2.3\"")),
                    mapOf("v" to "xyz"),
                    PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                ),
                Row(
                    "unknown operator and missing property",
                    reasonCondition(personFilter("plan", "some_future_operator", "\"pro\"")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "malformed date filter and missing property",
                    reasonCondition(personFilter("d", "is_date_after", "\"not-a-date\"")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "malformed number filter",
                    reasonCondition(personFilter("n", "gt", "\"9px\"")),
                    mapOf("n" to 10),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "regex syntax local evaluation does not support",
                    reasonCondition(personFilter("email", "regex", "\"\\\\bacme\"")),
                    mapOf("email" to "a@acme.com"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "negated invalid regex",
                    reasonCondition("""{"key": "email", "value": "(", "operator": "regex", "type": "person", "negation": true}"""),
                    mapOf("email" to "a@acme.com"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "regex on a non-ASCII value",
                    reasonCondition(personFilter("name", "regex", "\"^a\"")),
                    mapOf("name" to "année"),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "unloaded dependency",
                    reasonCondition(reasonDependency("gone")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "circular dependency",
                    reasonCondition(reasonDependency()),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "dependency with experience continuity",
                    reasonCondition(reasonDependency("continuity-dep")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                    listOf(continuityFlag),
                ),
                Row(
                    "dependency that needs context",
                    reasonCondition(reasonDependency("context-dep")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                    listOf(contextFlag),
                ),
                Row(
                    "inconclusive dependency before an unloaded one in the chain",
                    reasonCondition(reasonDependency("continuity-dep", "gone")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    listOf(continuityFlag),
                ),
                Row(
                    "missing property before an unresolved dependency",
                    reasonCondition(personFilter("plan", "exact", "\"pro\""), reasonDependency("continuity-dep")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                    listOf(continuityFlag),
                ),
                Row(
                    "missing property in one condition, static cohort in the next",
                    reasonCondition(personFilter("plan", "exact", "\"pro\"")) + "," + reasonCondition(staticCohortFilter),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "missing property and static cohort in one condition",
                    reasonCondition(personFilter("plan", "exact", "\"pro\""), staticCohortFilter),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "static cohort in one condition, missing property in the next",
                    reasonCondition(staticCohortFilter) + "," + reasonCondition(personFilter("plan", "exact", "\"pro\"")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                ),
                Row(
                    "unresolved dependency referenced by two conditions",
                    reasonCondition(reasonDependency("continuity-dep")) + "," + reasonCondition(reasonDependency("continuity-dep")),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                    listOf(continuityFlag),
                ),
                Row(
                    "dependency with an invalid operator on an unresolved flag",
                    reasonCondition(
                        """{"key": "continuity-dep", "value": true, "operator": "exact", "type": "flag",
                            "dependency_chain": ["continuity-dep"]}""",
                    ),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    listOf(continuityFlag),
                ),
                Row(
                    "cohort with an unknown operator leaf before a missing property leaf",
                    reasonCondition(cohortFilter),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    cohorts = flatCohort,
                ),
                Row(
                    "cohort with an unknown operator group before a missing property group",
                    reasonCondition(cohortFilter),
                    emptyMap(),
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    cohorts = nestedCohort,
                ),
            )
        for (row in rows) {
            val flag = reasonFlag("f", row.groups)
            val flagsByKey = (row.otherFlags + flag).associateBy { it.key }
            val error =
                kotlin.test.assertFailsWith<InconclusiveMatchException>(row.name) {
                    evaluator.matchFeatureFlagProperties(flag, "user-123", row.properties, row.cohorts, flagsByKey, mutableMapOf())
                }
            assertEquals(row.name, row.reason, error.reason)
        }

        val continuityError =
            kotlin.test.assertFailsWith<InconclusiveMatchException> {
                evaluator.matchFeatureFlagProperties(continuityFlag, "user-123", emptyMap())
            }
        assertEquals(PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY, continuityError.reason)
    }

    @Test
    internal fun testPickUnresolvedReasonFollowsSpecPrecedence() {
        val precedence =
            listOf(
                PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY,
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                PostHogUnresolvedFlagReason.MISSING_CONTEXT,
            )
        for ((i, first) in precedence.withIndex()) {
            assertEquals(first, pickUnresolvedReason(null, first))
            for ((j, second) in precedence.withIndex()) {
                val expected = precedence[minOf(i, j)]
                assertEquals("$first then $second", expected, pickUnresolvedReason(first, second))
            }
        }
    }

    @Test
    internal fun testConditionWithAnUncheckableFilterAndAFailingFilterDoesNotMatch() {
        val planIsFree = personFilter("plan", "exact", "\"free\"")
        val missingEmail = personFilter("email", "icontains", "\"@acme.com\"")
        val unknownOperator = personFilter("plan", "some_future_operator", "\"pro\"")
        val properties = mapOf("plan" to "pro")
        for (uncheckable in listOf(missingEmail, staticCohortFilter, unknownOperator, reasonDependency("gone"))) {
            for (filters in listOf(arrayOf(uncheckable, planIsFree), arrayOf(planIsFree, uncheckable))) {
                val flag = reasonFlag("f", reasonCondition(*filters))
                assertEquals(
                    filters.joinToString(),
                    false,
                    evaluator.matchFeatureFlagProperties(flag, "user-123", properties, emptyMap(), mapOf("f" to flag), mutableMapOf()),
                )
            }
        }
    }

    @Test
    internal fun testConditionWithAnUncheckableFilterLetsALaterConditionMatch() {
        val missingEmail = personFilter("email", "icontains", "\"@acme.com\"")
        val planIsPro = personFilter("plan", "exact", "\"pro\"")
        for (uncheckable in listOf(missingEmail, staticCohortFilter)) {
            val flag = reasonFlag("f", reasonCondition(uncheckable, planIsPro) + "," + reasonCondition(planIsPro))
            assertEquals(
                uncheckable,
                true,
                evaluator.matchFeatureFlagProperties(
                    flag,
                    "user-123",
                    mapOf("plan" to "pro"),
                    emptyMap(),
                    mapOf("f" to flag),
                    mutableMapOf(),
                ),
            )
        }
    }

    @Test
    internal fun testUnexpectedErrorAfterAnUncheckableFilterLetsALaterConditionMatch() {
        val missingEmail = personFilter("email", "icontains", "\"@acme.com\"")
        val planRegex = personFilter("plan", "regex", "\"^pro\"")
        val unprintable =
            object {
                override fun toString(): String = throw IllegalStateException("unprintable")
            }
        val properties = mapOf("plan" to unprintable)
        val catchAll = reasonCondition()

        val afterUncheckable = reasonFlag("f", reasonCondition(missingEmail, planRegex) + "," + catchAll)
        assertEquals(
            true,
            evaluator.matchFeatureFlagProperties(
                afterUncheckable,
                "user-123",
                properties,
                emptyMap(),
                mapOf("f" to afterUncheckable),
                mutableMapOf(),
            ),
        )

        val beforeUncheckable = reasonFlag("f", reasonCondition(planRegex, missingEmail) + "," + catchAll)
        kotlin.test.assertFailsWith<IllegalStateException> {
            evaluator.matchFeatureFlagProperties(
                beforeUncheckable,
                "user-123",
                properties,
                emptyMap(),
                mapOf("f" to beforeUncheckable),
                mutableMapOf(),
            )
        }
    }

    @Test
    internal fun testInactiveDependencyWithExperienceContinuityResolvesToFalse() {
        val dependency =
            config.serializer.gson.fromJson(
                """{"id": 1, "name": "dep", "key": "dep", "active": false, "ensure_experience_continuity": true, "version": 1,
                    "filters": {"groups": [${reasonCondition()}]}}""",
                FlagDefinition::class.java,
            )
        val flag = reasonFlag("f", reasonCondition(reasonDependency("dep")))

        assertEquals(
            false,
            evaluator.matchFeatureFlagProperties(
                flag,
                "user-123",
                emptyMap(),
                emptyMap(),
                mapOf("dep" to dependency, "f" to flag),
                mutableMapOf(),
            ),
        )
    }

    @Test
    internal fun testDefinitionUnresolvedReason() {
        val cohorts =
            mapOf(
                "1" to
                    config.serializer.gson.fromJson(
                        """{"type": "AND", "values": [{"type": "AND", "values": [
                            {"key": "plan", "value": "pro", "operator": "some_future_operator", "type": "person"}]}]}""",
                        PropertyGroup::class.java,
                    ),
                "2" to
                    config.serializer.gson.fromJson(
                        """{"type": "OR", "values": [{"key": "plan", "value": "pro", "operator": "exact", "type": "person"}]}""",
                        PropertyGroup::class.java,
                    ),
            )
        val dependency = reasonFlag("dependency", reasonCondition(), continuity = true)
        val unknownGroupType =
            config.serializer.gson.fromJson(
                """{"id": 1, "name": "g", "key": "g", "active": true, "version": 1,
                    "filters": {"aggregation_group_type_index": 7, "groups": [${reasonCondition()}]}}""",
                FlagDefinition::class.java,
            )
        val inactive =
            config.serializer.gson.fromJson(
                """{"id": 1, "name": "i", "key": "i", "active": false, "ensure_experience_continuity": true, "version": 1,
                    "filters": {"groups": [${reasonCondition(staticCohortFilter)}]}}""",
                FlagDefinition::class.java,
            )
        val rows =
            listOf(
                reasonFlag("f", reasonCondition(), continuity = true) to PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY,
                reasonFlag("f", reasonCondition(staticCohortFilter)) to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag("f", reasonCondition(personFilter("plan", "some_future_operator", "\"pro\""))) to
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag("f", reasonCondition(personFilter("v", "semver_caret", "\"x.y\""))) to
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag("f", reasonCondition(personFilter("n", "lt", "\"ten\""))) to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag("f", reasonCondition(reasonDependency("gone"))) to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag("f", reasonCondition(reasonDependency())) to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag(
                    "f",
                    reasonCondition(
                        """{"key": "dependency", "value": true, "operator": "exact", "type": "flag", "dependency_chain": ["dependency"]}""",
                    ),
                ) to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                reasonFlag("f", reasonCondition("""{"key": "id", "value": 1, "operator": "in", "type": "cohort"}""")) to
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                unknownGroupType to PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                inactive to null,
                reasonFlag("f", reasonCondition()) to null,
                reasonFlag("f", reasonCondition(personFilter("plan", "exact", "\"pro\""))) to null,
                reasonFlag("f", reasonCondition("""{"key": "id", "value": 2, "operator": "in", "type": "cohort"}""")) to null,
                reasonFlag("f", reasonCondition(reasonDependency("dependency"))) to null,
                reasonFlag("f", reasonCondition(personFilter("email", "regex", "\"(\""))) to null,
            )
        for ((index, row) in rows.withIndex()) {
            val (flag, reason) = row
            assertEquals(
                "row $index",
                reason,
                evaluator.definitionUnresolvedReason(flag, mapOf("dependency" to dependency, flag.key to flag), emptyMap(), cohorts),
            )
        }
    }

    private fun knownAbsentProperty(
        operator: String,
        valueJson: String?,
        negation: Boolean = false,
    ): FlagProperty =
        config.serializer.gson.fromJson(
            """{"key":"plan","type":"person","operator":"$operator","negation":$negation""" +
                (valueJson?.let { ""","value":$it""" } ?: "") + "}",
            FlagProperty::class.java,
        )

    @Test
    internal fun testKnownAbsentKeyResolvesEveryOperatorWithoutFallback() {
        val expected =
            linkedMapOf(
                "is_not_set" to (null to true),
                "is_set" to (null to false),
                "exact" to ("\"pro\"" to false),
                "is_not" to ("\"pro\"" to true),
                "icontains" to ("\"pro\"" to false),
                "not_icontains" to ("\"pro\"" to true),
                "starts_with" to ("\"pro\"" to false),
                "not_starts_with" to ("\"pro\"" to true),
                "ends_with" to ("\"pro\"" to false),
                "not_ends_with" to ("\"pro\"" to true),
                "regex" to ("\"^pro\"" to false),
                "not_regex" to ("\"^pro\"" to true),
                "gt" to ("\"10\"" to false),
                "gte" to ("\"10\"" to false),
                "lt" to ("\"10\"" to false),
                "lte" to ("\"10\"" to false),
                "is_date_before" to ("\"2025-01-01T10:00:00Z\"" to false),
                "is_date_after" to ("\"2025-01-01T10:00:00Z\"" to false),
                "semver_eq" to ("\"1.2.3\"" to false),
                "semver_neq" to ("\"1.2.3\"" to false),
                "semver_gt" to ("\"1.2.3\"" to false),
                "semver_tilde" to ("\"1.2.3\"" to false),
                "semver_caret" to ("\"1.2.3\"" to false),
                "semver_wildcard" to ("\"1.2.*\"" to false),
            )
        for ((operator, case) in expected) {
            val property = knownAbsentProperty(operator, case.first)
            for (supplied in listOf(emptyMap(), mapOf("plan" to "pro"), mapOf<String, Any?>("plan" to null))) {
                assertEquals(
                    "$operator with $supplied",
                    case.second,
                    evaluator.matchProperty(property, supplied, knownAbsentKeys = KnownAbsentKeyScope.person(setOf("plan"))),
                )
            }
        }
    }

    @Test
    internal fun testUnlistedOmittedKeyStaysInconclusive() {
        for (operator in listOf("is_not_set", "is_not", "not_icontains")) {
            val error =
                kotlin.test.assertFailsWith<InconclusiveMatchException> {
                    evaluator.matchProperty(
                        knownAbsentProperty(operator, "\"pro\""),
                        emptyMap(),
                        knownAbsentKeys = KnownAbsentKeyScope.person(setOf("region")),
                    )
                }
            assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, error.reason)
        }
    }

    @Test
    internal fun testKnownAbsentKeyKeepsUnsupportedOperatorsAndOmittedValuesInconclusive() {
        for ((operator, value) in listOf(
            "icontains_multi" to "[\"pro\"]",
            "not_icontains_multi" to "[\"pro\"]",
            "not_between" to "[1, 2]",
        )) {
            val error =
                kotlin.test.assertFailsWith<InconclusiveMatchException>(operator) {
                    evaluator.matchProperty(
                        knownAbsentProperty(operator, value),
                        emptyMap(),
                        knownAbsentKeys = KnownAbsentKeyScope.person(setOf("plan")),
                    )
                }
            assertEquals(PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION, error.reason)
        }
        for (value in listOf(null, "null")) {
            val error =
                kotlin.test.assertFailsWith<InconclusiveMatchException>("is_not with $value") {
                    evaluator.matchProperty(
                        knownAbsentProperty("is_not", value),
                        emptyMap(),
                        knownAbsentKeys = KnownAbsentKeyScope.person(setOf("plan")),
                    )
                }
            assertEquals(PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION, error.reason)
        }
    }

    @Test
    internal fun testKnownAbsentKeyDoesNotParseAPresentConditionValue() {
        for ((operator, value, expected) in listOf(
            Triple("gt", "\"9px\"", false),
            Triple("is_date_before", "\"not-a-date\"", false),
            Triple("semver_neq", "\"x.y\"", false),
            Triple("regex", "\"[\"", false),
            Triple("not_regex", "\"[\"", true),
            Triple("not_regex", "\"\\\\p{L}\"", true),
        )) {
            for (negation in listOf(false, true)) {
                assertEquals(
                    "$operator with $value, negation=$negation",
                    expected,
                    evaluator.matchProperty(
                        knownAbsentProperty(operator, value, negation),
                        emptyMap(),
                        knownAbsentKeys = KnownAbsentKeyScope.person(setOf("plan")),
                    ),
                )
            }
        }
    }

    @Test
    internal fun testKnownAbsentCohortLeafAppliesTheTableBeforeNegation() {
        val cohort =
            config.serializer.gson.fromJson(
                """{"type":"AND","values":[{"key":"plan","value":"pro","operator":"exact","type":"person","negation":true}]}""",
                PropertyGroup::class.java,
            )
        val cohortFilter = FlagProperty("id", 1, PropertyOperator.IN, PropertyType.COHORT, false, null)
        assertTrue(
            evaluator.matchCohort(
                cohortFilter,
                mapOf("plan" to "pro"),
                mapOf("1" to cohort),
                null,
                null,
                null,
                KnownAbsentKeyScope.person(setOf("plan")),
            ),
        )
        assertFalse(
            evaluator.matchCohort(cohortFilter, mapOf("plan" to "pro"), mapOf("1" to cohort), null, null, null),
        )
        kotlin.test.assertFailsWith<InconclusiveMatchException> {
            evaluator.matchCohort(cohortFilter, emptyMap(), mapOf("1" to cohort), null, null, null)
        }
    }

    @Test
    internal fun testKnownAbsentCohortLeafChecksOperatorSupportBeforeTheTable() {
        val cohortFilter = FlagProperty("id", 1, PropertyOperator.IN, PropertyType.COHORT, false, null)
        for (negation in listOf(false, true)) {
            val cohort =
                config.serializer.gson.fromJson(
                    """{"type":"AND","values":[""" +
                        """{"key":"plan","value":[1,2],"operator":"not_between","type":"person","negation":$negation}]}""",
                    PropertyGroup::class.java,
                )
            val error =
                kotlin.test.assertFailsWith<InconclusiveMatchException>("negation=$negation") {
                    evaluator.matchCohort(
                        cohortFilter,
                        emptyMap(),
                        mapOf("1" to cohort),
                        null,
                        null,
                        null,
                        KnownAbsentKeyScope.person(setOf("plan")),
                    )
                }
            assertEquals(PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION, error.reason)
        }
    }

    @Test
    internal fun testFlagDependencyReadsTheKnownAbsentKeysOfTheTopLevelContext() {
        val dependency =
            config.serializer.gson.fromJson(
                """
                {"id":1,"name":"dep","key":"dep","active":true,"version":1,"filters":{"groups":[
                  {"properties":[{"key":"plan","type":"person","operator":"is_not_set"}],"rollout_percentage":100}
                ]}}
                """.trimIndent(),
                FlagDefinition::class.java,
            )
        val parent =
            config.serializer.gson.fromJson(
                """
                {"id":2,"name":"parent","key":"parent","active":true,"version":1,"filters":{"groups":[
                  {"properties":[{"key":"dep","type":"flag","operator":"flag_evaluates_to","value":true,"dependency_chain":["dep"]}],
                   "rollout_percentage":100}
                ]}}
                """.trimIndent(),
                FlagDefinition::class.java,
            )
        val flagsByKey = mapOf("dep" to dependency, "parent" to parent)

        fun context(knownAbsent: KnownAbsentPropertyKeys?) =
            FlagEvaluationContext("user-1", null, mapOf("distinct_id" to "user-1"), null, knownAbsent, null)
        assertEquals(
            true,
            evaluator.computeFlag(
                parent,
                context(KnownAbsentPropertyKeys.of(listOf("plan"), null)),
                emptyMap(),
                flagsByKey,
                mutableMapOf(),
            ),
        )
        kotlin.test.assertFailsWith<InconclusiveMatchException> {
            evaluator.computeFlag(parent, context(null), emptyMap(), flagsByKey, mutableMapOf())
        }
    }

    @Test
    internal fun testDeviceBucketedFlagHashesTheContextDeviceIdAndIsInconclusiveWithoutIt() {
        // sha1("device-rollout.<id>"): distinct-1 0.0544, device-1 0.8543, device-3 0.1104
        val flag =
            config.serializer.gson.fromJson(
                """
                {"id":1,"name":"device-rollout","key":"device-rollout","active":true,"version":1,
                 "bucketing_identifier":"device_id",
                 "filters":{"groups":[{"properties":[],"rollout_percentage":50}]}}
                """.trimIndent(),
                FlagDefinition::class.java,
            )
        assertEquals("device_id", flag.bucketingIdentifier)

        fun compute(deviceId: String?) =
            evaluator.computeFlag(
                flag,
                FlagEvaluationContext("distinct-1", null, emptyMap(), null, null, null, deviceId),
                emptyMap(),
                mapOf(flag.key to flag),
                mutableMapOf(),
            )
        assertEquals(false, compute("device-1"))
        assertEquals(true, compute("device-3"))
        val error = kotlin.test.assertFailsWith<InconclusiveMatchException> { compute(null) }
        assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, error.reason)
    }

    @Test
    internal fun testKnownAbsentPropertyKeysKeepPersonMetadataKeysAndDropEmptyLists() {
        val keys =
            KnownAbsentPropertyKeys.of(
                listOf("plan", "plan", "__posthog_person_metadata__created_at"),
                mapOf("organization" to listOf("tier"), "project" to emptyList()),
            )
        assertEquals(setOf("plan", "__posthog_person_metadata__created_at"), keys?.person)
        assertEquals(mapOf("organization" to setOf("tier")), keys?.groups)
        assertEquals(setOf("tier"), keys?.forGroupType("organization"))
        assertEquals(emptySet<String>(), keys?.forGroupType("project"))
        assertEquals(
            setOf("__posthog_person_metadata__created_at"),
            KnownAbsentPropertyKeys.of(listOf("__posthog_person_metadata__created_at"), mapOf("project" to emptyList()))?.person,
        )
        assertEquals(null, KnownAbsentPropertyKeys.of(emptyList(), mapOf("project" to emptyList())))
        assertEquals(null, KnownAbsentPropertyKeys.of(null, null))
    }

    @Test
    internal fun testKnownAbsentPropertyKeysLimitCountsDuplicatesPerList() {
        assertEquals(null, KnownAbsentPropertyKeys.inputError(List(1000) { "plan" }, mapOf("organization" to List(1000) { "tier" })))
        assertNotNull(KnownAbsentPropertyKeys.inputError(List(1001) { "plan" }, null))
        assertNotNull(KnownAbsentPropertyKeys.inputError(null, mapOf("organization" to List(1001) { "tier" })))
    }
}
