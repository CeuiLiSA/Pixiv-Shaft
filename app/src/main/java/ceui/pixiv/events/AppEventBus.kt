package ceui.pixiv.events

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.lisa.database.DownloadEntity
import ceui.lisa.model.ListIllust
import ceui.pixiv.communication.CommunicationScope
import ceui.pixiv.communication.EventPublisher
import ceui.pixiv.communication.EventSource
import ceui.pixiv.communication.EventTopicConfig
import ceui.pixiv.services.ServicesProvider
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 进程内跨页面类型化事件总线（基于 `:communication` 的 [CommunicationScope] / [EventTopic]），
 * 全面替代已废弃的 `LocalBroadcastManager`。
 *
 * 约定：
 * - 发布端 [EventPublisher.tryPublish] 线程安全、非阻塞，可在主线程或 IO 线程直接调用；
 * - 订阅端 [EventSource.events] 在 `viewLifecycleOwner.lifecycleScope` / `lifecycleScope` 中收集，
 *   自动切回主线程并随生命周期销毁取消，无需手工 unregister。
 */
@Singleton
class AppEventBus @Inject constructor(
    scope: CommunicationScope,
) {
    // 页面深层浏览栈（MainActivity + 多层 UActivity / VActivity / SearchActivity）会同时
    // 持有大量存活的 viewLifecycleOwner 订阅；DefaultEventTopic 按实际订阅数按需分配，
    // 适当放宽上限避免正常深栈浏览触碰 SubscriptionCapacityException。
    private val bookmarkFilterTopic = scope.eventTopic<BookmarkFilterChanged>(
        EventTopicConfig(debugName = "bookmark-filters", bufferCapacity = 64, maxSubscribers = 512),
    )
    private val contentReactionTopic = scope.eventTopic<ContentReactionChanged>(
        EventTopicConfig(debugName = "content-reactions", bufferCapacity = 128, maxSubscribers = 2048),
    )
    private val watchLaterTopic = scope.eventTopic<WatchLaterChanged>(
        EventTopicConfig(debugName = "watch-later-changes", bufferCapacity = 64, maxSubscribers = 512),
    )
    private val discoveryProfileReadyTopic = scope.eventTopic<DiscoveryProfileReady>(
        EventTopicConfig(debugName = "discovery-profile-ready", bufferCapacity = 16, maxSubscribers = 256),
    )
    private val downloadFinishedTopic = scope.eventTopic<DownloadFinished>(
        EventTopicConfig(debugName = "download-finished", bufferCapacity = 128, maxSubscribers = 1024),
    )
    private val r18FilterTopic = scope.eventTopic<R18FilterChanged>(
        EventTopicConfig(debugName = "r18-filter-changes", bufferCapacity = 32, maxSubscribers = 1024),
    )
    private val feedDetailSyncTopic = scope.eventTopic<FeedDetailSyncEvent>(
        EventTopicConfig(debugName = "feed-detail-sync", bufferCapacity = 128, maxSubscribers = 1024),
    )

    val bookmarkFilters: EventSource<BookmarkFilterChanged> get() = bookmarkFilterTopic.source
    val bookmarkFilterPublisher: EventPublisher<BookmarkFilterChanged> get() = bookmarkFilterTopic.publisher

    val contentReactions: EventSource<ContentReactionChanged> get() = contentReactionTopic.source
    val contentReactionPublisher: EventPublisher<ContentReactionChanged> get() = contentReactionTopic.publisher

    val watchLaterChanges: EventSource<WatchLaterChanged> get() = watchLaterTopic.source
    val watchLaterChangePublisher: EventPublisher<WatchLaterChanged> get() = watchLaterTopic.publisher

    val discoveryProfileReady: EventSource<DiscoveryProfileReady> get() = discoveryProfileReadyTopic.source
    val discoveryProfileReadyPublisher: EventPublisher<DiscoveryProfileReady> get() = discoveryProfileReadyTopic.publisher

    val downloadFinished: EventSource<DownloadFinished> get() = downloadFinishedTopic.source
    val downloadFinishedPublisher: EventPublisher<DownloadFinished> get() = downloadFinishedTopic.publisher

    val r18FilterChanges: EventSource<R18FilterChanged> get() = r18FilterTopic.source
    val r18FilterChangePublisher: EventPublisher<R18FilterChanged> get() = r18FilterTopic.publisher

    val feedDetailSync: EventSource<FeedDetailSyncEvent> get() = feedDetailSyncTopic.source
    val feedDetailSyncPublisher: EventPublisher<FeedDetailSyncEvent> get() = feedDetailSyncTopic.publisher

    // ── Java 友好便捷入口 ────────────────────────────────────────────────────

    fun publishBookmarkFilter(event: BookmarkFilterChanged) {
        bookmarkFilterPublisher.tryPublish(event)
    }

    fun publishReaction(event: ContentReactionChanged) {
        contentReactionPublisher.tryPublish(event)
    }

    fun publishWatchLaterChanged(entityType: Int) {
        watchLaterChangePublisher.tryPublish(WatchLaterChanged(entityType))
    }

    fun publishDiscoveryProfileReady() {
        discoveryProfileReadyPublisher.tryPublish(DiscoveryProfileReady)
    }

    fun publishDownloadFinished(entity: DownloadEntity?) {
        downloadFinishedPublisher.tryPublish(DownloadFinished(entity))
    }

    fun publishR18FilterChanged() {
        r18FilterChangePublisher.tryPublish(R18FilterChanged)
    }

    fun publishFeedAppendPage(pageUuid: String?, listIllust: ListIllust) {
        feedDetailSyncPublisher.tryPublish(FeedDetailSyncEvent.AppendPage(pageUuid, listIllust))
    }

    fun publishFeedScrollToPosition(pageUuid: String?, index: Int, illustId: Long) {
        feedDetailSyncPublisher.tryPublish(FeedDetailSyncEvent.ScrollToPosition(pageUuid, index, illustId))
    }

    fun publishFeedAppendRelated(anchorIllustId: Long, pageUuid: String?, listIllust: ListIllust) {
        feedDetailSyncPublisher.tryPublish(
            FeedDetailSyncEvent.AppendRelated(anchorIllustId, pageUuid, listIllust),
        )
    }

    fun observeDiscoveryProfileReady(owner: LifecycleOwner, onReady: Runnable) {
        owner.lifecycleScope.launch {
            discoveryProfileReady.events.collect { onReady.run() }
        }
    }

    companion object {
        @JvmStatic
        fun fromOrNull(context: Context?): AppEventBus? {
            val provider = context?.applicationContext as? ServicesProvider ?: return null
            return runCatching { provider.appEventBus }.getOrNull()
        }
    }
}

