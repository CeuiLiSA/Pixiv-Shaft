package ceui.pixiv.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

data class HistoryTarget(val type: String, val id: Long)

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
)

internal const val LEGACY_WORK_TYPE = """
    CASE WHEN type = 1 THEN 'novel'
         WHEN illustJson LIKE '%"type":"manga"%' THEN 'manga'
         ELSE 'illust' END
"""

private const val LEGACY_RECORDS = """
    SELECT 0 AS viewer_uid, """ + LEGACY_WORK_TYPE + """ AS target_type, illustID AS target_id,
           time AS viewed_at, NULL AS title, illustJson AS payload, NULL AS thumbnail_url, NULL AS name
    FROM illust_table WHERE :uid = 0 AND illustJson IS NOT NULL
    UNION ALL
    SELECT 0, 'user', id, updatedTime, NULL, json, NULL, NULL
    FROM general_table WHERE :uid = 0 AND recordType = 3
"""

private const val PAGE_FILTER = """
    target_type IN (:types)
    AND (:search IS NULL OR instr(lower(COALESCE(title, payload)), lower(:search)) > 0
                         OR instr(lower(name), lower(:search)) > 0
                         OR instr(CAST(target_id AS TEXT), :search) > 0)
    AND (:beforeTime IS NULL OR viewed_at < :beforeTime
         OR (viewed_at = :beforeTime AND (target_type > :beforeType
             OR (target_type = :beforeType AND target_id < :beforeId))))
    ORDER BY viewed_at DESC, target_type ASC, target_id DESC LIMIT :limit
"""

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
            SELECT c.viewer_uid, c.target_type, c.target_id, MAX(c.viewed_at, COALESCE(l.viewed_at, c.viewed_at)) AS viewed_at,
                   COALESCE(l.title, c.title) AS title,
                   CASE WHEN trim(l.payload) NOT IN ('', 'null', '{}') THEN l.payload ELSE COALESCE(c.payload, '') END AS payload,
                   COALESCE(l.thumbnail_url, c.thumb_url) AS thumbnail_url, COALESCE(l.name, c.name) AS name
            FROM cloud c LEFT JOIN browse_history l ON l.viewer_uid = c.viewer_uid
              AND l.target_type = c.target_type AND l.target_id = c.target_id
        )
        SELECT viewer_uid, target_type, target_id, viewed_at, title, payload, thumbnail_url, name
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
        SELECT viewer_uid, target_type, target_id, viewed_at, title, payload, thumbnail_url, name FROM device
        WHERE """ + PAGE_FILTER
    )
    abstract fun devicePage(
        uid: Long,
        types: List<String>,
        search: String?,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        limit: Int,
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
        val orderId = insertOperation(operation)
        captureCloudBase(operation.viewerUid, orderId)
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
}
