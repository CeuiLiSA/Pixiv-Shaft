package ceui.pixiv.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

data class HistoryTarget(val type: String, val id: Long)

internal data class HistorySharingRow(val storageRowId: Long, @Embedded val record: HistoryRecord)

data class HistoryKeyTime(
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long,
)

@Entity(
    tableName = "browse_history",
    primaryKeys = ["viewer_uid", "target_type", "target_id"],
    indices = [
        Index(
            value = ["viewer_uid", "viewed_at", "target_type", "target_id"],
            orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.ASC, Index.Order.DESC],
        )
    ],
)
data class HistoryRecord(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long,
    val title: String?,
    val payload: String,
    @ColumnInfo(name = "thumbnail_url") val thumbnailUrl: String? = null,
    val name: String? = null,
    @ColumnInfo(name = "metadata_revision") val metadataRevision: String? = null,
    @ColumnInfo(name = "metadata_viewer_state") val metadataViewerState: String? = null,
) {
    val target: HistoryTarget get() = HistoryTarget(targetType, targetId)
}

@Entity(
    tableName = "browse_history_operation",
    indices = [
        Index(value = ["viewer_uid", "order_id"]),
        Index(value = ["viewer_uid", "op", "target_type", "target_id"]),
    ],
)
data class HistoryOperation(
    @ColumnInfo(name = "operation_id") val operationId: String,
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "captured_generation") val capturedGeneration: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val op: String,
    @ColumnInfo(name = "target_type") val targetType: String? = null,
    @ColumnInfo(name = "target_id") val targetId: Long? = null,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long? = null,
    val payload: String? = null,
    val enabled: Boolean? = null,
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "order_id") val orderId: Long = 0,
    @ColumnInfo(name = "metadata_revision") val metadataRevision: String? = null,
)

@Entity(tableName = "browse_history_dead_letter", primaryKeys = ["viewer_uid", "operation_id"])
data class HistoryDeadLetter(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "operation_id") val operationId: String,
    val op: String,
    @ColumnInfo(name = "target_type") val targetType: String?,
    @ColumnInfo(name = "target_id") val targetId: Long?,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long?,
    val stage: String,
    val error: String,
    @ColumnInfo(name = "rejected_at") val rejectedAt: Long,
)

internal fun HistoryOperation.toDeadLetter(stage: String, error: String) = HistoryDeadLetter(
    viewerUid = viewerUid,
    operationId = operationId,
    op = op,
    targetType = targetType,
    targetId = targetId,
    viewedAt = viewedAt,
    stage = stage,
    error = error,
    rejectedAt = System.currentTimeMillis(),
)

internal const val LEGACY_WORK_TYPE = """
    CASE WHEN type = 1 THEN 'novel'
         WHEN illustJson LIKE '%"type":"manga"%' THEN 'manga'
         ELSE 'illust' END
"""

private const val LEGACY_RECORDS = """
    SELECT 0 AS viewer_uid, """ + LEGACY_WORK_TYPE + """ AS target_type, illustID AS target_id,
           time AS viewed_at, NULL AS title, illustJson AS payload, NULL AS thumbnail_url, NULL AS name,
           NULL AS metadata_revision, NULL AS metadata_viewer_state
    FROM illust_table WHERE :uid = 0 AND illustJson IS NOT NULL
    UNION ALL
    SELECT 0, 'user', id, updatedTime, NULL, json, NULL, NULL, NULL, NULL
    FROM general_table WHERE :uid = 0 AND recordType = 3
"""

private const val PAGE_CURSOR_FILTER = """
    (:beforeTime IS NULL OR viewed_at < :beforeTime
         OR (viewed_at = :beforeTime AND (target_type > :beforeType
             OR (target_type = :beforeType AND target_id < :beforeId))))
"""

private const val PAGE_ORDER = """
    ORDER BY viewed_at DESC, target_type ASC, target_id DESC LIMIT :limit
"""

private const val PAGE_FILTER = """
    target_type IN (:types)
    AND (:search IS NULL OR instr(lower(COALESCE(title, payload)), lower(:search)) > 0
                         OR instr(lower(name), lower(:search)) > 0
                         OR instr(CAST(target_id AS TEXT), :search) > 0)
    AND """ + PAGE_CURSOR_FILTER + PAGE_ORDER

