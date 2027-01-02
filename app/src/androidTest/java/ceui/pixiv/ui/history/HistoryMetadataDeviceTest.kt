package ceui.pixiv.ui.history

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Settings
import ceui.pixiv.api.model.Illust
import ceui.pixiv.auth.HistoryV2Credentials
import ceui.pixiv.cache.withoutViewerState
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryQueueHead
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.browseHistory
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.safe.auth.TokenStore
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.Gson
import com.google.gson.JsonParser
import dagger.Lazy
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryMetadataDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext

    @Test fun readsUpgradedInlineHistoryThroughTheInstalledApp() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("historyMetadataLive") == "true")
        val db = AppDatabase.getAppDatabase(app)
        val local = db.localHistoryDao()
        val history = browseHistory(app)
        var checked = 0
        for (uid in local.allUids()) {
            if (uid == 0L) continue
            val inline = local.localBackupPage(uid, null, null, null, 25)
                .filter { it.metadataRevision == null && it.payload.isNotBlank() }
            val page = history.page(uid, BrowseHistory.TYPES, null, null, 100).associateBy { it.target }
            for (original in inline) {
                val loaded = page[original.target] ?: continue
                assertEquals(original.payload, loaded.payload)
                checked++
            }
        }
        assertTrue("Expected existing signed-in history samples", checked > 0)
        instrumentation.sendStatus(2, Bundle().apply { putInt("verifiedInlineHistoryRows", checked) })
    }

    @Test fun upgradedInlineArtworkRemainsAvailableForOfflineDetails() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("historyMetadataLive") == "true")
        val dao = AppDatabase.getAppDatabase(app).localHistoryDao()
        val metadata = LocalHistoryMetadata.from(app)
        val gson = Gson()
        var checked = 0
        for (uid in dao.allUids().filter { it > 0 }) {
            val rows = dao.recentViewedArt(uid, 200, 0).distinctBy(HistoryRecord::targetId)
            for (original in rows) {
                if (dao.artworkSnapshotRevisions(uid, original.targetId, false).isNotEmpty()) continue
                val artwork = runCatching { gson.fromJson(original.payload, Illust::class.java) }.getOrNull()
                    ?.takeIf { it.id == original.targetId } ?: continue
                assertEquals(
                    artwork.withoutViewerState().copy(is_muted = null),
                    metadata.artworkSnapshot(dao, uid, original.targetId, false)
                )
                checked++
            }
        }
        assertTrue("Expected upgraded artwork with inline snapshots", checked > 0)
        instrumentation.sendStatus(2, Bundle().apply { putInt("verifiedOfflineArtworkSnapshots", checked) })
    }

    @Test fun switchingAndClearingOneAccountPreservesOtherOwners() = runBlocking<Unit> {
        val namespace = "history-replay-${UUID.randomUUID()}"
        val dbName = "$namespace-main.db"
        val valueName = "$namespace-${WorkMetadataStore.DATABASE_NAME}"
        var valueConnection: SQLiteDatabase? = null
        val isolatedContext = object : ContextWrapper(app) {
            override fun getDatabasePath(name: String): File = app.getDatabasePath(valueName)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                app.openOrCreateDatabase(valueName, mode, factory).also { valueConnection = it }

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?,
            ) = app.openOrCreateDatabase(valueName, mode, factory, errorHandler).also { valueConnection = it }
        }
        val db = Room.databaseBuilder(app, AppDatabase::class.java, dbName).build()
        val store = WorkMetadataStore(isolatedContext)
        val metadata = LocalHistoryMetadata(store)
        val downloads = DownloadMetadata(store, db.downloadDao())
        val ownerA = 71L
        val ownerB = 72L
        val account = MutableStateFlow(ownerA)
        val settings = Settings().apply {
            isSaveViewHistory = true
            isCloudHistoryConsentShown = true
        }
        val prefs = SettingsProvider { settings }
        val database = Lazy { db }
        val tokens = TokenStore(namespace)
        lateinit var sync: HistorySync
        val history = BrowseHistory(database, prefs, Lazy { sync }, { account.value }, account, metadata)
        val origin = HistoryV2Origin(api = { error("Isolated replay must never make an API request") }, capability = { false })
        val credentials = HistoryV2Credentials(history, origin) { tokens }
        fun authorize() {
            val owner = history.viewer.value
            val now = System.currentTimeMillis()
            assertTrue(
                credentials.accept(
                    owner,
                    HistoryV2Token(
                        scope = "history:sync", uid = owner.uid, generation = 1L, tokenType = "Bearer",
                        sessionId = "test-${owner.uid}", accessToken = "ps_history_at_fixture",
                        refreshToken = "ps_history_rt_fixture", accessExpiresAt = now + 60_000,
                        refreshExpiresAt = now + 120_000,
                    ),
                    "isolated-test-device"
                )
            )
        }
        authorize()
        sync = HistorySync(
            database,
            history,
            prefs,
            HistoryV2Transport(credentials, origin),
            Lazy { error("Isolated replay must never enroll a device") }
        )

        try {
            val work = Illust(id = 890_123_042, type = "illust", title = "Shared work fixture")
            val shared = Gson().toJson(work)
            val legacy = HistoryRecord(ownerB, "illust", work.id + 1, 1, "Old inline fixture", """{"id":890123043,"title":"Old inline fixture"}""")
            val local = db.localHistoryDao()
            val cloud = db.cloudHistoryDao()
            val downloadedFile = DownloadEntity().apply {
                fileName = "fixture_p0.png"
                filePath = "/fixture/fixture_p0.png"
                illustId = work.id
                illustGson = shared
            }
            db.downloadDao().insertDownload(downloadedFile)
            assertTrue(downloads.migrate(db.downloadDao().getDownloadByFileName(downloadedFile.fileName)) != null)
            val download = db.downloadDao().getDownloadByFileName(downloadedFile.fileName)
            val revision = checkNotNull(download.metadataRevision)
            assertTrue(local.record(legacy, null))
            cloud.seedMutationBaseline(ownerA, "generation-a", "base-a", 1)
            cloud.seedMutationBaseline(ownerB, "generation-b", "base-b", 1)

            settings.isCloudHistorySync = true
            val firstSession = history.viewer.value
            history.recordIllust(work.copy(is_bookmarked = true))
            await { local.metadataRevision(ownerA, "illust", work.id) == revision }
            assertEquals("", local.localBackupPage(ownerA, null, null, null, 10).single().payload)

            settings.isCloudHistorySync = false
            account.value = ownerB
            await { history.viewer.value.uid == ownerB }
            assertNotEquals(firstSession, history.viewer.value)
            authorize()
            settings.isCloudHistorySync = true
            history.recordIllust(work.copy(is_bookmarked = false))
            await { local.metadataRevision(ownerB, "illust", work.id) == revision }
            val bBefore = history.page(ownerB, listOf("illust"), null, null, 10)
            assertEquals(legacy.payload, bBefore.single { it.targetId == legacy.targetId }.payload)
            assertFalse(JsonParser.parseString(bBefore.single { it.targetId == work.id }.payload).asJsonObject["is_bookmarked"].asBoolean)
            val pendingB = (cloud.inspectNextOperation(ownerB, 0) as HistoryQueueHead.NeedsPrecheck).operation
            val pendingA = (cloud.inspectNextOperation(ownerA, 0) as HistoryQueueHead.NeedsPrecheck).operation
            assertFalse(JsonParser.parseString(metadata.operationPayload(pendingB)).asJsonObject["is_bookmarked"].asBoolean)
            assertTrue(JsonParser.parseString(metadata.operationPayload(pendingA)).asJsonObject["is_bookmarked"].asBoolean)

            settings.isCloudHistorySync = false
            account.value = ownerA
            await { history.viewer.value.uid == ownerA }
            assertNotEquals(firstSession, history.viewer.value)
            assertTrue(credentials.hasCredentials(history.viewer.value))
            settings.isCloudHistorySync = true
            history.clear(ownerA)
            metadata.reconcilePins(db)
            assertEquals(0, store.reclaimCooled(System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1000).deleted)

            assertTrue(history.page(ownerA, listOf("illust"), null, null, 10).isEmpty())
            assertEquals(bBefore, history.page(ownerB, listOf("illust"), null, null, 10))
            val survivingDownload = db.downloadDao().getDownloadByFileName(downloadedFile.fileName)
            assertEquals(shared, downloads.read(survivingDownload))
            assertEquals(revision, survivingDownload.metadataRevision)
            assertEquals(pendingA, (cloud.inspectNextOperation(ownerA, 0) as HistoryQueueHead.NeedsPrecheck).operation)
            assertEquals(pendingB, (cloud.inspectNextOperation(ownerB, 0) as HistoryQueueHead.NeedsPrecheck).operation)
            val pins = store.pins("", null, 16)
            assertEquals(4, pins.size)
            assertEquals(1, pins.map { it.reference }.distinct().size)
            assertEquals(
                2,
                db.openHelper.readableDatabase.query(
                    "SELECT COUNT(*) FROM browse_history_operation WHERE viewer_uid = 71",
                ).use {
                    check(it.moveToFirst())
                    it.getInt(0)
                }
            )
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString("isolatedHistoryResult", "A/B/A switch, A cleared, B preserved, download and both pending visits verified")
                }
            )
        } finally {
            settings.isCloudHistorySync = false
            account.value = 0
            await { history.viewer.value.uid == 0L }
            tokens.forAccount(ownerA).clear()
            tokens.forAccount(ownerB).clear()
            db.close()
            valueConnection?.close()
            app.deleteDatabase(valueName)
            app.deleteDatabase(dbName)
        }
    }

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(7_000) {
            while (!condition()) delay(15)
        }
    }
}
