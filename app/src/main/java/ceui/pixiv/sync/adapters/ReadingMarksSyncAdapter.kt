package ceui.pixiv.sync.adapters

import androidx.annotation.Keep
import ceui.lisa.database.ComicBookmarkDao
import ceui.lisa.database.ComicBookmarkEntity
import ceui.lisa.database.NovelAnnotationDao
import ceui.lisa.database.NovelAnnotationEntity
import ceui.lisa.database.NovelBookmarkDao
import ceui.lisa.database.NovelBookmarkEntity
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class ReadingMarkSyncPayload(
    val kind: String = "",
    val novelId: Long? = null,
    val illustId: Long? = null,
    val charIndex: Int? = null,
    val charStart: Int? = null,
    val charEnd: Int? = null,
    val pageIndex: Int? = null,
    val totalPages: Int? = null,
    val preview: String? = null,
    val previewUrl: String? = null,
    val excerpt: String? = null,
    val note: String? = null,
    val color: Int? = null,
    val createdTime: Long? = null,
    val updatedTime: Long? = null,
)

@Singleton
class ReadingMarksSyncAdapter internal constructor(
    private val novelBookmarkDaoProvider: () -> NovelBookmarkDao,
    private val novelAnnotationDaoProvider: () -> NovelAnnotationDao,
    private val comicBookmarkDaoProvider: () -> ComicBookmarkDao,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        novelBookmarkDao: Lazy<NovelBookmarkDao>,
        novelAnnotationDao: Lazy<NovelAnnotationDao>,
        comicBookmarkDao: Lazy<ComicBookmarkDao>,
    ) : this(
        novelBookmarkDaoProvider = { novelBookmarkDao.get() },
        novelAnnotationDaoProvider = { novelAnnotationDao.get() },
        comicBookmarkDaoProvider = { comicBookmarkDao.get() },
    )

    override val collection: String = SyncCollections.READING_MARKS

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val out = LinkedHashMap<String, SyncRecord>()

        for (bm in novelBookmarkDaoProvider().getAll()) {
            if (bm.novelId <= 0L) continue
            val key = novelBookmarkKey(bm.novelId, bm.charIndex)
            val payload = ReadingMarkSyncPayload(
                kind = KIND_NOVEL_BOOKMARK,
                novelId = bm.novelId,
                charIndex = bm.charIndex,
                preview = bm.preview,
                note = bm.note.takeIf { it.isNotEmpty() },
                createdTime = bm.createdTime,
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = bm.createdTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        for (ann in novelAnnotationDaoProvider().getAll()) {
            if (ann.novelId <= 0L) continue
            val isHighlight = ann.kind == NovelAnnotationEntity.KIND_HIGHLIGHT
            val key = if (isHighlight) {
                novelHighlightKey(ann.novelId, ann.charStart, ann.charEnd)
            } else {
                novelNoteKey(ann.novelId, ann.charStart, ann.charEnd, ann.createdTime)
            }
            val payload = ReadingMarkSyncPayload(
                kind = if (isHighlight) KIND_NOVEL_HIGHLIGHT else KIND_NOVEL_NOTE,
                novelId = ann.novelId,
                charStart = ann.charStart,
                charEnd = ann.charEnd,
                excerpt = ann.excerpt,
                note = ann.note.takeIf { it.isNotEmpty() },
                color = ann.color,
                createdTime = ann.createdTime,
                updatedTime = ann.updatedTime,
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = maxOf(ann.createdTime, ann.updatedTime),
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        for (cbm in comicBookmarkDaoProvider().getAll()) {
            if (cbm.illustId <= 0L) continue
            val key = comicBookmarkKey(cbm.illustId, cbm.pageIndex)
            val payload = ReadingMarkSyncPayload(
                kind = KIND_COMIC_BOOKMARK,
                illustId = cbm.illustId,
                pageIndex = cbm.pageIndex,
                totalPages = cbm.totalPages.takeIf { it > 0 },
                previewUrl = cbm.previewUrl.takeIf { it.isNotEmpty() },
                note = cbm.note.takeIf { it.isNotEmpty() },
                createdTime = cbm.createdTime,
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = cbm.createdTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        return out.values.toList()
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val novelBmDao = novelBookmarkDaoProvider()
        val novelAnnDao = novelAnnotationDaoProvider()
        val comicBmDao = comicBookmarkDaoProvider()
        var comicBookmarksByKey: MutableMap<Pair<Long, Int>, ComicBookmarkEntity>? = null

        for (record in records) {
            val key = record.entityKey
            if (record.deleted) {
                deleteByKey(key, novelBmDao, novelAnnDao, comicBmDao, comicBookmarksByKey)
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, ReadingMarkSyncPayload::class.java)
                ?: continue
            when (payload.kind) {
                KIND_NOVEL_BOOKMARK -> {
                    val novelId = payload.novelId ?: continue
                    val charIndex = payload.charIndex ?: continue
                    if (novelId <= 0L) continue
                    val existing = novelBmDao.getForNovel(novelId).firstOrNull { it.charIndex == charIndex }
                    val entity = NovelBookmarkEntity(
                        bookmarkId = existing?.bookmarkId ?: 0L,
                        novelId = novelId,
                        charIndex = charIndex,
                        pageIndex = existing?.pageIndex ?: 0,
                        preview = payload.preview.orEmpty(),
                        note = payload.note.orEmpty(),
                        createdTime = payload.createdTime ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    )
                    if (existing != null) novelBmDao.update(entity) else novelBmDao.insert(entity)
                }
                KIND_NOVEL_HIGHLIGHT -> {
                    val novelId = payload.novelId ?: continue
                    val start = payload.charStart ?: continue
                    val end = payload.charEnd ?: continue
                    if (novelId <= 0L || end < start) continue
                    val existing = novelAnnDao.findExactRange(
                        novelId = novelId,
                        charStart = start,
                        charEnd = end,
                        kind = NovelAnnotationEntity.KIND_HIGHLIGHT,
                    )
                    val entity = NovelAnnotationEntity(
                        annotationId = existing?.annotationId ?: 0L,
                        novelId = novelId,
                        charStart = start,
                        charEnd = end,
                        excerpt = payload.excerpt.orEmpty(),
                        note = "",
                        color = payload.color ?: existing?.color ?: 0,
                        kind = NovelAnnotationEntity.KIND_HIGHLIGHT,
                        createdTime = payload.createdTime ?: existing?.createdTime ?: record.updatedAt,
                        updatedTime = payload.updatedTime ?: record.updatedAt,
                    )
                    if (existing != null) novelAnnDao.update(entity) else novelAnnDao.insert(entity)
                }
                KIND_NOVEL_NOTE -> {
                    val novelId = payload.novelId ?: continue
                    val start = payload.charStart ?: continue
                    val end = payload.charEnd ?: continue
                    val created = payload.createdTime ?: continue
                    if (novelId <= 0L || end < start) continue
                    val existing = novelAnnDao.getForNovel(novelId).firstOrNull {
                        it.kind == NovelAnnotationEntity.KIND_NOTE &&
                            it.charStart == start &&
                            it.charEnd == end &&
                            it.createdTime == created
                    }
                    val entity = NovelAnnotationEntity(
                        annotationId = existing?.annotationId ?: 0L,
                        novelId = novelId,
                        charStart = start,
                        charEnd = end,
                        excerpt = payload.excerpt.orEmpty(),
                        note = payload.note.orEmpty(),
                        color = payload.color ?: existing?.color ?: 0,
                        kind = NovelAnnotationEntity.KIND_NOTE,
                        createdTime = created,
                        updatedTime = payload.updatedTime ?: record.updatedAt,
                    )
                    if (existing != null) novelAnnDao.update(entity) else novelAnnDao.insert(entity)
                }
                KIND_COMIC_BOOKMARK -> {
                    val illustId = payload.illustId ?: continue
                    val pageIndex = payload.pageIndex ?: continue
                    if (illustId <= 0L || pageIndex < 0) continue
                    val cache = comicBookmarksByKey ?: comicBmDao.getAll()
                        .associateByTo(HashMap()) { it.illustId to it.pageIndex }
                        .also { comicBookmarksByKey = it }
                    val existing = cache[illustId to pageIndex]
                    val entity = ComicBookmarkEntity(
                        illustId,
                        pageIndex,
                        payload.totalPages ?: existing?.totalPages ?: 0,
                        payload.previewUrl.orEmpty(),
                        payload.note.orEmpty(),
                        payload.createdTime ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    ).apply {
                        if (existing != null) bookmarkId = existing.bookmarkId
                    }
                    val insertedId = comicBmDao.insert(entity)
                    if (entity.bookmarkId == 0L && insertedId > 0L) {
                        entity.bookmarkId = insertedId
                    }
                    cache[illustId to pageIndex] = entity
                }
            }
        }
    }

    override suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    ) {
        val remoteKeys = activeRemote.mapTo(HashSet()) { it.entityKey }
        val deletes = readAllLocal()
            .filter { it.entityKey !in remoteKeys && it.entityKey !in preservedOutboxKeys }
            .map { SyncRecord(collection = collection, entityKey = it.entityKey, deleted = true) }
        val upserts = activeRemote.filter { it.entityKey !in preservedOutboxKeys }
        applyRemote(deletes + upserts)
    }

    private suspend fun deleteByKey(
        key: String,
        novelBmDao: NovelBookmarkDao,
        novelAnnDao: NovelAnnotationDao,
        comicBmDao: ComicBookmarkDao,
        comicBookmarksCache: MutableMap<Pair<Long, Int>, ComicBookmarkEntity>?,
    ) {
        val parts = key.split(':')
        when (parts.firstOrNull()) {
            "novel_bm" -> if (parts.size == 3) {
                val novelId = parts[1].toLongOrNull() ?: return
                val charIndex = parts[2].toIntOrNull() ?: return
                novelBmDao.deleteByNovelAndChar(novelId, charIndex)
            }
            "novel_hl" -> if (parts.size == 4) {
                val novelId = parts[1].toLongOrNull() ?: return
                val start = parts[2].toIntOrNull() ?: return
                val end = parts[3].toIntOrNull() ?: return
                novelAnnDao.deleteExactRange(novelId, start, end, NovelAnnotationEntity.KIND_HIGHLIGHT)
            }
            "novel_note" -> if (parts.size == 5) {
                val novelId = parts[1].toLongOrNull() ?: return
                val start = parts[2].toIntOrNull() ?: return
                val end = parts[3].toIntOrNull() ?: return
                val created = parts[4].toLongOrNull() ?: return
                novelAnnDao.deleteExactNote(novelId, start, end, NovelAnnotationEntity.KIND_NOTE, created)
            }
            "comic_bm" -> if (parts.size == 3) {
                val illustId = parts[1].toLongOrNull() ?: return
                val pageIndex = parts[2].toIntOrNull() ?: return
                comicBmDao.deleteByIllustAndPage(illustId, pageIndex)
                comicBookmarksCache?.remove(illustId to pageIndex)
            }
        }
    }

    companion object {
        private const val KIND_NOVEL_BOOKMARK = "novel_bookmark"
        private const val KIND_NOVEL_HIGHLIGHT = "novel_highlight"
        private const val KIND_NOVEL_NOTE = "novel_note"
        private const val KIND_COMIC_BOOKMARK = "comic_bookmark"

        fun novelBookmarkKey(novelId: Long, charIndex: Int): String =
            "novel_bm:$novelId:$charIndex"

        fun novelHighlightKey(novelId: Long, charStart: Int, charEnd: Int): String =
            "novel_hl:$novelId:$charStart:$charEnd"

        fun novelNoteKey(novelId: Long, charStart: Int, charEnd: Int, createdTime: Long): String =
            "novel_note:$novelId:$charStart:$charEnd:$createdTime"

        fun comicBookmarkKey(illustId: Long, pageIndex: Int): String =
            "comic_bm:$illustId:$pageIndex"
    }
}
