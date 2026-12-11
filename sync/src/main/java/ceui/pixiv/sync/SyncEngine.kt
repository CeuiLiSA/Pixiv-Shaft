package ceui.pixiv.sync

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public class SyncEngine(
    private val store: SyncStore,
    private val transport: SyncTransport,
    adapters: List<SyncCollectionAdapter>,
    private val policy: SyncPolicy = SyncPolicy(),
    private val clock: SyncClock = SystemSyncClock,
    private val idGenerator: SyncIdGenerator = UuidSyncIdGenerator,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    scope: CoroutineScope? = null,
) {
    private val adapterMap: Map<String, SyncCollectionAdapter> = adapters.associateBy { it.collection }
    private val scope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + ioDispatcher)
    private val syncMutex: Mutex = Mutex()
    private val applyRemoteDepth: AtomicInteger = AtomicInteger(0)

    private var debounceJob: Job? = null
    private val debounceLock: Any = Any()

    private val _state: MutableStateFlow<SyncState> = MutableStateFlow(
        SyncState.Idle(uid = 0L, lastSyncAt = 0L, pendingCount = 0),
    )
    public val state: StateFlow<SyncState> = _state.asStateFlow()

    public val isApplyingRemote: Boolean
        get() = applyRemoteDepth.get() > 0

    public suspend fun getOwnerUid(): Long? = store.getOwnerUid()

    public suspend fun getAccountState(uid: Long): SyncAccountState? = store.getAccountState(uid)

    public suspend fun pendingCount(
        uid: Long,
        collections: Set<String>? = null,
    ): Int = store.countOutbox(uid, collections)

    /**
     * Binds local global tables to [uid]. When switching from a previous owner on Android,
     * optionally clears the previous account's sync tracking state (without touching local user data).
     */
    public suspend fun bindOwner(
        uid: Long,
        clearPreviousAccount: Boolean = false,
    ): Unit = syncMutex.withLock {
        require(uid > 0L) { "uid must be positive" }
        val previous = store.getOwnerUid()
        if (clearPreviousAccount && previous != null && previous != uid) {
            store.clearAccount(previous)
        }
        store.setOwnerUid(uid)
        val account = store.getAccountState(uid)
        val pending = store.countOutbox(uid)
        _state.value = SyncState.Idle(
            uid = uid,
            lastSyncAt = account?.lastSyncAt ?: 0L,
            pendingCount = pending,
        )
    }

    /**
     * Enqueues a local upsert into the coalescing outbox. Returns false if ignored
     * (applying remote change, invalid uid, wrong sync owner, or identical to already-synced state).
     */
    public suspend fun enqueueLocalUpsert(
        uid: Long,
        collection: String,
        entityKey: String,
        payloadJson: String,
        updatedAt: Long = clock.nowMs(),
    ): Boolean = enqueueLocal(
        uid = uid,
        collection = collection,
        entityKey = entityKey,
        deleted = false,
        payloadJson = payloadJson,
        updatedAt = updatedAt,
    )

    public suspend fun enqueueLocalDelete(
        uid: Long,
        collection: String,
        entityKey: String,
        updatedAt: Long = clock.nowMs(),
    ): Boolean = enqueueLocal(
        uid = uid,
        collection = collection,
        entityKey = entityKey,
        deleted = true,
        payloadJson = null,
        updatedAt = updatedAt,
    )

    private suspend fun enqueueLocal(
        uid: Long,
        collection: String,
        entityKey: String,
        deleted: Boolean,
        payloadJson: String?,
        updatedAt: Long,
    ): Boolean {
        if (uid <= 0L || isApplyingRemote || collection !in adapterMap) return false
        val owner = store.getOwnerUid()
        if (owner != null && owner != uid) return false

        val normalizedKey = entityKey.trim()
        if (normalizedKey.isEmpty()) return false

        val canonicalPayload = if (deleted) null else canonicalize(collection, payloadJson)
        val newHash = SyncHasher.hashRecord(deleted, canonicalPayload)
        val known = store.getRecordState(uid, collection, normalizedKey)
        val existingOutbox = store.getOutboxItem(uid, collection, normalizedKey)

        // Skip true no-op: matches last synced state and nothing pending for this key.
        if (existingOutbox == null && known != null && known.deleted == deleted && known.localHash == newHash) {
            return false
        }
        // Skip duplicate pending mutation with identical payload & deletion flag.
        if (existingOutbox != null &&
            existingOutbox.deleted == deleted &&
            SyncHasher.hashRecord(existingOutbox.deleted, canonicalize(collection, existingOutbox.payloadJson)) == newHash
        ) {
            return false
        }

        val now = clock.nowMs()
        val effectiveTime = if (updatedAt > 0L) updatedAt else now
        store.upsertOutbox(
            SyncOutboxItem(
                uid = uid,
                collection = collection,
                entityKey = normalizedKey,
                opId = idGenerator.nextOpId(),
                deleted = deleted,
                clientUpdatedAt = effectiveTime,
                baseRev = existingOutbox?.baseRev ?: known?.rev ?: 0L,
                payloadJson = canonicalPayload,
                enqueuedAt = now,
                attempts = 0,
                nextRetryAt = 0L,
            ),
        )
        return true
    }

    public fun scheduleDebouncedSync(
        uid: Long,
        enabledCollections: Set<String>,
        delayMs: Long = policy.debounceMs,
    ) {
        if (uid <= 0L || enabledCollections.isEmpty()) return
        synchronized(debounceLock) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                syncNow(uid = uid, enabledCollections = enabledCollections, forcePull = false)
            }
        }
    }

    public fun cancelPendingScheduledSync() {
        synchronized(debounceLock) {
            debounceJob?.cancel()
            debounceJob = null
        }
    }

    /**
     * Scans local collection adapters against [SyncStore.getRecordStates] to capture any
     * mutations made outside direct write hooks (e.g., legacy Java UI, backup restores, batch deletes).
     */
    public suspend fun reconcileLocalDiffs(
        uid: Long,
        enabledCollections: Set<String>,
    ): Int {
        if (uid <= 0L) return 0
        val activeCollections = enabledCollections.filterTo(LinkedHashSet()) { it in adapterMap }
        if (activeCollections.isEmpty()) return 0

        val knownStates = store.getRecordStates(uid, activeCollections)
            .associateBy { it.collection to it.entityKey }
        val now = clock.nowMs()
        val toEnqueue = ArrayList<SyncOutboxItem>()

        for (collection in activeCollections) {
            val adapter = adapterMap[collection] ?: continue
            val localRecords = adapter.readAllLocal()
            val localByKey = HashMap<String, SyncRecord>(localRecords.size)
            for (record in localRecords) {
                if (record.deleted) continue
                localByKey[record.entityKey] = record
                val known = knownStates[collection to record.entityKey]
                val canonicalPayload = canonicalize(collection, record.payloadJson)
                val localHash = SyncHasher.hashRecord(false, canonicalPayload)
                if (known == null || known.deleted || known.localHash != localHash) {
                    val existingOutbox = store.getOutboxItem(uid, collection, record.entityKey)
                    val outboxHash = existingOutbox?.let {
                        SyncHasher.hashRecord(it.deleted, canonicalize(collection, it.payloadJson))
                    }
                    if (existingOutbox == null || existingOutbox.deleted || outboxHash != localHash) {
                        toEnqueue.add(
                            SyncOutboxItem(
                                uid = uid,
                                collection = collection,
                                entityKey = record.entityKey,
                                opId = idGenerator.nextOpId(),
                                deleted = false,
                                clientUpdatedAt = record.updatedAt.takeIf { it > 0L } ?: now,
                                baseRev = existingOutbox?.baseRev ?: known?.rev ?: 0L,
                                payloadJson = canonicalPayload,
                                enqueuedAt = now,
                                attempts = 0,
                                nextRetryAt = 0L,
                            ),
                        )
                    }
                }
            }

            // Detect deletions: previously synced active record is now gone locally.
            for ((pair, known) in knownStates) {
                if (pair.first != collection || known.deleted) continue
                val key = pair.second
                if (key !in localByKey) {
                    val existingOutbox = store.getOutboxItem(uid, collection, key)
                    if (existingOutbox == null || !existingOutbox.deleted) {
                        toEnqueue.add(
                            SyncOutboxItem(
                                uid = uid,
                                collection = collection,
                                entityKey = key,
                                opId = idGenerator.nextOpId(),
                                deleted = true,
                                clientUpdatedAt = now,
                                baseRev = existingOutbox?.baseRev ?: known.rev,
                                payloadJson = null,
                                enqueuedAt = now,
                                attempts = 0,
                                nextRetryAt = 0L,
                            ),
                        )
                    }
                }
            }
        }

        if (toEnqueue.isNotEmpty()) {
            store.upsertOutboxBatch(toEnqueue)
        }
        return toEnqueue.size
    }

    public suspend fun syncNow(
        uid: Long,
        enabledCollections: Set<String>,
        forcePull: Boolean = false,
    ): SyncState = syncMutex.withLock {
        if (uid <= 0L) {
            return@withLock SyncState.Idle(uid = 0L, lastSyncAt = 0L, pendingCount = 0).also {
                _state.value = it
            }
        }
        val activeCollections = enabledCollections.filterTo(LinkedHashSet()) { it in adapterMap }
        if (activeCollections.isEmpty()) {
            val pending = store.countOutbox(uid)
            val account = store.getAccountState(uid)
            return@withLock SyncState.Idle(uid, account?.lastSyncAt ?: 0L, pending).also {
                _state.value = it
            }
        }

        val owner = store.getOwnerUid()
        if (owner == null) {
            store.setOwnerUid(uid)
        } else if (owner != uid) {
            val pending = store.countOutbox(owner)
            return@withLock SyncState.AccountMismatch(
                ownerUid = owner,
                currentUid = uid,
                pendingCount = pending,
            ).also { _state.value = it }
        }

        val savedCollectionStates = store.getCollectionStates(uid, activeCollections)
            .associateBy { it.collection }
        val collectionStates = LinkedHashMap<String, SyncCollectionState>(activeCollections.size)
        for (collection in activeCollections) {
            collectionStates[collection] = savedCollectionStates[collection]
                ?: SyncCollectionState(uid = uid, collection = collection)
        }

        val toBootstrap = activeCollections.filterTo(LinkedHashSet()) {
            collectionStates[it]?.bootstrapped != true
        }
        val alreadyBootstrapped = activeCollections.filterTo(LinkedHashSet()) {
            collectionStates[it]?.bootstrapped == true
        }

        // Capture any out-of-band / offline local edits BEFORE touching the network so
        // pendingCount is accurate while offline and edits survive a future resetRequired.
        if (alreadyBootstrapped.isNotEmpty()) {
            reconcileLocalDiffs(uid, alreadyBootstrapped)
        }

        val initialPending = store.countOutbox(uid, activeCollections)
        _state.value = SyncState.Syncing(uid, SyncPhase.CHECKING_META, initialPending)

        return@withLock try {
            val meta = transport.fetchMeta(uid)
            if (!meta.enabled) {
                val disabled = SyncState.Disabled(
                    uid = uid,
                    reason = "server_disabled",
                    pendingCount = store.countOutbox(uid, activeCollections),
                )
                _state.value = disabled
                return@withLock disabled
            }

            val account = store.getAccountState(uid) ?: SyncAccountState(uid = uid)
            val batchSize = meta.maxBatchSize.coerceIn(1, 100)

            if (toBootstrap.isNotEmpty()) {
                val bootstrappedStates = runBootstrap(uid, toBootstrap, meta)
                collectionStates.putAll(bootstrappedStates)
            }

            if (alreadyBootstrapped.isNotEmpty()) {
                pullCollectionsGroupedByCursor(
                    uid = uid,
                    collections = alreadyBootstrapped,
                    collectionStates = collectionStates,
                    meta = meta,
                    forcePull = forcePull,
                )
            }

            // Push pending outbox items.
            val deviceId = store.getOrCreateDeviceId()
            val maxMetaHead = meta.maxHeadSeq(activeCollections)
            val pushOutcome = drainOutbox(
                uid = uid,
                activeCollections = activeCollections,
                deviceId = deviceId,
                batchSize = batchSize,
                collectionStates = collectionStates,
                maxMetaHead = maxMetaHead,
            )

            // If server rejected entries as stale without inline items or another device
            // interleaved changes during push, follow up with a targeted pull.
            if (pushOutcome.followUpPullCollections.isNotEmpty()) {
                pullCollectionsGroupedByCursor(
                    uid = uid,
                    collections = pushOutcome.followUpPullCollections,
                    collectionStates = collectionStates,
                    meta = meta,
                    forcePull = true,
                )
            }

            val finishedAt = clock.nowMs()
            val activeStates = activeCollections.mapNotNull { collectionStates[it] }
            val summaryCursor = activeStates.maxOfOrNull { it.cursorSeq } ?: account.cursorSeq
            val summaryGeneration = activeStates.firstOrNull { it.generation.isNotBlank() }?.generation
                ?: meta.generation.ifBlank { account.generation }
            val updatedAccount = account.copy(
                generation = summaryGeneration,
                cursorSeq = maxOf(account.cursorSeq, summaryCursor),
                lastSyncAt = finishedAt,
                lastServerHeadSeq = maxOf(account.lastServerHeadSeq, maxMetaHead),
                bootstrapped = activeStates.any { it.bootstrapped } || account.bootstrapped,
            )
            store.upsertAccountState(updatedAccount)

            val remaining = store.countOutbox(uid, activeCollections)
            val resultState = if (pushOutcome.retryAtMs != null) {
                SyncState.Error(
                    uid = uid,
                    message = pushOutcome.errorMessage ?: "push_retry_scheduled",
                    retryAtMs = pushOutcome.retryAtMs,
                    pendingCount = remaining,
                )
            } else {
                SyncState.Synced(
                    uid = uid,
                    lastSyncAt = finishedAt,
                    pendingCount = remaining,
                )
            }
            _state.value = resultState
            resultState
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: SyncHttpException) {
            if (e.statusCode == 404 || e.statusCode == 501) {
                val disabled = SyncState.Disabled(
                    uid = uid,
                    reason = "endpoint_unavailable",
                    pendingCount = store.countOutbox(uid, activeCollections),
                )
                _state.value = disabled
                disabled
            } else {
                val retryAt = clock.nowMs() + policy.retryDelayMs(attempts = 1, retryAfterSeconds = e.retryAfterSeconds)
                val err = SyncState.Error(
                    uid = uid,
                    message = e.message ?: "HTTP ${e.statusCode}",
                    retryAtMs = retryAt,
                    pendingCount = store.countOutbox(uid, activeCollections),
                )
                _state.value = err
                err
            }
        } catch (e: IOException) {
            val retryAt = clock.nowMs() + policy.retryDelayMs(attempts = 1)
            val err = SyncState.Error(
                uid = uid,
                message = e.message ?: "network_error",
                retryAtMs = retryAt,
                pendingCount = store.countOutbox(uid, activeCollections),
            )
            _state.value = err
            err
        }
    }

    private suspend fun pullCollectionsGroupedByCursor(
        uid: Long,
        collections: Set<String>,
        collectionStates: MutableMap<String, SyncCollectionState>,
        meta: SyncMeta,
        forcePull: Boolean,
    ) {
        val groups = LinkedHashMap<Pair<String, Long>, LinkedHashSet<String>>()
        for (collection in collections) {
            val colState = collectionStates[collection]
                ?: SyncCollectionState(uid = uid, collection = collection)
            val remoteHead = meta.collections[collection] ?: 0L
            val needsPull = forcePull ||
                colState.generation != meta.generation ||
                remoteHead > colState.cursorSeq
            if (!needsPull) continue

            val key = colState.generation to colState.cursorSeq
            groups.getOrPut(key) { LinkedHashSet() }.add(collection)
        }
        if (groups.isEmpty()) return

        _state.value = SyncState.Syncing(
            uid = uid,
            phase = SyncPhase.PULLING,
            pendingCount = store.countOutbox(uid, collectionStates.keys),
        )
        for ((cursorKey, groupCols) in groups) {
            val updated = runIncrementalPull(
                uid = uid,
                collections = groupCols,
                initialGeneration = cursorKey.first,
                initialCursorSeq = cursorKey.second,
            )
            collectionStates.putAll(updated)
        }
    }

    /**
     * Initial merge bootstrap for the given unbootstrapped [collections]:
     * 1. Snapshot local items BEFORE applying remote so local-only items aren't lost.
     * 2. Pull full active remote snapshot (`after = 0`).
     * 3. Apply remote records locally via adapters.
     * 4. Record remote items in `sync_record_state`.
     * 5. Enqueue local-only (or locally newer for reading_progress) items into outbox.
     */
    private suspend fun runBootstrap(
        uid: Long,
        collections: Set<String>,
        meta: SyncMeta,
    ): Map<String, SyncCollectionState> {
        _state.value = SyncState.Syncing(
            uid = uid,
            phase = SyncPhase.PULLING,
            pendingCount = store.countOutbox(uid, collections),
        )

        val preExistingLocal = HashMap<Pair<String, String>, SyncRecord>()
        for (collection in collections) {
            val adapter = adapterMap[collection] ?: continue
            for (record in adapter.readAllLocal()) {
                if (!record.deleted) {
                    preExistingLocal[collection to record.entityKey] = record
                }
            }
        }

        val pulled = fetchAllPagesFromZero(uid, collections)
        val remoteByKey = HashMap<Pair<String, String>, SyncRecord>(pulled.items.size)
        for (item in pulled.items) {
            remoteByKey[item.collection to item.entityKey] = item
        }

        // Apply active remote records via adapters (adapters merge non-destructively).
        applyRecordsByCollection(pulled.items)

        // Track every pulled record in sync_record_state using canonical hashes.
        val now = clock.nowMs()
        val states = pulled.items.map { item ->
            SyncRecordState(
                uid = uid,
                collection = item.collection,
                entityKey = item.entityKey,
                rev = item.rev,
                deleted = item.deleted,
                localHash = SyncHasher.hashRecord(
                    item.deleted,
                    if (item.deleted) null else canonicalize(item.collection, item.payloadJson),
                ),
                updatedAt = item.updatedAt.takeIf { it > 0L } ?: now,
            )
        }
        store.upsertRecordStates(states)

        // Any pre-existing local record not present on remote (or newer reading progress) gets pushed.
        val toPush = ArrayList<SyncOutboxItem>()
        for ((keyPair, localRecord) in preExistingLocal) {
            val remote = remoteByKey[keyPair]
            val shouldPush = when {
                remote == null || remote.deleted -> true
                localRecord.collection == SyncCollections.READING_PROGRESS &&
                    localRecord.updatedAt > remote.updatedAt -> true
                else -> false
            }
            if (shouldPush) {
                toPush.add(
                    SyncOutboxItem(
                        uid = uid,
                        collection = localRecord.collection,
                        entityKey = localRecord.entityKey,
                        opId = idGenerator.nextOpId(),
                        deleted = false,
                        clientUpdatedAt = localRecord.updatedAt.takeIf { it > 0L } ?: now,
                        baseRev = remote?.rev ?: 0L,
                        payloadJson = localRecord.payloadJson,
                        enqueuedAt = now,
                        attempts = 0,
                        nextRetryAt = 0L,
                    ),
                )
            }
        }
        if (toPush.isNotEmpty()) {
            store.upsertOutboxBatch(toPush)
        }

        val effectiveGen = pulled.generation.ifBlank { meta.generation }
        val bootstrappedStates = LinkedHashMap<String, SyncCollectionState>(collections.size)
        for (collection in collections) {
            val colHead = if (pulled.completed) {
                maxOf(pulled.throughSeq, meta.collections[collection] ?: 0L)
            } else {
                pulled.throughSeq
            }
            bootstrappedStates[collection] = SyncCollectionState(
                uid = uid,
                collection = collection,
                generation = effectiveGen,
                cursorSeq = colHead,
                bootstrapped = pulled.completed,
            )
        }
        store.upsertCollectionStates(bootstrappedStates.values.toList())
        return bootstrappedStates
    }

    private suspend fun runIncrementalPull(
        uid: Long,
        collections: Set<String>,
        initialGeneration: String,
        initialCursorSeq: Long,
    ): Map<String, SyncCollectionState> {
        var generation = initialGeneration
        var cursorSeq = initialCursorSeq
        var pages = 0

        while (pages < policy.maxPagesPerCycle) {
            pages++
            val page = transport.fetchChanges(
                uid = uid,
                collections = collections,
                afterSeq = cursorSeq,
                limit = policy.pageLimit,
                generation = generation.ifBlank { null },
            )

            if (page.resetRequired) {
                return runResetPull(uid, collections)
            }

            if (page.items.isNotEmpty()) {
                val filteredToApply = ArrayList<SyncRecord>(page.items.size)
                val stateUpdates = ArrayList<SyncRecordState>(page.items.size)
                val now = clock.nowMs()

                for (item in page.items) {
                    val pending = store.getOutboxItem(uid, item.collection, item.entityKey)
                    val localPendingWins = pending != null && pending.clientUpdatedAt > item.updatedAt
                    if (localPendingWins) {
                        // Keep pending local mutation, but bump baseRev to match remote rev.
                        store.upsertOutbox(pending.copy(baseRev = maxOf(pending.baseRev, item.rev)))
                    } else {
                        if (pending != null) {
                            store.deleteOutbox(uid, item.collection, item.entityKey)
                        }
                        filteredToApply.add(item)
                        stateUpdates.add(
                            SyncRecordState(
                                uid = uid,
                                collection = item.collection,
                                entityKey = item.entityKey,
                                rev = item.rev,
                                deleted = item.deleted,
                                localHash = SyncHasher.hashRecord(
                                    item.deleted,
                                    if (item.deleted) null else canonicalize(item.collection, item.payloadJson),
                                ),
                                updatedAt = item.updatedAt.takeIf { it > 0L } ?: now,
                            ),
                        )
                    }
                }

                applyRecordsByCollection(filteredToApply)
                store.upsertRecordStates(stateUpdates)
            }

            cursorSeq = maxOf(cursorSeq, page.throughSeq)
            generation = page.generation.ifBlank { generation }
            val updatedStates = collections.map { collection ->
                SyncCollectionState(
                    uid = uid,
                    collection = collection,
                    generation = generation,
                    cursorSeq = cursorSeq,
                    bootstrapped = true,
                )
            }
            store.upsertCollectionStates(updatedStates)

            if (!page.hasMore || page.throughSeq <= page.fromSeq) {
                break
            }
        }
        return collections.associateWith { collection ->
            SyncCollectionState(
                uid = uid,
                collection = collection,
                generation = generation,
                cursorSeq = cursorSeq,
                bootstrapped = true,
            )
        }
    }

    private suspend fun runResetPull(
        uid: Long,
        collections: Set<String>,
    ): Map<String, SyncCollectionState> {
        val pulled = fetchAllPagesFromZero(uid, collections)
        val byCollection = pulled.items.filter { !it.deleted }.groupBy { it.collection }
        val now = clock.nowMs()

        withApplyingRemote {
            for (collection in collections) {
                val adapter = adapterMap[collection] ?: continue
                val preserved = store.getAllOutboxKeys(uid, collection)
                val activeRemote = byCollection[collection].orEmpty()
                adapter.reconcileReset(activeRemote, preserved)
            }
        }

        store.deleteRecordStatesForCollections(uid, collections)
        val newStates = pulled.items.filter { !it.deleted }.map { item ->
            SyncRecordState(
                uid = uid,
                collection = item.collection,
                entityKey = item.entityKey,
                rev = item.rev,
                deleted = false,
                localHash = SyncHasher.hashRecord(false, canonicalize(item.collection, item.payloadJson)),
                updatedAt = item.updatedAt.takeIf { it > 0L } ?: now,
            )
        }
        store.upsertRecordStates(newStates)

        val resetStates = collections.associateWith { collection ->
            SyncCollectionState(
                uid = uid,
                collection = collection,
                generation = pulled.generation,
                cursorSeq = pulled.throughSeq,
                bootstrapped = pulled.completed,
            )
        }
        store.upsertCollectionStates(resetStates.values.toList())
        return resetStates
    }

    private data class PulledSnapshot(
        val generation: String,
        val throughSeq: Long,
        val items: List<SyncRecord>,
        val completed: Boolean,
    )

    private suspend fun fetchAllPagesFromZero(
        uid: Long,
        collections: Set<String>,
    ): PulledSnapshot {
        var cursor = 0L
        var generation = ""
        val merged = LinkedHashMap<Pair<String, String>, SyncRecord>()
        var pages = 0
        var completed = true

        while (pages < policy.maxPagesPerCycle) {
            pages++
            val page = transport.fetchChanges(
                uid = uid,
                collections = collections,
                afterSeq = cursor,
                limit = policy.pageLimit,
                generation = null,
            )
            if (page.generation.isNotBlank()) generation = page.generation
            for (item in page.items) {
                merged[item.collection to item.entityKey] = item
            }
            val nextCursor = maxOf(cursor, page.throughSeq)
            val progressed = nextCursor > cursor
            cursor = nextCursor
            if (!page.hasMore || !progressed) {
                completed = !page.hasMore
                break
            }
            if (pages >= policy.maxPagesPerCycle) {
                completed = false
            }
        }
        return PulledSnapshot(generation, cursor, merged.values.toList(), completed)
    }

    private data class PushOutcome(
        val followUpPullCollections: Set<String>,
        val retryAtMs: Long? = null,
        val errorMessage: String? = null,
    )

    private suspend fun drainOutbox(
        uid: Long,
        activeCollections: Set<String>,
        deviceId: String,
        batchSize: Int,
        collectionStates: MutableMap<String, SyncCollectionState>,
        maxMetaHead: Long,
    ): PushOutcome {
        val followUpPullCollections = LinkedHashSet<String>()
        var batches = 0

        while (batches < policy.maxPagesPerCycle) {
            batches++
            val now = clock.nowMs()
            val batch = store.getPendingOutbox(uid, activeCollections, now, batchSize)
            if (batch.isEmpty()) {
                return PushOutcome(followUpPullCollections)
            }

            _state.value = SyncState.Syncing(
                uid = uid,
                phase = SyncPhase.PUSHING,
                pendingCount = store.countOutbox(uid, activeCollections),
            )

            val inputs = batch.map { item ->
                SyncMutationInput(
                    opId = item.opId,
                    collection = item.collection,
                    entityKey = item.entityKey,
                    deleted = item.deleted,
                    clientUpdatedAt = item.clientUpdatedAt,
                    baseRev = item.baseRev,
                    payloadJson = item.payloadJson,
                )
            }

            val response = try {
                transport.pushMutations(
                    uid = uid,
                    deviceId = deviceId,
                    clientTimeMs = now,
                    mutations = inputs,
                )
            } catch (e: SyncHttpException) {
                if (e.statusCode == 429 || e.statusCode >= 500) {
                    val retryAt = scheduleBatchRetry(batch, e.retryAfterSeconds)
                    return PushOutcome(followUpPullCollections, retryAt, e.message)
                }
                throw e
            } catch (e: IOException) {
                val retryAt = scheduleBatchRetry(batch, null)
                return PushOutcome(followUpPullCollections, retryAt, e.message)
            }

            val batchByKey = batch.associateBy { it.collection to it.entityKey }
            val resultByKey = response.results.associateBy { it.collection to it.entityKey }
            val pushedCollections = batch.mapTo(HashSet()) { it.collection }
            val authoritativeToApply = ArrayList<SyncRecord>()
            val recordStates = ArrayList<SyncRecordState>()
            val handledTime = clock.nowMs()

            for ((keyPair, outboxItem) in batchByKey) {
                val result = resultByKey[keyPair]
                if (result == null) {
                    // Server omitted receipt for this item; retry later without dropping.
                    val attempts = outboxItem.attempts + 1
                    store.updateOutboxRetry(
                        uid = uid,
                        collection = outboxItem.collection,
                        entityKey = outboxItem.entityKey,
                        attempts = attempts,
                        nextRetryAt = handledTime + policy.retryDelayMs(attempts),
                    )
                    continue
                }

                // Only clear outbox if no newer local write replaced the opId while request was in flight.
                val currentOutbox = store.getOutboxItem(uid, outboxItem.collection, outboxItem.entityKey)
                val sameOp = currentOutbox?.opId == outboxItem.opId

                when (result.status) {
                    SyncMutationStatus.APPLIED -> {
                        if (sameOp) {
                            store.deleteOutbox(uid, outboxItem.collection, outboxItem.entityKey)
                        } else if (currentOutbox != null) {
                            store.upsertOutbox(currentOutbox.copy(baseRev = maxOf(currentOutbox.baseRev, result.rev)))
                        }
                        recordStates.add(
                            SyncRecordState(
                                uid = uid,
                                collection = outboxItem.collection,
                                entityKey = outboxItem.entityKey,
                                rev = result.rev,
                                deleted = outboxItem.deleted,
                                localHash = SyncHasher.hashRecord(
                                    outboxItem.deleted,
                                    if (outboxItem.deleted) null else canonicalize(outboxItem.collection, outboxItem.payloadJson),
                                ),
                                updatedAt = outboxItem.clientUpdatedAt,
                            ),
                        )
                    }
                    SyncMutationStatus.MERGED, SyncMutationStatus.STALE_IGNORED -> {
                        val auth = result.authoritativeItem
                        if (sameOp) {
                            store.deleteOutbox(uid, outboxItem.collection, outboxItem.entityKey)
                            if (auth != null) {
                                authoritativeToApply.add(auth)
                                recordStates.add(
                                    SyncRecordState(
                                        uid = uid,
                                        collection = auth.collection,
                                        entityKey = auth.entityKey,
                                        rev = auth.rev,
                                        deleted = auth.deleted,
                                        localHash = SyncHasher.hashRecord(
                                            auth.deleted,
                                            if (auth.deleted) null else canonicalize(auth.collection, auth.payloadJson),
                                        ),
                                        updatedAt = auth.updatedAt.takeIf { it > 0L } ?: handledTime,
                                    ),
                                )
                            } else {
                                followUpPullCollections.add(outboxItem.collection)
                            }
                        } else if (currentOutbox != null) {
                            // A newer local edit arrived while the older push was in flight; preserve it.
                            val nextBase = maxOf(currentOutbox.baseRev, auth?.rev ?: result.rev)
                            store.upsertOutbox(currentOutbox.copy(baseRev = nextBase))
                        }
                    }
                    SyncMutationStatus.INVALID -> {
                        // Drop malformed local entry so it never deadlocks the queue.
                        if (sameOp) {
                            store.deleteOutbox(uid, outboxItem.collection, outboxItem.entityKey)
                        }
                    }
                }
            }

            if (authoritativeToApply.isNotEmpty()) {
                applyRecordsByCollection(authoritativeToApply)
            }
            if (recordStates.isNotEmpty()) {
                store.upsertRecordStates(recordStates)
            }

            // Advance each collection's cursorSeq only when server confirms contiguous progress;
            // if another device slipped a seq in between or generation rotated, schedule follow-up pull.
            val maxResultSeq = response.results.maxOfOrNull { it.seq } ?: 0L
            val advancedStates = ArrayList<SyncCollectionState>()
            for (collection in activeCollections) {
                val colState = collectionStates[collection] ?: continue
                if (response.generation.isNotBlank() &&
                    colState.generation.isNotBlank() &&
                    response.generation != colState.generation
                ) {
                    followUpPullCollections.add(collection)
                } else if (response.throughSeq > colState.cursorSeq) {
                    if (maxResultSeq == response.throughSeq &&
                        response.throughSeq - colState.cursorSeq <= response.results.size.toLong()
                    ) {
                        val updated = colState.copy(
                            generation = response.generation.ifBlank { colState.generation },
                            cursorSeq = response.throughSeq,
                        )
                        collectionStates[collection] = updated
                        advancedStates.add(updated)
                    } else if (collection in pushedCollections || colState.cursorSeq >= maxMetaHead) {
                        followUpPullCollections.add(collection)
                    }
                }
            }
            if (advancedStates.isNotEmpty()) {
                store.upsertCollectionStates(advancedStates)
            }
        }
        return PushOutcome(followUpPullCollections)
    }

    private suspend fun scheduleBatchRetry(
        batch: List<SyncOutboxItem>,
        retryAfterSeconds: Long?,
    ): Long {
        val now = clock.nowMs()
        var earliestRetry = Long.MAX_VALUE
        for (item in batch) {
            val attempts = item.attempts + 1
            val retryAt = now + policy.retryDelayMs(attempts, retryAfterSeconds)
            if (retryAt < earliestRetry) earliestRetry = retryAt
            store.updateOutboxRetry(
                uid = item.uid,
                collection = item.collection,
                entityKey = item.entityKey,
                attempts = attempts,
                nextRetryAt = retryAt,
            )
        }
        return if (earliestRetry == Long.MAX_VALUE) now + policy.baseRetryMs else earliestRetry
    }

    private suspend fun applyRecordsByCollection(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val grouped = records.groupBy { it.collection }
        withApplyingRemote {
            for ((collection, list) in grouped) {
                adapterMap[collection]?.applyRemote(list)
            }
        }
    }

    private fun canonicalize(collection: String, payloadJson: String?): String? =
        adapterMap[collection]?.canonicalizePayload(payloadJson) ?: payloadJson

    private suspend inline fun withApplyingRemote(block: () -> Unit) {
        applyRemoteDepth.incrementAndGet()
        try {
            block()
        } finally {
            applyRemoteDepth.decrementAndGet()
        }
    }
}
