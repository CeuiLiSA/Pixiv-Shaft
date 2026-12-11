package ceui.pixiv.sync.adapters

import androidx.annotation.Keep
import ceui.lisa.database.ComicReadingStatsDao
import ceui.lisa.database.ComicReadingStatsEntity
import ceui.lisa.database.NovelReadingStatsDao
import ceui.lisa.database.NovelReadingStatsEntity
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import ceui.pixiv.ui.comic.reader.ComicReaderProgressStore
import ceui.pixiv.ui.novel.NO_SCROLL_PERCENT
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class ReadingProgressSyncPayload(
    val kind: String = "",
    val novelId: Long? = null,
    val charIndex: Int? = null,
    val scrollPercent: Int? = null,
    val illustId: Long? = null,
    val pageIndex: Int? = null,
    val totalPages: Int? = null,
    val lastReadTime: Long = 0L,
    val completed: Boolean = false,
)

@Singleton
class ReadingProgressSyncAdapter internal constructor(
    private val novelStatsDaoProvider: () -> NovelReadingStatsDao,
    private val comicStatsDaoProvider: () -> ComicReadingStatsDao,
    private val readNovelMmkvProgress: () -> Map<Long, ReaderProgressStore.Progress>,
    private val applyNovelMmkvProgress: (novelId: Long, charIndex: Int, scrollPercent: Int, lastReadTime: Long) -> Unit,
    private val clearNovelMmkvProgress: (novelId: Long) -> Unit,
    private val readComicMmkvProgress: () -> Map<Long, ComicReaderProgressStore.ComicProgress>,
    private val applyComicMmkvProgress: (illustId: Long, pageIndex: Int, totalPages: Int, lastReadTime: Long) -> Unit,
    private val clearComicMmkvProgress: (illustId: Long) -> Unit,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        novelStatsDao: Lazy<NovelReadingStatsDao>,
        comicStatsDao: Lazy<ComicReadingStatsDao>,
    ) : this(
        novelStatsDaoProvider = { novelStatsDao.get() },
        comicStatsDaoProvider = { comicStatsDao.get() },
        readNovelMmkvProgress = { ReaderProgressStore.allProgress() },
        applyNovelMmkvProgress = { id, charIdx, pct, ts ->
            ReaderProgressStore.applyRemoteProgress(id, charIdx, pct, ts)
        },
        clearNovelMmkvProgress = { ReaderProgressStore.clear(it) },
        readComicMmkvProgress = { ComicReaderProgressStore.allProgress() },
        applyComicMmkvProgress = { id, page, total, ts ->
            ComicReaderProgressStore.applyRemotePage(id, page, total, ts)
        },
        clearComicMmkvProgress = { ComicReaderProgressStore.clear(it) },
    )

    override val collection: String = SyncCollections.READING_PROGRESS

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val out = LinkedHashMap<String, SyncRecord>()

        // Merge MMKV real-time progress with Room stats table (preserving completed flag).
        val novelStatsById = novelStatsDaoProvider().getAll().associateBy { it.novelId }
        val novelMmkvById = readNovelMmkvProgress()
        val allNovelIds = LinkedHashSet<Long>().apply {
            addAll(novelStatsById.keys)
            addAll(novelMmkvById.keys)
        }
        for (novelId in allNovelIds) {
            if (novelId <= 0L) continue
            val stats = novelStatsById[novelId]
            val mmkv = novelMmkvById[novelId]
            val useMmkv = mmkv != null && (stats == null || mmkv.lastReadTime >= stats.lastReadTime)
            val charIndex = (if (useMmkv) mmkv.charIndex else stats?.lastCharIndex ?: 0).coerceAtLeast(0)
            val lastReadTime = maxOf(mmkv?.lastReadTime ?: 0L, stats?.lastReadTime ?: 0L)
            val scrollPercent = mmkv?.scrollPercent ?: NO_SCROLL_PERCENT
            val completed = stats?.completed == true
            if (charIndex == 0 && scrollPercent < 0 && !completed && lastReadTime == 0L) continue

            val key = novelKey(novelId)
            val payload = ReadingProgressSyncPayload(
                kind = KIND_NOVEL,
                novelId = novelId,
                charIndex = charIndex,
                scrollPercent = scrollPercent.takeIf { it >= 0 },
                lastReadTime = lastReadTime,
                completed = completed,
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = lastReadTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        val comicStatsById = comicStatsDaoProvider().getAll().associateBy { it.illustId }
        val comicMmkvById = readComicMmkvProgress()
        val allComicIds = LinkedHashSet<Long>().apply {
            addAll(comicStatsById.keys)
            addAll(comicMmkvById.keys)
        }
        for (illustId in allComicIds) {
            if (illustId <= 0L) continue
            val stats = comicStatsById[illustId]
            val mmkv = comicMmkvById[illustId]
            val useMmkv = mmkv != null && (stats == null || mmkv.lastReadTime >= stats.lastReadTime)
            val pageIndex = (if (useMmkv) mmkv.pageIndex else stats?.lastPageIndex ?: 0).coerceAtLeast(0)
            val totalPages = maxOf(mmkv?.totalPages ?: 0, stats?.totalPageCount ?: 0)
            val lastReadTime = maxOf(mmkv?.lastReadTime ?: 0L, stats?.lastReadTime ?: 0L)
            val completed = stats?.completed == 1
            if (pageIndex == 0 && !completed && lastReadTime == 0L) continue

            val key = comicKey(illustId)
            val payload = ReadingProgressSyncPayload(
                kind = KIND_COMIC,
                illustId = illustId,
                pageIndex = pageIndex,
                totalPages = totalPages.takeIf { it > 0 },
                lastReadTime = lastReadTime,
                completed = completed,
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = lastReadTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        return out.values.toList()
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val novelStatsDao = novelStatsDaoProvider()
        val comicStatsDao = comicStatsDaoProvider()

        for (record in records) {
            val key = record.entityKey
            if (record.deleted) {
                if (key.startsWith(PREFIX_NOVEL)) {
                    key.removePrefix(PREFIX_NOVEL).toLongOrNull()?.let { clearNovelMmkvProgress(it) }
                } else if (key.startsWith(PREFIX_COMIC)) {
                    key.removePrefix(PREFIX_COMIC).toLongOrNull()?.let { clearComicMmkvProgress(it) }
                }
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, ReadingProgressSyncPayload::class.java)
                ?: continue
            when (payload.kind) {
                KIND_NOVEL -> {
                    val novelId = payload.novelId ?: key.removePrefix(PREFIX_NOVEL).toLongOrNull() ?: continue
                    if (novelId <= 0L) continue
                    val remoteTime = payload.lastReadTime.takeIf { it > 0L } ?: record.updatedAt
                    val remoteChar = (payload.charIndex ?: 0).coerceAtLeast(0)
                    val remoteScroll = payload.scrollPercent ?: NO_SCROLL_PERCENT

                    applyNovelMmkvProgress(novelId, remoteChar, remoteScroll, remoteTime)

                    val existing = novelStatsDao.get(novelId)
                    val mergedCompleted = (existing?.completed == true) || payload.completed
                    val remoteNewer = existing == null || remoteTime >= existing.lastReadTime
                    if (existing == null) {
                        novelStatsDao.upsert(
                            NovelReadingStatsEntity(
                                novelId = novelId,
                                lastCharIndex = remoteChar,
                                lastReadTime = remoteTime,
                                firstReadTime = remoteTime,
                                completed = mergedCompleted,
                            ),
                        )
                    } else if (remoteNewer || mergedCompleted != existing.completed) {
                        novelStatsDao.upsert(
                            existing.copy(
                                lastCharIndex = if (remoteNewer) remoteChar else existing.lastCharIndex,
                                lastReadTime = maxOf(existing.lastReadTime, remoteTime),
                                completed = mergedCompleted,
                            ),
                        )
                    }
                }
                KIND_COMIC -> {
                    val illustId = payload.illustId ?: key.removePrefix(PREFIX_COMIC).toLongOrNull() ?: continue
                    if (illustId <= 0L) continue
                    val remoteTime = payload.lastReadTime.takeIf { it > 0L } ?: record.updatedAt
                    val remotePage = (payload.pageIndex ?: 0).coerceAtLeast(0)
                    val remoteTotal = (payload.totalPages ?: 0).coerceAtLeast(0)

                    applyComicMmkvProgress(illustId, remotePage, remoteTotal, remoteTime)

                    val existing = comicStatsDao.getByIllust(illustId)
                    val mergedCompleted = (existing?.completed == 1) || payload.completed
                    val remoteNewer = existing == null || remoteTime >= existing.lastReadTime
                    if (existing == null) {
                        comicStatsDao.upsert(
                            ComicReadingStatsEntity().apply {
                                this.illustId = illustId
                                this.lastPageIndex = remotePage
                                this.totalPageCount = remoteTotal
                                this.lastReadTime = remoteTime
                                this.firstReadTime = remoteTime
                                this.completed = if (mergedCompleted) 1 else 0
                            },
                        )
                    } else if (remoteNewer || (mergedCompleted && existing.completed != 1)) {
                        if (remoteNewer) {
                            existing.lastPageIndex = remotePage
                            if (remoteTotal > 0) existing.totalPageCount = remoteTotal
                            existing.lastReadTime = remoteTime
                        }
                        if (mergedCompleted) existing.completed = 1
                        comicStatsDao.upsert(existing)
                    }
                }
            }
        }
    }

    override suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    ) {
        // Reading progress reset only merges active remote records without wiping local cumulative stats.
        val upserts = activeRemote.filter { it.entityKey !in preservedOutboxKeys }
        applyRemote(upserts)
    }

    companion object {
        private const val KIND_NOVEL = "novel"
        private const val KIND_COMIC = "comic"
        private const val PREFIX_NOVEL = "novel:"
        private const val PREFIX_COMIC = "comic:"

        fun novelKey(novelId: Long): String = "$PREFIX_NOVEL$novelId"

        fun comicKey(illustId: Long): String = "$PREFIX_COMIC$illustId"
    }
}
