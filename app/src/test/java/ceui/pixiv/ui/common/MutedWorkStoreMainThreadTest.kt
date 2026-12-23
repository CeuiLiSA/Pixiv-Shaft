package ceui.pixiv.ui.common

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.MuteEntity
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MutedWorkStoreMainThreadTest {

    private lateinit var db: AppDatabase
    private var prevContext: Context? = null
    private var prevSettings: Settings? = null

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        prevContext = Shaft.getContext()
        prevSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        // Intentionally omit allowMainThreadQueries() so any synchronous Room query
        // from the main thread fails immediately with IllegalStateException.
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
    }

    @After
    fun tearDown() {
        AppDatabase.destroyInstance()
        db.close()
        Shaft.sSettings = prevSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    private fun insertMuteOffMain(id: Long, type: Int) {
        val latch = CountDownLatch(1)
        Thread {
            try {
                val entity = MuteEntity().apply {
                    this.id = id
                    this.type = type
                    this.tagJson = """{"id":$id}"""
                    this.searchTime = 1L
                }
                db.searchDao().insertMuteTag(entity)
            } finally {
                latch.countDown()
            }
        }.start()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `main thread isMuted never queries Room synchronously and bumps revision once async load completes`() {
        insertMuteOffMain(101L, Params.MUTE_ILLUST)
        val store = MutedWorkStore(Params.MUTE_ILLUST, "test_muted_main_thread_nonexistent")
        val initialRevision = store.revision

        // Main thread check must not throw Room's main-thread exception.
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        assertFalse(store.isMuted(101L))

        awaitCondition { store.isMuted(101L) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("revision must bump after main thread observed unloaded store", store.revision > initialRevision)
    }

    @Test
    fun `main thread setMuted before load completes preserves local override without blocking`() {
        insertMuteOffMain(201L, Params.MUTE_ILLUST)
        insertMuteOffMain(202L, Params.MUTE_ILLUST)
        val store = MutedWorkStore(Params.MUTE_ILLUST, "test_muted_override_nonexistent")

        // Unmute 202 and mute 303 on main thread before DB load completes.
        store.markInMemory(202L, false)
        store.markInMemory(303L, true)
        assertTrue(store.isMuted(303L))
        assertFalse(store.isMuted(202L))

        awaitCondition { store.isMuted(201L) }
        assertTrue("DB row 201 must merge in", store.isMuted(201L))
        assertTrue("local mute override 303 must survive merge", store.isMuted(303L))
        assertFalse("local unmute override 202 must not be overwritten by stale DB snapshot", store.isMuted(202L))
    }

    @Test
    fun `invalidate followed by warmUp without main thread read bumps revision only once`() {
        insertMuteOffMain(401L, Params.MUTE_ILLUST)
        val store = MutedWorkStore(Params.MUTE_ILLUST, "test_muted_invalidate_nonexistent")
        val before = store.revision

        store.invalidate()
        store.warmUp()

        awaitCondition {
            ReflectionHelpers.getField<Boolean>(store, "loaded")
        }
        assertEquals("must not double-bump revision when no main thread read missed data", before + 1, store.revision)
        assertTrue(store.isMuted(401L))
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for MutedWorkStore background load" }
            Thread.sleep(10)
        }
    }
}
