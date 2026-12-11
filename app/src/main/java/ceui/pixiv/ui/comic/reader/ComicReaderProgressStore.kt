package ceui.pixiv.ui.comic.reader

import com.tencent.mmkv.MMKV

/** 每个 illust 的阅读进度（最后一次的页面索引 + 时间戳）。 */
object ComicReaderProgressStore {

    private const val MMKV_ID = "comic_reader_v3_progress"
    private val store: MMKV by lazy { MMKV.mmkvWithID(MMKV_ID) }

    fun savePage(illustId: Long, pageIndex: Int, totalPages: Int) {
        store.encode("page_$illustId", pageIndex)
        store.encode("total_$illustId", totalPages)
        store.encode("time_$illustId", System.currentTimeMillis())
    }

    fun lastPage(illustId: Long): Int = store.decodeInt("page_$illustId", 0)

    fun lastReadTime(illustId: Long): Long = store.decodeLong("time_$illustId", 0L)

    fun clear(illustId: Long) {
        store.removeValueForKey("page_$illustId")
        store.removeValueForKey("total_$illustId")
        store.removeValueForKey("time_$illustId")
    }

    data class ComicProgress(
        val illustId: Long,
        val pageIndex: Int,
        val totalPages: Int,
        val lastReadTime: Long,
    )

    fun allProgress(): Map<Long, ComicProgress> {
        val mmkv = store
        val keys = mmkv.allKeys() ?: return emptyMap()
        val ids = HashSet<Long>()
        for (key in keys) {
            val id = when {
                key.startsWith("page_") -> key.substring(5).toLongOrNull()
                key.startsWith("total_") -> key.substring(6).toLongOrNull()
                key.startsWith("time_") -> key.substring(5).toLongOrNull()
                else -> null
            }
            if (id != null && id > 0L) ids.add(id)
        }
        val result = HashMap<Long, ComicProgress>(ids.size * 2)
        for (id in ids) {
            val page = mmkv.decodeInt("page_$id", 0)
            val total = mmkv.decodeInt("total_$id", 0)
            val time = mmkv.decodeLong("time_$id", 0L)
            if (page > 0 || total > 0 || time > 0L) {
                result[id] = ComicProgress(id, page, total, time)
            }
        }
        return result
    }

    fun applyRemotePage(
        illustId: Long,
        pageIndex: Int,
        totalPages: Int,
        lastReadTime: Long,
    ): Boolean {
        if (illustId <= 0L) return false
        val currentTime = store.decodeLong("time_$illustId", 0L)
        if (currentTime > lastReadTime) return false
        store.encode("page_$illustId", pageIndex.coerceAtLeast(0))
        if (totalPages > 0) store.encode("total_$illustId", totalPages)
        store.encode("time_$illustId", lastReadTime)
        return true
    }
}
