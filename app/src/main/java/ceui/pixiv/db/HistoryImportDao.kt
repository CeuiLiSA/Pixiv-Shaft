package ceui.pixiv.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "browse_history_import")
data class HistoryImportJob(
    @PrimaryKey @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "request_id") val requestId: String,
    @ColumnInfo(name = "all_device") val allDevice: Boolean,
    @ColumnInfo(name = "allow_cloud") val allowCloud: Boolean,
    val stage: Int = 0,
    @ColumnInfo(name = "last_id") val lastId: Long = Long.MIN_VALUE,
    val processed: Long = 0,
    val copied: Long = 0,
    val failure: String? = null,
    val completed: Boolean = false,
)

@Entity(tableName = "browse_history_import_guide")
data class HistoryImportGuideChoice(
    @PrimaryKey val id: Int = 0,
    @ColumnInfo(name = "hint_pending") val hintPending: Boolean,
)

@Entity(
    tableName = "browse_history_import_skip",
    primaryKeys = ["viewer_uid", "target_type", "target_id"],
)
data class HistoryImportSkip(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
)

private const val WORK_SOURCE = """
    (SELECT 0 AS viewer_uid, """ + LEGACY_WORK_TYPE + """ AS target_type, illustID AS target_id,
            time AS viewed_at, NULL AS title, illustJson AS payload, NULL AS thumbnail_url, NULL AS name,
            NULL AS metadata_revision, NULL AS metadata_viewer_state
     FROM illust_table WHERE illustID > 0 AND illustJson IS NOT NULL)
"""

private const val USER_SOURCE_ROWS = """
    (SELECT 0 AS viewer_uid, 'user' AS target_type, id AS target_id, updatedTime AS viewed_at,
            NULL AS title, json AS payload, NULL AS thumbnail_url, NULL AS name,
            NULL AS metadata_revision, NULL AS metadata_viewer_state
     FROM general_table WHERE id > 0 AND
"""
private const val USER_SOURCE = USER_SOURCE_ROWS + "recordType = 3)"

// Unary + prevents the timestamp index from sorting all matching author rows for every ID page.
private const val USER_SOURCE_BY_ID = USER_SOURCE_ROWS + "+recordType = 3)"

private const val NOT_SKIPPED = """
    NOT EXISTS (SELECT 1 FROM browse_history_import_skip s WHERE s.viewer_uid = :uid
        AND s.target_type = source.target_type AND s.target_id = source.target_id)
"""

private const val LEGACY_IMPORT_FILTER = """
    (:allDevice = 0 OR NOT EXISTS (
        SELECT 1 FROM browse_history d WHERE d.viewer_uid = 0
            AND d.target_type = source.target_type AND d.target_id = source.target_id
    )) AND """ + NOT_SKIPPED

private const val UNCOVERED = """
    NOT EXISTS (SELECT 1 FROM browse_history d WHERE d.viewer_uid = :uid
        AND d.target_type = source.target_type AND d.target_id = source.target_id
        AND d.viewed_at >= source.viewed_at)
"""

@Dao
interface HistoryImportDao {
    @Query("SELECT * FROM browse_history_import WHERE viewer_uid = :uid")
    fun job(uid: Long): HistoryImportJob?

    @Query("SELECT * FROM browse_history_import WHERE viewer_uid = :uid")
    fun observeJob(uid: Long): Flow<HistoryImportJob?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(job: HistoryImportJob)

    @Query(
        """
        UPDATE browse_history_import SET failure = :failure
        WHERE viewer_uid = :uid AND request_id = :requestId AND completed = 0
        """,
    )
    fun setFailure(uid: Long, requestId: String, failure: String?)

    @Query("DELETE FROM browse_history_import WHERE viewer_uid = :uid")
    fun deleteJob(uid: Long)

    @Query("SELECT * FROM browse_history_import_guide WHERE id = 0")
    fun guideChoice(): HistoryImportGuideChoice?

    @Query("SELECT * FROM browse_history_import_guide WHERE id = 0")
    fun observeGuideChoice(): Flow<HistoryImportGuideChoice?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveGuideChoice(choice: HistoryImportGuideChoice)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun skip(row: HistoryImportSkip)

    @Query("DELETE FROM browse_history_import_skip WHERE viewer_uid = :uid")
    fun clearSkips(uid: Long)

    @Query(
        """
        SELECT * FROM """ + WORK_SOURCE + """ source WHERE source.target_id > :afterId AND
        """ + LEGACY_IMPORT_FILTER + """ ORDER BY source.target_id LIMIT :limit
        """,
    )
    fun works(uid: Long, allDevice: Boolean, afterId: Long, limit: Int): List<HistoryRecord>

    @Query(
        """
        SELECT * FROM """ + USER_SOURCE_BY_ID + """ source WHERE source.target_id > :afterId AND
        """ + LEGACY_IMPORT_FILTER + """ ORDER BY source.target_id LIMIT :limit
        """,
    )
    fun users(uid: Long, allDevice: Boolean, afterId: Long, limit: Int): List<HistoryRecord>

    @Query(
        """
        SELECT source.* FROM browse_history source
        WHERE source.viewer_uid = 0 AND source.target_type = :type AND source.target_id > 0 AND source.target_id > :afterId
          AND """ + NOT_SKIPPED + """ ORDER BY source.target_id LIMIT :limit
        """,
    )
    fun device(uid: Long, type: String, afterId: Long, limit: Int): List<HistoryRecord>

    @Query("SELECT EXISTS (SELECT 1 FROM " + WORK_SOURCE + " source WHERE " + LEGACY_IMPORT_FILTER + " AND " + UNCOVERED + ")")
    fun hasUncoveredWork(uid: Long, allDevice: Boolean): Boolean

    @Query("SELECT EXISTS (SELECT 1 FROM " + USER_SOURCE + " source WHERE " + LEGACY_IMPORT_FILTER + " AND " + UNCOVERED + ")")
    fun hasUncoveredUser(uid: Long, allDevice: Boolean): Boolean

    @Query(
        """
        SELECT EXISTS (SELECT 1 FROM browse_history source
        WHERE source.viewer_uid = 0 AND source.target_type = :type AND source.target_id > 0 AND
        """ + NOT_SKIPPED + " AND " + UNCOVERED + ")",
    )
    fun hasUncoveredDevice(uid: Long, type: String): Boolean
}
