package com.posthog.internal

import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonSyntaxException
import java.lang.reflect.Type

/**
 * Reads the `flags` of a `/flags` response.
 *
 * A `/flags?v=4` record has one typed `value` (boolean, string, number, object or null) in place of
 * `enabled` and `variant`. It is rendered into those legacy fields and the payload, so getters and
 * events read the same from both. A record without `value` comes from a server that does not send
 * `/flags?v=4` records and is read as before, whatever rule metadata it carries.
 *
 * Unknown fields are ignored. A known field with the wrong JSON type makes only its own record
 * unreadable (see [FeatureFlag.isUnreadable]), never its siblings.
 */
internal class GsonFeatureFlagsDeserializer : JsonDeserializer<Map<String, FeatureFlag>> {
    override fun deserialize(
        json: JsonElement,
        typeOfT: Type,
        context: JsonDeserializationContext,
    ): Map<String, FeatureFlag> {
        if (!json.isJsonObject) {
            throw JsonSyntaxException("Expected the flags to be an object")
        }
        // The map key is the flag key; a different `key` in the record is ignored.
        return json.asJsonObject.entrySet().associate { (key, record) -> key to readFlag(key, record, context) }
    }

    private fun readFlag(
        key: String,
        json: JsonElement,
        context: JsonDeserializationContext,
    ): FeatureFlag {
        // A record that is not an object says nothing about what the server supports.
        val typed = !json.isJsonObject || json.asJsonObject.has("value")
        val (legacy, record) =
            try {
                if (!json.isJsonObject) throw UnreadableFieldException("record")
                if (typed) readTypedRecord(json.asJsonObject) else readOlderRecord(json.asJsonObject) to null
            } catch (e: UnreadableFieldException) {
                unreadableRecord(e.field)
            } catch (e: StackOverflowError) {
                // the value is nested too deeply to encode as a payload
                unreadableRecord("value")
            }
        legacy.addProperty("key", key)
        // Gson's reflection leaves absent metadata null, which FeatureFlag's constructor does not allow.
        val flag = context.deserialize<FeatureFlag>(legacy, FeatureFlag::class.java)
        flag.record = record
        flag.hasTypedValue = typed
        return flag
    }

    private fun unreadableRecord(field: String): Pair<JsonObject, FeatureFlagRecord?> =
        JsonObject().apply { addProperty("enabled", false) } to FeatureFlagRecord(unreadableField = field)

    private fun readTypedRecord(json: JsonObject): Pair<JsonObject, FeatureFlagRecord?> {
        val value = json.get("value")
        val valueType =
            when {
                value.isJsonNull -> "null"
                value.isJsonObject -> "object"
                value.isBoolean() -> "boolean"
                value.isString() -> "string"
                value.isNumber() && value.asDouble.isFinite() -> "number"
                else -> throw UnreadableFieldException("value")
            }
        val legacy = readSharedFields(json)
        val metadata = json.readObject("metadata")
        val configVersion = metadata?.readInt("metadata.config_version")
        val ruleType = metadata?.readString("metadata.rule_type")
        val ruleId = metadata?.readString("metadata.rule_id")
        val variantKey = metadata?.readString("metadata.variant_key")
        val forcedVariant = metadata?.readBoolean("metadata.forced_variant")
        // checked like every known field, but not kept
        metadata?.readInt("metadata.experiment_id")

        val failed = legacy.get("failed")?.asBoolean == true
        if (failed) {
            // A failed record has no value and no payload, whatever it carries.
            legacy.addProperty("enabled", false)
            legacy.getAsJsonObject("metadata")?.remove("payload")
        } else {
            when (valueType) {
                "null" -> legacy.addProperty("enabled", false)
                "boolean" -> legacy.add("enabled", value)
                "string" -> {
                    legacy.addProperty("enabled", true)
                    legacy.add("variant", value)
                }
                else -> {
                    // The value is its own payload; a payload sent with it is ignored.
                    legacy.addProperty("enabled", true)
                    val legacyMetadata = legacy.getAsJsonObject("metadata") ?: JsonObject().also { legacy.add("metadata", it) }
                    legacyMetadata.addProperty("payload", value.toString())
                }
            }
        }
        if (configVersion == 1) return legacy to null
        return legacy to
            FeatureFlagRecord(
                valueType = if (failed) "null" else valueType,
                configVersion = configVersion,
                ruleType = ruleType,
                ruleId = ruleId,
                variantKey = variantKey,
                forcedVariant = forcedVariant,
            )
    }

    private fun readOlderRecord(json: JsonObject): JsonObject {
        val legacy = readSharedFields(json)
        json.readBoolean("enabled")?.let { legacy.addProperty("enabled", it) }
        json.readString("variant")?.let { legacy.addProperty("variant", it) }
        return legacy
    }

    /** The fields both records have, copied one by one so that nothing else on the wire reaches the model. */
    private fun readSharedFields(json: JsonObject): JsonObject {
        val legacy = JsonObject()
        json.readString("key")
        json.readBoolean("failed")?.let { legacy.addProperty("failed", it) }
        json.readObject("reason")?.let { reason ->
            legacy.add(
                "reason",
                JsonObject().apply {
                    addProperty("code", reason.readString("reason.code"))
                    addProperty("description", reason.readString("reason.description"))
                    addProperty("condition_index", reason.readInt("reason.condition_index"))
                },
            )
        }
        json.readObject("metadata")?.let { metadata ->
            metadata.readString("metadata.description")
            legacy.add(
                "metadata",
                JsonObject().apply {
                    metadata.readInt("metadata.id")?.let { addProperty("id", it) }
                    metadata.readInt("metadata.version")?.let { addProperty("version", it) }
                    addProperty("has_experiment", metadata.readBoolean("metadata.has_experiment"))
                    addProperty("payload", metadata.known("payload")?.let { if (it.isString()) it.asString else it.toString() })
                },
            )
        }
        return legacy
    }

    private class UnreadableFieldException(val field: String) : Exception(field)

    // Reads the last field of the path from this object. An absent or null field reads as null.
    private fun JsonObject.known(path: String): JsonElement? = get(path.substringAfterLast('.'))?.takeUnless { it.isJsonNull }

    private fun JsonObject.readObject(path: String): JsonObject? =
        known(path)?.let { if (it.isJsonObject) it.asJsonObject else throw UnreadableFieldException(path) }

    private fun JsonObject.readString(path: String): String? =
        known(path)?.let { if (it.isString()) it.asString else throw UnreadableFieldException(path) }

    private fun JsonObject.readBoolean(path: String): Boolean? =
        known(path)?.let { if (it.isBoolean()) it.asBoolean else throw UnreadableFieldException(path) }

    // JSON has one number type, so an integral number such as 2.0 is an integer.
    private fun JsonObject.readInt(path: String): Int? =
        known(path)?.let {
            val number = if (it.isNumber()) it.asDouble else Double.NaN
            if (number == number.toInt().toDouble()) number.toInt() else throw UnreadableFieldException(path)
        }

    private fun JsonElement.isString(): Boolean = isJsonPrimitive && asJsonPrimitive.isString

    private fun JsonElement.isBoolean(): Boolean = isJsonPrimitive && asJsonPrimitive.isBoolean

    private fun JsonElement.isNumber(): Boolean = isJsonPrimitive && asJsonPrimitive.isNumber
}
