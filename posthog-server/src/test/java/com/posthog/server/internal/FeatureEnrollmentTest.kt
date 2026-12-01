package com.posthog.server.internal

import com.posthog.PostHogConfig
import com.posthog.internal.FlagDefinition
import com.posthog.internal.PostHogApi
import com.posthog.server.PostHogUnresolvedFlagReason
import com.posthog.server.TestLogger
import com.posthog.server.createFlagsResponse
import com.posthog.server.createMockHttp
import com.posthog.server.createTestConfig
import com.posthog.server.jsonResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Early-access features: the person's opt-in in `$feature_enrollment/<flag key>` decides the flag
 * before holdouts and release conditions (sdk-specs local-feature-flag-evaluator,
 * local-feature-flag-enrollment.feature).
 *
 * @see https://github.com/PostHog/posthog/issues/138580
 */
internal class FeatureEnrollmentTest {
    private val enrollmentKey = "\$feature_enrollment/beta-feature"
    private val config = PostHogConfig(projectToken = "test-key")
    private val evaluator = FlagEvaluator(config)

    private fun betaFeature(
        filters: String = """"groups": [{"properties": [], "rollout_percentage": 100}]""",
        extra: String = "",
    ): String = """{"id": 1, "key": "beta-feature", "active": true, $extra "filters": {"feature_enrollment": true, $filters}}"""

    private fun parse(json: String): FlagDefinition = config.serializer.gson.fromJson(json, FlagDefinition::class.java)

    private fun evaluate(
        flag: String,
        properties: Map<String, Any?>,
    ): Any? = evaluator.matchFeatureFlagProperties(parse(flag), "user-123", properties)

    @Test
    fun `enrollment values decide before release conditions`() {
        val everyoneOff = """"groups": [{"properties": [], "rollout_percentage": 0}]"""
        val cases =
            listOf<Pair<Any?, Boolean>>(
                true to true,
                "true" to true,
                false to false,
                "false" to false,
                1 to false,
                0 to false,
                null to false,
                "True" to false,
                "" to false,
                emptyList<Any>() to false,
                emptyMap<String, Any>() to false,
            )
        for ((value, expected) in cases) {
            // Release conditions give the opposite answer, so only enrollment can produce `expected`.
            val filters = if (expected) everyoneOff else """"groups": [{"properties": [], "rollout_percentage": 100}]"""
            assertEquals(expected, evaluate(betaFeature(filters), mapOf(enrollmentKey to value)), "enrollment $value")
        }
    }

    @Test
    fun `missing enrollment is inconclusive`() {
        val error = assertFailsWith<InconclusiveMatchException> { evaluate(betaFeature(), emptyMap()) }
        assertEquals(PostHogUnresolvedFlagReason.MISSING_CONTEXT, error.reason)
    }

    @Test
    fun `experience continuity still wins`() {
        val flag = betaFeature(extra = """"ensure_experience_continuity": true,""")
        for (properties in listOf(mapOf(enrollmentKey to true), mapOf(enrollmentKey to false), emptyMap())) {
            val error = assertFailsWith<InconclusiveMatchException> { evaluate(flag, properties) }
            assertEquals(PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY, error.reason)
        }
    }

    @Test
    fun `a false or absent marker keeps ordinary targeting`() {
        for (marker in listOf(""""feature_enrollment": false,""", """"feature_enrollment": null,""", "")) {
            val groups = """"groups": [{"properties": [], "rollout_percentage": 100}]"""
            val flag = """{"id": 1, "key": "beta-feature", "active": true, "filters": {$marker $groups}}"""
            assertFalse(parse(flag).filters.featureEnrollment)
            assertEquals(true, evaluate(flag, emptyMap()))
        }
    }

    @Test
    fun `the definition check skips release conditions an enrollment flag never reads`() {
        // A static cohort that is not in the definitions: unsupported, but never read.
        val staticCohort = """"groups": [{"properties": [{"key": "id", "type": "cohort", "value": 123}], "rollout_percentage": 100}]"""
        val flag = parse(betaFeature(staticCohort))
        assertNull(evaluator.definitionUnresolvedReason(flag, mapOf("beta-feature" to flag), emptyMap(), emptyMap()))
        assertEquals(true, evaluate(betaFeature(staticCohort), mapOf(enrollmentKey to true)))
        assertEquals(false, evaluate(betaFeature(staticCohort), mapOf(enrollmentKey to false)))
    }

