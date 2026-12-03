package ceui.pixiv.ui.common

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.pixiv.events.ContentReactionChanged
import ceui.pixiv.events.appEventBusOrNull
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedViewModel
import kotlinx.coroutines.launch

/**
 * 「收藏 / 关注态在别处被改了 → 经 `:communication` 事件回流本列表」的通用协作件。
 *
 * 替代旧的三条 `LocalBroadcastManager` 广播（`LIKED_ILLUST` / `LIKED_NOVEL` / `LIKED_USER`），
 * 载荷升级为强类型 [ContentReactionChanged] 与完整 `Long` id。
 *
 * [transform] 必须幂等：本页自己发起的收藏会把事件绕回自己，回流时条目往往已是目标态
 * （`withBookmarked` / `withFollowed` 在无变化时原样返回，[FeedViewModel.updateItems] 也就不会
 * 制造无谓的重绑）。
 *
 * 生命周期随 `viewLifecycleOwner.lifecycleScope`：列表在详情页背后（STOPPED）照常更新，
 * DESTROYED 时协程自动取消，调用方无需手工清理。
 */
class FeedLikeSync<T : FeedItem, E : ContentReactionChanged>(
    private val feedViewModel: FeedViewModel<*>,
    private val eventClass: Class<E>,
    private val itemClass: Class<T>,
    /** 条目对应的作品 / 画师 id，用于与事件里的 id 匹配。 */
    private val idOf: (T) -> Long?,
    /** 命中条目的新状态（必须幂等，见类文档）。 */
    private val transform: (item: T, liked: Boolean) -> T,
) {

    fun bind(context: Context, viewLifecycleOwner: LifecycleOwner) {
        val reactions = context.appEventBusOrNull()?.contentReactions ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            reactions.events.collect { event ->
                if (!eventClass.isInstance(event)) return@collect
                feedViewModel.updateItems(itemClass) { item ->
                    if (idOf(item) == event.id) transform(item, event.active) else item
                }
            }
        }
    }
}

/** [FeedLikeSync] 的 reified 便捷构造：`feedLikeSync<NovelFeedItem, ContentReactionChanged.NovelBookmark>(...)`。 */
inline fun <reified T : FeedItem, reified E : ContentReactionChanged> feedLikeSync(
    feedViewModel: FeedViewModel<*>,
    noinline idOf: (T) -> Long?,
    noinline transform: (item: T, liked: Boolean) -> T,
): FeedLikeSync<T, E> = FeedLikeSync(feedViewModel, E::class.java, T::class.java, idOf, transform)
