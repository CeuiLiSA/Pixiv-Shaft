package ceui.pixiv.plaza

import android.content.Context
import ceui.lisa.R

/**
 * Shared topic catalog & normalization matching `pixshaft-api/src/plaza.js`.
 */
object PlazaTopics {
    val presets: List<String> = listOf(
        "art_share",
        "acgn",
        "creation",
        "novel_chat",
        "shaft_tips",
    )

    fun normalize(raw: String?): String {
        val collapsed = (raw ?: "").trim().replace(Regex("^#+"), "").replace(Regex("\\s+"), " ").trim()
        if (collapsed.isEmpty()) return ""
        val end = collapsed.offsetByCodePoints(0, minOf(24, collapsed.codePointCount(0, collapsed.length)))
        return collapsed.substring(0, end).trim()
    }

    fun label(context: Context, topic: String): String = when (topic) {
        "art_share" -> context.getString(R.string.plaza_topic_art_share)
        "acgn" -> context.getString(R.string.plaza_topic_acgn)
        "creation" -> context.getString(R.string.plaza_topic_creation)
        "novel_chat" -> context.getString(R.string.plaza_topic_novel_chat)
        "shaft_tips" -> context.getString(R.string.plaza_topic_shaft_tips)
        else -> topic
    }

    fun pillText(context: Context, topic: String): String {
        val text = label(context, normalize(topic))
        return if (text.isEmpty()) "" else "# $text"
    }
}