    @Test
    fun `a dependent flag uses the enrollment`() {
        val beta = parse(betaFeature(""""groups": [{"properties": [], "rollout_percentage": 0}]"""))
        val dependent =
            parse(
                """
                {"id": 2, "key": "dependent", "active": true, "filters": {"groups": [{"properties": [
                  {"key": "beta-feature", "type": "flag", "operator": "flag_evaluates_to", "value": true,
                   "dependency_chain": ["beta-feature"]}
                ], "rollout_percentage": 100}]}}
                """.trimIndent(),
            )
        val flags = mapOf("beta-feature" to beta, "dependent" to dependent)
        for (enrolled in listOf(true, false)) {
            assertEquals(
                enrolled,
                evaluator.matchFeatureFlagProperties(
                    dependent,
                    "user-123",
                    mapOf(enrollmentKey to enrolled),
                    flagsByKey = flags,
                    evaluationCache = mutableMapOf(),
                ),
            )
        }
    }

    private fun chained(
        key: String,
        vararg chain: String,
    ): String =
        """{"key": "$key", "type": "flag", "operator": "flag_evaluates_to", "value": true,
           "dependency_chain": [${chain.joinToString(",") { "\"$it\"" }}]}"""

    private fun dependentFlag(
        key: String,
        condition: String,
        withFallback: Boolean = false,
    ): FlagDefinition =
        parse(
            """
            {"id": 3, "key": "$key", "active": true, "filters": {"groups": [
              {"properties": [$condition], "rollout_percentage": 100}
              ${if (withFallback) """, {"properties": [], "rollout_percentage": 100}""" else ""}
            ]}}
            """.trimIndent(),
        )

    private fun baseFlag(
        properties: String = """[{"key": "region", "type": "person", "value": "USA", "operator": "exact"}]""",
        extra: String = "",
    ): FlagDefinition =
        parse(
            """
            {"id": 4, "key": "base", "active": true, $extra
             "filters": {"groups": [{"properties": $properties, "rollout_percentage": 100}]}}
            """.trimIndent(),
        )

    private fun betaOnBase(): FlagDefinition =
        parse(betaFeature(""""groups": [{"properties": [${chained("base", "base")}], "rollout_percentage": 100}]"""))

    private fun evaluateWith(
        flag: FlagDefinition,
        flags: List<FlagDefinition>,
        enrolled: Boolean,
    ): Any? =
        evaluator.matchFeatureFlagProperties(
            flag,
            "user-123",
            mapOf(enrollmentKey to enrolled),
            flagsByKey = flags.associateBy { it.key },
            evaluationCache = mutableMapOf(),
        )

    @Test
    fun `a skipped ancestor of an enrollment flag doesn't decide its dependents`() {
        val dependent = dependentFlag("dependent", chained("beta-feature", "base", "beta-feature"))
        for (base in listOf(baseFlag(), baseFlag(extra = """"ensure_experience_continuity": true,"""))) {
            assertEquals(true, evaluateWith(dependent, listOf(base, betaOnBase(), dependent), enrolled = true))
        }
        val inactiveBase = parse("""{"id": 4, "key": "base", "active": false, "filters": {"groups": []}}""")
        assertEquals(true, evaluateWith(dependent, listOf(inactiveBase, betaOnBase(), dependent), enrolled = true))
    }

    @Test
    fun `a skipped static-cohort ancestor keeps the dependent's fallback condition`() {
        val base = baseFlag(properties = """[{"key": "id", "type": "cohort", "value": 999}]""")
        val dependent = dependentFlag("dependent", chained("beta-feature", "base", "beta-feature"), withFallback = true)
        assertEquals(true, evaluateWith(dependent, listOf(base, betaOnBase(), dependent), enrolled = false))
    }

    @Test
    fun `transitive dependents of an enrollment flag resolve`() {
        val child = dependentFlag("child", chained("beta-feature", "base", "beta-feature"))
        val grandchild = dependentFlag("grandchild", chained("child", "base", "beta-feature", "child"))
        val flags = listOf(baseFlag(), betaOnBase(), child, grandchild)
        assertEquals(true, evaluateWith(child, flags, enrolled = true))
        assertEquals(true, evaluateWith(grandchild, flags, enrolled = true))
    }

    @Test
    fun `a missing definition anywhere in the chain stays unsupported`() {
        val dependent = dependentFlag("dependent", chained("beta-feature", "base", "beta-feature"))
        val error =
            assertFailsWith<InconclusiveMatchException> {
                evaluateWith(dependent, listOf(betaOnBase(), dependent), enrolled = true)
            }
        assertEquals(PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION, error.reason)
    }

    @Test
    fun `a dependency chain deeper than the limit is inconclusive instead of overflowing the stack`() {
        val depth = 5000
        val flags =
            (0..depth).map { i ->
                val conditions =
                    if (i == 0) {
                        "[]"
                    } else {
                        // Each flag lists only its parent, so the chain is deep without a quadratic definition.
                        "[${chained("flag-${i - 1}", "flag-${i - 1}")}]"
                    }
                parse(
                    """{"id": $i, "key": "flag-$i", "active": true,
                       "filters": {"groups": [{"properties": $conditions, "rollout_percentage": 100}]}}""",
                )
            }
        val error =
            assertFailsWith<InconclusiveMatchException> {
                evaluator.matchFeatureFlagProperties(
                    flags.last(),
                    "user-123",
                    emptyMap(),
                    flagsByKey = flags.associateBy { it.key },
                    evaluationCache = mutableMapOf(),
                )
            }
        assertEquals(PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY, error.reason)
    }

