package ceui.pixiv.ui.history

import android.app.Application
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.IllustHistoryEntity
import ceui.lisa.utils.BackupUtils
import ceui.lisa.utils.Settings
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.MERGED_HISTORY_KEY_TIMES
import ceui.pixiv.session.SessionManager
import ceui.pixiv.testing.HistoryBackupTestApplication
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HistoryBackupTestApplication::class)
class BrowseHistoryBackupV2Test {

    private lateinit var db: AppDatabase
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Shaft.sGson = Gson()
        Shaft.sPreferences = app.getSharedPreferences("backup-v2-test", 0)
        Shaft.sPreferences.edit().clear().commit()
        Shaft.sSettings = Settings()
        setSessionUid(100L)
    }

    @After
    fun tearDown() {
        setSessionUid(0L)
        AppDatabase.destroyInstance()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", null)
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", null)
        db.close()
    }

    private fun setSessionUid(uid: Long) {
        val liveData = ReflectionHelpers.getField<MutableLiveData<AccountResponse>>(SessionManager, "_loggedInAccount")
        liveData.value = if (uid == 0L) AccountResponse() else AccountResponse(user = User(id = uid))
    }

    private fun workRecord(uid: Long, id: Long, viewedAt: Long, title: String = "work-$id") = HistoryRecord(
        viewerUid = uid,
        targetType = "illust",
        targetId = id,
        viewedAt = viewedAt,
        title = title,
        payload = """{"id":$id,"title":"$title","type":"illust"}""",
    )

    private fun legacyEntity(id: Long, time: Long) = IllustHistoryEntity().apply {
        illustID = id
        illustJson = """{"id":$id,"title":"legacy-$id","type":"illust"}"""
        type = 0
        this.time = time
    }

    @Test
    fun `legacy global mode exports only illust_table and not browse_history`() {
        db.downloadDao().insert(legacyEntity(1L, 1000L))
        db.localHistoryDao().record(workRecord(100L, 2L, 2000L), null)

        val file = File.createTempFile("backup-legacy", ".json")
        try {
            BackupUtils.writeBackupToFile(app, BackupHistoryMode.LEGACY_GLOBAL, file)
            val root = JsonParser.parseString(file.readText()).asJsonObject
            assertTrue(root.has("illustHistoryEntityList"))
            assertEquals(1, root.getAsJsonArray("illustHistoryEntityList").size())
            assertFalse(root.has("browseHistoryV2"))
            assertFalse(root.has("browseHistory"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `isolated mode exports only current account in compat array and restores each uid separately`() {
        setSessionUid(100L)
        db.localHistoryDao().record(workRecord(100L, 10L, 1000L), null)
        db.localHistoryDao().record(workRecord(200L, 20L, 2000L), null)

        val file = File.createTempFile("backup-isolated", ".json")
        try {
            BackupUtils.writeBackupToFile(app, BackupHistoryMode.ALL_ACCOUNTS_ISOLATED, file)
            val root = JsonParser.parseString(file.readText()).asJsonObject
            // Old-version compat array must only contain current account (uid 100)
            val compatArray = root.getAsJsonArray("illustHistoryEntityList")
            assertEquals(1, compatArray.size())
            assertEquals(10L, compatArray[0].asJsonObject["illustID"].asLong)

            // Clear DB and restore as uid 300
            db.clearAllTables()
            setSessionUid(300L)
            val restored = file.inputStream().use { BackupUtils.restoreBackupEntity(app, it) }
            assertNotNull(restored)

            assertEquals(0, db.downloadDao().viewHistoryCount)
            assertEquals(1, db.localHistoryDao().countByUid(100L))
            assertEquals(1, db.localHistoryDao().countByUid(200L))
            assertEquals(0, db.localHistoryDao().countByUid(300L))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `merged mode deduplicates by newest viewedAt and restores into current uid`() {
        setSessionUid(100L)
        db.localHistoryDao().record(workRecord(100L, 10L, 1000L, "old"), null)
        db.localHistoryDao().record(workRecord(200L, 10L, 5000L, "new"), null)
        db.localHistoryDao().record(workRecord(200L, 20L, 2000L), null)

        val file = File.createTempFile("backup-merged", ".json")
        try {
            BackupUtils.writeBackupToFile(app, BackupHistoryMode.ALL_ACCOUNTS_MERGED, file)
            val root = JsonParser.parseString(file.readText()).asJsonObject
            val records = root.getAsJsonObject("browseHistoryV2").getAsJsonArray("records")
            assertEquals(2, records.size())

            db.clearAllTables()
            setSessionUid(300L)
            val restored = file.inputStream().use { BackupUtils.restoreBackupEntity(app, it) }
            assertNotNull(restored)

            assertEquals(2, db.localHistoryDao().countByUid(300L))
            val page = db.localHistoryDao().localBackupPage(300L, null, null, null, 10)
            val row10 = page.first { it.targetId == 10L }
            assertEquals(5000L, row10.viewedAt)
            assertEquals("new", row10.title)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `merged mode only requires the winning snapshot in both backup formats`() {
        val old = workRecord(100L, 10L, 1000L).copy(payload = "", metadataRevision = "missing")
        val latest = workRecord(200L, 10L, 2000L, "new")
        db.localHistoryDao().record(old, null)
        db.localHistoryDao().record(latest, null)

        val file = File.createTempFile("backup-merged", ".json")
        try {
            BackupUtils.writeBackupToFile(app, BackupHistoryMode.ALL_ACCOUNTS_MERGED, file)
            val root = JsonParser.parseString(file.readText()).asJsonObject
            val records = root.getAsJsonObject("browseHistoryV2").getAsJsonArray("records")
            assertEquals(latest.payload, records.single().asJsonObject["payload"].asString)
            val compat = root.getAsJsonArray("illustHistoryEntityList")
            assertEquals(latest.payload, compat.single().asJsonObject["illustJson"].asString)

            assertThrows(IllegalStateException::class.java) {
                BackupUtils.writeBackupToFile(app, BackupHistoryMode.ALL_ACCOUNTS_ISOLATED, file)
            }
            db.localHistoryDao().record(old.copy(viewedAt = 3000L), null)
            assertThrows(IllegalStateException::class.java) {
                BackupUtils.writeBackupToFile(app, BackupHistoryMode.ALL_ACCOUNTS_MERGED, file)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `single account restore prompts resolver when sourceUid differs from currentUid`() {
        setSessionUid(100L)
        db.localHistoryDao().record(workRecord(100L, 10L, 1000L), null)

        val file = File.createTempFile("backup-single", ".json")
        try {
            BackupUtils.writeBackupToFile(app, BackupHistoryMode.CURRENT_ACCOUNT, file)

            db.clearAllTables()
            setSessionUid(300L)
            var resolvedArgs: Pair<Long, Long>? = null
            val resolver = RestoreUidResolver { sourceUid, currentUid ->
                assertFalse(db.inTransaction())
                resolvedArgs = sourceUid to currentUid
                sourceUid // user chooses original account
            }
            val restored = file.inputStream().use { BackupUtils.restoreBackupEntity(app, it, resolver) }
            assertNotNull(restored)
            assertEquals(100L to 300L, resolvedArgs)
            assertEquals(1, db.localHistoryDao().countByUid(100L))
            assertEquals(0, db.localHistoryDao().countByUid(300L))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `reordered json fields still preserve isolated uids and skip legacy compat array`() {
        val json = """
            {
              "illustHistoryEntityList": [
                {"illustID": 99, "illustJson": "{\"id\":99}", "type": 0, "time": 1000}
              ],
              "browseHistoryV2": {
                "records": [
                  {"viewerUid": 100, "targetType": "illust", "targetId": 10, "viewedAt": 1000, "title": "a", "payload": "{\"id\":10}"},
                  {"viewerUid": 200, "targetType": "illust", "targetId": 20, "viewedAt": 2000, "title": "b", "payload": "{\"id\":20}"}
                ],
                "sourceUid": 100,
                "mode": "isolated"
              }
            }
        """.trimIndent()
        setSessionUid(300L)
        val restored = BackupUtils.restoreBackupEntity(app, json.byteInputStream())
        assertNotNull(restored)
        assertEquals(0, db.downloadDao().viewHistoryCount)
        assertEquals(1, db.localHistoryDao().countByUid(100L))
        assertEquals(1, db.localHistoryDao().countByUid(200L))
        assertEquals(0, db.localHistoryDao().countByUid(300L))
    }

    @Test
    fun `reordered single v2 backup preserves existing illust_table and releases transaction before uid prompt`() {
        db.downloadDao().insert(legacyEntity(99L, 9000L))
        val json = """
            {
              "illustHistoryEntityList": [
                {"illustID": 99, "illustJson": "{\"id\":99}", "type": 0, "time": 1000}
              ],
              "browseHistoryV2": {
                "records": [
                  {"targetType": "illust", "targetId": 10, "viewedAt": 1000, "title": "a", "payload": "{\"id\":10}"}
                ],
                "sourceUid": 100,
                "mode": "single"
              }
            }
        """.trimIndent()
        setSessionUid(300L)
        val resolver = RestoreUidResolver { _, _ ->
            assertFalse(db.inTransaction())
            100L
        }
        val restored = BackupUtils.restoreBackupEntity(app, json.byteInputStream(), resolver)
        assertNotNull(restored)
        assertEquals(9000L, db.downloadDao().getViewHistoryTimes(listOf(99L)).single().time)
        assertEquals(1, db.localHistoryDao().countByUid(100L))
    }

    @Test
    fun `truncated v2 backup rolls back all restored browse_history writes`() {
        val truncatedJson = """
            {
              "browseHistoryV2": {
                "mode": "isolated",
                "sourceUid": 100,
                "records": [
                  {"viewerUid": 100, "targetType": "illust", "targetId": 10, "viewedAt": 1000, "title": "a", "payload": "{\"id\":10}"}
                ]
              },
              "settings": {
        """.trimIndent()
        val restored = BackupUtils.restoreBackupEntity(app, truncatedJson.byteInputStream())
        assertNull(restored)
        assertEquals(0, db.localHistoryDao().countByUid(100L))
    }

    @Test
    fun `v2 export preserves summary-only rows while excluding them from legacy compat array`() {
        setSessionUid(100L)
        val summary = HistoryRecord(
            viewerUid = 100L,
            targetType = "manga",
            targetId = 30L,
            viewedAt = 3000L,
            title = "summary-only",
            payload = "",
            thumbnailUrl = "https://example.invalid/cover.jpg",
            name = "author",
        )
        db.localHistoryDao().record(workRecord(100L, 10L, 1000L), null)
        db.localHistoryDao().record(summary, null)
        assertEquals(2, db.localHistoryDao().countByUid(100L))

        val file = File.createTempFile("backup-summary", ".json")
        try {
            BackupUtils.writeBackupToFile(app, BackupHistoryMode.ALL_ACCOUNTS_MERGED, file)
            val root = JsonParser.parseString(file.readText()).asJsonObject
            assertEquals(2, root.getAsJsonObject("browseHistoryV2").getAsJsonArray("records").size())
            assertEquals(1, root.getAsJsonArray("illustHistoryEntityList").size())

            db.clearAllTables()
            setSessionUid(300L)
            val restored = file.inputStream().use { BackupUtils.restoreBackupEntity(app, it) }
            assertNotNull(restored)
            assertEquals(2, db.localHistoryDao().countByUid(300L))
            val restoredSummary = db.localHistoryDao().localBackupPage(300L, null, null, null, 10)
                .first { it.targetId == 30L }
            assertEquals("", restoredSummary.payload)
            assertEquals("summary-only", restoredSummary.title)
            assertEquals("https://example.invalid/cover.jpg", restoredSummary.thumbnailUrl)
            assertEquals("author", restoredSummary.name)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `empty single-account v2 records do not prompt uid resolver`() {
        val json = """
            {
              "browseHistoryV2": {
                "mode": "single",
                "sourceUid": 100,
                "records": []
              }
            }
        """.trimIndent()
        setSessionUid(300L)
        var prompted = false
        val resolver = RestoreUidResolver { _, _ ->
            prompted = true
            100L
        }
        val restored = BackupUtils.restoreBackupEntity(app, json.byteInputStream(), resolver)
        assertNotNull(restored)
        assertFalse(prompted)
        assertEquals(0, db.localHistoryDao().countByUid(100L))
        assertEquals(0, db.localHistoryDao().countByUid(300L))
    }

    @Test
    fun `mergedKeyTimes query uses covering index without reading payload blobs`() {
        val details = mutableListOf<String>()
        db.openHelper.readableDatabase.query(
            "EXPLAIN QUERY PLAN " + MERGED_HISTORY_KEY_TIMES,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                details += cursor.getString(cursor.getColumnIndexOrThrow("detail"))
            }
        }
        assertTrue(
            "Expected covering index scan, got: $details",
            details.any { it.contains("COVERING INDEX", ignoreCase = true) },
        )
    }

    @Test
    fun `reordered v2 spooling creates temp file in cacheDir and cleans it up`() {
        val cacheDir = app.cacheDir
        cacheDir.deleteRecursively()
        val json = """
            {
              "browseHistoryV2": {
                "records": [
                  {"viewerUid": 100, "targetType": "illust", "targetId": 10, "viewedAt": 1000, "title": "a", "payload": "{\"id\":10}"}
                ],
                "mode": "isolated",
                "sourceUid": 100
              }
            }
        """.trimIndent()
        val restored = BackupUtils.restoreBackupEntity(app, json.byteInputStream())
        assertNotNull(restored)
        assertEquals(1, db.localHistoryDao().countByUid(100L))
        val leftover = cacheDir.listFiles { _, name -> name.startsWith("browse-v2-records") }.orEmpty()
        assertEquals(0, leftover.size)
    }
}
