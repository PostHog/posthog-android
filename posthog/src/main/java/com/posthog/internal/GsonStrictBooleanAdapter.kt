package com.posthog.internal

import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

/**
 * Reads only a JSON boolean. Any other value, such as `"true"`, `1` or an object, is skipped and
 * read as null instead of being coerced or failing the whole document.
 */
internal class GsonStrictBooleanAdapter : TypeAdapter<Boolean?>() {
    override fun write(
        out: JsonWriter,
        value: Boolean?,
    ) {
        out.value(value)
    }

    override fun read(reader: JsonReader): Boolean? {
        if (reader.peek() == JsonToken.BOOLEAN) {
            return reader.nextBoolean()
        }
        reader.skipValue()
        return null
    }
}
