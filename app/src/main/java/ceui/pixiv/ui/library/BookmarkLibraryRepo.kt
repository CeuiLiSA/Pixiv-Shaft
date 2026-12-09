package ceui.pixiv.ui.library

import androidx.room.withTransaction
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.db.mirror.BookmarkAuthorFacet
import ceui.pixiv.db.mirror.BookmarkFilter
import ceui.pixiv.db.mirror.BookmarkMirrorDao
import ceui.pixiv.db.mirror.BookmarkMirrorEntity
import ceui.pixiv.db.mirror.BookmarkMirrorQuery
import ceui.pixiv.db.mirror.BookmarkShelfStats
import ceui.pixiv.db.mirror.BookmarkTagFacet
import ceui.pixiv.db.mirror.BookmarkYearFacet
import ceui.pixiv.db.mirror.DownloadFilter
import ceui.pixiv.db.mirror.FollowingArtistCacheCoverage
import ceui.pixiv.db.mirror.FollowingArtistProfileDao
import ceui.pixiv.db.mirror.FollowingArtistProfileEntity
import ceui.pixiv.db.mirror.FollowingArtistTagEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 本地库页面的读侧门面：把 [BookmarkMirrorQuery] 拼出来的 SQL 跑掉，并把行还原成
 * [Illust] / [Novel] / [UserPreview]。
 *
 * 全部方法 main-safe（内部切 IO）。**不持有任何 Fragment / View**，可以安全地被
 * ViewModel 和 FeedSource 长期持有。
 */
object BookmarkLibraryRepo {

    private const val TAG = "BookmarkLibrary"

    /** 标签云一次最多给这么多；再多用户也扫不过来，还会把 sheet 撑成长列表。 */
    const val TAG_FACET_LIMIT = 120
    const val AUTHOR_FACET_LIMIT = 80

    private val dao: BookmarkMirrorDao
        get() = AppDatabase.getAppDatabase(Shaft.getContext()).bookmarkMirrorDao()

    private val followingProfileDao: FollowingArtistProfileDao
        get() = AppDatabase.getAppDatabase(Shaft.getContext()).followingArtistProfileDao()

    /** 导出期间固定同一份镜像；跨页插入、删除或重排不能改变后续 OFFSET 的含义。 */
    internal suspend fun <T> withReadSnapshot(
        filter: BookmarkFilter,
        block: suspend (readPage: (limit: Int, offset: Int) -> List<BookmarkMirrorEntity>) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            val database = AppDatabase.getAppDatabase(Shaft.getContext())
            database.withTransaction {
                // 同步 DAO 必须留在事务线程，不能调用会切换到 IO 的 page()。
                block { limit, offset ->
                    database.bookmarkMirrorDao().rawRows(BookmarkMirrorQuery.rows(filter, limit, offset))
                }
            }
        }

    suspend fun page(filter: BookmarkFilter, limit: Int, offset: Int, afterSeq: Long? = null): List<BookmarkMirrorEntity> =
        withContext(Dispatchers.IO) {
            val startedAt = System.nanoTime()
            val rows = if (afterSeq != null && !filter.isMultiShelf) {
                check(filter.sort == ceui.pixiv.db.mirror.BookmarkSort.BOOKMARK_NEWEST && !filter.hasAnyCondition)
                dao.rowsAfter(filter.shelfKey, afterSeq, limit)
            } else {
                dao.rawRows(BookmarkMirrorQuery.rows(filter, limit, offset))
            }
            Timber.tag(TAG).d(
                "查询 offset=%d limit=%d sort=%s → %d 行，耗时 %dms",
                offset, limit, filter.sort, rows.size, (System.nanoTime() - startedAt) / 1_000_000,
            )
            rows
        }

    suspend fun count(filter: BookmarkFilter): Int = withContext(Dispatchers.IO) {
        dao.rawCount(BookmarkMirrorQuery.count(filter))
    }

    suspend fun matchingTargetPageCounts(
        filter: BookmarkFilter,
        targetIds: Collection<Long>,
    ): Map<Long, Int> {
        if (filter.shelfKey.isEmpty() || targetIds.isEmpty()) return emptyMap()
        return withContext(Dispatchers.IO) {
            val baseArgCount = BookmarkMirrorQuery.count(filter.copy(download = DownloadFilter.ANY)).argCount
            val chunkLimit = (900 - baseArgCount).coerceAtLeast(1)
            val out = HashMap<Long, Int>(targetIds.size)
            for (chunk in targetIds.chunked(chunkLimit)) {
                for (row in dao.rawTargetPageCounts(BookmarkMirrorQuery.matchingTargets(filter, chunk))) {
                    out[row.targetId] = row.pageCount
                }
            }
            out
        }
    }

