package ceui.pixiv.db.mirror

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

/** [BookmarkMirrorDao.existingSeqs] 的投影：库里已有的 (作品 id, 收藏序号)。 */
data class MirrorIdSeq(val targetId: Long, val bookmarkSeq: Long)

data class FollowingSnapshotMirrorRow(
    val targetId: Long,
    val bookmarkSeq: Long,
    val authorName: String,
    val payloadJson: String,
)

data class MirrorMetadataRef(val targetId: Long, val metadataRevision: String)
data class InlineMirrorRow(val rowId: Long, @androidx.room.Embedded val row: BookmarkMirrorEntity)
data class MirrorTagPreview(val previewUrl: String?, val legacyPayloadJson: String?)

/** 同一次读取中的行数与最旧收藏序号，用于区分表头新增和尾部回填。 */
data class BookmarkShelfStats(val total: Int, val oldestBookmarkSeq: Long?, val newestBookmarkSeq: Long?)

/**
 * 收藏镜像的读写口。
 *
 * 阻塞式（对齐本仓 DAO 约定 + `allowMainThreadQueries`），调用方负责切 IO ——
 * 唯二的例外是 [observeStates] / [observeCount] 这两个 [Flow]，Room 自己在
 * 查询执行器上跑。
 */
@Dao
interface BookmarkMirrorDao {

    // ─────────────────────────── 写入 ───────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertRows(rows: List<BookmarkMirrorEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertTags(tags: List<BookmarkMirrorTagEntity>)

    @Query("DELETE FROM bookmark_mirror_tag_table WHERE shelfKey = :shelfKey AND targetId IN (:targetIds)")
    fun deleteTagsOf(shelfKey: String, targetIds: List<Long>)

    /**
     * 落一页：先清掉这批作品的旧标签行，再整体覆写主表与标签表。
     *
     * 必须是一个事务：主表写进去了而标签没写，界面上这些作品就凭空少了标签；
     * 反过来清了标签又没写回，标签云会缺一块。中途被杀也只会整页回滚，
     * 而续传游标是**在这之后**才落盘的（见引擎），所以最坏结果是下次重放这一页 ——
     * 重放是幂等的（REPLACE + 序号由调用方保持不变）。
     */
    @Transaction
    fun writePage(rows: List<BookmarkMirrorEntity>, tags: List<BookmarkMirrorTagEntity>) {
        if (rows.isEmpty()) return
        deleteTagsOf(rows.first().shelfKey, rows.map { it.targetId })
        insertRows(rows)
        if (tags.isNotEmpty()) insertTags(tags)
    }

    /**
     * 这批作品在库里已有的收藏序号。
     *
     * 增量维护会反复走到表头那些**早就镜像过**的作品，它们的 [BookmarkMirrorEntity.bookmarkSeq]
     * 必须原样保留 —— 重新分配等于把用户的收藏顺序打乱。所以每页写库前先查一次，
     * 命中的沿用旧序号，没命中的才是真·新收藏。
     */
    @Query("SELECT targetId, bookmarkSeq FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND targetId IN (:targetIds)")
    fun existingSeqs(shelfKey: String, targetIds: List<Long>): List<MirrorIdSeq>

    @Query(
        """
        SELECT targetId, metadataRevision FROM bookmark_mirror_table
        WHERE shelfKey = :shelfKey AND targetId IN (:ids) AND metadataRevision IS NOT NULL
    """
    )
    fun metadataRefs(shelfKey: String, ids: List<Long>): List<MirrorMetadataRef>

    @Query(
        """
        SELECT rowid AS rowId, * FROM bookmark_mirror_table
        WHERE rowid > :after AND contentType IN (0, 1) AND metadataRevision IS NULL
        ORDER BY rowid LIMIT :limit
    """
    )
    fun inlineMetadataPage(after: Long, limit: Int): List<InlineMirrorRow>

