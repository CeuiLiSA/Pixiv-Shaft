package ceui.lisa.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Entity(tableName = "merged_series_export", primaryKeys = ["scope", "pending"])
data class MergedSeriesExportRecord(
    val scope: String,
    val pending: Boolean,
    val uri: String,
    val headerDigest: String,
    val chapterDigests: String,
    val fileDigest: String,
)

@Dao
interface MergedSeriesExportDao {
    @Query("SELECT * FROM merged_series_export WHERE scope = :scope AND pending = :pending")
    suspend fun find(scope: String, pending: Boolean): MergedSeriesExportRecord?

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