    private fun computeTopLevel(
        flag: FlagDefinition,
        flags: List<FlagDefinition>,
    ): Any? =
        evaluator.computeFlag(
            flag,
            FlagEvaluationContext("user-123", null, emptyMap(), null, null, null),
            emptyMap(),
            flags.associateBy { it.key },
            mutableMapOf(),
        )

    @Test
    fun `a malformed cycle back to the top-level flag doesn't re-enter it`() {
        // flag-a -> flag-b -> flag-a with non-empty chains, as only a corrupted cache payload can carry.
        val flagA =
            parse(
                """
                {"id": 1, "key": "flag-a", "active": true, "filters": {
                  "groups": [
                    {"properties": [${chained("flag-b", "flag-a", "flag-b")}], "rollout_percentage": 100, "variant": "primary"},
                    {"properties": [], "rollout_percentage": 100, "variant": "fallback"}
                  ],
                  "multivariate": {"variants": [{"key": "primary", "rollout_percentage": 50}, {"key": "fallback", "rollout_percentage": 50}]}}}
                """.trimIndent(),
            )
        val flagB = dependentFlag("flag-b", chained("flag-a", "flag-b", "flag-a"))
        // Re-entering flag-a would resolve it to "fallback", make flag-b true and flag-a "primary".
        assertEquals("fallback", computeTopLevel(flagA, listOf(flagA, flagB)))
    }

    @Test
    fun `a flag cut off by the depth limit still resolves from a shallower reference`() {
        val chain =
            (0..100).map { i ->
                val conditions = if (i == 0) "[]" else "[${chained("flag-${i - 1}", "flag-${i - 1}")}]"
                parse(
                    """{"id": $i, "key": "flag-$i", "active": true,
                       "filters": {"groups": [{"properties": $conditions, "rollout_percentage": 100}]}}""",
                )
            }
        // The first condition reaches flag-1 at the depth limit, the second one directly.
        val root =
            parse(
                """
                {"id": 1000, "key": "root", "active": true, "filters": {"groups": [
                  {"properties": [${chained("flag-100", "flag-100")}], "rollout_percentage": 100},
                  {"properties": [${chained("flag-1", "flag-1")}], "rollout_percentage": 100}
                ]}}
                """.trimIndent(),
            )
        assertEquals(true, computeTopLevel(root, chain + root))
    }

    @Test
    fun `a deep chain reached again from shorter paths resolves with linear work`() {
        // Each flag depends on the previous flag, or else the one before it, above a leaf that matches. The long
        // paths run out of depth, and the same flags are reached again from shorter paths.
        val count = 160
        val flags =
            (0 until count).map { i ->
                val conditions =
                    when (i) {
                        0 -> """[{"properties": [], "rollout_percentage": 100}]"""
                        1 -> """[{"properties": [${chained("flag-0", "flag-0")}], "rollout_percentage": 100}]"""
                        else ->
                            """[{"properties": [${chained("flag-${i - 1}", "flag-${i - 1}")}], "rollout_percentage": 100},
                                {"properties": [${chained("flag-${i - 2}", "flag-${i - 2}")}], "rollout_percentage": 100}]"""
                    }
                parse("""{"id": $i, "key": "flag-$i", "active": true, "filters": {"groups": $conditions}}""")
            }
        val context = FlagEvaluationContext("user-123", null, emptyMap(), null, null, null)

        val value = evaluator.computeFlag(flags.last(), context, emptyMap(), flags.associateBy { it.key }, mutableMapOf())

        assertEquals(true, value)
        // A flag that ran out of depth is evaluated again only from a shorter path, not once per path.
        assertTrue(context.dependencyEvaluations <= 5_000, "evaluations: ${context.dependencyEvaluations}")
    }

    private fun computeWithDepthLimit(
        maxDependencyDepth: Int,
        flag: FlagDefinition,
        flags: List<FlagDefinition>,
    ): Any? =
        FlagEvaluator(config, maxDependencyDepth = maxDependencyDepth).computeFlag(
            flag,
            FlagEvaluationContext("user-123", null, emptyMap(), null, null, null),
            emptyMap(),
            flags.associateBy { it.key },
            mutableMapOf(),
        )

    private fun flagEvaluatesTo(
        key: String,
        value: String,
    ): String =
        """{"key": "$key", "type": "flag", "operator": "flag_evaluates_to", "value": $value,
           "dependency_chain": ["$key"]}"""

