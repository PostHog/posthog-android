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
    public constructor(
        fontFamily: String?,
        backgroundColor: String? = null,
        borderColor: String? = null,
        submitButtonColor: String? = null,
        submitButtonText: String? = null,
        submitButtonTextColor: String? = null,
        textColor: String? = null,
        descriptionTextColor: String? = null,
        ratingButtonColor: String? = null,
        ratingButtonActiveColor: String? = null,
        inputBackground: String? = null,
        inputTextColor: String? = null,
        placeholder: String? = null,
        surveyPopupDelaySeconds: Double? = null,
        displayThankYouMessage: Boolean = false,
        thankYouMessageHeader: String? = null,
        thankYouMessageDescription: String? = null,
        thankYouMessageDescriptionContentType: PostHogDisplaySurveyTextContentType? = null,
        thankYouMessageCloseButtonText: String? = null,
        displayIntroScreen: Boolean = false,
        introScreenHeader: String? = null,
        introScreenDescription: String? = null,
        introScreenDescriptionContentType: PostHogDisplaySurveyTextContentType? = null,
        introScreenButtonText: String? = null,
    ) : this(
        fontFamily = fontFamily,
        backgroundColor = backgroundColor,
        borderColor = borderColor,
        submitButtonColor = submitButtonColor,
        submitButtonText = submitButtonText,
        submitButtonTextColor = submitButtonTextColor,
        textColor = textColor,
        descriptionTextColor = descriptionTextColor,
        ratingButtonColor = ratingButtonColor,
        ratingButtonActiveColor = ratingButtonActiveColor,
        inputBackground = inputBackground,
        inputTextColor = inputTextColor,
        placeholder = placeholder,
        surveyPopupDelaySeconds = surveyPopupDelaySeconds,
        displayThankYouMessage = displayThankYouMessage,
        thankYouMessageHeader = thankYouMessageHeader,
        thankYouMessageDescription = thankYouMessageDescription,
        thankYouMessageDescriptionContentType = thankYouMessageDescriptionContentType,
        thankYouMessageCloseButtonText = thankYouMessageCloseButtonText,
        displayIntroScreen = displayIntroScreen,
        introScreenHeader = introScreenHeader,
        introScreenDescription = introScreenDescription,
        introScreenDescriptionContentType = introScreenDescriptionContentType,
        introScreenButtonText = introScreenButtonText,
        skipButtonText = null,
    )

    public fun copy(
        fontFamily: String? = this.fontFamily,
        backgroundColor: String? = this.backgroundColor,
        borderColor: String? = this.borderColor,
        submitButtonColor: String? = this.submitButtonColor,
        submitButtonText: String? = this.submitButtonText,
        submitButtonTextColor: String? = this.submitButtonTextColor,
        textColor: String? = this.textColor,
        descriptionTextColor: String? = this.descriptionTextColor,
        ratingButtonColor: String? = this.ratingButtonColor,
        ratingButtonActiveColor: String? = this.ratingButtonActiveColor,
        inputBackground: String? = this.inputBackground,
        inputTextColor: String? = this.inputTextColor,
        placeholder: String? = this.placeholder,
        surveyPopupDelaySeconds: Double? = this.surveyPopupDelaySeconds,
        displayThankYouMessage: Boolean = this.displayThankYouMessage,
        thankYouMessageHeader: String? = this.thankYouMessageHeader,
        thankYouMessageDescription: String? = this.thankYouMessageDescription,
        thankYouMessageDescriptionContentType: PostHogDisplaySurveyTextContentType? = this.thankYouMessageDescriptionContentType,
        thankYouMessageCloseButtonText: String? = this.thankYouMessageCloseButtonText,
        displayIntroScreen: Boolean = this.displayIntroScreen,
        introScreenHeader: String? = this.introScreenHeader,
        introScreenDescription: String? = this.introScreenDescription,
        introScreenDescriptionContentType: PostHogDisplaySurveyTextContentType? = this.introScreenDescriptionContentType,
        introScreenButtonText: String? = this.introScreenButtonText,
    ): PostHogDisplaySurveyAppearance =
        PostHogDisplaySurveyAppearance(
            fontFamily = fontFamily,
            backgroundColor = backgroundColor,
            borderColor = borderColor,
            submitButtonColor = submitButtonColor,
            submitButtonText = submitButtonText,
            submitButtonTextColor = submitButtonTextColor,
            textColor = textColor,
            descriptionTextColor = descriptionTextColor,
            ratingButtonColor = ratingButtonColor,
            ratingButtonActiveColor = ratingButtonActiveColor,
            inputBackground = inputBackground,
            inputTextColor = inputTextColor,
            placeholder = placeholder,
            surveyPopupDelaySeconds = surveyPopupDelaySeconds,
            displayThankYouMessage = displayThankYouMessage,
            thankYouMessageHeader = thankYouMessageHeader,
            thankYouMessageDescription = thankYouMessageDescription,
            thankYouMessageDescriptionContentType = thankYouMessageDescriptionContentType,
            thankYouMessageCloseButtonText = thankYouMessageCloseButtonText,
            displayIntroScreen = displayIntroScreen,
            introScreenHeader = introScreenHeader,
            introScreenDescription = introScreenDescription,
            introScreenDescriptionContentType = introScreenDescriptionContentType,
            introScreenButtonText = introScreenButtonText,
            skipButtonText = skipButtonText,
        )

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
