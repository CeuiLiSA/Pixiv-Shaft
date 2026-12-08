package ceui.pixiv.db

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.IllustHistoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DeviceHistoryDaoTest {
    @Test
    fun pagesAcrossSourcesWithTimestampTiesAndKeepsModernDuplicates() {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.localHistoryDao()
            db.downloadDao().insertHistories(
                listOf(
                    legacyWork(11, 100),
                    legacyWork(10, 100),
                    legacyWork(30, 100, """{"type":"manga"}"""),
                    legacyWork(40, 95, """{"type":"manga","title":"shadowed"}"""),
                    legacyWork(50, 110, """{"type":"manga","title":"shadowed"}"""),
                    legacyWork(17, 100, type = 1),
                ),
            )
            db.generalDao().insert(GeneralEntity(17, "{}", EntityType.USER, RecordType.VIEW_USER_HISTORY, 100))
            val modernManga = HistoryRecord(0, "manga", 40, 100, "modern", "{}")
            val modernUser = HistoryRecord(0, "user", 200, 100, "modern", "{}")
            val modernOlder = modernManga.copy(targetId = 50, viewedAt = 80)
            for (row in listOf(modernManga, modernUser, modernOlder)) dao.record(row, null)

            val types = BrowseHistory.TYPES
            var cursor: HistoryCursor? = null
            fun nextPage() = dao.devicePage(0, types, null, cursor?.time, cursor?.type, cursor?.id, 2)
            val rows = buildList {
                repeat(4) {
                    val page = nextPage()
                    assertEquals(2, page.size)
                    addAll(page)
                    cursor = page.last().toCursor()
                }
            }
            assertEquals(
                listOf(
                    HistoryTarget("illust", 11),
                    HistoryTarget("illust", 10),
                    modernManga.target,
                    HistoryTarget("manga", 30),
                    HistoryTarget("novel", 17),
                    modernUser.target,
                    HistoryTarget("user", 17),
                    modernOlder.target,
                ),
                rows.map(HistoryRecord::target),
            )
            assertEquals(modernOlder, rows.last())
            assertTrue(nextPage().isEmpty())
            assertTrue(dao.devicePage(0, types, "shadowed", null, null, null, 2).isEmpty())
        } finally {
            db.close()
        }
    }

    private fun legacyWork(id: Long, timestamp: Long, payload: String = "{}", type: Int = 0) =
        IllustHistoryEntity().apply {
            illustID = id
            illustJson = payload
            time = timestamp
            this.type = type
        }
}