    @Test
    fun `a fallback variant reached past the depth limit isn't reused by a shallower reference`() {
        val d = parse("""{"id": 1, "key": "d", "active": true, "filters": {$everyone}}""")
        // x is "a" when d resolves, and falls back to "b" when d is too deep on the path that reached x.
        val x =
            parse(
                """
                {"id": 2, "key": "x", "active": true, "filters": {
                  "groups": [
                    {"properties": [${flagEvaluatesTo("d", "true")}], "rollout_percentage": 100, "variant": "a"},
                    {"properties": [], "rollout_percentage": 100, "variant": "b"}
                  ],
                  "multivariate": {"variants": [{"key": "a", "rollout_percentage": 50}, {"key": "b", "rollout_percentage": 50}]}}}
                """.trimIndent(),
            )
        val p1 = dependentFlag("p1", flagEvaluatesTo("x", "\"c\""))
        // With a depth limit of 2, t reaches x through p1 first, too deep for d, then directly, within the limit.
        val t =
            parse(
                """
                {"id": 4, "key": "t", "active": true, "filters": {"groups": [
                  {"properties": [${flagEvaluatesTo("p1", "true")}], "rollout_percentage": 100},
                  {"properties": [${flagEvaluatesTo("x", "\"a\"")}], "rollout_percentage": 100}
                ]}}
                """.trimIndent(),
            )
        val flags = listOf(d, x, p1, t)

        assertEquals("a", computeWithDepthLimit(2, x, flags))
        assertEquals(true, computeWithDepthLimit(2, t, flags))
    }

    @Test
    fun `a chain that ran out of depth resolves at the same depth once its tail is cached`() {
        val c = parse("""{"id": 1, "key": "c", "active": true, "filters": {$everyone}}""")
        val b = dependentFlag("b", flagEvaluatesTo("c", "true"))
        val a = dependentFlag("a", flagEvaluatesTo("b", "true"))
        // The first condition runs out of depth at c, the second caches c without matching, and the third
        // reaches a again at the same depth, now within the limit.
        val root =
            parse(
                """
                {"id": 4, "key": "root", "active": true, "filters": {"groups": [
                  {"properties": [${flagEvaluatesTo("a", "true")}], "rollout_percentage": 100},
                  {"properties": [${flagEvaluatesTo("c", "false")}], "rollout_percentage": 100},
                  {"properties": [${flagEvaluatesTo("a", "true")}], "rollout_percentage": 100}
                ]}}
                """.trimIndent(),
            )

        assertEquals(true, computeWithDepthLimit(2, root, listOf(a, b, c, root)))
    }

    @Test
    fun `a depth-limited fallback value isn't reused at a deeper depth within the limit`() {
        val d = parse("""{"id": 1, "key": "d", "active": true, "filters": {$everyone}}""")
        // b is "b1" when d resolves, and falls back to "b2" when d is too deep on the path that reached b.
        val b =
            parse(
                """
                {"id": 2, "key": "b", "active": true, "filters": {
                  "groups": [
                    {"properties": [${flagEvaluatesTo("d", "true")}], "rollout_percentage": 100, "variant": "b1"},
                    {"properties": [], "rollout_percentage": 100, "variant": "b2"}
                  ],
                  "multivariate": {"variants": [{"key": "b1", "rollout_percentage": 50}, {"key": "b2", "rollout_percentage": 50}]}}}
                """.trimIndent(),
            )
        val x = dependentFlag("x", flagEvaluatesTo("b", "\"b2\""))
        val p1 = dependentFlag("p1", flagEvaluatesTo("x", "false"))
        val p2 = dependentFlag("p2", flagEvaluatesTo("x", "true"))
        val p3 = dependentFlag("p3", flagEvaluatesTo("p2", "true"))
        // With a depth limit of 3, x is true at depth 1 only because d was cut off below b. Through p3 and p2, x is
        // reached at depth 2, where b itself is cut off, so x and root are inconclusive.
        val root =
            parse(
                """
                {"id": 10, "key": "root", "active": true, "filters": {"groups": [
                  {"properties": [${flagEvaluatesTo("p1", "true")}], "rollout_percentage": 100},
                  {"properties": [${flagEvaluatesTo("p3", "true")}], "rollout_percentage": 100}
                ]}}
                """.trimIndent(),
            )

        val error =
            assertFailsWith<InconclusiveMatchException> {
                computeWithDepthLimit(3, root, listOf(d, b, x, p1, p2, p3, root))
            }
        assertEquals(PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY, error.reason)
    }

