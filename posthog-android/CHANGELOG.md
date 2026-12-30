## Next

## 4.7.1

### Patch Changes

- a4a68d9: Session replay now masks more fields when `maskAllTextInputs` is off, matching iOS and Flutter: email, phone, person name, postal address and URI input types, and fields whose `autofillHints` (API 26+) mark a password, card detail, one-time code, username, email, phone, name, address or birth date. An explicit `ph-no-mask` still unmasks them. Jetpack Compose text fields are unchanged; only password fields are detected there.
- e175b46: Limit session replay network bodies waiting to be written to disk to 16 MB: past it, new network records with bodies are dropped whole.

## 4.7.0

### Minor Changes

- d35f17b: Add opt-in session replay network header and body capture (`captureNetworkHeaders`, `captureNetworkBodies`, and `maskCapturedNetworkRequest` on `PostHogSessionReplayConfig`, plus `PostHogCapturedNetworkRequest` and `PostHogMaskCapturedNetworkRequest`, off by default and requiring matching project settings), strip `#fragment` from recorded network URLs, and drop unbatched network items across `stopSessionReplay()`.

## 4.6.0

### Minor Changes

- 6894856: Add `errorTrackingConfig.captureLowMemoryKills` (Android 11+, off by default). Like native crash capture, kills are only sent while exception autocapture is on in the project's error tracking settings, and it does not need `autoCapture`. Before a config says whether that setting is on, the run is still saved and its kill is sent once it is on. When the setting or the option is off, the saved runs are deleted, so earlier kills are never sent. It captures a fatal `OutOfMemory` `$exception` when the system killed the app because the device was low on memory, while the app was in the foreground, visible or perceptible. Background kills are ignored. The event carries the app's memory at the last memory warning (`$memory_footprint_bytes`, `$memory_available_bytes`, `$memory_pressure`, `$memory_pressure_events`, `$memory_pressure_at`, named like the iOS SDK's but measured the Android way: total PSS and device-wide available memory) and its memory when it was killed (`$app_exit_rss_bytes`, `$app_exit_pss_bytes`). While it is on, native crashes and low memory kills are linked to the user of the run that died, and to its session if one was active. A low memory kill is only sent when that run saved its user. Native crash and low memory kill events no longer carry the current run's `$exception_steps`. An event linked to a previous run, including the current user's own native crash, no longer carries the current run's registered properties, groups, feature flags, screen name or session, and keeps that run's person processing.
- 6894856: An uncaught `OutOfMemoryError` now adds `$heap_used_bytes`, `$heap_max_bytes` and `$heap_total_bytes` to its `$exception` event, and the SDK keeps a small memory reserve that it frees when one arrives, so the event can still be built.

## 4.5.0

### Minor Changes

- 0a710e3: `captureAi` now learns the largest AI event your project accepts from PostHog and applies it, instead of stopping events at 8 MiB. The SDK starts at 12 MB of properties, follows the `PostHog-Max-Event-Bytes` header on every response from the AI endpoint, keeps the value per project token for the next launch, and checks events already queued against it when a batch is built. An AI event over the limit is now sent without its content (`$ai_input`, `$ai_output`, `$ai_output_choices`, `$ai_input_state`, `$ai_output_state` and `$ai_tools`) and marked with `$ai_content_removal_reason` and `$ai_event_bytes_before_removal`, where it was dropped before. An event PostHog refuses for its size, including a 413 for a request with one AI event, is sent once more without its content. `captureAiMaxEventBytes` now means the largest AI event you want to send, as bytes of serialized properties: it lowers the limit, or raises it above 12 MB until PostHog reports the project's cap, up to 48000000. It is unset by default. The SDK compares the whole serialized event with it plus 64 KiB for the fields around the properties, where the value used to bound the whole event, so the same value now lets up to 64 KiB more through. `DEFAULT_CAPTURE_AI_MAX_EVENT_BYTES` is deprecated; use `CAPTURE_AI_STARTING_MAX_EVENT_BYTES`.

## 4.4.2

### Patch Changes

- 514df08: End session replay network item `duration` when the response body is fully read or closed (or at the response headers when there is no body to read), skip unread or unclosed bodies, and omit `transferSize` on early close or read failure.
- f1257bd: Session replay network items: the SDK's own ingestion requests and WebSocket upgrades are no longer recorded; the URL no longer contains a user name or password; failed requests are recorded without a status; timing is taken around the request on the SDK clock; `transferSize` is omitted when unknown; requests that start while opted out are not recorded.

## 4.4.1

### Patch Changes

- 038fefd: Session replay network timing now follows the remote `capturePerformance` value strictly: it is off until a remote config (cached or new) is loaded, `true` turns it on, a missing or invalid value turns it off, and `reset()` keeps it.

## 4.4.0

### Minor Changes

- 7610f47: Add `PostHog.captureAppFunction`, an extension on `PostHogInterface`, to capture `$app_action_invoked` when an agent or another app calls your Android App Functions.

## 4.3.13

### Patch Changes

- 43c7712: Fix session replay recording nothing on Compose UI 1.13 when `maskAllImages` is on

## 4.3.12

### Patch Changes

- 48973ba: `getAllFeatureFlags()` now returns the flags cached from the previous session before the first flag load, and events and logs captured once that cache has loaded carry them. It returns `null` instead of an empty list when no flags are cached, and a session replay linked flag is now checked against the cached flags until the first flag load, so replay can start before it.

## 4.3.11

### Patch Changes

- 510c518: Drop a `/flags` response that was still in flight when `reset()` ran, so the new identity is no longer served or persisted the previous identity's flags. A reload queued before `reset()` is also skipped.

## 4.3.10

### Patch Changes

- b6763d6: Fix an ANR on Android where `setup()` waited on the main thread while registering for network changes

## 4.3.9

### Patch Changes

- e43eb5a: testing release

## 4.3.8

### Patch Changes

- df398aa: Fix slow `setup()` and ANRs on Android when many feature flag payloads are cached, unless setup reads a flag for session replay (a linked flag or v2 trigger groups) or a cached survey

## 4.3.7

### Patch Changes

- e5fa4de: Fix ANRs on Android 13+ where reading network time blocked the main thread during `setup()` and touch handling
- e5fa4de: Fix an ANR in session replay where the first draw initialized Jetpack Compose classes on the main thread

## 4.3.6

### Patch Changes

- c04a13f: Session replay keeps password fields masked when `maskAllTextInputs` is off, including number password fields (`numberPassword`, typical for PINs) and password fields that also carry flags such as `textNoSuggestions`. The check now reads the input class and variation from `inputType` instead of comparing `inputType - 1` against the password variations, which only matched text passwords without flags.

## 4.3.5

### Patch Changes

- 886f04d: Survey targeting checks and session replay flags no longer send `$feature_flag_called`. A survey's linked, targeting and internal targeting flags are read silently for every key, not only keys starting with `survey-targeting-`. The session replay linked flag and the flags used by v2 trigger groups are still evaluated, but the SDK no longer reports them, so they no longer count as an exposure to an experiment. For v2 trigger group flags this reverses the reporting added in posthog 7.4.0 and posthog-android 4.3.0. Reading a flag from your own code still sends the event once per flag value.

## 4.3.4

### Patch Changes

- d197471: With `sessionReplay` enabled, session replay now sends the touches still waiting in a batch when the app crashes, even without exception autocapture, and when the system reports critical memory pressure (Android 13 and lower), so the replay leading up to a crash or a low-memory kill isn't lost.

## 4.3.3

### Patch Changes

- e1115b7: Session replay now caps each `/s/` request at about 0.9 MB of uncompressed snapshots, as posthog-js does, so a request of large screenshots isn't rejected for being too big. Snapshots past the cap go in the next request, and a snapshot larger than the cap on its own is still sent alone. The queue also flushes as soon as that many bytes are waiting, before `flushAt` snapshots are queued.

## 4.3.2

### Patch Changes

- 4c0f09a: Session replay sends console logs and network requests right away again, together with any touches still waiting to be sent, instead of holding them for up to 2 seconds. Only touches are batched. When the app crashes with an uncaught exception, the touches still waiting are sent to the replay queue before the crash is flushed, waiting at most 300 ms. Native crashes, ANRs and the process being killed still lose them.

## 4.3.1

### Patch Changes

- 0a353ae: Session replay now sends recorded touches, console logs and network requests in batches instead of one `$snapshot` event each, so busy sessions (drawing, stylus input, chatty logs or network traffic) write far fewer event files to disk. A batch is sent when these records pause for 500 ms, every 2 seconds while they keep coming, when the app goes to the background, and when the app calls `stopSessionReplay()`. Records still waiting to be sent when the session changes, when remote config turns recording off, or when the replay discards what it was holding (at most the last 0.5 to 2 seconds) are dropped. So are records still waiting when the app calls `close()`, which turns the SDK off before they are sent.

## 4.3.0

### Minor Changes

- 5b3cfbd: Session replay v2 trigger groups now send `$feature_flag_called` for each flag a group uses, once per flag and not once per group, like the v1 linked flag. This reverses the behavior released in posthog 7.1.0 and posthog-android 4.1.0, which sent no event for v2 flag legs. It applies even when session replay is off in the app, and adds up to one event per flag key and value per launch. A user whose SDK evaluates the group flag now counts as exposed to an experiment on that flag. Until `/flags` responds, the first report of a launch can carry a cached or bootstrapped flag value. The event follows `sendFeatureFlagEvent` and the existing per-value dedupe, so a flag key and value sends no event when it was already reported since the last reset, for example by an app flag read. Under React Native the JavaScript SDK reports these flags and the linked flag, so the native SDK sends none for them.

### Patch Changes

- 5b3cfbd: A feature flag read or a session replay linked flag report while the SDK is opted out no longer marks the flag value as reported, so the first read after `optIn()` sends `$feature_flag_called`. The same holds for a linked flag report made while the SDK is disabled, during a `setup()` after `close()`.

## 4.2.8

### Patch Changes

- 31ffb28: Optional survey questions (open text, rating, single choice and multiple choice) now keep Submit disabled until the question has an answer, and show a separate low-emphasis Skip button below it. Skip sends the empty response (no text, rating or choice selected) and discards any answer already entered. Optional questions that submit automatically when an answer is selected also show Skip. Required and link questions are unchanged. The Skip label is configured with the new `skipButtonText` appearance field (default "Skip"), which can be localized through `translations[lang].skipButtonText`. It is exposed on `SurveyAppearance`, `SurveyTranslation` and `PostHogDisplaySurveyAppearance` for custom survey delegates.
  
  Skipping an optional single-choice question that has an open choice no longer follows the open choice's branch; it moves to the next question, or ends the survey on the last one. Blank text and empty choice lists, including ones a wrapper SDK such as Flutter passes in, are now recorded as unanswered, so they no longer appear as responses or mark a dismissed survey as partially completed. With partial responses enabled, skipping questions before anything is answered no longer sends an empty `survey sent` event.

## 4.2.7

### Patch Changes

- a1723a3: Mask `ImageView`s in session replay whose drawable is an `InsetDrawable` or `LayerDrawable` (including `TransitionDrawable` and `RippleDrawable`) wrapping a bitmap

## 4.2.6

### Patch Changes

- 20a5ae1: Request the remote config again when the network comes back or the app comes to the foreground after the first request failed, so session replay starts on launches that began offline.

## 4.2.5

### Patch Changes

- 0760978: Narrow the R8 keep rules for session replay and surveys to the classes Gson reads and writes, so R8 can shrink and obfuscate the rest of both packages. The rules now ship in the `com.posthog:posthog` jar next to the classes they keep.
- 48238fe: Move the R8 keep rules for the event and feature flag models, Gson and OkHttp from the `posthog-android` AAR into the `com.posthog:posthog` jar (`META-INF/proguard/posthog.pro`), next to the classes they keep. The AAR now ships only the Android rules. The OkHttp rules were in the AAR twice and are now in the jar once. A JVM app that shrinks `com.posthog:posthog` or `posthog-server` with R8 or the ProGuard Gradle plugin now gets these rules too.

## 4.2.4

### Patch Changes

- d08a855: Keep more properties on minimal `$feature_flag_called` events:
  
  - The ingestion inputs `$ip`, `$raw_user_agent`, `$host`, `$timezone` and `$cookieless_extra` now stay on every minimal event, so GeoIP and cookieless processing read the same values they read on other events.
  - `$referring_domain` and the utm and click-ID campaign properties stay, so a session that starts with a flag call keeps its attribution.
  - On posthog-android, `$os_name`, `$os_version`, `$device_type`, `$app_version`, `$os`, `$browser`, `$browser_version`, `$viewport_width`, `$viewport_height` and `$current_url` stay when the event carries them, so a session that starts or ends with a flag call keeps its initial device properties and its entry and end URL. posthog-server does not send minimal flag call events today. When it does, it will strip these, because on a server they describe the request, not the host.

## 4.2.3

### Patch Changes

- faf1657: Fix flags from a `/flags` response being lost from memory and from the cache when session replay has a linked flag, on the first load and after `reset()`.

## 4.2.2

### Patch Changes

- da56822: Compress request bodies and the React Native plugin's capture requests with the same internal gzip code. Requests are unchanged.

## 4.2.1

### Patch Changes

- be8762d: Expose the SDK's gzip helper to the PostHog React Native plugin as `@PostHogInternal`, so React Native capture requests are compressed with the same code.

## 4.2.0

### Minor Changes

- 7b59d91: Session replay now also masks all text and all images when the project setting in remote config turns them on (sessionRecording.masking.mobile.maskAllText and maskAllImages). The app config can still mask more; the project setting never turns masking off. Flutter apps get this once posthog-flutter reads the resolved masking flags.

## 4.1.0

### Minor Changes

- ae859cb: Support session replay v2 trigger groups from remote config
  
  Session replay sampling now handles negative hashes like posthog-js, so a session gets the same sampling decision on mobile and web
  
  Session replay event triggers now match the event after the `beforeSend` hooks, like posthog-ios and posthog-js: an event a hook drops no longer starts recording, and a renamed event matches under its new name

## 4.0.3

### Patch Changes

- beace75: Wait for a survey's activation event before evaluating its feature flags.

## 4.0.2

### Patch Changes

- 9884270: Stop sending `$sdk_debug_replay_*` and `$sdk_debug_session_start` on events while session replay is intentionally off (disabled in config, stopped by the app, or turned off remotely). `$recording_status` is still sent as `disabled`. Sampled-out and trigger-pending sessions are unchanged.

## 4.0.1

### Patch Changes

- b41e72d: Only attach `$sdk_debug_pending_queue_size` once the event queue reaches `flushAt`, so healthy queues no longer add it to every event

## 4.0.0

### Major Changes

- e291b29: - See the [posthog-android 3.x.x to 4.0.0 migration guide](https://github.com/PostHog/posthog-android/blob/main/MIGRATION.md) for upgrade steps
  - Make Gradle upgrade `posthog-server` to 2.26.0 or later when core `posthog` 7.x.x is in the same build, since older `posthog-server` versions crash at runtime on it
  - **Breaking:** stop supporting core `posthog` on its own through `PostHogStateless.with`, which is now deprecated. Use it through `posthog-android` or `posthog-server`
  - **Breaking:** send analytics events to capture v1 (`/i/v1/analytics/events`) with the project token in an `Authorization: Bearer` header, replacing any `Authorization` header in `requestHeaders`. Reverse proxies must serve the path. A 404 keeps events queued, retries them and prints one warning even when `debug` is off. A 401 drops the batch and prints one warning about proxies that strip `Authorization`
  - **Breaking:** drop events when a capture request gets a non-retryable status (including 3xx), a 2xx without per-event results, or a redirect other than a 307 or 308 to the same origin as `host` (followed at most 5 times). Retry 404, 408, 429, 500, 502, 503 and 504
  - **Breaking:** cap a `Retry-After` wait at 30 seconds, read it as a minimum wait and accept an HTTP date, and add up to 25% random jitter to the backoff, which still doubles from 1 to 30 seconds, for events, session replay and logs
  - **Breaking:** drop events with an empty name before sending them, including one `beforeSend` renames to `""`. PostHog also drops events with an empty distinct ID or a name or distinct ID over 200 bytes
  - **Breaking:** send `$session_id` and `$window_id` as top-level `session_id` and `window_id` fields, dropping non-string values
  - **Breaking:** send `$process_person_profile`, `$cookieless_mode`, `$ignore_sent_at` and `$product_tour_id` as capture options instead of properties. PostHog drops an event whose option value it can't read
  - **Breaking:** set the `process_person_profile` option to `false` only when person processing is off, instead of adding a `$process_person_profile` property to every event
  - **Breaking:** let a `process_person_profile` option or `$process_person_profile` property set to `true` turn person processing on for an event even with `PersonProfiles.NEVER`
  - **Breaking:** let registered super properties override properties the SDK sets, such as `$os_name`, and let super and event properties override `$is_identified`, `$process_person_profile` and the session replay debug properties
  - Ignore a registered `$process_person_profile` or `process_person_profile` option on `$identify`, `$create_alias`, `$merge_dangerously`, `$groupidentify`, `$set` and `$set_once`, so a registered `false` doesn't stop identifying users
  - **Breaking:** fill `$lib` and `$lib_version` last and as a pair, only when the event doesn't name its library. A `$lib` you register or pass is sent as it is, without the SDK's version
  - **Breaking:** let `userProperties`, `userPropertiesSetOnce` and `groups` win key by key over `$set`, `$set_once` and `$groups` maps in the same call's properties, and merge a `$groups` map in properties into the groups set with `group()`
  - **Breaking:** keep the event's own uuid when `beforeSend` returns an event with another uuid
  - **Breaking:** disable the SDK at setup when `projectToken` is a personal API key (`phx_...`), as for an empty token, and print a warning for both even when `debug` is off
  - **Breaking:** add an `options` parameter to `capture`, `screen`, `identify`, `setPersonProperties`, `alias`, `group` and `captureException`. Java callers pass `null` for it
  - **Breaking:** add `onFeatureFlags()`, `setAppLanguage()`, `captureAi()` and the `options` parameters to `PostHogInterface`, and move `identify(distinctId, userProperties, userPropertiesSetOnce)` from `PostHogCoreInterface` to `PostHogStatelessInterface`. Classes that implement these interfaces must add them
  - **Breaking:** rename `PostHogConfig.maxRetries` to `pushNotificationSubscriptionMaxRetries`
  - **Breaking:** remove the deprecated `apiKey` property and the `PostHogConfig(apiKey = …)` and `PostHogAndroidConfig(apiKey = …)` factories. Use `projectToken`
  - **Breaking:** remove the deprecated `propertiesSanitizer` option and `PostHogPropertiesSanitizer`. Use `addBeforeSend`
  - **Breaking:** remove the deprecated `evaluationEnvironments` option. Use `evaluationContexts`
  - **Breaking:** remove the deprecated `remoteConfig` option. The SDK always loads remote config at setup
  - **Breaking:** enable `surveys` by default. Surveys display when the app depends on `posthog-android-surveys-compose` or sets `surveysConfig.surveysDelegate`; set `surveys = false` to keep them off
  - **Breaking:** remove the deprecated `getFeatureFlagPayload()`. Use `getFeatureFlagResult(key, sendFeatureFlagEvent = false)?.payload`
  - **Breaking:** remove the `defaultValue` parameter from `getFeatureFlag()`, which returns `null` for a missing flag or a disabled SDK. A positional `Boolean` second argument now sets `sendFeatureFlagEvent`, and `$feature_flag_called` no longer reports a fallback as the flag's value
  - **Breaking:** leave `$feature_flag_response` out of `$feature_flag_called` for a missing flag instead of sending an empty string
  - **Breaking:** remove `PostHogConfig.onFeatureFlags`. Call `PostHog.onFeatureFlags(callback)` before `setup()` instead
  - **Breaking:** replace `PostHogOnFeatureFlags` with `PostHogFeatureFlagsCallback` in `reloadFeatureFlags()`, which receives a `PostHogFeatureFlagsLoaded` with the enabled flags, their values and `errorsLoading`
  - **Breaking:** return `null` from `getFeatureFlagResult(key)?.payload` for a payload that isn't valid JSON, such as plain text, a malformed or empty string, or a JSON `null`
  - **Breaking:** return `enabled = false` from `getFeatureFlagResult()` and leave the flag out of `PostHogFeatureFlagsLoaded` and `$active_feature_flags` for a feature flag whose variant is an empty string, as `isFeatureEnabled()` already does
  - **Breaking:** make SDK-internal helpers in `com.posthog.internal` non-public
  - Add `captureAi()` to send AI events such as `$ai_generation` to `/i/v1/ai/events` on their own disk queue, returning the event uuid or `null` when the event isn't queued, with the `captureAiCompression`, `captureAiMaxQueueSize`, `captureAiTimeout` and `captureAiMaxEventBytes` options
  - Add `onFeatureFlags()` to listen for every feature flags load (on the main thread on Android), returning a `PostHogFeatureFlagsSubscription` you can `unsubscribe()`
  - Add the `$app_language` property with the language the app displays on Android 13+, and `setAppLanguage()` to set it on every version
  - Add internal APIs so wrapper SDKs can run their own `beforeSend` on the fully built event
  - Add internal APIs so wrapper SDKs can register capture options sent with every event
  - Send events queued on disk by 3.x.x through capture v1 after the update
  - Upgrade `posthog-android` to 4.0.0 when an app pins core `posthog` 7.x.x next to `posthog-android` 3.x.x, which would otherwise crash with `NoSuchMethodError` (Gradle builds only)
  - Send a `PostHog-Request-Id` header with each capture request, which reverse proxies must pass through
  - Cap a capture request at about 5 MiB of events and send as soon as that much is queued
  - Use the current distinct ID when the `distinctId` argument to `capture` is empty or whitespace-only, instead of dropping the event
  - Stop storing or matching the person-properties deduplication hash for a `$set` sent with `process_person_profile: false`
  - Stop printing analytics and AI event request and response bodies, property values and `beforeSend` exception messages in debug logs, and log per-batch drop and retry counts instead
  - Fix losing an event whose properties hold a nested map with non-string keys. Number, boolean and `null` keys are converted to strings
  - Fix removing `null` elements from lists and arrays in event properties, which moved later elements to lower indexes. They're sent as JSON `null` at their position, as is an element that can't be serialized
  - Fix `beforeSend` edits reaching the caller's nested maps and lists, by giving each hook its own copy
- e291b29: - **Breaking:** remove wireframe session replay and the `screenshot`, `drawableConverter` and `debouncerDelayMs` options of `PostHogSessionReplayConfig`. Use `throttleDelayMs` instead of `debouncerDelayMs`. Replay always records masked screenshots, so apps that relied on the default now upload screenshots and should mask custom-drawn views, maps and video, or turn replay off
  - **Breaking:** apply `Modifier.postHogMask()` and `Modifier.postHogUnmask()` only to the element and its children, mask Compose text that draws past its layout box in full, and mask nodes using `Modifier.clearAndSetSemantics` while text or image masking is on
  - **Breaking:** send a dialog's dim and a dialog masked whole as screenshot images instead of styled wireframe shapes
  - **Breaking:** change `$locale` to the first language in the device settings as a full language tag, such as `zh-Hant-TW`, instead of `Locale.getDefault()`
  - **Breaking:** skip deep link query parameters whose name starts with `$` in the `Deep Link Opened` event
  - **Breaking:** make SDK-internal helpers in `com.posthog.android.internal` and `com.posthog.android.replay.internal` non-public
  - Keep the text of a padded `EditText` or `Button` masked up to the edge where a scrolling parent clips it
  - Always set `$sdk_debug_replay_capture_mode` to `screenshot`

## 3.77.1

### Patch Changes

- b3afe48: Treat failed detailed feature flag records as unavailable values and payloads, independently of response-wide errors. Preserve successful cached values on errored client refreshes and same-context local decisions during server fallback. Report failed direct reads as evaluation failures without tracking caller defaults as evaluated responses.

## 3.77.0

### Minor Changes

- cad8645: Add disableGeoIp configuration to skip GeoIP enrichment for analytics events and feature flag requests.

## 3.76.2

### Patch Changes

- d81b06d: Drop native crashes recorded while the SDK was opted out instead of sending them after `optIn()`. `PostHogNativeCrashIntegration` is now always registered so consent changes are recorded; it still scans only when `captureNativeCrashes` is enabled.

## 3.76.1

### Patch Changes

- 85142d6: Fix Compose modal scrims masking the whole window as an image, which recorded a `ModalBottomSheet` as a solid black frame

## 3.76.0

### Minor Changes

- e9a8f5d: Compose activity and dialog windows into one scene in screenshot-mode session replay.

## 3.75.3

### Patch Changes

- b17ca78: Stop recording session replay touches that land inside a `ph-no-capture` view or a `postHogMask()` Compose node

## 3.75.2

### Patch Changes

- 784571b: Survey eligibility checks no longer send `$feature_flag_called` events for keys starting with `survey-targeting-`, matching posthog-js. Other flag keys retain their configured tracking behavior, and linked-variant lookups remain silent.

## 3.75.1

### Patch Changes

- f459156: Session replay now masks Jetpack Compose images that have no content description, such as `Image` or Coil `AsyncImage` with `contentDescription = null`, when `maskAllImages` is enabled.

## 3.75.0

### Minor Changes

- 3366547: Support Firebase Installation ID (FID) push registration. When the app enables `firebase_messaging_installation_id_enabled`, the SDK registers the FID instead of calling the deprecated `getToken()`. Forward `onRegistered` to `registerPushNotificationToken(installationId, appId)` to refresh the subscription even when the FID is unchanged. Automatic startup registration still skips previously delivered subscriptions, and pending registrations retain their retry backoff.

## 3.74.2

### Patch Changes

- c09b501: Discard a session replay screenshot in screenshot mode when a view with content to mask is animating or in a transient state, instead of recording that view unmasked
- c09b501: Record windows that set `FLAG_SECURE` as a fully masked session replay screenshot in screenshot mode, without their pixels or touches
- c09b501: Record windows that set `FLAG_SECURE` as a solid black session replay frame in wireframe mode, without their views, text or touches

## 3.74.1

### Patch Changes

- 3280f6c: Session replay now masks the children of a `ph-no-capture` view, so content that draws outside an unclipped container is no longer recorded. While one of those children is animating, the snapshot may be skipped.
- 0310daf: Fix session replay recording into the opted-out session when a linked feature flag or pending remote config delayed its restart after `optIn()`.

## 3.74.0

### Minor Changes

- 5f5cee2: Session replay screenshots now default to one pixel per dp (about 1/9 of the pixels on a 3x screen, so smaller uploads), using a filtered downscale that keeps small text readable. Set `screenshotScale = 1f` to keep native resolution.
  
  **Breaking change to the experimental `screenshotScale`:** its type changes from `Float` to `Float?`, and `null` (the new default) means one pixel per dp. Explicit values keep their meaning, and assigning one (`screenshotScale = 0.5f`) still compiles. Code compiled against 3.63.x must be rebuilt. Kotlin code that reads it into a `Float` no longer compiles, and Java code that reads it into a `float` throws `NullPointerException` while it is unset.

## 3.73.1

### Patch Changes

- 6a80525: Avoid unnecessary Calendar allocations when reading device-clock timestamps.

## 3.73.0

### Minor Changes

- 5809b4f: Add `$is_sideloaded` to the static context, reporting whether the app was installed outside a known app store

## 3.72.10

### Patch Changes

- cb6fe68: Fix `beforeSend` running twice for each captured event, which discarded the hook's changes to `distinctId`, `timestamp` and `uuid` and compounded random sampling

## 3.72.9

### Patch Changes

- fb584fd: Upgrade OkHttp to 4.12.1 to block compromised eMudhra intermediate certificates.

## 3.72.8

### Patch Changes

- 42cc183: Stop reading the network carrier synchronously while capturing events, which could cause ANRs at app start. Events captured before the first background read finishes, such as `Application Installed` and the first `Application Opened`, are sent without `$network_carrier`.

## 3.72.7

### Patch Changes

- 98315b9: Stop session replay, autocapture and other integrations while opted out, and restart them on `optIn()`. Replay restarts in a new session if the app wanted it on at opt-out: `sessionReplay` is enabled or the app called `startSessionReplay()`, and the app hasn't called `stopSessionReplay()` since.

## 3.72.6

### Patch Changes

- ee5e1e3: `alias()` now also sends the current `distinct_id` in the `$create_alias` event properties, alongside `alias`, matching posthog-js
- 9192756: Keep `$recording_status`, the replay trigger statuses and the replay buffer length on every captured event. Add the remaining `$sdk_debug_*` session replay properties and `$sdk_debug_session_start` only to SDK events (names starting with `$`, excluding `$feature_flag_called` and `$snapshot`), at most once every 30 seconds. Remove `$sdk_debug_current_session_duration` and `$sdk_debug_replay_throttle_delay_ms`.

## 3.72.5

### Patch Changes

- 815d270: Fix screenshot-mode session replay masks staying at stale positions while the soft keyboard pans the window, which exposed masked input values.

## 3.72.4

### Patch Changes

- c5e788b: Report a missing runtime dependency instead of disabling an integration in silence. When an integration cannot be built or installed because a class is absent, the SDK now logs a warning that names the Maven artifact the build excludes, even when debug is off, and keeps the other integrations. A build that excludes `com.squareup.curtains:curtains` turns off session replay, interaction autocapture and touch tracking, and said nothing useful about it before.

## 3.72.3

### Patch Changes

- 683a4e0: Fix screenshot-mode session replay geometry reads corrupting app layout and screenshot masks.

## 3.72.2

### Patch Changes

- 0859ca7: Fix repeat trigger events restarting a survey's `surveyPopupDelaySeconds` delay; a custom `PostHogSurveysDelegate` that can't show a survey must now call `onSurveyClosed`. Flutter apps should use posthog_flutter 5.50.13 or later, since earlier versions can stop showing surveys until the app restarts.

## 3.72.1

### Patch Changes

- fb21f39: Retry feature flag requests that fail with a DNS or TLS transport error, instead of only timeouts, EOF, and connection resets

## 3.72.0

### Minor Changes

- 8c11301: Add `projectToken` to `PostHogConfig` and `PostHogAndroidConfig` and deprecate `apiKey` (Kotlin subclasses calling `super(apiKey = ...)` must switch to `projectToken =`)

### Patch Changes

- 5ffdcae: Start the survey wait period when a survey shows, so a restart before close does not skip it

## 3.71.7

### Patch Changes

- d3bb5db: `screen(screenTitle, properties)` now always records `screenTitle` as `$screen_name` on the `$screen` event, ignoring a `$screen_name` key in `properties`. Pass the name you want recorded as `screenTitle`.

## 3.71.6

### Patch Changes

- 4c562de: Require Okio 3.11.0 or later to prevent corrupt gzip request bodies when Android's JNI layer copies compression buffers. This includes the upstream DeflaterSink fix and retains the Kotlin 2.0 compatibility target. Applications overriding transitive dependencies should allow the updated Okio version.

## 3.71.5

### Patch Changes

- d811091: Split session replay uploads at session or distinct ID changes so queued snapshots retain their original attribution. Send boundary-separated groups sequentially within the existing batch limit, preserving failed and unsent snapshots for retry.

## 3.71.4

### Patch Changes

- 3d0717c: Fix session replay staying active after an explicit stop when it raced an automatic restart with `sessionReplay = false`

## 3.71.3

### Patch Changes

- 572b972: Stop session replay when the remote config reports the mobile recordings quota as exceeded (`quotaLimited` contains `mobile_recordings`). Replay resumes once a later remote config no longer reports it.

## 3.71.2

### Patch Changes

- 32d2898: Stop event properties from overriding `$process_person_profile` and `$is_identified`, so a caller-supplied `true` can no longer create person profiles when `personProfiles` is `NEVER` or the user is anonymous under `IDENTIFIED_ONLY`, matching posthog-ios and posthog-js. Per-event values for these two properties are now ignored; use `beforeSend` if you need to rewrite them

## 3.71.1

### Patch Changes

- 11c1121: Fix native (NDK) crash events being stamped at the wrong time when the device clock disagrees with network time

## 3.71.0

### Minor Changes

- 51ec9cb: Add the `compression` config (`PostHogCompression.GZIP` / `NONE`) so an app can send request bodies uncompressed, e.g. when a managed Android work profile alters the compressed body in transit.

## 3.70.0

### Minor Changes

- c80eabf: Support survey partial response collection. When enabled, submit cumulative answers after each question with a stable submission ID and completion status, matching posthog-js.
  
  Persist unfinished survey progress across app restarts and restore the submission ID, collected answers, and next question. Clear progress on completion, dismissal, SDK reset, and incompatible survey updates. The Compose renderer starts at the restored question. Custom delegates opt in through `PostHogSurveysResumeAwareDelegate`; other delegates start fresh.
  
  Keep unfinished surveys across Activity teardown, preserve unreadable progress during Direct Boot, and invalidate delayed responses on reset without mixing user identities.
  
  Use the existing delegate cleanup callback on reset, including custom renderers. Discard visible, delayed, and retained Compose survey input while preserving fresh presentations when a delegate is reused. Reset generations remain internal to the SDK.
  
  Preserve unfinished progress when startup has no cached survey configuration; confirmed empty survey lists still clear removed surveys.

## 3.69.0

### Minor Changes

- 1a34c72: Attach `$recording_status` and `$sdk_debug_*` replay properties to captured events.
  
  `PostHogQueueInterface` gains `size` and `PostHogSessionReplayHandler` gains `debugProperties()`; custom implementations of these internal interfaces must add them.

## 3.68.0

### Minor Changes

- a4468e0: Add opt-in rage and dead tap detection for Android Views and Jetpack Compose, independent of session replay.
- 05bf361: Add opt-in `captureElementInteractions` for actionable View and Compose taps, independent of session replay. Emits privacy-safe `$autocapture` events with browser-compatible element properties (types, resource IDs/test tags and hierarchy positions), the mobile `touch` event type and window-local touch coordinates in dp, never text or input values. Add keyed View and Compose subtree exclusions and respect explicit replay masking.

### Patch Changes

- 8aedddd: Remember each project's app version and build even when lifecycle events are disabled or suppressed, including version-name changes with an unchanged build, so later launches report the correct previous version without false Application Installed events.

## 3.67.0

### Minor Changes

- d0a59ab: Support survey targeting by a specific linked feature flag variant.

## 3.66.4

### Patch Changes

- 9c83392: Support skipSubmitButton for survey rating and single-choice questions. The Compose renderer submits eligible selections immediately and hides the submit button; multiple-choice questions and single-choice questions with an open option retain explicit submission.

## 3.66.3

### Patch Changes

- 26b78ae: Fix automatic deep-link capture for warm `singleTop` and `singleTask` activity launches. Call `setIntent(intent)` in `onNewIntent` so the SDK can capture the new intent on resume. Repeated resumes do not duplicate the event, while distinct intents with the same URL are captured separately.

## 3.66.2

### Patch Changes

- 1293056: Stop sending the unused `platform` field when registering a device for push notifications. The API resolves the provider from `app_id` alone and ignores `platform`, so the field was dead weight. It was also the only field in the request without `@SerializedName`, which meant R8 renamed it in minified release builds. Removing it drops that failure mode instead of working around it.

## 3.66.1

### Patch Changes

- 57ae6ed: fix: stop retrying push registration when the project API key is not valid
  
  A device that gets `401 invalid_api_key` from the registration endpoint stops sending push
  registrations for that key instead of re-posting on every app open. Adds the internal
  `PostHogPreferences.PUSH_SUBSCRIPTION_REJECTED` key, which holds that verdict and survives `reset()`.

## 3.66.0

### Minor Changes

- 853ec7d: Add the internal `persistOptOut` config so a wrapper SDK that owns consent can stop a persisted opt-out from overriding the value it passes to setup.

## 3.65.2

### Patch Changes

- e1523b5: Send `$groupidentify` through `capture()` so it carries the session id, identity flags and shared properties like every other event, matching posthog-js

## 3.65.1

### Patch Changes

- 6e57336: Cut the heap a session replay screenshot needs. The Base64 encoder buffer was sized from the bitmap's `allocationByteCount`, so every capture reserved a second full uncompressed frame, about 10 MB on a 1080x2400 screen, for a payload that lands in the tens of kilobytes. The buffer is now sized from a compressed estimate, and the compressed bytes stream straight into the encoder instead of being held in an intermediate array. Devices with a small heap were running out of memory on this allocation at the default 1 second capture cadence.

## 3.65.0

### Minor Changes

- 61c1a0e: Change `capturePushNotificationOpened` to skip a PostHog-sent notification open already captured in the last 5 minutes (same `invocation_id` and `action_id`), unless the payload's `google.message_id` differs.

## 3.64.1

### Patch Changes

- 20c72a2: Move replay buffer initialization and leftover-file cleanup off the SDK setup thread onto the replay executor to reduce main-thread startup stalls, including when session replay is disabled.
- 1ae7aed: Resolve the cache directory and package information at most once per SDK setup, only when needed, and reuse the results across startup consumers.

## 3.64.0

### Minor Changes

- 58294dc: Add `PostHogSessionReplayConfig.captureTouches` (default `true`) to disable touch coordinate recording during SDK initialization independently of screenshots and view capture. Runtime changes are not supported.

## 3.63.1

### Patch Changes

- 231caaf: Discard replay snapshots that cross a recording stop or session change, preserving the next session's initial keyframe and the captured frame's session identity.

## 3.63.0

### Minor Changes

- 80a5370: Add experimental `sessionReplayConfig.screenshotScale`, `screenshotCompressionQuality`, and `screenshotColorMode` options. Scale is clamped to 0.1–1.0 and WebP quality to 0–100; defaults remain full resolution, quality 30, and ARGB_8888. RGB_565 can reduce bitmap memory at the cost of color precision and alpha. Screenshot destinations are reused when available, and idle destinations are released when recording stops; pending PixelCopy destinations are never reused before completion.

## 3.62.0

### Minor Changes

- 5e3267b: Add `PostHogAndroid.capturePushNotificationOpened(intent)` to capture `$push_notification_opened` for a launch intent the SDK was installed too late to read. In the published test fixtures, `PostHogFake.optOut()` and `optIn()` now change what `isOptOut()` returns, where they were previously no-ops.

## 3.61.3

### Patch Changes

- 0e6d7a4: Fix: a session recording started by an event trigger now checks the same gates as every other start path. A matching event used to start recording even when `PostHogConfig.sessionReplay` was false, the project flag was off, or sampling excluded the session, so an app that gates replay behind its own feature flag recorded the users the flag excluded. A manual start can still wait for a matching event, and `PostHog.stopSessionReplay` cancels that pending request.

## 3.61.2

### Patch Changes

- 456f790: Skip redundant session replay captures while a window has a queued capture or unfinished PixelCopy callback.

## 3.61.1

### Patch Changes

- da718a6: Fix: session replay no longer discards every screenshot on Jetpack Compose apps. A Compose window recomposes on almost every frame, and the default redraw guard can never classify a Compose redraw as animation-only, so it dropped each frame and the recording showed a blank gray screen (and, with no first snapshot, "this recording can't be played"). Compose-rooted windows now use the mask-alignment verification path, which keeps frames through pixel-only redraws. Session replay also logs a warning after several screenshots are discarded in a row, so a blank recording is no longer silent.

## 3.61.0

### Minor Changes

- 0f6b31a: Re-publish `posthog-android` so it resolves `posthog` 6.34.0, which carries the survey intro screen appearance fields (`displayIntroScreen`, `introScreenHeader`, `introScreenDescription`, `introScreenDescriptionContentType`, `introScreenButtonText`). `posthog-android` exposes the core SDK via `api`, so custom survey delegates consuming `PostHogDisplaySurveyAppearance` through this artifact could not see the new fields while its published dependency stayed pinned to 6.33.7.

## 3.60.8

### Patch Changes

- 58aa3e7: Fix surveys scoped to web via a CSS selector or URL display condition leaking onto native Android. Surveys with `conditions.url` and/or `conditions.selector` are now excluded from active matching surveys, since those conditions can only be evaluated in a browser DOM. This mirrors the exclusion already shipped in posthog-ios and posthog-react-native.

## 3.60.7

### Patch Changes

- e0827f0: Fix session replay started with `sessionReplay = false` staying stopped for the rest of the process after an internal stop, such as the session being cleared while the app is backgrounded.

## 3.60.6

### Patch Changes

- 31b805f: Prevent malformed survey JSON from throwing while logging deserialization errors.

## 3.60.5

### Patch Changes

- 42dcb3d: Prevent date arithmetic from overflowing for large second offsets.
- 130ecd1: Fix manually started session replay being stopped by a queued session-rotation callback when automatic replay is disabled with `sessionReplay = false`.

## 3.60.4

### Patch Changes

- 8773f4d: Fix: `close()` now flushes pending events before tearing down the queue, so events captured shortly before shutdown are no longer left stranded until the SDK is re-initialized. Also fixes `PostHogMemoryQueue.flush()` (used by `posthog-server`) to dispatch on the queue's executor instead of running synchronously on the caller's thread, so it can no longer race ahead of an in-flight `add()` and see an empty queue.

## 3.60.3

### Patch Changes

- 34e90b5: Fix `beforeSend` hook chaining so each hook receives the previous hook's output.

## 3.60.2

### Patch Changes

- 4fd466a: `PostHogStateless` now builds every `$exception` event through a single internal route
  (`captureExceptionEvent`), which `captureExceptionStateless` delegates to. The route owns the
  `errorTrackingConfig.ignoredExceptionTypes` prefilter, the coerce-then-merge property order and the
  personless distinct-id fallback, and it can carry the event fields `captureExceptionStateless`
  cannot express (groups, an explicit timestamp), so SDK layers that need those no longer have to
  re-implement the pre-capture steps and drift from the guarded path. Caller properties are supplied
  as a provider that runs only after the enabled/opt-out and ignore-list gates pass, so expensive
  enrichment is never computed for an event that is about to be dropped. `$exception` events carry no
  person properties: they are ingested by a separate error-tracking pipeline with no ordering
  guarantee against the person pipeline, so `$set`/`$set_once` are dropped server-side. Capture
  behavior is unchanged; the addition is internal (`@PostHogInternal`) and visible only because of
  the multi-module architecture.

## 3.60.1

### Patch Changes

- 3e09338: Skip push token registration when the project has no push integration for the app_id, using the `push.appIds` list published in remote config. A device whose project configures push later re-registers on the next config load rather than staying unreachable.

## 3.60.0

### Minor Changes

- 470c1fa: Add native (NDK) crash capture on Android 12+, opt-in via `errorTrackingConfig.captureNativeCrashes`. On startup the SDK reads the native crash records the OS kept (`ApplicationExitInfo` tombstones) and captures an `$exception` event per crash with raw native stack frames and `$debug_images`, so PostHog symbolicates them against `.so` debug symbols uploaded with `posthog-cli symbol-sets upload`.

## 3.59.0

### Minor Changes

- 34b1647: Release the shared `ThrowableCoercer` error-tracking improvements (shipped in core 6.32.0, PostHog/posthog-android#669) in the Android and server artifacts:

  - Each `$exception_list` item's mechanism now carries `exception_id` (0-based position); cause items get `parent_id` and mechanism `type: "chained"`, suppressed exceptions (`Throwable.suppressed`) are serialized with mechanism `type: "suppressed"` and the holder's `parent_id`. A single-item list carries no ids, matching the other SDKs. The ids are emitted on the wire for cross-SDK parity; PostHog ingestion does not persist them yet.
  - Caps: at most 50 items per `$exception_list` and 64 frames per stacktrace (keeps the frames nearest the crash); the cap bounds the traversal itself.
  - Compiler-generated frames (JVM and Kotlin lambdas, Android D8/R8 desugared lambdas and outlines, Spring CGLIB proxies, reflection accessors, dynamic proxies) are flagged with `method_synthetic: true` rather than dropped.
  - New `PostHogErrorTrackingConfig.inAppExcludes` to force frames out of `in_app` (excludes win over `inAppIncludes`); matching happens against runtime class names before symbolication.

  All field/key names and `platform: "java"` are unchanged; the additions are backwards compatible on the wire.

## 3.58.4

### Patch Changes

- 7efc609: Clarify that event timestamps are serialized in UTC, and make session replay log timestamp handling more robust by parsing timezone-independent logcat epoch timestamps instead of local wall-clock timestamps.

## 3.58.3

### Patch Changes

- b4e79ff: Add opt-in mask-alignment verification for session replay screenshots. Set `sessionReplayConfig.verifyScreenshotMaskAlignment` to `true` to capture continuously animated screens that the default redraw guard may discard, including screens with indeterminate spinners, animated GIFs, Lottie, Material progress indicators, and Compose infinite animations.

  - Draw-dirty tracking is scoped per window, so a redraw in one window does not affect another window's capture.
  - When enabled, mask rects are sampled before and after the pixel copy. A redrawn frame is kept only when the rects remain identical, no layout pass ran, and both walks completed with trustworthy geometry.
  - Mask verification fails closed when a rendered view cannot be placed, the Compose semantics pass times out, or PixelCopy times out before masks are painted.

## 3.58.2

### Patch Changes

- 71b632d: Fix: opting back in now re-arms push notifications without an app restart. After a logout unregister clears the device token, `optIn()` refetches the FCM token and re-registers the device (when `capturePushNotificationSubscriptions` is enabled) instead of only restoring consent (#675).

  Adds a public `PostHogOptInReceiver` interface that integrations can implement to be notified when the user opts back in via `optIn()`.

## 3.58.1

### Patch Changes

- 7825f07: Fix: opting out no longer strands an in-flight push unregister. The unregister `DELETE` is data removal, so it now completes even after `setOptOut(true)` instead of leaving the server-side subscription active for the whole opted-out period (#675).

## 3.58.0

### Minor Changes

- 08d7a83: Add push notification support for PostHog Workflows. Register device push tokens with `registerPushNotificationToken(...)` (auto-registered from Firebase Cloud Messaging when `firebase-messaging` is on the classpath), and capture opens with `capturePushNotificationOpened(...)` (cold-start tray taps are auto-detected). Both are on by default and can be turned off with the new `capturePushNotificationSubscriptions` and `capturePushNotificationOpened` config flags. On `reset()` the token is unregistered for the logged-out user and re-registered under the new anonymous id, and `unregisterPushNotificationToken()` lets you unregister manually.

## 3.57.0

### Minor Changes

- 3b4c23e: Send minimal `$feature_flag_called` events when the server opts the team in. When the v2 `/flags` response carries a top-level `minimalFlagCalledEvents: true` AND the evaluated flag's `has_experiment` metadata is `false`, the event's properties are reduced to a strict allowlist (`$feature_flag`, `$feature_flag_response`, `$feature_flag_has_experiment`, the `$feature_flag_*` evaluation-debug properties, `$groups`, `$process_person_profile`, `$session_id`, `$window_id`, `$lib`, `$lib_version`), stripping registered super properties, the static/dynamic context envelope, the `$feature/<key>` enumeration, and `$active_feature_flags`. Any missing signal (field absent from the response or cache, legacy response shape, `has_experiment` unknown) keeps the full legacy event shape, and experiment-linked flags always send the full envelope. The gate is cached alongside the flags so it survives restarts.

## 3.56.8

### Patch Changes

- cf1cea2: Fix `identify()` leaving a user anonymous when the supplied ID already matches the persisted distinct ID (for example after a non-identified bootstrap seeded the same ID). The SDK now marks the user identified and captures a person-processed `$set` event.

## 3.56.7

### Patch Changes

- fdf921d: Error tracking autocapture now installs the uncaught-exception handler on the very first app launch, before the remote config (`/flags`) response arrives, so an uncaught exception in that startup window is no longer missed. Local `errorTrackingConfig.autoCapture` stays the primary gate; remote config acts only as a kill-switch, uninstalling the handler if the resolved config reports `autocaptureExceptions: false`.

## 3.56.6

### Patch Changes

- 932118f: Prevent duplicate integration installation during concurrent SDK setup.

## 3.56.5

### Patch Changes

- d23697e: Fix a manually configured `releaseIdentifier` being overwritten by the auto-generated fallback (`applicationId@versionName+versionCode`), which broke proguard symbolication due to the map-id mismatch. A pre-set `releaseIdentifier` is now preserved; the value from `posthog-meta.properties` is used when nothing was set, and the fallback only when neither exists.

## 3.56.4

### Patch Changes

- 5433f29: Stop querying Android connectivity services synchronously while capturing events.

## 3.56.3

### Patch Changes

- b3c6ccc: Avoid main-thread IPC candidates in screen autocapture and device type detection. Screen autocapture now uses the activity's current title, which may produce a different `$screen_name` for `$screen` events when apps set titles dynamically.

## 3.56.2

### Patch Changes

- 4304d39: Fix session replay capturing nothing on screens with a continuously-rendering surface/texture-backed view (e.g. Rive).
  Such libraries render on their own worker thread and never set `View.hasTransientState()`, so every frame was discarded as a "screen change". The animation-only redraw heuristic now also detects an actively-rendering `SurfaceView`/`TextureView` in the tree, whose geometry stays stable so masks remain aligned, and keeps the frame instead of dropping it.

## 3.56.1

### Patch Changes

- ad72001: Prevent session replay from crashing when an image uses a `BitmapDrawable` with a null bitmap.

## 3.56.0

### Minor Changes

- 2f95ef9: Send error tracking stack frames in canonical bottom-up order: `frames[0]` is the outermost/entry point and the last frame is the crash site. Previously frames were emitted in Java's native innermost-first order. This aligns the wire format with the cross-SDK convention and affects both the `posthog-android` and `posthog-server` `$lib`s, which share the exception coercer.

## 3.55.3

### Patch Changes

- 0e3a3d0: Fix session replay dropping screen captures that fall inside a Throttler window but are not themselves throttled: the Throttler now always forwards the first event in a new window even when the per-second rate cap is reached, so no screens are silently skipped.

## 3.55.2

### Patch Changes

- c32c8a7: fix: also send the device user agent as $raw_user_agent, the standardized property PostHog's server-side classification reads

## 3.55.1

### Patch Changes

- 4664efd: Stop querying network time on every timestamp. `PostHogAndroidDateProvider.currentTimeMillis()` called `SystemClock.currentNetworkTimeClock().millis()` on each invocation, which performs a Binder IPC to a system service — so hot paths like the session-replay touch interceptor did an IPC on the main thread for every touch and could ANR under load. Network time is now sampled at most once per minute and intermediate timestamps are derived from the monotonic `elapsedRealtime` delta, preserving network-time correction without the per-call IPC.
- d341719: Fix a crash when `PostHogAndroid.setup()` runs in Direct Boot mode (after a reboot, before the user first unlocks the device): accessing SharedPreferences in credential encrypted storage threw `IllegalStateException` and took the host app down. The SDK now resolves SharedPreferences lazily, buffers writes in memory while storage is locked, and flushes them on the first access after unlock.
- d341719: Don't let state read while the preferences store is temporarily unreadable (Direct Boot, before the first unlock) overwrite or shadow persisted values. `PostHogPreferences` now exposes `isAvailable()`, and while it is false:

  - auto-generated `anonymousId`/`deviceId` stay transient (in memory only) — after unlock a previously persisted identity wins; on a fresh install the transient id is persisted on first use
  - the `isIdentified` and person-processing fallbacks are neither persisted nor cached, so the persisted values are re-resolved once the store unlocks
  - the persisted opt-out choice is resolved lazily on the capture path once the store is readable (gating on the `config.optOut` default until then) instead of being baked in at `setup()` — this also fixes a latent bug where the setup-time read consulted the in-memory fallback store and never honored a persisted opt-out
  - the Android app-install integration defers install/update detection instead of firing a spurious `Application Installed` for an existing install and overwriting the stored previous version

  Behavior change: `group()` now early-returns when the user is opted out, so it no longer registers `$groups` or reloads feature flags in that case (previously only the downstream `$groupidentify` event was suppressed). This is required for the lazy opt-out gating above to honor a persisted opt-out, and matches `posthog-ios`.

## 3.55.0

### Minor Changes

- 84125fc: Add a `bootstrap` option to `PostHogConfig` for pre-seeding identity and feature flags before the first `/flags` response. Set `config.bootstrap = PostHogBootstrapConfig(...)` before `setup()` so early events carry a caller-controlled distinct ID and flag reads return your values during cold start. Mirrors the `bootstrap` option in posthog-js.

## 3.54.1

### Patch Changes

- 5618eb2: Session Replay: skip per-touch capture work when replay is not actively recording. The touch interceptor previously copied the `MotionEvent` and submitted a task to the replay executor on every touch, gating on the recording state only inside the submitted task. For sessions that are sampled out (the common case) this ran on the main thread and contended on the single replay executor's work-queue lock, which could stall the UI under load. The recording state is now checked before any allocation or executor submission.

## 3.54.0

### Minor Changes

- 233b405: Add `PostHogReplayIntegration.captureSessionReplaySnapshot(...)`, an internal opt-in session-replay hook (`@PostHogInternalReplayApi`) that lets first-party PostHog wrapper SDKs (e.g. posthog-flutter) capture the current native window on their own cadence — used to record native screens that cover an out-of-engine UI. Not a public API: it requires an explicit opt-in and carries no stability guarantees.

## 3.53.7

### Patch Changes

- d8cab1c: Session Replay: fix a main-thread ANR triggered when the session id rotates (e.g. on `identify()` at login) while replay is active. The buffer clear on session reset no longer blocks the caller's thread waiting on the single-threaded replay executor; it is now scheduled fire-and-forget, so a busy executor (mid snapshot disk IO) can't stall the UI thread.

## 3.53.6

### Patch Changes

- 208e716: Re-pin the core dependency so `errorTrackingConfig.ignoredExceptionTypes` (core 6.24.0) is reachable for posthog-android consumers without an explicit core override.

## 3.53.5

### Patch Changes

- 7562890: Session Replay: fix a thread-safety race on the internal decor-view snapshot map between main-thread view registration and capture-executor reads.

## 3.53.4

### Patch Changes

- 59725fc: Session Replay (screenshot mode): skip a frame when the screenshot capture is discarded instead of sending an imageless `screenshot` wireframe. An empty wireframe was rendered by the player as a placeholder tile, causing a brief visual flash before the next successful capture.

## 3.53.3

### Patch Changes

- aed3704: Fail closed instead of throwing when feature flag responses cannot be parsed as JSON.

## 3.53.2

### Patch Changes

- 46008ad: Stop duplicating `distinct_id` inside `/flags` person properties.

## 3.53.1

### Patch Changes

- cccf68b: Retry `/flags` requests once by default when the flags endpoint returns HTTP 502 or 504, respecting `featureFlagRequestMaxRetries`.

## 3.53.0

### Minor Changes

- 77aa107: Session replay now respects the freshly-fetched session-recording remote config at cold start. Previously a returning user whose cached flag said "on" could record an opening window even when the server's config said "off". Snapshots captured before the first remote config response are buffered; once the config resolves they are migrated to the send pipeline if the session is recordable (kept buffering until the minimum-duration window is met), or dropped if the flag is off or the session is sampled out. A fresh "off" now also stops an in-progress recording instead of waiting for the next session rotation, and a mid-session resume re-emits a full-snapshot keyframe. When the first remote config can't be fetched (e.g. the device is offline), recording falls back to the disk-cached flag rather than discarding the session.

  API: `PostHogIntegration.onRemoteConfig()` now takes a `loaded: Boolean = true` parameter (true when a live remote config was applied, false on a terminal fetch failure), replacing the separate `onRemoteConfigFailed()` callback. Integrations that implement `PostHogIntegration` and override these methods should migrate to the single `onRemoteConfig(loaded)`.

## 3.52.0

### Minor Changes

- a1261a5: Add `requestHeaders` config option to send custom headers (e.g. `Authorization`) with every request to the PostHog API. Useful for reverse-proxy setups that require authentication.

## 3.51.4

### Patch Changes

- 1c8521b: Fix SDK compliance for feature flag payloads and retry metadata while preserving Android API 23 compatibility.

## 3.51.3

### Patch Changes

- 15c39fd: Retry feature flag requests after transient network errors only. The feature flag request retry count defaults to 1 and can be set to 0 to disable retries.

## 3.51.2

### Patch Changes

- f418d41: Allow the posthog-kmp wrapper SDK to keep its own `sdkName`/`sdkVersion` so KMP events report the correct `$lib`/version, mirroring how posthog-flutter and posthog-react-native are handled.

## 3.51.1

### Patch Changes

- 8f75572: Session replay: skip native event-trigger gating when running under React Native (`sdkName == "posthog-react-native"`). `PostHogRemoteConfig.getEventTriggers()` returns null for RN, so the native recorder no longer self-gates and `startSessionReplay` records as instructed. React Native evaluates `sessionRecording.eventTriggers` in its JS layer and drives recording explicitly; the native gate could never be satisfied because JS-captured events never reach the native capture pipeline, so event-triggered replay never recorded on RN. The linked-flag and sampling gates are unchanged, and non-RN behavior is unaffected.

## 3.51.0

### Minor Changes

- d64ad52: Add `addExceptionStep(message, properties?)` and the `errorTrackingConfig.exceptionSteps` config (enabled by default, 32 KiB byte budget). Recorded steps are buffered in a rolling, byte-bounded FIFO and attached to every captured `$exception` event as `$exception_steps`.

## 3.50.0

### Minor Changes

- e227aa5: Expose `getAnonymousId()` on `PostHogInterface`. Returns the anonymous ID generated before any `identify()` call — unlike `distinctId()`, this does not change after identification.

## 3.49.1

### Patch Changes

- 52c9094: Deprecate `getFeatureFlagPayload` in favor of `getFeatureFlagResult`, which returns the flag value and payload from a single evaluation. `getFeatureFlagPayload` continues to work.

## 3.49.0

### Minor Changes

- 8632f77: Surveys now have a ready-made UI on Android. Add the new optional
  `com.posthog:posthog-android-surveys-compose` module alongside `posthog-android` and set
  `surveys = true` — the SDK auto-discovers the Compose UI and renders surveys with no extra wiring.

  The UI is a Material 3 modal bottom sheet presented in its own window above your foreground
  activity, so it works over both XML and Jetpack Compose apps and never interferes with your app's
  navigation. It covers all survey question types (open text, single / multiple choice, number /
  NPS rating, emoji rating, thumbs up/down, link) plus the thank-you screen, multi-question
  server-driven branching, the configured popup delay, and theming from your PostHog appearance
  settings.

  Until now the default delegate only logged; you can still provide your own
  `PostHogSurveysDelegate` for a custom UI. The module is pre-1.0 (`0.x`).

## 3.48.0

### Minor Changes

- 3203bda: Add a public `captureLog()` API for capturing logs with optional W3C trace correlation (`traceId`/`spanId`/`traceFlags`), matching iOS, web, and React Native. The `logger` facade is unchanged.

## 3.47.4

### Patch Changes

- 0bde688: Keep surveys loaded after an in-session `identify()`/`reset()` instead of clearing them until the next app restart.

## 3.47.3

### Patch Changes

- 27f8f5f: Refactor duplicated internal code paths without changing SDK behavior.

## 3.47.2

### Patch Changes

- 1a60d00: Keep session replay, error tracking, and network performance capture active after an in-session `identify()`/`reset()` instead of disabling them until the next app restart.

## 3.47.1

### Patch Changes

- 875e972: Improve public API KDoc coverage.

## 3.47.0

### Minor Changes

- 8d11398: Add public Logs API: `PostHog.logger.trace/debug/info/warn/error/fatal(message, attrs?)` plus a `PostHogLogsConfig` for serviceName, environment, resourceAttributes, rate cap, and `addBeforeSend` redaction hooks. Logs ship via OTLP/JSON to `/i/v1/logs` and pick up auto-attached attributes (`app.state`, distinctId, sessionId, screen name, feature flags). Matches the equivalent surfaces on posthog-ios and posthog-react-native.
- 8d11398: Auto-attach `$screen_name` to every captured event after `PostHog.screen()` has been called (manually or via Activity-lifecycle auto-capture). Cached value is cleared by `reset()` and `close()`.

  **To opt out of `$screen_name` stamping entirely**, set `PostHogAndroidConfig.captureScreenViews = false` **and** stop calling `PostHog.screen()` manually. Disabling `captureScreenViews` alone is not sufficient — a single manual `PostHog.screen("Home")` call will re-enable stamping.

## 3.46.0

### Minor Changes

- 09f86a6: Add public Logs API: `PostHog.logger.trace/debug/info/warn/error/fatal(message, attrs?)` plus a `PostHogLogsConfig` for serviceName, environment, resourceAttributes, rate cap, and `addBeforeSend` redaction hooks. Logs ship via OTLP/JSON to `/i/v1/logs` and pick up auto-attached attributes (`app.state`, distinctId, sessionId, screen name, feature flags). Matches the equivalent surfaces on posthog-ios and posthog-react-native.

## 3.45.1

### Patch Changes

- 3cd4742: Fix session replay screenshots being dropped on screens with continuous animations (e.g. Lottie).
  Previously, any `onDraw` callback received while PixelCopy was in flight caused the screenshot to be discarded. Introduces `isOnlyAnimationRedraw` to distinguish animation-driven redraws from structural layout changes.
  Uses `View.hasTransientState()` on the decor view, which Android propagates up from any animating descendant, as the signal.

## 3.45.0

### Minor Changes

- 2282895: Add survey translations support. Surveys can carry per-language overrides for user-visible strings via a `translations` map keyed by language code. At display time the SDK resolves a language (init override → person property `"language"` → device locale), applies any matching translation onto the display model, and stamps the matched key as `$survey_language` on every survey event when a translation actually took effect.

  Configure via `PostHogSurveysConfig.overrideDisplayLanguage`. Matching is case-insensitive with a base-language fallback (e.g. `"pt-BR"` falls back to `"pt"`).

## 3.44.2

### Patch Changes

- 27650da: Refactor `PostHogQueue` to be generic on `Record` and introduce `EndpointSpec`
  for per-endpoint codec, send, retry policy, and runtime knobs. No behavior
  change for events or session replay; sets up future log-record support without
  duplicating queue plumbing.

## 3.44.1

### Patch Changes

- e2f9884: Disable SDK setup when the API key is empty or whitespace after trimming.

## 3.44.0

### Minor Changes

- 006f5d0: feat: support session replay minimum recording duration

## 3.43.3

### Patch Changes

- 3a2a1ec: Stop mutating user-supplied `PostHogConfig.maxBatchSize` and `PostHogConfig.flushAt` when the events queue adapts to HTTP 413 responses. The adaptive cap is now kept in private queue state, halved from the actual batch size that triggered the 413, and `flushAt` is clamped to the cap so a partial-batch 413 can't leave the queue buffering more events than a single batch can drain.

## 3.43.2

### Patch Changes

- 590d694: Enforce 24-hour maximum session duration and 30-minute inactivity rotation with automatic session rotation, mirroring iOS. Note: `PostHogSessionManager.isAppInBackground` now defaults to `true` until the first lifecycle `onStart` flips it; downstream wrappers (Flutter, RN) that exercise the manager directly in tests may need to call `setAppInBackground(false)` to simulate a foregrounded process.

## 3.43.1

### Patch Changes

- ed31712: Include survey responses on Android dismissal events, including question id based response keys and partial completion state. Null rating responses are ignored instead of being serialized as "null".

## 3.43.0

### Minor Changes

- fbb5a25: Add tracing header support for Android OkHttp requests.

## 3.42.1

### Patch Changes

- 840025b: Trim surrounding whitespace from API keys, personal API keys, and host config before using them.

## 3.42.0

### Minor Changes

- 8b447c1: Attach release info (`applicationId`, `versionName`, `versionCode`) to proguard mapping uploads via the new posthog-cli `--release-name`, `--release-version`, and `--build` flags.
- 3a0b654: add getAllFeatureFlags support

## 3.41.0

### Minor Changes

- 6fbdcd5: feat: add device bucketing support for stable feature flag assignment across identity changes

## 3.40.2

### Patch Changes

- 2c3101a: Ignore `isLaidOut` checks for React Native session replay.

## 3.40.1

### Patch Changes

- a22edb0: fix: failing posthog-core release

## 3.40.0

### Minor Changes

- f3edb25: feat: add support for session replay event triggers

> ⚠️ Warning: com.posthog:posthog:6.10.0 failed to publish to Maven Central which broke this release. Please skip to 3.40.1.

## 3.39.2

### Patch Changes

- 19d363d: fix: exclude API-type surveys from auto-display

## 3.39.1

### Patch Changes

- d9b7bd4: fix: session replay callback parameters were swapped, causing throttling to not work correctly and stopSessionRecording() to appear broken

## 3.39.0

### Minor Changes

- ecb0551: - chore: Upgrade to Kotlin 2.1.10, AGP 8.9.1, compileSdk 36, minSdk 23

### Patch Changes

- bc83376: fix: route all timestamps through PostHogDateProvider

## 3.38.2

### Patch Changes

- 52d2576: - fix: Add validity checks in Session Replay to prevent native crashes when views are destroyed during snapshot

## 3.38.1

### Patch Changes

- 2b8ac9c: Fix SDK compliance: retry on 5xx errors with exponential backoff, respect Retry-After header, add maxRetries config, and make GzipRequestInterceptor public for custom HTTP clients

## 3.38.0

### Minor Changes

- b660096: Flush queued events when network becomes available via ConnectivityManager callback
- 05504e3: support survey event property filters

## 3.37.0

### Minor Changes

- 2cbd3f1: feat: Add event buffer flush to onStop hook

## 3.36.1

### Patch Changes

- cd5efe1: Load cached disk events into PostHogQueue on start so they are sent in order with new events

## 3.36.0

### Minor Changes

- 5307792: Capture the $feature_flag_called event for Android Session Replay when enabled via feature flag

### Patch Changes

- 4bfee1c: Respect sendFeatureFlagEvent config when capturing $feature_flag_called on session replay start

## 3.35.0

### Minor Changes

- 417dbb0: support survey schedule 'always' to show every time and respect survey wait period

## 3.34.3

### Patch Changes

- 8de18b3: fix: prevent SIGSEGV crash from double bitmap recycle in screenshot mode

## 3.34.2

### Patch Changes

- ed40b09: fix: session recording perf improvements

## 3.34.1

### Patch Changes

- f86f22e: Remove `config=true` from flags endpoint, add `timezone` to flags requests, and deprecate `remoteConfig` option

## 3.34.0

### Minor Changes

- c751774: Support session recording `sampleRate` from remote config

## 3.33.0

### Minor Changes

- ef1c8a9: feat: add postHogUnmask Compose modifier to prevent masking during recording

## 3.32.2

### Patch Changes

- 1e73791: test new release process

## 3.32.1 - 2026-02-19

- no user facing changes

## 3.32.0 - 2026-02-16

- feat: Support remote config for error tracking, console log recording, and network timing capture ([#415](https://github.com/PostHog/posthog-android/pull/415))

## 3.31.1 - 2026-02-16

- fix: walk view children for Compose views in session replay masking ([#417](https://github.com/PostHog/posthog-android/pull/417))

## 3.31.0 - 2026-02-05

- fix: Queue pending feature flags reload instead of dropping requests when a reload is already in flight ([#407](https://github.com/PostHog/posthog-android/pull/407))
- feat: Expose `getFeatureFlagResult` to public API ([#405](https://github.com/PostHog/posthog-android/pull/405))

## 3.30.0 - 2026-01-30

- update android types for new survey customization options ([#399](https://github.com/PostHog/posthog-android/pull/399))
- fix: Session Replay masks only the text area for EditText, Button, and CompoundButton (CheckBox, RadioButton, Switch) instead of the entire component bounds ([#400](https://github.com/PostHog/posthog-android/pull/400))

## 3.29.1 - 2026-01-21

### Changed

- fix: handle corrupted Intent bundles with duplicate keys in referrer info ([#377](https://github.com/PostHog/posthog-android/pull/377))
- chore: do not capture $set events if user props have not changed ([#375](https://github.com/PostHog/posthog-android/pull/375))
- Renamed `evaluationEnvironments` to `evaluationContexts` for clearer semantics ([#368](https://github.com/PostHog/posthog-android/pull/368)). The term "contexts" better reflects that this feature is for specifying evaluation contexts (e.g., "web", "mobile", "checkout") rather than deployment environments (e.g., "staging", "production").
- The API now sends `evaluation_contexts` instead of `evaluation_environments` to the server.

### Deprecated

- `PostHogConfig.evaluationEnvironments` is now deprecated in favor of `PostHogConfig.evaluationContexts`. The old property will continue to work and will log a deprecation warning. It will be removed in a future major version.

### Migration Guide

```kotlin
// Before
val config = PostHogAndroidConfig(apiKey).apply {
    evaluationEnvironments = listOf("production", "web", "checkout")
}

// After
val config = PostHogAndroidConfig(apiKey).apply {
    evaluationContexts = listOf("production", "web", "checkout")
}
```

No immediate action required - existing code using `evaluationEnvironments` will continue to work with a deprecation warning.

- feat: implement setPersonProps method ([#369](https://github.com/PostHog/posthog-android/pull/369))
- fix: Retain cached flags when quota limited ([#372](https://github.com/PostHog/posthog-android/pull/372))

## 3.28.1 - 2026-01-09

- fix: Allow flag property overrides via `setPersonPropertiesForFlags`, `setGroupPropertiesForFlags` without person processing ([#365](https://github.com/PostHog/posthog-android/issues/365))

## 3.28.0 - 2025-12-19

- feat: add `sendFeatureFlagEvent` properties in function getFeatureFlag() and isFeatureEnabled() for override config's
  sendFeatureFlagEvent ([#319](https://github.com/PostHog/posthog-android/pull/319))

## 3.27.2 - 2025-12-03

- fix: NoSuchMethodError PostHogAndroidConfig ([#342](https://github.com/PostHog/posthog-android/pull/342))

## 3.27.1 - 2025-12-03

- fix: attempt to fix NoSuchMethodError PostHogAndroidConfig ([#342](https://github.com/PostHog/posthog-android/pull/342))

## 3.27.0 - 2025-12-02

- feat: include `evaluated_at` properties in `$feature_flag_called` events ([#321](https://github.com/PostHog/posthog-android/pull/321))
- feat: proguard support ([#316](https://github.com/PostHog/posthog-android/pull/316))

## 3.26.0 - 2025-11-05

- feat: Cache properties for flag evaluation ([#315](https://github.com/PostHog/posthog-android/pull/315))

## 3.25.0 - 2025-10-23

- feat: allow override of event timestamp ([#309](https://github.com/PostHog/posthog-android/pull/309))

## 3.24.0 - 2025-10-20

- add evaluation tags to android SDK ([#301](https://github.com/PostHog/posthog-android/pull/301))
- feat: add manual captureException ([#300](https://github.com/PostHog/posthog-android/issues/300))
- feat: add exception autocapture ([#305](https://github.com/PostHog/posthog-android/issues/305))

## 3.23.0 - 2025-10-06

- feat: Android surveys use the new response question id format ([#289](https://github.com/PostHog/posthog-android/pull/289))

## 3.22.0 - 2025-09-25

- feat: Add a server-side stateless interface ([#284](https://github.com/PostHog/posthog-android/pull/284))

## 3.21.3 - 2025-09-16

- fix: throttle mechanism wasn't thread safe ([#283](https://github.com/PostHog/posthog-android/pull/283))

## 3.21.2 - 2025-09-11

- fix: prevent circular reference in the view hierarchy where a child view somehow references back to a parent, creating an infinite loop ([#281](https://github.com/PostHog/posthog-android/pull/281))

## 3.21.1 - 2025-09-04

- fix: do not throw if Canvas creation failed ([#280](https://github.com/PostHog/posthog-android/pull/280))

## 3.21.0 - 2025-08-27

- feat: add surveys support with custom UI ([#276](https://github.com/PostHog/posthog-android/pull/276))

## 3.20.4 - 2025-08-25

- fix: do not try to use the view if it is in a dirty state ([#278](https://github.com/PostHog/posthog-android/pull/278))

## 3.20.3 - 2025-08-22

- fix: do not try to create a Canvas with a recycled bitmap ([#277](https://github.com/PostHog/posthog-android/pull/277))

## 3.20.2 - 2025-08-07

- fix: missing session_id property for snapshot events ([#273](https://github.com/PostHog/posthog-android/pull/273))

## 3.20.1 - 2025-07-28

- fix: call PostHogOnFeatureFlags if remote config fails ([#270](https://github.com/PostHog/posthog-android/pull/270))

## 3.20.0 - 2025-07-23

- feat: add support for beforeSend function to edit or drop events ([#266](https://github.com/PostHog/posthog-android/pull/266))
  - Thanks @KopeikinaDarya

## 3.19.2 - 2025-07-10

- fix: enable gzip for /flags endpoint ([#268](https://github.com/PostHog/posthog-android/pull/245)) and ([#268](https://github.com/PostHog/posthog-android/pull/264))

## 3.19.1 - 2025-06-16

- test: release using new sonatype server

## 3.19.0 - 2025-06-16

- fix: start session replay after remote config and feature flags are executed during first app start ([#261](https://github.com/PostHog/posthog-android/pull/261))
- fix: make a defensive MotionEvent copy to avoid native crashes ([#262](https://github.com/PostHog/posthog-android/pull/262))
- use /flags instead of /decide ([#245](https://github.com/PostHog/posthog-android/pull/245)) and ([#264](https://github.com/PostHog/posthog-android/pull/264))

## 3.18.0 - 2025-06-12

- feat: add proxy to `PostHogConfig` ([#260](https://github.com/PostHog/posthog-android/issues/260))
  - Thanks @MamboBryan

```kotlin
val config = PostHogAndroidConfig("...")
config.proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("proxy.example.com",8080))
```

## 3.17.0 - 2025-06-05

- chore: do not capture screenshot during screen changes ([#254](https://github.com/PostHog/posthog-android/pull/254))

## 3.16.0 - 2025-05-27

- chore: manual start and stop session replay ([#248](https://github.com/PostHog/posthog-android/pull/248))

## 3.15.1 - 2025-05-27

- fix: clear feature flags cache when flags were cleared up server side ([#246](https://github.com/PostHog/posthog-android/pull/246))

## 3.15.0 - 2025-05-14

- feat: log request and payload requests if debug is enabled ([#249](https://github.com/PostHog/posthog-android/pull/249))

## 3.14.1 - 2025-04-23

- fix: Send correct `$feature_flag_response` for the `$feature_flag_called` event when calling `isFeatureEnabled` ([#244](https://github.com/PostHog/posthog-android/pull/244))
- feat: use network time instead of device time ([#235](https://github.com/PostHog/posthog-android/pull/235))

## 3.14.0 - 2025-04-21

- feat: add `$feature_flag_id`, `$feature_flag_version`, `$feature_flag_reason` and `$feature_flag_request_id` properties to `$feature_flag_called` event ([#243](https://github.com/PostHog/posthog-android/pull/243))

## 3.13.1 - 2025-04-01

- fix: add remote config response to proguard rules ([#238](https://github.com/PostHog/posthog-android/pull/238))

## 3.13.0 - 2025-03-25

- feat: use remote config API ([#233](https://github.com/PostHog/posthog-android/pull/233))

## 3.12.0 - 2025-03-10

- feat: support reuse of `anonymousId` between user changes ([#229](https://github.com/PostHog/posthog-android/pull/229))
- chore: delete queue files if serialization fails ([#232](https://github.com/PostHog/posthog-android/pull/232))

## 3.11.3 - 2025-02-26

- feat: support quota limiting for feature flags ([#228](https://github.com/PostHog/posthog-android/pull/228) and [#230](https://github.com/PostHog/posthog-android/pull/230))

## 3.11.2 - 2025-02-04

- fix: touches fall back to single touches if out of bounds ([#221](https://github.com/PostHog/posthog-android/pull/221))

## 3.11.1 - 2025-01-30

- fix: do not allow default integrations multiple times ([#219](https://github.com/PostHog/posthog-android/pull/219))

## 3.11.0 - 2025-01-27

- chore: Session Replay - GA
- fix: session replay and auto capture works with 'with' method ([#217](https://github.com/PostHog/posthog-android/pull/217))
- fix: sending cached events null check ([#218](https://github.com/PostHog/posthog-android/pull/218))

## 3.10.0 - 2025-01-07

- chore: change screenshots debouncing approach to throttling ([#214](https://github.com/PostHog/posthog-android/pull/214))
  - Added `throttleDelayMs` config and deprecated `debouncerDelayMs` config.
- chore: change screenshot image type from JPEG to WEBP ([#211](https://github.com/PostHog/posthog-android/pull/211))

## 3.9.3 - 2024-11-26

- no user facing changes

## 3.9.2 - 2024-11-12

- fix: allow changing person properties after identify ([#205](https://github.com/PostHog/posthog-android/pull/205))

## 3.9.1 - 2024-11-11

- recording: fix observation on multiple threads in layout/draw is not supported for compose ([#204](https://github.com/PostHog/posthog-android/pull/204))

## 3.9.0 - 2024-10-30

- recording: add replay masking to jetpack compose views ([#198](https://github.com/PostHog/posthog-android/pull/198))

## 3.8.3 - 2024-10-25

- recording: fix crash when calling view.isVisible ([#201](https://github.com/PostHog/posthog-android/pull/201))
- recording: change debouncerDelayMs default from 500ms to 1000ms (1s) ([#201](https://github.com/PostHog/posthog-android/pull/201))

## 3.8.2 - 2024-10-14

- recording: session replay respect feature flag variants ([#197](https://github.com/PostHog/posthog-android/pull/197))

## 3.8.1 - 2024-10-09

- recording: `OnTouchEventListener` try catch guard to swallow unexpected errors take 2 ([#196](https://github.com/PostHog/posthog-android/pull/196))

## 3.8.0 - 2024-10-03

- feat: add referrerURL automatically ([#186](https://github.com/PostHog/posthog-android/pull/186))

## 3.7.5 - 2024-09-26

- fix: isFeatureEnabled wasn't sending the $feature_flag_called event ([#185](https://github.com/PostHog/posthog-android/pull/185))

## 3.7.4 - 2024-09-23

- no user facing changes

## 3.7.3 - 2024-09-17

- no user facing changes

## 3.7.2 - 2024-09-17

- no user facing changes

## 3.7.1 - 2024-09-17

- recording: respect session replay project settings from app start ([#177](https://github.com/PostHog/posthog-android/pull/177))

## 3.7.0 - 2024-09-11

- chore: add personProfiles support ([#171](https://github.com/PostHog/posthog-android/pull/171))

## 3.6.1 - 2024-08-30

- fix: do not clear events when reset is called ([#170](https://github.com/PostHog/posthog-android/pull/170))
- fix: reload feature flags as anon user after reset is called ([#170](https://github.com/PostHog/posthog-android/pull/170))

## 3.6.0 - 2024-08-29

- recording: expose session id ([#166](https://github.com/PostHog/posthog-android/pull/166))
- fix: rotate session id when reset is called ([#168](https://github.com/PostHog/posthog-android/pull/168))
- feat: add `$is_identified` property ([#167](https://github.com/PostHog/posthog-android/pull/167))
- fix: identify should not allow already identified users ([#167](https://github.com/PostHog/posthog-android/pull/167))

## 3.5.1 - 2024-08-26

- recording: capture touch interaction off of main thread to avoid ANRs ([#165](https://github.com/PostHog/posthog-android/pull/165))
- chore: use getNetworkCapabilities instead of getNetworkInfo to avoid ANRs ([#164](https://github.com/PostHog/posthog-android/pull/164))

## 3.5.0 - 2024-08-08

- feat: add emulator detection property to static context ([#154](https://github.com/PostHog/posthog-android/pull/154))
- fix: ensure activity name is used when activity label is not defined ([#153](https://github.com/PostHog/posthog-android/pull/153)) and ([#156](https://github.com/PostHog/posthog-android/pull/156))
- recording: mask views with `contentDescription` setting and mask `WebView` if any masking is enabled ([#149](https://github.com/PostHog/posthog-android/pull/149))

## 3.4.2 - 2024-06-28

- chore: create ctor overloads for better Java DX ([#148](https://github.com/PostHog/posthog-android/pull/148))

## 3.4.1 - 2024-06-27

- recording: `OnTouchEventListener` try catch guard to swallow unexpected errors ([#147](https://github.com/PostHog/posthog-android/pull/147))

## 3.4.0 - 2024-06-20

- chore: screenshot masking ([#145](https://github.com/PostHog/posthog-android/pull/145))

## 3.3.2 - 2024-06-17

- chore: migrate UUID from v4 to v7 ([#142](https://github.com/PostHog/posthog-android/pull/142))
- recording: fix registering the ViewTreeObserver when its not attached yet ([#144](https://github.com/PostHog/posthog-android/pull/144))

## 3.3.1 - 2024-06-11

- chore: change host to new address ([#137](https://github.com/PostHog/posthog-android/pull/137))
- fix: rename groupProperties to groups for capture methods ([#139](https://github.com/PostHog/posthog-android/pull/139))
- fix: PostHogLogger possibly leaks this ctor and crash ([#140](https://github.com/PostHog/posthog-android/pull/140))

## 3.3.0 - 2024-05-24

- feat: allow anonymous uuid generation to be customizable ([#132](https://github.com/PostHog/posthog-android/pull/132))
- recording: fix removing the ViewTreeObserver when its not alive ([#134](https://github.com/PostHog/posthog-android/pull/134))

## 3.2.2 - 2024-05-21

- chore: register to sdk console ([#131](https://github.com/PostHog/posthog-android/pull/131))

## 3.2.1 - 2024-05-08

- fix: reduce batch size if API returns 413 ([#130](https://github.com/PostHog/posthog-android/pull/130))
  - `screenshot` image is now a JPEG at 30% quality to reduce size

## 3.2.0 - 2024-04-30

- recording: add `screenshot` option for session replay instead of wireframe ([#127](https://github.com/PostHog/posthog-android/pull/127))

## 3.1.18 - 2024-04-24

- fix: set correct `User-Agent` for Android and returns session recording even if authorized domains is enabled ([#125](https://github.com/PostHog/posthog-android/pull/125))

## 3.1.17 - 2024-04-11

- recording: multiple fixes for better frame rate, padding, drawables ([#118](https://github.com/PostHog/posthog-android/pull/118))

## 3.1.16 - 2024-03-27

- fix: add replay props only if replay is enabled ([#112](https://github.com/PostHog/posthog-android/pull/112))

## 3.1.15 - 2024-03-08

- recording: do not capture password text even if masking is off ([#111](https://github.com/PostHog/posthog-android/pull/111))

## 3.1.14 - 2024-03-05

- recording: fix issue with nullable hint ([#109](https://github.com/PostHog/posthog-android/pull/109))
- recording: adds `drawableConverter` option to convert custom Drawable to Bitmap ([#110](https://github.com/PostHog/posthog-android/pull/110))

## 3.1.13 - 2024-03-01

- fix do not allow nullable `sessionId` ([#107](https://github.com/PostHog/posthog-android/pull/107))

## 3.1.12 - 2024-02-29

- fix merge groups for events ([#105](https://github.com/PostHog/posthog-android/pull/105))

## 3.1.11 - 2024-02-28

- fix back compatibility with Kotlin 1.7 ([#104](https://github.com/PostHog/posthog-android/pull/104))

## 3.1.10 - 2024-02-27

- do not allow empty or blank `distinct_id` or `anon_distinct_id` ([#101](https://github.com/PostHog/posthog-android/pull/101))

## 3.1.9 - 2024-02-22

- roll back compile API to 33 to keep back compatibility ([#98](https://github.com/PostHog/posthog-android/pull/98))
- set `device_type` accordingly to Mobile, TV, or Tablet ([#93](https://github.com/PostHog/posthog-android/pull/93))

## 3.1.8 - 2024-02-19

- fix reset session when reset or close are called ([#97](https://github.com/PostHog/posthog-android/pull/97))

## 3.1.7 - 2024-02-14

- recording: fix missing windowAttachCount method after minification ([#96](https://github.com/PostHog/posthog-android/pull/96))

## 3.1.6 - 2024-02-01

- recording: clone drawable before using ([#91](https://github.com/PostHog/posthog-android/pull/91))

## 3.1.5 - 2024-01-24

- recording: gradient background support ([#88](https://github.com/PostHog/posthog-android/pull/88))

## 3.1.4 - 2024-01-19

- Set `Content-Length` header for gzip bodies because of more strict proxies ([#86](https://github.com/PostHog/posthog-android/pull/86))

## 3.1.3 - 2024-01-17

- Do not capture console logs and network requests if session replay and session are not active ([#83](https://github.com/PostHog/posthog-android/pull/83))

## 3.1.2 - 2024-01-15

- Send wireframe children for updated wireframes - mutation ([#81](https://github.com/PostHog/posthog-android/pull/81))

## 3.1.1 - 2024-01-11

- fix: Events Queue is only paused if there were errors ([#78](https://github.com/PostHog/posthog-android/pull/78))
- fix: Do not report flag events if the flag has been reported with the same value ([#78](https://github.com/PostHog/posthog-android/pull/78))
- fix: Check keyboard status during snapshot instead of using WindowInsets listener ([#77](https://github.com/PostHog/posthog-android/pull/77))

## 3.1.0 - 2024-01-08

- chore: Add mutations support to Session Recording ([#72](https://github.com/PostHog/posthog-android/pull/72))
- chore: Session Recording as Experimental preview
  - Check out the [docs](https://posthog.com/docs/session-replay/mobile) guide.

## 3.0.1 - 2024-01-03

- `flush` forcefully sends events regardless the delay ([#73](https://github.com/PostHog/posthog-android/pull/73))

## 3.1.0-alpha.2 - 2024-01-02

- Send custom keyboard event when keyboard is open or close ([#71](https://github.com/PostHog/posthog-android/pull/71))

## 3.1.0-alpha.1 - 2023-12-18

- Android Session Recording - Alpha preview ([#69](https://github.com/PostHog/posthog-android/pull/69))

Check out the [docs](https://posthog.com/docs/session-replay/mobile) guide.

## 3.0.0 - 2023-12-06

Check out the updated [docs](https://posthog.com/docs/libraries/android).

Check out the [docs](https://posthog.com/docs/libraries/android) guide.

### Changes

- Bump Kotlin to min. 1.6 compatibility ([#68](https://github.com/PostHog/posthog-android/pull/68))
- `minSdk` set to 21.
- Rewritten in Kotlin.

## 3.0.0-RC.1 - 2023-11-20

- Do not set `$network_carrier` property if empty ([#66](https://github.com/PostHog/posthog-android/pull/66))

## 3.0.0-beta.6 - 2023-11-14

- Add a `propertiesSanitizer` callback configuration ([#64](https://github.com/PostHog/posthog-android/pull/64))

## 3.0.0-beta.5 - 2023-11-14

- Expose and allow to enable and disable the debug mode at runtime ([#60](https://github.com/PostHog/posthog-android/pull/60))
- Cache and read feature flags on the disk ([#61](https://github.com/PostHog/posthog-android/pull/61))
- Pick up consumer proguard rules correctly ([#62](https://github.com/PostHog/posthog-android/pull/62))

## 3.0.0-beta.4 - 2023-11-08

- Fix leaked resources identified by StrictMode ([#59](https://github.com/PostHog/posthog-android/pull/59))

## 3.0.0-beta.3 - 2023-11-02

- Ship proguard rules for proguard/r8 full mode ([#52](https://github.com/PostHog/posthog-android/pull/52))
- Remove properties from `identify` and `alias` ([#55](https://github.com/PostHog/posthog-android/pull/55))

## 3.0.0-beta.2 - 2023-10-20

- Keep trying to flush events till the device is connected ([#54](https://github.com/PostHog/posthog-android/pull/54))

## 3.0.0-beta.1 - 2023-10-18

- Registered keys are cached in the disk preferences ([#51](https://github.com/PostHog/posthog-android/pull/51))

## 3.0.0-alpha.8 - 2023-10-12

- SDK only sends the `$feature_flag_called` event once per flag ([#47](https://github.com/PostHog/posthog-android/pull/47))
- Groups are cached in the disk ([#48](https://github.com/PostHog/posthog-android/pull/48))

## 3.0.0-alpha.7 - 2023-10-10

- isFeatureEnabled now returns true if multivariant flag ([#42](https://github.com/PostHog/posthog-android/pull/42))
- getFeatureFlagPayload returns non stringified JSON ([#44](https://github.com/PostHog/posthog-android/pull/44))

## 3.0.0-alpha.6 - 2023-10-06

- Upsert flags when loading feature flags with computed errors ([#38](https://github.com/PostHog/posthog-android/pull/38))
- `$active_feature_flags` event should filter non active flags ([#41](https://github.com/PostHog/posthog-android/pull/41))

## 3.0.0-alpha.5 - 2023-10-04

- Does not report screen events if there's no title ([#32](https://github.com/PostHog/posthog-android/pull/32))
- Add `distinctId()` getter to the Public API ([#33](https://github.com/PostHog/posthog-android/pull/33))
- Add compatibility to Java 8 bytecode (previously Java 11+) ([#37](https://github.com/PostHog/posthog-android/pull/37))

## 3.0.0-alpha.4 - 2023-10-03

- Fixed small issues after code review

## 3.0.0-alpha.3 - 2023-10-02

- Added many tests and fixed small issues

## 3.0.0-alpha.2 - 2023-09-27

- Fix permission check for Network status ([commit](https://github.com/PostHog/posthog-android/commit/57b9626a745a37a9c92437529ba9eaf308b03771))

## 3.0.0-alpha.1 - 2023-09-26

- Next major of the Android SDK rewritten in Kotlin
- Just testing the release automation

## 2.0.3 - 2023-01-30

- Feature flags will be sent with payloads by default for capture and screen events.

## 2.0.2 - 2023-02-21

- Revert: Feature flags will be sent with payloads by default. Default Options will be properly applied

## 2.0.1 - 2023-01-30

- Feature flags will be sent with payloads by default. Default Options will be properly applied

## 2.0.0 - 2022-08-29

- Add support for groups, simplefeature flags, and multivariate feature flags

## 1.1.2 - 2021-03-11

- Fix NullPointerException in PostHogActivityLifecycleCallbacks
- Refactor properties

## 1.1.1 - 2020-07-09

- Fix a bug where the name of the event changed to `$screen` instead of the key for the event screen

## 1.1.0 - 2020-07-08

- Use `$screen_name` instead of `$screen` as key for what screen you are on when sending a .screen event

## 1.0.2 - 2020-05-20

- Use `.defaultOptions(new Options().putContext("$lib", "custom-lib"))` to pass a default context

## 1.0.1 - 2020-05-20

- Added `.getAnonymousId()` to `PostHog`

## 1.0.0 - 2020-04-29

- First version
