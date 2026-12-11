package ceui.pixiv.sync

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * 跨端同步载荷专用 JSON 序列化与规范化工具：
 * 递归按字母序重排 JsonObject 键、剔除 null 字段，输出紧凑 JSON，
 * 确保 Android（Gson）与 iOS（Swift JSONEncoder）对同一语义对象产出完全一致的哈希，
 * 避免键序差异触发乒乓上推。
 */
object CloudSyncJson {
    val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun toCanonicalJson(value: Any): String {
        val tree = gson.toJsonTree(value)
        return gson.toJson(sortElement(tree))
    }

    fun canonicalize(rawJson: String?): String? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching {
            val parsed = JsonParser.parseString(rawJson)
            gson.toJson(sortElement(parsed))
        }.getOrElse { rawJson }
    }

    fun <T> fromJsonOrNull(rawJson: String?, clazz: Class<T>): T? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching { gson.fromJson(rawJson, clazz) }.getOrNull()
    }

    fun parseObjectOrNull(rawJson: String?): JsonObject? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching {
            val element = JsonParser.parseString(rawJson)
            if (element.isJsonObject) element.asJsonObject else null
        }.getOrNull()
    }

    fun toJsonElementOrNull(rawJson: String?): JsonElement? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching { JsonParser.parseString(rawJson) }.getOrNull()
    }

    private fun sortElement(element: JsonElement): JsonElement = when {
        element.isJsonObject -> {
            val sorted = JsonObject()
            val obj = element.asJsonObject
            for (key in obj.keySet().sorted()) {
                val child = obj.get(key)
                if (child != null && !child.isJsonNull) {
                    sorted.add(key, sortElement(child))
                }
            }
            sorted
        }
        element.isJsonArray -> {
            val out = JsonArray()
            for (child in element.asJsonArray) {
                out.add(sortElement(child))
            }
            out
        }
        element.isJsonPrimitive -> {
            val prim = element.asJsonPrimitive
            if (prim.isNumber) {
                // Keep numeric representation consistent across parsers.
                JsonPrimitive(prim.asNumber)
            } else {
                prim
            }
        }
        else -> element
    }
}
