package ceui.pixiv.ui.user

import ceui.lisa.models.ObjectSpec
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPagingPolicy
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.NovelFeedItem

internal fun SettingsProvider.isUserWorksBookmarkFilterEnabled(): Boolean =
    current()?.isFilterUserWorksBookmarked == true

internal fun FeedSource<String>.withUserWorksBookmarkPaging(
    settingsProvider: SettingsProvider,
): FeedSource<String> =
    object : FeedSource<String> by this {
        override fun pagingPolicy(): FeedPagingPolicy =
            this@withUserWorksBookmarkPaging.pagingPolicy().copy(
                pauseAfterHiddenPages = settingsProvider.isUserWorksBookmarkFilterEnabled(),
            )
    }

/** 从设置返回时若当前页刚被藏空，主动翻页，因为已经没有卡片能触发预取。 */
internal fun FeedViewModel<String>.syncUserWorksBookmarkFilter(
    settingsProvider: SettingsProvider,
    applyVisibility: ((FeedItem) -> FeedItem) -> Boolean,
    preferPool: Boolean = false,
) {
    val enabled = settingsProvider.isUserWorksBookmarkFilterEnabled()
    if (applyVisibility { it.withUserWorksBookmarkFilter(enabled, preferPool) } && !uiState.value.hasVisibleItems) {
        loadMore()
    }
}

/** 保留原条目，让空页追载和关掉开关后恢复列表都沿用 feeds 的显隐逻辑。 */
internal fun List<FeedItem>.markBookmarkedUserWorksHidden(
    settingsProvider: SettingsProvider,
    preferPool: Boolean = false,
): List<FeedItem> {
    if (!settingsProvider.isUserWorksBookmarkFilterEnabled()) return this
    return map { it.withUserWorksBookmarkFilter(enabled = true, preferPool = preferPool) }
}

internal fun FeedItem.withUserWorksBookmarkFilter(enabled: Boolean, preferPool: Boolean = false): FeedItem =
    when (this) {
        is IllustFeedItem -> withHidden(enabled && illust.isBookmarkedForUserWorks(preferPool))
        is NovelFeedItem -> withHidden(enabled && novel.isBookmarkedForUserWorks(preferPool))
        else -> this
    }

/** 网页精简作品和缓存优先使用当前帐号在池里的已知状态，未知状态保留条目。 */
private fun Illust.isBookmarkedForUserWorks(preferPool: Boolean): Boolean {
    val current = if ((preferPool || is_bookmarked == null) && ObjectPool.isIllustViewerStateTrusted(id)) {
        ObjectPool.current<Illust>(id)?.is_bookmarked
    } else null
    return (current ?: is_bookmarked) == true
}

private fun Novel.isBookmarkedForUserWorks(preferPool: Boolean): Boolean {
    val current = if ((preferPool || is_bookmarked == null) && ObjectPool.isViewerStateTrusted(id, ObjectSpec.KNovel)) {
        ObjectPool.current<Novel>(id)?.is_bookmarked
    } else null
    return (current ?: is_bookmarked) == true
}