    @Query(
        """
        UPDATE bookmark_mirror_table SET payloadJson = :summary, metadataRevision = :revision, previewUrl = :previewUrl
        WHERE shelfKey = :shelfKey AND targetId = :id AND metadataRevision IS NULL AND payloadJson = :expected
    """
    )
    fun detachMetadata(shelfKey: String, id: Long, expected: String, summary: String, revision: String, previewUrl: String): Int

    /** 全量重扫收尾：删掉本轮没再出现过的行 = 已经在别处取消了收藏。 */
    @Query("DELETE FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND generation < :generation")
    fun deleteStaleRows(shelfKey: String, generation: Int): Int

    /**
     * 被服务端翻页上限截断的全量收尾：只删本轮**翻到过的区间**里没再出现的行。
     * 比本轮最旧一条还旧的行是翻不到，不是被取消了，必须留下。
     */
    @Query(
        "DELETE FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND generation < :generation " +
            "AND bookmarkSeq > (SELECT MIN(bookmarkSeq) FROM bookmark_mirror_table " +
            "WHERE shelfKey = :shelfKey AND generation = :generation)",
    )
    fun deleteStaleRowsWithinReach(shelfKey: String, generation: Int): Int

    @Query("DELETE FROM bookmark_mirror_tag_table WHERE shelfKey = :shelfKey AND targetId NOT IN (SELECT targetId FROM bookmark_mirror_table WHERE shelfKey = :shelfKey)")
    fun deleteOrphanTags(shelfKey: String): Int

    /** 增量维护对账：删掉比服务端最新序号更大且不晚于本轮号段上限的孤儿行（在别处取消了最新收藏）。 */
    @Query("DELETE FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND bookmarkSeq > :maxRemoteSeq AND bookmarkSeq <= :ceilingSeq")
    fun deleteOrphanHeadRows(shelfKey: String, maxRemoteSeq: Long, ceilingSeq: Long): Int

    /** 增量维护对账：在已拉取的表头闭区间内，删掉服务端已缺席的行（在别处取消了表头内部收藏）。 */
    @Query("DELETE FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND bookmarkSeq BETWEEN :bottomSeq AND :topSeq AND targetId NOT IN (:retainedIds)")
    fun deleteWindowMissingRows(shelfKey: String, bottomSeq: Long, topSeq: Long, retainedIds: List<Long>): Int

    /**
     * 增量维护表头滑窗对账：原子清除表头孤儿行与区间空洞行，并清理孤儿标签。
     */
    @Transaction
    fun reconcileHeadWindow(
        shelfKey: String,
        maxRemoteSeq: Long?,
        minRemoteSeq: Long?,
        ceilingSeq: Long,
        retainedIds: List<Long>,
    ): Int {
        var removed = 0
        if (maxRemoteSeq != null) {
            removed += deleteOrphanHeadRows(shelfKey, maxRemoteSeq, ceilingSeq)
        }
        if (minRemoteSeq != null && maxRemoteSeq != null && retainedIds.isNotEmpty()) {
            val bottom = minOf(minRemoteSeq, maxRemoteSeq)
            val top = maxOf(minRemoteSeq, maxRemoteSeq)
            removed += deleteWindowMissingRows(shelfKey, bottom, top, retainedIds)
        }
        if (removed > 0) {
            deleteOrphanTags(shelfKey)
        }
        return removed
    }

    /** 本地取消收藏后即时抹掉（跨公开/悄悄两个书架，因为调用点未必知道它在哪边）。 */
    @Query("DELETE FROM bookmark_mirror_table WHERE ownerUid = :ownerUid AND contentType = :contentType AND targetId = :targetId")
    fun deleteTarget(ownerUid: Long, contentType: Int, targetId: Long): Int

