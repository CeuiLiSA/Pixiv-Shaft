package ceui.pixiv.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import ceui.pixiv.sync.adapters.WatchLaterSyncAdapter
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WatchLaterRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var store: WorkMetadataStore
    private lateinit var downloads: DownloadMetadata
    private lateinit var watchLater: WatchLaterRepository
    private val dao get() = db.generalDao()
    private val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 42)
    private val thin = """{"id":42,"title":"Work"}"""
    private val full = """{"id":42,"title":"Work","caption":"Detail"}"""

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        store = WorkMetadataStore(app)
        downloads = DownloadMetadata(store, db.downloadDao())
        watchLater = WatchLaterRepository(db, store, downloads)
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun threeConsumersShareTheSameRevisionAndWatchLaterSurvivesDownloadWipe() {
        val history = LocalHistoryMetadata(store)
        assertTrue(history.record(db, HistoryRecord(11, "illust", 42, 20, "Work", full), null))
        val revision = requireNotNull(db.localHistoryDao().metadataRevision(11, "illust", 42))
        watchLater.save(illust())
        assertEquals(revision, current().metadataRevision)
        assertTrue(downloads.insert(download()))
        assertEquals(revision, downloadRow().metadataRevision)
        assertEquals(full, watchLater.list(RecordType.WATCH_LATER).single().json)
        assertEquals(0L, downloads.storageUsage(null).exclusiveBytes)
        assertTrue(downloads.storageUsage(null).sharedAllocatedBytes > 0)

        db.localHistoryDao().clear(11)
        history.reconcilePins(db)
        downloads.clearAll()
        downloads.reclaimRetiredDownloads()
        assertEquals(full, store.read(key, revision))
        assertEquals(full, watchLater.list(RecordType.WATCH_LATER).single().json)
        watchLater.clear(RecordType.WATCH_LATER)
        assertTrue(watchLater.list(RecordType.WATCH_LATER).isEmpty())
        store.reclaimCooled(afterCooldown())
        assertNull(store.read(key, revision))
    }

    @Test fun backgroundAdoptionMovesAThinWatchAndItsDownloadsToNewerCompatibleHistory() {
        watchLater.save(illust())
        val initial = requireNotNull(current().metadataRevision)
        assertTrue(downloads.insert(download()))
        assertEquals(initial, downloadRow().metadataRevision)

        val history = LocalHistoryMetadata(store)
        assertTrue(history.record(db, HistoryRecord(11, "illust", 42, 20, "Work", full), null))
        val newer = requireNotNull(db.localHistoryDao().metadataRevision(11, "illust", 42))
        assertNotEquals(initial, newer)
        assertEquals(42L, watchLater.adoptPage(RecordType.WATCH_LATER, 0) {})
        assertEquals(newer, current().metadataRevision)
        assertEquals(newer, downloadRow().metadataRevision)
        assertEquals(10L, current().updatedTime)
        store.reclaimCooled(afterCooldown())
        assertNull(store.read(key, initial))
    }

    @Test fun adoptionNeverReplacesAnUnreadableSnapshotBasedOnItsCompactSummary() {
        watchLater.save(illust(full))
        val original = current()
        val revision = requireNotNull(original.metadataRevision)
        assertEquals(thin, original.json)
        store.putSnapshot(key, full.replace("Detail", "Different detail"), "history:row:11:illust")

        val app = RuntimeEnvironment.getApplication()
        SQLiteDatabase.openDatabase(
            app.getDatabasePath(WorkMetadataStore.DATABASE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { values ->
            values.execSQL("UPDATE work_metadata SET dictionary_id = 999 WHERE revision = ?", arrayOf(revision))
            assertEquals(thin, watchLater.list(RecordType.WATCH_LATER).single().json)
            watchLater.adoptPage(RecordType.WATCH_LATER, 0) {}
            assertEquals(original, current())
            values.execSQL("UPDATE work_metadata SET dictionary_id = 1 WHERE revision = ?", arrayOf(revision))
        }
        store.reclaimCooled(afterCooldown())
        assertEquals(full, watchLater.list(RecordType.WATCH_LATER).single().json)
    }

    @Test fun detachingAndRemoteRefreshKeepSyncProjectionAndSameIdNovelIndependent() = runBlocking {
        val body = """{"id":42,"title":"Work","caption":"Local detail","visible":true,"width":100,"height":200,
            "page_count":2,"x_restrict":0,"is_bookmarked":true,"image_urls":{"medium":"https://i/m.jpg"},
            "user":{"id":7,"name":"Author","profile_image_urls":{"medium":"https://i/a.jpg"},"is_followed":true}}"""
        dao.insert(illust(body))
        watchLater.save(
            GeneralEntity(
                42,
                """{"id":42,"title":"Novel"}""",
                EntityType.NOVEL,
                RecordType.WATCH_LATER_NOVEL,
                11
            )
        )
        val sync = adapter()
        val before = sync.readAllLocal().associateBy { it.entityKey }
        watchLater.adoptPage(RecordType.WATCH_LATER, 0) {}
        val revision = requireNotNull(current().metadataRevision)
        assertFalse(current().json.contains("Local detail"))
        assertEquals(before, sync.readAllLocal().associateBy { it.entityKey })

        val portable = watchLater.materialize(listOf(current()), requireSnapshot = true).single()
        assertNull(portable.metadataRevision)
        val restored = JsonParser.parseString(portable.json).asJsonObject
        assertEquals("Local detail", restored["caption"].asString)
        assertFalse(restored.has("is_bookmarked"))
        assertFalse(restored["user"].asJsonObject.has("is_followed"))

        sync.applyRemote(
            listOf(
                SyncRecord(
                    SyncCollections.WATCH_LATER,
                    "illust:42",
                    deleted = false,
                    updatedAt = 30,
                    payloadJson = """{"kind":"illust","workId":42,"title":"Work","addedAt":30}"""
                )
            )
        )
        assertEquals(revision, current().metadataRevision)
        assertEquals(30L, current().updatedTime)
        sync.reconcileReset(emptyList(), setOf("novel:42"))
        assertNull(dao.getByRecordTypeAndId(RecordType.WATCH_LATER, 42))
        assertEquals("novel:42", sync.readAllLocal().single().entityKey)
    }

    @Test fun cloudSummaryCanReuseCompatibleHistoryWithMissingWireFields() = runBlocking {
        val history = LocalHistoryMetadata(store)
        assertTrue(history.record(db, HistoryRecord(11, "illust", 42, 20, "Work", full), null))
        val revision = db.localHistoryDao().metadataRevision(11, "illust", 42)
        assertNotNull(revision)
        val sync = adapter()
        sync.applyRemote(
            listOf(
                SyncRecord(
                    SyncCollections.WATCH_LATER,
                    "illust:42",
                    deleted = false,
                    updatedAt = 8,
                    payloadJson = """{"kind":"illust","workId":42,"title":"Work","addedAt":8}"""
                )
            )
        )
        assertEquals(revision, current().metadataRevision)
        assertEquals(full, watchLater.list(RecordType.WATCH_LATER).single().json)
        assertEquals(8L, current().updatedTime)
        assertFalse(sync.readAllLocal().single().payloadJson.orEmpty().contains("Detail"))
    }

    @Test fun summariesAndDownloadsNeverBorrowExplicitlyRestrictedHistory() {
        val restrictions = listOf(
            """"visible":false""",
            """"restrict":1""",
            """"restriction_attributes":["private"]""",
            """"is_mypixiv_only":true""",
        )
        val refs = restrictions.map { flag ->
            val raw = """{"id":42,"title":"Work","caption":"Private",$flag}"""
            val revision = store.putSnapshot(key, raw, "history:row:12:illust").revision
            WorkMetadataStore.Reference(key, revision)
        }
        watchLater.applyRemote(illust(), JsonParser.parseString(thin).asJsonObject)
        assertNull(current().metadataRevision)
        assertEquals(thin, watchLater.list(RecordType.WATCH_LATER).single().json)
        assertTrue(downloads.insert(download()))
        assertEquals(WorkMetadataStore.CURRENT, downloadRow().metadataRevision)
        for (ref in refs) {
            assertEquals(0, downloads.shareSnapshot(DownloadMetadata.HistorySnapshot(ref, 20)))
        }
        assertEquals(thin, downloads.read(downloadRow()))
    }

    @Test fun missingValueUsesCompactFallbackAndUnpublishedPinsAreCollected() {
        watchLater.save(illust(full))
        val revision = requireNotNull(current().metadataRevision)
        val orphan = store.putSnapshot(key.copy(id = 43), """{"id":43,"title":"Orphan"}""", "watch_later:illust")
        watchLater.reconcilePins {}
        store.reclaimCooled(afterCooldown())
        assertNull(store.read(key.copy(id = 43), orphan.revision))
        assertNotNull(store.read(key, revision))
        store.removeConsumer("watch_later:illust", key)
        store.reclaimCooled(afterCooldown())
        assertEquals(thin, watchLater.list(RecordType.WATCH_LATER).single().json)
        assertEquals(42L, current().id)
    }

    private fun adapter() = WatchLaterSyncAdapter(
        generalDaoProvider = { dao },
        onWatchLaterChanged = { _, _ -> },
        writeRemote = watchLater::applyRemote,
        removeRemote = watchLater::remove,
        readMembership = { watchLater.readMembership(it) },
    )

    private fun illust(json: String = thin) = GeneralEntity(42, json, EntityType.ILLUST, RecordType.WATCH_LATER, 10)

    private fun current() = checkNotNull(dao.getByRecordTypeAndId(RecordType.WATCH_LATER, 42))

    private fun download() = DownloadEntity().apply {
        fileName = "42.png"
        filePath = "/42.png"
        illustId = 42
        illustGson = thin
        downloadTime = 15
    }

    private fun downloadRow() = db.downloadDao().getDownloadByFileName("42.png")

    private fun afterCooldown() = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000
}
