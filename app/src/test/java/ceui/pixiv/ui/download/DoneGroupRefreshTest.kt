package ceui.pixiv.ui.download

import android.app.Application
import androidx.room.Room
import ceui.lisa.core.ManagerReactive.DoneChange
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.workmeta.WorkMetadataStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DoneGroupRefreshTest {
    @Test fun missingOrCoalescedChangesCannotReuseOldCards() {
        assertNull(DoneChange(4, 66).changedWorkAfter(null))
        assertNull(DoneChange(4, 66).changedWorkAfter(2))
        assertNull(DoneChange(4).changedWorkAfter(3))
        assertEquals(66L, DoneChange(4, 66).changedWorkAfter(3))
    }

    @Test fun singleCompletionPreservesOnlyUnchangedCardsInLatestSqlOrder() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.downloadDao()
            val metadata = DownloadMetadata(WorkMetadataStore(app), dao)
            fun insert(id: Long, name: String, time: Long, title: String) {
                dao.insertDownload(
                    DownloadEntity().apply {
                        fileName = name
                        downloadTime = time
                        illustId = id
                        illustGson = """{"id":$id,"title":"$title"}"""
                    }
                )
            }
            fun page(prior: List<DownloadGroup> = emptyList(), changed: Long? = null) =
                readDoneGroups(dao.getDoneCards(Params.NOVEL_KEY, null, 30, 0), dao, metadata, prior, changed)

            insert(5, "first.jpg", 1, "old")
            insert(6, "keep.jpg", 2, "keep")
            val initial = page()
            insert(5, "next.jpg", 3, "new")
            val second = page(initial, 5)
            assertEquals(listOf("illust:5", "illust:6"), second.map { it.key })
            assertEquals(2, second.first().pageCount)
            assertEquals("new", second.first().metadata?.title)
            assertSame(initial.first(), second.last())

            insert(5, "next.jpg", 3, "edited")
            val edited = page(second, 5)
            assertEquals("edited", edited.first().metadata?.title)
            insert(7, "next.jpg", 4, "replaced")
            val replaced = page(edited, 7)
            assertEquals(page().map { it.metadata }, replaced.map { it.metadata })
            assertEquals(1, replaced.last().pageCount)
            assertEquals("old", replaced.last().metadata?.title)

            insert(6, "keep.jpg", 2, "repaired")
            val full = page(replaced, null)
            assertEquals("repaired", full.single { it.key == "illust:6" }.metadata?.title)
        } finally {
            db.close()
        }
    }
}
