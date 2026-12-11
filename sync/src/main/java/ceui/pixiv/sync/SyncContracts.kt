package ceui.pixiv.sync

import java.util.UUID

public fun interface SyncClock {
    public fun nowMs(): Long
}

public object SystemSyncClock : SyncClock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

public fun interface SyncIdGenerator {
    public fun nextOpId(): String
}

public object UuidSyncIdGenerator : SyncIdGenerator {
    override fun nextOpId(): String = UUID.randomUUID().toString()
}

public interface SyncTransport {
    public suspend fun fetchMeta(uid: Long): SyncMeta

    public suspend fun fetchChanges(
        uid: Long,
        collections: Set<String>,
        afterSeq: Long,
        limit: Int,
        generation: String?,
    ): SyncChangesPage

    public suspend fun pushMutations(
        uid: Long,
        deviceId: String,
        clientTimeMs: Long,
        mutations: List<SyncMutationInput>,
    ): SyncMutationBatchResponse
}

public interface SyncCollectionAdapter {
    public val collection: String

    /** Reads the current active local records for this collection. */
    public suspend fun readAllLocal(): List<SyncRecord>

    /**
     * Normalizes a remote or local JSON payload into the adapter's canonical serialization
     * so cross-platform key ordering / unknown-field differences never trigger ping-pong pushes.
     */
    public fun canonicalizePayload(payloadJson: String?): String? = payloadJson

    /** Applies incremental remote records (including tombstones where `deleted == true`). */
    public suspend fun applyRemote(records: List<SyncRecord>)

    /**
     * Reconciles full active remote state after `resetRequired` (e.g. >90 days offline or
     * generation rotated). Local items whose `entityKey` is in [preservedOutboxKeys] must NOT
     * be deleted because they represent unsent local changes.
     */
    public suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    )
}

public interface SyncStore {
    public suspend fun getOwnerUid(): Long?

    public suspend fun setOwnerUid(uid: Long?)

    public suspend fun getOrCreateDeviceId(): String

    public suspend fun getAccountState(uid: Long): SyncAccountState?

    public suspend fun upsertAccountState(state: SyncAccountState)

    public suspend fun getCollectionStates(
        uid: Long,
        collections: Set<String>,
    ): List<SyncCollectionState>

    public suspend fun upsertCollectionStates(states: List<SyncCollectionState>)

    public suspend fun getRecordState(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncRecordState?

    public suspend fun getRecordStates(
        uid: Long,
        collections: Set<String>,
    ): List<SyncRecordState>

    public suspend fun upsertRecordStates(states: List<SyncRecordState>)

    public suspend fun deleteRecordStatesForCollections(
        uid: Long,
        collections: Set<String>,
    )

    public suspend fun upsertOutbox(item: SyncOutboxItem)

    public suspend fun upsertOutboxBatch(items: List<SyncOutboxItem>)

    public suspend fun getOutboxItem(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncOutboxItem?

    public suspend fun getPendingOutbox(
        uid: Long,
        collections: Set<String>,
        nowMs: Long,
        limit: Int,
    ): List<SyncOutboxItem>

    public suspend fun getAllOutboxKeys(
        uid: Long,
        collection: String,
    ): Set<String>

    public suspend fun countOutbox(
        uid: Long,
        collections: Set<String>? = null,
    ): Int

    public suspend fun deleteOutbox(
        uid: Long,
        collection: String,
        entityKey: String,
    )

    public suspend fun updateOutboxRetry(
        uid: Long,
        collection: String,
        entityKey: String,
        attempts: Int,
        nextRetryAt: Long,
    )

    public suspend fun clearAccount(uid: Long)
}
