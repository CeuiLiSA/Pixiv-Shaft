package ceui.pixiv.download

import android.app.Application
import android.net.Uri
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.database.DownloadingEntity
import ceui.pixiv.workmeta.WorkMetadataStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class DownloadPublicationReplayTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var store: WorkMetadataStore
    private lateinit var metadata: DownloadMetadata
    private val dao get() = db.downloadDao()
    private val name = "92_p0.png"

    @Before fun setUp() {
        context.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        store = WorkMetadataStore(context)
        metadata = DownloadMetadata(store, dao)
    }

    @After fun tearDown() {
        db.close()
    }

    private fun page(edition: String, time: Long) = DownloadEntity().apply {
        fileName = name
        filePath = "content://download-test/$edition/$name"
        illustId = 92L
        illustGson = """{"id":92,"title":"$edition"}"""
        page = 0
        downloadTime = time
    }

    private fun enqueue(task: String) {
        dao.insertDownloading(
            DownloadingEntity().apply {
                fileName = name
                uuid = task
                taskGson = task
            }
        )
    }

    private fun publishFile(row: DownloadEntity) {
        shadowOf(context.contentResolver).registerInputStreamSupplier(Uri.parse(row.filePath)) {
            "published bytes".byteInputStream()
        }
    }

    private fun leaveFirstPublicationUnprojected() {
        val room = db.openHelper.writableDatabase
        room.execSQL(
            """
            CREATE TRIGGER fail_projection BEFORE INSERT ON illust_download_table
            BEGIN SELECT RAISE(ABORT, 'interrupt projection'); END
            """.trimIndent()
        )
        enqueue("task-A")
        val first = page("A", 100)
        assertFalse(metadata.publish(first, "task-A") { publishFile(first) })
        assertNull(dao.getDownloadByFileName(name))
        assertEquals("task-A", store.pendingDownloads(null, 8).single().taskId)
        room.execSQL("DROP TRIGGER fail_projection")
    }

    @Test fun conflictingRetryLeavesTheOriginalReceiptAndCanPublishAfterRecovery() {
        leaveFirstPublicationUnprojected()
        val original = store.pendingDownloads(null, 8).single()
        enqueue("task-B")
        val second = page("B", 200)
        var published = false
        assertThrows(WorkMetadataStore.PendingDownloadConflict::class.java) {
            metadata.publish(second, "task-B") { published = true }
        }
        assertFalse(published)
        assertEquals(original, store.pendingDownloads(null, 8).single())
        assertNull(dao.getDownloadByFileName(name))

        val recovered = verifyAfterRestart(page("A", 100), expectedRestored = 1)
        dao.getDownloadingBatch(0, dao.downloadingHighWaterMark, 8).use {
            assertEquals(1, it.count)
            assertTrue(it.moveToFirst())
            assertEquals("task-B", it.getString(it.getColumnIndexOrThrow("taskGson")))
        }

        assertTrue(recovered.publish(second, "task-B") { publishFile(second) })
        verifyAfterRestart(page("B", 200), expectedRestored = 0)
        dao.getDownloadingBatch(0, dao.downloadingHighWaterMark, 8).use { assertEquals(0, it.count) }
    }

    @Test fun alreadyPublishedReplacementIsRecordedEvenIfTheFirstReceiptIsPending() {
        leaveFirstPublicationUnprojected()
        val second = page("B", 200)
        publishFile(second)
        assertTrue(metadata.insert(second))
        verifyAfterRestart(page("B", 200), expectedRestored = 0)
    }

    @Test fun normalSameNameReplacementSurvivesReplay() {
        val first = page("A", 100)
        val second = page("B", 200)
        assertTrue(metadata.publish(first) { publishFile(first) })
        assertTrue(metadata.publish(second) { publishFile(second) })
        verifyAfterRestart(page("B", 200), expectedRestored = 0)
    }

    private fun verifyAfterRestart(expected: DownloadEntity, expectedRestored: Int): DownloadMetadata {
        val reopened = WorkMetadataStore(context)
        val recovered = DownloadMetadata(reopened, dao)
        recovered.reconcilePins()
        assertEquals(expectedRestored, recovered.recoverPendingDownloads(context))
        val saved = requireNotNull(dao.getDownloadByFileName(name))
        assertEquals(expected.filePath, saved.filePath)
        assertEquals(expected.downloadTime, saved.downloadTime)
        assertEquals(expected.illustGson, recovered.read(saved))
        assertTrue(reopened.pendingDownloads(null, 8).isEmpty())
        assertEquals(0, recovered.recoverPendingDownloads(context))
        return recovered
    }
}
