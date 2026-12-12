package ceui.pixiv.ui.history

import android.app.Application
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.IllustHistoryEntity
import ceui.lisa.utils.BackupUtils
import ceui.lisa.utils.Settings
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryRecord
import androidx.lifecycle.MutableLiveData
import ceui.pixiv.api.model.AccountResponse
import ceui.loxia.User
import ceui.pixiv.session.SessionManager
import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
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
}
