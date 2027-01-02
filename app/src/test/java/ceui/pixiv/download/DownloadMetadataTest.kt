package ceui.pixiv.download

import android.app.Application
import android.net.Uri
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.database.DownloadingEntity
import ceui.lisa.utils.Params
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.importer.DownloadImporter
import ceui.pixiv.download.maintenance.RenameSweeper
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkEngagement
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import java.io.FileNotFoundException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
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

    @Test fun searchKeepsOriginalValuesAndWorksBeforeImportEnrichmentOrIdBackfill() {
        val json = """{"id":234567,"title":"Lake","type":"manga","create_date":"2026-12-31T12:34:56+09:00",
            "user":{"id":817263,"name":"Artist","account":"painter"},"series":{"id":404040,"title":"Seasons"},
            "tags":[{"name":"湖","translated_name":"Lagoon"}],"tools":["Watercolor"],"width":1536,
            "image_urls":{"large":"https://img.invalid/unique-image-path"}}"""
        metadata.insert(record("cover.png", 234567, json))
        metadata.insertImported(listOf(record("custom.png", 998877, null)))

        fun assertMatch(keyword: String, expectedId: Long) {
            val cards = dao.getDoneCards(Params.NOVEL_KEY, keyword, 5, 0)
            assertEquals(keyword, listOf("illust:$expectedId"), cards.map { it.cardKey })
            assertEquals(keyword, 1, dao.countDoneCards(Params.NOVEL_KEY, keyword))
        }
        for (keyword in listOf(
            "cover", "34567", "Lake", "manga", "2026-12-31", "817263", "Artist",
            "painter", "404040", "Seasons", "湖", "Lagoon", "Watercolor", "1536"
        )) {
            assertMatch(keyword, 234567)
        }
        assertEquals(0, dao.countDoneCards(Params.NOVEL_KEY, "unique-image-path"))
        assertMatch("998877", 998877)

        db.openHelper.writableDatabase.execSQL("UPDATE illust_download_table SET cardKey = ''")
        assertMatch("998877", 998877)
        assertMatch("817263", 234567)
        dao.insert(record("legacy.png", 0, """{"id":765432,"title":"Legacy"}"""))
        assertMatch("998877", 998877)
        assertMatch("817263", 234567)
        assertMatch("765432", 765432)
    }

    @Test fun searchNeverMatchesJsonKeysOrImageUrlsAndTreatsWildcardsLiterally() {
        val legacy = """{"id":96,"title":"A\u0026B","image_urls":{"large":"https://img.invalid/hidden-path"}}"""
        val fresh = """{"id":97,"title":"Beautiful","image_urls":{"large":"https://img.invalid/hidden-path"}}"""
        dao.insertDownload(record("cover.png", 96, legacy))
        metadata.insert(record("next.png", 97, fresh))
        dao.insertDownload(record("other.png", 98, """{"id":98,"title":"Unrelated"}"""))

        fun matches(keyword: String, vararg ids: Long) {
            val cards = dao.getDoneCards(Params.NOVEL_KEY, keyword, 10, 0)
            assertEquals(keyword, ids.map { "illust:$it" }, cards.map { it.cardKey })
            assertEquals(keyword, ids.size, dao.countDoneCards(Params.NOVEL_KEY, keyword))
        }
        matches("A&B", 96)
        assertEquals(legacy, dao.getDownloadByFileName("cover.png").illustGson)
        assertNull(dao.getDownloadByFileName("other.png").metadataSearchText)
        matches("image_urls")
        matches("hidden-path")
        matches("title")
        matches("invalid")
        matches("beautiful", 97)

        metadata.insert(record("a_b.png", 99, """{"id":99,"title":"100%!"}"""))
        matches("_", 99)
        matches("%", 99)
        matches("!", 99)
        matches("100%!", 99)
    }

    @Test fun sharingAnInlineDownloadKeepsItsOriginalSearchTerms() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 85)
        val original = """{"id":85,"title":"Work","user":{"id":42,"account":"former-name"},"series":{"id":555555}}"""
        val shared = """{"id":85,"title":"Work","user":{"id":42},"caption":"Full history"}"""
        dao.insertDownload(record("drawing.png", key.id, original))
        val snapshot = store.putSnapshot(key, shared, "history:row:11:illust")
        val reference = WorkMetadataStore.Reference(key, snapshot.revision)

        assertEquals(1, metadata.shareSnapshot(DownloadMetadata.HistorySnapshot(reference, 100)))
        assertNull(dao.getDownloadByFileName("drawing.png").illustGson)
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "former-name"))
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "555555"))
    }

    @Test fun repeatedPreparationUsesExactContentAndCurrentSharedCandidates() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 21)
        val json = """{"id":21,"title":"Original"}"""
        assertTrue(metadata.insert(record("21_p0.png", key.id, json)))
        assertEquals(WorkMetadataStore.CURRENT, dao.getDownloadByFileName("21_p0.png").metadataRevision)

        val owner = "history:row:11:illust"
        val full = """{"id":21,"title":"Original","caption":"Full history"}"""
        val shared = store.putSnapshot(key, full, owner)
        assertTrue(metadata.insert(record("21_p1.png", key.id, String(json.toCharArray()))))
        val second = dao.getDownloadByFileName("21_p1.png")
        assertEquals(shared.revision, second.metadataRevision)
        assertEquals(full, metadata.read(second))

        store.removeConsumer(owner, key)
        assertTrue(metadata.insert(record("21_p2.png", key.id, json)))
        assertEquals(WorkMetadataStore.CURRENT, dao.getDownloadByFileName("21_p2.png").metadataRevision)

        val revised = """{"id":21,"title":"Updated"}"""
        assertTrue(metadata.insert(record("21_p3.png", key.id, revised)))
        val updated = dao.getDownloadByFileName("21_p3.png")
        assertEquals("Updated", updated.metadataSearchText)
        assertEquals(revised, metadata.read(updated))
        assertEquals(full, metadata.read(second))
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

    @Test fun batchMigrationChecksEachRowAndChargesTheSharedSnapshotOnlyOnce() {
        val original = """{"id":31,"title":"同じ絵","caption":"Shared across pages"}"""
        val replacement = """{"id":31,"title":"Changed while scanning"}"""
        val rows = listOf(
            record("31_p0.png", 31, original),
            record("32.png", 32, "broken"),
            record("31_p1.png", 31, original),
            record("31_p2.png", 31, original),
        )
        rows.forEach(dao::insertDownload)
        dao.insertDownload(record("31_p0.png", 31, replacement))
        val failures = mutableListOf<Exception>()
        val result = metadata.migrateBatch(rows) { failures.add(it) }
        assertEquals(1, failures.size)
        assertNull(result[0])
        assertNull(result[1])
        assertEquals(replacement, dao.getDownloadByFileName("31_p0.png").illustGson)
        assertEquals("broken", dao.getDownloadByFileName("32.png").illustGson)
        val first = dao.getDownloadByFileName("31_p1.png")
        val second = dao.getDownloadByFileName("31_p2.png")
        assertEquals(original, metadata.read(first))
        assertEquals(first.metadataRevision, second.metadataRevision)
        val savedPerRow = original.toByteArray().size.toLong() - first.metadataRevision!!.length -
            first.metadataSearchText!!.toByteArray().size
        assertEquals(savedPerRow - metadata.storedBytes(), result[2])
        assertEquals(savedPerRow, result[3])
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

    @Test fun manualMigrationLeavesLegacyImportPendingUntilEnrichment() {
        val name = "old-import.png"
        val stub = DownloadImporter.minimalIllustGson(41)
        dao.insertDownload(record(name, 41, stub))

        assertNull(metadata.migrate(dao.getDownloadByFileName(name)))
        val pending = dao.getDownloadByFileName(name)
        assertNull(pending.metadataRevision)
        assertEquals(stub, pending.illustGson)

        val enriched = """{"id":41,"title":"Enriched artwork","user":{"name":"Artist"}}"""
        metadata.enrichImported(41, enriched)
        val current = dao.getDownloadByFileName(name)
        assertEquals(WorkMetadataStore.CURRENT, current.metadataRevision)
        assertEquals(enriched, metadata.read(current))
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "Enriched artwork"))

        assertNotNull(metadata.migrate(current))
        val migrated = dao.getDownloadByFileName(name)
        assertNull(migrated.illustGson)
        assertEquals(enriched, metadata.read(migrated))
        assertEquals(1, dao.countDoneCards(Params.NOVEL_KEY, "Enriched artwork"))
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
        assertEquals(
            listOf(
                art,
                art,
                snapshotJson,
                novel,
                stub,
                snapshotJson,
                art,
                DownloadImporter.minimalIllustGson(61)
            ),
            leading.map { values[it.fileName] }
        )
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

    @Test fun failedFirstPublicationNeverEnrichesAnImportedPlaceholder() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 92)
        val stub = DownloadImporter.minimalIllustGson(key.id)
        metadata.insertImported(listOf(record("92_p0.png", key.id, null)))
        val imported = dao.getDownloadByFileName("92_p0.png")
        val candidate = """{"id":92,"title":"Unpublished","total_view":90}"""
        assertThrows(SecurityException::class.java) {
            metadata.publish(record("92_p1.png", key.id, candidate)) {
                assertEquals(stub, metadata.read(imported))
                throw SecurityException("publication rejected")
            }
        }
        assertEquals(stub, metadata.read(imported))
        assertNull(store.read(key))
        assertNull(store.readEngagement(setOf(key))[key])
        metadata.reconcilePins()
        assertEquals(1, store.reclaimCooled(System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000).deleted)
        val enriched = """{"id":92,"title":"Imported"}"""
        metadata.enrichImported(key.id, enriched)
        assertEquals(enriched, metadata.read(dao.getDownloadByFileName("92_p0.png")))
    }

    @Test fun failedPublicationDoesNotChangeEngagementOfAnExistingFixedPage() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 93)
        val original = """{"id":93,"title":"Original","total_view":10,"total_bookmarks":3}"""
        val edited = """{"id":93,"title":"New","total_view":20,"total_bookmarks":7}"""
        assertTrue(metadata.publish(record("93_p0.png", key.id, original).apply { metadataFetchedAt = 10 }) {})
        val first = dao.getDownloadByFileName("93_p0.png")
        assertNotEquals(WorkMetadataStore.CURRENT, first.metadataRevision)
        assertThrows(SecurityException::class.java) {
            metadata.publish(record("93_p1.png", key.id, edited).apply { metadataFetchedAt = 20 }) {
                assertEquals(WorkEngagement(10, 3), store.readEngagement(setOf(key))[key])
                throw SecurityException("publication rejected")
            }
        }
        assertNull(store.read(key))
        assertEquals(original, metadata.read(first))
        assertEquals(WorkEngagement(10, 3), store.readEngagement(setOf(key))[key])
    }

    @Test fun identicalCurrentCannotOverrideAnotherObservationUntilPublicationSucceeds() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 94)
        val json = """{"id":94,"title":"Original","total_view":10}"""
        assertTrue(metadata.insert(record("94_p0.png", key.id, json).apply { metadataFetchedAt = 10 }))
        store.putSnapshot(
            key,
            json,
            setOf("other"),
            engagement = EngagementObservation(WorkEngagement(20, null), recordedAt = 20, fetchedAt = 20)
        )
        val next = record("94_p1.png", key.id, json).apply { metadataFetchedAt = 30 }
        assertThrows(SecurityException::class.java) {
            metadata.publish(next) { throw SecurityException("publication rejected") }
        }
        assertEquals(20, store.readEngagement(setOf(key))[key]?.views)
        assertTrue(metadata.publish(next) {})
        assertEquals(WorkMetadataStore.CURRENT, dao.getDownloadByFileName("94_p1.png").metadataRevision)
        assertEquals(10, store.readEngagement(setOf(key))[key]?.views)
    }

    @Test fun identicalPublishedPagesShareCurrentAndKeepTheNewestObservation() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 88)
        val json = """{"id":88,"title":"Same"}"""
        assertTrue(metadata.insert(record("88_p0.png", key.id, json).apply { downloadTime = 10 }))
        assertTrue(metadata.publish(record("88_p1.png", key.id, json).apply { downloadTime = 30 }) {})
        assertEquals(WorkMetadataStore.CURRENT, dao.getDownloadByFileName("88_p0.png").metadataRevision)
        assertEquals(WorkMetadataStore.CURRENT, dao.getDownloadByFileName("88_p1.png").metadataRevision)
        assertEquals(1, store.pins("downloads", null, 8).size)
        val reopened = WorkMetadataStore(RuntimeEnvironment.getApplication())
        reopened.putCurrent(key, """{"id":88,"title":"Late"}""", 1, 20, "downloads")
        assertEquals(json, reopened.read(key))
    }

    @Test fun concurrentPublicationsOfTwoEditionsNeverReplaceEachOther() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val rows = (0 until 8).map { index ->
            record("91_p$index.png", 91, """{"id":91,"title":"Edition ${index % 2}"}""")
        }
        val expected = rows.map { it.illustGson }
        try {
            val results = rows.map { row ->
                pool.submit(
                    Callable {
                        check(start.await(10, SECONDS))
                        metadata.publish(row) {}
                    }
                )
            }
            start.countDown()
            assertTrue(results.all { it.get(15, SECONDS) })
            val saved = rows.map { dao.getDownloadByFileName(it.fileName) }
            assertEquals(expected, saved.map { metadata.read(it) })
            assertEquals(2, saved.map { it.metadataRevision }.distinct().size)
            assertTrue(saved.none { it.metadataRevision == WorkMetadataStore.CURRENT })
            assertEquals(2, store.pins("downloads", null, 8).size)
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun failedPublicationLeavesPreviousPagesIntactAndRetryReusesOneFixedRevision() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 89)
        val original = """{"id":89,"title":"Original","total_view":10,"total_bookmarks":2}"""
        val revised = """{"id":89,"title":"Revised","total_view":30,"total_bookmarks":9,"meta_single_page":{"original_image_url":"new.png"}}"""
        assertTrue(metadata.insert(record("89_p0.png", key.id, original)))
        val old = dao.getDownloadByFileName("89_p0.png")
        val page = record("89_p1.png", key.id, revised).apply {
            this.page = 1
            downloadTime = 90
        }
        var failedRevision = ""
        assertThrows(SecurityException::class.java) {
            metadata.publish(page, "attempt") {
                failedRevision = store.pendingDownloads(null, 8).single().revision
                assertNotEquals(WorkMetadataStore.CURRENT, failedRevision)
                assertEquals(original, metadata.read(old))
                throw SecurityException("publication rejected")
            }
        }
        assertNull(dao.getDownloadByFileName(page.fileName))
        assertTrue(store.pendingDownloads(null, 8).isEmpty())
        assertEquals(original, metadata.read(old))
        assertEquals(0, dao.countDoneCards(Params.NOVEL_KEY, "Revised"))
        assertEquals(WorkEngagement(10, 2), store.readEngagement(setOf(key))[key])

        metadata.reconcilePins()
        val afterCooldown = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000
        assertEquals(1, store.reclaimCooled(afterCooldown).deleted)
        assertNull(store.read(key, failedRevision))
        assertTrue(metadata.publish(page, "retry") {})
        assertEquals(WorkEngagement(30, 9), store.readEngagement(setOf(key))[key])
        assertTrue(metadata.publish(record("89_p2.png", key.id, revised).apply { this.page = 2 }) {})
        val saved = dao.getDownloadByFileName(page.fileName)
        assertEquals(failedRevision, saved.metadataRevision)
        assertEquals(saved.metadataRevision, dao.getDownloadByFileName("89_p2.png").metadataRevision)
        assertEquals(revised, metadata.read(saved))
        assertEquals(original, metadata.read(old))
    }

    @Test fun failedPublicationDoesNotRollBackAnOverlappingCurrentWrite() {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 90)
        val original = """{"id":90,"title":"Original"}"""
        val failed = """{"id":90,"title":"Failed"}"""
        val committed = """{"id":90,"title":"Committed"}"""
        assertTrue(metadata.insert(record("90_p0.png", key.id, original)))
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val publishing = pool.submit(
                Callable {
                    assertThrows(SecurityException::class.java) {
                        metadata.publish(record("90_p1.png", key.id, failed).apply { downloadTime = 93 }) {
                            entered.countDown()
                            check(release.await(10, SECONDS))
                            throw SecurityException("publication rejected")
                        }
                    }
                }
            )
            assertTrue(entered.await(10, SECONDS))
            assertEquals(original, store.read(key))
            assertTrue(metadata.insert(record("90_p2.png", key.id, committed).apply { downloadTime = 92 }))
            release.countDown()
            publishing.get(10, SECONDS)
            assertEquals(committed, store.read(key))
            assertEquals(committed, metadata.read(dao.getDownloadByFileName("90_p2.png")))
            assertNull(dao.getDownloadByFileName("90_p1.png"))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun distinctDownloadsCanWaitForFilePublicationAtTheSameTime() {
        val count = 12
        val entered = CountDownLatch(count)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(count)
        try {
            val downloads = (1L..count).map { id ->
                pool.submit(
                    Callable {
                        metadata.publish(record("$id.png", id, """{"id":$id,"title":"Work $id"}""")) {
                            entered.countDown()
                            check(release.await(15, SECONDS))
                        }
                    }
                )
            }
            assertTrue(entered.await(15, SECONDS))
            assertEquals(count, store.pendingDownloads(null, count).size)
            assertNull(dao.getDownloadByFileName("1.png"))
            release.countDown()
            assertTrue(downloads.all { it.get(15, SECONDS) })
            assertEquals("""{"id":12,"title":"Work 12"}""", metadata.read(dao.getDownloadByFileName("12.png")))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun coldReplayRestoresPublishedWorkAndPreservesNewerOrRenamedRows() {
        val context = RuntimeEnvironment.getApplication()
        val published = Uri.parse("content://download-test/published")
        val missing = Uri.parse("content://download-test/missing")
        val resolver = shadowOf(context.contentResolver)
        resolver.registerInputStreamSupplier(published) { "published bytes".byteInputStream() }
        resolver.registerInputStreamSupplier(missing) { throw FileNotFoundException() }
        val path = published.toString()
        val expected = """{"id":81,"title":"Recoverable"}"""
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 81)
        dao.insertDownloading(
            DownloadingEntity().apply {
                fileName = "81.png"
                uuid = "finished-task"
            }
        )
        dao.insertDownloading(
            DownloadingEntity().apply {
                fileName = "old.png"
                uuid = "new-task"
            }
        )
        store.putDownload(
            WorkMetadataStore.PendingDownload(key, "first", "81.png", path, 0, 81, "Recoverable", "finished-task"),
            expected,
            1,
            "downloads"
        )
        store.putDownload(
            WorkMetadataStore.PendingDownload(key, "old", "old.png", path, 1, 82, "Recoverable", "old-task"),
            expected,
            1,
            "downloads"
        )
        store.putDownload(
            WorkMetadataStore.PendingDownload(key, "moved", "before-rename.png", path, 2, 84, "Recoverable"),
            expected,
            1,
            "downloads"
        )
        store.putDownload(
            WorkMetadataStore.PendingDownload(
                key,
                "missing",
                "missing.png",
                missing.toString(),
                3,
                85,
                "Recoverable",
            ),
            expected,
            1,
            "downloads"
        )

        val newer = """{"id":81,"title":"Newer local record"}"""
        dao.insertDownload(
            record("old.png", 81, newer).apply {
                page = 1
                downloadTime = 83
            }
        )
        dao.insertDownload(
            record("after-rename.png", 81, newer).apply {
                page = 2
                downloadTime = 84
            }
        )
        metadata.reconcilePins()
        assertEquals(0, store.reclaimCooled(System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000).deleted)

        val reopenedStore = WorkMetadataStore(context)
        val recovered = DownloadMetadata(reopenedStore, dao)
        assertEquals(1, recovered.recoverPendingDownloads(context))
        dao.getDownloadingBatch(0, dao.downloadingHighWaterMark, 16).use { cursor ->
            assertEquals(1, cursor.count)
        }
        assertEquals(expected, recovered.read(dao.getDownloadByFileName("81.png")))
        assertEquals(newer, recovered.read(dao.getDownloadByFileName("old.png")))
        assertNull(dao.getDownloadByFileName("before-rename.png"))
        assertNull(dao.getDownloadByFileName("missing.png"))
        assertTrue(reopenedStore.pendingDownloads(null, 16).isEmpty())
        assertEquals(0, recovered.recoverPendingDownloads(context))
    }

    @Test fun repeatedPreparationKeepsIndependentReceiptsAndFreshObservationTimes() {
        val context = RuntimeEnvironment.getApplication()
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 87)
        val json = """{"id":87,"title":"Multipage","total_view":10}"""
        val earlier = """{"id":87,"title":"Earlier","total_view":10}"""
        assertTrue(metadata.insert(record("87_p0.png", key.id, earlier).apply { metadataFetchedAt = 50 }))
        store.putSnapshot(
            key,
            json,
            setOf("other"),
            engagement = EngagementObservation(WorkEngagement(20, null), recordedAt = 100, fetchedAt = 75)
        )

        val room = db.openHelper.writableDatabase
        room.execSQL(
            """
            CREATE TRIGGER fail_page_projection BEFORE INSERT ON illust_download_table
            BEGIN SELECT RAISE(ABORT, 'interrupt page projection'); END
            """.trimIndent()
        )
        for ((index, fetchedAt) in listOf(60L, 90L).withIndex()) {
            val page = index + 1
            val name = "87_p$page.png"
            val task = "task-$page"
            val uri = Uri.parse("content://download-test/$name")
            shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { "published page".byteInputStream() }
            dao.insertDownloading(
                DownloadingEntity().apply {
                    fileName = name
                    uuid = task
                }
            )
            val row = record(name, key.id, String(json.toCharArray())).apply {
                filePath = uri.toString()
                this.page = page
                downloadTime = 100L + page
                metadataFetchedAt = fetchedAt
            }
            assertFalse(metadata.publish(row, task) {})
            assertEquals(if (page == 1) 20 else 10, metadata.engagementFor(setOf(key.id))[key.id]?.views)
        }
        val receipts = store.pendingDownloads(null, 8)
        assertEquals(listOf("87_p1.png", "87_p2.png"), receipts.map { it.fileName })
        assertEquals(listOf("task-1", "task-2"), receipts.map { it.taskId })
        assertEquals(2, receipts.map { it.token }.toSet().size)

        assertEquals(1, receipts.map { it.revision }.distinct().size)
        assertNotEquals(WorkMetadataStore.CURRENT, receipts.first().revision)
        // A newer observation must not change the metadata recovered for either published page.
        val updated = """{"id":87,"title":"Later edit"}"""
        store.putCurrent(key, updated, 1, 103, "downloads")
        metadata.reconcilePins()
        room.execSQL("DROP TRIGGER fail_page_projection")
        val reopenedStore = WorkMetadataStore(context)
        val recovered = DownloadMetadata(reopenedStore, dao)
        assertEquals(2, recovered.recoverPendingDownloads(context))
        assertEquals(updated, recovered.read(dao.getDownloadByFileName("87_p0.png")))
        for (receipt in receipts) {
            val row = dao.getDownloadByFileName(receipt.fileName)
            assertEquals(receipt.page, row.page)
            assertEquals(receipt.filePath, row.filePath)
            assertEquals(receipt.downloadTime, row.downloadTime)
            assertEquals(json, recovered.read(row))
        }
        dao.getDownloadingBatch(0, dao.downloadingHighWaterMark, 8).use { assertEquals(0, it.count) }
        assertTrue(reopenedStore.pendingDownloads(null, 8).isEmpty())
    }

    @Test fun coldReplayRestoresThePinnedHistoryRevisionWithoutCreatingACurrentPayload() {
        val context = RuntimeEnvironment.getApplication()
        val published = Uri.parse("content://download-test/shared")
        shadowOf(context.contentResolver).registerInputStreamSupplier(published) { "published bytes".byteInputStream() }
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 84)
        val full = """{"id":84,"title":"Shared","caption":"History details"}"""
        val slim = """{"id":84,"title":"Shared"}"""
        val history = store.putSnapshot(key, full, "history:row:11:illust")
        val receipt = WorkMetadataStore.PendingDownload(
            key,
            "history-receipt",
            "84.png",
            published.toString(),
            0,
            84,
            "Shared",
            revision = history.revision,
        )
        assertEquals(receipt, store.putDownload(receipt, slim, 1, "downloads"))

        val reopened = WorkMetadataStore(context)
        val recovered = DownloadMetadata(reopened, dao)
        recovered.reconcilePins()
        assertEquals(setOf(WorkMetadataStore.Reference(key, history.revision)), reopened.pendingDownloadReferences(listOf(84L)))
        assertEquals(1, recovered.recoverPendingDownloads(context))
        assertEquals(history.revision, dao.getDownloadByFileName("84.png").metadataRevision)
        assertEquals(full, recovered.read(dao.getDownloadByFileName("84.png")))
        assertNull(reopened.read(key))
        assertTrue(reopened.pendingDownloads(null, 8).isEmpty())
    }

    @Test fun cardReadProjectsSharedFieldsWithoutDiscardingFullMetadata() {
        val json = """{"id":85,"title":"Animation","type":"ugoira","user":{"id":9,"name":"Artist"},"image_urls":{"square_medium":"square","medium":"medium"},"meta_pages":[{"image_urls":{"original":"original"}}]}"""
        val novel = """{"id":86,"title":"Story","image_urls":{"large":"cover"},"caption":"Body"}"""
        metadata.insert(record("85.png", 85, json))
        metadata.insert(record(Params.NOVEL_KEY + "86", 86, novel))
        val rows = listOf(dao.getDownloadByFileName("85.png"), dao.getDownloadByFileName(Params.NOVEL_KEY + "86"))
        val cards = metadata.readCardPage(rows)

        assertEquals(DownloadCardMetadata("Animation", "Artist", 9, "square", true), cards["85.png"])
        assertEquals(DownloadCardMetadata("Story", null, 0, "cover", false), cards[Params.NOVEL_KEY + "86"])
        assertSame(cards["85.png"], metadata.readCardPage(rows)["85.png"])
        assertEquals(json, metadata.read(rows.first()))
    }

    private fun record(name: String, id: Long, json: String?) = DownloadEntity().apply {
        fileName = name
        filePath = "content://media/$name"
        illustId = id
        illustGson = json
        downloadTime = id
    }
}
