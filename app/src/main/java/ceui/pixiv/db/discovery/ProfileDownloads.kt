package ceui.pixiv.db.discovery

import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.DownloadMetadata
import com.google.gson.Gson
import timber.log.Timber

internal data class LikedRecord(val illust: Illust, val weight: Float, val timestamp: Long)

/** 输入按下载时间从新到旧排列。每页都计入权重，只解析每件作品的首个可用版本。 */
internal fun collectProfileDownloads(
    downloads: List<DownloadEntity>,
    metadata: DownloadMetadata?,
    gson: Gson,
): MutableMap<Long, LikedRecord> {
    val works = mutableMapOf<Long, LikedRecord>()
    val art = downloads.filterNot { it.fileName.contains(Params.NOVEL_KEY) }
    val engagement = try {
        metadata?.engagementFor(art.mapTo(linkedSetOf()) { it.illustId }).orEmpty()
    } catch (error: Exception) {
        Timber.w(error, "Could not load download engagement for recommendations")
        emptyMap()
    }

    // readPage 按引用去重，批次结束就释放解压的字符串。旧记录没有作品 ID 时仍逐条解码。
    for (page in art.chunked(100)) {
        // A warm page needs no filename map or batch allocation. At the first miss, read
        // the remaining rows together, retaining the per-row fallback for a broken batch.
        var values: Map<String, String?>? = null
        var batchFailed = false
        fun read(index: Int, entity: DownloadEntity): String? {
            if (metadata == null) return entity.illustGson
            values?.let { return it[entity.fileName] }
            if (batchFailed) return metadata.read(entity)
            metadata.readCached(entity)?.let { return it }
            return try {
                val remaining = page.subList(index, page.size).filterNot { it.illustId in works }
                metadata.readPage(remaining).also { values = it }[entity.fileName]
            } catch (error: Exception) {
                Timber.w(error, "Could not batch read download metadata for recommendations")
                batchFailed = true
                metadata.read(entity)
            }
        }
        for ((index, entity) in page.withIndex()) {
            val existing = works[entity.illustId]
            if (existing != null) {
                works[entity.illustId] = existing.copy(weight = existing.weight + 5f)
                continue
            }
            try {
                val raw = read(index, entity)
                val saved = gson.fromJson(raw, Illust::class.java) ?: continue
                if (saved.id <= 0) continue
                val prior = works[saved.id]
                if (prior != null) {
                    works[saved.id] = prior.copy(weight = prior.weight + 5f)
                    continue
                }
                val counts = engagement[saved.id]
                val illust = if (counts == null) {
                    saved
                } else {
                    saved.copy(
                        total_view = counts.views ?: saved.total_view,
                        total_bookmarks = counts.bookmarks ?: saved.total_bookmarks,
                    )
                }
                works[illust.id] = LikedRecord(illust, 5f, entity.downloadTime)
            } catch (error: Exception) {
                Timber.w(error, "Could not parse a downloaded work for recommendations")
            }
        }
    }
    return works
}
