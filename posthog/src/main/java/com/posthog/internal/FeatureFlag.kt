package com.posthog.internal

import com.posthog.PostHogInternal
import org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement

/**
 * The feature flag data structure for calling the /flags API. This is what each flag in "flags" will be.
 * `enabled`, `variant` and the payload hold the legacy rendering of a `/flags?v=4` value.
 * @property key the key of the feature flag
 * @property enabled whether the feature flag is enabled
 * @property variant the variant of the feature flag
 * @property metadata the metadata of the feature flag. Gson leaves it null, despite its type, when the
 * record has none or could not be read, so read it with `?.`
 * @property reason the reason the feature flag was evaluated
 */
@IgnoreJRERequirement
@PostHogInternal
public data class FeatureFlag(
    val key: String,
    val enabled: Boolean,
    val variant: String?,
    val metadata: FeatureFlagMetadata,
    val reason: EvaluationReason?,
    val failed: Boolean? = null,
) {
    // Outside the constructor, so its JVM signature stays the same for modules compiled against older core.
    internal var record: FeatureFlagRecord? = null

    /** Whether the server sent this flag with a typed `value`, as `/flags?v=4` does. Only set while reading a response. */
    @Transient
    internal var hasTypedValue: Boolean = false

    /**
     * Whether the record of this flag had a known field with the wrong JSON type. Such a flag reads
     * as disabled, and is not marked as failed.
     */
    public fun isUnreadable(): Boolean = record?.unreadableField != null

    /** A copy with [evaluationRuntime] that, unlike `copy`, keeps the internal `/flags?v=4` details. */
    public fun withEvaluationRuntime(evaluationRuntime: String?): FeatureFlag {
        val newMetadata = metadata?.copy(evaluationRuntime = evaluationRuntime) ?: return this
        return copy(metadata = newMetadata).also { it.record = record }
    }
}
