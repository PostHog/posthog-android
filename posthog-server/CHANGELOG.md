## Next

## 2.33.3

### Patch Changes

- eabc1bd: Fix local flag evaluation of relative dates in months and years: `-2m` on March 31 now means January 28 and `-4y` on February 29 now means February 28, as in the other SDKs. A wildcard semver such as `١.*` with non-ASCII digits is no longer read as a version, so it falls back to the server.

## 2.33.2

### Patch Changes

- f1ecc4d: Let SDK integrations set the mechanism and handled state of an exception, and skip one the app already captured itself. With `captureUncaughtExceptions`, the server SDK no longer sends an exception again that the app captured itself and that then ends a worker thread.

## 2.33.1

### Patch Changes

- 3ee635b: Requeue the dequeued batch in PostHogMemoryQueue when a flush fails with an IOException (timeout, connection reset, DNS), instead of dropping it while the queue pauses for retry.

## 2.33.0

### Minor Changes

- 6894856: An uncaught `OutOfMemoryError` now adds `$heap_used_bytes`, `$heap_max_bytes` and `$heap_total_bytes` to its `$exception` event, and the SDK keeps a small memory reserve that it frees when one arrives, so the event can still be built.

## 2.32.0

### Minor Changes

- 5bec350: Make the shared flag definition cache provider more robust. Cached data without a `flags` list, or with a flag whose key is missing, blank or not a string, or that has no filters, is ignored instead of clearing loaded definitions. `minimal_flag_called_events` is kept when definitions pass through the cache, and only a JSON `true` turns it on: any other value counts as off and no longer drops the cached definitions. `$feature_flag_called` events are now minimal when the flag is not linked to an experiment and the source that evaluated it enables minimal events: the definitions (from the API or the cache) for locally evaluated flags read from an `evaluateFlags` snapshot, and the `/flags` response for flags evaluated remotely. The deprecated single-flag getters still send full events for locally evaluated flags. A `PostHogFeatureFlagEvaluations` snapshot keeps the setting it was evaluated with. A failed cache read after a `304 Not Modified` response no longer rewrites the cache. Provider failures are logged as warnings even when debug logging is off. Methods of `PostHogBlockingFlagDefinitionCacheProvider` now run on their own threads, so the 10 second provider timeout applies to them. While a timed-out call is still running, later calls fail right away instead of waiting for the timeout again. An instance without a personal API key no longer logs key messages when the cache is empty.

### Patch Changes

- 5276f00: Send the events still queued when the app exits without calling `close()`, or while `close()` is still running. This works for a normal exit, `System.exit`, SIGTERM, SIGINT and an uncaught exception on the main thread. The exit code doesn't change. If PostHog can't be reached, the exit can take up to 5 seconds longer. `close()` now also waits for a flush that is already running and then sends the rest, where it used to drop those events.

## 2.31.0

### Minor Changes

- 6a93bdc: Local evaluation `pollIntervalSeconds` now has a 5 second minimum: lower and negative values are raised to 5 seconds and a warning is logged. Set it to `0` to disable recurring polling. Flag definitions still load once at startup, and `reloadFeatureFlags()` still fetches them. With polling disabled, a warning says that definitions refresh only through `reloadFeatureFlags()`, and if the initial load failed, flag reads retry it with a backoff that starts at 5 seconds and doubles up to 60 seconds, instead of on every read.
  
  **Breaking changes:**
  
  - `pollIntervalSeconds = 0`, or a negative value, used to make the poller fail to start, so definitions loaded on the first flag read instead. `0` now loads definitions at startup in the background, disables recurring polling, and retries a failed load on flag reads after a backoff of 5 to 60 seconds. A negative value is raised to 5 seconds.
  - `pollIntervalSeconds` from 1 to 4 used to poll at that rate. It now polls every 5 seconds and logs a warning.

## 2.30.1

### Patch Changes

- e43eb5a: testing release

## 2.30.0

### Minor Changes

- 79cf319: Read `posthog-meta.properties` on the classpath when `releaseIdentifier` isn't set, as `hog error-tracking process --kind jvm --meta-out` (hog 1.1.0 or newer) wrote it at build time. Exception frames carry its map id, and exception events carry its release id as `$release_id`, so PostHog reports the build's release. Other events don't carry it. An explicit `releaseIdentifier` still wins, and then neither is read.

## 2.29.1

### Patch Changes

