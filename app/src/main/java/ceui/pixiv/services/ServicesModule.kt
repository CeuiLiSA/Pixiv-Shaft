package ceui.pixiv.services

import android.content.Context
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.MergedSeriesExportDao
import ceui.lisa.database.ComicBookmarkDao
import ceui.lisa.database.ComicReadingStatsDao
import ceui.lisa.database.DailyReadingStatsDao
import ceui.lisa.database.DownloadDao
import ceui.lisa.database.NovelAnnotationDao
import ceui.lisa.database.NovelBookmarkDao
import ceui.lisa.database.NovelCustomFontDao
import ceui.lisa.database.NovelCustomThemeDao
import ceui.lisa.database.NovelReadingStatsDao
import ceui.lisa.database.SearchDao
import ceui.lisa.utils.Settings
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.api.API
import ceui.pixiv.api.Client
import ceui.pixiv.api.ComicApi
import ceui.pixiv.api.FanboxApi
import ceui.pixiv.api.MoonAPI
import ceui.pixiv.api.PixivWebApi
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.chat.data.ChatDatabase
import ceui.pixiv.chat.data.ChatMessageDao
import ceui.pixiv.communication.CommunicationScope
import ceui.pixiv.communication.EventPublisher
import ceui.pixiv.communication.EventSource
import ceui.pixiv.communication.EventTopic
import ceui.pixiv.community.CommunityApi
import ceui.pixiv.community.CommunityPlazaApi
import ceui.pixiv.db.DiscoveryDao
import ceui.pixiv.db.EntityWrapper
import ceui.pixiv.db.GeneralDao
import ceui.pixiv.db.folder.UserFolderApi
import ceui.pixiv.db.folder.UserFolderDao
import ceui.pixiv.db.mirror.BookmarkMirrorDao
import ceui.pixiv.db.mirror.FollowingArtistProfileDao
import ceui.pixiv.db.queue.DownloadQueueDao
import ceui.pixiv.db.synonym.SynonymDao
import ceui.pixiv.events.AppEventBus
import ceui.pixiv.events.BookmarkFilterChanged
import ceui.pixiv.events.ContentReactionChanged
import ceui.pixiv.events.DiscoveryProfileReady
import ceui.pixiv.events.DownloadFinished
import ceui.pixiv.events.FeedDetailSyncEvent
import ceui.pixiv.events.R18FilterChanged
import ceui.pixiv.events.WatchLaterChanged
import ceui.pixiv.plaza.PlazaApi
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.MediaApi
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.ui.artlist.ArtlistApi
import ceui.pixiv.ui.bulk.UgoiraVariantChanged
import ceui.pixiv.ui.bulk.ugoiraVariantChangeTopic
import com.google.gson.Gson
import com.tencent.mmkv.MMKV
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** 运行期只读设置访问缝：替代直接静态读 `Shaft.sSettings`，便于服务构造注入与单测替换。 */
fun interface SettingsProvider {
    fun current(): Settings?
}

/**
 * Hilt 图里**不能**靠 `@Inject constructor` 自己建出来的那几样。
 *
 * [ServicesProvider] 里的服务大多已是 `@Singleton` + `@Inject constructor`，由 Hilt 直接构造，
 * 不在这里登记（再登记一遍就是重复绑定）。这里统一收编：
 * - [CommunicationScope] 与动图变体 [EventTopic] 由本 Module 以 `@Singleton` 正向构造，
 *   再注入回 [ceui.lisa.activities.Shaft]（不再反向经 `appServices()` 回拉）；
 * - 仍由 [ceui.lisa.activities.Shaft] 在 onCreate 特定时序手工初始化的对象
 *   （[EntityWrapper]、[MMKV]），只转手、不加 `@Singleton`——单例语义由 Shaft 保证；
 * - 进程级核心对象（[Client] / 各 API、`SessionManager`、[ObjectPool]、[FollowVisibility]、
 *   [SettingsProvider]、[ServicesProvider]）及 [AppEventBus] 的类型化事件收发能力；
 * - Room：库与 DAO 由 Room 生成，没法加 `@Inject`。
 */
@Module
@InstallIn(SingletonComponent::class)
object ServicesModule {