sealed interface BookmarkFilterChanged {
    val tag: String?
    val starType: String

    data class Illust(override val tag: String?, override val starType: String) : BookmarkFilterChanged
    data class Novel(override val tag: String?, override val starType: String) : BookmarkFilterChanged
}

sealed interface ContentReactionChanged {
    val id: Long
    val active: Boolean

    data class IllustBookmark(override val id: Long, override val active: Boolean) : ContentReactionChanged
    data class NovelBookmark(override val id: Long, override val active: Boolean) : ContentReactionChanged
    data class UserFollow(override val id: Long, override val active: Boolean) : ContentReactionChanged
}

data class WatchLaterChanged(val entityType: Int)

data object DiscoveryProfileReady

data class DownloadFinished(val entity: DownloadEntity?)

data object R18FilterChanged

sealed interface FeedDetailSyncEvent {
    data class AppendPage(val pageUuid: String?, val listIllust: ListIllust) : FeedDetailSyncEvent
    data class ScrollToPosition(val pageUuid: String?, val index: Int, val illustId: Long) : FeedDetailSyncEvent
    data class AppendRelated(
        val anchorIllustId: Long,
        val pageUuid: String?,
        val listIllust: ListIllust,
    ) : FeedDetailSyncEvent
}

fun Context.appEventBusOrNull(): AppEventBus? = AppEventBus.fromOrNull(this)