    /**
     * 配套 [deleteTarget] 清标签。shelfKey 由调用方算好传进来（同一 uid + contentType 下
     * 的公开/悄悄两个书架），**不从状态表反查** —— 用户关掉某个书架的镜像后状态行就没了，
     * 反查会静默漏删，留下一堆没有主行的孤儿标签。
     */
    @Query("DELETE FROM bookmark_mirror_tag_table WHERE targetId = :targetId AND shelfKey IN (:shelfKeys)")
    fun deleteTargetTags(shelfKeys: List<String>, targetId: Long): Int

    @Transaction
    fun deleteTargetAndTags(ownerUid: Long, contentType: Int, targetId: Long, shelfKeys: List<String>): Int =
        deleteTarget(ownerUid, contentType, targetId).also { deleteTargetTags(shelfKeys, targetId) }

    /** 整架清空（换号、用户手动重建镜像）。 */
    @Query("DELETE FROM bookmark_mirror_table WHERE shelfKey = :shelfKey")
    fun clearShelfRows(shelfKey: String)

    @Query("DELETE FROM bookmark_mirror_tag_table WHERE shelfKey = :shelfKey")
    fun clearShelfTags(shelfKey: String)

    @Transaction
    fun clearShelf(shelfKey: String) {
        clearShelfRows(shelfKey)
        clearShelfTags(shelfKey)
    }

    // ───────────────────── 账号移除：整份级联清理 ─────────────────────

    @Query("DELETE FROM bookmark_mirror_table WHERE shelfKey IN (:shelfKeys)")
    fun deleteRowsOfShelves(shelfKeys: List<String>): Int

    /**
     * 标签表没有 ownerUid 列（分区键只有 shelfKey），所以按 [BookmarkShelf.allOf] 算出来的
     * 全部书架键精确删。
     *
     * 不用 `shelfKey LIKE '%:' || :ownerUid`：书架键是「类型:可见性:uid」拼出来的，键长一样、
     * 数量固定（每账号 6 个），算出来传进来既走索引，也不依赖库里现存哪些状态行 ——
     * 用户关掉某个书架的镜像后状态行就没了，靠反查会静默漏删、留下一堆孤儿标签。
     */
    @Query("DELETE FROM bookmark_mirror_tag_table WHERE shelfKey IN (:shelfKeys)")
    fun deleteTagsOfShelves(shelfKeys: List<String>): Int

    @Query("DELETE FROM bookmark_mirror_state_table WHERE ownerUid = :ownerUid")
    fun deleteOwnerStates(ownerUid: Long): Int

    /**
     * 账号被从本地移除：把它的镜像整份物理清掉（主表 + 标签倒排 + 状态表）。
     *
     * 一个事务，避免「主表清了、标签还在」这种中间态被标签云聚合读到。
     * **这里只动数据**；在途的那一页与维护队列标记由
     * [BookmarkMirrorService.dropOwner] 负责，两边配合才不会让刚清掉的行被写回来。
     */
    @Transaction
    fun purgeOwner(ownerUid: Long) {
        val shelfKeys = BookmarkShelf.allOf(ownerUid).map { it.key }
        deleteRowsOfShelves(shelfKeys)
        deleteTagsOfShelves(shelfKeys)
        deleteOwnerStates(ownerUid)
    }

    // ─────────────────────────── 状态 ───────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertState(state: BookmarkMirrorStateEntity)

    @Query("SELECT * FROM bookmark_mirror_state_table WHERE shelfKey = :shelfKey LIMIT 1")
    fun findState(shelfKey: String): BookmarkMirrorStateEntity?

    @Query("SELECT * FROM bookmark_mirror_state_table")
    fun allStates(): List<BookmarkMirrorStateEntity>

    @Query("SELECT * FROM bookmark_mirror_state_table WHERE ownerUid = :ownerUid")
    fun observeStates(ownerUid: Long): Flow<List<BookmarkMirrorStateEntity>>

    @Query("DELETE FROM bookmark_mirror_state_table WHERE shelfKey = :shelfKey")
    fun deleteState(shelfKey: String)

    // ─────────────────────────── 读取 ───────────────────────────

