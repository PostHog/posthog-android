package com.posthog.internal

import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.lang.reflect.Type

/**
 * Reads a flag's `holdout` leniently: anything but an object with an integral numeric `id` and a numeric
 * `exclusion_percentage` is no holdout, so a malformed holdout doesn't fail the whole definitions response.
 */
internal class GsonFlagHoldoutDeserializer : JsonDeserializer<FlagHoldout> {
    override fun deserialize(
        json: JsonElement,
        typeOfT: Type,
        context: JsonDeserializationContext,
    ): FlagHoldout? {
        val holdout = json as? JsonObject ?: return null
        val id = holdout.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } ?: return null
        // The flags service reads the id as an i64. An integral decimal such as 727.0, which a cache that
        // decodes numbers as doubles writes back, is still that id; a fractional or out-of-range one is no id.
        val idValue = runCatching { id.asBigDecimal.longValueExact() }.getOrNull() ?: return null
        val percentage = holdout.get("exclusion_percentage")
        if (percentage == null || !percentage.isJsonPrimitive || !percentage.asJsonPrimitive.isNumber) {
            return null
        }
        val percentageValue = percentage.asDouble.takeIf { it.isFinite() } ?: return null
        return FlagHoldout(idValue, percentageValue)
    }
}