    @Test
    fun `a depth-limited fallback value isn't reused past the depth limit`() {
        val d = parse("""{"id": 1, "key": "d", "active": true, "filters": {$everyone}}""")
        val x =
            parse(
                """
                {"id": 2, "key": "x", "active": true, "filters": {
                  "groups": [
                    {"properties": [${flagEvaluatesTo("d", "true")}], "rollout_percentage": 100, "variant": "a"},
                    {"properties": [], "rollout_percentage": 100, "variant": "b"}
                  ],
                  "multivariate": {"variants": [{"key": "a", "rollout_percentage": 50}, {"key": "b", "rollout_percentage": 50}]}}}
                """.trimIndent(),
            )
        val p1 = dependentFlag("p1", flagEvaluatesTo("x", "\"a\""))
        val r = dependentFlag("r", flagEvaluatesTo("x", "\"b\""))
        val q = dependentFlag("q", flagEvaluatesTo("r", "true"))
        // With a depth limit of 2, x falls back to "b" at depth 1, then is reached through q and r at the limit.
        val root =
            parse(
                """
                {"id": 10, "key": "root", "active": true, "filters": {"groups": [
                  {"properties": [${flagEvaluatesTo("p1", "true")}], "rollout_percentage": 100},
                  {"properties": [${flagEvaluatesTo("q", "true")}], "rollout_percentage": 100}
                ]}}
                """.trimIndent(),
            )

        val error =
            assertFailsWith<InconclusiveMatchException> {
                computeWithDepthLimit(2, root, listOf(d, x, p1, r, q, root))
            }
        assertEquals(PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY, error.reason)
    }

    @Test
    fun `a flag whose own later condition caches a cut-off tail resolves on the next reference`() {
        val c = parse("""{"id": 1, "key": "c", "active": true, "filters": {$everyone}}""")
        val b = dependentFlag("b", flagEvaluatesTo("c", "true"))
        // With a depth limit of 2, a's first condition runs out of depth at c, its second caches c without matching,
        // and it falls back. Reached again at the same depth, a now resolves to "v1".
        val a =
            parse(
                """
                {"id": 3, "key": "a", "active": true, "filters": {
                  "groups": [
                    {"properties": [${flagEvaluatesTo("b", "true")}], "rollout_percentage": 100, "variant": "v1"},
                    {"properties": [${flagEvaluatesTo("c", "false")}], "rollout_percentage": 100, "variant": "v2"},
                    {"properties": [], "rollout_percentage": 100, "variant": "fallback"}
                  ],
                  "multivariate": {"variants": [
                    {"key": "v1", "rollout_percentage": 34},
                    {"key": "v2", "rollout_percentage": 33},
                    {"key": "fallback", "rollout_percentage": 33}
                  ]}}}
                """.trimIndent(),
            )
        val root =
            parse(
                """
                {"id": 4, "key": "root", "active": true, "filters": {"groups": [
                  {"properties": [${flagEvaluatesTo("a", "\"other\"")}], "rollout_percentage": 100},
                  {"properties": [${flagEvaluatesTo("a", "\"v1\"")}], "rollout_percentage": 100}
                ]}}
                """.trimIndent(),
            )

        assertEquals(true, computeWithDepthLimit(2, root, listOf(c, b, a, root)))
    }

    /** flag-0 matches everyone, and each flag-i above it depends on flag-(i - 1). */
    private fun linearChain(length: Int): List<FlagDefinition> =
        (0 until length).map { i ->
            val conditions = if (i == 0) "[]" else "[${chained("flag-${i - 1}", "flag-${i - 1}")}]"
            parse(
                """{"id": $i, "key": "flag-$i", "active": true,
                   "filters": {"groups": [{"properties": $conditions, "rollout_percentage": 100}]}}""",
            )
        }

    @Test
    fun `caching unrelated flags doesn't re-walk a chain that ran out of depth`() {
        val chain = linearChain(150)
        val unrelated =
            (0 until 120).map { i -> parse("""{"id": ${1000 + i}, "key": "unrelated-$i", "active": true, "filters": {$noOne}}""") }
        val leaf = parse("""{"id": 2000, "key": "leaf", "active": true, "filters": {$everyone}}""")
        val healthy = dependentFlag("healthy", flagEvaluatesTo("leaf", "true"))
        // Each unrelated flag is cached between two references to the chain, which ran out of depth. Re-walking the
        // chain each time would exhaust the evaluation budget before the last condition reaches healthy.
        val conditions =
            unrelated.flatMap { flag ->
                listOf(
                    """{"properties": [${flagEvaluatesTo("flag-149", "true")}], "rollout_percentage": 100}""",
                    """{"properties": [${flagEvaluatesTo(flag.key, "true")}], "rollout_percentage": 100}""",
                )
            } + """{"properties": [${flagEvaluatesTo("healthy", "true")}], "rollout_percentage": 100}"""
        val root =
            parse("""{"id": 3000, "key": "root", "active": true, "filters": {"groups": [${conditions.joinToString()}]}}""")
        val context = FlagEvaluationContext("user-123", null, emptyMap(), null, null, null)
        val flags = (chain + unrelated + leaf + healthy + root).associateBy { it.key }

        assertEquals(true, evaluator.computeFlag(root, context, emptyMap(), flags, mutableMapOf()))
        assertTrue(context.dependencyEvaluations <= 300, "evaluations: ${context.dependencyEvaluations}")
    }

