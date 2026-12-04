package com.posthog.android.surveys.compose.internal.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.posthog.surveys.PostHogDisplayChoiceQuestion
import com.posthog.surveys.PostHogDisplayLinkQuestion
import com.posthog.surveys.PostHogDisplayOpenQuestion
import com.posthog.surveys.PostHogDisplayRatingQuestion
import com.posthog.surveys.PostHogDisplaySurvey
import com.posthog.surveys.PostHogDisplaySurveyAppearance
import com.posthog.surveys.PostHogDisplaySurveyQuestion
import com.posthog.surveys.PostHogDisplaySurveyRatingType
import com.posthog.surveys.PostHogDisplaySurveyTextContentType
import com.posthog.surveys.PostHogNextSurveyQuestion
import com.posthog.surveys.PostHogSurveyResponse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SurveySkipButtonInteractionTest(
    private val kind: String,
) {
    @get:Rule
    val compose = createComposeRule()

    private val responses = mutableListOf<PostHogSurveyResponse>()

    private val hasChoices = kind in listOf("single", "multiple")

    private val supportsAutoSubmit = kind in listOf("number", "emoji", "single")

    @Test
    fun `optional question disables submit until answered and always shows skip`() {
        show(question(isOptional = true))

        compose.onNodeWithText("Submit").assertIsNotEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()

        selectAnswer()

        compose.onNodeWithText("Submit").assertIsEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList(), responses) }
    }

    @Test
    fun `skip submits the empty response`() {
        show(question(isOptional = true))

        compose.onNodeWithText("Skip").performClick()

        compose.runOnIdle { assertEquals(listOf(emptyResponse()), responses) }
    }

    @Test
    fun `skip after answering discards the answer`() {
        show(question(isOptional = true))
        selectAnswer()

        compose.onNodeWithText("Skip").performClick()

        compose.runOnIdle { assertEquals(listOf(emptyResponse()), responses) }
    }

    @Test
    fun `submit after answering sends the answer`() {
        show(question(isOptional = true))
        selectAnswer()

        compose.onNodeWithText("Submit").performClick()

        compose.runOnIdle { assertEquals(listOf(answeredResponse()), responses) }
    }

    @Test
    fun `skip is shown on optional questions that submit automatically`() {
        if (!supportsAutoSubmit) return
        show(question(isOptional = true, autoSubmit = true))

        compose.onNodeWithText("Submit").assertDoesNotExist()
        compose.onNodeWithText("Skip").assertIsDisplayed().performClick()

        compose.runOnIdle { assertEquals(listOf(emptyResponse()), responses) }
    }

    @Test
    fun `selecting an answer on an optional auto submit question still submits it`() {
        if (!supportsAutoSubmit) return
        show(question(isOptional = true, autoSubmit = true))

        selectAnswer()

        compose.runOnIdle { assertEquals(listOf(answeredResponse()), responses) }
    }

    @Test
    fun `required questions show no skip`() {
        show(question(isOptional = false))

        compose.onNodeWithText("Skip").assertDoesNotExist()
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        selectAnswer()
        compose.onNodeWithText("Skip").assertDoesNotExist()
        compose.onNodeWithText("Submit").assertIsEnabled()
    }

    @Test
    fun `required auto submit questions show no skip`() {
        if (!supportsAutoSubmit) return
        show(question(isOptional = false, autoSubmit = true))

        compose.onNodeWithText("Skip").assertDoesNotExist()
        compose.onNodeWithText("Submit").assertDoesNotExist()
    }

    @Test
    fun `whitespace only open text keeps submit disabled`() {
        if (kind != "open") return
        show(question(isOptional = true))

        compose.onNode(hasSetTextAction()).performTextInput("   ")

        compose.onNodeWithText("Submit").assertIsNotEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()
    }

    @Test
    fun `link questions show no skip even when optional`() {
        if (kind != "open") return
        show(
            PostHogDisplayLinkQuestion(
                id = "q",
                question = "Question",
                questionDescription = null,
                questionDescriptionContentType = PostHogDisplaySurveyTextContentType.TEXT,
                isOptional = true,
                buttonText = "Submit",
                link = null,
            ),
        )

        compose.onNodeWithText("Skip").assertDoesNotExist()
        compose.onNodeWithText("Submit").assertIsEnabled()
    }

    @Test
    fun `custom skip button text replaces the default label`() {
        show(question(isOptional = true), PostHogDisplaySurveyAppearance(skipButtonText = "Passer"))

        compose.onNodeWithText("Skip").assertDoesNotExist()
        compose.onNodeWithText("Passer").assertIsDisplayed().performClick()

        compose.runOnIdle { assertEquals(listOf(emptyResponse()), responses) }
    }

    @Test
    fun `open choice with blank text keeps submit disabled while skip is shown`() {
        if (!hasChoices) return
        show(question(isOptional = true, hasOpenChoice = true))

        compose.onNodeWithText("Other:").performClick()
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextInput("   ")
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()
    }

    @Test
    fun `open choice with text enables submit`() {
        if (!hasChoices) return
        show(question(isOptional = true, hasOpenChoice = true))

        compose.onNodeWithText("Other:").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Something else")

        compose.onNodeWithText("Submit").assertIsEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()
    }

    @Test
    fun `skip after selecting an empty open choice submits the empty response`() {
        if (!hasChoices) return
        show(question(isOptional = true, hasOpenChoice = true))

        compose.onNodeWithText("Other:").performClick()
        compose.onNodeWithText("Skip").performClick()

        compose.runOnIdle { assertEquals(listOf(emptyResponse()), responses) }
    }

    @Test
    fun `single choice with open choice and no submit button still shows a disabled submit and skip`() {
        if (kind != "single") return
        show(question(isOptional = true, autoSubmit = true, hasOpenChoice = true))

        compose.onNodeWithText("Submit").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Skip").assertIsDisplayed()
    }

    private fun show(
        question: PostHogDisplaySurveyQuestion,
        appearance: PostHogDisplaySurveyAppearance = PostHogDisplaySurveyAppearance(),
    ) {
        val survey =
            PostHogDisplaySurvey(
                id = "skip-survey",
                name = "Skip survey",
                questions = listOf(question),
                appearance = appearance,
            )
        compose.setContent {
            MaterialTheme {
                SurveySheet(
                    survey = survey,
                    onSurveyShown = {},
                    onSubmit = { _, response ->
                        responses.add(response)
                        PostHogNextSurveyQuestion(0, false)
                    },
                    onClose = {},
                )
            }
        }
    }

    private fun selectAnswer() {
        when (kind) {
            "number" -> compose.onNodeWithText("3").performClick()
            "emoji" -> {
                val choices =
                    compose.onAllNodes(
                        hasClickAction() and
                            SemanticsMatcher.keyNotDefined(SemanticsProperties.Text) and
                            SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription),
                    )
                choices.assertCountEquals(5)
                choices[2].performClick()
            }
            "open" -> compose.onNode(hasSetTextAction()).performTextInput("Free form")
            else -> compose.onNodeWithText("First").performClick()
        }
    }

    private fun emptyResponse(): PostHogSurveyResponse =
        when (kind) {
            "number", "emoji" -> PostHogSurveyResponse.Rating(null)
            "open" -> PostHogSurveyResponse.Text(null)
            "multiple" -> PostHogSurveyResponse.MultipleChoice(null)
            else -> PostHogSurveyResponse.SingleChoice(null)
        }

    private fun answeredResponse(): PostHogSurveyResponse =
        when (kind) {
            "number", "emoji" -> PostHogSurveyResponse.Rating(3)
            "open" -> PostHogSurveyResponse.Text("Free form")
            "multiple" -> PostHogSurveyResponse.MultipleChoice(listOf("First"))
            else -> PostHogSurveyResponse.SingleChoice("First")
        }

    private fun question(
        isOptional: Boolean,
        autoSubmit: Boolean = false,
        hasOpenChoice: Boolean = false,
    ): PostHogDisplaySurveyQuestion =
        when (kind) {
            "number", "emoji" ->
                PostHogDisplayRatingQuestion(
                    id = "q", question = "Question", questionDescription = null,
                    questionDescriptionContentType = PostHogDisplaySurveyTextContentType.TEXT,
                    isOptional = isOptional, buttonText = "Submit",
                    ratingType = if (kind == "number") PostHogDisplaySurveyRatingType.NUMBER else PostHogDisplaySurveyRatingType.EMOJI,
                    scaleLowerBound = 1, scaleUpperBound = 5, lowerBoundLabel = "", upperBoundLabel = "",
                    skipSubmitButton = autoSubmit,
                )
            "open" ->
                PostHogDisplayOpenQuestion(
                    id = "q",
                    question = "Question",
                    questionDescription = null,
                    questionDescriptionContentType = PostHogDisplaySurveyTextContentType.TEXT,
                    isOptional = isOptional,
                    buttonText = "Submit",
                )
            else ->
                PostHogDisplayChoiceQuestion(
                    id = "q", question = "Question", questionDescription = null,
                    questionDescriptionContentType = PostHogDisplaySurveyTextContentType.TEXT,
                    isOptional = isOptional, buttonText = "Submit",
                    choices =
                        if (hasOpenChoice) {
                            listOf(
                                "First",
                                "Other",
                            )
                        } else {
                            listOf("First", "Second")
                        },
                    hasOpenChoice = hasOpenChoice, shuffleOptions = false, isMultipleChoice = kind == "multiple",
                    skipSubmitButton = autoSubmit,
                )
        }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "kind={0}")
        fun cases(): List<Array<Any>> = listOf("number", "emoji", "single", "open", "multiple").map { arrayOf(it) }
    }
}