- aea816b: Keep flag dependency evaluation linear for dependency chains deeper than 100. A flag result computed while the depth limit or the evaluation budget cut off a dependency below it is remembered with the depth it was reached at, until a flag cut off below it is cached. A value is kept per depth and reused only at that depth. A failure is kept at the shallowest depth that failed and reused there or deeper, where it stays conservatively inconclusive and defers to the server. So a shorter path, or a path that can now finish within the limit, evaluates the flag again instead of reading a result that holds only on the other path, and a chain reached from different depths isn't walked again on every reference. Caching unrelated flags doesn't discard these results. Cycles are still never cached.

## 2.29.0

### Minor Changes

- 38833ba: Support device ID bucketing in local feature flag evaluation. Add `deviceId` to `PostHogEvaluateFlagsOptions`, `PostHogFeatureFlagOptions` and `PostHogFeatureFlagResultOptions`. A flag with `bucketing_identifier` set to `device_id` hashes the device ID instead of the distinct ID for the rollout and variant of its person conditions. Without an explicit device ID, a non-blank `$device_id` person property is used. Without either, every person condition whose filters match is inconclusive with `missing_context`, whatever its rollout or variants, so the flag falls back to `/flags` (or stays unresolved with `onlyEvaluateLocally`). A filter mismatch still resolves the condition locally, and a higher-precedence reason such as `unsupported_definition` is kept. Group-aggregated flags keep bucketing on the group key. An explicit device ID is sent to `/flags` as `$device_id` on fallback.

### Patch Changes

- 38833ba: A flag dependency now evaluates only the flag it references, as the flags service does. An earlier flag in its `dependency_chain` no longer decides the comparison, so dependents of an early-access flag resolve locally even when a flag its skipped release conditions depend on is off or can't be evaluated locally. A missing definition anywhere in the chain is still `unsupported_definition`. A dependency cut off by the depth limit or a malformed cycle no longer stays unresolved for a shallower reference in the same evaluation, a cycle back to the flag being evaluated can't re-enter it, and one evaluation computes at most 10,000 dependencies before the rest are `unresolved_dependency`.
- 38833ba: Evaluate experiment holdouts locally. A flag with a holdout now resolves to `holdout-<id>` for a held-out identifier, with the payload stored under that key, and otherwise continues with its release conditions, instead of falling back to `/flags` with `unsupported_definition`. Membership hashes `holdout-<bucketing value>` like `/flags`: the group key for a group flag, the device ID for a device-bucketed flag, otherwise the distinct ID. A device-bucketed person flag without a device ID and a holdout above 0%, 100% included, is inconclusive with `missing_context`, as is a group flag without its group key, unless the flag's definition carries a higher-precedence reason such as `unsupported_definition`. A holdout `id` written as an integral decimal such as `727.0`, as a cache provider decoding numbers as doubles stores it, is read as that id. Feature enrollment still wins over the holdout, and a holdout without an integral numeric `id` or a numeric `exclusion_percentage` counts as no holdout.

## 2.28.0

### Minor Changes

- bb13408: Add `personPropertyKeysKnownAbsent` and `groupPropertyKeysKnownAbsent` to `PostHogEvaluateFlagsOptions`, `PostHogFeatureFlagOptions` and `PostHogFeatureFlagResultOptions`. Local evaluation treats a listed key as absent, even when a value is supplied: `is_not_set` and the negated operators match, and other operators do not, with no `/flags` fallback. When evaluation falls back to `/flags`, the keys are sent as `person_property_keys_known_absent` and `group_property_keys_known_absent`. A list longer than 1000 keys logs a warning and returns the unavailable result without evaluating or sending a request.

### Patch Changes

- bb13408: Local evaluation now treats an empty group key like a missing group, as `/flags` does: a condition aggregated on that group type does not match, and a flag whose conditions all depend on it is `false` with no `/flags` fallback, whether evaluated directly or as a dependency. Previously an empty key was used as the bucketing identifier.
- bb13408: Local evaluation now evaluates a flag dependency like a standalone flag, with its own aggregation, properties, known-absent keys and bucketing identifier. A group-aggregated dependency reads its group's key and properties and is `false` when that group isn't passed, matching `/flags`. This also fixes local results for flag dependencies across aggregations without known-absent keys.
- bb13408: Local evaluation of a group flag with a holdout above 0% and no usable group key is now inconclusive with `missing_context`, so it falls back to `/flags` (or stays unresolved with `onlyEvaluateLocally`). Previously it resolved to `false`, but `/flags` buckets the holdout on the missing key and can return the holdout variant. A group flag without a holdout and without a usable key stays `false`.
- bb13408: Local evaluation now treats a flag with a holdout above 0% as inconclusive with `unsupported_definition`, for person and group flags alike, so it falls back to `/flags` (or stays unresolved with `onlyEvaluateLocally`) and a flag that depends on it is inconclusive too. The SDK doesn't evaluate holdouts, so it could resolve such a flag locally while `/flags` returned the holdout variant. These flags are also listed in the load-time `unsupported_definition` warning. A group flag with a holdout and no usable group key keeps `missing_context`, and a 0% or malformed holdout counts as no holdout.
- a1edb2b: Local flag evaluation in `posthog-server` matches a filter with an empty `type` as a person filter, like an omitted or `null` type, instead of treating it as unsupported

