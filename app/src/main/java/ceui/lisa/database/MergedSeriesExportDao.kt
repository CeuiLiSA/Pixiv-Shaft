package ceui.lisa.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Entity(
    tableName = "merged_series_export",
    primaryKeys = ["scope", "pending"],
    indices = [Index("supplementFor")],
)
data class MergedSeriesExportRecord(
    val scope: String,
    val pending: Boolean,
    val uri: String,
    val headerDigest: String,
    val chapterDigests: String,
    val fileDigest: String,
    val chapterIds: String? = null,
    val supplementFor: String? = null,
    val replacesUri: String? = null,
)

@Dao
interface MergedSeriesExportDao {
    @Query("SELECT * FROM merged_series_export WHERE scope = :scope AND pending = :pending")
    suspend fun find(scope: String, pending: Boolean): MergedSeriesExportRecord?

    @Query("SELECT * FROM merged_series_export WHERE supplementFor = :scope")
    suspend fun supplements(scope: String): List<MergedSeriesExportRecord>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(record: MergedSeriesExportRecord)

    @Query("DELETE FROM merged_series_export WHERE scope = :scope AND pending = 1")
    suspend fun clearPending(scope: String)

    @Transaction
    suspend fun publish(record: MergedSeriesExportRecord) {
        put(record.copy(pending = false))
        clearPending(record.scope)
    }
}
