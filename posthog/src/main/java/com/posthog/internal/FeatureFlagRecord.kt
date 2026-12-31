package com.posthog.internal

import com.google.gson.annotations.SerializedName
import org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement

/**
 * What a `/flags?v=4` record says about a flag beyond the legacy fields of [FeatureFlag].
 *
 * Only flags with a configuration format other than 1, and records that could not be read, have
 * one. For every other flag the legacy fields already say everything: the value is the variant, or
 * `enabled` when there is none. This keeps the flag cache on disk the same for them.
 *
 * Internal until typed values are part of the public API. It is stored with the cached flag details.
 *
 * @property valueType the JSON type of the value: `boolean`, `string`, `number`, `object`, or `null`
 * when the flag has no value or failed. The value itself is not kept twice: a boolean is
 * [FeatureFlag.enabled], a string is [FeatureFlag.variant], and a number or object is the payload
 * @property configVersion the configuration format of the flag, null when the record has none
 * @property ruleType the type of the rule that produced the value
 * @property ruleId the id of the rule that produced the value
 * @property variantKey the key of the assigned variant
 * @property forcedVariant whether the variant was forced instead of assigned
 * @property unreadableField the path of the known field with the wrong JSON type, such as
 * `metadata.id`, when that made the record unreadable
 */
@IgnoreJRERequirement
internal data class FeatureFlagRecord(
    @SerializedName("value_type")
    val valueType: String? = null,
    @SerializedName("config_version")
    val configVersion: Int? = null,
    @SerializedName("rule_type")
    val ruleType: String? = null,
    @SerializedName("rule_id")
    val ruleId: String? = null,
    @SerializedName("variant_key")
    val variantKey: String? = null,
    @SerializedName("forced_variant")
    val forcedVariant: Boolean? = null,
    @SerializedName("unreadable_field")
    val unreadableField: String? = null,
)
