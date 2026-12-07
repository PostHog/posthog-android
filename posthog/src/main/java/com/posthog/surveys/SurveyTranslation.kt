package com.posthog.surveys

/**
 * Localized overrides for a survey, keyed by language code (e.g. "fr", "pt-BR").
 *
 * The survey-level `description` is intentionally NOT translatable — it is only
 * used for internal previews and never rendered to end users.
 */
public data class SurveyTranslation(
    val name: String? = null,
    val thankYouMessageHeader: String? = null,
    val thankYouMessageDescription: String? = null,
    val thankYouMessageCloseButtonText: String? = null,
    val introScreenHeader: String? = null,
    val introScreenDescription: String? = null,
    val introScreenButtonText: String? = null,
    val skipButtonText: String? = null,
) {
    public constructor(
        name: String?,
        thankYouMessageHeader: String? = null,
        thankYouMessageDescription: String? = null,
        thankYouMessageCloseButtonText: String? = null,
        introScreenHeader: String? = null,
        introScreenDescription: String? = null,
        introScreenButtonText: String? = null,
    ) : this(
        name = name,
        thankYouMessageHeader = thankYouMessageHeader,
        thankYouMessageDescription = thankYouMessageDescription,
        thankYouMessageCloseButtonText = thankYouMessageCloseButtonText,
        introScreenHeader = introScreenHeader,
        introScreenDescription = introScreenDescription,
        introScreenButtonText = introScreenButtonText,
        skipButtonText = null,
    )

    public fun copy(
        name: String? = this.name,
        thankYouMessageHeader: String? = this.thankYouMessageHeader,
        thankYouMessageDescription: String? = this.thankYouMessageDescription,
        thankYouMessageCloseButtonText: String? = this.thankYouMessageCloseButtonText,
        introScreenHeader: String? = this.introScreenHeader,
        introScreenDescription: String? = this.introScreenDescription,
        introScreenButtonText: String? = this.introScreenButtonText,
    ): SurveyTranslation =
        SurveyTranslation(
            name = name,
            thankYouMessageHeader = thankYouMessageHeader,
            thankYouMessageDescription = thankYouMessageDescription,
            thankYouMessageCloseButtonText = thankYouMessageCloseButtonText,
            introScreenHeader = introScreenHeader,
            introScreenDescription = introScreenDescription,
            introScreenButtonText = introScreenButtonText,
            skipButtonText = skipButtonText,
        )
}
