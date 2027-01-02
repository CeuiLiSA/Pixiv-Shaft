package ceui.pixiv.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface DiscoveryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(entity: DiscoveryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(entities: List<DiscoveryEntity>)

    @Query("SELECT * FROM discovery_table WHERE shown = 0 ORDER BY score DESC LIMIT :limit OFFSET :offset")
    fun getUnshown(limit: Int = 50, offset: Int = 0): List<DiscoveryEntity>

    // 初始化只用 ID，避免把整池的 illustJson 读入 CursorWindow。
    @Query("SELECT illustId FROM discovery_table WHERE shown = 0 ORDER BY score DESC LIMIT :limit OFFSET :offset")
    fun getUnshownIds(limit: Int, offset: Int = 0): List<Long>

    @Query("UPDATE discovery_table SET shown = 1 WHERE illustId = :illustId")
    fun markShown(illustId: Long)

    @Query("SELECT COUNT(*) FROM discovery_table")
    fun count(): Int

    @Query("SELECT COUNT(*) FROM discovery_table WHERE shown = 0")
    fun countUnshown(): Int

    @Query("DELETE FROM discovery_table WHERE illustId IN (:ids)")
    fun deleteByIds(ids: List<Long>)

    @Query("SELECT COUNT(*) > 0 FROM discovery_table WHERE illustId = :illustId")
    fun exists(illustId: Long): Boolean

    @Query("DELETE FROM discovery_table")
    fun deleteAll()

    @Query("UPDATE discovery_table SET score = :score WHERE illustId = :illustId")
    fun updateScore(illustId: Long, score: Float)

    @Query("SELECT illustId, score, authorId FROM discovery_table WHERE shown = 0 ORDER BY score DESC LIMIT :limit")
    fun unshownRanks(limit: Int): List<DiscoveryRank>

    @Query("SELECT * FROM discovery_table WHERE illustId IN (:ids)")
    fun rows(ids: List<Long>): List<DiscoveryEntity>

    @Query("SELECT * FROM discovery_table WHERE illustId > :after AND shown = 0 ORDER BY illustId LIMIT :limit")
    fun unshownAfter(after: Long, limit: Int): List<DiscoveryEntity>

    @Query("SELECT * FROM discovery_table WHERE illustId > :after AND metadataRevision IS NULL ORDER BY illustId LIMIT :limit")
    fun inlineAfter(after: Long, limit: Int): List<DiscoveryEntity>

    @Query(
        """
        UPDATE discovery_table SET illustJson = :summary, metadataRevision = :revision
        WHERE illustId = :id AND collectedTime = :collectedTime AND illustJson = :original AND metadataRevision IS NULL
    """
    )
    fun detach(id: Long, collectedTime: Long, original: String, summary: String, revision: String): Int

    @Query("SELECT illustId, metadataRevision FROM discovery_table WHERE illustId IN (:ids) AND metadataRevision IS NOT NULL")
    fun metadataRefs(ids: List<Long>): List<DiscoveryMetadataRef>

    @Query(
        """
        SELECT illustId, metadataRevision FROM discovery_table
        WHERE illustId NOT IN (SELECT illustId FROM discovery_table ORDER BY score DESC LIMIT :keep)
    """
    )
    fun rowsToEvict(keep: Int): List<DiscoveryEvictionRow>
}

data class DiscoveryRank(val illustId: Long, val score: Float, val authorId: Long)

data class DiscoveryMetadataRef(val illustId: Long, val metadataRevision: String)

data class DiscoveryEvictionRow(val illustId: Long, val metadataRevision: String?)
