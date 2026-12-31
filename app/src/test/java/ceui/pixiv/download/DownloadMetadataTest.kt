package ceui.pixiv.download

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.importer.DownloadImporter
import ceui.pixiv.download.maintenance.RenameSweeper
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DownloadMetadataTest {
    private lateinit var db: AppDatabase
    private lateinit var store: WorkMetadataStore
    private lateinit var metadata: DownloadMetadata
    private val dao get() = db.downloadDao()

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        store = WorkMetadataStore(app)
        metadata = DownloadMetadata(store, dao)
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun newPagesShareOneValueAndMixedSearchReturnsWholeWorks() {
        val original = """{"id":20,"title":"Library","user":{"name":"Artist"},"tags":[{"name":"図書館","translated_name":"archive"}]}"""
        metadata.insert(record("20_p0.png", 20, original))
        metadata.insert(record("20_p1.png", 20, original))
        dao.insertDownload(record("10_p0.png", 10, """{"id":10,"title":"Legacy archive"}"""))

        val page = dao.getDownloadByFileName("20_p0.png")
        assertNull(page.illustGson)
        assertEquals(WorkMetadataStore.CURRENT, page.metadataRevision)
        assertEquals(original, metadata.read(page))
        assertNotNull(dao.getDownloadByFileName("10_p0.png").illustGson)
        val cards = dao.getDoneCards(Params.NOVEL_KEY, "archive", 10, 0)
        assertEquals(listOf(2, 1), cards.map { it.pageCount })
        assertEquals(2, dao.countDoneCards(Params.NOVEL_KEY, "archive"))
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "Artist"))
    }

    @Test fun manualMigrationKeepsDifferentHistoricalSnapshotsAndIsIdempotent() {
        val first = """{"id":30,"title":"Old title","caption":"Original caption"}"""
        val second = """{"id":30,"title":"New title"}"""
        dao.insertDownload(record("30_p0.png", 30, first))
        dao.insertDownload(record("30_p1.png", 30, second))

        val batch = dao.legacyMetadataBatch("", 10)
        assertEquals(2, batch.size)
        batch.forEach { assertNotNull(metadata.migrate(it)) }

        val page0 = dao.getDownloadByFileName("30_p0.png")
        val page1 = dao.getDownloadByFileName("30_p1.png")
        assertNull(page0.illustGson)
        assertNull(page1.illustGson)
        assertNotEquals(page0.metadataRevision, page1.metadataRevision)
        assertEquals(first, metadata.read(page0))
        assertEquals(second, metadata.read(page1))
        assertEquals(0, dao.legacyMetadataBatch("", 10).size)
        assertNull(metadata.migrate(batch.first()))
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "Old title"))
    }

    @Test fun legacyAndNewImportsCanBeEnrichedWithoutRewritingLegacyPayload() {
        val stub = """{"id":40,"shaft_imported":true}"""
        dao.insertDownload(record("40_p0.png", 40, stub))
        metadata.insertImported(listOf(record("40_p1.png", 40, null)))
        assertEquals(stub, metadata.read(dao.getDownloadByFileName("40_p1.png")))

        val enriched = """{"id":40,"title":"Imported art","user":{"name":"Artist"}}"""
        metadata.enrichImported(40, enriched)

        val old = dao.getDownloadByFileName("40_p0.png")
        val new = dao.getDownloadByFileName("40_p1.png")
        assertEquals(stub, old.illustGson)
        assertNull(new.illustGson)
        assertEquals(enriched, metadata.read(old))
        assertEquals(enriched, metadata.read(new))
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "Imported art"))
    }

    @Test fun pageReadsPreserveLegacyImportedAndPinnedValues() {
        val art = """{"id":60,"title":"Shared artwork"}"""
        val snapshotJson = """{"id":60,"title":"Historical artwork"}"""
        val novel = """{"id":60,"title":"Novel with the same ID"}"""
        val stub = DownloadImporter.minimalIllustGson(60)
        metadata.insert(record("60_p0.png", 60, art))
        metadata.insert(record("60_p1.png", 60, art))
        metadata.insert(record(Params.NOVEL_KEY + "60", 60, novel))
        dao.insertDownload(record("60_p2.png", 60, snapshotJson))
        checkNotNull(metadata.migrate(dao.getDownloadByFileName("60_p2.png")))
        val missing = record("missing.png", 60, stub).apply { metadataRevision = "missing-revision" }
        val legacy = record("legacy.png", 60, snapshotJson)
        val imports = listOf(record("imported.png", 60, stub), record("pending.png", 61, null))
        metadata.insertImported(imports)

        val leading = listOf("60_p0.png", "60_p1.png", "60_p2.png", Params.NOVEL_KEY + "60")
            .map(dao::getDownloadByFileName) + listOf(missing, legacy) + imports
        // More than one bind chunk, with missing values mixed into valid keys.
        val rows = (1000L..1100L).map { id ->
            record("$id.png", id, null).apply { metadataRevision = WorkMetadataStore.CURRENT }
        } + leading
        val timing = WorkMetadataStore.ReadTiming()
        val values = metadata.readPage(rows, timing)
        assertEquals(rows.associate { it.fileName to metadata.read(it) }, values)
        assertEquals(listOf(art, art, snapshotJson, novel, stub, snapshotJson, art,
            DownloadImporter.minimalIllustGson(61)), leading.map { values[it.fileName] })
        assertEquals(2, timing.queries)
    }

    @Test fun clearingDownloadsKeepsValuesOwnedByAnotherConsumer() {
        val json = """{"id":50,"title":"Shared"}"""
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 50)
        metadata.insert(record("50_p0.png", 50, json))
        store.putCurrent(key, json, 1, 50, "history")

        metadata.clearAll()

        assertNull(dao.getDownloadByFileName("50_p0.png"))
        assertEquals(0L, metadata.storedBytes())
        assertEquals(json, store.read(key))
    }

    @Test fun deletingArtworkKeepsTheNovelWithTheSameId() {
        val art = """{"id":60,"title":"Artwork"}"""
        val novel = """{"id":60,"title":"Novel"}"""
        metadata.insert(record("60_p0.png", 60, art))
        metadata.insert(record(Params.NOVEL_KEY + "60", 60, novel))

        metadata.delete(dao.getDownloadByFileName("60_p0.png"), 60)

        val artKey = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 60)
        assertEquals(art, store.read(artKey))
        assertEquals(0, store.reclaimCooled().deleted)
        assertEquals(1, store.reclaimCooled(System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS).deleted)
        assertNull(store.read(artKey))
        assertEquals(novel, metadata.read(dao.getDownloadByFileName(Params.NOVEL_KEY + "60")))
    }

    @Test fun renamePlannerRecognizesSeparatedImportPlaceholders() = runBlocking {
        metadata.insertImported(listOf(record("70_p0.png", 70, null)))
        val images = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images)
        val downloads = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads)
        val plan = RenameSweeper.plan(
            context = RuntimeEnvironment.getApplication(),
            dao = dao,
            config = ConfigPresets.byAuthorMultiPageGroup(images, downloads),
            readMetadata = metadata::read,
        )

        assertEquals(1, plan.needsEnrich)
        assertEquals(0, plan.broken)
    }

    @Test fun backgroundReconciliationRetiresOnlyUnreferencedDownloadRevisions() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 70)
        val original = """{"id":70,"title":"Old title"}"""
        val surviving = """{"id":70,"title":"New title"}"""
        dao.insertDownload(record("70_p0.png", 70, original))
        dao.insertDownload(record("70_p1.png", 70, surviving))
        dao.legacyMetadataBatch("", 10).forEach { assertNotNull(metadata.migrate(it)) }

        val removed = dao.getDownloadByFileName("70_p0.png")
        metadata.delete(removed, null)
        val orphan = store.putSnapshot(key, """{"id":70,"title":"Unpublished metadata"}""", "downloads")
        metadata.reconcilePins()

        assertEquals(0, store.reclaimCooled().deleted)
        assertEquals(2, store.reclaimCooled(System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000).deleted)
        assertNull(store.read(key, requireNotNull(removed.metadataRevision)))
        assertNull(store.read(key, orphan.revision))
        assertEquals(surviving, metadata.read(dao.getDownloadByFileName("70_p1.png")))
    }

    @Test fun backgroundReconciliationKeepsCurrentValueUsedByAnOfflineImport() {
        val art = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 71)
        val novel = art.copy(kind = WorkMetadataKey.Kind.NOVEL)
        val json = """{"id":71,"title":"Cached artwork"}"""
        store.putCurrent(art, json, 1, 1, "downloads")
        store.putCurrent(novel, """{"id":71,"title":"Orphaned novel"}""", 1, 1, "downloads")
        metadata.insertImported(listOf(record("71_p0.png", 71, null)))

        metadata.reconcilePins()
        assertEquals(1, store.reclaimCooled(System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000).deleted)
        assertNull(store.read(novel))
        assertEquals(json, metadata.read(dao.getDownloadByFileName("71_p0.png")))
    }

    @Test fun wipeReclaimsOldAndNewDownloadRetirementsAndKeepsHistoryValues() {
        val json = """{"id":72,"title":"Freshly retired by wipe"}"""
        val priorJson = """{"id":73,"title":"Already retired before wipe"}"""
        val sharedJson = """{"id":74,"title":"Shared with history"}"""
        val historicalJson = """{"id":75,"title":"Retired by history"}"""
        val repinnedJson = """{"id":76,"title":"Pinned again during wipe"}"""
        val fresh = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 72)
        val prior = fresh.copy(id = 73)
        val shared = fresh.copy(id = 74)
        val historical = fresh.copy(id = 75)
        val repinned = fresh.copy(id = 76)

        metadata.insert(record("72.png", 72, json))
        metadata.insert(record("73.png", 73, priorJson))
        metadata.delete(dao.getDownloadByFileName("73.png"), null)
        metadata.insert(record("74.png", 74, sharedJson))
        store.putCurrent(shared, sharedJson, 1, 74, "history")
        val oldHistory = store.putSnapshot(historical, historicalJson, "history")
        store.removeConsumer("history", historical)
        metadata.insert(record("76.png", 76, repinnedJson))

        metadata.clearAll()
        store.putCurrent(repinned, repinnedJson, 1, 76, "history")
        assertEquals(json, store.read(fresh))
        assertEquals(priorJson, store.read(prior))

        repeat(2) { metadata.reclaimRetiredDownloads() }
        assertNull(dao.getDownloadByFileName("72.png"))
        assertNull(store.read(fresh))
        assertNull(store.read(prior))
        assertEquals(sharedJson, store.read(shared))
        assertEquals(repinnedJson, store.read(repinned))
        assertEquals(historicalJson, store.read(historical, oldHistory.revision))
    }

    private fun record(name: String, id: Long, json: String?) = DownloadEntity().apply {
        fileName = name
        filePath = "content://media/$name"
        illustId = id
        illustGson = json
        downloadTime = id
    }
}