    suspend fun targetIds(filter: BookmarkFilter): List<Long> = withContext(Dispatchers.IO) {
        dao.rawTargetIds(BookmarkMirrorQuery.targetIds(filter))
    }

    suspend fun tagFacets(filter: BookmarkFilter): List<BookmarkTagFacet> = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        dao.rawTagFacets(BookmarkMirrorQuery.tagFacets(filter, TAG_FACET_LIMIT)).also {
            Timber.tag(TAG).d("标签云 %d 项，耗时 %dms", it.size, (System.nanoTime() - startedAt) / 1_000_000)
        }
    }

    suspend fun authorFacets(filter: BookmarkFilter): List<BookmarkAuthorFacet> = withContext(Dispatchers.IO) {
        dao.rawAuthorFacets(BookmarkMirrorQuery.authorFacets(filter, AUTHOR_FACET_LIMIT))
    }

    suspend fun yearFacets(shelfKey: String): List<BookmarkYearFacet> = withContext(Dispatchers.IO) {
        dao.yearFacets(shelfKey)
    }

    suspend fun yearFacets(shelfKeys: List<String>): List<BookmarkYearFacet> = withContext(Dispatchers.IO) {
        if (shelfKeys.size == 1) dao.yearFacets(shelfKeys.first()) else dao.yearFacetsForShelves(shelfKeys)
    }

    suspend fun shelfStats(shelfKey: String): BookmarkShelfStats =
        withContext(Dispatchers.IO) { dao.shelfStats(shelfKey) }

    suspend fun shelfStats(shelfKeys: List<String>): BookmarkShelfStats = withContext(Dispatchers.IO) {
        if (shelfKeys.size == 1) dao.shelfStats(shelfKeys.first()) else dao.shelfStatsForShelves(shelfKeys)
    }

    suspend fun followingProfilesByIds(
        ownerUid: Long,
        artistIds: List<Long>,
    ): Map<Long, FollowingArtistProfileEntity> = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L || artistIds.isEmpty()) return@withContext emptyMap()
        followingProfileDao.findProfilesByIds(ownerUid, artistIds).associateBy { it.artistId }
    }

    suspend fun followingTagsForArtists(
        ownerUid: Long,
        artistIds: List<Long>,
    ): Map<Long, List<FollowingArtistTagEntity>> = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L || artistIds.isEmpty()) return@withContext emptyMap()
        followingProfileDao.findTagsForArtists(ownerUid, artistIds).groupBy { it.artistId }
    }

    suspend fun followingCacheCoverage(ownerUid: Long): FollowingArtistCacheCoverage? =
        withContext(Dispatchers.IO) {
            if (ownerUid <= 0L) null else followingProfileDao.readCoverage(ownerUid)
        }

    /**
     * 行 → [Illust]。
     *
     * 坏行（旧版本写的 JSON、被截断的 payload）只丢这一条并留一条日志，不让整页炸掉：
     * 镜像表是后台攒了几万行的东西，一条坏行毁掉整个页面完全不成比例。
     */
    fun toIllust(row: BookmarkMirrorEntity): Illust? = deserialize(row, Illust::class.java)

    /** 行 → [Novel]。容错策略同 [toIllust]。 */
    fun toNovel(row: BookmarkMirrorEntity): Novel? = deserialize(row, Novel::class.java)

    /** 关注书架的行 → [UserPreview]。容错策略同 [toIllust]。 */
    fun toUserPreview(row: BookmarkMirrorEntity): UserPreview? = deserialize(row, UserPreview::class.java)

    private fun <T> deserialize(row: BookmarkMirrorEntity, clazz: Class<T>): T? = runCatching {
        Shaft.sGson.fromJson(row.payloadJson, clazz)
    }.onFailure {
        Timber.tag(TAG).w(it, "镜像行反序列化失败 shelf=%s id=%d", row.shelfKey, row.targetId)
    }.getOrNull()
}