    @Test
    fun `a chain deeper than the limit reached alternately from two depths is walked once per depth`() {
        // Each chain flag depends on the one below it, or else falls back to true, so the top resolves to true
        // whichever depth it's reached from.
        val chain =
            (0 until 150).map { i ->
                if (i == 0) {
                    parse("""{"id": $i, "key": "flag-0", "active": true, "filters": {$everyone}}""")
                } else {
                    dependentFlag("flag-$i", flagEvaluatesTo("flag-${i - 1}", "true"), withFallback = true)
                }
            }
        val alternations = 60
        val wrappers = (0 until alternations).map { i -> dependentFlag("wrapper-$i", flagEvaluatesTo("flag-149", "true")) }
        val leaf = parse("""{"id": 2000, "key": "leaf", "active": true, "filters": {$everyone}}""")
        val healthy = dependentFlag("healthy", flagEvaluatesTo("leaf", "true"))
        // The chain's top is reached directly, then through a wrapper one level deeper, and so on. Re-walking the
        // chain whenever the depth changes would exhaust the evaluation budget before the last condition.
        val conditions =
            wrappers.flatMap { wrapper ->
                listOf(
                    """{"properties": [${flagEvaluatesTo("flag-149", "false")}], "rollout_percentage": 100}""",
                    """{"properties": [${flagEvaluatesTo(wrapper.key, "false")}], "rollout_percentage": 100}""",
                )
            } + """{"properties": [${flagEvaluatesTo("healthy", "true")}], "rollout_percentage": 100}"""
        val root =
            parse("""{"id": 3000, "key": "root", "active": true, "filters": {"groups": [${conditions.joinToString()}]}}""")
        val context = FlagEvaluationContext("user-123", null, emptyMap(), null, null, null)
        val flags = (chain + wrappers + leaf + healthy + root).associateBy { it.key }

        assertEquals(true, evaluator.computeFlag(root, context, emptyMap(), flags, mutableMapOf()))
        assertTrue(context.dependencyEvaluations <= 1_000, "evaluations: ${context.dependencyEvaluations}")
    }

    @Test
    fun `a healthy dependent resolves in a bulk evaluation next to a chain deeper than the limit`() {
        // Definitions aren't ordered dependencies-first: the chain's top comes first, unrelated flags are
        // interleaved with it, and the healthy dependent comes last.
        val chain =
            (0 until 150).reversed().map { i ->
                val conditions = if (i == 0) "[]" else "[${flagEvaluatesTo("flag-${i - 1}", "true")}]"
                """{"id": $i, "key": "flag-$i", "active": true,
                   "filters": {"groups": [{"properties": $conditions, "rollout_percentage": 100}]}}"""
            }
        val unrelated = (0 until 150).map { i -> """{"id": ${1000 + i}, "key": "unrelated-$i", "active": true, "filters": {$noOne}}""" }
        val healthy =
            """
            {"id": 2001, "key": "healthy", "active": true, "filters": {"groups": [
              {"properties": [${flagEvaluatesTo("leaf", "true")}], "rollout_percentage": 100}
            ]}}
            """.trimIndent()
        val leaf = """{"id": 2000, "key": "leaf", "active": true, "filters": {$everyone}}"""
        val definitions = chain.zip(unrelated).flatMap { (link, other) -> listOf(link, other) } + healthy + leaf

        val (values, unresolved) = evaluateAll(*definitions.toTypedArray())

        assertEquals(true, values["healthy"])
        assertEquals(PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY, unresolved["flag-149"])
    }

    @Test(timeout = 30_000)
    fun `the number of dependency evaluations is bounded`() {
        // Each flag reads the one below it twice, so without caching cut-off results the work doubles per level.
        val ladder =
            (0..150).map { i ->
                val conditions =
                    if (i == 0) {
                        """[{"properties": [], "rollout_percentage": 100}]"""
                    } else {
                        val previous = chained("flag-${i - 1}", "flag-${i - 1}")
                        val condition = """{"properties": [$previous], "rollout_percentage": 100}"""
                        "[$condition, $condition]"
                    }
                parse("""{"id": $i, "key": "flag-$i", "active": true, "filters": {"groups": $conditions}}""")
            }
        val error = assertFailsWith<InconclusiveMatchException> { computeTopLevel(ladder.last(), ladder) }
        assertEquals(PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY, error.reason)
    }

