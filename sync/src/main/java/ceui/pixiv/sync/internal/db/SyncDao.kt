package ceui.pixiv.sync.internal.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
internal interface SyncDao {
    @Query("SELECT value FROM sync_meta_kv WHERE key = :key LIMIT 1")
    suspend fun getMeta(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMeta(entry: SyncMetaKvEntity)

    @Query("DELETE FROM sync_meta_kv WHERE key = :key")
    suspend fun deleteMeta(key: String)

    @Query("SELECT * FROM sync_account_state WHERE uid = :uid LIMIT 1")
    suspend fun getAccountState(uid: Long): SyncAccountStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAccountState(state: SyncAccountStateEntity)

    @Query("DELETE FROM sync_account_state WHERE uid = :uid")
    suspend fun deleteAccountState(uid: Long)

    @Query(
        "SELECT * FROM sync_collection_state " +
            "WHERE uid = :uid AND collection IN (:collections)",
    )
    suspend fun getCollectionStates(
        uid: Long,
        collections: List<String>,
    ): List<SyncCollectionStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCollectionStates(states: List<SyncCollectionStateEntity>)

    @Query("DELETE FROM sync_collection_state WHERE uid = :uid")
    suspend fun deleteCollectionStatesForUid(uid: Long)

    @Query(
        "SELECT * FROM sync_record_state " +
            "WHERE uid = :uid AND collection = :collection AND entity_key = :entityKey LIMIT 1",
    )
    suspend fun getRecordState(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncRecordStateEntity?

    @Query(
        "SELECT * FROM sync_record_state " +
            "WHERE uid = :uid AND collection IN (:collections)",
    )
    suspend fun getRecordStates(
        uid: Long,
        collections: List<String>,
    ): List<SyncRecordStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRecordStates(states: List<SyncRecordStateEntity>)

    @Query(
        "DELETE FROM sync_record_state " +
            "WHERE uid = :uid AND collection IN (:collections)",
    )
    suspend fun deleteRecordStatesForCollections(
        uid: Long,
        collections: List<String>,
    )

    @Query("DELETE FROM sync_record_state WHERE uid = :uid")
    suspend fun deleteRecordStatesForUid(uid: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOutbox(item: SyncOutboxEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOutboxBatch(items: List<SyncOutboxEntity>)

    @Query(
        "SELECT * FROM sync_outbox " +
            "WHERE uid = :uid AND collection = :collection AND entity_key = :entityKey LIMIT 1",
    )
    suspend fun getOutboxItem(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncOutboxEntity?

    @Query(
        "SELECT * FROM sync_outbox " +
            "WHERE uid = :uid AND collection IN (:collections) AND next_retry_at <= :nowMs " +
            "ORDER BY enqueued_at ASC LIMIT :limit",
    )
    suspend fun getPendingOutbox(
        uid: Long,
        collections: List<String>,
        nowMs: Long,
        limit: Int,
    ): List<SyncOutboxEntity>

    @Query(
        "SELECT entity_key FROM sync_outbox " +
            "WHERE uid = :uid AND collection = :collection",
    )
    suspend fun getAllOutboxKeys(
        uid: Long,
        collection: String,
    ): List<String>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE uid = :uid")
    suspend fun countAllOutbox(uid: Long): Int

    @Query(
        "SELECT COUNT(*) FROM sync_outbox " +
            "WHERE uid = :uid AND collection IN (:collections)",
    )
    suspend fun countOutboxInCollections(
        uid: Long,
        collections: List<String>,
    ): Int

    @Query(
        "DELETE FROM sync_outbox " +
            "WHERE uid = :uid AND collection = :collection AND entity_key = :entityKey",
    )
    suspend fun deleteOutbox(
        uid: Long,
        collection: String,
        entityKey: String,
    )

    @Query("DELETE FROM sync_outbox WHERE uid = :uid")
    suspend fun deleteOutboxForUid(uid: Long)

    @Query(
        "UPDATE sync_outbox SET attempts = :attempts, next_retry_at = :nextRetryAt " +
            "WHERE uid = :uid AND collection = :collection AND entity_key = :entityKey",
    )
    suspend fun updateOutboxRetry(
        uid: Long,
        collection: String,
        entityKey: String,
        attempts: Int,
        nextRetryAt: Long,
    )
}
