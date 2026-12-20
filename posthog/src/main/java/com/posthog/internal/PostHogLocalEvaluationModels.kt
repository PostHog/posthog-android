package com.posthog.internal

import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName
import com.posthog.PostHogInternal

/**
 * Response from /api/feature_flag/local_evaluation/
 */
@PostHogInternal
public data class LocalEvaluationResponse
    @JvmOverloads
    constructor(
        val flags: List<FlagDefinition>?,
        @SerializedName("group_type_mapping")
        val groupTypeMapping: Map<String, String>?,
        val cohorts: Map<String, PropertyGroup>?,
        @SerializedName("property_matching_version")
        val propertyMatchingVersion: Int? = null,
    ) {
        // Kept out of the constructor so its JVM signatures stay compatible.
        @SerializedName("minimal_flag_called_events")
        @JsonAdapter(GsonStrictBooleanAdapter::class)
        public var minimalFlagCalledEvents: Boolean? = null
    }

/**
 * Complete feature flag definition for local evaluation
 */
@PostHogInternal
public class FlagDefinition(
    public val id: Int,
    public val name: String,
    public val key: String,
    public val active: Boolean,
    public val filters: FlagFilters,
    public val version: Int,
    @SerializedName("ensure_experience_continuity")
    public val ensureExperienceContinuity: Boolean = false,
    @SerializedName("has_experiment")
    public val hasExperiment: Boolean? = null,
    @SerializedName("evaluation_runtime")
    public val evaluationRuntime: String? = null,
    /**
     * The identifier person-aggregated conditions hash: `device_id` buckets on the device ID, any
     * other value or none on the distinct ID.
     */
    @SerializedName("bucketing_identifier")
    public val bucketingIdentifier: String? = null,
)

/**
 * Flag filters containing groups and multivariate config
 */
@PostHogInternal
public class FlagFilters(
    public val groups: List<FlagConditionGroup>?,
    public val multivariate: MultiVariateConfig?,
    public val payloads: Map<String, Any?>?,
    @SerializedName("aggregation_group_type_index")
    public val aggregationGroupTypeIndex: Int?,
    /**
     * When true, evaluation stops with `false` at the first condition group whose
     * property filters all match (or that has none) but whose rollout excludes the user.
     */
    @SerializedName("early_exit")
    public val earlyExit: Boolean = false,
    /**
     * Marks an early-access feature flag: the person property `$feature_enrollment/<flag key>`
     * decides the flag before its holdouts and release conditions.
     */
    @SerializedName("feature_enrollment")
    public val featureEnrollment: Boolean = false,
    /** The flag's experiment holdout, or null when it is absent or malformed. */
    public val holdout: FlagHoldout? = null,
    /** Older definitions carry the bucketing identifier here instead of on the flag. */
    @SerializedName("bucketing_identifier")
    public val bucketingIdentifier: String? = null,
)

/**
 * A holdout excluding [exclusionPercentage] percent of a flag's aggregation before its conditions.
 * A held-out identifier resolves to the variant `holdout-<id>`.
 */
@PostHogInternal
public class FlagHoldout(
    public val id: Long,
    @SerializedName("exclusion_percentage")
    public val exclusionPercentage: Double,
)

/**
 * A condition group with properties and rollout percentage
 */
@PostHogInternal
public class FlagConditionGroup(
    public val properties: List<FlagProperty>?,
    @SerializedName("rollout_percentage")
    public val rolloutPercentage: Double?,
    public val variant: String?,
)

/**
 * A property condition for flag evaluation
 */
@PostHogInternal
public data class FlagProperty(
    val key: String,
    @SerializedName("value")
    val propertyValue: Any?,
    @SerializedName("operator")
    val propertyOperator: PropertyOperator?,
    val type: PropertyType?,
    val negation: Boolean?,
    @SerializedName("dependency_chain")
    val dependencyChain: List<String>?,
) {
    /**
     * The filter's `type` as sent by the server, such as `group` or `person_metadata`, which
     * [type] does not keep apart. Null when the property was not parsed from JSON.
     */
    @Transient
    public var rawType: String? = null
        internal set

    /**
     * The filter's `group_type_index`, naming the group type a `group` filter reads. Null when the
     * filter omits it, so it reads the group type of the flag's aggregation.
     */
    @Transient
    public var groupTypeIndex: Int? = null
        internal set
}

