package ceui.pixiv.sync

internal class FakeSyncStore : SyncStore {
    private var ownerUid: Long? = null
    private var deviceId: String = "test_device_01"
    private val accounts = HashMap<Long, SyncAccountState>()
    private val collectionStates = HashMap<Pair<Long, String>, SyncCollectionState>()
    private val recordStates = HashMap<Triple<Long, String, String>, SyncRecordState>()
    private val outbox = LinkedHashMap<Triple<Long, String, String>, SyncOutboxItem>()

    override suspend fun getOwnerUid(): Long? = ownerUid

    override suspend fun setOwnerUid(uid: Long?) {
        ownerUid = uid?.takeIf { it > 0L }
    }

    override suspend fun getOrCreateDeviceId(): String = deviceId

    override suspend fun getAccountState(uid: Long): SyncAccountState? = accounts[uid]

    override suspend fun upsertAccountState(state: SyncAccountState) {
        accounts[state.uid] = state
    }

    override suspend fun getCollectionStates(
        uid: Long,
        collections: Set<String>,
    ): List<SyncCollectionState> = collectionStates.values.filter { it.uid == uid && it.collection in collections }

    override suspend fun upsertCollectionStates(states: List<SyncCollectionState>) {
        states.forEach { collectionStates[it.uid to it.collection] = it }
    }

    override suspend fun getRecordState(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncRecordState? = recordStates[Triple(uid, collection, entityKey)]

    override suspend fun getRecordStates(
        uid: Long,
        collections: Set<String>,
    ): List<SyncRecordState> = recordStates.values.filter { it.uid == uid && it.collection in collections }

    override suspend fun upsertRecordStates(states: List<SyncRecordState>) {
        states.forEach { recordStates[Triple(it.uid, it.collection, it.entityKey)] = it }
    }

    override suspend fun deleteRecordStatesForCollections(uid: Long, collections: Set<String>) {
        recordStates.keys.removeAll { it.first == uid && it.second in collections }
    }

    override suspend fun upsertOutbox(item: SyncOutboxItem) {
        outbox[Triple(item.uid, item.collection, item.entityKey)] = item
    }

    override suspend fun upsertOutboxBatch(items: List<SyncOutboxItem>) {
        items.forEach { upsertOutbox(it) }
    }

    override suspend fun getOutboxItem(
        uid: Long,
        collection: String,
        entityKey: String,
    ): SyncOutboxItem? = outbox[Triple(uid, collection, entityKey)]

    override suspend fun getPendingOutbox(
        uid: Long,
        collections: Set<String>,
        nowMs: Long,
        limit: Int,
    ): List<SyncOutboxItem> = outbox.values
        .filter { it.uid == uid && it.collection in collections && it.nextRetryAt <= nowMs }
        .sortedBy { it.enqueuedAt }
        .take(limit)

    override suspend fun getAllOutboxKeys(uid: Long, collection: String): Set<String> =
        outbox.values.filter { it.uid == uid && it.collection == collection }.mapTo(HashSet()) { it.entityKey }

    override suspend fun countOutbox(uid: Long, collections: Set<String>?): Int =
        outbox.values.count { it.uid == uid && (collections == null || it.collection in collections) }

    override suspend fun deleteOutbox(uid: Long, collection: String, entityKey: String) {
        outbox.remove(Triple(uid, collection, entityKey))
    }

    override suspend fun updateOutboxRetry(
        uid: Long,
        collection: String,
        entityKey: String,
        attempts: Int,
        nextRetryAt: Long,
    ) {
        val key = Triple(uid, collection, entityKey)
        outbox[key]?.let { outbox[key] = it.copy(attempts = attempts, nextRetryAt = nextRetryAt) }
    }

    override suspend fun clearAccount(uid: Long) {
        accounts.remove(uid)
        collectionStates.keys.removeAll { it.first == uid }
        recordStates.keys.removeAll { it.first == uid }
        outbox.keys.removeAll { it.first == uid }
    }
}