    @Provides
    fun servicesProvider(@ApplicationContext context: Context): ServicesProvider =
        context.appServices()

    @Provides
    fun entityWrapper(@ApplicationContext context: Context): EntityWrapper =
        context.appServices().entityWrapper

    @Provides
    fun prefStore(@ApplicationContext context: Context): MMKV =
        context.appServices().prefStore

    @Provides
    @Singleton
    fun communicationScope(): CommunicationScope = CommunicationScope()

    @Provides
    @Singleton
    fun ugoiraVariantChangeTopic(scope: CommunicationScope): EventTopic<UgoiraVariantChanged> =
        scope.ugoiraVariantChangeTopic()

    @Provides
    fun ugoiraVariantChangePublisher(
        topic: EventTopic<UgoiraVariantChanged>,
    ): EventPublisher<UgoiraVariantChanged> = topic.publisher

    @Provides
    fun ugoiraVariantChanges(
        topic: EventTopic<UgoiraVariantChanged>,
    ): EventSource<UgoiraVariantChanged> = topic.source

    // ── 核心进程级单例收编进 Hilt 图（消除业务层对顶层 object / Shaft 静态字段的直接依赖） ──

    @Provides
    fun client(): Client = Client

    /** 不加 @Singleton：直连开关切换触发 [Client.reset] 后，经 `Provider<API>` 总能拿到最新实例。 */
    @Provides
    fun appApi(): API = Client.appApi

    @Provides
    fun pixivWebApi(): PixivWebApi = Client.webApi

    @Provides
    fun comicApi(): ComicApi = Client.comicApi

    @Provides
    fun fanboxApi(): FanboxApi = Client.fanboxApi

    @Provides
    fun moonApi(): MoonAPI = Client.moonAPI

    @Provides
    fun pixshaftApi(): PixshaftApi = Client.pixshaft

    @Provides
    fun artlistApi(): ArtlistApi = Client.artlists

    @Provides
    fun userFolderApi(): UserFolderApi = Client.folders

    @Provides
    fun communityApi(): CommunityApi = Client.community

    @Provides
    fun plazaApi(): PlazaApi = Client.plazaAPI

    @Provides
    fun communityPlazaApi(): CommunityPlazaApi = Client.communityPlaza

    @Provides
    fun mediaApi(): MediaApi = Client.mediaAPI

    @Provides
    fun sessionManager(): SessionManager = SessionManager

    @Provides
    fun authSessionManager(): AuthSessionManager = AuthSessionManager

    @Provides
    fun objectPool(): ObjectPool = ObjectPool

    @Provides
    fun followVisibility(): FollowVisibility = FollowVisibility

    @Provides
    @Singleton
    fun settingsProvider(): SettingsProvider = SettingsProvider { Shaft.sSettings }

    @Provides
    @Singleton
    fun gson(): Gson = Shaft.sGson ?: Gson()

    // ── AppEventBus 类型化事件收发能力（按读 / 写最小权限注入） ────────────────────

    @Provides
    fun bookmarkFilters(bus: AppEventBus): EventSource<BookmarkFilterChanged> = bus.bookmarkFilters

    @Provides
    fun bookmarkFilterPublisher(bus: AppEventBus): EventPublisher<BookmarkFilterChanged> =
        bus.bookmarkFilterPublisher

    @Provides
    fun contentReactions(bus: AppEventBus): EventSource<ContentReactionChanged> = bus.contentReactions

    @Provides
    fun contentReactionPublisher(bus: AppEventBus): EventPublisher<ContentReactionChanged> =
        bus.contentReactionPublisher

    @Provides
    fun watchLaterChanges(bus: AppEventBus): EventSource<WatchLaterChanged> = bus.watchLaterChanges

    @Provides
    fun watchLaterChangePublisher(bus: AppEventBus): EventPublisher<WatchLaterChanged> =
        bus.watchLaterChangePublisher

    @Provides
    fun discoveryProfileReady(bus: AppEventBus): EventSource<DiscoveryProfileReady> =
        bus.discoveryProfileReady

