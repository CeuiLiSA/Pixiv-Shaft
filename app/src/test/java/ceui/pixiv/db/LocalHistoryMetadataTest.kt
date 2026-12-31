package ceui.pixiv.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.database.IllustHistoryEntity
import ceui.lisa.utils.Params
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.ui.history.BrowseHistoryBackup
import ceui.pixiv.ui.history.operationForUpload
import ceui.pixiv.ui.history.workMetaForUpload
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.JsonParser
import dagger.Lazy
import java.io.File
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class LocalHistoryMetadataTest {
    private lateinit var db: AppDatabase
    private lateinit var store: WorkMetadataStore
    private lateinit var metadata: LocalHistoryMetadata
    private val local get() = db.localHistoryDao()
    private val cloud get() = db.cloudHistoryDao()
    private val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 42)
    private val publicJson = """{"id":42,"title":"Work","user":{"id":7,"name":"Author"}}"""
    private val firstJson =
        """{"id":42,"title":"Work","user":{"id":7,"name":"Author","is_followed":true},"is_bookmarked":true}"""
    private val secondJson =
        """{"id":42,"title":"Work","user":{"id":7,"name":"Author","is_followed":false},"is_bookmarked":false}"""

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        store = WorkMetadataStore(app)
        metadata = LocalHistoryMetadata(store)
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun offlineArtworkUsesOnlyAnActiveViewersReferencedSnapshot() = runBlocking {
        var uid = 11L
        val history = BrowseHistory(
            Lazy { db },
            { null },
            Lazy { error("Unexpected cloud sync") },
            { uid },
            emptyFlow(),
            metadata
        )
        val owner = history.viewer.value
        store.putSnapshot(key, publicJson.replace("Work", "Download only"), "downloads")
        assertTrue(metadata.record(db, row(22, firstJson.replace("Work", "Other account")), null))
        assertTrue(metadata.record(db, row(0, firstJson.replace("Work", "Device history")), null))
        assertTrue(metadata.record(db, row(11, firstJson.replace("Work", "Novel")).copy(targetType = "novel"), null))
        assertNull(history.offlineArtwork(owner, 42))

        val manga = row(11, firstJson.replace("Work", "Account manga")).copy(targetType = "manga", viewedAt = 2)
        assertTrue(metadata.record(db, manga, null))
        val artwork = requireNotNull(history.offlineArtwork(owner, 42))
        assertEquals("Account manga", artwork.title)
        assertNull(artwork.is_bookmarked)
        assertNull(artwork.user?.is_followed)
        uid = 22L
        assertNull(history.offlineArtwork(owner, 42))
        assertEquals("Other account", metadata.artworkSnapshot(local, 22L, 42L, false)?.title)
    }

    @Test fun offlineArtworkFallsBackToTheSameAccountsInlineSnapshot() = runBlocking {
        val history = BrowseHistory(
            Lazy { db },
            { null },
            Lazy { error("Unexpected cloud sync") },
            { 11L },
            emptyFlow(),
            metadata
        )
        val owner = history.viewer.value
        val inline = row(
            11,
            firstJson.replace("\"is_bookmarked\"", "\"is_muted\":true,\"is_bookmarked\"")
                .replace("Work", "Inline")
        ).copy(viewedAt = 10)
        val manga = row(11, firstJson.replace("Work", "Shared")).copy(targetType = "manga")
        assertTrue(local.record(row(22, firstJson.replace("Work", "Other account")), null))
        assertTrue(local.record(inline, null))
        assertTrue(metadata.record(db, manga, null))
        assertEquals("Shared", history.offlineArtwork(owner, 42)?.title)

        val existing = requireNotNull(local.metadataRevision(11, "manga", 42))
        assertTrue(local.record(manga.copy(viewedAt = 20, payload = "", metadataRevision = "missing-$existing"), null))
        val offline = requireNotNull(history.offlineArtwork(owner, 42))
        assertEquals("Inline", offline.title)
        assertNull(offline.is_bookmarked)
        assertNull(offline.is_muted)
        assertNull(offline.user?.is_followed)
        assertEquals(inline, page(11).single())

        assertTrue(local.record(inline.copy(viewedAt = 11, payload = firstJson.replace("42", "99")), null))
        assertNull(history.offlineArtwork(owner, 42))
    }

    @Test fun offlineArtworkFallsBackToVisibleInlineCloudDetails() {
        assertTrue(cloud.applyChanges(11, "cloud-generation", null, "cursor", 2, "base", true, emptyList()))
        assertTrue(
            cloud.applyWindow(
                11, "cloud-generation", "illust", listOf("illust"), null, null, null, 2,
                true, listOf(HistoryCloudSummary("illust", 42, 5, title = "Work", rowVersion = 2)), 1,
            )
        )
        assertEquals(
            1,
            cloud.applyDetails(
                11,
                "cloud-generation",
                2,
                listOf(HistoryCloudDetail("illust", 42, 5, 2, secondJson)),
            )
        )

        assertNull(metadata.artworkSnapshot(local, 11, 42, false))
        assertNull(metadata.artworkSnapshot(local, 22, 42, true))
        val offline = requireNotNull(metadata.artworkSnapshot(local, 11, 42, true))
        assertEquals("Work", offline.title)
        assertNull(offline.is_bookmarked)
        assertNull(local.cloudMetadataRevision(11, "illust", 42))
    }

    @Test fun deviceArtworkHistoryMergesLegacyRowsWithoutPublishingThem() {
        val recent = row(0, firstJson)
        assertTrue(metadata.record(db, recent, null))
        assertTrue(metadata.record(db, row(11, secondJson), null))
        assertEquals(listOf(42L), local.viewedArtIds(0))
        assertEquals(listOf(42L), metadata.restore(local.recentViewedArt(0, 10, 0)).map(HistoryRecord::targetId))
        assertEquals(listOf(42L), local.devicePage(0, listOf("illust"), null, null, null, null, 10).map(HistoryRecord::targetId))

        db.downloadDao().insertHistories(
            listOf(42L, 43L).map { id ->
                IllustHistoryEntity().apply {
                    illustID = id
                    illustJson = """{"id":$id,"title":"Legacy"}"""
                    time = 100L
                    type = 0
                }
            }
        )
        val rows = metadata.restore(local.devicePage(0, listOf("illust"), null, null, null, null, 10))
        assertEquals(listOf(43L, 42L), rows.map(HistoryRecord::targetId))
        assertJson(firstJson, rows.last().payload)
        assertEquals(2, db.downloadDao().viewHistoryCount)
        assertEquals(1, local.countByUid(0))
        assertNull(metadata.artworkSnapshot(local, 0, 43, false))
    }

    @Test fun downloadAccountsAndPendingVisitKeepIndependentPinsUntilCooled() {
        val downloads = DownloadMetadata(store, db.downloadDao())
        val file = DownloadEntity().apply {
            fileName = "42_p0.png"
            filePath = "/42_p0.png"
            illustId = 42
            illustGson = publicJson
        }
        db.downloadDao().insertDownload(file)
        assertNotNull(downloads.migrate(db.downloadDao().getDownloadByFileName(file.fileName)))
        val download = db.downloadDao().getDownloadByFileName(file.fileName)
        val revision = requireNotNull(download.metadataRevision)
        cloud.seedMutationBaseline(11, "cloud-generation", "base", 1)
        assertTrue(metadata.record(db, row(11, firstJson), operation(11, firstJson)))
        assertTrue(metadata.record(db, row(22, secondJson), null))
        assertEquals(revision, local.metadataRevision(11, "illust", 42))
        assertEquals(revision, local.metadataRevision(22, "illust", 42))
        assertEquals(publicJson, store.read(key, revision))
        assertEquals("", page(11).single().payload)
        assertJson(firstJson, metadata.restore(page(11)).single().payload)
        assertJson(secondJson, metadata.restore(page(22)).single().payload)

        local.clear(11)
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled(afterCooldown()).deleted)
        assertJson(secondJson, metadata.restore(page(22)).single().payload)
        assertEquals(publicJson, downloads.read(download))

        downloads.clearAll()
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled(afterCooldown()).deleted)
        assertJson(secondJson, metadata.restore(page(22)).single().payload)

        local.clear(22)
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled(afterCooldown()).deleted)
        val pending = (cloud.inspectNextOperation(11, 0) as HistoryQueueHead.NeedsPrecheck).operation
        assertJson(firstJson, checkNotNull(metadata.operationPayload(pending)))
        assertFalse(pending.payload.orEmpty().contains("title"))
        assertTrue(cloud.discardOperation(11, pending.operationId, pending.orderId) > 0)

        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled().deleted)
        assertEquals(publicJson, store.read(key, revision))
        assertEquals(1, store.reclaimCooled(afterCooldown()).deleted)
        assertNull(store.read(key, revision))
    }

    @Test fun missingQueuedSnapshotIsIsolatedAndDoesNotBlockDeletionOrInlineVisits() {
        cloud.seedMutationBaseline(11, "generation", "base", 1)
        local.enqueue(operation(11, "{}").copy(metadataRevision = "missing"))
        local.enqueue(HistoryOperation("delete", 11, "viewer", 2, "delete_one", "illust", 42))
        local.enqueue(operation(11, secondJson).copy(operationId = "inline"))

        val missing = (cloud.inspectNextOperation(11, 0) as HistoryQueueHead.NeedsPrecheck).operation
        assertNull(cloud.operationForUpload(missing, metadata))
        assertEquals("prepare", missingSnapshotStage(missing.operationId))
        val delete = (cloud.prepareNextOperation(11, 0) as HistoryOperationPreparation.Ready).operation
        assertEquals("delete", delete.operationId)
        assertEquals(delete, cloud.operationForUpload(delete, metadata))
        cloud.discardOperation(11, delete.operationId, delete.orderId)
        val inline = (cloud.inspectNextOperation(11, 0) as HistoryQueueHead.NeedsPrecheck).operation
        assertJson(secondJson, checkNotNull(cloud.operationForUpload(inline, metadata)?.payload))
    }

    @Test fun missingWorkMetaIsIsolatedWithoutDiscardingTheNextTask() {
        cloud.seedMutationBaseline(11, "generation", "base", 1)
        for (id in 42L..43L) {
            val json = publicJson.replace("42", id.toString())
            val op = operation(11, json).copy(operationId = "op-$id", targetId = id)
            local.record(row(11, json).copy(targetId = id), op)
            val ready = cloud.prepareNextOperation(11, 0) as HistoryOperationPreparation.Ready
            assertTrue(
                cloud.finishOperation(
                    11, op.operationId, ready.operation.orderId, ready.generation, id, "base-$id", accepted = true,
                    workMetaPayload = if (id == 42L) "" else json,
                    workMetaRevision = if (id == 42L) "missing" else null,
                )
            )
        }

        val missing = requireNotNull(cloud.nextWorkMeta(11))
        assertNull(cloud.workMetaForUpload(missing, metadata))
        assertEquals("work_meta_prepare", missingSnapshotStage(missing.operationId))
        val next = requireNotNull(cloud.nextWorkMeta(11))
        assertEquals(43L, next.targetId)
        assertEquals(next.payload, cloud.workMetaForUpload(next, metadata))
        assertNull(missingSnapshotStage(next.operationId))
    }

    @Test fun transientDecodeFailureKeepsTheExactMutationAvailableForReplay() {
        cloud.seedMutationBaseline(11, "generation", "base", 1)
        assertTrue(metadata.record(db, row(11, firstJson), operation(11, firstJson)))
        val ready = cloud.prepareNextOperation(11, 0) as HistoryOperationPreparation.Ready
        val app = RuntimeEnvironment.getApplication()
        SQLiteDatabase.openDatabase(
            app.getDatabasePath(WorkMetadataStore.DATABASE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { values ->
            values.execSQL("UPDATE work_metadata SET dictionary_id = 999")
            assertThrows(HistorySnapshotReadException::class.java) {
                cloud.operationForUpload(ready.operation, metadata)
            }
            assertNull(missingSnapshotStage(ready.operation.operationId))
            assertEquals(ready, cloud.prepareNextOperation(11, 0))
            values.execSQL("UPDATE work_metadata SET dictionary_id = 1")
            assertJson(firstJson, checkNotNull(cloud.operationForUpload(ready.operation, metadata)?.payload))
        }
    }

    @Test fun standaloneExportRejectsMissingReferencesButKeepsRealSummaries() {
        val history = BrowseHistory(
            Lazy { db },
            { null },
            Lazy { error("Unexpected cloud sync") },
            { 11L },
            emptyFlow(),
            metadata
        )
        val file = File.createTempFile("history", ".json", RuntimeEnvironment.getApplication().cacheDir)
        try {
            local.record(row(11, "").copy(metadataRevision = "missing"), null)
            assertThrows(IllegalStateException::class.java) { BrowseHistoryBackup.exportToFile(history, 11, file) }
            local.record(row(11, ""), null)
            assertEquals(1, BrowseHistoryBackup.exportToFile(history, 11, file))
            assertEquals(1, JsonParser.parseString(file.readText()).asJsonObject["browseHistory"].asJsonArray.size())
        } finally {
            file.delete()
        }
    }

    private fun missingSnapshotStage(operationId: String): String? =
        db.openHelper.readableDatabase.query(
            "SELECT stage FROM browse_history_dead_letter WHERE viewer_uid = 11 AND operation_id = ? " +
                "AND error = 'missing_local_history_snapshot'",
            arrayOf(operationId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }

    @Test fun acknowledgedVisitPassesItsPinToPendingWorkMetadataAndKeepsLegacyRowsReadable() {
        cloud.seedMutationBaseline(11, "cloud-generation", "base", 1)
        assertTrue(metadata.record(db, row(11, firstJson), operation(11, firstJson)))
        val legacy = row(22, secondJson).copy(targetId = 43, payload = secondJson.replace("42", "43"))
        assertTrue(local.record(legacy, null))
        val ready = cloud.prepareNextOperation(11, 0) as HistoryOperationPreparation.Ready
        val pending = ready.operation
        val revision = requireNotNull(pending.metadataRevision)
        assertJson(firstJson, checkNotNull(metadata.operationPayload(pending)))
        db.runInTransaction {
            assertEquals(revision, metadata.storeWorkMeta(pending, publicJson))
            assertTrue(
                cloud.finishOperation(
                    11, pending.operationId, pending.orderId,
                    ready.generation, 2, "next", accepted = true, workMetaPayload = "", workMetaRevision = revision
                )
            )
        }

        local.clear(11)
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled(afterCooldown()).deleted)
        val task = requireNotNull(cloud.nextWorkMeta(11))
        assertEquals("", task.payload)
        assertEquals(publicJson, metadata.workMetaPayload(task))
        assertEquals(legacy, metadata.restore(page(22)).single())

        assertTrue(cloud.discardWorkMeta(11, task.orderId) > 0)
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled().deleted)
        // A new visit in the cooling window cancels retirement.
        assertTrue(metadata.record(db, row(33, firstJson), null))
        assertEquals(0, store.reclaimCooled(afterCooldown()).deleted)
        assertJson(firstJson, metadata.restore(page(33)).single().payload)
    }

    @Test fun cloudDetailsKeepAccountStateAndDoNotRefetchLocalSharedValues() {
        assertTrue(cloud.applyChanges(11, "cloud-generation", null, "cursor", 2, "base", true, emptyList()))
        assertTrue(
            cloud.applyWindow(
                11, "cloud-generation", "illust", listOf("illust"), null, null, null, 2,
                true, listOf(HistoryCloudSummary("illust", 42, 5, title = "Work", rowVersion = 2)), 1,
            )
        )
        val targets = listOf(HistoryTarget("illust", 42))
        assertEquals(targets, cloud.missingSnapshots(11, targets))
        assertTrue(metadata.record(db, row(11, firstJson), null))
        assertTrue(cloud.missingSnapshots(11, targets).isEmpty())
        assertEquals(
            1,
            metadata.applyCloudDetails(
                db,
                11,
                "cloud-generation",
                2,
                listOf(HistoryCloudDetail("illust", 42, 5, 2, secondJson)),
            )
        )
        val revision = requireNotNull(local.cloudMetadataRevision(11, "illust", 42))
        assertEquals(revision, local.metadataRevision(11, "illust", 42))
        assertJson(firstJson, metadata.restore(page(11)).single().payload)

        local.clear(11)
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled(afterCooldown()).deleted)
        assertEquals(revision, local.cloudMetadataRevision(11, "illust", 42))
        assertEquals(publicJson, store.read(key, revision))
        val cloudRow = page(11).single()
        assertEquals("Work", metadata.artworkSnapshot(local, 11, 42, true)?.title)
        assertNull(metadata.artworkSnapshot(local, 11, 42, false))
        assertNull(metadata.artworkSnapshot(local, 22, 42, true))
        assertEquals(cloudRow.toString(), revision, cloudRow.metadataRevision)
        assertJson(secondJson, metadata.restore(listOf(cloudRow)).single().payload)
        assertTrue(cloud.missingSnapshots(11, targets).isEmpty())
        cloud.eraseCloudAccount(11)
        metadata.reconcilePins(db)
        assertEquals(1, store.reclaimCooled(afterCooldown()).deleted)
    }

    @Test fun rolledBackPublicationLeavesOnlyAnOrphanPinAndOldProjectionFallsBack() {
        val original = row(11, firstJson)
        assertTrue(local.record(original, null))
        val failed = runCatching {
            db.runInTransaction {
                assertTrue(metadata.record(db, original.copy(viewedAt = 2), null))
                error("cancel publication")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals(original, metadata.restore(page(11)).single())
        val revision = store.pins("history:", null, 8).single().reference.revision
        metadata.reconcilePins(db)
        assertEquals(0, store.reclaimCooled().deleted)
        assertEquals(1, store.reclaimCooled(afterCooldown()).deleted)
        assertNull(store.read(key, revision))
    }

    @Test fun historyFirstReusesSnapshotForAnimationAndNovelAndWipeKeepsHistory() {
        val downloads = DownloadMetadata(store, db.downloadDao())
        val animation = """{"id":42,"title":"Motion","type":"ugoira","visible":true,"meta_single_page":{"original_image_url":"https://img.invalid/42.png"},"caption":"Detail","total_view":140}"""
        val novel = """{"id":42,"title":"Story","series":{"id":3,"title":"Series"},"caption":"Synopsis"}"""
        assertTrue(metadata.record(db, row(11, animation).copy(viewedAt = 80), null))
        assertTrue(metadata.record(db, row(11, novel).copy(viewedAt = 80, targetType = "novel"), null))
        val animationRevision = local.metadataRevision(11, "illust", 42)
        val novelRevision = local.metadataRevision(11, "novel", 42)
        assertTrue(downloads.insert(download("42.gif", animation.replace("\"caption\":\"Detail\",", "").replace("140", "100"), 60)))
        assertTrue(downloads.insert(download(Params.NOVEL_KEY + "42", novel.replace(",\"caption\":\"Synopsis\"", ""), 60)))

        assertNotNull(animationRevision)
        assertNotNull(novelRevision)
        assertEquals(animationRevision, db.downloadDao().getDownloadByFileName("42.gif").metadataRevision)
        assertEquals(novelRevision, db.downloadDao().getDownloadByFileName(Params.NOVEL_KEY + "42").metadataRevision)
        assertNull(store.read(key))
        assertEquals(140, downloads.engagementFor(setOf(42L))[42]?.views)
        assertTrue(downloads.storageUsage().sharedAllocatedBytes > 0)

        downloads.clearAll()
        downloads.reclaimRetiredDownloads()
        assertEquals(animation, store.read(key, checkNotNull(animationRevision)))
        assertEquals(novel, store.read(key.copy(kind = WorkMetadataKey.Kind.NOVEL), checkNotNull(novelRevision)))
    }

    @Test fun backfillRepointsCompatiblePagesAndRetiresOnlyTheSlimVersion() {
        val downloads = DownloadMetadata(store, db.downloadDao())
        val slim = """{"id":42,"title":"Work","type":"illust","page_count":2,"total_view":300,"total_bookmarks":90,"meta_single_page":{"original_image_url":"https://img.invalid/p0.png"},"meta_pages":[{"image_urls":{"original":"https://img.invalid/p0.png"}},{"image_urls":{"original":"p1.png"}}]}"""
        val full = slim.replace("\"p1.png\"", "\"https://img.invalid/p1.png\"")
            .replace("\"total_view\":300,\"total_bookmarks\":90,", "\"total_view\":250,\"total_bookmarks\":0,\"caption\":\"Full\",")
        assertTrue(downloads.insert(download("42_p0.png", slim, 100)))
        assertTrue(downloads.insert(download("42_p1.png", slim, 101)))
        assertTrue(local.record(row(11, full).copy(viewedAt = 200), null))
        val candidate = local.localSharingPage(0, 32, Params.NOVEL_KEY).single()
        val snapshot = requireNotNull(metadata.prepareSharingRow(db, candidate, cloud = false))
        assertEquals(2, downloads.shareSnapshot(snapshot))
        assertEquals(0, downloads.shareSnapshot(snapshot))
        assertEquals(snapshot.reference.revision, db.downloadDao().getDownloadByFileName("42_p1.png").metadataRevision)
        assertEquals(full, downloads.read(db.downloadDao().getDownloadByFileName("42_p0.png")))
        assertEquals(250, downloads.engagementFor(setOf(42L))[42]?.views)
        assertEquals(0, downloads.engagementFor(setOf(42L))[42]?.bookmarks)
        assertTrue(downloads.storageUsage().sharedAllocatedBytes > 0)

        downloads.reclaimRetiredDownloads()
        assertNull(store.read(key))
        assertJson(full, metadata.restore(page(11)).single().payload)
    }

    @Test fun backfillKeepsTitleAndAuthorSearchForLegacyRowsWithoutATitle() {
        db.downloadDao().insertDownload(download("42.png", publicJson, 1))
        assertTrue(local.record(row(11, firstJson).copy(title = null), null))
        assertTrue(cloud.applyChanges(22, "gen", null, "cursor", 2, "base", true, emptyList()))
        assertTrue(
            cloud.applyWindow(
                22, "gen", "illust", listOf("illust"), null, null, null, 2,
                true, listOf(HistoryCloudSummary("illust", 42, 5, rowVersion = 2)), 1,
            )
        )
        assertEquals(1, cloud.applyDetails(22, "gen", 2, listOf(HistoryCloudDetail("illust", 42, 5, 2, secondJson))))

        fun checkSearch(uid: Long) {
            for (query in listOf("Work", "Author")) {
                assertEquals(42L, local.accountPage(uid, listOf("illust"), query, null, null, null, 10).single().targetId)
            }
        }
        checkSearch(11)
        checkSearch(22)
        val localRow = local.localSharingPage(0, 32, Params.NOVEL_KEY).single()
        val cloudRow = local.cloudSharingPage(0, 32, Params.NOVEL_KEY).single()
        assertNotNull(metadata.prepareSharingRow(db, localRow, cloud = false))
        assertNotNull(metadata.prepareSharingRow(db, cloudRow, cloud = true))
        checkSearch(11)
        checkSearch(22)
    }

    @Test fun backfillPropagatesSnapshotWriteFailureAndKeepsTheInlineRowForRetry() {
        val app = RuntimeEnvironment.getApplication()
        val original = row(11, firstJson)
        db.downloadDao().insertDownload(download("42.png", publicJson, 1))
        assertTrue(local.record(original, null))
        val candidate = local.localSharingPage(0, 32, Params.NOVEL_KEY).single()
        assertNull(store.read(key))

        SQLiteDatabase.openDatabase(
            app.getDatabasePath(WorkMetadataStore.DATABASE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { values ->
            values.execSQL(
                """CREATE TRIGGER fail_history_pin BEFORE INSERT ON work_metadata_consumer
                    BEGIN SELECT RAISE(ABORT, 'temporary history write failure'); END""",
            )
            assertNull(metadata.prepareSharingRow(db, candidate.copy(record = original.copy(payload = "{}")), cloud = false))
            assertThrows(SQLiteException::class.java) { metadata.prepareSharingRow(db, candidate, cloud = false) }
            assertEquals(original, page(11).single())
            assertTrue(store.pins("history:", null, 8).isEmpty())

            values.execSQL("DROP TRIGGER fail_history_pin")
            val retried = requireNotNull(metadata.prepareSharingRow(db, candidate, cloud = false))
            assertEquals(retried.reference.revision, local.metadataRevision(11, "illust", 42))
            assertJson(original.payload, metadata.restore(page(11)).single().payload)
        }
    }

    @Test fun originalUrlMismatchKeepsDownloadValueAndTrustedCountWinsOverVisitTime() {
        val downloads = DownloadMetadata(store, db.downloadDao())
        val slim = """{"id":42,"title":"Work","type":"illust","total_view":10,"total_bookmarks":7,"meta_single_page":{"original_image_url":"https://img.invalid/full.png"}}"""
        val history = slim.replace("full.png", "different.png").replace("10,", "100,")
        assertTrue(downloads.insert(download("42.png", slim, 400).apply { metadataFetchedAt = 300 }))
        assertTrue(metadata.record(db, row(11, history).copy(viewedAt = 900), null))
        val revision = requireNotNull(local.metadataRevision(11, "illust", 42))
        assertEquals(0, downloads.shareSnapshot(DownloadMetadata.HistorySnapshot(WorkMetadataStore.Reference(key, revision), 900)))
        assertEquals(WorkMetadataStore.CURRENT, db.downloadDao().getDownloadByFileName("42.png").metadataRevision)
        assertEquals(slim, downloads.read(db.downloadDao().getDownloadByFileName("42.png")))
        assertEquals(10, downloads.engagementFor(setOf(42L))[42]?.views)

        val fresh = slim.replace("\"total_view\":10,\"total_bookmarks\":7,", "\"total_view\":8,")
        assertTrue(metadata.record(db, row(11, fresh).copy(viewedAt = 1_000), null, fetchedAt = 500))
        val freshRevision = requireNotNull(local.metadataRevision(11, "illust", 42))
        assertEquals(
            1,
            downloads.shareSnapshot(
                DownloadMetadata.HistorySnapshot(
                    WorkMetadataStore.Reference(key, freshRevision),
                    1_000,
                )
            )
        )
        assertEquals(8, downloads.engagementFor(setOf(42L))[42]?.views)
        assertEquals(7, downloads.engagementFor(setOf(42L))[42]?.bookmarks)
    }

    @Test fun cloudDetailCanShareAfterDownloadAndStaleGenerationDoesNotHydrateCounts() {
        val downloads = DownloadMetadata(store, db.downloadDao())
        val slim = """{"id":42,"title":"Work","total_view":10}"""
        val full = """{"id":42,"title":"Work","total_view":30,"caption":"Detail"}"""
        assertTrue(downloads.insert(download("42.png", slim, 5)))
        assertTrue(cloud.applyChanges(11, "cloud-generation", null, "cursor", 2, "base", true, emptyList()))
        assertTrue(
            cloud.applyWindow(
                11, "cloud-generation", "illust", listOf("illust"), null, null, null, 2, true,
                listOf(HistoryCloudSummary("illust", 42, 20, title = "Work", rowVersion = 2)), 1,
            )
        )
        assertEquals(
            0,
            metadata.applyCloudDetails(
                db,
                11,
                "stale-generation",
                2,
                listOf(HistoryCloudDetail("illust", 42, 200, 2, full.replace("30", "300"))),
            )
        )
        assertEquals(10, downloads.engagementFor(setOf(42L))[42]?.views)
        assertEquals(
            1,
            metadata.applyCloudDetails(
                db,
                11,
                "cloud-generation",
                2,
                listOf(HistoryCloudDetail("illust", 42, 20, 2, full)),
            )
        )
        val candidate = local.cloudSharingPage(0, 32, Params.NOVEL_KEY).single()
        val snapshot = requireNotNull(metadata.prepareSharingRow(db, candidate, cloud = true))
        assertEquals(1, downloads.shareSnapshot(snapshot))
        assertEquals(30, downloads.engagementFor(setOf(42L))[42]?.views)
        assertEquals(snapshot.reference.revision, db.downloadDao().getDownloadByFileName("42.png").metadataRevision)
    }

    @Test fun repairAfterInterruptedSwitchKeepsSourceUntilRoomCommitsTheTarget() {
        val app = RuntimeEnvironment.getApplication()
        val downloads = DownloadMetadata(store, db.downloadDao())
        val slim = """{"id":42,"title":"Work"}"""
        val full = """{"id":42,"title":"Work","caption":"Detail"}"""
        assertTrue(downloads.insert(download("42.png", slim, 5)))
        assertTrue(metadata.record(db, row(11, full).copy(viewedAt = 20), null))
        val revision = requireNotNull(local.metadataRevision(11, "illust", 42))
        val ref = WorkMetadataStore.Reference(key, revision)
        assertTrue(store.retainSharedSnapshot(ref, "downloads", emptyList()))

        val reopened = WorkMetadataStore(app)
        val retry = DownloadMetadata(reopened, db.downloadDao())
        retry.reconcilePins()
        retry.reclaimRetiredDownloads()
        assertEquals(slim, retry.read(db.downloadDao().getDownloadByFileName("42.png")))
        assertEquals(full, reopened.read(key, revision))

        assertTrue(reopened.retainSharedSnapshot(ref, "downloads", emptyList()))
        assertEquals(
            1,
            db.downloadDao().repointDownloadMetadata(
                42,
                Params.NOVEL_KEY,
                false,
                revision,
                mapOf(DownloadMetadata.ShareSource(WorkMetadataStore.CURRENT, null, 5) to "Work")
            )
        )
        val afterCommit = DownloadMetadata(WorkMetadataStore(app), db.downloadDao())
        afterCommit.reconcilePins()
        afterCommit.reclaimRetiredDownloads()
        assertEquals(full, afterCommit.read(db.downloadDao().getDownloadByFileName("42.png")))
        assertNull(WorkMetadataStore(app).read(key))
    }

    private fun download(filename: String, payload: String, time: Long) = DownloadEntity().apply {
        fileName = filename
        filePath = "file:///$filename"
        illustId = 42
        illustGson = payload
        downloadTime = time
    }

    private fun row(uid: Long, json: String) = HistoryRecord(uid, "illust", 42, 1, "Work", json)

    private fun operation(uid: Long, json: String) =
        HistoryOperation("visit-$uid", uid, "viewer", 1, "upsert", "illust", 42, 1, json)

    private fun page(uid: Long) = local.accountPage(uid, listOf("illust"), null, null, null, null, 10)

    private fun afterCooldown() = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000

    private fun assertJson(expected: String, actual: String) {
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(actual))
    }
}
