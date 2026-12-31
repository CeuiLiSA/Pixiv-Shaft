package ceui.pixiv.ui.constellation

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.db.discovery.UserProfile
import ceui.pixiv.workmeta.WorkMetadataStore
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ConstellationTasteRepositoryTest {
    @Test
    fun switchingAccountsHidesCachedTagsAndRejectsAnOlderBuild() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val uid = MutableStateFlow(11L)
        val manager = ProfileManager(app, { uid.value }, uid)
        val repository = ConstellationTasteRepository(
            app,
            Lazy { db },
            manager,
            LocalHistoryMetadata(WorkMetadataStore(app)),
            { error("Unexpected network") },
        )
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val published = Channel<Long>(Channel.UNLIMITED)
        manager.addOnProfileChanged { published.trySend(manager.cached()?.seedAuthors?.single() ?: -1L) }
        val observer = launch {
            manager.observeAccounts { owner ->
                if (owner == 22L) {
                    started.complete(Unit)
                    // A response may arrive after cancellation has already been requested.
                    withContext(NonCancellable) { release.await() }
                }
                UserProfile(
                    mapOf("landscape$owner" to 2f),
                    emptyMap(),
                    emptySet(),
                    emptySet(),
                    emptySet(),
                    emptyList(),
                    listOf(owner),
                    0.05f
                )
            }
        }
        try {
            withTimeout(10_000) {
                assertEquals(11L, published.receive())
                assertTrue(repository.loadLocalTasteSnapshot(11).soulTags.any { it.tag == "landscape11" })
                assertTrue(repository.loadLocalTasteSnapshot(22).soulTags.none { it.tag == "landscape11" })
                uid.value = 22L
                assertNull(manager.cached())
                manager.onFollowUser(7L)
                started.await()
                uid.value = 33L
                release.complete(Unit)
                assertEquals(33L, published.receive())
                assertNull(manager.cached(11))
                assertTrue(repository.loadLocalTasteSnapshot(33).soulTags.any { it.tag == "landscape33" })
                assertTrue(repository.loadLocalTasteSnapshot(11).soulTags.none { it.tag == "landscape33" })
            }
        } finally {
            release.complete(Unit)
            observer.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun recentTagsAndCoOccurrencesIncludeBothInlineAndSharedHistory() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val metadata = LocalHistoryMetadata(WorkMetadataStore(app))
            val repository = ConstellationTasteRepository(
                app,
                Lazy { db },
                ProfileManager(app),
                metadata,
                { error("Unexpected network request") },
            )
            val now = System.currentTimeMillis()
            fun row(id: Long) = HistoryRecord(
                viewerUid = 11,
                targetType = "illust",
                targetId = id,
                viewedAt = now - id,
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
