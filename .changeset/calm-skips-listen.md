---
"posthog": minor
"posthog-android": patch
"posthog-android-surveys-compose": minor
---

Optional survey questions (open text, rating, single choice and multiple choice) now keep Submit disabled until the question has an answer, and show a separate low-emphasis Skip button below it. Skip sends the empty response (no text, rating or choice selected) and discards any answer already entered. Optional questions that submit automatically when an answer is selected also show Skip. Required and link questions are unchanged. The Skip label is configured with the new `skipButtonText` appearance field (default "Skip"), which can be localized through `translations[lang].skipButtonText`. It is exposed on `SurveyAppearance`, `SurveyTranslation` and `PostHogDisplaySurveyAppearance` for custom survey delegates.
