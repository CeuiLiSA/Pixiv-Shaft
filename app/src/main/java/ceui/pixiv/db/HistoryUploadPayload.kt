package ceui.pixiv.db

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

internal const val HISTORY_INVALID_PAYLOAD_KEY = "invalid_payload_key"

internal sealed interface HistoryUploadPayload {
    data class Cleaned(val json: String?) : HistoryUploadPayload
    data class Rejected(val error: String) : HistoryUploadPayload
}

private val historyViewerStateKeys = setOf("is_bookmarked", "is_followed", "is_muted")

internal fun extractHistoryViewerState(payload: JsonObject?): JsonObject? {
    if (payload == null) return null
    val out = JsonObject()
    for (key in historyViewerStateKeys) {
        payload.get(key)?.takeIf { it.isJsonPrimitive }?.let { out.add(key, it) }
    }
    payload.get("user")?.takeIf { it.isJsonObject }?.asJsonObject?.let { user ->
        val userState = JsonObject()
        for (key in historyViewerStateKeys) {
            user.get(key)?.takeIf { it.isJsonPrimitive }?.let { userState.add(key, it) }
        }
        if (userState.size() > 0) out.add("user", userState)
    }
    return out.takeIf { it.size() > 0 }
}

internal fun cleanHistoryUploadPayload(raw: String?, omitViewerState: Boolean = false): HistoryUploadPayload {
    if (raw == null) return HistoryUploadPayload.Cleaned(null)
    val snapshot = try {
        JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: JsonParseException) {
        null
    } ?: return HistoryUploadPayload.Cleaned(null)

    if (!sanitizeUploadSnapshot(snapshot, omitViewerState)) {
        return HistoryUploadPayload.Rejected(HISTORY_INVALID_PAYLOAD_KEY)
    }
    return try {
        HistoryUploadPayload.Cleaned(snapshot.toString())
    } catch (_: StackOverflowError) {
        HistoryUploadPayload.Rejected("payload_too_complex")
    }
}

private fun sanitizeUploadSnapshot(snapshot: JsonObject, omitViewerState: Boolean): Boolean {
    val pending = ArrayDeque<JsonElement>()
    pending.addLast(snapshot)

    fun sanitizeValue(value: JsonElement): JsonElement = when (value) {
        is JsonObject, is JsonArray -> value.also { pending.addLast(it) }
        is JsonPrimitive -> if (value.isString) JsonPrimitive(sanitizeHistoryText(value.asString)) else value
        else -> value
    }

    while (pending.isNotEmpty()) {
        when (val node = pending.removeLast()) {
            is JsonObject -> {
                val clean = LinkedHashMap<String, JsonElement>(node.size())
                for ((key, value) in node.entrySet()) {
                    val cleanKey = sanitizeHistoryText(key)
                    if (omitViewerState && cleanKey in historyViewerStateKeys) continue
                    if (cleanKey in clean) return false
                    clean[cleanKey] = sanitizeValue(value)
                }
                node.asMap().apply {
                    clear()
                    putAll(clean)
                }
            }
            is JsonArray -> for (index in 0 until node.size()) {
                node.set(index, sanitizeValue(node[index]))
            }
        }
    }
    return true
}

private fun sanitizeHistoryText(text: String): String {
    val withoutNul = text.replace("\u0000", "")
    if (withoutNul.none { it.isSurrogate() }) return withoutNul

    return buildString(withoutNul.length) {
        for ((index, char) in withoutNul.withIndex()) {
            val unpaired = when {
                char.isHighSurrogate() -> withoutNul.getOrNull(index + 1)?.isLowSurrogate() != true
                char.isLowSurrogate() -> withoutNul.getOrNull(index - 1)?.isHighSurrogate() != true
                else -> false
            }
            append(if (unpaired) '\uFFFD' else char)
        }
    }
}
