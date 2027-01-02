package ceui.pixiv.workmeta

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Older snapshots may omit visibility. An explicit restriction always prevents reuse. */
internal fun JsonObject.isShareableWorkSnapshot(): Boolean =
    this["visible"]?.takeUnless { it.isJsonNull }?.let { it.isJsonPrimitive && it.asBoolean } != false &&
        this["restrict"]?.takeUnless { it.isJsonNull }?.let { it.isJsonPrimitive && it.asString.toIntOrNull() == 0 } != false &&
        this["restriction_attributes"]?.let { it.isJsonNull || (it.isJsonArray && it.asJsonArray.size() == 0) } != false &&
        this["is_mypixiv_only"]?.takeIf { it.isJsonPrimitive }?.asBoolean != true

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
