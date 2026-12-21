package com.posthog.internal

import com.posthog.PostHogInternal

/**
 * Interface for caching context either in memory or in the disk depending on the
 * concrete implementation
 */
@PostHogInternal
public interface PostHogPreferences {
    public fun getValue(
        key: String,
        defaultValue: Any? = null,
    ): Any?

    public fun setValue(
        key: String,
        value: Any,
    )

    public fun clear(except: List<String> = emptyList())

    public fun remove(key: String)

    public fun getAll(): Map<String, Any>

    /**
     * Whether the backing store is currently readable. Returns false while persisted values are
     * temporarily unreadable (e.g. Android Direct Boot, before the user first unlocks the device),
     * in which case [getValue] cannot distinguish an absent key from an unreadable one. Callers
     * that generate-and-persist a default on a missing value should skip persisting while
     * unavailable, so the generated default cannot overwrite a persisted value once the store
     * becomes readable again.
     */
    public fun isAvailable(): Boolean = true

    @PostHogInternal
    public companion object {
        public const val GROUPS: String = "groups"
        public const val ANONYMOUS_ID: String = "anonymousId"
        public const val DISTINCT_ID: String = "distinctId"
        internal const val IS_IDENTIFIED = "isIdentified"
        internal const val PERSON_PROCESSING = "personProcessingEnabled"
        internal const val REGISTERED_OPTIONS = "registeredOptions"
        internal const val OPT_OUT = "opt-out"
        public const val FLAGS: String = "flags"
        internal const val FEATURE_FLAGS = "featureFlags"
        public const val FEATURE_FLAGS_PAYLOAD: String = "featureFlagsPayload"
        internal const val FEATURE_FLAG_REQUEST_ID = "feature_flag_request_id"
        internal const val FEATURE_FLAG_EVALUATED_AT = "feature_flag_evaluated_at"
        internal const val ERRORS_WHILE_COMPUTING_FLAGS = "errors_while_computing_flags"
        internal const val MINIMAL_FLAG_CALLED_EVENTS = "minimal_flag_called_events"
        internal const val SESSION_REPLAY = "sessionReplay"
        internal const val SURVEYS = "surveys"
        internal const val ERROR_TRACKING = "errorTracking"
        internal const val CAPTURE_PERFORMANCE = "capturePerformance"
        internal const val PUSH = "push"

        @PostHogInternal
        public const val PUSH_OPENED_MESSAGE_IDS: String = "pushOpenedMessageIds"

        internal const val PUSH_SUBSCRIPTION_REJECTED: String = "pushSubscriptionRejected"
        internal const val AI_EVENT_CAP = "aiEventCap"
        internal const val PERSON_PROPERTIES_FOR_FLAGS = "personPropertiesForFlags"
        internal const val GROUP_PROPERTIES_FOR_FLAGS = "groupPropertiesForFlags"
        public const val SURVEY_PROGRESS: String = "surveyProgress"
        public const val SURVEY_SEEN: String = "surveySeen"
        public const val LAST_SEEN_SURVEY_DATE: String = "lastSeenSurveyDate"
        public const val VERSION: String = "version"
        public const val BUILD: String = "build"
        public const val DEVICE_ID: String = "deviceId"
        public const val STRINGIFIED_KEYS: String = "stringifiedKeys"

        public val ALL_INTERNAL_KEYS: Set<String> =
            setOf(
                PUSH_OPENED_MESSAGE_IDS,
                PUSH_SUBSCRIPTION_REJECTED,
                AI_EVENT_CAP,
                GROUPS,
                ANONYMOUS_ID,
                DISTINCT_ID,
                IS_IDENTIFIED,
                PERSON_PROCESSING,
                REGISTERED_OPTIONS,
                OPT_OUT,
                FEATURE_FLAGS,
                FEATURE_FLAGS_PAYLOAD,
                SESSION_REPLAY,
                SURVEYS,
                SURVEY_SEEN,
                SURVEY_PROGRESS,
                LAST_SEEN_SURVEY_DATE,
                VERSION,
                BUILD,
                DEVICE_ID,
                STRINGIFIED_KEYS,
                FEATURE_FLAG_REQUEST_ID,
                FEATURE_FLAG_EVALUATED_AT,
                ERRORS_WHILE_COMPUTING_FLAGS,
                MINIMAL_FLAG_CALLED_EVENTS,
                FLAGS,
                PERSON_PROPERTIES_FOR_FLAGS,
                GROUP_PROPERTIES_FOR_FLAGS,
                ERROR_TRACKING,
                CAPTURE_PERFORMANCE,
                PUSH,
            )
    }
}
