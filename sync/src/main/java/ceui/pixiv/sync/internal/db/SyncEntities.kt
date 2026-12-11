package ceui.pixiv.sync.internal.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "sync_meta_kv")
internal data class SyncMetaKvEntity(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,
    @ColumnInfo(name = "value")
    val value: String,
)

@Entity(tableName = "sync_account_state")
internal data class SyncAccountStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "uid")
    val uid: Long,
    @ColumnInfo(name = "generation")
    val generation: String,
    @ColumnInfo(name = "cursor_seq")
    val cursorSeq: Long,
    @ColumnInfo(name = "last_sync_at")
    val lastSyncAt: Long,
    @ColumnInfo(name = "last_server_head_seq")
    val lastServerHeadSeq: Long,
    @ColumnInfo(name = "bootstrapped")
    val bootstrapped: Boolean,
)

@Entity(
    tableName = "sync_collection_state",
    primaryKeys = ["uid", "collection"],
)
internal data class SyncCollectionStateEntity(
    @ColumnInfo(name = "uid")
    val uid: Long,
    @ColumnInfo(name = "collection")
    val collection: String,
    @ColumnInfo(name = "generation")
    val generation: String,
    @ColumnInfo(name = "cursor_seq")
    val cursorSeq: Long,
    @ColumnInfo(name = "bootstrapped")
    val bootstrapped: Boolean,
)

@Entity(
    tableName = "sync_record_state",
    primaryKeys = ["uid", "collection", "entity_key"],
    indices = [
        Index(value = ["uid", "collection"]),
    ],
)
internal data class SyncRecordStateEntity(
    @ColumnInfo(name = "uid")
    val uid: Long,
    @ColumnInfo(name = "collection")
    val collection: String,
    @ColumnInfo(name = "entity_key")
    val entityKey: String,
    @ColumnInfo(name = "rev")
    val rev: Long,
    @ColumnInfo(name = "deleted")
    val deleted: Boolean,
    @ColumnInfo(name = "local_hash")
    val localHash: String,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "sync_outbox",
    primaryKeys = ["uid", "collection", "entity_key"],
    indices = [
        Index(value = ["uid", "next_retry_at", "enqueued_at"]),
    ],
)
internal data class SyncOutboxEntity(
    @ColumnInfo(name = "uid")
    val uid: Long,
    @ColumnInfo(name = "collection")
    val collection: String,
    @ColumnInfo(name = "entity_key")
    val entityKey: String,
    @ColumnInfo(name = "op_id")
    val opId: String,
    @ColumnInfo(name = "deleted")
    val deleted: Boolean,
    @ColumnInfo(name = "client_updated_at")
    val clientUpdatedAt: Long,
    @ColumnInfo(name = "base_rev")
    val baseRev: Long,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String?,
    @ColumnInfo(name = "enqueued_at")
    val enqueuedAt: Long,
    @ColumnInfo(name = "attempts")
    val attempts: Int,
    @ColumnInfo(name = "next_retry_at")
    val nextRetryAt: Long,
)
