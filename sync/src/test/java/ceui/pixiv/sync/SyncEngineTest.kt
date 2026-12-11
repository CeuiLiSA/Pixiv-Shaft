package ceui.pixiv.sync

import java.io.IOException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEngineTest {

    @Test
    fun `bootstrap merges remote items and pushes local-only items`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.MUTES)
        adapter.local["tag:local_only"] = SyncRecord(
            collection = SyncCollections.MUTES,
            entityKey = "tag:local_only",
            deleted = false,
            updatedAt = 1_000L,
            payloadJson = """{"name":"local_only"}""",
        )

        val transport = FakeSyncTransport().apply {
            putRemote(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "tag:from_ios",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 900L,
                    payloadJson = """{"name":"from_ios"}""",
                ),
            )
        }

        val engine = createEngine(store, transport, listOf(adapter))
        val state = engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES))

        assertTrue(state is SyncState.Synced)
        assertEquals(0, state.pendingCount)
        assertEquals(setOf("tag:local_only", "tag:from_ios"), adapter.local.keys)
        assertEquals(setOf("tag:local_only", "tag:from_ios"), transport.activeKeys(SyncCollections.MUTES))
        assertTrue(store.getAccountState(1001L)?.bootstrapped == true)
    }

    @Test
    fun `incremental pull applies remote tombstone deletion without resurrecting`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.MUTES)
        val transport = FakeSyncTransport().apply {
            putRemote(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "tag:spam",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 1_000L,
                    payloadJson = """{"name":"spam"}""",
                ),
            )
        }
        val engine = createEngine(store, transport, listOf(adapter))
        engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue("tag:spam" in adapter.local)

        // iOS deletes tag:spam remotely.
        transport.deleteRemote(SyncCollections.MUTES, "tag:spam", updatedAt = 2_000L)

        val state = engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(state is SyncState.Synced)
        assertFalse("tag:spam" in adapter.local)
        assertEquals(0, transport.pushCalls)

        // Subsequent sync must not resurrect or re-push anything.
        engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES))
        assertFalse("tag:spam" in adapter.local)
        assertEquals(0, transport.pushCalls)
    }

    @Test
    fun `rapid local mutations coalesce into a single outbox row and skip no-ops`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.READING_PROGRESS)
        val transport = FakeSyncTransport()
        var now = 10_000L
        val engine = createEngine(store, transport, listOf(adapter), clock = { now })

        // Bootstrap empty.
        engine.syncNow(uid = 42L, enabledCollections = setOf(SyncCollections.READING_PROGRESS))

        now = 11_000L
        assertTrue(
            engine.enqueueLocalUpsert(42L, SyncCollections.READING_PROGRESS, "novel:1", """{"charIndex":100}""", now),
        )
        // Identical payload is ignored.
        assertFalse(
            engine.enqueueLocalUpsert(42L, SyncCollections.READING_PROGRESS, "novel:1", """{"charIndex":100}""", now),
        )
        // Newer position overwrites the single coalesced outbox entry.
        now = 12_000L
        assertTrue(
            engine.enqueueLocalUpsert(42L, SyncCollections.READING_PROGRESS, "novel:1", """{"charIndex":500}""", now),
        )

        assertEquals(1, engine.pendingCount(42L))
        adapter.local["novel:1"] = SyncRecord(
            collection = SyncCollections.READING_PROGRESS,
            entityKey = "novel:1",
            deleted = false,
            updatedAt = now,
            payloadJson = """{"charIndex":500}""",
        )

        engine.syncNow(uid = 42L, enabledCollections = setOf(SyncCollections.READING_PROGRESS))
        assertEquals(1, transport.pushedMutations.size)
        assertEquals("""{"charIndex":500}""", transport.pushedMutations.single().payloadJson)
        assertEquals(0, engine.pendingCount(42L))
    }

    @Test
    fun `echo suppression ignores writes invoked inside applyRemote`() = runTest {
        val store = FakeSyncStore()
        lateinit var engine: SyncEngine
        var echoEnqueued = false
        val adapter = FakeCollectionAdapter(SyncCollections.PINNED) { applied ->
            for (item in applied) {
                if (!item.deleted && item.payloadJson != null) {
                    echoEnqueued = engine.enqueueLocalUpsert(
                        uid = 7L,
                        collection = item.collection,
                        entityKey = item.entityKey,
                        payloadJson = item.payloadJson,
                    )
                }
            }
        }
        val transport = FakeSyncTransport().apply {
            putRemote(
                SyncRecord(
                    collection = SyncCollections.PINNED,
                    entityKey = "user:99",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 1_000L,
                    payloadJson = """{"userId":99}""",
                ),
            )
        }
        engine = createEngine(store, transport, listOf(adapter))

        engine.syncNow(uid = 7L, enabledCollections = setOf(SyncCollections.PINNED))
        assertFalse(echoEnqueued)
        assertEquals(0, engine.pendingCount(7L))
        assertEquals(0, transport.pushCalls)
    }

    @Test
    fun `reconcileLocalDiffs detects out-of-band edits and deletions`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.SYNONYMS)
        val transport = FakeSyncTransport()
        val engine = createEngine(store, transport, listOf(adapter))

        engine.syncNow(uid = 9L, enabledCollections = setOf(SyncCollections.SYNONYMS))

        // Out-of-band insertion directly into local storage without calling enqueueLocalUpsert.
        adapter.local["target:eva"] = SyncRecord(
            collection = SyncCollections.SYNONYMS,
            entityKey = "target:eva",
            deleted = false,
            updatedAt = 2_000L,
            payloadJson = """{"name":"EVA"}""",
        )
        engine.syncNow(uid = 9L, enabledCollections = setOf(SyncCollections.SYNONYMS))
        assertEquals(setOf("target:eva"), transport.activeKeys(SyncCollections.SYNONYMS))

        // Out-of-band deletion directly from local storage.
        adapter.local.remove("target:eva")
        engine.syncNow(uid = 9L, enabledCollections = setOf(SyncCollections.SYNONYMS))
        assertTrue(transport.activeKeys(SyncCollections.SYNONYMS).isEmpty())
    }

    @Test
    fun `resetRequired reconciles remote snapshot while preserving unsent local outbox`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.WATCH_LATER)
        val transport = FakeSyncTransport().apply {
            putRemote(
                SyncRecord(
                    collection = SyncCollections.WATCH_LATER,
                    entityKey = "illust:1",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 1_000L,
                    payloadJson = """{"id":1}""",
                ),
            )
        }
        val engine = createEngine(store, transport, listOf(adapter))
        engine.syncNow(uid = 55L, enabledCollections = setOf(SyncCollections.WATCH_LATER))

        // User adds illust:2 locally while offline.
        adapter.local["illust:2"] = SyncRecord(
            collection = SyncCollections.WATCH_LATER,
            entityKey = "illust:2",
            deleted = false,
            updatedAt = 5_000L,
            payloadJson = """{"id":2}""",
        )
        engine.enqueueLocalUpsert(55L, SyncCollections.WATCH_LATER, "illust:2", """{"id":2}""", 5_000L)

        // Server rotates generation & only has illust:3 now (illust:1 was purged >90d ago).
        transport.rotateGeneration("gen_2")
        transport.clearAllRemote()
        transport.putRemote(
            SyncRecord(
                collection = SyncCollections.WATCH_LATER,
                entityKey = "illust:3",
                deleted = false,
                rev = 1L,
                seq = 10L,
                updatedAt = 4_000L,
                payloadJson = """{"id":3}""",
            ),
        )
        transport.forceResetOnNextChangesWithAfterGtZero = true

        val state = engine.syncNow(uid = 55L, enabledCollections = setOf(SyncCollections.WATCH_LATER))
        assertTrue(state is SyncState.Synced)
        assertEquals(setOf("illust:2", "illust:3"), adapter.local.keys)
        assertEquals(setOf("illust:2", "illust:3"), transport.activeKeys(SyncCollections.WATCH_LATER))
    }

    @Test
    fun `account switch triggers AccountMismatch until owner is explicitly rebound`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.MUTES)
        val transport = FakeSyncTransport()
        val engine = createEngine(store, transport, listOf(adapter))

        // Account A binds as owner on first sync.
        engine.syncNow(uid = 100L, enabledCollections = setOf(SyncCollections.MUTES))
        assertEquals(100L, engine.getOwnerUid())

        // Account B attempts to sync -> refused without pushing/pulling.
        val mismatch = engine.syncNow(uid = 200L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(mismatch is SyncState.AccountMismatch)
        mismatch as SyncState.AccountMismatch
        assertEquals(100L, mismatch.ownerUid)
        assertEquals(200L, mismatch.currentUid)

        // Account B enqueue is also refused while Account A owns global tables.
        assertFalse(engine.enqueueLocalUpsert(200L, SyncCollections.MUTES, "tag:x", """{"name":"x"}"""))

        // Explicit owner switch allows Account B to sync.
        engine.bindOwner(200L, clearPreviousAccount = true)
        val synced = engine.syncNow(uid = 200L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(synced is SyncState.Synced)
    }

    @Test
    fun `rate limit 429 and IO failure schedule outbox retry without dropping mutations`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.MUTES)
        val transport = FakeSyncTransport()
        var now = 1_000L
        val engine = createEngine(store, transport, listOf(adapter), clock = { now })

        engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))

        adapter.local["tag:retry"] = SyncRecord(
            collection = SyncCollections.MUTES,
            entityKey = "tag:retry",
            deleted = false,
            updatedAt = 2_000L,
            payloadJson = """{"name":"retry"}""",
        )
        engine.enqueueLocalUpsert(1L, SyncCollections.MUTES, "tag:retry", """{"name":"retry"}""", 2_000L)

        transport.nextPushError = SyncHttpException(statusCode = 429, retryAfterSeconds = 30)
        val errState = engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(errState is SyncState.Error)
        errState as SyncState.Error
        assertEquals(1, errState.pendingCount)
        assertEquals(now + 30_000L, errState.retryAtMs)

        // Before retryAt, outbox waits cleanly.
        now += 10_000L
        transport.nextPushError = null
        engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))
        assertEquals(1, engine.pendingCount(1L))

        // After retryAt, outbox drains cleanly.
        now += 25_000L
        val recovered = engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(recovered is SyncState.Synced)
        assertEquals(0, recovered.pendingCount)
        assertEquals(setOf("tag:retry"), transport.activeKeys(SyncCollections.MUTES))

        // IO error also retains outbox.
        adapter.local["tag:io"] = SyncRecord(
            collection = SyncCollections.MUTES,
            entityKey = "tag:io",
            deleted = false,
            updatedAt = now,
            payloadJson = """{"name":"io"}""",
        )
        engine.enqueueLocalUpsert(1L, SyncCollections.MUTES, "tag:io", """{"name":"io"}""", now)
        transport.nextPushError = IOException("offline")
        val ioErr = engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(ioErr is SyncState.Error)
        assertEquals(1, engine.pendingCount(1L))
    }

    @Test
    fun `server disabled or 404 transitions cleanly to Disabled state`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.MUTES)
        val transport = FakeSyncTransport().apply {
            serverEnabled = false
        }
        val engine = createEngine(store, transport, listOf(adapter))

        val disabled = engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(disabled is SyncState.Disabled)

        transport.serverEnabled = true
        transport.nextMetaError = SyncHttpException(statusCode = 404)
        val notDeployed = engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(notDeployed is SyncState.Disabled)
    }

    @Test
    fun `canonicalizePayload prevents cross-platform key-order ping-pong`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(
            collection = SyncCollections.PREFERENCES,
            canonicalizer = { raw ->
                raw?.replace(" ", "")?.let {
                    if (it == """{"b":2,"a":1}""") """{"a":1,"b":2}""" else it
                }
            },
        )
        val transport = FakeSyncTransport().apply {
            // Remote iOS sends keys in reversed order.
            putRemote(
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = "filter.r18_default",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 1_000L,
                    payloadJson = """{"b":2,"a":1}""",
                ),
            )
        }
        val engine = createEngine(store, transport, listOf(adapter))
        engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.PREFERENCES))

        // Local Android re-serializes in canonical key order.
        adapter.local["filter.r18_default"] = adapter.local["filter.r18_default"]!!.copy(
            payloadJson = """{"a":1,"b":2}""",
        )

        // Next sync must see identical canonical hash and perform ZERO pushes!
        engine.syncNow(uid = 1L, enabledCollections = setOf(SyncCollections.PREFERENCES))
        assertEquals(0, transport.pushCalls)
    }

    @Test
    fun `enabling a collection later bootstraps historical records before other collection cursor`() = runTest {
        val store = FakeSyncStore()
        val mutesAdapter = FakeCollectionAdapter(SyncCollections.MUTES)
        val synonymsAdapter = FakeCollectionAdapter(SyncCollections.SYNONYMS)
        val transport = FakeSyncTransport().apply {
            // Remote already has synonyms at seq 10 and mutes at seq 50.
            putRemote(
                SyncRecord(
                    collection = SyncCollections.SYNONYMS,
                    entityKey = "target:eva",
                    deleted = false,
                    rev = 1L,
                    seq = 10L,
                    updatedAt = 1_000L,
                    payloadJson = """{"name":"EVA"}""",
                ),
            )
            putRemote(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "tag:spam",
                    deleted = false,
                    rev = 1L,
                    seq = 50L,
                    updatedAt = 2_000L,
                    payloadJson = """{"name":"spam"}""",
                ),
            )
        }
        val engine = createEngine(store, transport, listOf(mutesAdapter, synonymsAdapter))

        // First sync only enables mutes -> mutes advances cursorSeq to 50.
        val first = engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES))
        assertTrue(first is SyncState.Synced)
        assertEquals(setOf("tag:spam"), mutesAdapter.local.keys)
        assertTrue(synonymsAdapter.local.isEmpty())

        // Later user enables synonyms too -> MUST pull target:eva at seq 10 (< mutes's 50)!
        val second = engine.syncNow(
            uid = 1001L,
            enabledCollections = setOf(SyncCollections.MUTES, SyncCollections.SYNONYMS),
        )
        assertTrue(second is SyncState.Synced)
        assertEquals(setOf("target:eva"), synonymsAdapter.local.keys)
        assertEquals(setOf("tag:spam"), mutesAdapter.local.keys)
    }

    @Test
    fun `re-enabling a previously paused collection pulls missed remote changes from its own cursor`() = runTest {
        val store = FakeSyncStore()
        val mutesAdapter = FakeCollectionAdapter(SyncCollections.MUTES)
        val synonymsAdapter = FakeCollectionAdapter(SyncCollections.SYNONYMS)
        val transport = FakeSyncTransport().apply {
            putRemote(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "tag:m1",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 1_000L,
                    payloadJson = """{"name":"m1"}""",
                ),
            )
            putRemote(
                SyncRecord(
                    collection = SyncCollections.SYNONYMS,
                    entityKey = "target:s1",
                    deleted = false,
                    rev = 1L,
                    seq = 2L,
                    updatedAt = 1_000L,
                    payloadJson = """{"name":"s1"}""",
                ),
            )
        }
        val engine = createEngine(store, transport, listOf(mutesAdapter, synonymsAdapter))

        // Bootstrap both collections at seq 2.
        engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES, SyncCollections.SYNONYMS))
        assertEquals(setOf("target:s1"), synonymsAdapter.local.keys)

        // User disables synonyms; iOS adds synonym at seq 3 and mute at seq 4.
        transport.putRemote(
            SyncRecord(
                collection = SyncCollections.SYNONYMS,
                entityKey = "target:s2",
                deleted = false,
                rev = 1L,
                seq = 3L,
                updatedAt = 2_000L,
                payloadJson = """{"name":"s2"}""",
            ),
        )
        transport.putRemote(
            SyncRecord(
                collection = SyncCollections.MUTES,
                entityKey = "tag:m2",
                deleted = false,
                rev = 1L,
                seq = 4L,
                updatedAt = 2_000L,
                payloadJson = """{"name":"m2"}""",
            ),
        )

        // Sync with only mutes enabled -> mutes advances to seq 4, synonyms stays at seq 2.
        engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES))
        assertEquals(setOf("tag:m1", "tag:m2"), mutesAdapter.local.keys)
        assertEquals(setOf("target:s1"), synonymsAdapter.local.keys)

        // Re-enable synonyms -> must pull seq 3 from synonyms' own cursor (2).
        engine.syncNow(uid = 1001L, enabledCollections = setOf(SyncCollections.MUTES, SyncCollections.SYNONYMS))
        assertEquals(setOf("target:s1", "target:s2"), synonymsAdapter.local.keys)
    }

    @Test
    fun `offline out-of-band edit is captured before fetchMeta failure and survives resetRequired`() = runTest {
        val store = FakeSyncStore()
        val adapter = FakeCollectionAdapter(SyncCollections.WATCH_LATER)
        val transport = FakeSyncTransport().apply {
            putRemote(
                SyncRecord(
                    collection = SyncCollections.WATCH_LATER,
                    entityKey = "illust:1",
                    deleted = false,
                    rev = 1L,
                    seq = 1L,
                    updatedAt = 1_000L,
                    payloadJson = """{"id":1}""",
                ),
            )
        }
        val engine = createEngine(store, transport, listOf(adapter))
        engine.syncNow(uid = 55L, enabledCollections = setOf(SyncCollections.WATCH_LATER))

        // Out-of-band local edit while offline (no direct enqueueLocalUpsert call).
        adapter.local["illust:offline"] = SyncRecord(
            collection = SyncCollections.WATCH_LATER,
            entityKey = "illust:offline",
            deleted = false,
            updatedAt = 5_000L,
            payloadJson = """{"id":99}""",
        )
        transport.nextMetaError = IOException("offline")

        val err = engine.syncNow(uid = 55L, enabledCollections = setOf(SyncCollections.WATCH_LATER))
        assertTrue(err is SyncState.Error)
        assertEquals(1, err.pendingCount)
        assertEquals(1, engine.pendingCount(55L))

        // Back online, server triggers resetRequired with only illust:remote.
        transport.nextMetaError = null
        transport.rotateGeneration("gen_2")
        transport.clearAllRemote()
        transport.putRemote(
            SyncRecord(
                collection = SyncCollections.WATCH_LATER,
                entityKey = "illust:remote",
                deleted = false,
                rev = 1L,
                seq = 10L,
                updatedAt = 4_000L,
                payloadJson = """{"id":10}""",
            ),
        )
        transport.forceResetOnNextChangesWithAfterGtZero = true

        val recovered = engine.syncNow(uid = 55L, enabledCollections = setOf(SyncCollections.WATCH_LATER))
        assertTrue(recovered is SyncState.Synced)
        assertEquals(setOf("illust:offline", "illust:remote"), adapter.local.keys)
        assertEquals(setOf("illust:offline", "illust:remote"), transport.activeKeys(SyncCollections.WATCH_LATER))
    }

    private fun TestScope.createEngine(
        store: FakeSyncStore,
        transport: FakeSyncTransport,
        adapters: List<SyncCollectionAdapter>,
        clock: SyncClock = SyncClock { 1_000L },
    ): SyncEngine {
        var seq = 0
        return SyncEngine(
            store = store,
            transport = transport,
            adapters = adapters,
            clock = clock,
            idGenerator = SyncIdGenerator { "op_${++seq}" },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scope = backgroundScope,
        )
    }

    private class FakeCollectionAdapter(
        override val collection: String,
        private val canonicalizer: (String?) -> String? = { it },
        private val onApply: (suspend (List<SyncRecord>) -> Unit)? = null,
    ) : SyncCollectionAdapter {
        val local = LinkedHashMap<String, SyncRecord>()

        override suspend fun readAllLocal(): List<SyncRecord> = local.values.toList()

        override fun canonicalizePayload(payloadJson: String?): String? = canonicalizer(payloadJson)

        override suspend fun applyRemote(records: List<SyncRecord>) {
            for (record in records) {
                if (record.deleted) {
                    local.remove(record.entityKey)
                } else {
                    local[record.entityKey] = record
                }
            }
            onApply?.invoke(records)
        }

        override suspend fun reconcileReset(
            activeRemote: List<SyncRecord>,
            preservedOutboxKeys: Set<String>,
        ) {
            val remoteKeys = activeRemote.mapTo(HashSet()) { it.entityKey }
            local.keys.removeAll { it !in remoteKeys && it !in preservedOutboxKeys }
            for (record in activeRemote) {
                if (record.entityKey !in preservedOutboxKeys) {
                    local[record.entityKey] = record
                }
            }
        }
    }

    private class FakeSyncTransport : SyncTransport {
        var serverEnabled: Boolean = true
        var generation: String = "gen_1"
        var nextMetaError: Throwable? = null
        var nextPushError: Throwable? = null
        var forceResetOnNextChangesWithAfterGtZero: Boolean = false
        var pushCalls: Int = 0
        val pushedMutations = ArrayList<SyncMutationInput>()

        private var seqCounter = 0L
        private val items = LinkedHashMap<Pair<String, String>, SyncRecord>()

        fun putRemote(record: SyncRecord) {
            val seq = if (record.seq > 0L) {
                seqCounter = maxOf(seqCounter, record.seq)
                record.seq
            } else {
                ++seqCounter
            }
            items[record.collection to record.entityKey] = record.copy(seq = seq)
        }

        fun deleteRemote(collection: String, entityKey: String, updatedAt: Long) {
            val prev = items[collection to entityKey]
            items[collection to entityKey] = SyncRecord(
                collection = collection,
                entityKey = entityKey,
                deleted = true,
                rev = (prev?.rev ?: 0L) + 1L,
                seq = ++seqCounter,
                updatedAt = updatedAt,
                payloadJson = null,
            )
        }

        fun rotateGeneration(newGen: String) {
            generation = newGen
        }

        fun clearAllRemote() {
            items.clear()
        }

        fun activeKeys(collection: String): Set<String> =
            items.values.filter { it.collection == collection && !it.deleted }.mapTo(HashSet()) { it.entityKey }

        override suspend fun fetchMeta(uid: Long): SyncMeta {
            nextMetaError?.let { throw it }
            val byCol = HashMap<String, Long>()
            for (item in items.values) {
                byCol[item.collection] = maxOf(byCol[item.collection] ?: 0L, item.seq)
            }
            return SyncMeta(
                enabled = serverEnabled,
                generation = generation,
                maxBatchSize = 50,
                serverTime = 1_000L,
                collections = byCol,
            )
        }

        override suspend fun fetchChanges(
            uid: Long,
            collections: Set<String>,
            afterSeq: Long,
            limit: Int,
            generation: String?,
        ): SyncChangesPage {
            if (forceResetOnNextChangesWithAfterGtZero && afterSeq > 0L) {
                forceResetOnNextChangesWithAfterGtZero = false
                return SyncChangesPage(
                    generation = this.generation,
                    fromSeq = afterSeq,
                    throughSeq = afterSeq,
                    hasMore = false,
                    resetRequired = true,
                )
            }
            val matching = items.values
                .filter { it.collection in collections && it.seq > afterSeq }
                .filter { afterSeq > 0L || !it.deleted }
                .sortedBy { it.seq }
            val pageItems = matching.take(limit)
            val through = pageItems.lastOrNull()?.seq ?: afterSeq
            return SyncChangesPage(
                generation = this.generation,
                fromSeq = afterSeq,
                throughSeq = through,
                hasMore = matching.size > limit,
                resetRequired = false,
                items = pageItems,
            )
        }

        override suspend fun pushMutations(
            uid: Long,
            deviceId: String,
            clientTimeMs: Long,
            mutations: List<SyncMutationInput>,
        ): SyncMutationBatchResponse {
            nextPushError?.let { throw it }
            pushCalls++
            pushedMutations.addAll(mutations)
            val results = mutations.map { m ->
                val existing = items[m.collection to m.entityKey]
                val nextRev = (existing?.rev ?: 0L) + 1L
                val nextSeq = ++seqCounter
                items[m.collection to m.entityKey] = SyncRecord(
                    collection = m.collection,
                    entityKey = m.entityKey,
                    deleted = m.deleted,
                    rev = nextRev,
                    seq = nextSeq,
                    updatedAt = m.clientUpdatedAt,
                    payloadJson = m.payloadJson,
                )
                SyncMutationResult(
                    opId = m.opId,
                    collection = m.collection,
                    entityKey = m.entityKey,
                    status = SyncMutationStatus.APPLIED,
                    rev = nextRev,
                    seq = nextSeq,
                )
            }
            return SyncMutationBatchResponse(
                generation = generation,
                throughSeq = seqCounter,
                results = results,
            )
        }
    }
}
