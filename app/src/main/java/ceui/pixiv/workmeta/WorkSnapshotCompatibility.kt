package ceui.pixiv.workmeta

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** This visibility check applies before reusing a snapshot from another consumer. */
internal fun JsonObject.isPublicWorkSnapshot(): Boolean =
    this["visible"]?.takeIf { it.isJsonPrimitive }?.asBoolean == true &&
        (this["restrict"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull() ?: 0) == 0 &&
        this["restriction_attributes"]?.let { it.isJsonArray && it.asJsonArray.size() == 0 } != false

internal fun JsonObject.coversWorkSnapshot(source: JsonObject, localFields: Set<String>): Boolean =
    source.entrySet().all { (name, value) ->
        name in localFields || containsWorkField(this[name], value, localFields)
    }

private fun containsWorkField(candidate: JsonElement?, source: JsonElement, localFields: Set<String>): Boolean =
    when {
        source.isJsonNull -> true
        candidate is JsonObject && source is JsonObject -> candidate.coversWorkSnapshot(source, localFields)
        else -> candidate == source
    }