    @Query("SELECT COUNT(*) FROM bookmark_mirror_table WHERE shelfKey = :shelfKey")
    fun countOf(shelfKey: String): Int

    @Query("SELECT COUNT(*) AS total, MIN(bookmarkSeq) AS oldestBookmarkSeq, MAX(bookmarkSeq) AS newestBookmarkSeq FROM bookmark_mirror_table WHERE shelfKey = :shelfKey")
    fun shelfStats(shelfKey: String): BookmarkShelfStats

    @Query("SELECT COUNT(*) AS total, MIN(bookmarkSeq) AS oldestBookmarkSeq, MAX(bookmarkSeq) AS newestBookmarkSeq FROM bookmark_mirror_table WHERE shelfKey IN (:shelfKeys)")
    fun shelfStatsForShelves(shelfKeys: List<String>): BookmarkShelfStats

    @Query("SELECT targetId FROM bookmark_mirror_table WHERE shelfKey = :shelfKey")
    fun followingSnapshotIds(shelfKey: String): List<Long>

    @Query(
        "SELECT targetId, bookmarkSeq, authorName, payloadJson FROM bookmark_mirror_table " +
            "WHERE shelfKey = :shelfKey AND (bookmarkSeq < :afterSeq " +
            "OR (bookmarkSeq = :afterSeq AND targetId < :afterId)) " +
            "ORDER BY bookmarkSeq DESC, targetId DESC LIMIT :limit",
    )
    fun followingSnapshotRows(
        shelfKey: String,
        afterSeq: Long,
        afterId: Long,
        limit: Int,
    ): List<FollowingSnapshotMirrorRow>

    /** 默认顺序的续页锚定收藏序号，前面新增 / 删除行不会使下一页漂移。 */
    @Query("SELECT * FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND bookmarkSeq < :afterSeq ORDER BY bookmarkSeq DESC LIMIT :limit")
    fun rowsAfter(shelfKey: String, afterSeq: Long, limit: Int): List<BookmarkMirrorEntity>

    @Query("SELECT COUNT(*) FROM bookmark_mirror_table WHERE shelfKey = :shelfKey")
    fun observeCount(shelfKey: String): Flow<Int>

    /**
     * 按账号（而不是按书架）观察行数变化。
     *
     * 页面上可以就地在「公开 / 悄悄」两个书架之间切换，按 shelfKey 订阅的话每切一次都要
     * 拆掉旧 Flow 再订一个新的；按 ownerUid 订一次就覆盖两边（Room 的失效通知本来就是
     * 表级的，粒度上没有任何损失）。
     */
    @Query("SELECT COUNT(*) FROM bookmark_mirror_table WHERE shelfKey IN (:shelfKeys)")
    fun observeCountOfShelves(shelfKeys: List<String>): Flow<Int>

    @Query("SELECT * FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND targetId = :targetId LIMIT 1")
    fun findRow(shelfKey: String, targetId: Long): BookmarkMirrorEntity?

    /** 两架均完成首次同步才返回关注 ID；就绪判断与 ID 读取使用同一份 SQL 快照。 */
    @Query(
        "SELECT targetId FROM bookmark_mirror_table WHERE shelfKey IN (:publicKey, :privateKey) " +
            "AND (SELECT COUNT(*) FROM bookmark_mirror_state_table " +
            "WHERE shelfKey IN (:publicKey, :privateKey) AND firstCompletedAt > 0) = 2"
    )
    fun followedUserIds(publicKey: String, privateKey: String): List<Long>

    /** 当前账号本地关注镜像中的全部已关注画师 ID（公开/悄悄合并，用于正例标记兜底，走 shelfKey 主键前缀索引）。 */
    fun allMirroredFollowedUserIds(ownerUid: Long): List<Long> = mirroredFollowedUserIds(
        publicKey = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key,
        privateKey = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key,
    )