## 2.27.1

### Patch Changes

- 2a17048: Local flag evaluation in `posthog-server` treats a filter type it cannot evaluate, such as a cohort's `person_metadata` filter on first seen, as unsupported and falls back to `/flags`, instead of matching it as a person property with the same key

## 2.27.0

### Minor Changes

- 2df862f: Local flag evaluation in `posthog-server` supports early-access feature enrollment. For a flag with `feature_enrollment`, the person property `$feature_enrollment/<flag key>` decides the flag before its release conditions: `true` or `"true"` is enrolled, any other value is opted out, and without it the flag falls back to `/flags`. Group-aggregated flags read the person's enrollment too

## 2.26.1

### Patch Changes

- 70737ad: Local flag evaluation in `posthog-server` checks condition groups in the order they are stored, like `/flags` and the other server SDKs, instead of moving groups with a variant override to the front, and applies `early_exit`: a group whose filters all match but whose rollout excludes the user returns `false` without evaluating later groups. For a flag with a variant override on a group other than the first, or with `early_exit` on, some users can now get a different (matching `/flags`) value

## 2.26.0

### Minor Changes

- e291b29: - **Breaking:** require `posthog-android` 4.0.0 or later in the same project, since core `posthog` 7.0.0 makes Gradle upgrade `posthog-android` 3.x.x to 4.0.0. Stay on `posthog-server` 2.25.x or older until you upgrade (see the [migration guide](https://github.com/PostHog/posthog-android/blob/main/MIGRATION.md#upgrade-posthog-server))
  - Bump the `posthog` core dependency to 7.0.0. `posthog-server` keeps its API, `/batch` endpoint and retry behavior
  - Move `PostHogOnFeatureFlags` into `posthog-server` with the same name and API
  - Add an `options` property to `PostHogEvent`, which `beforeSend` can read. `posthog-server` still sends to `/batch`, which doesn't use it, so setting it in `beforeSend` has no effect
  - Disable the client at setup when `projectToken` is a personal API key (`phx_...`), as for an empty token, and print why for both even when `debug` is off
  - Drop events with an empty name before sending them
  - Merge `userProperties`, `userPropertiesSetOnce` and `groups` key by key over a `$set`, `$set_once` or `$groups` map in `properties`
  - Stop printing unserializable property values and `beforeSend` exception messages in debug logs
  - Fix losing an event whose properties hold a nested map with non-string keys. Number, boolean and `null` keys are converted to strings
  - Fix removing `null` elements from lists and arrays in event properties, which moved later elements to lower indexes. They're sent as JSON `null` at their position, as is an element that can't be serialized
  - Fix `beforeSend` edits reaching the caller's nested maps and lists, by giving each hook its own copy

## 2.25.0

### Minor Changes

- ebf5abb: Add `getRemoteConfigPayload(key)` to the server SDK. It returns the parsed payload of a remote config feature flag, with no distinct id. It needs `personalApiKey`, and returns `null` and logs a warning on a failure.

## 2.24.2

### Patch Changes

- b3afe48: Treat failed detailed feature flag records as unavailable values and payloads, independently of response-wide errors. Preserve successful cached values on errored client refreshes and same-context local decisions during server fallback. Report failed direct reads as evaluation failures without tracking caller defaults as evaluated responses.

## 2.24.1

### Patch Changes

- 58777de: Suppress local-evaluation definition warnings for client-only flags and reset their warning history when the runtime changes.

## 2.24.0

### Minor Changes

- 9ebc329: Add `unresolvedFlags` to the `evaluateFlags()` snapshot. It lists the requested flags that have a local definition but no value, because local evaluation could not resolve them and no `/flags` fallback filled them, for example with `onlyEvaluateLocally` or when the fallback fails. Each entry has a `PostHogUnresolvedFlagReason`: `EXPERIENCE_CONTINUITY`, `UNSUPPORTED_DEFINITION`, `UNRESOLVED_DEPENDENCY` or `MISSING_CONTEXT`. When several causes apply, the first reason in that order is reported. Snapshots from `only()` and `onlyAccessed()` have no unresolved flags.
  
  Behavior changes:
  
  - A condition with a filter that local evaluation cannot check and a filter that does not match now resolves locally as no match. Before, the flag fell back to a `/flags` request, or stayed absent with `onlyEvaluateLocally`.
  - `$feature_flag_called` events from snapshot reads of an unresolved flag report `$feature_flag_error: local_evaluation_inconclusive` instead of `flag_missing`, so insights that filter on `flag_missing` count fewer events.
  - When definitions load, the SDK logs a warning, also with `debug` off, that names the flags local evaluation can never resolve: flags with experience continuity, and flags that use a static cohort, an unknown operator, a malformed value, or a missing or circular dependency. Each flag is warned about once until its definition changes.

## 2.23.1

### Patch Changes

- 6a80525: Avoid unnecessary Calendar allocations when reading device-clock timestamps.

## 2.23.0

### Minor Changes

- e344e58: Add an optional OpenTelemetry span processor and request-scope bridge for session and person context on application spans. The processor is bound to one PostHog client. Only scopes owned by that client add IDs, and a disabled or opted-out client adds none. A nested scope without a client keeps the outer scope's owner. If the application replaces its client, build a new processor.

## 2.22.1

### Patch Changes

- fb584fd: Upgrade OkHttp to 4.12.1 to block compromised eMudhra intermediate certificates.

## 2.22.0

### Minor Changes

- 990c60c: Add the active OpenTelemetry trace and span IDs to captured server exceptions when the application provides OpenTelemetry.

## 2.21.5

### Patch Changes

- ed475dd: Fall back to server evaluation for incompatible feature flag regex criteria and keep invalid negative criteria from matching.

## 2.21.4

### Patch Changes

- 25e65fe: Fix numeric-string ordering in server-side local feature flag evaluation. `gt`, `gte`, `lt`, and `lte` now compare finite numbers rather than strings, which can change flag membership for numeric-string properties. Invalid property values no longer match through lexicographic comparison, and invalid numeric conditions remain eligible for remote fallback.

## 2.21.3

### Patch Changes

- d09a92a: Log a message when `evaluateFlags(onlyEvaluateLocally = true)` omits flags because experience continuity is on. Local evaluation cannot resolve these flags, so a local-only snapshot does not contain them. The message names the flags. Like all SDK logs, it shows only when `debug` is on.

## 2.21.2

### Patch Changes

- 11470c7: Allow local feature flag evaluation from a shared definition cache without a personal API key when local evaluation is enabled.

## 2.21.1

### Patch Changes

- fb21f39: Retry feature flag requests that fail with a DNS or TLS transport error, instead of only timeouts, EOF, and connection resets

## 2.21.0

### Minor Changes

- 8c11301: Add `projectToken` to `PostHogConfig` and `PostHogAndroidConfig` and deprecate `apiKey` (Kotlin subclasses calling `super(apiKey = ...)` must switch to `projectToken =`)

## 2.20.2

### Patch Changes

- 4c562de: Require Okio 3.11.0 or later to prevent corrupt gzip request bodies when Android's JNI layer copies compression buffers. This includes the upstream DeflaterSink fix and retains the Kotlin 2.0 compatibility target. Applications overriding transitive dependencies should allow the updated Okio version.

## 2.20.1

### Patch Changes

- 84ef634: fix(flags): interpret date-only and naive date conditions, and relative date lookbacks, in UTC during local evaluation instead of the JVM default timezone

## 2.20.0

### Minor Changes

- 7d65bb3: feat(server): allow overriding the `$identify` event timestamp with `identify(distinctId, userProperties, userPropertiesSetOnce, timestamp)`

## 2.19.0

### Minor Changes

- 39c2485: Add `only(PostHogFeatureFlagFilter)` to the `evaluateFlags()` snapshot in `posthog-server`. The filter combines flag keys and evaluation runtimes (`"all"`, `"client"` or `"server"`, as reported by `/local_evaluation`), so `snapshot.only(PostHogFeatureFlagFilter(evaluationRuntimes = setOf("client", "all")))` is the set of flags to forward to a browser. A flag that falls back to `/flags` keeps the runtime of its local definition. A flag with an unknown runtime (no local definition, or a definition that does not report the field) never matches a runtime criterion, because `/flags` does not report the runtime. Note that `/flags` treats this SDK as a server runtime and leaves `"client"` flags out of its response, so a `"client"` flag that does not resolve locally, for example because a person property is missing, is absent from the snapshot.

## 2.18.1

### Patch Changes

- 584fa32: fix: keep the local-evaluation ETag in step with the shared flag definition cache
  
  A `PostHogFlagDefinitionCacheProvider` that could not store definitions left the SDK instance on an
  advanced ETag, so every later poll returned 304 with nothing to publish and each follower instance
  kept the old definitions until a flag changed. The ETag now moves forward only when the definitions
  reached the cache, an instance that fell back to the API on an empty cache no longer keeps the ETag,
  and an instance that fetches definitions rewrites them when the cache reports the key is gone.

## 2.18.0

### Minor Changes

- 1a34c72: Attach `$recording_status` and `$sdk_debug_*` replay properties to captured events.
  
  `PostHogQueueInterface` gains `size` and `PostHogSessionReplayHandler` gains `debugProperties()`; custom implementations of these internal interfaces must add them.

## 2.17.1

### Patch Changes

- 0bd9042: Retain `property_matching_version` in local-evaluation definitions and shared caches. Server-side local evaluation now uses explicit boolean matching for version 2, preserves legacy matching for missing/1, and keeps one definition snapshot through group, cohort, and dependency evaluation and version-only refreshes. In-flight remote evaluations retain their response errors and request metadata when definitions refresh, without repopulating the new result cache. Unchanged provider polls and HTTP 200 definition responses retain cached remote results; changes to definitions or matching version still invalidate them.

## 2.17.0

### Minor Changes

- 853ec7d: Add the internal `persistOptOut` config so a wrapper SDK that owns consent can stop a persisted opt-out from overriding the value it passes to setup.

## 2.16.1

### Patch Changes

- 5e3267b: Add `PostHogAndroid.capturePushNotificationOpened(intent)` to capture `$push_notification_opened` for a launch intent the SDK was installed too late to read. In the published test fixtures, `PostHogFake.optOut()` and `optIn()` now change what `isOptOut()` returns, where they were previously no-ops.

## 2.16.0

### Minor Changes

- 7e6bbc5: Add `captureUncaughtExceptions`: opt in to capturing uncaught JVM exceptions as error tracking events, with a best-effort flush before the process exits. The SDK's flush timer is now a daemon thread and no longer keeps a finished JVM alive until `close()`.

## 2.15.7

### Patch Changes

- 02172d5: Match local feature flag string operators using the flags service's boolean coercion, JSON stringification, and case rules.

## 2.15.6

### Patch Changes

- 8ef048b: Align local `is_set` and `is_not_set` evaluation with partial property context.

## 2.15.5

### Patch Changes

- cd99553: Bound repeated remote probes for missing flag keys until local definitions refresh.

## 2.15.4

### Patch Changes

- 954bff7: Return an empty server flag snapshot when evaluation receives an explicit empty key scope.

## 2.15.3

### Patch Changes

- 35969a5: Keep built server options unchanged when their builders are reused.

## 2.15.2

### Patch Changes

- 7c203ff: Preserve existing group properties when adding bulk evaluate-flags options.

## 2.15.1

### Patch Changes

- ad23727: Respect network availability and retry pauses during explicit queue flushes while allowing shutdown to retry pending events immediately.

## 2.15.0

### Minor Changes

- f995305: fix(server): remotely evaluate requested flags missing from local definitions

  Scoped `evaluateFlags` calls now fall back to `/flags` when a requested key is absent from the
  currently loaded local definitions, allowing newly created or stale keys to resolve remotely. The
  fallback forwards the caller's original `flagKeys` scope while locally resolved values remain
  authoritative when the response is merged. When a clean remote response also omits the key, later
  calls suppress that key's fallback until the next successful definitions refresh, bounding deleted
  keys and typos to one clean probe per refresh interval. Failed, quota-limited, or computation-error
  responses do not establish suppression. This reverses the 2.12.0 behavior where such a key was absent
  from the snapshot and forced no request.

## 2.14.2

### Patch Changes

- 8773f4d: Fix: `close()` now flushes pending events before tearing down the queue, so events captured shortly before shutdown are no longer left stranded until the SDK is re-initialized. Also fixes `PostHogMemoryQueue.flush()` (used by `posthog-server`) to dispatch on the queue's executor instead of running synchronously on the caller's thread, so it can no longer race ahead of an in-flight `add()` and see an empty queue.

## 2.14.1

### Patch Changes

- 34e90b5: Fix `beforeSend` hook chaining so each hook receives the previous hook's output.

## 2.14.0

### Minor Changes

- 4fd466a: Expose the error-tracking configuration surface on the server SDK:

  - `PostHogConfig.inAppIncludes` / `inAppExcludes` control the `in_app` classification of captured stack-trace frames (prefix match on the class name; excludes always win). `inAppExcludes` defaults to the new `PostHogConfig.DEFAULT_IN_APP_EXCLUDES` — a list of common JVM/framework prefixes (JDK, Kotlin, Spring, Netty, servlet containers, HTTP clients, the PostHog SDK) — so zero-config users get a sensible your-code vs framework split. Assigning your own list replaces the defaults.
  - Both are available on the config `Builder` (`inAppIncludes(...)`, `inAppExcludes(...)`), which copies the list you pass so a later mutation of your own list cannot reach the built config. `DEFAULT_IN_APP_EXCLUDES` is unmodifiable: it is a `@JvmField` shared by every config that does not override it, and a Kotlin `List` is only read-only by convention, so a Java caller could otherwise `set()` an element and change the default for the whole process.
  - New `captureException(exception, distinctId, options)` / `captureException(exception, options)` overloads accept `PostHogCaptureOptions` with the same merging semantics as `capture(..., options)`: custom properties, `$groups`, timestamp, and feature-flag enrichment via a pre-evaluated `flags` snapshot or `appendFeatureFlags`. Reserved exception properties (e.g. `$exception_level`, `$exception_fingerprint`) can be overridden through options properties. `$exception` events do not perform person updates — they are ingested by a separate error-tracking pipeline with no ordering guarantee against the person pipeline, so `$set`/`$set_once` are dropped server-side and are not sent; `options.userProperties` is used only as person-property input for `appendFeatureFlags` flag evaluation. Request-context distinct-id resolution, personless fallback and the `errorTrackingConfig.ignoredExceptionTypes` prefilter behave exactly like the existing `captureException` overloads — all overloads share one pre-capture route in core, and flag enrichment now runs only after the opt-out and ignore-list gates pass, so a suppressed or opted-out capture never fires a `/flags` request. Java callers that passed an explicit untyped `null` as the third argument of `captureException` need to cast it (`(Map<String, Object>) null`), since that call now matches both the properties and the options overload.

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

## 2.13.0

### Minor Changes

- 34b1647: Release the shared `ThrowableCoercer` error-tracking improvements (shipped in core 6.32.0, PostHog/posthog-android#669) in the Android and server artifacts:

  - Each `$exception_list` item's mechanism now carries `exception_id` (0-based position); cause items get `parent_id` and mechanism `type: "chained"`, suppressed exceptions (`Throwable.suppressed`) are serialized with mechanism `type: "suppressed"` and the holder's `parent_id`. A single-item list carries no ids, matching the other SDKs. The ids are emitted on the wire for cross-SDK parity; PostHog ingestion does not persist them yet.
  - Caps: at most 50 items per `$exception_list` and 64 frames per stacktrace (keeps the frames nearest the crash); the cap bounds the traversal itself.
  - Compiler-generated frames (JVM and Kotlin lambdas, Android D8/R8 desugared lambdas and outlines, Spring CGLIB proxies, reflection accessors, dynamic proxies) are flagged with `method_synthetic: true` rather than dropped.
  - New `PostHogErrorTrackingConfig.inAppExcludes` to force frames out of `in_app` (excludes win over `inAppIncludes`); matching happens against runtime class names before symbolication.

  All field/key names and `platform: "java"` are unchanged; the additions are backwards compatible on the wire.

## 2.12.1

### Patch Changes

- b1c2130: Support fractional rollout percentages when evaluating feature flags locally.

## 2.12.0

### Minor Changes

- dfd0a9c: `evaluateFlags` now keeps whatever local evaluation resolved and asks `/flags` only for the keys it could not resolve. Previously a single inconclusive flag definition discarded the whole locally-computed batch, so one flag gated on a property the caller does not pass forced a request per identity, and a `/flags` outage turned locally-resolvable flags off. `flagKeys` now scopes local evaluation as well as the request, and a requested key with no local definition never forces a request on its own: it is absent from the snapshot, unless an unresolved flag already required the `/flags` call, which then also fills it. `onlyEvaluateLocally = true` is now strictly local: it never serves cached remote values, so flags it cannot resolve are omitted. A group-aggregated flag evaluated without its group key still resolves locally to `false`, and that value now takes precedence over the server's, so pass `groups` when gating on group flags.

## 2.11.0

### Minor Changes

- 0aeab4e: Support the `starts_with`, `not_starts_with`, `ends_with`, and `not_ends_with` property-filter operators in local feature flag evaluation. Both the property value and filter value are stringified and ASCII case-folded before the prefix/suffix comparison; the `not_*` variants negate the result. Flags targeting on these operators previously could not be evaluated locally and always fell back to remote evaluation.

## 2.10.0

### Minor Changes

- a890a02: Attach `map_id` (from `releaseIdentifier`) to stack frames of exceptions captured via `captureExceptionStateless`, matching the stateful `captureException` path. Previously exceptions captured through the stateless API (including `posthog-server`'s `captureException`) were missing `map_id` and could not be symbolicated against uploaded ProGuard mappings. `posthog-server`'s `PostHogConfig` now exposes `releaseIdentifier` (property and builder method) so server captures can opt into symbolication.

## 2.9.0

### Minor Changes

- 2f95ef9: Send error tracking stack frames in canonical bottom-up order: `frames[0]` is the outermost/entry point and the last frame is the crash site. Previously frames were emitted in Java's native innermost-first order. This aligns the wire format with the cross-SDK convention and affects both the `posthog-android` and `posthog-server` `$lib`s, which share the exception coercer.

## 2.8.1

### Patch Changes

- 27a7c3d: Standardize event buffering defaults at a 10,000-event queue, 100-event flush threshold, 100-event maximum batch size, and 5-second flush interval.

## 2.8.0

### Minor Changes

- 2cdc0d7: Add a `$feature_flag_has_experiment` boolean property to `$feature_flag_called` events, sourced from the `has_experiment` field the server reports in each flag's metadata (`/flags?v=2` and `/local_evaluation`). The property is only sent when the server explicitly reported `has_experiment`; it is omitted when the server did not report it (older deployments) or when flag details are unavailable.

## 2.7.5

### Patch Changes

- aed3704: Fail closed instead of throwing when feature flag responses cannot be parsed as JSON.

## 2.7.4

### Patch Changes

- 46008ad: Stop duplicating `distinct_id` inside `/flags` person properties.

## 2.7.3

### Patch Changes

- cccf68b: Retry `/flags` requests once by default when the flags endpoint returns HTTP 502 or 504, respecting `featureFlagRequestMaxRetries`.

## 2.7.2

### Patch Changes

- 15c39fd: Retry feature flag requests after transient network errors only. The feature flag request retry count defaults to 1 and can be set to 0 to disable retries.

## 2.7.1

### Patch Changes

- 125f724: Clear the feature flag called cache when closing the SDK.

## 2.7.0

### Minor Changes

- 1965fd1: Add the ability to integrate custom caching for feature flag definitions in the server SDK.

  This introduces an async-capable `PostHogFlagDefinitionCacheProvider` public API and a `PostHogBlockingFlagDefinitionCacheProvider` base class for synchronous cache backends.

## 2.6.3

### Patch Changes

- 27f8f5f: Refactor duplicated internal code paths without changing SDK behavior.

## 2.6.2

### Patch Changes

- 875e972: Improve public API KDoc coverage.

## 2.6.1

### Patch Changes

- 3deea3d: Include group context in the `$feature_flag_called` LRU dedupe key so group-scoped flags fire a separate event for each group a user is evaluated under, instead of being dedup-ed against the first group context the same `(distinctId, flagKey, value)` was seen under. The groups are canonicalized order-independently so two equal maps built in different insertion orders still dedupe to one event.

## 2.6.0

### Minor Changes

- 1aa4328: Add request-scoped context support for server-side captures, including PostHog tracing headers, session metadata, personless fallback events, and context-aware exception capture.

## 2.5.3

### Patch Changes

- b498d90: Reject semver values with leading zeros in local flag evaluation. Per semver 2.0.0 §2, numeric identifiers must not include leading zeros — values like `1.07.3` are not valid semver and should not match targeting conditions. Both override values and flag values are now validated; invalid inputs raise `InconclusiveMatchException` so the condition does not match.

## 2.5.2

### Patch Changes

- 27650da: Refactor `PostHogQueue` to be generic on `Record` and introduce `EndpointSpec`
  for per-endpoint codec, send, retry policy, and runtime knobs. No behavior
  change for events or session replay; sets up future log-record support without
  duplicating queue plumbing.

## 2.5.1

### Patch Changes

- e2f9884: Disable SDK setup when the API key is empty or whitespace after trimming.

## 2.5.0

### Minor Changes

- cd5fada: Add `evaluateFlags()` API for single-call flag evaluation. Returns a `PostHogFeatureFlagEvaluations` snapshot with `isEnabled` / `getFlag` / `getFlagPayload` / `getFlagPayloadAs<T>` accessors plus `onlyAccessed()` and `only(keys)` filters. `capture()` accepts the snapshot via a new `flags` parameter to attach `$feature/<key>` properties without a second `/flags` request; user-supplied `$feature/<key>` properties win over snapshot-derived ones. `$feature_flag_called` events now include `$feature_flag_id`, `$feature_flag_version`, `$feature_flag_reason`, and propagate `$feature_flag_error` (response-level errors plus `flag_missing` for unknown keys). `flagKeys` and `disableGeoip` are forwarded to the `/flags` request body and contribute to the per-identity cache key.

  Deprecates `isFeatureEnabled`, `getFeatureFlag`, `getFeatureFlagPayload`, `getFeatureFlagResult`, and `capture(appendFeatureFlags = true)` in favour of `evaluateFlags(...)`. The legacy methods keep working unchanged; Kotlin callers see a `@Deprecated` compile-time warning (silenceable with `@Suppress("DEPRECATION")`) and the `appendFeatureFlags = true` capture path emits a one-line deprecation log. Removal targets the next major.

### Patch Changes

- a11db4b: Remove redundant equals/hashCode from FeatureFlag-related data classes.

## 2.4.1

### Patch Changes

- 840025b: Trim surrounding whitespace from API keys, personal API keys, and host config before using them.

## 2.4.0

### Minor Changes

- ecb0551: - chore: Upgrade to Kotlin 2.1.10, AGP 8.9.1, compileSdk 36, minSdk 23

## 2.3.3

### Patch Changes

- 17ba416: Add semver comparison operators to local feature flag evaluation

  This adds 9 semver operators for targeting users based on app version:

  - `semver_eq`, `semver_neq` — exact match / not equal
  - `semver_gt`, `semver_gte`, `semver_lt`, `semver_lte` — comparison operators
  - `semver_tilde` — patch-level range (~1.2.3 means >=1.2.3 <1.3.0)
  - `semver_caret` — compatible-with range (^1.2.3 means >=1.2.3 <2.0.0)
  - `semver_wildcard` — wildcard range (1.2.\* means >=1.2.0 <1.3.0)

## 2.3.2

### Patch Changes

- f86f22e: Remove `config=true` from flags endpoint, add `timezone` to flags requests, and deprecate `remoteConfig` option

## 2.3.1

### Patch Changes

- 1e73791: test new release process

## 2.3.0 - 2026-02-05

- feat: Expose `getFeatureFlagResult` to public API ([#405](https://github.com/PostHog/posthog-android/pull/405))

## 2.2.0 - 2026-01-23

- feat: Add ETag support for local evaluation polling to reduce bandwidth when flags haven't changed ([#350](https://github.com/PostHog/posthog-android/pull/350))
- feat: `$feature_flag_called` events now report `$feature_flag_error` property ([#355](https://github.com/PostHog/posthog-android/pull/355))
- feat: Add `evaluationContexts` support to `PostHogConfig` for server-side evaluation contexts ([#385](https://github.com/PostHog/posthog-android/pull/385))

## 2.1.0 - 2025-12-05

- feat: Include `evaluated_at` properties in `$feature_flag_called` events ([#321](https://github.com/PostHog/posthog-android/pull/321))
- feat: Add `appendFeatureFlags` optional boolean to `capture` ([#347](https://github.com/PostHog/posthog-android/pull/347))

## 2.0.1 - 2025-11-24

- fix: Local evaluation properly handles cases when flag dependency should be false ([#320](https://github.com/PostHog/posthog-android/pull/320))

## 2.0.0 - 2025-11-06

- feat: Add local evaluation for feature flags ([#299](https://github.com/PostHog/posthog-android/issues/299))
- feat: Add `captureException` method for error tracking ([#313](https://github.com/PostHog/posthog-android/pull/313))
- fix: Restructured `groupProperties` and `userProperties` types to match the API and other SDKs ([#312](https://github.com/PostHog/posthog-android/pull/312))

## 1.1.0 - 2025-10-03

- feat: `timestamp` can now be overridden when capturing an event ([#297](https://github.com/PostHog/posthog-android/issues/297))
- feat: Add `groups`, `groupProperties`, `personProperties` overrides to feature flag methods ([#298](https://github.com/PostHog/posthog-android/issues/298))

## 1.0.3 - 2025-10-01

- fix: Events now record SDK info such as `$lib` and `$lib_version` ([#296](https://github.com/PostHog/posthog-android/pull/296))
- fix: SDK requests now assign the expected User-Agent ([#296](https://github.com/PostHog/posthog-android/pull/296))

## 1.0.2 - 2025-09-30

- fix: Caching of feature flags occurs in constant time ([#294](https://github.com/PostHog/posthog-android/pull/294))

## 1.0.1 - 2025-09-30

- fix: Support deduplication of `$feature_flag_called` events ([#291](https://github.com/PostHog/posthog-android/pull/291))
- fix: Adds missing `featureFlagCacheSize`, `featureFlagCacheMaxAgeMs` mutators to `PostHogConfig` builder ([#291](https://github.com/PostHog/posthog-android/pull/291))

## 1.0.0 - 2025-09-29

- Initial release ([#288](https://github.com/PostHog/posthog-android/pull/288))
