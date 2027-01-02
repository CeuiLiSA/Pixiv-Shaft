package ceui.pixiv.db

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteException
import android.os.Looper
import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.communication.CommunicationScope
import ceui.pixiv.events.AppEventBus
import ceui.pixiv.events.WatchLaterChanged
import ceui.pixiv.services.ServicesProvider
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EntityWrapperTest {

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private val wrappers = mutableListOf<EntityWrapper>()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = openInMemoryDb()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Shaft.sGson = Gson()
    }

    @After
    fun tearDown() {
        wrappers.forEach { it.closeForTest() }
        wrappers.clear()
        AppDatabase.destroyInstance()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", null)
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", null)
        if (db.isOpen) {
            db.close()
        }
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

    /**
     * Room 的 SupportSQLiteOpenHelper 在 close() 后可能自动重开库；为了确定性地复现真实线上
     * SQLite 故障（如磁盘满 / 库损坏），通过覆写 generalDao() 返回必抛 [SQLiteException] 的代理。
     */
    private fun failingAppDatabase(message: String = "simulated sqlite failure"): AppDatabase {
        val failingDao = Proxy.newProxyInstance(
            GeneralDao::class.java.classLoader,
            arrayOf(GeneralDao::class.java),
        ) { _, method, _ ->
            if (method.name == "toString") {
                "FailingGeneralDao"
            } else {
                throw SQLiteException("$message: ${method.name}")
            }
        } as GeneralDao

        return object : AppDatabase() {
            override fun generalDao(): GeneralDao = failingDao
            override fun localHistoryDao() = error("unused")
            override fun historyImportDao() = error("unused")
            override fun cloudHistoryDao() = error("unused")
            override fun downloadDao() = error("unused")
            override fun searchDao() = error("unused")
            override fun discoveryDao() = error("unused")
            override fun novelBookmarkDao() = error("unused")
            override fun mergedSeriesExportDao() = error("unused")
            override fun novelAnnotationDao() = error("unused")
            override fun novelReadingStatsDao() = error("unused")
            override fun dailyReadingStatsDao() = error("unused")
            override fun novelCustomThemeDao() = error("unused")
            override fun novelCustomFontDao() = error("unused")
            override fun comicBookmarkDao() = error("unused")
            override fun bookmarkMirrorDao() = error("unused")
            override fun followingArtistProfileDao() = error("unused")
            override fun userFolderDao() = error("unused")
            override fun comicReadingStatsDao() = error("unused")
            override fun downloadQueueDao() = error("unused")
            override fun synonymDao() = error("unused")
            @Suppress("OVERRIDE_DEPRECATION")
            override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper =
                error("unused")
            override fun createInvalidationTracker(): InvalidationTracker =
                InvalidationTracker(this, emptyMap(), emptyMap())
            override fun clearAllTables() = Unit
        }
    }

    private fun newWrapper(
        context: Context = app,
        exceptionHandler: CoroutineExceptionHandler? = null,
    ): EntityWrapper {
        val wrapper = if (exceptionHandler != null) {
            EntityWrapper(
                context = context,
                serialDispatcher = Dispatchers.IO.limitedParallelism(1),
                exceptionHandler = exceptionHandler,
            )
        } else {
            EntityWrapper(context)
        }
        wrappers += wrapper
        return wrapper
    }

    @Test
    fun `rapid interleaved pin and unpin operations preserve strict FIFO order`() = runBlocking {
        val wrapper = newWrapper()
        val user = User(id = 42L, name = "artist-42")

        // Ends on pinUser: every earlier toggle must settle before the final pin.
        repeat(40) {
            wrapper.pinUser(app, user)
            wrapper.unpinUser(app, user.id)
        }
        wrapper.pinUser(app, user)
        wrapper.awaitIdle()

        assertTrue(wrapper.isUserPinned(42L))
        assertNotNull(db.generalDao().getByRecordTypeAndId(RecordType.PINNED_USER, 42L))

        // Ends on unpinUser: final state must be removed in both cache and DB.
        repeat(40) {
            wrapper.unpinUser(app, user.id)
            wrapper.pinUser(app, user)
        }
        wrapper.unpinUser(app, user.id)
        wrapper.awaitIdle()

        assertFalse(wrapper.isUserPinned(42L))
        assertNull(db.generalDao().getByRecordTypeAndId(RecordType.PINNED_USER, 42L))
    }

    @Test
    fun `watch later and block toggles preserve FIFO order and isolate illust vs novel ids`() = runBlocking {
        val wrapper = newWrapper()
        val sharedId = 777L
        val illust = Illust(id = sharedId, title = "illust-777")
        val novel = Novel(id = sharedId, title = "novel-777")

        repeat(20) {
            wrapper.addToWatchLater(app, illust)
            wrapper.removeFromWatchLater(app, sharedId)
        }
        wrapper.addToWatchLater(app, illust)
        wrapper.addNovelToWatchLater(app, novel)
        wrapper.removeFromWatchLater(app, sharedId)

        repeat(20) {
            wrapper.blockIllust(app, illust)
            wrapper.unblockIllust(app, illust)
        }
        wrapper.blockIllust(app, illust)

        wrapper.awaitIdle()

        assertFalse(wrapper.isInWatchLater(sharedId))
        assertTrue(wrapper.isNovelInWatchLater(sharedId))
        assertTrue(wrapper.isWorkBlocked(sharedId))
        assertNull(db.generalDao().getByRecordTypeAndId(RecordType.WATCH_LATER, sharedId))
        assertNotNull(db.generalDao().getByRecordTypeAndId(RecordType.WATCH_LATER_NOVEL, sharedId))
        assertNotNull(db.generalDao().getByRecordTypeAndId(RecordType.BLOCK_ILLUST, sharedId))
    }

    @Test
    fun `suspend deletePinnedUser and clearPinnedUsers serialize behind fire-and-forget pinUser`() = runBlocking {
        val wrapper = newWrapper()
        val user1 = User(id = 101L, name = "u1")
        val user2 = User(id = 102L, name = "u2")

        // Enqueue fire-and-forget pins, then immediately suspend-delete user1.
        wrapper.pinUser(app, user1)
        wrapper.pinUser(app, user2)
        wrapper.deletePinnedUser(app, user1.id)

        assertFalse(wrapper.isUserPinned(user1.id))
        assertTrue(wrapper.isUserPinned(user2.id))
        assertNull(db.generalDao().getByRecordTypeAndId(RecordType.PINNED_USER, user1.id))
        assertNotNull(db.generalDao().getByRecordTypeAndId(RecordType.PINNED_USER, user2.id))

        wrapper.pinUser(app, user1)
        wrapper.clearPinnedUsers(app)

        assertFalse(wrapper.isUserPinned(user1.id))
        assertFalse(wrapper.isUserPinned(user2.id))
        assertTrue(db.generalDao().getAllIdsByRecordType(RecordType.PINNED_USER).isEmpty())
    }

    @Test
    fun `concurrent reads during repeated refreshPinnedUsers and initialize never observe empty window`() = runBlocking {
        val wrapper = newWrapper()
        val expectedIds = (1L..150L).toList()
        expectedIds.forEach { id ->
            db.generalDao().insert(
                GeneralEntity(
                    id = id,
                    json = """{"id":$id,"name":"artist-$id"}""",
                    entityType = EntityType.USER,
                    recordType = RecordType.PINNED_USER,
                )
            )
        }
        wrapper.initialize()
        wrapper.awaitIdle()
        expectedIds.forEach { assertTrue(wrapper.isUserPinned(it)) }

        val stop = AtomicBoolean(false)
        val missedReads = AtomicInteger(0)
        val totalReads = AtomicInteger(0)
        val started = CountDownLatch(3)
        val readers = List(3) { idx ->
            Thread({
                started.countDown()
                var cursor = idx
                while (!stop.get()) {
                    val targetId = expectedIds[cursor % expectedIds.size]
                    cursor++
                    totalReads.incrementAndGet()
                    if (!wrapper.isUserPinned(targetId)) {
                        missedReads.incrementAndGet()
                    }
                }
            }, "entity-wrapper-reader-$idx").apply { start() }
        }

        assertTrue(started.await(5, TimeUnit.SECONDS))
        try {
            repeat(60) { round ->
                wrapper.refreshPinnedUsers(app)
                if (round % 10 == 0) {
                    wrapper.initialize()
                }
            }
            wrapper.awaitIdle()
        } finally {
            stop.set(true)
            readers.forEach { it.join(5_000) }
        }

        assertTrue("Expected concurrent readers to execute", totalReads.get() > 0)
        assertEquals("Atomic snapshot swap must never expose an empty window", 0, missedReads.get())
    }

    @Test
    fun `initialize atomically replaces stale cached ids removed directly from database`() = runBlocking {
        val wrapper = newWrapper()
        wrapper.pinUser(app, User(id = 10L, name = "old"))
        wrapper.addToWatchLater(app, Illust(id = 100L, title = "old-illust"))
        wrapper.awaitIdle()

        assertTrue(wrapper.isUserPinned(10L))
        assertTrue(wrapper.isInWatchLater(100L))

        // Simulate restore overwriting DB rows directly.
        db.generalDao().deleteAllByRecordType(RecordType.PINNED_USER)
        db.generalDao().deleteAllByRecordType(RecordType.WATCH_LATER)
        db.generalDao().insert(
            GeneralEntity(20L, """{"id":20,"name":"new"}""", EntityType.USER, RecordType.PINNED_USER)
        )

        wrapper.initialize()
        wrapper.awaitIdle()

        assertFalse(wrapper.isUserPinned(10L))
        assertTrue(wrapper.isUserPinned(20L))
        assertFalse(wrapper.isInWatchLater(100L))
    }

    @Test
    fun `database failures are caught by CoroutineExceptionHandler and SupervisorJob keeps scope alive`() = runBlocking {
        val captured = CopyOnWriteArrayList<Throwable>()
        val handler = CoroutineExceptionHandler { _, throwable ->
            captured += throwable
        }
        val wrapper = newWrapper(exceptionHandler = handler)

        // Inject a failing AppDatabase so every DAO call throws SQLiteException.
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", failingAppDatabase())

        wrapper.initialize()
        wrapper.refreshPinnedUsers(app)
        wrapper.clearIllustWatchLater(app)
        wrapper.clearNovelWatchLater(app)
        wrapper.awaitIdle()

        assertEquals(4, captured.size)
        assertTrue(captured.all { it is SQLiteException })

        // Restore the healthy DB and verify the same scope continues executing subsequent tasks.
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)

        wrapper.pinUser(app, User(id = 88L, name = "recovered"))
        wrapper.addToWatchLater(app, Illust(id = 99L, title = "recovered-illust"))
        wrapper.awaitIdle()

        assertTrue(wrapper.isUserPinned(88L))
        assertTrue(wrapper.isInWatchLater(99L))
        assertNotNull(db.generalDao().getByRecordTypeAndId(RecordType.PINNED_USER, 88L))
        assertNotNull(db.generalDao().getByRecordTypeAndId(RecordType.WATCH_LATER, 99L))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `watch later publishes events on success and stays silent when DB fails`() = runBlocking {
        val commScope = CommunicationScope()
        val bus = AppEventBus(commScope)
        val provider = Proxy.newProxyInstance(
            ServicesProvider::class.java.classLoader,
            arrayOf(ServicesProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getAppEventBus" -> bus
                "toString" -> "FakeServicesProvider"
                else -> error("unexpected ServicesProvider.${method.name}")
            }
        } as ServicesProvider
        val busContext: Context = object : ContextWrapper(app), ServicesProvider by provider {
            override fun getApplicationContext(): Context = this
        }

        val capturedErrors = CopyOnWriteArrayList<Throwable>()
        val wrapper = newWrapper(
            context = busContext,
            exceptionHandler = CoroutineExceptionHandler { _, t -> capturedErrors += t },
        )

        val received = CopyOnWriteArrayList<WatchLaterChanged>()
        val collector = launch(UnconfinedTestDispatcher()) {
            bus.watchLaterChanges.events.take(4).collect { received += it }
        }

        try {
            wrapper.addToWatchLater(app, Illust(id = 1L, title = "i1"))
            wrapper.removeFromWatchLater(app, 1L)
            wrapper.addNovelToWatchLater(app, Novel(id = 2L, title = "n2"))
            wrapper.clearNovelWatchLater(app)
            wrapper.awaitIdle()
            collector.join()

            assertEquals(
                listOf(
                    WatchLaterChanged(EntityType.ILLUST),
                    WatchLaterChanged(EntityType.ILLUST),
                    WatchLaterChanged(EntityType.NOVEL),
                    WatchLaterChanged(EntityType.NOVEL),
                ),
                received.toList(),
            )

            // When DB throws, failed writes must not emit spurious change events.
            val extraEvents = CopyOnWriteArrayList<WatchLaterChanged>()
            val extraCollector = launch(UnconfinedTestDispatcher()) {
                bus.watchLaterChanges.events.collect { extraEvents += it }
            }
            try {
                ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", failingAppDatabase())
                wrapper.addToWatchLater(app, Illust(id = 3L, title = "i3"))
                wrapper.clearIllustWatchLater(app)
                wrapper.awaitIdle()

                assertTrue(extraEvents.isEmpty())
                assertEquals(1, capturedErrors.size)
                assertTrue(capturedErrors.single() is SQLiteException)
            } finally {
                ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
                extraCollector.cancel()
            }
        } finally {
            commScope.close()
        }
    }

    @Test
    fun `deletePinnedUserAsync invokes onDone on success and stays silent when DB fails`() = runBlocking {
        val wrapper = newWrapper()
        val user = User(id = 707L, name = "pinned")
        wrapper.pinUser(app, user)
        wrapper.awaitIdle()

        val doneCount = AtomicInteger(0)
        val doneLatch = CountDownLatch(1)
        wrapper.deletePinnedUserAsync(app, user.id) {
            doneCount.incrementAndGet()
            doneLatch.countDown()
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (doneLatch.count > 0 && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, doneCount.get())
        assertFalse(wrapper.isUserPinned(user.id))

        wrapper.pinUser(app, user)
        wrapper.awaitIdle()

        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", failingAppDatabase())
        try {
            val failedDone = AtomicBoolean(false)
            wrapper.deletePinnedUserAsync(app, user.id) { failedDone.set(true) }
            wrapper.awaitIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("onDone must not run when DB delete fails", failedDone.get())
            assertTrue(wrapper.isUserPinned(user.id))
        } finally {
            ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        }
    }
}