    private fun groupFlagClient(
        rollout: Int,
        remoteEnabled: Boolean,
    ): Pair<PostHogFeatureFlags, okhttp3.mockwebserver.MockWebServer> {
        val definitions =
            """
            {"flags": [${betaFeature(
                """"aggregation_group_type_index": 0, "payloads": {"true": "{\"plan\":\"beta\"}"},
                "groups": [{"properties": [], "rollout_percentage": $rollout}]""",
            )}],
             "group_type_mapping": {"0": "company"}, "cohorts": {}}
            """.trimIndent()
        val server =
            createMockHttp(
                jsonResponse(definitions),
                jsonResponse(createFlagsResponse("beta-feature", enabled = remoteEnabled)),
            )
        val testConfig = createTestConfig(host = server.url("/").toString())
        val flags =
            PostHogFeatureFlags(
                testConfig,
                PostHogApi(testConfig),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )
        flags.loadFeatureFlagDefinitions()
        return flags to server
    }

    @Test
    fun `a group flag reads the person's enrollment without group context`() {
        val (flags, server) = groupFlagClient(rollout = 0, remoteEnabled = false)
        try {
            assertEquals(
                true,
                flags.getFeatureFlag("beta-feature", distinctId = "user-123", personProperties = mapOf(enrollmentKey to true)),
            )
            assertEquals(1, server.requestCount, "evaluated locally, no /flags request")
        } finally {
            flags.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `group properties can't turn a person's opt-out into enrollment`() {
        val (flags, server) = groupFlagClient(rollout = 100, remoteEnabled = true)
        try {
            assertEquals(
                false,
                flags.getFeatureFlag(
                    "beta-feature",
                    distinctId = "user-123",
                    groups = mapOf("company" to "acme"),
                    personProperties = mapOf(enrollmentKey to false),
                    groupProperties = mapOf("company" to mapOf(enrollmentKey to true)),
                ),
            )
            assertEquals(1, server.requestCount, "evaluated locally, no /flags request")
        } finally {
            flags.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `an enrolled flag has its payload and an opted-out one has none`() {
        val (flags, server) = groupFlagClient(rollout = 100, remoteEnabled = true)
        try {
            for ((enrolled, payload) in listOf(true to "{\"plan\":\"beta\"}", false to null)) {
                val properties = mapOf(enrollmentKey to enrolled)
                val result = flags.getFeatureFlagResult("beta-feature", "user-123", null, properties, null)
                assertEquals(enrolled, result?.enabled)
                assertEquals(payload, result?.payload)
            }
            assertEquals(1, server.requestCount, "evaluated locally, no /flags request")
        } finally {
            flags.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `missing enrollment falls back to flags even when release conditions match`() {
        val (flags, server) = groupFlagClient(rollout = 100, remoteEnabled = false)
        try {
            assertEquals(
                false,
                flags.getFeatureFlag("beta-feature", distinctId = "user-123", groups = mapOf("company" to "acme")),
            )
            assertEquals(2, server.requestCount, "fell back to /flags")
        } finally {
            flags.shutDown()
            server.shutdown()
        }
    }

    private val everyone = """"groups": [{"properties": [], "rollout_percentage": 100}]"""
    private val noOne = """"groups": [{"properties": [], "rollout_percentage": 0}]"""
    private val byCompany = """"aggregation_group_type_index": 0,"""
    private val control = """{"id": 9, "key": "control", "active": true, "filters": {$everyone}}"""

    private fun dependent(filters: String = ""): String =
        """
        {"id": 2, "key": "dependent", "active": true, "filters": {$filters "groups": [{"properties": [
          {"key": "beta-feature", "type": "flag", "operator": "flag_evaluates_to", "value": true,
           "dependency_chain": ["beta-feature"]}
        ], "rollout_percentage": 100}]}}
        """.trimIndent()

    /** Loads the flags and evaluates them all locally: values by key, then why the others have none. */
    private fun evaluateAll(
        vararg definitions: String,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
        cohorts: String = "{}",
        logger: TestLogger = TestLogger(),
    ): Pair<Map<String, Boolean>, Map<String, PostHogUnresolvedFlagReason>> {
        val server =
            createMockHttp(
                jsonResponse(
                    """
                    {"flags": [${definitions.joinToString()}], "group_type_mapping": {"0": "company"}, "cohorts": $cohorts}
                    """.trimIndent(),
                ),
            )
        val testConfig = createTestConfig(logger = logger, host = server.url("/").toString())
        val flags =
            PostHogFeatureFlags(
                testConfig,
                PostHogApi(testConfig),
                60000,
                100,
                localEvaluation = true,
                personalApiKey = "test-personal-key",
                pollerEnabled = false,
            )
        try {
            flags.loadFeatureFlagDefinitions()
            val result =
                flags.evaluateFlags(
                    distinctId = "user-123",
                    groups = groups,
                    personProperties = personProperties,
                    groupProperties = groupProperties,
                    flagKeys = null,
                    onlyEvaluateLocally = true,
                    disableGeoip = false,
                )
            assertEquals(1, server.requestCount, "only the definitions were requested")
            return result.flags.mapValues { it.value.enabled } to result.unresolvedFlags
        } finally {
            flags.shutDown()
            server.shutdown()
        }
    }

    @Test
    fun `a group flag depending on an enrollment flag reads the person's enrollment`() {
        val company = mapOf("company" to "acme")
        val cases =
            listOf(
                // The group has other properties, or the opposite enrollment.
                Triple(true, mapOf("plan" to "enterprise"), true),
                Triple(false, mapOf(enrollmentKey to true), false),
                Triple(true, mapOf(enrollmentKey to false), true),
            )
        for ((enrolled, group, expected) in cases) {
            val (values, unresolved) =
                evaluateAll(
                    betaFeature(noOne),
                    dependent(byCompany),
                    groups = company,
                    personProperties = mapOf(enrollmentKey to enrolled),
                    groupProperties = mapOf("company" to group),
                )
            assertEquals(mapOf("beta-feature" to expected, "dependent" to expected), values)
            assertEquals(emptyMap(), unresolved)
        }
    }

    @Test
    fun `a group flag depending on an enrollment flag through a cohort reads the person's enrollment`() {
        val viaCohort =
            """
            {"id": 3, "key": "via-cohort", "active": true, "filters": {$byCompany "groups": [{"properties": [
              {"key": "id", "type": "cohort", "value": 7}], "rollout_percentage": 100}]}}
            """.trimIndent()
        val (values, unresolved) =
            evaluateAll(
                betaFeature(noOne),
                viaCohort,
                groups = mapOf("company" to "acme"),
                personProperties = mapOf(enrollmentKey to false),
                groupProperties = mapOf("company" to mapOf(enrollmentKey to true)),
                cohorts =
                    """
                    {"7": {"type": "AND", "values": [{"type": "AND", "values": [
                      {"key": "beta-feature", "type": "flag", "operator": "flag_evaluates_to", "value": true,
                       "dependency_chain": ["beta-feature"]}]}]}}
                    """.trimIndent(),
            )
        assertEquals(mapOf("beta-feature" to false, "via-cohort" to false), values)
        assertEquals(emptyMap(), unresolved)
    }

    @Test
    fun `a group enrollment flag with experience continuity stays unresolved without groups`() {
        val (values, unresolved) =
            evaluateAll(
                betaFeature("$byCompany $everyone", extra = """"ensure_experience_continuity": true,"""),
                personProperties = mapOf(enrollmentKey to true),
            )
        assertEquals(emptyMap(), values)
        assertEquals(mapOf("beta-feature" to PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY), unresolved)
    }

    @Test
    fun `missing enrollment leaves only the flag and its dependents unresolved`() {
        val (values, unresolved) = evaluateAll(betaFeature(), dependent(), control)
        assertEquals(mapOf("control" to true), values)
        assertEquals(
            mapOf(
                "beta-feature" to PostHogUnresolvedFlagReason.MISSING_CONTEXT,
                "dependent" to PostHogUnresolvedFlagReason.UNRESOLVED_DEPENDENCY,
            ),
            unresolved,
        )
    }

    @Test
    fun `group properties don't stand in for a missing enrollment`() {
        val (values, unresolved) =
            evaluateAll(
                betaFeature("$byCompany $everyone"),
                groups = mapOf("company" to "acme"),
                groupProperties = mapOf("company" to mapOf(enrollmentKey to true)),
            )
        assertEquals(emptyMap(), values)
        assertEquals(mapOf("beta-feature" to PostHogUnresolvedFlagReason.MISSING_CONTEXT), unresolved)
    }

    @Test
    fun `an enrollment flag with a static cohort only misses context and isn't warned about`() {
        val logger = TestLogger()
        val staticCohort = """"groups": [{"properties": [{"key": "id", "type": "cohort", "value": 123}], "rollout_percentage": 100}]"""
        val (_, unresolved) = evaluateAll(betaFeature(staticCohort), logger = logger)
        assertEquals(mapOf("beta-feature" to PostHogUnresolvedFlagReason.MISSING_CONTEXT), unresolved)
        assertEquals(emptyList<String>(), logger.warnings.toList())
    }

    @Test
    fun `an inactive enrollment flag is off whatever was passed`() {
        val inactive = betaFeature().replace(""""active": true""", """"active": false""")
        for (properties in listOf(mapOf(enrollmentKey to true), null)) {
            val (values, unresolved) = evaluateAll(inactive, personProperties = properties)
            assertEquals(mapOf("beta-feature" to false), values)
            assertEquals(emptyMap(), unresolved)
        }
    }
}
