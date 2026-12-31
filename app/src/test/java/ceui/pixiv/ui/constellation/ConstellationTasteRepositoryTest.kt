package ceui.pixiv.ui.constellation

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.workmeta.WorkMetadataStore
import dagger.Lazy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ConstellationTasteRepositoryTest {
    @Test
    fun recentTagsAndCoOccurrencesIncludeBothInlineAndSharedHistory() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val metadata = LocalHistoryMetadata(WorkMetadataStore(app))
            val repository = ConstellationTasteRepository(
                app, Lazy { db }, ProfileManager(app), metadata, { error("Unexpected network request") },
            )
            val now = System.currentTimeMillis()
            fun row(id: Long) = HistoryRecord(
                viewerUid = 11, targetType = "illust", targetId = id, viewedAt = now - id,
                title = "Landscape",
                payload = """{"id":$id,"title":"Landscape","tags":[{"name":"ocean"},{"name":"sunset"}]}""",
            )

            val dao = db.localHistoryDao()
            dao.record(row(1), null)
            metadata.record(db, row(2).copy(targetType = "manga", thumbnailUrl = "https://example.org/2.png"), null)
            assertNotNull(dao.metadataRevision(11, "manga", 2))
            dao.record(row(3).copy(viewerUid = 22), null)
            dao.record(row(4).copy(targetType = "novel"), null)
            dao.record(row(5).copy(viewedAt = now - 31L * 86_400_000), null)

            val taste = repository.loadLocalTasteSnapshot(11)
            val ocean = taste.soulTags.single { it.tag == "ocean" }
            assertEquals(2, ocean.historyCount)
            assertEquals("https://example.org/2.png", ocean.previewUrl)
            assertEquals(2, taste.localEdgesByTag.getValue("ocean").single { it.tag == "sunset" }.coCount)
        } finally {
            db.close()
        }
    }
}
