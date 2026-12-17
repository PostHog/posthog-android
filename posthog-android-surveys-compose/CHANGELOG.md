# posthog-android-surveys-compose

## 1.2.2

### Patch Changes

- b92367d: Show a survey's open choice label as written, so existing open choices lose the colon that was always added ("Other:" now shows as "Other"); to keep it, add the colon to the choice text.

## 1.2.1

### Patch Changes

- e43eb5a: testing release

## 1.2.0

### Minor Changes

- 31ffb28: Optional survey questions (open text, rating, single choice and multiple choice) now keep Submit disabled until the question has an answer, and show a separate low-emphasis Skip button below it. Skip sends the empty response (no text, rating or choice selected) and discards any answer already entered. Optional questions that submit automatically when an answer is selected also show Skip. Required and link questions are unchanged. The Skip label is configured with the new `skipButtonText` appearance field (default "Skip"), which can be localized through `translations[lang].skipButtonText`. It is exposed on `SurveyAppearance`, `SurveyTranslation` and `PostHogDisplaySurveyAppearance` for custom survey delegates.
  
  Skipping an optional single-choice question that has an open choice no longer follows the open choice's branch; it moves to the next question, or ends the survey on the last one. Blank text and empty choice lists, including ones a wrapper SDK such as Flutter passes in, are now recorded as unanswered, so they no longer appear as responses or mark a dismissed survey as partially completed. With partial responses enabled, skipping questions before anything is answered no longer sends an empty `survey sent` event.

## 1.1.0

### Minor Changes

- 85a6815: feat: apply the survey appearance `fontFamily` to the Compose survey UI

## 1.0.0

### Major Changes

- d2b2fac: Release `posthog-android-surveys-compose` as stable 1.0. The public API (`PostHogSurveysComposeDelegate`) is now covered by binary-compatibility validation and follows semantic versioning. The module's API and survey UI are unchanged from 0.5.1, but 1.0.0 depends on `posthog-android` 4.x and core `posthog` 7.x instead of 3.x and 6.x. Apps still on `posthog-android` 3.x must follow [MIGRATION.md](https://github.com/PostHog/posthog-android/blob/main/MIGRATION.md) when upgrading.

## 0.5.1

### Patch Changes

- b3afe48: Treat failed detailed feature flag records as unavailable values and payloads, independently of response-wide errors. Preserve successful cached values on errored client refreshes and same-context local decisions during server fallback. Report failed direct reads as evaluation failures without tracking caller defaults as evaluated responses.

## 0.5.0

### Minor Changes

- dae1d87: Raise the minimum Material3 version to 1.4.0 and use bottom-sheet APIs compatible with Material3 1.5.0. Isolate survey composition and measurement failures so incompatible Compose dependencies skip the survey instead of crashing the host app.

## 0.4.5

### Patch Changes

- 6a80525: Avoid unnecessary Calendar allocations when reading device-clock timestamps.

## 0.4.4

### Patch Changes

- fb584fd: Upgrade OkHttp to 4.12.1 to block compromised eMudhra intermediate certificates.

## 0.4.3

### Patch Changes

- 0859ca7: Fix repeat trigger events restarting a survey's `surveyPopupDelaySeconds` delay; a custom `PostHogSurveysDelegate` that can't show a survey must now call `onSurveyClosed`. Flutter apps should use posthog_flutter 5.50.13 or later, since earlier versions can stop showing surveys until the app restarts.

## 0.4.2

### Patch Changes

- 8c11301: Add `projectToken` to `PostHogConfig` and `PostHogAndroidConfig` and deprecate `apiKey` (Kotlin subclasses calling `super(apiKey = ...)` must switch to `projectToken =`)

## 0.4.1

### Patch Changes

- 4c562de: Require Okio 3.11.0 or later to prevent corrupt gzip request bodies when Android's JNI layer copies compression buffers. This includes the upstream DeflaterSink fix and retains the Kotlin 2.0 compatibility target. Applications overriding transitive dependencies should allow the updated Okio version.

## 0.4.0

### Minor Changes

- c80eabf: Support survey partial response collection. When enabled, submit cumulative answers after each question with a stable submission ID and completion status, matching posthog-js.
  
  Persist unfinished survey progress across app restarts and restore the submission ID, collected answers, and next question. Clear progress on completion, dismissal, SDK reset, and incompatible survey updates. The Compose renderer starts at the restored question. Custom delegates opt in through `PostHogSurveysResumeAwareDelegate`; other delegates start fresh.
  
  Keep unfinished surveys across Activity teardown, preserve unreadable progress during Direct Boot, and invalidate delayed responses on reset without mixing user identities.
  
  Use the existing delegate cleanup callback on reset, including custom renderers. Discard visible, delayed, and retained Compose survey input while preserving fresh presentations when a delegate is reused. Reset generations remain internal to the SDK.
  
  Preserve unfinished progress when startup has no cached survey configuration; confirmed empty survey lists still clear removed surveys.

## 0.3.1

### Patch Changes

- 8090aee: Leave open-text survey inputs empty when no placeholder is configured.

## 0.3.0

### Minor Changes

- 9c83392: Support skipSubmitButton for survey rating and single-choice questions. The Compose renderer submits eligible selections immediately and hides the submit button; multiple-choice questions and single-choice questions with an open option retain explicit submission.

## 0.2.2

### Patch Changes

- b3b0d22: Honor survey shuffleOptions in the built-in choice UI, keeping Other last and the display order stable while answering.

## 0.2.1

### Patch Changes

- 5e3267b: Add `PostHogAndroid.capturePushNotificationOpened(intent)` to capture `$push_notification_opened` for a launch intent the SDK was installed too late to read. In the published test fixtures, `PostHogFake.optOut()` and `optIn()` now change what `isOptOut()` returns, where they were previously no-ops.

## 0.2.0

### Minor Changes

- 0704cf4: Surveys can now display an optional intro screen before the first question, configured via the new `displayIntroScreen`, `introScreenHeader`, `introScreenDescription`, `introScreenDescriptionContentType`, and `introScreenButtonText` appearance fields (mirroring the existing thank-you message fields, including translations). The fields are exposed on `SurveyAppearance` and `PostHogDisplaySurveyAppearance` for custom survey delegates, and the Compose UI module renders the intro screen natively. Advancing past the intro records no response and sends no survey event; dismissing the survey from the intro still sends the normal `survey dismissed` event.

## 0.1.0

### Minor Changes

- 8632f77: Initial `0.x` release of the optional Compose survey UI (`com.posthog:posthog-android-surveys-compose`).
  This module is pre-1.0 — its public API may change between minor versions. Add the dependency
  alongside `com.posthog:posthog-android` and set `surveys = true`; the core SDK auto-discovers the
  delegate from the classpath — no `surveysConfig` wiring required.

  - All seven question / screen types: number rating (NPS 0–10, 1–5, 1–7), emoji rating (3- and
    5-face plus thumbs up/down), open text, single choice, multiple choice, link, and the
    thank-you / confirmation screen.
  - Presented in its own window (`ComponentDialog` + Material 3 `ModalBottomSheet`) above the
    foreground activity, so it works over both XML and Compose hosts and never interferes with host
    navigation. X-button-only dismissal (swipe-down / touch-outside / back are ignored).
  - Multi-question surveys with server-driven branching; honors the configured popup delay
    (`surveyPopupDelaySeconds`).
  - Theming from `PostHogDisplaySurveyAppearance` — colors, button/placeholder text, input
    appearance, and thank-you copy, with sensible defaults and a CSS hex / named-color parser.
  - Fires `survey shown` / `survey sent` / `survey dismissed` through the host SDK callbacks.
