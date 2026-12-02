package com.posthog.surveys

/**
 * Represents the appearance configuration for a survey.
 *
 * @property fontFamily Optional CSS font family to use throughout the survey (e.g. "Times New Roman").
 * Android can't load CSS fonts directly, so custom survey UIs need to map it to an available font. The
 * Compose survey UI uses the closest system font; see `PostHogSurveysComposeDelegate` for the mapping.
 * @property backgroundColor Optional background color as web color (e.g. "#FFFFFF" or "white")
 * @property borderColor Optional border color as web color
 * @property submitButtonColor Optional background color for the submit button as web color
 * @property submitButtonText Optional custom text for the submit button
 * @property submitButtonTextColor Optional text color for the submit button as web color
 * @property textColor Optional primary text color as web color
 * @property descriptionTextColor Optional color for description text as web color
 * @property ratingButtonColor Optional color for rating buttons as web color
 * @property ratingButtonActiveColor Optional color for active/selected rating buttons as web color
 * @property inputBackground Optional background color for input fields as web color
 * @property inputTextColor Optional text color for input fields as web color
 * @property placeholder Optional placeholder text for input fields
 * @property surveyPopupDelaySeconds Optional delay, in seconds, before the survey is shown after it is triggered
 * @property displayThankYouMessage Whether to show a thank you message after survey completion
 * @property thankYouMessageHeader Optional header text for the thank you message
 * @property thankYouMessageDescription Optional description text for the thank you message
 * @property thankYouMessageDescriptionContentType Optional content type for the thank you message description
 * @property thankYouMessageCloseButtonText Optional custom text for the thank you message close button
 * @property displayIntroScreen Whether to show an intro screen before the first question
 * @property introScreenHeader Optional header text for the intro screen
 * @property introScreenDescription Optional description text for the intro screen
 * @property introScreenDescriptionContentType Optional content type for the intro screen description
 * @property introScreenButtonText Optional custom text for the button that advances past the intro screen
 * @property skipButtonText Optional custom text for the skip button shown on optional questions
 */
public data class PostHogDisplaySurveyAppearance(
    val fontFamily: String? = null,
    val backgroundColor: String? = null,
    val borderColor: String? = null,
    val submitButtonColor: String? = null,
    val submitButtonText: String? = null,
    val submitButtonTextColor: String? = null,
    val textColor: String? = null,
    val descriptionTextColor: String? = null,
    val ratingButtonColor: String? = null,
    val ratingButtonActiveColor: String? = null,
    val inputBackground: String? = null,
    val inputTextColor: String? = null,
    val placeholder: String? = null,
    val surveyPopupDelaySeconds: Double? = null,
    val displayThankYouMessage: Boolean = false,
    val thankYouMessageHeader: String? = null,
    val thankYouMessageDescription: String? = null,
    val thankYouMessageDescriptionContentType: PostHogDisplaySurveyTextContentType? = null,
    val thankYouMessageCloseButtonText: String? = null,
    val displayIntroScreen: Boolean = false,
    val introScreenHeader: String? = null,
    val introScreenDescription: String? = null,
    val introScreenDescriptionContentType: PostHogDisplaySurveyTextContentType? = null,
    val introScreenButtonText: String? = null,
    val skipButtonText: String? = null,
) {
    internal companion object {
        /**
         * Creates a PostHogDisplaySurveyAppearance from a SurveyAppearance.
         *
         * @param appearance The SurveyAppearance object to convert.
         * @param translation Optional resolved survey-level translation. When present,
         *   overrides the `thankYouMessage*`, `introScreen*` and `skipButtonText` text fields; field-level fallback applies.
         */
        internal fun fromSurveyAppearance(
            appearance: SurveyAppearance,
            translation: SurveyTranslation? = null,
        ): PostHogDisplaySurveyAppearance {
            val thankYouContentType =
                if (appearance.thankYouMessageDescriptionContentType?.value == "html") {
                    PostHogDisplaySurveyTextContentType.HTML
                } else {
                    PostHogDisplaySurveyTextContentType.TEXT
                }
            val introContentType =
                if (appearance.introScreenDescriptionContentType?.value == "html") {
                    PostHogDisplaySurveyTextContentType.HTML
                } else {
                    PostHogDisplaySurveyTextContentType.TEXT
                }

            return PostHogDisplaySurveyAppearance(
                fontFamily = appearance.fontFamily,
                backgroundColor = appearance.backgroundColor,
                borderColor = appearance.borderColor,
                submitButtonColor = appearance.submitButtonColor,
                submitButtonText = appearance.submitButtonText,
                submitButtonTextColor = appearance.submitButtonTextColor,
                textColor = appearance.textColor,
                descriptionTextColor = appearance.descriptionTextColor,
                ratingButtonColor = appearance.ratingButtonColor,
                ratingButtonActiveColor = appearance.ratingButtonActiveColor,
                inputBackground = appearance.inputBackground,
                inputTextColor = appearance.inputTextColor,
                placeholder = appearance.placeholder,
                surveyPopupDelaySeconds = appearance.surveyPopupDelaySeconds,
                displayThankYouMessage = appearance.displayThankYouMessage ?: false,
                thankYouMessageHeader = translation?.thankYouMessageHeader ?: appearance.thankYouMessageHeader,
                thankYouMessageDescription = translation?.thankYouMessageDescription ?: appearance.thankYouMessageDescription,
                thankYouMessageDescriptionContentType = thankYouContentType,
                thankYouMessageCloseButtonText = translation?.thankYouMessageCloseButtonText ?: appearance.thankYouMessageCloseButtonText,
                displayIntroScreen = appearance.displayIntroScreen ?: false,
                introScreenHeader = translation?.introScreenHeader ?: appearance.introScreenHeader,
                introScreenDescription = translation?.introScreenDescription ?: appearance.introScreenDescription,
                introScreenDescriptionContentType = introContentType,
                introScreenButtonText = translation?.introScreenButtonText ?: appearance.introScreenButtonText,
                skipButtonText = translation?.skipButtonText ?: appearance.skipButtonText,
            )
        }
    }
}
