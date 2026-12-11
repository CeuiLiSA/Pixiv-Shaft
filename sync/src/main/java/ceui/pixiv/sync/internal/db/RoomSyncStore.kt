package ceui.pixiv.sync.internal.db

import android.content.Context
import androidx.room.withTransaction
import ceui.pixiv.sync.SyncAccountState
import ceui.pixiv.sync.SyncCollectionState
import ceui.pixiv.sync.SyncOutboxItem
import ceui.pixiv.sync.SyncRecordState
import ceui.pixiv.sync.SyncStore
import java.util.UUID

public class RoomSyncStore private constructor(
    private val db: SyncDatabase,
) : SyncStore {
    private val dao: SyncDao get() = db.syncDao()

    override suspend fun getOwnerUid(): Long? =
        dao.getMeta(KEY_OWNER_UID)?.toLongOrNull()?.takeIf { it > 0L }

    override suspend fun setOwnerUid(uid: Long?) {
        if (uid == null || uid <= 0L) {
            dao.deleteMeta(KEY_OWNER_UID)
        } else {
            dao.putMeta(SyncMetaKvEntity(KEY_OWNER_UID, uid.toString()))
        }
    }

    override suspend fun getOrCreateDeviceId(): String {
        dao.getMeta(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }?.let { return it }
        val generated = "android_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        dao.putMeta(SyncMetaKvEntity(KEY_DEVICE_ID, generated))
        return generated
    }

    override suspend fun getAccountState(uid: Long): SyncAccountState? =
        dao.getAccountState(uid)?.toModel()

    override suspend fun upsertAccountState(state: SyncAccountState) {
        dao.upsertAccountState(state.toEntity())
    }

    override suspend fun getCollectionStates(
        uid: Long,
        collections: Set<String>,
    ): List<SyncCollectionState> {
        if (collections.isEmpty()) return emptyList()
        return dao.getCollectionStates(uid, collections.toList()).map { it.toModel() }
    }

    override suspend fun upsertCollectionStates(states: List<SyncCollectionState>) {
        if (states.isEmpty()) return
        dao.upsertCollectionStates(states.map { it.toEntity() })
    }

    override suspend fun getRecordState(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncRecordState? = dao.getRecordState(uid, collection, entityKey)?.toModel()

    override suspend fun getRecordStates(
        uid: Long,
        collections: Set<String>,
    ): List<SyncRecordState> {
        if (collections.isEmpty()) return emptyList()
        return dao.getRecordStates(uid, collections.toList()).map { it.toModel() }
    }

    override suspend fun upsertRecordStates(states: List<SyncRecordState>) {
        if (states.isEmpty()) return
        dao.upsertRecordStates(states.map { it.toEntity() })
    }

    override suspend fun deleteRecordStatesForCollections(
        uid: Long,
        collections: Set<String>,
    ) {
        if (collections.isEmpty()) return
        dao.deleteRecordStatesForCollections(uid, collections.toList())
    }

    override suspend fun upsertOutbox(item: SyncOutboxItem) {
        dao.upsertOutbox(item.toEntity())
    }

    override suspend fun upsertOutboxBatch(items: List<SyncOutboxItem>) {
        if (items.isEmpty()) return
        dao.upsertOutboxBatch(items.map { it.toEntity() })
    }

    override suspend fun getOutboxItem(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncOutboxItem? = dao.getOutboxItem(uid, collection, entityKey)?.toModel()

    override suspend fun getPendingOutbox(
        uid: Long,
        collections: Set<String>,
        nowMs: Long,
        limit: Int,
    ): List<SyncOutboxItem> {
        if (collections.isEmpty() || limit <= 0) return emptyList()
        return dao.getPendingOutbox(uid, collections.toList(), nowMs, limit).map { it.toModel() }
    }

    override suspend fun getAllOutboxKeys(
        uid: Long,
        collection: String,
    ): Set<String> = dao.getAllOutboxKeys(uid, collection).toHashSet()

    override suspend fun countOutbox(
        uid: Long,
        collections: Set<String>?,
    ): Int = when {
        collections == null -> dao.countAllOutbox(uid)
        collections.isEmpty() -> 0
        else -> dao.countOutboxInCollections(uid, collections.toList())
    }

    override suspend fun deleteOutbox(
        uid: Long,
        collection: String,
        entityKey: String,
    ) {
        dao.deleteOutbox(uid, collection, entityKey)
    }

    override suspend fun updateOutboxRetry(
        uid: Long,
        collection: String,
        entityKey: String,
        attempts: Int,
        nextRetryAt: Long,
    ) {
        dao.updateOutboxRetry(uid, collection, entityKey, attempts, nextRetryAt)
    }

    override suspend fun clearAccount(uid: Long) {
        db.withTransaction {
            dao.deleteAccountState(uid)
            dao.deleteCollectionStatesForUid(uid)
            dao.deleteRecordStatesForUid(uid)
            dao.deleteOutboxForUid(uid)
        }
    }

    public fun close() {
        db.close()
    }

    public companion object {
        private const val KEY_OWNER_UID: String = "owner_uid"
        private const val KEY_DEVICE_ID: String = "device_id"

        public fun open(
            context: Context,
            dbName: String = SyncDatabase.DB_NAME,
        ): RoomSyncStore = RoomSyncStore(SyncDatabase.create(context, dbName))
    }
}

private fun SyncAccountStateEntity.toModel(): SyncAccountState = SyncAccountState(
    uid = uid,
    generation = generation,
    cursorSeq = cursorSeq,
    lastSyncAt = lastSyncAt,
    lastServerHeadSeq = lastServerHeadSeq,
    bootstrapped = bootstrapped,
)

private fun SyncAccountState.toEntity(): SyncAccountStateEntity = SyncAccountStateEntity(
    uid = uid,
    generation = generation,
    cursorSeq = cursorSeq,
    lastSyncAt = lastSyncAt,
    lastServerHeadSeq = lastServerHeadSeq,
    bootstrapped = bootstrapped,
)

private fun SyncCollectionStateEntity.toModel(): SyncCollectionState = SyncCollectionState(
    uid = uid,
    collection = collection,
    generation = generation,
    cursorSeq = cursorSeq,
    bootstrapped = bootstrapped,
)

private fun SyncCollectionState.toEntity(): SyncCollectionStateEntity = SyncCollectionStateEntity(
    uid = uid,
    collection = collection,
    generation = generation,
    cursorSeq = cursorSeq,
    bootstrapped = bootstrapped,
)

private fun SyncRecordStateEntity.toModel(): SyncRecordState = SyncRecordState(
    uid = uid,
    collection = collection,
    entityKey = entityKey,
    rev = rev,
    deleted = deleted,
    localHash = localHash,
    updatedAt = updatedAt,
)

private fun SyncRecordState.toEntity(): SyncRecordStateEntity = SyncRecordStateEntity(
    uid = uid,
    collection = collection,
    entityKey = entityKey,
    rev = rev,
    deleted = deleted,
    localHash = localHash,
    updatedAt = updatedAt,
)

private fun SyncOutboxEntity.toModel(): SyncOutboxItem = SyncOutboxItem(
    uid = uid,
    collection = collection,
    entityKey = entityKey,
    opId = opId,
    deleted = deleted,
    clientUpdatedAt = clientUpdatedAt,
    baseRev = baseRev,
    payloadJson = payloadJson,
    enqueuedAt = enqueuedAt,
    attempts = attempts,
    nextRetryAt = nextRetryAt,
)

private fun SyncOutboxItem.toEntity(): SyncOutboxEntity = SyncOutboxEntity(
    uid = uid,
    collection = collection,
    entityKey = entityKey,
    opId = opId,
    deleted = deleted,
    clientUpdatedAt = clientUpdatedAt,
    baseRev = baseRev,
    payloadJson = payloadJson,
    enqueuedAt = enqueuedAt,
    attempts = attempts,
    nextRetryAt = nextRetryAt,
)