    @Query("SELECT DISTINCT targetId FROM bookmark_mirror_table WHERE shelfKey IN (:publicKey, :privateKey)")
    fun mirroredFollowedUserIds(publicKey: String, privateKey: String): List<Long>

    /** 按画师 ID 批量读取关注镜像行，供自定义画师文件夹水合完整 3 作品预览。 */
    @Query(
        "SELECT * FROM bookmark_mirror_table " +
            "WHERE shelfKey IN (:shelfKeys) AND targetId IN (:artistIds) " +
            "ORDER BY bookmarkSeq DESC",
    )
    fun findFollowingRowsByArtistIds(shelfKeys: List<String>, artistIds: List<Long>): List<BookmarkMirrorEntity>

    /** 读取本地关注镜像中的全部已关注画师行（按最新关注在前），供文件夹多选添加画师使用。 */
    @Query(
        "SELECT * FROM bookmark_mirror_table " +
            "WHERE shelfKey IN (:shelfKeys) " +
            "ORDER BY bookmarkSeq DESC, targetId DESC",
    )
    fun findFollowingRowsForPicker(shelfKeys: List<String>): List<BookmarkMirrorEntity>

    /** 统计本地关注镜像中尚未归入任何自定义文件夹的去重画师数量。 */
    @Query(
        "SELECT COUNT(DISTINCT targetId) FROM bookmark_mirror_table " +
            "WHERE shelfKey IN (:shelfKeys) AND NOT EXISTS (" +
            "SELECT 1 FROM user_folder_item_table m " +
            "WHERE m.ownerUid = :ownerUid AND m.itemKey = ('artist:' || bookmark_mirror_table.targetId)" +
            ")",
    )
    fun countUnfiledFollowingArtists(shelfKeys: List<String>, ownerUid: Long): Int

    /** 收藏标签的频次与封面。只有尚未回填缩略图列的旧行才带 JSON。 */
    @Query(
        """
        WITH tags AS (
            SELECT tagName, MIN(displayName) AS displayName, MAX(translatedName) AS translatedName,
                   COUNT(*) AS hitCount
            FROM bookmark_mirror_tag_table WHERE shelfKey = :shelfKey GROUP BY tagName
            ORDER BY hitCount DESC, displayName ASC LIMIT :limit
        )
        SELECT tags.*, m.previewUrl, CASE WHEN m.previewUrl IS NULL THEN m.payloadJson END AS legacyPayloadJson
        FROM tags LEFT JOIN bookmark_mirror_table m ON m.rowid = (
            SELECT b.rowid FROM bookmark_mirror_table b
            JOIN bookmark_mirror_tag_table t ON t.shelfKey = b.shelfKey AND t.targetId = b.targetId
            WHERE t.shelfKey = :shelfKey AND t.tagName = tags.tagName
            ORDER BY b.bookmarkSeq DESC LIMIT 1
        )
        ORDER BY tags.hitCount DESC, tags.displayName ASC
    """
    )
    fun findMirroredTagSummaries(shelfKey: String, limit: Int): List<MirroredTagSummaryRow>

    @Query(
        """
        SELECT m.previewUrl, CASE WHEN m.previewUrl IS NULL THEN m.payloadJson END AS legacyPayloadJson
        FROM bookmark_mirror_table m
        JOIN bookmark_mirror_tag_table t ON t.shelfKey = m.shelfKey AND t.targetId = m.targetId
        WHERE t.shelfKey = :shelfKey AND t.tagName = :tagNameLower
        ORDER BY m.bookmarkSeq DESC LIMIT 1
    """
    )
    fun findLatestPreviewForTag(shelfKey: String, tagNameLower: String): MirrorTagPreview?

    /** 这批作品里哪些在该账号的镜像中（公开/悄悄两架都算），走 targetId 索引。 */
    @Query("SELECT DISTINCT targetId FROM bookmark_mirror_table WHERE ownerUid = :ownerUid AND contentType = :contentType AND targetId IN (:targetIds)")
    fun mirroredAmong(ownerUid: Long, contentType: Int, targetIds: List<Long>): List<Long>

