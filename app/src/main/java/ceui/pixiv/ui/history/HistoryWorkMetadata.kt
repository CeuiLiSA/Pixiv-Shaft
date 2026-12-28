package ceui.pixiv.ui.history

import ceui.pixiv.db.HistoryUploadPayload
import ceui.pixiv.db.cleanHistoryUploadPayload
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import kotlin.math.abs

internal object HistoryWorkMetadata {
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
    private const val HEX = "0123456789abcdef"
    private val targetTypes = setOf("illust", "manga", "novel", "user")

    fun snapshot(targetType: String?, targetId: Long?, rawPayload: String?): String? {
        if (targetType !in targetTypes || targetId == null || targetId !in 1..MAX_SAFE_INTEGER) return null
        val clean = cleanHistoryUploadPayload(rawPayload, omitViewerState = true) as? HistoryUploadPayload.Cleaned
        val json = clean?.json ?: return null
        val work = JsonParser.parseString(json).asJsonObject
        // The work-pack route prefers payload.id when choosing the record to seed.
        val id = work["id"]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
        return json.takeIf { id == targetId }
    }

    fun hint(targetType: String, work: JsonObject): HistoryWorkMetaHint? {
        val restrict = work.nonnegativeInteger("x_restrict", 0)
        val ai = if (targetType == "illust" || targetType == "manga") work.nonnegativeInteger("illust_ai_type", 0) else 0L
        val pages = work.nonnegativeInteger("page_count", 1)?.let { if (it == 0L) 1 else it }
        val author = authorId(work)
        val digest = if (restrict != null && ai != null && pages != null && author != null) {
            val title = work["title"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
            val canonical = buildString {
                append('[')
                appendJsString(title)
                append(",$author,$restrict,$ai,$pages]")
            }
            val bytes = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            buildString(8) {
                for (index in 0 until 4) {
                    val byte = bytes[index].toInt() and 0xff
                    append(HEX[byte shr 4])
                    append(HEX[byte and 0xf])
                }
            }
        } else {
            null
        }
        return if (restrict == null && digest == null) null else HistoryWorkMetaHint(restrict, digest)
    }

    private fun JsonObject.nonnegativeInteger(key: String, default: Long): Long? {
        val value = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble ?: return default
        if (!value.isFinite() || value < 0 || value % 1.0 != 0.0) return default
        // Hints are optional for imported data with a number outside JS's exact integer range.
        return value.takeIf { it <= MAX_SAFE_INTEGER }?.toLong()
    }

    private fun authorId(work: JsonObject): Long? {
        val id = work["user"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("id") ?: return 0
        if (id.isJsonNull) return 0
        if (!id.isJsonPrimitive) return null
        val value = id.asJsonPrimitive
        val number = when {
            value.isBoolean -> return if (value.asBoolean) 1 else 0
            value.isNumber -> value.asDouble
            else -> {
                val text = value.asString.trim { it.isWhitespace() || it == '\uFEFF' }
                if (text.isEmpty()) return 0
                when {
                    text.startsWith("0x", ignoreCase = true) -> text.substring(2).toLongOrNull(16)?.toDouble()
                    text.startsWith("0b", ignoreCase = true) -> text.substring(2).toLongOrNull(2)?.toDouble()
                    text.startsWith("0o", ignoreCase = true) -> text.substring(2).toLongOrNull(8)?.toDouble()
                    else -> text.toDoubleOrNull()
                } ?: return 0
            }
        }
        return if (number.isFinite() && abs(number) <= MAX_SAFE_INTEGER && number % 1.0 == 0.0) number.toLong() else 0
    }

    private fun StringBuilder.appendJsString(value: String) {
        append('"')
        for (char in value) {
            when (char) {
                '"', '\\' -> append('\\').append(char)
                '\b' -> append("\\b")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\u000C' -> append("\\f")
                '\r' -> append("\\r")
                in '\u0000'..'\u001F' -> append("\\u00").append(HEX[char.code shr 4]).append(HEX[char.code and 0xf])
                else -> append(char)
            }
        }
        append('"')
    }
}