private const val DEVICE_LEGACY_PAGE_FILTER = """
    WHERE viewed_at BETWEEN (SELECT oldest FROM recent_floor) AND :upperTime
      AND target_type IN (:types) AND """ + PAGE_CURSOR_FILTER + """
      AND NOT EXISTS (
          SELECT 1 FROM browse_history h
          WHERE h.viewer_uid = :uid AND h.target_type = legacy.target_type AND h.target_id = legacy.target_id
      )
"""

// A fixed type does not participate in the ordering, so the legacy time/id indexes can supply it.
private const val FIXED_TYPE_PAGE_ORDER = """
    ORDER BY viewed_at DESC, target_id DESC LIMIT :limit
"""

internal const val MERGED_HISTORY_KEY_TIMES = """
    SELECT target_type, target_id, MAX(viewed_at) AS viewed_at
    FROM browse_history INDEXED BY index_browse_history_viewer_uid_viewed_at_target_type_target_id
    GROUP BY target_type, target_id
"""

private const val ARTWORK_SNAPSHOT_ROWS = """
    SELECT metadata_revision, payload, viewed_at, 0 AS source FROM browse_history
    WHERE viewer_uid = :uid AND target_type IN ('illust', 'manga') AND target_id = :id
    UNION ALL
    SELECT c.metadata_revision, c.payload, c.viewed_at, 1 AS source FROM browse_history_cloud_member c
    WHERE :includeCloud AND c.viewer_uid = :uid AND c.target_type IN ('illust', 'manga')
      AND c.target_id = :id AND """ + CLOUD_KEY_VISIBLE

@Dao
abstract class LocalHistoryDao {
    @Query(
        """
        WITH cloud AS (
            SELECT c.* FROM browse_history_cloud_member c
            WHERE :includeCloud AND c.viewer_uid = :uid AND c.target_type IN (:types) AND """ + CLOUD_KEY_VISIBLE + """
        ), account AS (
            SELECT l.* FROM browse_history l
            WHERE l.viewer_uid = :uid AND l.target_type IN (:types) AND NOT EXISTS (
                SELECT 1 FROM cloud c WHERE c.target_type = l.target_type AND c.target_id = l.target_id
            )
            UNION ALL
            SELECT c.viewer_uid, c.target_type, c.target_id, MAX(c.viewed_at, l.viewed_at) AS viewed_at,
                   COALESCE(l.title, c.title) AS title, l.payload,
                   COALESCE(l.thumbnail_url, c.thumb_url) AS thumbnail_url, COALESCE(l.name, c.name) AS name,
                   l.metadata_revision, l.metadata_viewer_state
            FROM cloud c JOIN browse_history l ON l.viewer_uid = c.viewer_uid
              AND l.target_type = c.target_type AND l.target_id = c.target_id
            WHERE l.metadata_revision IS NOT NULL OR trim(l.payload) NOT IN ('', 'null', '{}')
            UNION ALL
            SELECT c.viewer_uid, c.target_type, c.target_id, MAX(c.viewed_at, COALESCE(l.viewed_at, c.viewed_at)),
                   COALESCE(l.title, c.title), COALESCE(c.payload, ''),
                   COALESCE(l.thumbnail_url, c.thumb_url), COALESCE(l.name, c.name),
                   c.metadata_revision, c.metadata_viewer_state
            FROM cloud c LEFT JOIN browse_history l ON l.viewer_uid = c.viewer_uid
              AND l.target_type = c.target_type AND l.target_id = c.target_id
            WHERE l.metadata_revision IS NULL AND trim(COALESCE(l.payload, '')) IN ('', 'null', '{}')
        )
        SELECT viewer_uid, target_type, target_id, viewed_at, title, payload, thumbnail_url, name, metadata_revision, metadata_viewer_state
        FROM account WHERE """ + PAGE_FILTER
    )
    abstract fun accountPage(
        uid: Long,
        types: List<String>,
        search: String?,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        limit: Int,
        includeCloud: Boolean = true,
    ): List<HistoryRecord>

