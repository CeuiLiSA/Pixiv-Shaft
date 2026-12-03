package ceui.pixiv.ui.comic.reader

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.FollowingArtistPassiveCache
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.utils.NetworkStateManager
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.inject.Provider

/**
 * 校验 P3-03 / P3-04 关键收口：
 * - [ComicReaderV3ViewModel] 彻底脱离 `ComicReaderGraph`，通过构造函数注入依赖，
 *   且 `loadState` / `currentPage` 纯为 `StateFlow`；
 * - [BookmarkMirrorService] 的 `@Inject` 构造路径不依赖 `Shaft.sSettings`、`AppDatabase` 静态单例
 *   或 `.appServices()` 定位器，可直接用纯构造依赖装配。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ComicReaderHiltDiTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `ComicReaderV3ViewModel resolves cached illust via injected ObjectPool and exposes StateFlow`() = runTest {
        val illustId = 920_000_001L
        val pages = listOf(
            MetaPage(ImageUrls(large = "https://example.test/p0_l.jpg", original = "https://example.test/p0_o.jpg")),
            MetaPage(ImageUrls(large = "https://example.test/p1_l.jpg", original = "https://example.test/p1_o.jpg")),
        )
        ObjectPool.updateIllust(Illust(id = illustId, title = "comic", page_count = 2, meta_pages = pages))

        val bookmarkRepo = ComicBookmarkRepository(db.comicBookmarkDao())
        val statsRepo = ComicStatsRepository(db.comicReadingStatsDao())
        val unusedApiProvider = Provider<API> { error("network API must not be called on ObjectPool hit") }

        var savedProgress: Triple<Long, Int, Int>? = null
        val vm = ComicReaderV3ViewModel(
            illustId = illustId,
            appContext = app,
            statsRepository = statsRepo,
            addBookmark = AddComicBookmarkUseCase(bookmarkRepo),
            jumpSeries = JumpComicSeriesUseCase(ComicSeriesNavigator()),
            apiProvider = unusedApiProvider,
            objectPool = ObjectPool,
            readLastPage = { 0 },
            saveLastPage = { id, page, total -> savedProgress = Triple(id, page, total) },
            prefetchEnabled = false,
        )

        assertEquals(ComicReaderV3ViewModel.LoadState.Idle, vm.loadState.value)
        assertEquals(0, vm.currentPage.value)

        vm.load()
        val loaded = vm.loadState.value as ComicReaderV3ViewModel.LoadState.Loaded
        assertEquals(illustId, loaded.illust.id)
        assertEquals(2, loaded.pages.size)

        vm.onPageChanged(1)
        assertEquals(1, vm.currentPage.value)
        assertEquals(Triple(illustId, 1, 2), savedProgress)
    }

    @Test
    fun `BookmarkMirrorService Hilt constructor wires cleanly without Shaft statics or appServices`() = runTest {
        val daoLazy = Lazy { db.bookmarkMirrorDao() }
        val networkStateManager = NetworkStateManager(app)
        val settingsProvider = SettingsProvider { Settings() }

        val passiveCacheLazy = Lazy {
            FollowingArtistPassiveCache(
                profileDaoLazy = Lazy { db.followingArtistProfileDao() },
                mirrorDaoLazy = daoLazy,
                sessionManager = SessionManager,
            )
        }

        val service = BookmarkMirrorService(
            app = app,
            daoLazy = daoLazy,
            networkStateManager = networkStateManager,
            settingsProvider = settingsProvider,
            sessionManager = SessionManager,
            followingPassiveCacheLazy = passiveCacheLazy,
        )

        assertTrue(service.observeState(ownerUid = 1L).first().isEmpty())
    }
}