/**
 * Multivariate configuration for A/B testing
 */
@PostHogInternal
public data class MultiVariateConfig(
    val variants: List<VariantDefinition>?,
)

/**
 * A variant definition with key and rollout percentage
 */
@PostHogInternal
public class VariantDefinition(
    public val key: String,
    @SerializedName("rollout_percentage")
    public val rolloutPercentage: Double,
)

@PostHogInternal
public enum class LogicalOperator {
    AND,
    OR,
}

@PostHogInternal
public sealed interface PropertyValue {
    public fun isEmpty(): Boolean

    public data class PropertyGroups(val values: List<PropertyGroup>) : PropertyValue {
        override fun isEmpty(): Boolean = values.isEmpty()
    }

    public data class FlagProperties(val values: List<FlagProperty>) : PropertyValue {
        override fun isEmpty(): Boolean = values.isEmpty()
    }
}

/**
 * Property group definition for matching property values
 */
@PostHogInternal
public data class PropertyGroup(
    val type: LogicalOperator?,
    val values: PropertyValue?,
)

@PostHogInternal
public enum class PropertyOperator {
    UNKNOWN,
    EXACT,
    IS_NOT,
    IS_SET,
    IS_NOT_SET,
    ICONTAINS,
    NOT_ICONTAINS,
    STARTS_WITH,
    NOT_STARTS_WITH,
    ENDS_WITH,
    NOT_ENDS_WITH,
    REGEX,
    NOT_REGEX,
    IN,
    GT,
    GTE,
    LT,
    LTE,
    IS_DATE_BEFORE,
    IS_DATE_AFTER,
    FLAG_EVALUATES_TO,
    SEMVER_EQ,
    SEMVER_NEQ,
    SEMVER_GT,
    SEMVER_GTE,
    SEMVER_LT,
    SEMVER_LTE,
    SEMVER_TILDE,
    SEMVER_CARET,
    SEMVER_WILDCARD,
    ;

    public companion object {
        public fun fromString(value: String): PropertyOperator {
            return when (value) {
                "exact" -> EXACT
                "is_not" -> IS_NOT
                "is_set" -> IS_SET
                "is_not_set" -> IS_NOT_SET
                "icontains" -> ICONTAINS
                "not_icontains" -> NOT_ICONTAINS
                "starts_with" -> STARTS_WITH
                "not_starts_with" -> NOT_STARTS_WITH
                "ends_with" -> ENDS_WITH
                "not_ends_with" -> NOT_ENDS_WITH
                "regex" -> REGEX
                "not_regex" -> NOT_REGEX
                "in" -> IN
                "gt" -> GT
                "gte" -> GTE
                "lt" -> LT
                "lte" -> LTE
                "is_date_before" -> IS_DATE_BEFORE
                "is_date_after" -> IS_DATE_AFTER
                "flag_evaluates_to" -> FLAG_EVALUATES_TO
                "semver_eq" -> SEMVER_EQ
                "semver_neq" -> SEMVER_NEQ
                "semver_gt" -> SEMVER_GT
                "semver_gte" -> SEMVER_GTE
                "semver_lt" -> SEMVER_LT
                "semver_lte" -> SEMVER_LTE
                "semver_tilde" -> SEMVER_TILDE
                "semver_caret" -> SEMVER_CARET
                "semver_wildcard" -> SEMVER_WILDCARD
                else -> UNKNOWN
            }
        }

        public fun fromStringOrNull(str: String?): PropertyOperator? {
            return str?.let { fromString(it) }
        }
    }
}

@PostHogInternal
public enum class PropertyType {
    COHORT,
    FLAG,
    PERSON,

    /**
     * A filter type local evaluation can't evaluate, such as `person_metadata`: a value `/flags`
     * reads from the persons table rather than from the properties the caller passes.
     */
    UNSUPPORTED,
    ;

    public companion object {
        public fun fromString(value: String): PropertyType {
            return when (value) {
                "cohort" -> COHORT
                "flag" -> FLAG
                // Group filters are matched against the group's properties like person filters.
                // Older definitions leave the type empty for person filters.
                "person", "group", "" -> PERSON
                else -> UNSUPPORTED
            }
        }

        public fun fromStringOrNull(str: String?): PropertyType? {
            return str?.let { fromString(it) }
        }
    }
}