    /**
     * 花式筛选的执行口。查询由 [BookmarkMirrorQuery] 拼出来（列名与顺序全是白名单常量，
     * 用户输入只经 `?` 绑定），这里只负责跑。
     */
    @RawQuery(observedEntities = [BookmarkMirrorEntity::class, BookmarkMirrorTagEntity::class])
    fun rawRows(query: SupportSQLiteQuery): List<BookmarkMirrorEntity>

    /** 同一套筛选条件下的命中总数（界面上的「共 N 件」）。 */
    @RawQuery(observedEntities = [BookmarkMirrorEntity::class, BookmarkMirrorTagEntity::class])
    fun rawCount(query: SupportSQLiteQuery): Int

    /** 同一套筛选与排序下的全部 targetId（批量清理用，不反序列化 payload）。 */
    @RawQuery(observedEntities = [BookmarkMirrorEntity::class, BookmarkMirrorTagEntity::class])
    fun rawTargetIds(query: SupportSQLiteQuery): List<Long>

    /** 仅投影作品 ID 与页数，用于判断下载筛选边界（不读取 payloadJson）。 */
    @RawQuery(observedEntities = [BookmarkMirrorEntity::class, BookmarkMirrorTagEntity::class])
    fun rawTargetPageCounts(query: SupportSQLiteQuery): List<BookmarkTargetPageCount>

    /** 标签云 / 作者云。SQL 同样由 [BookmarkMirrorQuery] 拼。 */
    @RawQuery(observedEntities = [BookmarkMirrorEntity::class, BookmarkMirrorTagEntity::class])
    fun rawTagFacets(query: SupportSQLiteQuery): List<BookmarkTagFacet>

    @RawQuery(observedEntities = [BookmarkMirrorEntity::class, BookmarkMirrorTagEntity::class])
    fun rawAuthorFacets(query: SupportSQLiteQuery): List<BookmarkAuthorFacet>

    /**
     * 「我收藏过的年份」——年份筛选器的可选项，顺带给出每年多少件。
     *
     * 按**本地时区**切年：选中某一年时筛选面板按本地日历算区间，这里若按 UTC 切，
     * 元旦前后发布的作品会被数进相邻那一年，chip 上的件数与点进去的结果对不上。
     */
    @Query(
        "SELECT CAST(strftime('%Y', createDateMs / 1000, 'unixepoch', 'localtime') AS INTEGER) AS year, COUNT(*) AS hitCount " +
            "FROM bookmark_mirror_table WHERE shelfKey = :shelfKey AND createDateMs > 0 " +
            "GROUP BY year ORDER BY year DESC"
    )
    fun yearFacets(shelfKey: String): List<BookmarkYearFacet>

    @Query(
        "SELECT CAST(strftime('%Y', createDateMs / 1000, 'unixepoch', 'localtime') AS INTEGER) AS year, COUNT(*) AS hitCount " +
            "FROM bookmark_mirror_table WHERE shelfKey IN (:shelfKeys) AND createDateMs > 0 " +
            "GROUP BY year ORDER BY year DESC"
    )
    fun yearFacetsForShelves(shelfKeys: List<String>): List<BookmarkYearFacet>
}

/** 年份 facet 投影。 */
data class BookmarkYearFacet(val year: Int, val hitCount: Int)

/** 作品 ID 与页数的轻量投影。 */
data class BookmarkTargetPageCount(val targetId: Long, val pageCount: Int)

/** 收藏标签汇总与示例作品 JSON 投影（供统一文件夹系统添加收藏标签与预览图水合）。 */
data class MirroredTagSummaryRow(
    val tagName: String,
    val displayName: String,
    val translatedName: String,
    val hitCount: Int,
    val previewUrl: String?,
    val legacyPayloadJson: String?,
)
