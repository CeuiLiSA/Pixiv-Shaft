package ceui.pixiv.ui.navigation

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.core.JavaAsync
import ceui.lisa.database.AppDatabase
import ceui.lisa.fragments.FragmentCollection
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.config.RemoteAppConfigPlanTest
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.BookmarkMirrorStateEntity
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.services.ServicesProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.library.BookmarkLibraryFragment
import ceui.pixiv.ui.library.NovelBookmarkLibraryFragment
import ceui.pixiv.utils.NetworkStateManager
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class TemplateBookmarkRouteAsyncTest {

    private lateinit var strictDb: AppDatabase
    private lateinit var network: NetworkStateManager
    private var prevSettings: Settings? = null
    private var prevContext: Context? = null

    @Before
    fun setUp() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        Shaft.sSettings = Settings().apply { isBookmarkMirrorEnabled = true }

        // Intentionally omit allowMainThreadQueries(): any main-thread Room access throws immediately.
        strictDb = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", strictDb)

        network = NetworkStateManager(app)
        val mirrorHolder = AtomicReference<BookmarkMirrorService>()
        val services = Proxy.newProxyInstance(
            ServicesProvider::class.java.classLoader,
            arrayOf(ServicesProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getNetworkStateManager" -> network
                "getBookmarkMirror" -> mirrorHolder.get()
                else -> error("Unexpected ServicesProvider call: ${method.name}")
            }
        } as ServicesProvider
        val serviceContext = object : ContextWrapper(app), ServicesProvider by services {
            override fun getApplicationContext(): Context = this
        }
        mirrorHolder.set(BookmarkMirrorService(serviceContext))
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", serviceContext)

        SessionManager.updateSession(
            AccountResponse().apply {
                access_token = "tok"
                user = User(id = 4242L, name = "Reader")
            },
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        network.unregisterNetworkCallback()
        AppDatabase.destroyInstance()
        strictDb.close()
        Shaft.sSettings = prevSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
    }

    @Test
    fun `needsAsyncBookmarkResolution gates only logged-in non-classic bookmark collection routes`() {
        val plain = Intent()
        val wantsClassic = Intent().putExtra(Params.FLAG, true)

        assertTrue(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.MY_ILLUST_COLLECTION, plain))
        assertTrue(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.MY_NOVEL_COLLECTION, plain))
        assertFalse(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.MY_ILLUST_COLLECTION, wantsClassic))
        assertFalse(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.MY_NOVEL_COLLECTION, wantsClassic))
        assertFalse(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.SETTINGS, plain))
        assertFalse(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.BOOKMARK_LIBRARY, plain))

        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(TemplateRouteFactory.needsAsyncBookmarkResolution(TemplateRoute.MY_ILLUST_COLLECTION, plain))
    }

    @Test
    fun `bookmark collection resolution runs off main thread against strict Room DB and constructs target fragment on main`() {
        val connection = network.networkState as MutableLiveData
        connection.value = NetworkStateManager.NetworkType.NONE
        val shelf = BookmarkShelf(4242L, MirrorContentType.ILLUST, MirrorRestrict.PUBLIC)

        val insertLatch = CountDownLatch(1)
        Thread {
            try {
                strictDb.bookmarkMirrorDao().upsertState(
                    BookmarkMirrorStateEntity(
                        shelfKey = shelf.key,
                        ownerUid = shelf.ownerUid,
                        contentType = shelf.contentType.code,
                        restrictCode = shelf.restrict.code,
                        phase = 1,
                        nextUrl = null,
                        generation = 1,
                        nextBackfillSeq = 0L,
                        headSeqCursor = 0L,
                        headBlockCeiling = 0L,
                        pagesThisRun = 1,
                        itemsThisRun = 10,
                        firstCompletedAt = 0L,
                        lastSyncedAt = 0L,
                        lastFullSweepAt = 0L,
                        lastErrorAt = 0L,
                        lastError = null,
                        consecutiveFailures = 0,
                        cooldownUntil = 0L,
                        updatedAt = 1L,
                    ),
                )
            } finally {
                insertLatch.countDown()
            }
        }.start()
        assertTrue(insertLatch.await(5, TimeUnit.SECONDS))

        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply {
                currentState = Lifecycle.State.RESUMED
            }
            override val lifecycle: Lifecycle get() = registry
        }

        val resolvedOpenLibrary = AtomicReference<Boolean>()
        val resolvedOnMain = AtomicBoolean(false)
        val workerRanOnMain = AtomicBoolean(true)
        val workerDone = CountDownLatch(1)

        JavaAsync.run(
            owner,
            {
                workerRanOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                TemplateRouteFactory.resolveBookmarkCollectionOpenLibrary(TemplateRoute.MY_ILLUST_COLLECTION).also {
                    workerDone.countDown()
                }
            },
            { openLibrary ->
                resolvedOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                resolvedOpenLibrary.set(openLibrary)
            },
            { error -> throw AssertionError("Unexpected async resolution error", error) },
        )

        assertTrue(workerDone.await(5, TimeUnit.SECONDS))
        assertFalse("Room lookup must not run on main thread", workerRanOnMain.get())

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (resolvedOpenLibrary.get() == null) {
            check(System.nanoTime() < deadline) { "Timed out waiting for main-thread callback" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(resolvedOnMain.get())
        assertEquals(true, resolvedOpenLibrary.get())

        // Main-thread fragment construction must never hit Room synchronously.
        val libIllust = TemplateRouteFactory.createBookmarkCollectionFragment(TemplateRoute.MY_ILLUST_COLLECTION, true)
        val libNovel = TemplateRouteFactory.createBookmarkCollectionFragment(TemplateRoute.MY_NOVEL_COLLECTION, true)
        val classicIllust = TemplateRouteFactory.createBookmarkCollectionFragment(TemplateRoute.MY_ILLUST_COLLECTION, false)
        val classicNovel = TemplateRouteFactory.createBookmarkCollectionFragment(TemplateRoute.MY_NOVEL_COLLECTION, false)

        assertTrue(libIllust is BookmarkLibraryFragment)
        assertTrue(libNovel is NovelBookmarkLibraryFragment)
        assertTrue(classicIllust is FragmentCollection)
        assertTrue(classicNovel is FragmentCollection)
    }
}
