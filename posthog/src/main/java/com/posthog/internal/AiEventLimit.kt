package com.posthog.internal

import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.internal.PostHogPreferences.Companion.AI_EVENT_CAP
import java.util.concurrent.atomic.AtomicBoolean

internal const val CAPTURE_AI_MAX_EVENT_BYTES_HEADER = "PostHog-Max-Event-Bytes"

/** The largest cap capture can report, and the largest [PostHogConfig.captureAiMaxEventBytes]. */
internal const val AI_MAX_EVENT_BYTES_CEILING = 48_000_000L

/** A learned cap below this is ignored, so a bad value can't stop every AI event. */
internal const val AI_MIN_LEARNED_EVENT_BYTES = 1_000_000L

/** Room for everything in a serialized event around its properties. */
internal const val AI_EVENT_HEADROOM_BYTES = 64L * 1024

internal val AI_CONTENT_PROPERTIES =
    listOf("\$ai_input", "\$ai_output", "\$ai_output_choices", "\$ai_input_state", "\$ai_output_state", "\$ai_tools")

private val decimalInteger = Regex("[0-9]{1,18}")

/**
 * Reads a cap from a `PostHog-Max-Event-Bytes` header value or a result's `limit`; null when it
 * isn't a decimal integer from [AI_MIN_LEARNED_EVENT_BYTES] to [AI_MAX_EVENT_BYTES_CEILING].
 */
internal fun parseAiMaxEventBytes(value: Any?): Long? {
    val bytes =
        when (value) {
            is String -> if (decimalInteger.matches(value)) value.toLong() else null
            is Number -> value.toDouble().takeIf { it % 1.0 == 0.0 }?.toLong()
            else -> null
        }
    return bytes?.takeIf { it in AI_MIN_LEARNED_EVENT_BYTES..AI_MAX_EVENT_BYTES_CEILING }
}

/**
 * The size limit for an AI event: the cap capture last reported for this project token, kept in
 * [PostHogConfig.cachePreferences] so a relaunch starts from it, lowered by
 * [PostHogConfig.captureAiMaxEventBytes] when that is set.
 */
internal class AiEventLimit(private val config: PostHogConfig) {
    // The preferences store is not scoped to a project and can be shared, so it keeps one "token:cap" entry per token.
    private val tokenPrefix = "${config.projectToken}:"

    @Volatile
    private var storedCapRead = false

    @Volatile
    private var storedCapValue: Long? = null

    // Read on first use rather than at setup: setup runs on the main thread. Until the store is available,
    // such as before a device is unlocked, it is read again on each use.
    private val storedCap: Long?
        get() {
            if (storedCapRead) return storedCapValue
            val preferences = config.cachePreferences ?: return null
            if (!preferences.isAvailable()) return null
            storedCapValue =
                try {
                    parseAiMaxEventBytes(storedEntries(preferences).firstOrNull { it.startsWith(tokenPrefix) }?.removePrefix(tokenPrefix))
                } catch (e: Throwable) {
                    null
                }
            storedCapRead = true
            return storedCapValue
        }

    private fun storedEntries(preferences: PostHogPreferences): List<String> =
        (preferences.getValue(AI_EVENT_CAP) as? Collection<*>)?.filterIsInstance<String>() ?: emptyList()

    @Volatile
    private var observedCap: Long? = null

    private val learnedCap: Long?
        get() = observedCap ?: storedCap

    private val warned = AtomicBoolean(false)

    private val option: Long?
        get() = config.captureAiMaxEventBytes.takeIf { it > 0 }?.toLong()?.coerceAtMost(AI_MAX_EVENT_BYTES_CEILING)

    /** Largest serialized AI event to send: the effective cap on its properties plus [AI_EVENT_HEADROOM_BYTES]. */
    val maxEventBytes: Long
        get() {
            val learned = learnedCap
            val option = option
            val cap =
                when {
                    learned == null -> option ?: PostHogConfig.CAPTURE_AI_STARTING_MAX_EVENT_BYTES.toLong()
                    option == null -> learned
                    else -> minOf(option, learned)
                }
            return cap + AI_EVENT_HEADROOM_BYTES
        }