    @Query(
        """
        WITH legacy AS (""" + LEGACY_RECORDS + """),
        device AS (
            SELECT * FROM browse_history WHERE viewer_uid = :uid
            UNION ALL
            SELECT l.* FROM legacy l
            WHERE NOT EXISTS (
                SELECT 1 FROM browse_history h
                WHERE h.viewer_uid = :uid AND h.target_type = l.target_type
                  AND h.target_id = l.target_id
            )
        )
        SELECT viewer_uid, target_type, target_id, viewed_at, title, payload, thumbnail_url, name, metadata_revision, metadata_viewer_state FROM device
        WHERE """ + PAGE_FILTER
    )
    protected abstract fun deviceSearchPage(
        uid: Long,
        types: List<String>,
        search: String,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        limit: Int,
    ): List<HistoryRecord>

    fun devicePage(
        uid: Long,
        types: List<String>,
        search: String?,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        limit: Int,
    ): List<HistoryRecord> =
        if (search == null) {
            deviceRecentPage(uid, types, beforeTime, beforeType, beforeId, limit, beforeTime ?: Long.MAX_VALUE)
        } else {
            deviceSearchPage(uid, types, search, beforeTime, beforeType, beforeId, limit)
        }

    // If recent filled the page, older legacy rows cannot appear in it. Keep the boundary
    // timestamp inclusive so legacy rows tied with the cutoff can still take precedence.
    @Query(
        """
        WITH recent AS (
            SELECT * FROM browse_history
            WHERE viewer_uid = :uid AND viewed_at <= :upperTime
              AND target_type IN (:types) AND """ + PAGE_CURSOR_FILTER + PAGE_ORDER + """
        ), recent_floor AS (
            SELECT COALESCE(CASE WHEN COUNT(*) = :limit THEN MIN(viewed_at) END, -9223372036854775808) AS oldest
            FROM recent
        ), legacy_art AS (
            SELECT 0 AS viewer_uid, """ + LEGACY_WORK_TYPE + """ AS target_type, illustID AS target_id,
                   time AS viewed_at, NULL AS title, illustJson AS payload, NULL AS thumbnail_url, NULL AS name,
           NULL AS metadata_revision, NULL AS metadata_viewer_state
            FROM illust_table
            WHERE :uid = 0 AND type <> 1 AND illustJson IS NOT NULL
              AND ('illust' IN (:types) OR 'manga' IN (:types))
        ), legacy_novel AS (
            SELECT 0 AS viewer_uid, 'novel' AS target_type, illustID AS target_id,
                   time AS viewed_at, NULL AS title, illustJson AS payload, NULL AS thumbnail_url, NULL AS name,
           NULL AS metadata_revision, NULL AS metadata_viewer_state
            FROM illust_table WHERE :uid = 0 AND type = 1 AND illustJson IS NOT NULL
        ), legacy_user AS (
            SELECT 0 AS viewer_uid, 'user' AS target_type, id AS target_id,
                   updatedTime AS viewed_at, NULL AS title, json AS payload, NULL AS thumbnail_url, NULL AS name,
           NULL AS metadata_revision, NULL AS metadata_viewer_state
            FROM general_table WHERE :uid = 0 AND recordType = 3
        )
        SELECT * FROM (
            SELECT * FROM recent
            UNION ALL
            SELECT * FROM (
                SELECT legacy.* FROM legacy_art legacy
                """ + DEVICE_LEGACY_PAGE_FILTER + PAGE_ORDER + """
            )
            UNION ALL
            SELECT * FROM (
                SELECT legacy.* FROM legacy_novel legacy
                """ + DEVICE_LEGACY_PAGE_FILTER + FIXED_TYPE_PAGE_ORDER + """
            )
            UNION ALL
            SELECT * FROM (
                SELECT legacy.* FROM legacy_user legacy
                """ + DEVICE_LEGACY_PAGE_FILTER + FIXED_TYPE_PAGE_ORDER + """
            )
        )
        """ + PAGE_ORDER
    )
    protected abstract fun deviceRecentPage(
        uid: Long,
        types: List<String>,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        limit: Int,
        upperTime: Long,
    ): List<HistoryRecord>

    @Query(
        """
        SELECT viewed_at FROM browse_history
        WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id
    """
    )
    protected abstract fun viewedAt(uid: Long, type: String, id: Long): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun put(record: HistoryRecord)

