package com.posthog.server.internal

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.posthog.PostHogConfig
import com.posthog.internal.FlagConditionGroup
import com.posthog.internal.FlagDefinition
import com.posthog.internal.FlagProperty
import com.posthog.internal.LogicalOperator
import com.posthog.internal.PropertyGroup
import com.posthog.internal.PropertyOperator
import com.posthog.internal.PropertyType
import com.posthog.internal.PropertyValue
import com.posthog.server.PostHogUnresolvedFlagReason
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.regex.PatternSyntaxException

/**
 * Local evaluation engine for feature flags
 */
internal class FlagEvaluator(
    private val config: PostHogConfig,
    private val propertyMatchingVersion: Int? = null,
    // Lowered only by tests, to reach the limit with short chains.
    private val maxDependencyDepth: Int = MAX_DEPENDENCY_DEPTH,
) {
    companion object {
        private const val LONG_SCALE = 0xFFFFFFFFFFFFFFF.toDouble()

        // Same bound as the other server SDKs.
        private const val MAX_DEPENDENCY_DEPTH = 100

        // Same bound as the flags service's MAX_FLAG_DEPENDENCY_EVALUATIONS.
        private const val MAX_DEPENDENCY_EVALUATIONS = 10_000

        // Conservative admission policy, not an estimate of the service's compiler budget.
        private const val MAX_LOCAL_REGEX_REPEAT_BOUND = 1000
        private val NONE_VALUES_ALLOWED_OPERATORS = setOf(PropertyOperator.EXACT, PropertyOperator.IS_NOT)
        private val NUMERIC_OPERATORS = setOf(PropertyOperator.GT, PropertyOperator.GTE, PropertyOperator.LT, PropertyOperator.LTE)
        private val KNOWN_ABSENT_MATCHING_OPERATORS =
            setOf(
                PropertyOperator.IS_NOT_SET,
                PropertyOperator.IS_NOT,
                PropertyOperator.NOT_ICONTAINS,
                PropertyOperator.NOT_STARTS_WITH,
                PropertyOperator.NOT_ENDS_WITH,
                PropertyOperator.NOT_REGEX,
            )
        private val REGEX_DECIMAL = Regex("""[+-]?([0-9]+(\.[0-9]*)?|\.[0-9]+)([eE][+-]?[0-9]+)?""")
        private val JSON = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
        private val REGEX_RELATIVE_DATE = "^-?([0-9]+)([hdwmy])$".toRegex()
        private val REGEX_SEMVER =
            Regex("""^(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:\.\d+)*(?:[-+].*)?$""")

        private val DATE_FORMATTER_WITH_SPACE_TZ =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
        private val DATE_FORMATTER_NO_SPACE_TZ =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ssXXX")
        private val DATE_FORMATTER_NO_TZ = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        private fun unicodeLowercase(input: String): String = input.lowercase()

        private fun asciiCasefold(input: String): String =
            buildString(input.length) {
                input.forEach { character ->
                    append(if (character in 'A'..'Z') character.lowercaseChar() else character)
                }
            }
    }

    /**
     * Keys of the active flags whose top-level property filters all passed [assertFilterSupported]
     * when definitions loaded, so evaluation does not check them again for each absent property.
     * Empty until that check runs, so evaluation checks every filter until then.
     */
    @Volatile
    var flagsWithSupportedFilters: Set<String> = emptySet()

    private data class VariantLookupEntry(
        val key: String,
        val valueMin: Double,
        val valueMax: Double,
    )

    /**
     * Hash function for consistent rollout percentages
     * Given the same distinct_id and key, it'll always return the same float.
     * These floats are uniformly distributed between 0 and 1.
     */
    private fun hash(
        key: String,
        distinctId: String,
        salt: String = "",
    ): Double = sha1Fraction("$key.$distinctId$salt")

    private fun sha1Fraction(hashKey: String): Double {
        val digest = MessageDigest.getInstance("SHA-1")
        val hashBytes = digest.digest(hashKey.toByteArray(Charsets.UTF_8))

        // Take first 15 hex characters (60 bits)
        val hexString = hashBytes.joinToString("") { "%02x".format(it) }
        val hashValue = hexString.substring(0, 15).toLong(16)

        return hashValue / LONG_SCALE
    }

    /**
     * Get the matching variant for a multivariate flag
     */
    fun getMatchingVariant(
        flag: FlagDefinition,
        distinctId: String,
    ): String? {
        val hashValue = hash(flag.key, distinctId, salt = "variant")
        val variants = variantLookupTable(flag)

        for (variant in variants) {
            if (hashValue >= variant.valueMin && hashValue < variant.valueMax) {
                return variant.key
            }
        }
        return null
    }

    /**
     * Build variant lookup table for efficient variant selection. Order of the variants matters,
     * and this implementation mirrors the ordering provided by the local evaluation API.
     */
    private fun variantLookupTable(flag: FlagDefinition): List<VariantLookupEntry> {
        val lookupTable = mutableListOf<VariantLookupEntry>()
        var valueMin = 0.0

        flag.filters.multivariate?.variants?.let { variants ->
            for (variant in variants) {
                val valueMax = valueMin + (variant.rolloutPercentage / 100.0)
                lookupTable.add(
                    VariantLookupEntry(
                        key = variant.key,
                        valueMin = valueMin,
                        valueMax = valueMax,
                    ),
                )
                valueMin = valueMax
            }
        }
        return lookupTable
    }

    /**
     * Match a property condition against property values
     * Only looks for matches where key exists in propertyValues
     */
    fun matchProperty(
        property: FlagProperty,
        propertyValues: Map<String, Any?>,
        knownAbsentKeys: KnownAbsentKeyScope = KnownAbsentKeyScope.NONE,
    ): Boolean = matchProperty(property, propertyValues, inCohort = false, knownAbsentKeys)

    private fun matchProperty(
        property: FlagProperty,
        propertyValues: Map<String, Any?>,
        inCohort: Boolean,
        knownAbsentKeys: KnownAbsentKeyScope,
    ): Boolean =
        try {
            assertPropertyTypeSupported(property)
            if (knownAbsentKeys.isKnownAbsent(property)) {
                matchKnownAbsentProperty(property)
            } else {
                matchPropertyValue(property, propertyValues, inCohort)
            }
        } catch (e: InconclusiveMatchException) {
            // An unusable filter outranks missing context, so check the filter before blaming the call.
            if (e.reason == PostHogUnresolvedFlagReason.MISSING_CONTEXT) {
                assertFilterSupported(property, inCohort)
            }
            throw e
        }

    private fun matchPropertyValue(
        property: FlagProperty,
        propertyValues: Map<String, Any?>,
        inCohort: Boolean,
    ): Boolean {
        val key = property.key
        val propertyOperator = property.propertyOperator ?: PropertyOperator.EXACT
        val propertyValue = property.propertyValue

        // Check if property key exists in values
        if (!propertyValues.containsKey(key)) {
            throw InconclusiveMatchException(
                "Can't match properties without a given property value",
                PostHogUnresolvedFlagReason.MISSING_CONTEXT,
            )
        }

        if (propertyOperator == PropertyOperator.IS_SET || propertyOperator == PropertyOperator.IS_NOT_SET) {
            return propertyOperator == PropertyOperator.IS_SET
        }

        val overrideValue = propertyValues[key]

        if (propertyOperator in NUMERIC_OPERATORS) {
            return compareValues(overrideValue, propertyValue, propertyOperator)
        }

        // Handle null values (only allowed for certain operators)
        if (propertyOperator !in NONE_VALUES_ALLOWED_OPERATORS && overrideValue == null) {
            return false
        }

        return when (propertyOperator) {
            PropertyOperator.EXACT, PropertyOperator.IS_NOT -> {
                val matches = computeExactMatch(propertyValue, overrideValue)
                if (propertyOperator == PropertyOperator.EXACT) matches else !matches
            }

            PropertyOperator.ICONTAINS ->
                stringContains(
                    callerValueToString(overrideValue),
                    valueToString(propertyValue),
                )

            PropertyOperator.NOT_ICONTAINS ->
                !stringContains(
                    callerValueToString(overrideValue),
                    valueToString(propertyValue),
                )

            PropertyOperator.STARTS_WITH ->
                stringStartsWith(
                    callerValueToString(overrideValue),
                    valueToString(propertyValue),
                )

            PropertyOperator.NOT_STARTS_WITH ->
                !stringStartsWith(
                    callerValueToString(overrideValue),
                    valueToString(propertyValue),
                )

            PropertyOperator.ENDS_WITH ->
                stringEndsWith(
                    callerValueToString(overrideValue),
                    valueToString(propertyValue),
                )

            PropertyOperator.NOT_ENDS_WITH ->
                !stringEndsWith(
                    callerValueToString(overrideValue),
                    valueToString(propertyValue),
                )

            PropertyOperator.REGEX, PropertyOperator.NOT_REGEX -> {
                val matches = matchesRegex(propertyValue.toString(), overrideValue.toString())
                if (matches == null) {
                    assertInvalidRegexNotNegated(property, inCohort)
                    false
                } else if (propertyOperator == PropertyOperator.REGEX) {
                    matches
                } else {
                    !matches
                }
            }

            PropertyOperator.IS_DATE_BEFORE, PropertyOperator.IS_DATE_AFTER ->
                compareDates(
                    overrideValue,
                    propertyValue,
                    propertyOperator,
                )

            PropertyOperator.SEMVER_EQ,
            PropertyOperator.SEMVER_NEQ,
            PropertyOperator.SEMVER_GT,
            PropertyOperator.SEMVER_GTE,
            PropertyOperator.SEMVER_LT,
            PropertyOperator.SEMVER_LTE,
            PropertyOperator.SEMVER_TILDE,
            PropertyOperator.SEMVER_CARET,
            PropertyOperator.SEMVER_WILDCARD,
            ->
                compareSemver(
                    overrideValue,
                    propertyValue,
                    propertyOperator,
                )

            else -> throw InconclusiveMatchException(
                "Unknown operator: $propertyOperator",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    /**
     * Matches a filter whose key the caller listed as known absent, which wins over any supplied
     * value. Like the flags service, it does not parse a present filter value. Unsupported
     * operators and an omitted or null filter value stay inconclusive.
     */
    private fun matchKnownAbsentProperty(property: FlagProperty): Boolean {
        val propertyOperator = property.propertyOperator ?: PropertyOperator.EXACT
        if (propertyOperator == PropertyOperator.UNKNOWN ||
            propertyOperator == PropertyOperator.IN ||
            propertyOperator == PropertyOperator.FLAG_EVALUATES_TO
        ) {
            throw InconclusiveMatchException(
                "Unknown operator: ${property.propertyOperator}",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
        if (propertyOperator == PropertyOperator.IS_SET || propertyOperator == PropertyOperator.IS_NOT_SET) {
            return propertyOperator == PropertyOperator.IS_NOT_SET
        }
        if (property.propertyValue == null) {
            throw InconclusiveMatchException(
                "Filter on known-absent property '${property.key}' has no value",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
        return propertyOperator in KNOWN_ABSENT_MATCHING_OPERATORS
    }

    /**
     * Only person (and group) filters are matched against the properties the caller passes.
     * Any other filter type, such as `person_metadata`, could disagree with `/flags` if it were
     * matched against a caller property with the same key, so it can't be evaluated locally.
     */
    private fun assertPropertyTypeSupported(property: FlagProperty) {
        if (property.type == PropertyType.UNSUPPORTED) {
            throw InconclusiveMatchException(
                "Can't evaluate the filter on '${property.key}' locally: its type is not a person or group property",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    /**
     * Throws an [PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION] error when local evaluation
     * cannot use the filter, whatever the call supplies: an unsupported filter type, an unknown
     * operator, or a filter value that the operator cannot parse.
     */
    private fun assertFilterSupported(
        property: FlagProperty,
        inCohort: Boolean,
    ) {
        assertPropertyTypeSupported(property)
        val value = property.propertyValue
        when (property.propertyOperator ?: PropertyOperator.EXACT) {
            PropertyOperator.EXACT, PropertyOperator.IS_NOT -> (value as? List<*> ?: listOf(value)).forEach { valueToString(it) }

            PropertyOperator.IS_SET, PropertyOperator.IS_NOT_SET -> Unit

            PropertyOperator.ICONTAINS,
            PropertyOperator.NOT_ICONTAINS,
            PropertyOperator.STARTS_WITH,
            PropertyOperator.NOT_STARTS_WITH,
            PropertyOperator.ENDS_WITH,
            PropertyOperator.NOT_ENDS_WITH,
            -> valueToString(value)

            PropertyOperator.REGEX, PropertyOperator.NOT_REGEX -> {
                val pattern = value.toString()
                if (pattern.isNotEmpty() && compileRegex(pattern) == null) {
                    assertInvalidRegexNotNegated(property, inCohort)
                }
            }

            PropertyOperator.GT, PropertyOperator.GTE, PropertyOperator.LT, PropertyOperator.LTE -> parseNumberFilter(value)

            PropertyOperator.IS_DATE_BEFORE, PropertyOperator.IS_DATE_AFTER -> parseDateFilter(value)

            PropertyOperator.SEMVER_EQ,
            PropertyOperator.SEMVER_NEQ,
            PropertyOperator.SEMVER_GT,
            PropertyOperator.SEMVER_GTE,
            PropertyOperator.SEMVER_LT,
            PropertyOperator.SEMVER_LTE,
            -> parseFlagConditionSemver(value.toString())

            PropertyOperator.SEMVER_TILDE -> computeTildeBounds(value.toString())

            PropertyOperator.SEMVER_CARET -> computeCaretBounds(value.toString())

            PropertyOperator.SEMVER_WILDCARD -> computeWildcardFilterBounds(value.toString())

            // Listed by name, not `else`, so a new operator does not compile until this check handles it.
            PropertyOperator.UNKNOWN, PropertyOperator.IN, PropertyOperator.FLAG_EVALUATES_TO -> throw InconclusiveMatchException(
                "Unknown operator: ${property.propertyOperator}",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    // A malformed cohort leaf must not become true when its result is negated.
    private fun assertInvalidRegexNotNegated(
        property: FlagProperty,
        inCohort: Boolean,
    ) {
        if (inCohort || property.negation == true) {
            throw InconclusiveMatchException(
                "Cannot negate an invalid regex criterion locally",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    /**
     * Throws an [PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION] error when a flag dependency
     * filter is unusable whatever the chain evaluates to: no chain, a circular chain, or an operator
     * other than `flag_evaluates_to`.
     */
    private fun assertDependencySupported(property: FlagProperty) {
        val chain = property.dependencyChain
        val problem =
            when {
                chain == null -> "Flag dependency property for '${property.key}' is missing required 'dependency_chain' field"
                chain.isEmpty() -> "Circular dependency detected for flag '${property.key}'"
                property.propertyValue != null &&
                    (property.propertyOperator ?: PropertyOperator.EXACT) != PropertyOperator.FLAG_EVALUATES_TO ->
                    "Flag dependency property for '${property.key}' has invalid operator '${property.propertyOperator}'"
                else -> return
            }
        throw InconclusiveMatchException(problem, PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION)
    }

    private inline fun throwsInconclusive(check: () -> Unit): Boolean =
        try {
            check()
            false
        } catch (e: InconclusiveMatchException) {
            true
        }

    /**
     * The unresolved reason that comes from the flag's definition alone, so it is known when
     * definitions load: [PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY] or
     * [PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION]. Matches the reason local evaluation
     * reports for the same cause. Null when the definition alone does not stop local evaluation.
     */
    fun definitionUnresolvedReason(
        flag: FlagDefinition,
        flagsByKey: Map<String, FlagDefinition>,
        groupTypeMapping: Map<String, String>,
        cohortProperties: Map<String, PropertyGroup>,
    ): PostHogUnresolvedFlagReason? {
        if (!flag.active) {
            return null
        }
        if (flag.ensureExperienceContinuity) {
            return PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY
        }
        // Enrollment decides the flag before its group aggregation and release conditions are read.
        if (flag.filters.featureEnrollment) {
            return null
        }
        val aggregationGroupIndex = flag.filters.aggregationGroupTypeIndex
        if (aggregationGroupIndex != null && groupTypeMapping[aggregationGroupIndex.toString()] == null) {
            return PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION
        }
        val visitedCohortIds = mutableSetOf<String>()
        val usesUnsupportedFilter =
            flag.filters.groups.orEmpty().any { condition ->
                condition.properties.orEmpty().any { property ->
                    isUnsupportedFilter(property, inCohort = false, flagsByKey, cohortProperties, visitedCohortIds)
                }
            }
        return if (usesUnsupportedFilter) PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION else null
    }

    private fun isUnsupportedFilter(
        property: FlagProperty,
        inCohort: Boolean,
        flagsByKey: Map<String, FlagDefinition>,
        cohortProperties: Map<String, PropertyGroup>,
        visitedCohortIds: MutableSet<String>,
    ): Boolean =
        when (property.type) {
            PropertyType.FLAG ->
                throwsInconclusive { assertDependencySupported(property) } ||
                    property.dependencyChain.orEmpty().any { it !in flagsByKey }

            PropertyType.COHORT -> {
                val cohortId = property.propertyValue?.toString()
                val cohort = cohortId?.let { cohortProperties[it] }
                if (cohortId == null || cohort == null) {
                    // Static cohorts are absent from the local cohort map.
                    true
                } else {
                    visitedCohortIds.add(cohortId) &&
                        isUnsupportedPropertyGroup(cohort, flagsByKey, cohortProperties, visitedCohortIds)
                }
            }

            else -> throwsInconclusive { assertFilterSupported(property, inCohort) }
        }

    private fun isUnsupportedPropertyGroup(
        group: PropertyGroup,
        flagsByKey: Map<String, FlagDefinition>,
        cohortProperties: Map<String, PropertyGroup>,
        visitedCohortIds: MutableSet<String>,
    ): Boolean =
        when (val values = group.values) {
            null -> false
            is PropertyValue.PropertyGroups ->
                values.values.any { isUnsupportedPropertyGroup(it, flagsByKey, cohortProperties, visitedCohortIds) }
            is PropertyValue.FlagProperties ->
                values.values.any { isUnsupportedFilter(it, inCohort = true, flagsByKey, cohortProperties, visitedCohortIds) }
        }

    private fun computeExactMatch(
        propertyValue: Any?,
        overrideValue: Any?,
    ): Boolean {
        // Empty filters retain recursive ALL truthiness in both matching versions.
        if (propertyValue is List<*> && propertyValue.isEmpty()) {
            return isTruthyPropertyValue(overrideValue)
        }
        if (propertyMatchingVersion != 2 && isTruthyOrFalsyPropertyValue(propertyValue)) {
            return isTruthyPropertyValue(propertyValue) == isTruthyPropertyValue(overrideValue)
        }

        val expectedValue = unicodeLowercase(callerValueToString(overrideValue))
        return when (propertyValue) {
            is List<*> ->
                propertyValue.any { value ->
                    unicodeLowercase(valueToString(value)) == expectedValue
                }

            else -> unicodeLowercase(valueToString(propertyValue)) == expectedValue
        }
    }

    private fun isTruthyOrFalsyPropertyValue(value: Any?): Boolean =
        when (value) {
            is Boolean -> true
            is String -> unicodeLowercase(value).let { it == "true" || it == "false" }
            is List<*> -> value.all(::isTruthyOrFalsyPropertyValue)
            else -> false
        }

    private fun isTruthyPropertyValue(value: Any?): Boolean =
        when (value) {
            is Boolean -> value
            is String -> unicodeLowercase(value) == "true"
            is List<*> -> value.all(::isTruthyPropertyValue)
            else -> false
        }

    // A caller value that cannot be stringified is the caller's to fix, not the flag's.
    private fun callerValueToString(value: Any?): String =
        try {
            valueToString(value)
        } catch (e: InconclusiveMatchException) {
            throw InconclusiveMatchException(e.message.orEmpty(), PostHogUnresolvedFlagReason.MISSING_CONTEXT, e)
        }

    private fun valueToString(value: Any?): String {
        if (value is String) {
            return value
        }
        if (value is Number) {
            return numberToString(value)
        }
        val jsonValue =
            try {
                JSON.toJsonTree(value)
            } catch (error: RuntimeException) {
                // Gson throws several runtime exceptions for values it cannot reflect, such as java.time types.
                throw InconclusiveMatchException(
                    "Cannot stringify JSON value locally: ${error.message}",
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    error,
                )
            }
        return canonicalJson(jsonValue)
    }

    private fun canonicalJson(value: JsonElement): String =
        when {
            value.isJsonNull -> "null"
            value.isJsonArray ->
                value.asJsonArray.joinToString(separator = ",", prefix = "[", postfix = "]") { canonicalJson(it) }
            value.isJsonObject ->
                value.asJsonObject
                    .entrySet()
                    .sortedWith { left, right -> compareJsonKeys(left.key, right.key) }
                    .joinToString(separator = ",", prefix = "{", postfix = "}") { (key, child) ->
                        "${quoteJsonString(key)}:${canonicalJson(child)}"
                    }
            value.asJsonPrimitive.isString -> quoteJsonString(value.asString)
            value.asJsonPrimitive.isBoolean -> value.asBoolean.toString()
            else -> numberToString(value.asNumber)
        }

    private fun numberToString(value: Number): String {
        val rawValue = value.toString()
        if (rawValue.matches(Regex("-?\\d+"))) {
            return rawValue
        }
        throw InconclusiveMatchException(
            "Cannot stringify floating-point JSON number locally: $rawValue",
            PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
        )
    }

    private fun compareJsonKeys(
        left: String,
        right: String,
    ): Int {
        val leftBytes = left.toByteArray(Charsets.UTF_8)
        val rightBytes = right.toByteArray(Charsets.UTF_8)
        for (index in 0 until minOf(leftBytes.size, rightBytes.size)) {
            val comparison = (leftBytes[index].toInt() and 0xFF) - (rightBytes[index].toInt() and 0xFF)
            if (comparison != 0) {
                return comparison
            }
        }
        return leftBytes.size - rightBytes.size
    }

    private fun quoteJsonString(value: String): String =
        buildString(value.length + 2) {
            append('"')
            value.forEachIndexed { index, character ->
                when (character) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\u0008' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    in '\u0000'..'\u001F' -> append("\\u%04x".format(character.code))
                    in '\uD800'..'\uDBFF' -> {
                        val next = value.getOrNull(index + 1)
                        if (next == null || next !in '\uDC00'..'\uDFFF') {
                            throw InconclusiveMatchException(
                                "Cannot stringify an unpaired Unicode surrogate",
                                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                            )
                        }
                        append(character)
                    }
                    in '\uDC00'..'\uDFFF' -> {
                        val previous = value.getOrNull(index - 1)
                        if (previous == null || previous !in '\uD800'..'\uDBFF') {
                            throw InconclusiveMatchException(
                                "Cannot stringify an unpaired Unicode surrogate",
                                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                            )
                        }
                        append(character)
                    }
                    else -> append(character)
                }
            }
            append('"')
        }

    private fun stringContains(
        haystack: String,
        needle: String,
    ): Boolean = asciiCasefold(haystack).contains(asciiCasefold(needle))

    private fun stringStartsWith(
        value: String,
        prefix: String,
    ): Boolean {
        return asciiCasefold(value).startsWith(asciiCasefold(prefix))
    }

    private fun stringEndsWith(
        value: String,
        suffix: String,
    ): Boolean {
        return asciiCasefold(value).endsWith(asciiCasefold(suffix))
    }

    private fun matchesRegex(
        pattern: String,
        propertyValue: String,
    ): Boolean? {
        if (pattern.isEmpty()) return true
        val regex = compileRegex(pattern) ?: return null
        // JVM shorthand classes and Unicode versions differ from the service's Rust engine.
        if (propertyValue.any { it.code > 0x7f }) {
            throw InconclusiveMatchException(
                "Regex Unicode matching requires server evaluation",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
        return try {
            regex.find(propertyValue) != null
        } catch (e: RuntimeException) {
            throw InconclusiveMatchException(
                "Regex execution requires server evaluation",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        } catch (e: StackOverflowError) {
            throw InconclusiveMatchException(
                "Regex execution requires server evaluation",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    /**
     * Returns null for a pattern the JVM rejects, which matches nothing unless it is negated.
     */
    private fun compileRegex(pattern: String): Regex? {
        val portablePattern = portableRegexPattern(pattern)
        return try {
            Regex(portablePattern, RegexOption.UNIX_LINES)
        } catch (e: PatternSyntaxException) {
            null
        } catch (e: RuntimeException) {
            throw InconclusiveMatchException(
                "Regex compilation requires server evaluation",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        } catch (e: StackOverflowError) {
            throw InconclusiveMatchException(
                "Regex compilation requires server evaluation",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    private fun portableRegexPattern(pattern: String): String {
        fun unsupported(): Nothing =
            throw InconclusiveMatchException(
                "Regex syntax requires server evaluation",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )

        val result = StringBuilder()
        var classStart = -1
        var classHasEscape = false
        var classHasRange = false
        val groupsWithBoundedRepetition = mutableListOf(false)
        var closedGroupHasBoundedRepetition = false
        var previous = ""
        var index = 0
        while (index < pattern.length) {
            val character = pattern[index]
            if (character.code > 0x7f) unsupported()
            if (character == '\\') {
                val escaped = pattern.getOrNull(++index)
                if (escaped == null) {
                    result.append('\\')
                    break
                }
                classHasEscape = classHasEscape || classStart != -1
                when {
                    escaped == 'x' -> {
                        val digits = pattern.substring(index + 1, minOf(index + 3, pattern.length))
                        if (digits.length != 2 || digits.any { it !in "0123456789abcdefABCDEF" }) unsupported()
                        result.append("\\x").append(digits)
                        index += 2
                    }
                    // The service rejects class \b; other boundaries can exhaust its 10,000-step budget.
                    escaped in "bB" || (escaped in "<>" && classStart == -1) -> unsupported()
                    escaped == 'v' -> result.append("\\x0B")
                    escaped in "dDsSwWfnrt" || (escaped.code in 0x20..0x7e && !escaped.isLetterOrDigit()) ->
                        result.append('\\').append(escaped)
                    else -> unsupported()
                }
                previous = "literal"
                index++
                continue
            }
            when {
                character == '[' -> {
                    if (classStart != -1) unsupported()
                    classStart = index
                    classHasEscape = false
                    classHasRange = false
                }
                character == ']' -> {
                    if (classStart == -1) unsupported()
                    val contentStart = classStart + if (pattern.getOrNull(classStart + 1) == '^') 2 else 1
                    if (index == contentStart || (classHasEscape && classHasRange)) unsupported()
                    classStart = -1
                    previous = "literal"
                    result.append(character)
                    index++
                    continue
                }
                classStart != -1 -> {
                    if (pattern.substring(index, minOf(index + 2, pattern.length)) in listOf("&&", "--", "~~")) unsupported()
                    val contentStart = classStart + if (pattern.getOrNull(classStart + 1) == '^') 2 else 1
                    if (character == '-' && index > contentStart && pattern.getOrNull(index + 1) != ']') classHasRange = true
                }
                character == '(' && pattern.getOrNull(index + 1) == '?' -> {
                    if (pattern.getOrNull(index + 2) != ':') unsupported()
                    result.append("(?:")
                    groupsWithBoundedRepetition.add(false)
                    previous = "("
                    index += 3
                    continue
                }
                character == '(' -> groupsWithBoundedRepetition.add(false)
                character == ')' -> {
                    closedGroupHasBoundedRepetition =
                        if (groupsWithBoundedRepetition.size > 1) {
                            groupsWithBoundedRepetition.removeAt(groupsWithBoundedRepetition.lastIndex)
                        } else {
                            false
                        }
                    if (closedGroupHasBoundedRepetition) {
                        groupsWithBoundedRepetition[groupsWithBoundedRepetition.lastIndex] = true
                    }
                }
                character == '{' -> {
                    if (previous in listOf("", "|", "(", "^", "$", "empty group", "quantifier", "lazy quantifier")) unsupported()
                    // Nested bounds can exceed the service compiler's limit even when each count is small.
                    if (previous == ")" && closedGroupHasBoundedRepetition) unsupported()
                    val repetition = Regex("\\{([0-9]+)(?:,([0-9]*))?}").find(pattern, index)
                    if (repetition == null || repetition.range.first != index) unsupported()
                    if (repetition.groupValues.drop(1).any {
                            it.isNotEmpty() && (it.toLongOrNull() ?: Long.MAX_VALUE) > MAX_LOCAL_REGEX_REPEAT_BOUND
                        }
                    ) {
                        unsupported()
                    }
                    groupsWithBoundedRepetition[groupsWithBoundedRepetition.lastIndex] = true
                    result.append(repetition.value)
                    previous = "quantifier"
                    index = repetition.range.last + 1
                    continue
                }
                character == '}' -> unsupported()
                character in "*+?" -> {
                    if (previous in listOf("^", "$", "empty group", "lazy quantifier")) unsupported()
                    if (previous == "quantifier") {
                        if (character != '?') unsupported()
                        previous = "lazy quantifier"
                    } else {
                        previous = if (previous == "") "invalid repetition" else "quantifier"
                    }
                    result.append(character)
                    index++
                    continue
                }
            }
            if (classStart == -1) {
                previous = if (character == ')' && previous in listOf("(", "empty group")) "empty group" else character.toString()
            }
            // Java's default dot excludes CR and its $ accepts a final LF; Rust uses LF-only dot and strict $.
            result.append(if (character == '$' && classStart == -1) "\\z" else character.toString())
            index++
        }
        return result.toString()
    }

    private fun compareValues(
        overrideValue: Any?,
        propertyValue: Any?,
        propertyOperator: PropertyOperator,
    ): Boolean {
        val numericValue = parseNumberFilter(propertyValue)
        val numericOverride = parseFiniteNumber(overrideValue) ?: return false
        return compareNumbers(numericOverride, numericValue, propertyOperator)
    }

    private fun parseNumberFilter(propertyValue: Any?): Double =
        parseFiniteNumber(propertyValue)
            ?: throw InconclusiveMatchException(
                "The number set on the flag is not a valid finite number",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )

    private fun parseFiniteNumber(value: Any?): Double? {
        val number =
            when (value) {
                is Number -> value.toDouble()
                is String -> if (REGEX_DECIMAL.matches(value)) value.toDoubleOrNull() else null
                else -> null
            }
        return number?.takeIf { it.isFinite() }
    }

    private fun compareNumbers(
        lhs: Double,
        rhs: Double,
        propertyOperator: PropertyOperator,
    ): Boolean {
        return when (propertyOperator) {
            PropertyOperator.GT -> lhs > rhs
            PropertyOperator.GTE -> lhs >= rhs
            PropertyOperator.LT -> lhs < rhs
            PropertyOperator.LTE -> lhs <= rhs
            else -> false
        }
    }

    private fun compareDates(
        overrideValue: Any?,
        propertyValue: Any?,
        propertyOperator: PropertyOperator,
    ): Boolean {
        val parsedDate = parseDateFilter(propertyValue)

        val overrideDate =
            when (overrideValue) {
                is Date -> overrideValue.toInstant().atZone(ZoneId.systemDefault())
                is ZonedDateTime -> overrideValue
                is Instant -> overrideValue.atZone(ZoneId.systemDefault())
                is String -> {
                    try {
                        parseOverrideDate(overrideValue)
                    } catch (e: Exception) {
                        throw InconclusiveMatchException(
                            "The date provided is not a valid format",
                            PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                        )
                    }
                }

                else -> throw InconclusiveMatchException(
                    "The date provided must be a string or date object",
                    PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                )
            }

        return when (propertyOperator) {
            PropertyOperator.IS_DATE_BEFORE -> overrideDate.isBefore(parsedDate)
            PropertyOperator.IS_DATE_AFTER -> overrideDate.isAfter(parsedDate)
            else -> false
        }
    }

    private fun parseDateFilter(propertyValue: Any?): ZonedDateTime =
        try {
            parseDateValue(propertyValue.toString())
        } catch (e: Exception) {
            throw InconclusiveMatchException(
                "The date set on the flag is not a valid format",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

    /**
     * Parse date value from flag definition, supporting relative dates
     */
    private fun parseDateValue(propertyValue: String): ZonedDateTime {
        // Try relative date first (e.g., "-1d", "-2w", "-3m", "-1y")
        val relativeDate = parseRelativeDate(propertyValue)
        if (relativeDate != null) {
            return relativeDate
        }

        // Fall back to absolute date parsing
        return parseOverrideDate(propertyValue)
    }

    /**
     * Parse relative date format (e.g., "-1d" or "1d" for 1 day ago). Always produces a date in the past.
     */
    private fun parseRelativeDate(propertyValue: String): ZonedDateTime? {
        val match = REGEX_RELATIVE_DATE.find(propertyValue) ?: return null

        val number = match.groupValues[1].toIntOrNull() ?: return null
        val interval = match.groupValues[2]

        // From the Python SDK: avoid overflow or overly large date ranges
        if (number >= 10_000) {
            return null
        }

        val now = config.dateProvider.currentDate().toInstant().atZone(ZoneOffset.UTC)
        return when (interval) {
            "h" -> now.minus(number.toLong(), ChronoUnit.HOURS)
            "d" -> now.minus(number.toLong(), ChronoUnit.DAYS)
            "w" -> now.minus(number.toLong(), ChronoUnit.WEEKS)
            "m" -> subtractMonths(now, number)
            "y" -> subtractYears(now, number)
            else -> null
        }
    }

    /**
     * Subtracts months one at a time and clamps the day after every step, as the SDK spec requires:
     * March 31 minus two months is January 28 (through February 28), not January 31.
     */
    private fun subtractMonths(
        date: ZonedDateTime,
        months: Int,
    ): ZonedDateTime {
        var result = date
        var steps = 0
        // Every month has at least 28 days, so once the day is 28 or less nothing clamps further.
        while (steps < months && result.dayOfMonth > 28) {
            result = result.minusMonths(1)
            steps++
        }
        return result.minusMonths((months - steps).toLong())
    }

    /**
     * Subtracts years per the SDK spec: February 29 always becomes February 28, even when the
     * target year is a leap year too.
     */
    private fun subtractYears(
        date: ZonedDateTime,
        years: Int,
    ): ZonedDateTime {
        val isLeapDay = date.monthValue == 2 && date.dayOfMonth == 29
        val base = if (years > 0 && isLeapDay) date.withDayOfMonth(28) else date
        return base.minusYears(years.toLong())
    }

    /**
     * Parse absolute date from string
     */
    private fun parseOverrideDate(propertyValue: String): ZonedDateTime {
        try {
            // Try ISO 8601 with timezone (standard format with 'T')
            return ZonedDateTime.parse(propertyValue)
        } catch (e: DateTimeParseException) {
            // fall through
        }

        try {
            // Try ISO_DATE_TIME
            return ZonedDateTime.parse(propertyValue, DateTimeFormatter.ISO_DATE_TIME)
        } catch (e: DateTimeParseException) {
            // fall through
        }

        try {
            // Try date only: "2022-05-01"
            return java.time.LocalDate.parse(propertyValue, DateTimeFormatter.ISO_DATE)
                .atStartOfDay(ZoneOffset.UTC)
        } catch (e: DateTimeParseException) {
            // fall through
        }

        try {
            // Try Instant (UTC)
            return Instant.parse(propertyValue).atZone(ZoneId.systemDefault())
        } catch (e: DateTimeParseException) {
            // fall through
        }

        try {
            // Try datetime with space and timezone offset: "2022-04-05 12:34:12 +01:00"
            return ZonedDateTime.parse(propertyValue, DATE_FORMATTER_WITH_SPACE_TZ)
        } catch (e: DateTimeParseException) {
            // fall through
        }

        try {
            // Try datetime with timezone offset (no space): "2022-04-05 12:34:12+01:00"
            return ZonedDateTime.parse(propertyValue, DATE_FORMATTER_NO_SPACE_TZ)
        } catch (e: DateTimeParseException) {
            // fall through
        }

        try {
            // Try datetime without timezone: "2022-05-01 00:00:00"
            return java.time.LocalDateTime.parse(propertyValue, DATE_FORMATTER_NO_TZ)
                .atZone(ZoneOffset.UTC)
        } catch (e: DateTimeParseException) {
            // All formats failed
        }

        throw DateTimeParseException("Unable to parse date: $propertyValue", propertyValue, 0)
    }

    /**
     * A parsed semver version as (major, minor, patch) tuple
     */
    private class SemverVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
    ) : Comparable<SemverVersion> {
        override fun compareTo(other: SemverVersion): Int {
            val majorCmp = major.compareTo(other.major)
            if (majorCmp != 0) return majorCmp
            val minorCmp = minor.compareTo(other.minor)
            if (minorCmp != 0) return minorCmp
            return patch.compareTo(other.patch)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SemverVersion) return false
            return major == other.major && minor == other.minor && patch == other.patch
        }

        override fun hashCode(): Int {
            var result = major
            result = 31 * result + minor
            result = 31 * result + patch
            return result
        }
    }

    /**
     * Parse a version string into a SemverVersion.
     *
     * Parsing rules:
     * 1. Strip leading/trailing whitespace
     * 2. Strip v/V prefix (e.g., "v1.2.3" → "1.2.3")
     * 3. Strip pre-release and build metadata suffixes (handled by regex)
     * 4. Parse first 3 numeric components
     * 5. Default missing components to 0 (e.g., "1.2" → (1, 2, 0), "1" → (1, 0, 0))
     * 6. Ignore extra components beyond the third (e.g., "1.2.3.4" → (1, 2, 3))
     * 7. Throw an error for truly invalid input (empty string, non-numeric parts, leading dot)
     */
    @Throws(InconclusiveMatchException::class)
    private fun parseSemver(version: String): SemverVersion {
        var cleaned = version.trim()
        if (cleaned.startsWith("v", ignoreCase = true)) {
            cleaned = cleaned.substring(1)
        }

        val match =
            REGEX_SEMVER.matchEntire(cleaned)
                ?: throw InconclusiveMatchException(
                    "Invalid semver version: '$version'",
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                )

        val major =
            parseSemverNumericIdentifier(match.groupValues[1])
                ?: throw InconclusiveMatchException(
                    "Invalid semver version: '$version'",
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                )
        val minor =
            match.groupValues[2].takeIf { it.isNotEmpty() }?.let {
                parseSemverNumericIdentifier(it)
                    ?: throw InconclusiveMatchException(
                        "Invalid semver version: '$version'",
                        PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    )
            } ?: 0
        val patch =
            match.groupValues[3].takeIf { it.isNotEmpty() }?.let {
                parseSemverNumericIdentifier(it)
                    ?: throw InconclusiveMatchException(
                        "Invalid semver version: '$version'",
                        PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    )
            } ?: 0

        return SemverVersion(major, minor, patch)
    }

    // Semver 2.0.0 §2: numeric identifiers MUST NOT include leading zeros.
    private fun parseSemverNumericIdentifier(part: String): Int? {
        // Only ASCII digits: Char.isDigit() and toIntOrNull() also accept other scripts such as '١'.
        if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        return part.toIntOrNull()
    }

    @Throws(InconclusiveMatchException::class)
    private fun parseFlagConditionSemver(propertyValue: String): SemverVersion {
        return try {
            parseSemver(propertyValue)
        } catch (e: InconclusiveMatchException) {
            throw InconclusiveMatchException(
                "The flag condition value is not a valid semver: ${e.message}",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    /**
     * Compare two semver versions using the specified operator
     */
    @Throws(InconclusiveMatchException::class)
    private fun compareSemver(
        overrideValue: Any?,
        propertyValue: Any?,
        propertyOperator: PropertyOperator,
    ): Boolean {
        val propertyString = propertyValue.toString()

        // Each branch parses the filter before the person value, so a bad filter reports an
        // unsupported definition even when the person value is bad too.
        return when (propertyOperator) {
            PropertyOperator.SEMVER_EQ,
            PropertyOperator.SEMVER_NEQ,
            PropertyOperator.SEMVER_GT,
            PropertyOperator.SEMVER_GTE,
            PropertyOperator.SEMVER_LT,
            PropertyOperator.SEMVER_LTE,
            -> {
                val conditionVersion = parseFlagConditionSemver(propertyString)
                compareSemverVersions(parsePersonSemver(overrideValue), conditionVersion, propertyOperator)
            }

            PropertyOperator.SEMVER_TILDE -> isPersonSemverWithin(overrideValue, computeTildeBounds(propertyString))

            PropertyOperator.SEMVER_CARET -> isPersonSemverWithin(overrideValue, computeCaretBounds(propertyString))

            PropertyOperator.SEMVER_WILDCARD -> isPersonSemverWithin(overrideValue, computeWildcardFilterBounds(propertyString))

            else -> throw InconclusiveMatchException(
                "Unknown semver operator: $propertyOperator",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }
    }

    private fun parsePersonSemver(overrideValue: Any?): SemverVersion =
        try {
            parseSemver(overrideValue.toString())
        } catch (e: InconclusiveMatchException) {
            throw InconclusiveMatchException(
                "The person property value is not a valid semver: ${e.message}",
                PostHogUnresolvedFlagReason.MISSING_CONTEXT,
            )
        }

    private fun isPersonSemverWithin(
        overrideValue: Any?,
        bounds: Pair<SemverVersion, SemverVersion>,
    ): Boolean {
        val overrideVersion = parsePersonSemver(overrideValue)
        return overrideVersion >= bounds.first && overrideVersion < bounds.second
    }

    private fun computeWildcardFilterBounds(propertyString: String): Pair<SemverVersion, SemverVersion> =
        try {
            computeWildcardBounds(propertyString)
        } catch (e: InconclusiveMatchException) {
            throw InconclusiveMatchException(
                "The flag condition value is not a valid semver: ${e.message}",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

    /**
     * Compare two parsed semver versions
     */
    private fun compareSemverVersions(
        override: SemverVersion,
        condition: SemverVersion,
        operator: PropertyOperator,
    ): Boolean {
        return when (operator) {
            PropertyOperator.SEMVER_EQ -> override == condition
            PropertyOperator.SEMVER_NEQ -> override != condition
            PropertyOperator.SEMVER_GT -> override > condition
            PropertyOperator.SEMVER_GTE -> override >= condition
            PropertyOperator.SEMVER_LT -> override < condition
            PropertyOperator.SEMVER_LTE -> override <= condition
            else -> false
        }
    }

    /**
     * Compute lower and upper bounds for tilde range (~X.Y.Z)
     * ~X.Y.Z → lower=(X,Y,Z), upper=(X,Y+1,0)
     */
    @Throws(InconclusiveMatchException::class)
    private fun computeTildeBounds(propertyValue: String): Pair<SemverVersion, SemverVersion> {
        val version = parseFlagConditionSemver(propertyValue)
        val lower = version
        val upper = SemverVersion(version.major, version.minor + 1, 0)
        return Pair(lower, upper)
    }

    /**
     * Compute lower and upper bounds for caret range (^X.Y.Z)
     * ^X.Y.Z where:
     * - X > 0 → lower=(X,Y,Z), upper=(X+1,0,0)
     * - X == 0, Y > 0 → lower=(0,Y,Z), upper=(0,Y+1,0)
     * - X == 0, Y == 0 → lower=(0,0,Z), upper=(0,0,Z+1)
     */
    @Throws(InconclusiveMatchException::class)
    private fun computeCaretBounds(propertyValue: String): Pair<SemverVersion, SemverVersion> {
        val version = parseFlagConditionSemver(propertyValue)
        val lower = version
        val upper =
            when {
                version.major > 0 -> SemverVersion(version.major + 1, 0, 0)
                version.minor > 0 -> SemverVersion(0, version.minor + 1, 0)
                else -> SemverVersion(0, 0, version.patch + 1)
            }
        return Pair(lower, upper)
    }

    /**
     * Compute lower and upper bounds for wildcard range
     * - "X.*" or "X" with wildcard → lower=(X,0,0), upper=(X+1,0,0)
     * - "X.Y.*" → lower=(X,Y,0), upper=(X,Y+1,0)
     */
    @Throws(InconclusiveMatchException::class)
    private fun computeWildcardBounds(propertyValue: String): Pair<SemverVersion, SemverVersion> {
        var cleaned = propertyValue.trim()

        // Strip v/V prefix
        if (cleaned.startsWith("v", ignoreCase = true)) {
            cleaned = cleaned.substring(1)
        }

        // Remove trailing .* wildcards
        cleaned = cleaned.trimEnd('*', '.')

        if (cleaned.isEmpty()) {
            throw InconclusiveMatchException(
                "Invalid wildcard version: '$propertyValue'",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

        val parts = cleaned.split(".")
        val components = mutableListOf<Int>()

        for (part in parts) {
            if (part.isEmpty()) continue
            val num =
                parseSemverNumericIdentifier(part)
                    ?: throw InconclusiveMatchException(
                        "Invalid wildcard version: '$propertyValue'",
                        PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                    )
            components.add(num)
        }

        if (components.isEmpty()) {
            throw InconclusiveMatchException(
                "Invalid wildcard version: '$propertyValue'",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

        return when (components.size) {
            1 -> {
                // "X.*" or just "X" → lower=(X,0,0), upper=(X+1,0,0)
                val major = components[0]
                Pair(SemverVersion(major, 0, 0), SemverVersion(major + 1, 0, 0))
            }
            else -> {
                // "X.Y.*" → lower=(X,Y,0), upper=(X,Y+1,0)
                val major = components[0]
                val minor = components[1]
                Pair(SemverVersion(major, minor, 0), SemverVersion(major, minor + 1, 0))
            }
        }
    }

    /**
     * Match a cohort property against property values
     */
    fun matchCohort(
        property: FlagProperty,
        propertyValues: Map<String, Any?>,
        cohortProperties: Map<String, PropertyGroup>,
        flagsByKey: Map<String, FlagDefinition>?,
        evaluationCache: MutableMap<String, Any?>?,
        distinctId: String?,
        knownAbsentKeys: KnownAbsentKeyScope = KnownAbsentKeyScope.NONE,
        context: FlagEvaluationContext? = null,
    ): Boolean {
        val cohortId =
            property.propertyValue?.toString()
                ?: throw InconclusiveMatchException("Cohort property missing value", PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION)

        // Static cohorts are absent from the local cohort map, so they never resolve locally.
        if (!cohortProperties.containsKey(cohortId)) {
            throw InconclusiveMatchException(
                "Can't match cohort without a given cohort property value",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

        val propertyGroup =
            cohortProperties[cohortId]
                ?: throw InconclusiveMatchException("Cohort definition not found", PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION)
        return matchPropertyGroup(
            propertyGroup,
            propertyValues,
            cohortProperties,
            flagsByKey,
            evaluationCache,
            distinctId,
            knownAbsentKeys,
            context,
        )
    }

    /**
     * Match a property group (AND/OR) against property values
     */
    fun matchPropertyGroup(
        propertyGroup: PropertyGroup,
        propertyValues: Map<String, Any?>,
        cohortProperties: Map<String, PropertyGroup>,
        flagsByKey: Map<String, FlagDefinition>?,
        evaluationCache: MutableMap<String, Any?>?,
        distinctId: String?,
        knownAbsentKeys: KnownAbsentKeyScope = KnownAbsentKeyScope.NONE,
        context: FlagEvaluationContext? = null,
    ): Boolean {
        val groupType = propertyGroup.type
        val properties = propertyGroup.values

        // Empty properties always match
        if (properties == null || properties.isEmpty()) return true

        var inconclusiveReason: PostHogUnresolvedFlagReason? = null

        // Handle based on whether we have nested property groups or flag properties
        when (properties) {
            is PropertyValue.PropertyGroups -> {
                for (nestedGroup in properties.values) {
                    try {
                        val matches =
                            matchPropertyGroup(
                                nestedGroup,
                                propertyValues,
                                cohortProperties,
                                flagsByKey,
                                evaluationCache,
                                distinctId,
                                knownAbsentKeys,
                                context,
                            )

                        if (groupType == LogicalOperator.AND) {
                            if (!matches) return false
                        } else {
                            // OR group
                            if (matches) return true
                        }
                    } catch (e: InconclusiveMatchException) {
                        config.logger.log("Failed to compute nested property group locally: ${e.message}")
                        inconclusiveReason = pickUnresolvedReason(inconclusiveReason, e.reason)
                    }
                }

                inconclusiveReason?.let {
                    throw InconclusiveMatchException("Can't match cohort without a given cohort property value", it)
                }

                // If we get here, all matched in AND case, or none matched in OR case
                return groupType == LogicalOperator.AND
            }

            is PropertyValue.FlagProperties -> {
                // Regular properties
                for (property in properties.values) {
                    try {
                        val matches =
                            when (property.type) {
                                PropertyType.COHORT ->
                                    matchCohort(
                                        property,
                                        propertyValues,
                                        cohortProperties,
                                        flagsByKey,
                                        evaluationCache,
                                        distinctId,
                                        knownAbsentKeys,
                                        context,
                                    )

                                PropertyType.FLAG ->
                                    evaluateFlagDependency(
                                        property,
                                        flagsByKey
                                            ?: throw InconclusiveMatchException(
                                                "Cannot evaluate flag dependencies without flagsByKey",
                                                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                                            ),
                                        evaluationCache
                                            ?: throw InconclusiveMatchException(
                                                "Cannot evaluate flag dependencies without evaluationCache",
                                                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                                            ),
                                        distinctId
                                            ?: throw InconclusiveMatchException(
                                                "Cannot evaluate flag dependencies without distinctId",
                                                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                                            ),
                                        propertyValues,
                                        cohortProperties,
                                        context,
                                    )

                                else -> matchProperty(property, propertyValues, inCohort = true, knownAbsentKeys)
                            }

                        val negation = property.negation ?: false

                        if (groupType == LogicalOperator.AND) {
                            // If negated property, do the inverse
                            if (!matches && !negation) return false
                            if (matches && negation) return false
                        } else {
                            // OR group
                            if (matches && !negation) return true
                            if (!matches && negation) return true
                        }
                    } catch (e: InconclusiveMatchException) {
                        config.logger.log("Failed to compute property ${property.key} locally: ${e.message}")
                        inconclusiveReason = pickUnresolvedReason(inconclusiveReason, e.reason)
                    }
                }

                inconclusiveReason?.let {
                    throw InconclusiveMatchException("Can't match cohort without a given cohort property value", it)
                }

                // If we get here, all matched in AND case, or none matched in OR case
                return groupType == LogicalOperator.AND
            }
        }
    }

    /**
     * Outcome of one condition group: its filters and rollout matched, a filter did not
     * match, or every filter matched (or it has none) but the rollout excluded the user.
     * Only the last one can stop evaluation, when `early_exit` is on.
     */
    internal enum class ConditionMatch {
        MATCH,
        NO_MATCH,
        OUT_OF_ROLLOUT,
    }

    /**
     * Evaluate a condition for a given distinct ID
     */
    internal fun evaluateCondition(
        featureFlag: FlagDefinition,
        distinctId: String,
        condition: FlagConditionGroup,
        properties: Map<String, Any?>,
        cohortProperties: Map<String, PropertyGroup>,
        flagsByKey: Map<String, FlagDefinition>?,
        evaluationCache: MutableMap<String, Any?>?,
        knownAbsentKeys: KnownAbsentKeyScope = KnownAbsentKeyScope.NONE,
        context: FlagEvaluationContext? = null,
        bucketingValue: String = distinctId,
        missingDeviceId: Boolean = false,
    ): ConditionMatch {
        val rolloutPercentage = condition.rolloutPercentage
        val conditionProperties = condition.properties ?: emptyList()

        // Check all properties match
        if (conditionProperties.isNotEmpty()) {
            // Filters in a condition have no defined order, so an inconclusive filter does not stop
            // the loop: a later filter can still rule the condition out or carry a higher-precedence reason.
            var inconclusiveReason: PostHogUnresolvedFlagReason? = null
            for (prop in conditionProperties) {
                val matches =
                    try {
                        when (prop.type) {
                            PropertyType.COHORT ->
                                matchCohort(
                                    prop,
                                    properties,
                                    cohortProperties,
                                    flagsByKey,
                                    evaluationCache,
                                    distinctId,
                                    knownAbsentKeys,
                                    context,
                                )

                            PropertyType.FLAG ->
                                evaluateFlagDependency(
                                    prop,
                                    flagsByKey
                                        ?: throw InconclusiveMatchException(
                                            "Cannot evaluate flag dependencies without flagsByKey",
                                            PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                                        ),
                                    evaluationCache
                                        ?: throw InconclusiveMatchException(
                                            "Cannot evaluate flag dependencies without evaluationCache",
                                            PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                                        ),
                                    distinctId,
                                    properties,
                                    cohortProperties,
                                    context,
                                )

                            else -> {
                                if (!knownAbsentKeys.isKnownAbsent(prop) && !properties.containsKey(prop.key)) {
                                    // Same result as matchProperty for an absent key. Filters that passed the
                                    // load-time check skip it, since it can compile a regex or parse a date.
                                    if (featureFlag.key !in flagsWithSupportedFilters) {
                                        assertFilterSupported(prop, inCohort = false)
                                    }
                                    inconclusiveReason =
                                        pickUnresolvedReason(inconclusiveReason, PostHogUnresolvedFlagReason.MISSING_CONTEXT)
                                    continue
                                }
                                matchProperty(prop, properties, knownAbsentKeys)
                            }
                        }
                    } catch (e: InconclusiveMatchException) {
                        inconclusiveReason = pickUnresolvedReason(inconclusiveReason, e.reason)
                        continue
                    } catch (e: Exception) {
                        // An earlier inconclusive filter already stops this condition, so an unexpected
                        // error in a later filter must not fail the whole flag.
                        if (inconclusiveReason == null) throw e
                        config.logger.log("Failed to compute property ${prop.key} locally: ${e.message}")
                        break
                    }

                if (!matches) {
                    return ConditionMatch.NO_MATCH
                }
            }

            inconclusiveReason?.let {
                throw InconclusiveMatchException("Can't determine if a condition of flag '${featureFlag.key}' matches", it)
            }

            // All properties matched, check rollout
            if (rolloutPercentage == null && !missingDeviceId) {
                return ConditionMatch.MATCH
            }
        }

        if (missingDeviceId) {
            throw InconclusiveMatchException(
                "Can't bucket a device-bucketed condition of flag '${featureFlag.key}' without a device id",
                PostHogUnresolvedFlagReason.MISSING_CONTEXT,
            )
        }

        // Check rollout percentage
        if (rolloutPercentage != null && hash(
                featureFlag.key,
                bucketingValue,
            ) > (rolloutPercentage / 100.0)
        ) {
            return ConditionMatch.OUT_OF_ROLLOUT
        }

        return ConditionMatch.MATCH
    }

    /**
     * Evaluates [flag] from the top-level [context]: a group-aggregated flag reads its group's key,
     * properties and known-absent keys, and is false when that group is not supplied. Any other
     * flag reads the person's.
     */
    fun computeFlag(
        flag: FlagDefinition,
        context: FlagEvaluationContext,
        cohortProperties: Map<String, PropertyGroup>,
        flagsByKey: Map<String, FlagDefinition>,
        evaluationCache: MutableMap<String, Any?>,
    ): Any? {
        val entered = context.inProgressFlags.add(flag.key)
        try {
            return computeFlagInProgress(flag, context, cohortProperties, flagsByKey, evaluationCache)
        } finally {
            if (entered) context.inProgressFlags.remove(flag.key)
        }
    }

    private fun computeFlagInProgress(
        flag: FlagDefinition,
        context: FlagEvaluationContext,
        cohortProperties: Map<String, PropertyGroup>,
        flagsByKey: Map<String, FlagDefinition>,
        evaluationCache: MutableMap<String, Any?>,
    ): Any? {
        if (!flag.active) {
            return false
        }

        // Experience continuity outranks every other reason, as in the load-time warning.
        if (flag.ensureExperienceContinuity) {
            throw InconclusiveMatchException(
                "Flag \"${flag.key}\" has experience continuity enabled",
                PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY,
            )
        }

        // Enrollment is a person property, so a group-aggregated flag reads it from the person
        // properties, before any group is resolved.
        if (flag.filters.featureEnrollment && !isEnrollmentKnownAbsent(flag, context)) {
            return matchFeatureEnrollment(flag, context.personProperties)
        }

        val aggregationGroupIndex = flag.filters.aggregationGroupTypeIndex
        val knownAbsent = context.knownAbsent
        if (aggregationGroupIndex == null) {
            val holdoutBucketingValue = if (isDeviceBucketed(flag)) context.deviceId else context.distinctId
            if (holdoutBucketingValue == null && hasHoldout(flag)) {
                // Even a full holdout needs the device ID, as a group flag's holdout needs its group key.
                throwMissingHoldoutIdentity(
                    flag,
                    "Can't compute the holdout of device-bucketed flag '${flag.key}' without a device ID",
                    context,
                    cohortProperties,
                    flagsByKey,
                )
            }
            val holdoutVariant = holdoutBucketingValue?.let { holdoutVariant(flag, it) }
            return holdoutVariant ?: matchFeatureFlagProperties(
                flag,
                context.distinctId,
                context.personProperties,
                cohortProperties,
                flagsByKey,
                evaluationCache,
                KnownAbsentKeyScope.person(knownAbsent?.person.orEmpty()),
                context,
            )
        }

        val groupTypeName = context.groupTypeMapping?.get(aggregationGroupIndex.toString())
        if (groupTypeName == null) {
            config.logger.log("Unknown group type index $aggregationGroupIndex for flag '${flag.key}'")
            throw InconclusiveMatchException(
                "Flag has unknown group type index",
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

        val groupKey = context.groups?.get(groupTypeName)
        if (groupKey.isNullOrEmpty() && hasHoldout(flag)) {
            // The flags service hashes the missing key for the holdout, which can't be reproduced locally.
            throwMissingHoldoutIdentity(
                flag,
                "Can't compute the holdout of group flag '${flag.key}' without group '$groupTypeName'",
                context,
                cohortProperties,
                flagsByKey,
            )
        }
        if (groupKey.isNullOrEmpty()) {
            // Group not provided, or an empty key the flags service treats as none - flag is off, don't failover to API
            config.logger.log("Can't compute group flag '${flag.key}' without group '$groupTypeName'")
            return false
        }
        return holdoutVariant(flag, groupKey) ?: matchFeatureFlagProperties(
            flag,
            groupKey,
            context.groupProperties?.get(groupTypeName).orEmpty(),
            cohortProperties,
            flagsByKey,
            evaluationCache,
            KnownAbsentKeyScope.group(knownAbsent?.forGroupType(groupTypeName).orEmpty(), aggregationGroupIndex),
            context,
        )
    }

    // A holdout above 0% excludes part of the aggregation before the conditions. A missing or
    // malformed holdout is read as none.
    private fun hasHoldout(flag: FlagDefinition): Boolean = holdoutPercentage(flag) > 0.0

    // The flags service clamps the exclusion percentage instead of rejecting it.
    private fun holdoutPercentage(flag: FlagDefinition): Double = (flag.filters.holdout?.exclusionPercentage ?: 0.0).coerceIn(0.0, 100.0)

    /**
     * `holdout-<id>` when the flag-level [bucketingValue] is held out, or null to continue with the
     * release conditions. A 100% holdout holds out everyone without hashing; otherwise membership is
     * inclusive: `hash <= percentage / 100`.
     */
    private fun holdoutVariant(
        flag: FlagDefinition,
        bucketingValue: String,
    ): String? {
        val holdout = flag.filters.holdout ?: return null
        val percentage = holdoutPercentage(flag)
        if (percentage < 100.0 && holdoutHash(bucketingValue) > percentage / 100.0) {
            return null
        }
        return "holdout-${holdout.id}"
    }

    // A holdout without the identity it hashes is missing context, unless the flag's definition alone
    // carries a reason that outranks it.
    private fun throwMissingHoldoutIdentity(
        flag: FlagDefinition,
        message: String,
        context: FlagEvaluationContext,
        cohortProperties: Map<String, PropertyGroup>,
        flagsByKey: Map<String, FlagDefinition>,
    ): Nothing {
        val definitionReason =
            try {
                definitionUnresolvedReason(flag, flagsByKey, context.groupTypeMapping.orEmpty(), cohortProperties)
            } catch (e: Exception) {
                // A malformed definition must not stop the flag from falling back.
                null
            }
        throw InconclusiveMatchException(message, pickUnresolvedReason(definitionReason, PostHogUnresolvedFlagReason.MISSING_CONTEXT))
    }

    // Like the flags service: `holdout-<value>` without the flag key, separator or salt, so one identity
    // lands in the same holdout population on every flag.
    private fun holdoutHash(bucketingValue: String): Double = sha1Fraction("holdout-$bucketingValue")

    /**
     * Main evaluation function to match feature flag properties
     * Returns the flag value (true, false, or variant key)
     *
     * [properties] are the aggregation's: a group's for a group flag. The person's properties,
     * for the enrollment of an early-access flag, come from [context], else from [properties].
     */
    fun matchFeatureFlagProperties(
        flag: FlagDefinition,
        distinctId: String,
        properties: Map<String, Any?>,
        cohortProperties: Map<String, PropertyGroup> = emptyMap(),
        flagsByKey: Map<String, FlagDefinition>? = null,
        evaluationCache: MutableMap<String, Any?>? = null,
        knownAbsentKeys: KnownAbsentKeyScope = KnownAbsentKeyScope.NONE,
        context: FlagEvaluationContext? = null,
    ): Any? {
        if (flag.ensureExperienceContinuity) {
            throw InconclusiveMatchException(
                "Flag \"${flag.key}\" has experience continuity enabled",
                PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY,
            )
        }

        if (flag.filters.featureEnrollment && !isEnrollmentKnownAbsent(flag, context)) {
            return matchFeatureEnrollment(flag, context?.personProperties ?: properties)
        }

        val flagConditions = flag.filters.groups ?: emptyList()
        var inconclusiveReason: PostHogUnresolvedFlagReason? = null

        // Get variant keys for validation
        val flagVariants = flag.filters.multivariate?.variants ?: emptyList()
        val validVariantKeys = flagVariants.map { it.key }.toSet()

        // Group-aggregated flags hash the group key passed as distinctId; person flags may bucket on the device.
        val deviceBucketed = flag.filters.aggregationGroupTypeIndex == null && isDeviceBucketed(flag)
        val bucketingValue = if (deviceBucketed) context?.deviceId else distinctId

        // A device-bucketed person condition is not bucketed on another identifier: without a device ID,
        // each one whose filters match is missing context, whatever its rollout or variants. Its filters
        // are still read first, so a filter mismatch or a higher definition reason decides it.
        val missingDeviceId = deviceBucketed && bucketingValue == null

        // Condition groups are ordered alternatives, evaluated in the order they are stored, as
        // /flags does: a group with a variant override is not moved ahead of earlier groups.
        for (condition in flagConditions) {
            val outcome =
                try {
                    evaluateCondition(
                        flag,
                        distinctId,
                        condition,
                        properties,
                        cohortProperties,
                        flagsByKey,
                        evaluationCache,
                        knownAbsentKeys,
                        context,
                        bucketingValue ?: distinctId,
                        missingDeviceId,
                    )
                } catch (e: InconclusiveMatchException) {
                    inconclusiveReason = pickUnresolvedReason(inconclusiveReason, e.reason)
                    continue
                }
            when (outcome) {
                ConditionMatch.MATCH -> {
                    val variantOverride = condition.variant
                    val variant =
                        if (variantOverride != null && variantOverride in validVariantKeys) {
                            variantOverride
                        } else {
                            getMatchingVariant(flag, bucketingValue ?: distinctId)
                        }
                    return variant ?: true
                }
                // With early_exit, a group whose filters all match but whose rollout excludes the
                // user decides the flag: later groups are not evaluated. An earlier inconclusive
                // group still wins below, so the flag falls back instead of returning false.
                ConditionMatch.OUT_OF_ROLLOUT -> if (flag.filters.earlyExit) break
                ConditionMatch.NO_MATCH -> {}
            }
        }

        inconclusiveReason?.let {
            throw InconclusiveMatchException("Can't determine if feature flag is enabled or not with given properties", it)
        }

        // We can only return False when either all conditions are False, or no condition was inconclusive
        return false
    }

    private fun isDeviceBucketed(flag: FlagDefinition): Boolean =
        (flag.bucketingIdentifier ?: flag.filters.bucketingIdentifier) == "device_id"

    // A listed enrollment key means not enrolled, even over a supplied value, so the flag goes
    // through holdouts and release conditions like for any person without the enrollment.
    private fun isEnrollmentKnownAbsent(
        flag: FlagDefinition,
        context: FlagEvaluationContext?,
    ): Boolean = context?.knownAbsent?.person?.contains(enrollmentKey(flag)) == true

    private fun enrollmentKey(flag: FlagDefinition): String = "\$feature_enrollment/${flag.key}"

    /**
     * An early-access feature flag returns the person's enrollment at once: `true` or `"true"`
     * means enrolled, and any other value that was passed, `null` included, means opted out.
     * Without the enrollment property the flag can't be resolved locally.
     */
    fun matchFeatureEnrollment(
        flag: FlagDefinition,
        personProperties: Map<String, Any?>,
    ): Boolean {
        val enrollmentKey = enrollmentKey(flag)
        if (!personProperties.containsKey(enrollmentKey)) {
            throw InconclusiveMatchException(
                "Flag has feature enrollment and '$enrollmentKey' was not passed",
                PostHogUnresolvedFlagReason.MISSING_CONTEXT,
            )
        }
        val enrollment = personProperties[enrollmentKey]
        return enrollment == true || enrollment == "true"
    }

    /**
     * Evaluate a flag dependency property. Each flag in the chain is evaluated from the top-level
     * [context] like a standalone flag, with its own aggregation, bucketing identifier and
     * properties. Without a context, the dependency sees only [distinctId] and [properties] as
     * person inputs.
     */
    fun evaluateFlagDependency(
        property: FlagProperty,
        flagsByKey: Map<String, FlagDefinition>,
        evaluationCache: MutableMap<String, Any?>,
        distinctId: String,
        properties: Map<String, Any?>,
        cohortProperties: Map<String, PropertyGroup>,
        context: FlagEvaluationContext? = null,
    ): Boolean {
        val dependencyContext =
            context
                ?: FlagEvaluationContext(
                    distinctId = distinctId,
                    groups = null,
                    personProperties = properties,
                    groupProperties = null,
                    knownAbsent = null,
                    groupTypeMapping = null,
                )
        // A definition problem outranks whatever the chain evaluates to, so check it first.
        assertDependencySupported(property)
        val dependencyChain = property.dependencyChain.orEmpty()

        dependencyChain.firstOrNull { it !in flagsByKey }?.let { missing ->
            // Missing flag dependency - cannot evaluate locally
            throw InconclusiveMatchException(
                "Cannot evaluate flag dependency '$missing' - flag not found in local flags",
                // No entry can exist for an unloaded dependency, so the definition itself is the cause.
                PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
            )
        }

        // Like the flags service, only the referenced flag is evaluated, with full flag evaluation. Its own
        // conditions evaluate the flags they depend on, so a flag it skips, such as the release conditions of
        // an enrollment flag, never decides the comparison.
        val depFlagKey = property.key
        val actualValue =
            if (evaluationCache.containsKey(depFlagKey)) {
                evaluationCache[depFlagKey]
                    ?: throw InconclusiveMatchException(
                        "Flag dependency '$depFlagKey' was previously inconclusive",
                        PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                    )
            } else {
                computeDependency(depFlagKey, flagsByKey, evaluationCache, cohortProperties, dependencyContext)
            }

        val expectedValue = property.propertyValue ?: return true
        // assertDependencySupported already rejected every operator but flag_evaluates_to.
        return matchesDependencyValue(expectedValue, actualValue)
    }

    /**
     * Computes the dependency [depFlagKey] and caches its result, or its failure as null. A result computed
     * while a cycle cut off a dependency below it isn't kept. One computed while the depth limit or the
     * evaluation budget cut off a dependency below it is kept apart with the depth it was reached at, until a
     * flag cut off below it is cached. A value is kept per depth and reused only at that depth, where evaluating
     * the flag again would give the same result. A failure is kept at the shallowest depth that failed and
     * reused there or deeper, a conservative approximation that keeps the work linear: deeper, more of the chain
     * is cut off, so the flag stays inconclusive and defers to the server.
     */
    private fun computeDependency(
        depFlagKey: String,
        flagsByKey: Map<String, FlagDefinition>,
        evaluationCache: MutableMap<String, Any?>,
        cohortProperties: Map<String, PropertyGroup>,
        context: FlagEvaluationContext,
    ): Any {
        val depFlag =
            flagsByKey[depFlagKey]
                ?: throw InconclusiveMatchException(
                    "Cannot evaluate flag dependency '$depFlagKey' - flag not found in local flags",
                    PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION,
                )
        val entryDepth = context.dependencyDepth
        // A malformed chain that leads back to a flag being evaluated can't recurse.
        if (depFlagKey in context.inProgressFlags) {
            context.cycleHits++
            throw InconclusiveMatchException(
                "Flag dependency '$depFlagKey' leads back to itself",
                PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
            )
        }
        val depthCutOff =
            when {
                // Deeper chains are inconclusive, so a long chain can't exhaust the stack.
                entryDepth >= maxDependencyDepth ->
                    "Flag dependency chain for '$depFlagKey' is deeper than $maxDependencyDepth"
                context.dependencyEvaluations >= MAX_DEPENDENCY_EVALUATIONS ->
                    "Evaluated more than $MAX_DEPENDENCY_EVALUATIONS flag dependencies"
                else -> null
            }
        if (depthCutOff != null) {
            context.depthLimitHits++
            context.depthLimitedKeys.add(depFlagKey)
            throw InconclusiveMatchException(depthCutOff, PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY)
        }
        // Reusing a failure at the same or deeper depth stays conservatively inconclusive and keeps the work
        // linear; a value is reused only at the exact same depth, where re-evaluation would give the same result.
        val depthLimitedValue = context.depthLimitedValues[depFlagKey to entryDepth]
        if (depthLimitedValue != null && depthLimitedValue.resolutionVersion == context.resolutionVersion) {
            context.depthLimitHits++
            return dependencyValue(depFlagKey, depthLimitedValue.value)
        }
        val depthLimitedFailure = context.depthLimitedFailures[depFlagKey]
        if (depthLimitedFailure != null &&
            depthLimitedFailure.resolutionVersion == context.resolutionVersion &&
            entryDepth >= depthLimitedFailure.entryDepth
        ) {
            context.depthLimitHits++
            throw depthLimitedFailure.failure
        }

        context.dependencyEvaluations++
        val cycleHitsBefore = context.cycleHits
        val depthLimitHitsBefore = context.depthLimitHits
        val resolutionVersionBefore = context.resolutionVersion
        context.dependencyDepth++
        val value: Any?
        try {
            value = computeFlag(depFlag, context, cohortProperties, flagsByKey, evaluationCache)
        } catch (e: InconclusiveMatchException) {
            val failure =
                InconclusiveMatchException(
                    "Cannot evaluate flag dependency '$depFlagKey': ${e.message}",
                    PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
                    e,
                )
            if (context.cycleHits == cycleHitsBefore) {
                if (context.depthLimitHits == depthLimitHitsBefore) {
                    cacheDependency(depFlagKey, null, evaluationCache, context)
                } else {
                    // A failure stored for this flag wasn't reused here, so it's from another version or deeper.
                    context.depthLimitedFailures[depFlagKey] = DepthLimitedFailure(entryDepth, resolutionVersionBefore, failure)
                    context.depthLimitedKeys.add(depFlagKey)
                }
            }
            throw failure
        } finally {
            context.dependencyDepth--
        }
        if (context.cycleHits == cycleHitsBefore) {
            if (context.depthLimitHits == depthLimitHitsBefore) {
                cacheDependency(depFlagKey, value, evaluationCache, context)
            } else {
                context.depthLimitedValues[depFlagKey to entryDepth] = DepthLimitedValue(resolutionVersionBefore, value)
                context.depthLimitedKeys.add(depFlagKey)
            }
        }
        return dependencyValue(depFlagKey, value)
    }

    private fun cacheDependency(
        depFlagKey: String,
        value: Any?,
        evaluationCache: MutableMap<String, Any?>,
        context: FlagEvaluationContext,
    ) {
        evaluationCache[depFlagKey] = value
        // A depth-limited result that ran out of depth at this flag may now resolve further.
        if (context.depthLimitedKeys.remove(depFlagKey)) {
            context.resolutionVersion++
        }
    }

    private fun dependencyValue(
        depFlagKey: String,
        value: Any?,
    ): Any =
        value
            ?: throw InconclusiveMatchException(
                "Flag dependency '$depFlagKey' evaluated to no value",
                PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
            )

    /**
     * Check if the actual flag value matches the expected dependency value
     *
     * This follows the same logic as the C# MatchesDependencyValue function:
     * - String variant case: check for exact match or boolean true
     * - Boolean case: must match expected boolean value
     */
    private fun matchesDependencyValue(
        expectedValue: Any?,
        actualValue: Any?,
    ): Boolean {
        // String variant case - check for exact match or boolean true
        if (actualValue is String && actualValue.isNotEmpty()) {
            return when (expectedValue) {
                is Boolean -> expectedValue // Any variant matches boolean true
                is String -> actualValue == expectedValue // Variants are case-sensitive
                else -> false
            }
        }

        // Boolean case - must match expected boolean value
        if (actualValue is Boolean && expectedValue is Boolean) {
            return actualValue == expectedValue
        }

        // Default case
        return false
    }
}
