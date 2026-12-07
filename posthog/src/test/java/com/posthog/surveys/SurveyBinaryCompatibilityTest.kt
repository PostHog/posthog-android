package com.posthog.surveys

import org.junit.Test
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class SurveyBinaryCompatibilityTest {
    private val legacyParameterTypes =
        arrayOf(
            String::class.java, String::class.java, SurveyType::class.java, List::class.java,
            String::class.java, List::class.java, String::class.java, String::class.java,
            String::class.java, SurveyConditions::class.java, SurveyAppearance::class.java,
            Integer::class.java, Date::class.java, Date::class.java, Date::class.java,
            SurveySchedule::class.java, Map::class.java,
        )

    private fun legacyArguments(): Array<Any?> =
        arrayOf(
            "survey", "Survey", SurveyType.POPOVER, emptyList<SurveyQuestion>(),
            "Description", null, "linked", "targeting", "internal", null, null, 7,
            Date(
                101,
            ),
            Date(202), Date(303), null, emptyMap<String, SurveyTranslation>(),
        )

    @Test
    fun `display survey legacy constructor and copy preserve resume index`() {
        val types =
            arrayOf(
                String::class.java,
                String::class.java,
                List::class.java,
                PostHogDisplaySurveyAppearance::class.java,
                Date::class.java,
                Date::class.java,
            )
        val constructor = PostHogDisplaySurvey::class.java.getDeclaredConstructor(*types)
        val original =
            constructor.newInstance(
                "id",
                "name",
                emptyList<PostHogDisplaySurveyQuestion>(),
                PostHogDisplaySurveyAppearance(),
                Date(404),
                Date(505),
            )
        assertEquals(Date(404), original.startDate)
        assertEquals(Date(505), original.endDate)
        assertEquals(0, original.initialQuestionIndex)
        val resumed = original.copy(initialQuestionIndex = 2)
        assertEquals(2, resumed.copy(name = "Updated").initialQuestionIndex)
        val defaultCopy =
            PostHogDisplaySurvey::class.java.getDeclaredMethod(
                "copy\$default",
                PostHogDisplaySurvey::class.java,
                *types,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        val copied =
            defaultCopy.invoke(
                null, resumed, null, "Mixed name", null, null,
                Date(
                    606,
                ),
                null, 63 xor (1 shl 1) xor (1 shl 4), null,
            ) as PostHogDisplaySurvey
        assertEquals(resumed.copy(name = "Mixed name", startDate = Date(606)), copied)
    }

    @Test
    fun `legacy constructor and its Kotlin defaults remain callable`() {
        val constructor = Survey::class.java.getDeclaredConstructor(*legacyParameterTypes)
        val survey = constructor.newInstance(*legacyArguments())
        assertEquals("survey", survey.id)
        assertEquals(
            listOf("Description", "linked", "targeting", "internal"),
            listOf(survey.description, survey.linkedFlagKey, survey.targetingFlagKey, survey.internalTargetingFlagKey),
        )
        assertEquals(7, survey.currentIteration)
        assertEquals(listOf(Date(101), Date(202), Date(303)), listOf(survey.currentIterationStartDate, survey.startDate, survey.endDate))
        assertEquals(null, survey.enablePartialResponses)

        val defaultConstructor =
            Survey::class.java.getDeclaredConstructor(
                *legacyParameterTypes,
                Int::class.javaPrimitiveType,
                Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"),
            )
        val withDefaults = defaultConstructor.newInstance(*legacyArguments(), 1 shl 16, null)
        assertEquals(survey.copy(translations = null), withDefaults)
    }

    @Test
    fun `legacy copy and Kotlin default copy preserve partial responses`() {
        val survey =
            Survey::class.java.getDeclaredConstructor(
                *legacyParameterTypes,
            ).newInstance(*legacyArguments()).copy(enablePartialResponses = true)
        assertEquals(true, survey.copy(name = "Renamed").enablePartialResponses)
        assertEquals(false, survey.copy(enablePartialResponses = false).enablePartialResponses)
        val copy = Survey::class.java.getDeclaredMethod("copy", *legacyParameterTypes)
        val copied = copy.invoke(survey, *legacyArguments()) as Survey
        assertEquals(survey, copied)
        assertTrue(copied.enablePartialResponses == true)

        val defaultCopy =
            Survey::class.java.getDeclaredMethod(
                "copy\$default",
                Survey::class.java,
                *legacyParameterTypes,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        val copiedWithDefaults =
            defaultCopy.invoke(
                null,
                survey,
                *legacyArguments().apply {
                    this[1] = "Mixed name"
                    this[4] = "New description"
                },
                ((1 shl 17) - 1) xor (1 shl 1) xor (1 shl 4),
                null,
            ) as Survey
        assertEquals(survey.copy(name = "Mixed name", description = "New description"), copiedWithDefaults)
    }

    private val displayAppearanceLegacyTypes: Array<Class<*>> =
        arrayOf<Class<*>>(String::class.java) +
            Array(12) { String::class.java } +
            arrayOf(
                java.lang.Double::class.java, Boolean::class.javaPrimitiveType!!, String::class.java, String::class.java,
                PostHogDisplaySurveyTextContentType::class.java, String::class.java, Boolean::class.javaPrimitiveType!!,
                String::class.java, String::class.java, PostHogDisplaySurveyTextContentType::class.java, String::class.java,
            )

    private val surveyAppearanceLegacyTypes: Array<Class<*>> =
        arrayOf<Class<*>>(SurveyAppearancePosition::class.java) +
            Array(12) { String::class.java } +
            arrayOf<Class<*>>(
                java.lang.Boolean::class.java, java.lang.Boolean::class.java, java.lang.Boolean::class.java,
                String::class.java, String::class.java, SurveyTextContentType::class.java, String::class.java,
                String::class.java, String::class.java, java.lang.Boolean::class.java, java.lang.Double::class.java,
                SurveyAppearanceWidgetType::class.java, String::class.java, String::class.java, String::class.java,
                java.lang.Boolean::class.java, String::class.java, String::class.java, SurveyTextContentType::class.java,
                String::class.java,
            )

    private val translationLegacyTypes: Array<Class<*>> = Array(7) { String::class.java }

    private fun defaultMarker(): Class<*> = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")

    @Test
    fun `display appearance legacy constructor and copy remain callable`() {
        val arguments = arrayOfNulls<Any?>(24)
        arguments[0] = "Font"
        arguments[14] = true
        arguments[19] = false
        val original =
            PostHogDisplaySurveyAppearance::class.java.getDeclaredConstructor(*displayAppearanceLegacyTypes)
                .newInstance(*arguments)
        assertEquals("Font", original.fontFamily)
        assertEquals(true, original.displayThankYouMessage)
        assertEquals(null, original.skipButtonText)

        val withSkip = original.copy(skipButtonText = "Skip")
        val copy = PostHogDisplaySurveyAppearance::class.java.getDeclaredMethod("copy", *displayAppearanceLegacyTypes)
        val copied = copy.invoke(withSkip, *arguments) as PostHogDisplaySurveyAppearance
        assertEquals("Skip", copied.skipButtonText)
        assertEquals(withSkip, copied)

        val defaultConstructor =
            PostHogDisplaySurveyAppearance::class.java.getDeclaredConstructor(
                *displayAppearanceLegacyTypes,
                Int::class.javaPrimitiveType,
                defaultMarker(),
            )
        val fontOnly =
            arrayOfNulls<Any?>(24).apply {
                this[0] = "Font"
                this[14] = false
                this[19] = false
            }
        val withDefaults = defaultConstructor.newInstance(*fontOnly, ((1 shl 24) - 1) xor 1, null)
        assertEquals(PostHogDisplaySurveyAppearance(fontFamily = "Font"), withDefaults)

        val defaultCopy =
            PostHogDisplaySurveyAppearance::class.java.getDeclaredMethod(
                "copy\$default",
                PostHogDisplaySurveyAppearance::class.java,
                *displayAppearanceLegacyTypes,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        val overrides =
            arrayOfNulls<Any?>(24).apply {
                this[2] = "#111"
                this[14] = false
                this[19] = false
            }
        val copiedWithDefaults =
            defaultCopy.invoke(null, withSkip, *overrides, ((1 shl 24) - 1) xor (1 shl 2), null) as PostHogDisplaySurveyAppearance
        assertEquals(withSkip.copy(borderColor = "#111"), copiedWithDefaults)
        assertEquals("Skip", copiedWithDefaults.skipButtonText)
    }

    @Test
    fun `survey appearance legacy constructor and copy remain callable`() {
        val arguments = arrayOfNulls<Any?>(33)
        arguments[20] = "#000"
        val original =
            SurveyAppearance::class.java.getDeclaredConstructor(*surveyAppearanceLegacyTypes).newInstance(*arguments)
        assertEquals("#000", original.borderColor)
        assertEquals(null, original.skipButtonText)

        val withSkip = original.copy(skipButtonText = "Skip")
        val copy = SurveyAppearance::class.java.getDeclaredMethod("copy", *surveyAppearanceLegacyTypes)
        val copied = copy.invoke(withSkip, *arguments) as SurveyAppearance
        assertEquals("Skip", copied.skipButtonText)
        assertEquals(withSkip, copied)

        val defaultConstructor =
            SurveyAppearance::class.java.getDeclaredConstructor(
                *surveyAppearanceLegacyTypes,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                defaultMarker(),
            )
        val withDefaults = defaultConstructor.newInstance(*arguments, 15 shl 28, 1, null)
        assertEquals(original, withDefaults)

        val defaultCopy =
            SurveyAppearance::class.java.getDeclaredMethod(
                "copy\$default",
                SurveyAppearance::class.java,
                *surveyAppearanceLegacyTypes,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        val overrides = arrayOfNulls<Any?>(33).apply { this[20] = "#111" }
        val copiedWithDefaults =
            defaultCopy.invoke(null, withSkip, *overrides, -1 xor (1 shl 20), 1, null) as SurveyAppearance
        assertEquals(withSkip.copy(borderColor = "#111"), copiedWithDefaults)
        assertEquals("Skip", copiedWithDefaults.skipButtonText)
    }

    @Test
    fun `survey translation legacy constructor and copy remain callable`() {
        val arguments = arrayOfNulls<Any?>(7)
        arguments[0] = "Name"
        val original = SurveyTranslation::class.java.getDeclaredConstructor(*translationLegacyTypes).newInstance(*arguments)
        assertEquals("Name", original.name)
        assertEquals(null, original.skipButtonText)

        val withSkip = original.copy(skipButtonText = "Skip")
        val copy = SurveyTranslation::class.java.getDeclaredMethod("copy", *translationLegacyTypes)
        val copied = copy.invoke(withSkip, *arguments) as SurveyTranslation
        assertEquals(withSkip, copied)

        val defaultConstructor =
            SurveyTranslation::class.java.getDeclaredConstructor(
                *translationLegacyTypes,
                Int::class.javaPrimitiveType,
                defaultMarker(),
            )
        assertEquals(original, defaultConstructor.newInstance(*arguments, 0, null))

        val defaultCopy =
            SurveyTranslation::class.java.getDeclaredMethod(
                "copy\$default",
                SurveyTranslation::class.java,
                *translationLegacyTypes,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        val overrides = arrayOfNulls<Any?>(7).apply { this[1] = "Header" }
        val copiedWithDefaults = defaultCopy.invoke(null, withSkip, *overrides, 127 xor (1 shl 1), null) as SurveyTranslation
        assertEquals(withSkip.copy(thankYouMessageHeader = "Header"), copiedWithDefaults)
        assertEquals("Skip", copiedWithDefaults.skipButtonText)
    }
}
