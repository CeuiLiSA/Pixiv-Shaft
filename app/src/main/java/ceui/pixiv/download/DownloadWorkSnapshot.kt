package ceui.pixiv.download

import android.util.LruCache
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.model.DownloadRecordSlim
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.isShareableWorkSnapshot
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Compare the data the download model keeps, including the actual ordered export URLs. */
internal class DownloadWorkSnapshot {
    private val gson = Gson()

    data class Fields(val record: JsonObject, val originalUrls: List<String>, val animationFallback: String?)

    private data class Input(val work: WorkMetadataKey, val raw: String)
    private val cache = object : LruCache<Input, Fields>(1024 * 1024) {
        override fun sizeOf(key: Input, value: Fields): Int = key.raw.length * 4 + 128
    }

    fun fields(key: WorkMetadataKey, raw: String, parsed: JsonObject? = null): Fields? {
        val input = Input(key, raw)
        cache.get(input)?.let { return it }
        return runCatching { project(key, parsed ?: JsonParser.parseString(raw).asJsonObject) }.getOrNull()
            ?.also { cache.put(input, it) }
    }

    private fun project(key: WorkMetadataKey, raw: JsonObject): Fields? {
        if (!raw.isShareableWorkSnapshot()) return null
        var animationFallback: String? = null
        val (model, urls) = when (key.kind) {
            WorkMetadataKey.Kind.ILLUST -> {
                val illust = gson.fromJson(raw, Illust::class.java)
                if (illust.id != key.id || illust.title.isNullOrBlank()) return null
                if (illust.isGif() && illust.visible != true) animationFallback = illust.image_urls?.findMaxSizeUrl()
                DownloadRecordSlim.toSlim(illust) to DownloadRecordSlim.resolveOriginalUrls(illust)
            }
            WorkMetadataKey.Kind.NOVEL -> {
                val novel = gson.fromJson(raw, Novel::class.java)
                if (novel.id != key.id || novel.title.isNullOrBlank()) return null
                DownloadRecordSlim.toSlim(novel) to emptyList()
            }
        }
        val record = gson.toJsonTree(model).asJsonObject
        record.remove("total_view")
        record.remove("total_bookmarks")
        return Fields(record, urls, animationFallback)
    }
}
