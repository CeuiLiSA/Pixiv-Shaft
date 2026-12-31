package ceui.pixiv.workmeta

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WorkMetadataStoreTest {
    private lateinit var store: WorkMetadataStore
    private val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 42)

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        store = WorkMetadataStore(app)
    }

    @Test fun concurrentSnapshotsDeduplicateBytesAndKeepAllPins() {
        val original = """{"id":42,"title":"旧标题"}"""
        val edited = """{"id":42,"title":"新标题"}"""
        val snapshots = concurrently(96) { index ->
            val json = if (index % 4 == 0) edited else original
            store.putSnapshot(key, json, "owner:$index").also {
                assertEquals(json, store.read(key, it.revision))
            }
        }
        val originalRevision = snapshots[1].revision
        val editedRevision = snapshots[0].revision
        assertNotEquals(originalRevision, editedRevision)

        val revisions = snapshots.groupBy { it.revision }
        assertEquals(setOf(originalRevision, editedRevision), revisions.keys)
        assertTrue(revisions.values.all { group -> group.count { it.addedBytes > 0 } == 1 })
        val pins = store.pins("owner:", null, 128).associate { it.consumer to it.reference.revision }
        assertEquals(snapshots.indices.associate { "owner:$it" to snapshots[it].revision }, pins)
    }

    @Test fun concurrentCurrentWritesKeepTheMostCompleteAndRecentVersion() {
        val count = 96
        concurrently(count) { index ->
            store.putCurrent(key, """{"id":42,"version":$index}""", index % 3, count - index.toLong(), "owner:$index")
        }

        assertEquals("""{"id":42,"version":2}""", store.read(key))
        assertEquals(count, store.pins("owner:", null, 128).size)
    }

    @Test fun newerIdenticalObservationBlocksLateEditsEvenAfterReopening() {
        val current = """{"id":42,"title":"A"}"""
        val late = """{"id":42,"title":"B"}"""
        store.putCurrent(key, current, 1, 10, "downloads")
        assertEquals(current, store.read(key))
        store.putCurrent(key, current, 1, 30, "downloads")
        store.putCurrent(key, late, 1, 20, "downloads")

        val warm = WorkMetadataStore.ReadTiming()
        assertEquals(current, store.read(key, WorkMetadataStore.CURRENT, warm))
        assertEquals(1, warm.cacheHits)

        val reopened = WorkMetadataStore(RuntimeEnvironment.getApplication())
        reopened.putCurrent(key, late, 1, 25, "downloads")
        assertEquals(current, reopened.read(key))
        reopened.putCurrent(key, late, 1, 31, "downloads")
        assertEquals(late, reopened.read(key))
    }

    @Test fun engagementBatchKeepsIndependentOrderAndTheExistingTieRule() {
        val json = """{"id":42,"title":"Work"}"""
        fun sample(views: Int?, bookmarks: Int?, time: Long, fetchedAt: Long = 0) =
            WorkMetadataStore.SnapshotInput(
                key,
                json,
                "history:row:11:illust",
                time,
                EngagementObservation(WorkEngagement(views, bookmarks), time, fetchedAt)
            )

        store.putSnapshots(listOf(sample(null, 3, 20), sample(5, 7, 20)))
        assertEquals(WorkEngagement(5, 7), store.readEngagement(setOf(key))[key])

        store.putSnapshots(listOf(sample(90, 90, 19)))
        assertEquals(WorkEngagement(5, 7), store.readEngagement(setOf(key))[key])

        val snapshot = store.putSnapshots(listOf(sample(5, null, 21, fetchedAt = 10), sample(null, 0, 31))).first()
        assertEquals(WorkEngagement(5, 0), store.readEngagement(setOf(key))[key])

        assertTrue(
            store.retainSharedSnapshot(
                WorkMetadataStore.Reference(key, snapshot.revision),
                "downloads",
                listOf(
                    EngagementObservation(WorkEngagement(99, null), 100),
                    EngagementObservation(WorkEngagement(null, 2), 32)
                )
            )
        )
        assertEquals(WorkEngagement(5, 2), store.readEngagement(setOf(key))[key])
    }

    @Test fun warmedPinsAndValuesCanBeRemovedAndWrittenAgain() {
        val json = """{"id":42,"title":"Snapshot"}"""
        val original = store.putSnapshot(key, json, "owner:first")
        val reference = WorkMetadataStore.Reference(key, original.revision)
        val second = WorkMetadataStore.Pin(reference, "owner:second")
        assertEquals(0, store.putSnapshot(key, json, second.consumer).addedBytes)

        store.release(listOf(second))
        assertEquals(0, store.putSnapshot(key, json, second.consumer).addedBytes)
        assertTrue(second in store.pins("owner:", null, 8))

        store.removeConsumer("owner:first", key)
        store.removeConsumer(second.consumer)
        val afterCooldown = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000
        assertEquals(1, store.reclaimCooled(afterCooldown).deleted)
        assertNull(store.read(key, reference.revision))

        val restored = store.putSnapshot(key, json, second.consumer)
        assertEquals(original.revision, restored.revision)
        assertEquals(original.addedBytes, restored.addedBytes)
        assertEquals(listOf(second), store.pins("owner:", null, 8))
        assertEquals(json, store.read(key, restored.revision))
    }

    @Test fun pinCursorSeeksAcrossRevisionsWorksKindsAndConsumers() {
        val anotherWork = key.copy(id = 51)
        val novel = key.copy(kind = WorkMetadataKey.Kind.NOVEL)
        store.putSnapshot(key, "first", "history:a")
        store.putSnapshot(key, "second", "history:a")
        store.putSnapshot(anotherWork, "third", "history:a")
        store.putSnapshot(novel, "fourth", "history:a")
        store.putSnapshot(key, "fifth", "history:b")
        store.putSnapshot(key, "excluded", "other")

        val expected = store.pins("history:", null, 10)
        assertEquals(5, expected.size)
        var after: WorkMetadataStore.Pin? = null
        val paged = buildList {
            while (true) {
                val next = store.pins("history:", after, 1).singleOrNull() ?: break
                check(size < expected.size)
                add(next)
                after = next
            }
        }
        assertEquals(expected, paged)
    }

    @Test fun reclamationResumesAfterBothBatchLimitsAndCanDeleteAnOversizedValue() {
        repeat(4) { index ->
            store.putSnapshot(key, "snapshot $index", "owner")
        }
        store.removeConsumer("owner")
        val cooledAt = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000

        assertEquals(WorkMetadataStore.ReclaimBatch(0, false), store.reclaimCooled())
        assertEquals(WorkMetadataStore.ReclaimBatch(1, true), store.reclaimCooled(cooledAt, payloadLimit = 1))
        assertEquals(WorkMetadataStore.ReclaimBatch(2, true), store.reclaimCooled(cooledAt, limit = 2))
        assertEquals(WorkMetadataStore.ReclaimBatch(1, false), store.reclaimCooled(cooledAt))
        assertEquals(WorkMetadataStore.ReclaimBatch(0, false), store.reclaimCooled(cooledAt))
    }

    @Test fun versionTwoRetirementWithUnknownConsumerFollowsTheNormalCooldown() {
        val now = System.currentTimeMillis()
        val app = RuntimeEnvironment.getApplication()
        app.openOrCreateDatabase(WorkMetadataStore.DATABASE_NAME, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                """CREATE TABLE work_metadata (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    codec INTEGER NOT NULL, dictionary_id INTEGER NOT NULL, raw_size INTEGER NOT NULL,
                    payload BLOB NOT NULL, digest TEXT NOT NULL,
                    completeness INTEGER NOT NULL, observed_at INTEGER NOT NULL,
                    PRIMARY KEY(kind, work_id, revision)
                ) WITHOUT ROWID""",
            )
            db.execSQL(
                """CREATE TABLE work_metadata_consumer (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    consumer TEXT NOT NULL, PRIMARY KEY(kind, work_id, revision, consumer)
                ) WITHOUT ROWID""",
            )
            db.execSQL(
                """CREATE TABLE work_metadata_retired (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    retired_at INTEGER NOT NULL, PRIMARY KEY(kind, work_id, revision)
                ) WITHOUT ROWID""",
            )
            db.execSQL(
                """CREATE TRIGGER work_metadata_unpin AFTER DELETE ON work_metadata_consumer BEGIN
                    INSERT OR IGNORE INTO work_metadata_retired
                    VALUES (OLD.kind, OLD.work_id, OLD.revision, strftime('%s','now') * 1000);
                END""",
            )
            db.execSQL("INSERT INTO work_metadata VALUES ('illust', 41, '', 1, 1, 1, X'00', 'old', 1, 0)")
            db.execSQL("INSERT INTO work_metadata_retired VALUES ('illust', 41, '', ?)", arrayOf(now))
            db.version = 2
        }

        val revision = store.putSnapshot(key, "New snapshot", "downloads").revision
        store.removeConsumer("downloads", key)
        store.reclaimRetiredFor("downloads")

        assertNull(store.read(key, revision))
        assertEquals(WorkMetadataStore.ReclaimBatch(0, false), store.reclaimCooled(now))
        assertEquals(WorkMetadataStore.ReclaimBatch(1, false), store.reclaimCooled(now + WorkMetadataStore.RETENTION_MS))
    }

    @Test fun v4JournalKeepsCurrentReceiptsAfterRevisionColumnIsAdded() {
        val app = RuntimeEnvironment.getApplication()
        val receipt = WorkMetadataStore.PendingDownload(key, "v4", "42.png", "file:///42.png", 0, 1, "work")
        store.putDownload(receipt, "metadata", 1, "downloads")
        SQLiteDatabase.openDatabase(app.getDatabasePath(WorkMetadataStore.DATABASE_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("ALTER TABLE work_metadata_pending_download RENAME TO receipt_v5")
            db.execSQL(
                """CREATE TABLE work_metadata_pending_download (
                    file_name TEXT PRIMARY KEY NOT NULL, file_path TEXT NOT NULL, kind TEXT NOT NULL,
                    work_id INTEGER NOT NULL, page INTEGER NOT NULL, download_time INTEGER NOT NULL,
                    search_text TEXT NOT NULL, token TEXT NOT NULL UNIQUE, task_uuid TEXT
                ) WITHOUT ROWID""",
            )
            db.execSQL(
                """INSERT INTO work_metadata_pending_download
                    SELECT file_name, file_path, kind, work_id, page, download_time, search_text, token, task_uuid FROM receipt_v5""",
            )
            db.execSQL("DROP TABLE receipt_v5")
            db.execSQL("CREATE INDEX work_metadata_download_by_work ON work_metadata_pending_download(work_id, kind)")
            db.execSQL("DROP TABLE work_metadata_engagement")
            db.version = 4
        }

        val reopened = WorkMetadataStore(app)
        assertEquals(listOf(receipt), reopened.pendingDownloads(null, 8))
        assertEquals("metadata", reopened.read(key))
        assertEquals(setOf(WorkMetadataStore.Reference(key)), reopened.pendingDownloadReferences(listOf(key.id)))
    }

    @Test fun receiptFailureRollsBackTheValueAndPinAndCanBeRetried() {
        assertNull(store.read(key))
        val app = RuntimeEnvironment.getApplication()
        val file = app.getDatabasePath(WorkMetadataStore.DATABASE_NAME)
        val receipt = WorkMetadataStore.PendingDownload(key, "receipt", "42.png", "file:///42.png", 0, 1, "work")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL(
                """CREATE TRIGGER fail_receipt BEFORE INSERT ON work_metadata_pending_download
                    BEGIN SELECT RAISE(ABORT, 'receipt write failed'); END""",
            )
            assertThrows(SQLiteException::class.java) { store.putDownload(receipt, "metadata", 1, "downloads") }
            assertNull(store.read(key))
            assertTrue(store.pins("downloads", null, 8).isEmpty())
            assertTrue(store.pendingDownloads(null, 8).isEmpty())

            db.execSQL("DROP TRIGGER fail_receipt")
            store.putDownload(receipt, "metadata", 1, "downloads")
        }
        assertEquals("metadata", store.read(key))
        assertEquals(listOf(receipt), store.pendingDownloads(null, 8))
    }

    @Test fun warmPageSkipsSqlAndDecodingAndOnlyReloadsChangedWork() {
        val expected = (1L..24L).associate { id ->
            val reference = WorkMetadataStore.Reference(key.copy(id = id))
            val json = """{"id":$id,"title":"Work $id"}"""
            store.putCurrent(reference.key, json, 1, 1, "downloads")
            reference to json
        }.toMutableMap()

        val cold = WorkMetadataStore.ReadTiming()
        assertEquals(expected, store.readAll(expected.keys, cold))
        assertEquals(1, cold.queries)
        assertEquals(24, cold.decoded)
        val warm = WorkMetadataStore.ReadTiming()
        assertEquals(expected, store.readAll(expected.keys, warm))
        assertEquals(24, warm.cacheHits)
        assertEquals(0, warm.queries)
        assertEquals(0, warm.decoded)

        val edited = expected.keys.first()
        val updated = """{"id":1,"title":"New title"}"""
        expected[edited] = updated
        store.putCurrent(edited.key, updated, 1, 2, "downloads")
        val refresh = WorkMetadataStore.ReadTiming()
        assertEquals(expected, store.readAll(expected.keys, refresh))
        assertEquals(23, refresh.cacheHits)
        assertEquals(1, refresh.queries)
        assertEquals(1, refresh.decoded)

        store.removeConsumer("downloads", edited.key)
        assertEquals(updated, store.read(edited.key))
        val cooledAt = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000
        assertEquals(1, store.reclaimCooled(cooledAt).deleted)
        assertNull(store.read(edited.key))
    }

    @Test fun nearlyWarmPageOnlyFetchesItsMissesAndLargerMissSetsStayBatched() {
        val refs = (1L..8L).map { id ->
            val work = key.copy(id = id)
            store.putCurrent(work, "title$id", 1, 1, "downloads")
            WorkMetadataStore.Reference(work)
        }
        fun read(size: Int, misses: Int, queries: Int) {
            val timing = WorkMetadataStore.ReadTiming()
            val values = store.readAll(refs.take(size).toSet(), timing)
            assertEquals(size, values.size)
            values.forEach { (ref, value) -> assertEquals("title${ref.key.id}", value) }
            assertEquals(size - misses, timing.cacheHits)
            assertEquals(misses, timing.decoded)
            assertEquals(queries, timing.queries)
        }
        read(3, 3, 1)
        read(5, 2, 2)
        read(6, 1, 1)
        read(6, 0, 0)
        read(8, 2, 2)
    }

    @Test fun anInFlightReadCannotCacheAValueReplacedWhileDecoding() {
        val reference = WorkMetadataStore.Reference(key)
        store.putCurrent(key, "before", 1, 1, "downloads")
        val cursorReady = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val reader = pool.submit(
                Callable {
                    var checks = 0
                    store.readAll(setOf(reference), null) {
                        // Let the writer replace the value after the read, before cache publication.
                        if (++checks == 3) {
                            cursorReady.countDown()
                            check(releaseRead.await(12, SECONDS))
                        }
                    }
                }
            )
            assertTrue(cursorReady.await(12, SECONDS))
            pool.submit { store.putCurrent(key, "after", 1, 2, "downloads") }.get(10, SECONDS)
            releaseRead.countDown()
            reader.get(10, SECONDS)
            assertEquals("after", store.read(key))
        } finally {
            releaseRead.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun invalidCompressedFrameDoesNotPreventReadingTheRestOfTheBatch() {
        val good = key.copy(id = 43)
        store.putCurrent(key, "broken", 1, 1, "downloads")
        store.putCurrent(good, "readable", 1, 1, "downloads")
        val app = RuntimeEnvironment.getApplication()
        val path = app.getDatabasePath(WorkMetadataStore.DATABASE_NAME)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE work_metadata SET payload = X'0001' WHERE work_id = ?", arrayOf(key.id))
        }
        val goodRef = WorkMetadataStore.Reference(good)
        val result = store.readAll(linkedSetOf(WorkMetadataStore.Reference(key), goodRef))
        assertEquals(mapOf(goodRef to "readable"), result)
    }

    private fun <T> concurrently(count: Int, action: (Int) -> T): List<T> {
        val ready = CountDownLatch(12)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(12)
        try {
            val futures = (0 until count).map { index ->
                executor.submit(
                    Callable {
                        ready.countDown()
                        check(start.await(10, SECONDS))
                        action(index)
                    }
                )
            }
            assertTrue(ready.await(10, SECONDS))
            start.countDown()
            return futures.map { it.get(20, SECONDS) }
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }
}