    @Volatile
    private var persistedCap: Long? = null

    /** Takes the cap capture reported, ignoring a [value] that is not a valid one. */
    fun observe(value: Any?) {
        val cap = parseAiMaxEventBytes(value) ?: return
        observedCap = cap
        persist(cap)
        val option = option
        if (option != null && cap < option && warned.compareAndSet(false, true)) {
            config.logger.logWarning(
                "captureAiMaxEventBytes is $option bytes but this project's cap is $cap; larger AI events lose their content.",
            )
        }
    }

    // Skipped while the store is unreadable: the entries of other tokens can't be read to keep them then.
    private fun persist(cap: Long) {
        val preferences = config.cachePreferences ?: return
        try {
            if (!preferences.isAvailable() || (persistedCap ?: storedCap) == cap) return
            // Other instances can share the preferences, so the read-modify-write is serialized on them.
            synchronized(preferences) {
                val others = storedEntries(preferences).filterNot { it.startsWith(tokenPrefix) }
                preferences.setValue(AI_EVENT_CAP, (others + "$tokenPrefix$cap").toSet())
            }
            persistedCap = cap
        } catch (e: Throwable) {
            config.logger.log("Failed to keep the AI event cap: $e.")
        }
    }
}

/**
 * Returns [event] without its AI content properties, marked with why and how large its properties
 * were, or null when it has none left to remove, which also means it was stripped before.
 */
internal fun PostHogConfig.withoutAiContent(event: PostHogEvent): PostHogEvent? {
    val properties = event.properties?.takeIf(::hasAiContent) ?: return null
    return withoutAiContent(event, properties, bytesBefore = serializedSize(properties))
}

private fun hasAiContent(properties: Map<String, Any>): Boolean = AI_CONTENT_PROPERTIES.any { it in properties }

private fun withoutAiContent(
    event: PostHogEvent,
    properties: Map<String, Any>,
    bytesBefore: Long,
): PostHogEvent {
    val stripped = LinkedHashMap(properties)
    AI_CONTENT_PROPERTIES.forEach { stripped.remove(it) }
    stripped["\$ai_content_removal_reason"] = "event_too_large"
    stripped["\$ai_event_bytes_before_removal"] = bytesBefore
    return event.copy(properties = stripped).also { it.options = event.options }
}

/**
 * [event] without its AI content, for a resend after capture refused it for its size, or null when it
 * has none to remove or is still over [limit] without it, so the refusal stands.
 */
internal fun PostHogConfig.withoutAiContentWithin(
    event: PostHogEvent,
    limit: Long,
): PostHogEvent? {
    val stripped = withoutAiContent(event) ?: return null
    return stripped.takeIf { serializedSize(it, stopAfter = limit) <= limit }
}

/**
 * Whether [withoutAiContentWithin] returns an event, mostly without serializing the content it removes:
 * the byte count it records takes 1 to 19 digits, so only a size between those widths needs the real one.
 */
internal fun PostHogConfig.fitsWithoutAiContent(
    event: PostHogEvent,
    limit: Long,
): Boolean {
    val properties = event.properties?.takeIf(::hasAiContent) ?: return false

    fun fitsWith(bytesBefore: Long) = serializedSize(withoutAiContent(event, properties, bytesBefore), stopAfter = limit) <= limit
    return when {
        fitsWith(Long.MAX_VALUE) -> true
        !fitsWith(0L) -> false
        else -> withoutAiContentWithin(event, limit) != null
    }
}

/**
 * [event] with its serialized size, or, when that is over [limit], the event without its AI content
 * and the size of that; null when it still doesn't fit. Sizes are counted up to [limit] + 1.
 */
internal fun PostHogConfig.fitAiEvent(
    event: PostHogEvent,
    limit: Long,
): Pair<PostHogEvent, Long>? {
    val bytes = serializedSize(event, stopAfter = limit)
    if (bytes <= limit) return event to bytes
    val stripped = withoutAiContent(event) ?: return null
    val strippedBytes = serializedSize(stripped, stopAfter = limit)
    return if (strippedBytes <= limit) stripped to strippedBytes else null
}