    @Provides
    fun discoveryProfileReadyPublisher(bus: AppEventBus): EventPublisher<DiscoveryProfileReady> =
        bus.discoveryProfileReadyPublisher

    @Provides
    fun downloadFinished(bus: AppEventBus): EventSource<DownloadFinished> = bus.downloadFinished

    @Provides
    fun downloadFinishedPublisher(bus: AppEventBus): EventPublisher<DownloadFinished> =
        bus.downloadFinishedPublisher

    @Provides
    fun r18FilterChanges(bus: AppEventBus): EventSource<R18FilterChanged> = bus.r18FilterChanges

    @Provides
    fun r18FilterChangePublisher(bus: AppEventBus): EventPublisher<R18FilterChanged> =
        bus.r18FilterChangePublisher

    @Provides
    fun feedDetailSync(bus: AppEventBus): EventSource<FeedDetailSyncEvent> = bus.feedDetailSync

    @Provides
    fun feedDetailSyncPublisher(bus: AppEventBus): EventPublisher<FeedDetailSyncEvent> =
        bus.feedDetailSyncPublisher

    /**
     * 只转手：[AppDatabase.getAppDatabase] 自己持有进程单例。首次调用会建库，
     * 注入方想保持懒加载就用 `dagger.Lazy<…Dao>`。
     */
    @Provides
    fun appDatabase(@ApplicationContext context: Context): AppDatabase =
        AppDatabase.getAppDatabase(context)

    @Provides
    fun downloadQueueDao(db: AppDatabase): DownloadQueueDao = db.downloadQueueDao()

    /** 已完成 tab 的作品数要查 illust_download_table。 */
    @Provides
    fun downloadDao(db: AppDatabase): DownloadDao = db.downloadDao()

    @Provides
    fun synonymDao(db: AppDatabase): SynonymDao = db.synonymDao()

    @Provides
    fun searchDao(db: AppDatabase): SearchDao = db.searchDao()

    @Provides
    fun generalDao(db: AppDatabase): GeneralDao = db.generalDao()

    @Provides
    fun discoveryDao(db: AppDatabase): DiscoveryDao = db.discoveryDao()

    @Provides
    fun novelBookmarkDao(db: AppDatabase): NovelBookmarkDao = db.novelBookmarkDao()

    @Provides
    fun mergedSeriesExportDao(db: AppDatabase): MergedSeriesExportDao = db.mergedSeriesExportDao()

    @Provides
    fun novelAnnotationDao(db: AppDatabase): NovelAnnotationDao = db.novelAnnotationDao()

    @Provides
    fun novelReadingStatsDao(db: AppDatabase): NovelReadingStatsDao = db.novelReadingStatsDao()

    @Provides
    fun dailyReadingStatsDao(db: AppDatabase): DailyReadingStatsDao = db.dailyReadingStatsDao()

    @Provides
    fun novelCustomThemeDao(db: AppDatabase): NovelCustomThemeDao = db.novelCustomThemeDao()

    @Provides
    fun novelCustomFontDao(db: AppDatabase): NovelCustomFontDao = db.novelCustomFontDao()

    @Provides
    fun comicBookmarkDao(db: AppDatabase): ComicBookmarkDao = db.comicBookmarkDao()

    @Provides
    fun bookmarkMirrorDao(db: AppDatabase): BookmarkMirrorDao = db.bookmarkMirrorDao()

    @Provides
    fun followingArtistProfileDao(db: AppDatabase): FollowingArtistProfileDao =
        db.followingArtistProfileDao()

    @Provides
    fun userFolderDao(db: AppDatabase): UserFolderDao =
        db.userFolderDao()

    @Provides
    fun comicReadingStatsDao(db: AppDatabase): ComicReadingStatsDao = db.comicReadingStatsDao()

    /**
     * 只转手：[ChatDatabase.getInstance] 自己持有进程单例；注入方想延迟开库用 `dagger.Lazy<ChatMessageDao>`。
     */
    @Provides
    fun chatDatabase(@ApplicationContext context: Context): ChatDatabase =
        ChatDatabase.getInstance(context)

    @Provides
    fun chatMessageDao(db: ChatDatabase): ChatMessageDao = db.chatMessageDao()
}