    @Insert
    protected abstract fun insertOperation(operation: HistoryOperation): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract fun insertDeadLetter(deadLetter: HistoryDeadLetter)

    @Query(
        """
        INSERT INTO browse_history_cloud_attempt (order_id, generation, base, bound_through, attempted)
        SELECT :orderId, generation, mutation_base, mutation_through, 0 FROM browse_history_cloud_sync
        WHERE viewer_uid = :uid
    """
    )
    protected abstract fun captureCloudBase(uid: Long, orderId: Long)

    @Transaction
    open fun enqueue(operation: HistoryOperation) {
        when (val upload = cleanHistoryUploadPayload(operation.payload)) {
            is HistoryUploadPayload.Cleaned -> {
                val orderId = insertOperation(operation.copy(payload = upload.json))
                captureCloudBase(operation.viewerUid, orderId)
            }
            is HistoryUploadPayload.Rejected -> insertDeadLetter(operation.toDeadLetter("enqueue", upload.error))
        }
    }

    @Transaction
    open fun record(
        record: HistoryRecord,
        operation: HistoryOperation?,
        keepExistingOnTie: Boolean = false,
    ): Boolean {
        val previousTime = viewedAt(record.viewerUid, record.targetType, record.targetId)
        if (previousTime != null &&
            (previousTime > record.viewedAt || (keepExistingOnTie && previousTime == record.viewedAt))
        ) {
            return false
        }
        put(record)
        if (operation != null) enqueue(operation)
        return true
    }

    @Query("DELETE FROM browse_history WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id")
    abstract fun delete(uid: Long, type: String, id: Long)

    @Query("DELETE FROM illust_table WHERE illustID = :id AND (" + LEGACY_WORK_TYPE + ") = :type")
    abstract fun deleteLegacyWork(id: Long, type: String)

    @Query("DELETE FROM browse_history WHERE viewer_uid = :uid")
    abstract fun clear(uid: Long)

    @Query("DELETE FROM browse_history_operation WHERE viewer_uid = :uid AND op = 'upsert'")
    abstract fun removePendingVisits(uid: Long)

    @Query(
        """
        SELECT h.rowid AS storageRowId, h.* FROM browse_history h
        WHERE h.rowid > :after AND h.target_type IN ('illust', 'manga', 'novel')
          AND EXISTS (SELECT 1 FROM illust_download_table d WHERE d.illustId = h.target_id
            AND (instr(d.fileName, :novelKey) > 0) = (h.target_type = 'novel'))
        ORDER BY h.rowid LIMIT :limit
    """
    )
    internal abstract fun localSharingPage(after: Long, limit: Int, novelKey: String): List<HistorySharingRow>

    @Query(
        """
        SELECT h.rowid AS storageRowId, h.viewer_uid, h.target_type, h.target_id, h.viewed_at, h.title,
               h.name, h.thumb_url AS thumbnail_url, COALESCE(h.payload, '') AS payload,
               h.metadata_revision, h.metadata_viewer_state
        FROM browse_history_cloud_member h
        WHERE h.rowid > :after AND h.target_type IN ('illust', 'manga', 'novel')
          AND (h.metadata_revision IS NOT NULL OR h.payload NOT IN ('', '{}'))
          AND EXISTS (SELECT 1 FROM illust_download_table d WHERE d.illustId = h.target_id
            AND (instr(d.fileName, :novelKey) > 0) = (h.target_type = 'novel'))
        ORDER BY h.rowid LIMIT :limit
    """
    )
    internal abstract fun cloudSharingPage(after: Long, limit: Int, novelKey: String): List<HistorySharingRow>

    @Query(
        """
        UPDATE browse_history SET title = COALESCE(title, :searchTitle), payload = '',
            metadata_revision = :revision, metadata_viewer_state = :viewerState
        WHERE rowid = :rowId AND viewer_uid = :uid AND target_type = :type AND target_id = :id
          AND viewed_at = :viewedAt AND payload = :oldPayload AND metadata_revision IS NULL
    """
    )
    internal abstract fun detachLocalSharingRow(
        rowId: Long,
        uid: Long,
        type: String,
        id: Long,
        viewedAt: Long,
        oldPayload: String,
        searchTitle: String,
        revision: String,
        viewerState: String?,
    ): Int

