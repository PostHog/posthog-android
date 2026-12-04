package com.posthog.android.surveys.compose.internal.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.posthog.android.surveys.compose.internal.DeferredSurveyContent
import com.posthog.android.surveys.compose.internal.theme.LocalSurveyAppearance
import com.posthog.android.surveys.compose.internal.theme.localAppearance
import com.posthog.android.surveys.compose.internal.theme.resolve
import com.posthog.surveys.PostHogDisplayChoiceQuestion
import com.posthog.surveys.PostHogDisplayLinkQuestion
import com.posthog.surveys.PostHogDisplayOpenQuestion
import com.posthog.surveys.PostHogDisplayRatingQuestion
import com.posthog.surveys.PostHogDisplaySurvey
import com.posthog.surveys.PostHogDisplaySurveyQuestion
import com.posthog.surveys.PostHogDisplaySurveyRatingType
import com.posthog.surveys.PostHogNextSurveyQuestion
import com.posthog.surveys.PostHogSurveyResponse
import kotlinx.coroutines.launch

/**
 * Top-level survey UI: a Material 3 [ModalBottomSheet] containing the active
 * question.
 *
 * Renders every supported question type (open text, single / multiple choice,
 * number / emoji rating, link) by dispatching on the concrete subtype of
 * [PostHogDisplaySurveyQuestion]. When the last question reports completion
 * and the customer has enabled the thank-you screen
 * ([com.posthog.android.surveys.compose.internal.theme.ResolvedSurveyAppearance.displayThankYouMessage]),
 * a [ConfirmationScreen] is shown before dismissal. Otherwise the sheet
 * dismisses immediately.
 *
 * Navigation honors the host SDK's branching: [onSubmit] returns a
 * [PostHogNextSurveyQuestion] describing the next question index and whether
 * the survey is complete. We advance to `next.questionIndex` rather than blindly
 * incrementing, so server-driven branching works. A `null` return is treated as
 * an abort and dismisses the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SurveySheet(
    survey: PostHogDisplaySurvey,
    onSurveyShown: () -> Unit,
    onSubmit: (questionIndex: Int, response: PostHogSurveyResponse) -> PostHogNextSurveyQuestion?,
    onClose: () -> Unit,
) {
    val appearance = remember(survey) { survey.appearance.resolve() }
    val coroutineScope = rememberCoroutineScope()

    // ModalBottomSheet hosts its content in a separate window with its own
    // SaveableStateRegistry, which would shadow the host-owned one. Capture the
    // host registry here (in the parent composition) and re-provide it inside the
    // sheet so question state is snapshotted across configuration changes too.
    val hostSaveableRegistry = LocalSaveableStateRegistry.current

    // ModalBottomSheet is auto-presented; we intercept Hidden swipe-down so
    // dismissal only happens through the explicit X button.
    val sheetState =
        rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden },
        )

    var currentQuestionIndex by rememberSaveable(survey.id) { mutableStateOf(survey.initialQuestionIndex) }
    var showingConfirmation by rememberSaveable { mutableStateOf(false) }
    // Advancing past the intro is a pure UI transition: no response is recorded and no
    // survey event is sent. The X button keeps dismissing the whole survey as usual.
    // The intro has no default header, so an intro with no copy at all is skipped instead
    // of drawing an empty sheet with a lone button (resolve() normalizes blank copy to null).
    var showingIntroScreen by rememberSaveable {
        mutableStateOf(
            survey.initialQuestionIndex == 0 && appearance.displayIntroScreen &&
                (appearance.introScreenHeader != null || appearance.introScreenDescription != null),
        )
    }
    val question = survey.questions.getOrNull(currentQuestionIndex)

    if (question == null && !showingConfirmation) {
        // Defensive: an empty survey would otherwise leave the sheet stuck open.
        LaunchedEffect(Unit) { onClose() }
        return
    }

    val dismissSheet: () -> Unit = {
        coroutineScope.launch {
            sheetState.hide()
            onClose()
        }
        Unit
    }

    val onSubmitResponse: (PostHogSurveyResponse) -> Unit = { response ->
        // The host SDK computes the next step (server-driven branching) and
        // returns it; null means "abort".
        val next = onSubmit(currentQuestionIndex, response)
        when {
            next == null -> dismissSheet()
            next.isSurveyCompleted ->
                if (appearance.displayThankYouMessage) {
                    showingConfirmation = true
                } else {
                    dismissSheet()
                }
            else -> currentQuestionIndex = next.questionIndex
        }
    }

    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        containerColor = appearance.backgroundColor,
        contentColor = appearance.textColor,
        contentWindowInsets = { WindowInsets.navigationBars },
        // No drag handle: swipe-to-dismiss is disabled (X-button only), so a handle would
        // be a misleading "drag to dismiss" affordance. Removing it also pulls the close
        // button up to the sheet's top edge.
        dragHandle = null,
        properties =
            ModalBottomSheetProperties(
                shouldDismissOnBackPress = false,
                shouldDismissOnClickOutside = false,
            ),
    ) {
        DeferredSurveyContent {
            LaunchedEffect(survey.id) { onSurveyShown() }
            // Base survey body size. Without a MaterialTheme the default Text size is 14sp, which
            // reads small; 15sp is the survey body scale. Components inherit this unless they
            // override (e.g. the question header).
            CompositionLocalProvider(
                LocalSurveyAppearance provides appearance,
                LocalTextStyle provides
                    LocalTextStyle.current.copy(
                        fontSize = 15.sp,
                        fontFamily = appearance.fontFamily ?: LocalTextStyle.current.fontFamily,
                    ),
                LocalSaveableStateRegistry provides hostSaveableRegistry,
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(
                                    PaddingValues(
                                        start = 16.dp,
                                        end = 16.dp,
                                        top = 48.dp,
                                        bottom = 16.dp,
                                    ),
                                ),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (showingConfirmation || question == null) {
                            ConfirmationScreen(onClose = dismissSheet)
                        } else if (showingIntroScreen) {
                            IntroScreen(onStart = { showingIntroScreen = false })
                        } else {
                            QuestionContent(
                                question = question,
                                onSubmit = onSubmitResponse,
                                onClose = dismissSheet,
                            )
                        }
                    }
                    IconButton(
                        onClick = dismissSheet,
                        modifier =
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 4.dp, end = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close survey",
                            tint = appearance.textColor,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuestionContent(
    question: PostHogDisplaySurveyQuestion,
    onSubmit: (PostHogSurveyResponse) -> Unit,
    onClose: () -> Unit,
) {
    when (question) {
        is PostHogDisplayRatingQuestion -> RatingQuestionDispatch(question, onSubmit)
        is PostHogDisplayOpenQuestion -> OpenTextQuestionDispatch(question, onSubmit)
        is PostHogDisplayLinkQuestion -> LinkQuestionDispatch(question, onSubmit)
        is PostHogDisplayChoiceQuestion ->
            if (question.isMultipleChoice) {
                MultipleChoiceQuestionDispatch(question, onSubmit)
            } else {
                SingleChoiceQuestionDispatch(question, onSubmit)
            }
        else -> UnsupportedQuestionPlaceholder(buttonLabel = question.buttonText ?: "Close", onClose = onClose)
    }
}

@Composable
private fun RatingQuestionDispatch(
    question: PostHogDisplayRatingQuestion,
    onSubmit: (PostHogSurveyResponse) -> Unit,
) {
    var rating by rememberSaveable(question.id) { mutableStateOf<Int?>(null) }
    val canSubmit = rating != null
    val onRatingSelected: (Int?) -> Unit = { value ->
        rating = value
        if (question.skipSubmitButton && value != null) {
            onSubmit(PostHogSurveyResponse.Rating(value))
        }
    }

    QuestionHeader(question)
    if (question.ratingType == PostHogDisplaySurveyRatingType.EMOJI) {
        EmojiRating(
            question = question,
            selectedValue = rating,
            onSelect = onRatingSelected,
        )
    } else {
        NumberRating(
            question = question,
            selectedValue = rating,
            onSelect = onRatingSelected,
        )
    }
    val onSkip = if (question.isOptional) ({ onSubmit(PostHogSurveyResponse.Rating(null)) }) else null
    if (!question.skipSubmitButton) {
        BottomSection(
            label = question.buttonText ?: localAppearance().submitButtonText,
            enabled = canSubmit,
            onSkip = onSkip,
            onClick = { onSubmit(PostHogSurveyResponse.Rating(rating)) },
        )
    } else if (onSkip != null) {
        SkipButton(onClick = onSkip)
    }
}

@Composable
private fun OpenTextQuestionDispatch(
    question: PostHogDisplayOpenQuestion,
    onSubmit: (PostHogSurveyResponse) -> Unit,
) {
    var text by rememberSaveable(question.id) { mutableStateOf("") }
    val canSubmit = text.isNotBlank()

    QuestionHeader(question)
    OpenText(question = question, value = text, onValueChange = { text = it })
    BottomSection(
        label = question.buttonText ?: localAppearance().submitButtonText,
        enabled = canSubmit,
        onSkip = if (question.isOptional) ({ onSubmit(PostHogSurveyResponse.Text(null)) }) else null,
        onClick = {
            val trimmed = text.trim()
            onSubmit(PostHogSurveyResponse.Text(if (trimmed.isEmpty()) null else trimmed))
        },
    )
}

@Composable
private fun LinkQuestionDispatch(
    question: PostHogDisplayLinkQuestion,
    onSubmit: (PostHogSurveyResponse) -> Unit,
) {
    val context = LocalContext.current
    QuestionHeader(question)
    BottomSection(
        label = question.buttonText ?: localAppearance().submitButtonText,
        enabled = true,
        onClick = {
            openLink(context, question.link)
            onSubmit(PostHogSurveyResponse.Link(clicked = true))
        },
    )
}

@Composable
private fun SingleChoiceQuestionDispatch(
    question: PostHogDisplayChoiceQuestion,
    onSubmit: (PostHogSurveyResponse) -> Unit,
) {
    var selected by rememberSaveable(question.id) { mutableStateOf<String?>(null) }
    var openInput by rememberSaveable(question.id) { mutableStateOf("") }
    val openChoice = question.choices.lastOrNull()?.takeIf { question.hasOpenChoice }
    val hasOpenChoiceSelected = openChoice != null && selected == openChoice
    val canSubmit = selected != null && (!hasOpenChoiceSelected || openInput.isNotBlank())

    QuestionHeader(question)
    SingleChoice(
        question = question,
        selectedChoice = selected,
        onSelectedChoiceChange = { value ->
            selected = value
            if (question.shouldAutoSubmit && value != null) {
                onSubmit(PostHogSurveyResponse.SingleChoice(value))
            }
        },
        openChoiceInput = openInput,
        onOpenChoiceInputChange = { openInput = it },
    )
    val onSkip = if (question.isOptional) ({ onSubmit(PostHogSurveyResponse.SingleChoice(null)) }) else null
    if (!question.shouldAutoSubmit) {
        BottomSection(
            label = question.buttonText ?: localAppearance().submitButtonText,
            enabled = canSubmit,
            onSkip = onSkip,
            onClick = {
                val response = if (hasOpenChoiceSelected) openInput.trim() else selected
                onSubmit(PostHogSurveyResponse.SingleChoice(response))
            },
        )
    } else if (onSkip != null) {
        SkipButton(onClick = onSkip)
    }
}

@Composable
private fun MultipleChoiceQuestionDispatch(
    question: PostHogDisplayChoiceQuestion,
    onSubmit: (PostHogSurveyResponse) -> Unit,
) {
    var selected by rememberSaveable(question.id) { mutableStateOf<Set<String>>(emptySet()) }
    var openInput by rememberSaveable(question.id) { mutableStateOf("") }
    val openChoice = question.choices.lastOrNull()?.takeIf { question.hasOpenChoice }
    val hasOpenChoiceSelected = openChoice != null && openChoice in selected
    val canSubmit = selected.isNotEmpty() && (!hasOpenChoiceSelected || openInput.isNotBlank())

    QuestionHeader(question)
    MultipleChoice(
        question = question,
        selectedChoices = selected,
        onSelectedChoicesChange = { selected = it },
        openChoiceInput = openInput,
        onOpenChoiceInputChange = { openInput = it },
    )
    BottomSection(
        label = question.buttonText ?: localAppearance().submitButtonText,
        enabled = canSubmit,
        onSkip = if (question.isOptional) ({ onSubmit(PostHogSurveyResponse.MultipleChoice(null)) }) else null,
        onClick = {
            val responses =
                selected.map { value ->
                    if (openChoice != null && value == openChoice) openInput.trim() else value
                }
            onSubmit(PostHogSurveyResponse.MultipleChoice(responses.ifEmpty { null }))
        },
    )
}

@Composable
private fun UnsupportedQuestionPlaceholder(
    buttonLabel: String,
    onClose: () -> Unit,
) {
    val appearance = localAppearance()
    Text(
        text =
            "This question type is not yet supported by the Compose UI module. " +
                "Implement a custom PostHogSurveysDelegate or wait for a follow-up release.",
        color = appearance.textColor,
    )
    BottomSection(label = buttonLabel, enabled = true, onClick = onClose)
}
