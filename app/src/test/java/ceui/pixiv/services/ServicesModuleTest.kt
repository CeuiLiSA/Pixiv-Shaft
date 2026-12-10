package ceui.pixiv.services

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Settings
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.api.Client
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.chat.data.ChatDatabase
import ceui.pixiv.communication.CommunicationScope
import ceui.pixiv.db.EntityWrapper
import ceui.pixiv.events.AppEventBus
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.ui.bulk.ugoiraVariantChangeTopic
import ceui.pixiv.ui.discovery.DiscoverViewModel
import ceui.pixiv.ui.referral.ReferralRepository
import com.tencent.mmkv.MMKV
import java.lang.reflect.Proxy
import javax.inject.Inject
import org.junit.After
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * 校验 [ServicesModule] 补齐后的全部绑定：
 * - [ServicesProvider] 转手项严格返回同一进程级实例（不做二次包装或新建）；
 * - [AppDatabase] 全部 15 个 DAO 与 [ChatDatabase] / [ChatMessageDao] 均直接委托给对应库单例。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ServicesModuleTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var appDb: AppDatabase
    private lateinit var chatDb: ChatDatabase

    @Before
    fun setUp() {
        appDb = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        chatDb = Room.inMemoryDatabaseBuilder(app, ChatDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", appDb)
        ReflectionHelpers.setStaticField(ChatDatabase::class.java, "instance", chatDb)
    }

    @After
    fun tearDown() {
        AppDatabase.destroyInstance()
        appDb.close()
        ReflectionHelpers.setStaticField(ChatDatabase::class.java, "instance", null)
        chatDb.close()
    }

    @Test
    fun `appDatabase and all 15 DAOs resolve to the shared AppDatabase instance`() {
        assertSame(appDb, ServicesModule.appDatabase(app))
        assertSame(appDb.downloadQueueDao(), ServicesModule.downloadQueueDao(appDb))
        assertSame(appDb.downloadDao(), ServicesModule.downloadDao(appDb))
        assertSame(appDb.synonymDao(), ServicesModule.synonymDao(appDb))
        assertSame(appDb.searchDao(), ServicesModule.searchDao(appDb))
        assertSame(appDb.generalDao(), ServicesModule.generalDao(appDb))
        assertSame(appDb.discoveryDao(), ServicesModule.discoveryDao(appDb))
        assertSame(appDb.novelBookmarkDao(), ServicesModule.novelBookmarkDao(appDb))
        assertSame(appDb.novelAnnotationDao(), ServicesModule.novelAnnotationDao(appDb))
        assertSame(appDb.novelReadingStatsDao(), ServicesModule.novelReadingStatsDao(appDb))
        assertSame(appDb.dailyReadingStatsDao(), ServicesModule.dailyReadingStatsDao(appDb))
        assertSame(appDb.novelCustomThemeDao(), ServicesModule.novelCustomThemeDao(appDb))
        assertSame(appDb.novelCustomFontDao(), ServicesModule.novelCustomFontDao(appDb))
        assertSame(appDb.comicBookmarkDao(), ServicesModule.comicBookmarkDao(appDb))
        assertSame(appDb.bookmarkMirrorDao(), ServicesModule.bookmarkMirrorDao(appDb))
        assertSame(appDb.comicReadingStatsDao(), ServicesModule.comicReadingStatsDao(appDb))
    }

    @Test
    fun `chatDatabase and chatMessageDao resolve to the shared ChatDatabase instance`() {
        assertSame(chatDb, ServicesModule.chatDatabase(app))
        assertSame(chatDb.chatMessageDao(), ServicesModule.chatMessageDao(chatDb))
    }

    @Test
    fun `ServicesProvider bridges forward exact host instances`() {
        val scope = CommunicationScope()
        val topic = scope.ugoiraVariantChangeTopic()
        val bus = AppEventBus(scope)
        val wrapper = EntityWrapper(app)
        val mmkv = ReflectionHelpers.callConstructor(
            MMKV::class.java,
            ClassParameter.from(Long::class.javaPrimitiveType, 0L),
        )

        val provider = Proxy.newProxyInstance(
            ServicesProvider::class.java.classLoader,
            arrayOf(ServicesProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getEntityWrapper" -> wrapper
                "getPrefStore" -> mmkv
                "getCommunicationScope" -> scope
                "getAppEventBus" -> bus
                "getUgoiraVariantChangePublisher" -> topic.publisher
                "getUgoiraVariantChanges" -> topic.source
                "toString" -> "FakeServicesProvider"
                else -> error("unexpected ServicesProvider.${method.name}")
            }
        } as ServicesProvider

        val context: Context = object : ContextWrapper(app), ServicesProvider by provider {
            override fun getApplicationContext(): Context = this
        }

        assertSame(context, ServicesModule.servicesProvider(context))
        assertSame(wrapper, ServicesModule.entityWrapper(context))
        assertSame(mmkv, ServicesModule.prefStore(context))
        assertSame(bus, AppEventBus.fromOrNull(context))

        val providedScope = ServicesModule.communicationScope()
        val providedTopic = ServicesModule.ugoiraVariantChangeTopic(providedScope)
        assertSame(providedTopic.publisher, ServicesModule.ugoiraVariantChangePublisher(providedTopic))
        assertSame(providedTopic.source, ServicesModule.ugoiraVariantChanges(providedTopic))
        providedScope.close()
        scope.close()
    }

    @Test
    fun `core singletons and AppEventBus topic capabilities resolve through ServicesModule`() {
        val prevSettings = Shaft.sSettings
        try {
            val testSettings = Settings()
            Shaft.sSettings = testSettings

            assertSame(Client, ServicesModule.client())
            assertSame(SessionManager, ServicesModule.sessionManager())
            assertSame(ObjectPool, ServicesModule.objectPool())
            assertSame(FollowVisibility, ServicesModule.followVisibility())
            assertSame(testSettings, ServicesModule.settingsProvider().current())

            val scope = CommunicationScope()
            val bus = AppEventBus(scope)
            assertSame(bus.bookmarkFilters, ServicesModule.bookmarkFilters(bus))
            assertSame(bus.bookmarkFilterPublisher, ServicesModule.bookmarkFilterPublisher(bus))
            assertSame(bus.contentReactions, ServicesModule.contentReactions(bus))
            assertSame(bus.contentReactionPublisher, ServicesModule.contentReactionPublisher(bus))
            assertSame(bus.watchLaterChanges, ServicesModule.watchLaterChanges(bus))
            assertSame(bus.watchLaterChangePublisher, ServicesModule.watchLaterChangePublisher(bus))
            assertSame(bus.discoveryProfileReady, ServicesModule.discoveryProfileReady(bus))
            assertSame(bus.discoveryProfileReadyPublisher, ServicesModule.discoveryProfileReadyPublisher(bus))
            assertSame(bus.downloadFinished, ServicesModule.downloadFinished(bus))
            assertSame(bus.downloadFinishedPublisher, ServicesModule.downloadFinishedPublisher(bus))
            assertSame(bus.r18FilterChanges, ServicesModule.r18FilterChanges(bus))
            assertSame(bus.r18FilterChangePublisher, ServicesModule.r18FilterChangePublisher(bus))
            assertSame(bus.feedDetailSync, ServicesModule.feedDetailSync(bus))
            assertSame(bus.feedDetailSyncPublisher, ServicesModule.feedDetailSyncPublisher(bus))
            scope.close()
        } finally {
            Shaft.sSettings = prevSettings
        }
    }

    @Test
    fun `cold-start and ViewModel Inject constructors keep PixshaftApi behind Provider`() {
        val repoInjectCtor = ReferralRepository::class.java.constructors.single {
            it.isAnnotationPresent(Inject::class.java)
        }
        assertTrue(
            "ReferralRepository must inject Provider<PixshaftApi> to avoid building OkHttp/Retrofit during Shaft.onCreate",
            repoInjectCtor.parameterTypes.none { it == PixshaftApi::class.java },
        )

        val discoverInjectCtor = DiscoverViewModel::class.java.constructors.single {
            it.isAnnotationPresent(Inject::class.java)
        }
        assertTrue(
            "DiscoverViewModel must inject Provider<PixshaftApi> to avoid main-thread OkHttp/Retrofit construction",
            discoverInjectCtor.parameterTypes.none { it == PixshaftApi::class.java },
        )
        assertTrue(
            "DiscoverViewModel must inject Provider<ArtlistApi> to avoid main-thread OkHttp/Retrofit construction",
            discoverInjectCtor.parameterTypes.none { it == ceui.pixiv.ui.artlist.ArtlistApi::class.java },
        )
    }
}