    @Query(
        """
        UPDATE browse_history_cloud_member SET title = COALESCE(title, :searchTitle), payload = '',
            metadata_revision = :revision, metadata_viewer_state = :viewerState
        WHERE rowid = :rowId AND viewer_uid = :uid AND target_type = :type AND target_id = :id
          AND viewed_at = :viewedAt AND payload = :oldPayload AND metadata_revision IS NULL
    """
    )
    internal abstract fun detachCloudSharingRow(
        rowId: Long,
        uid: Long,
        type: String,
        id: Long,
        viewedAt: Long,
        oldPayload: String,
        searchTitle: String,
        revision: String,
        viewerState: String?,
    ): Int

    @Query("SELECT metadata_revision FROM browse_history_cloud_member WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id")
    abstract fun cloudMetadataRevision(uid: Long, type: String, id: Long): String?

    @Query("SELECT metadata_revision FROM browse_history WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id")
    abstract fun metadataRevision(uid: Long, type: String, id: Long): String?

    @Query(
        """
        SELECT EXISTS(SELECT 1 FROM browse_history_operation
          WHERE viewer_uid = :uid AND operation_id = :operationId AND metadata_revision = :revision
            AND target_type IN (:types) AND target_id = :id)
    """
    )
    abstract fun hasOperationMetadata(uid: Long, operationId: String, revision: String, types: List<String>, id: Long): Boolean

    @Query(
        """
        SELECT EXISTS(SELECT 1 FROM browse_history_work_meta_queue
          WHERE viewer_uid = :uid AND operation_id = :operationId AND metadata_revision = :revision
            AND target_type IN (:types) AND target_id = :id)
    """
    )
    abstract fun hasWorkMetaMetadata(uid: Long, operationId: String, revision: String, types: List<String>, id: Long): Boolean

    @Query(
        """
        SELECT * FROM browse_history
        WHERE viewer_uid = :uid AND target_type IN ('illust', 'manga')
        ORDER BY viewed_at DESC, target_type ASC, target_id DESC LIMIT :limit OFFSET :offset
    """
    )
    internal abstract fun recentViewedArt(uid: Long, limit: Int, offset: Int): List<HistoryRecord>

    @Query(
        """
        SELECT target_id FROM browse_history
        WHERE viewer_uid = :uid AND target_type IN ('illust', 'manga')
    """
    )
    internal abstract fun viewedArtIds(uid: Long): List<Long>

    @Query(
        """
        SELECT metadata_revision FROM (""" + ARTWORK_SNAPSHOT_ROWS + """)
        WHERE metadata_revision IS NOT NULL
        ORDER BY source, viewed_at DESC
    """
    )
    internal abstract fun artworkSnapshotRevisions(uid: Long, id: Long, includeCloud: Boolean): List<String>

    @Query(
        """
        SELECT payload FROM (""" + ARTWORK_SNAPSHOT_ROWS + """)
        WHERE payload NOT IN ('', 'null', '{}')
        ORDER BY source, viewed_at DESC
    """
    )
    internal abstract fun inlineArtworkSnapshots(uid: Long, id: Long, includeCloud: Boolean): List<String>

    @Query("SELECT COUNT(*) FROM browse_history WHERE viewer_uid = :uid")
    abstract fun countByUid(uid: Long): Int

    @Query(MERGED_HISTORY_KEY_TIMES)
    abstract fun mergedKeyTimes(): List<HistoryKeyTime>

    @Query("SELECT DISTINCT viewer_uid FROM browse_history ORDER BY viewer_uid ASC")
    abstract fun allUids(): List<Long>

    @Query(
        """
        SELECT viewer_uid, target_type, target_id, viewed_at, title, payload, thumbnail_url, name, metadata_revision, metadata_viewer_state
        FROM browse_history
        WHERE viewer_uid = :uid
          AND """ + PAGE_CURSOR_FILTER + PAGE_ORDER
    )
    abstract fun localBackupPage(
        uid: Long,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        limit: Int,
    ): List<HistoryRecord>

    @Transaction
    open fun recordBatch(records: List<HistoryRecord>): Int {
        var inserted = 0
        for (item in records) {
            if (record(item, null)) inserted++
        }
        return inserted
    }
}
