package ceui.pixiv.ui.prime

import android.content.Context
import android.os.Bundle
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.AI_ONLY
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.NOVEL_LENGTH_LONG
import ceui.pixiv.ui.recommend.NOVEL_LENGTH_MEDIUM
import ceui.pixiv.ui.recommend.NOVEL_LENGTH_SHORT
import ceui.pixiv.ui.recommend.RankType
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.EntryPointAccessors

/** 获取当前用户的实时 4 档身份（guest / free / pro / max），供珍藏页所有埋点复用。 */
internal fun PlanEntitlements.currentCorpusUserTier(): Analytics.UserTier =
    Analytics.userTierOf(currentTier(), SessionManager.isLoggedIn)

/** 若 [route] 当前处于免费预览门控态，返回其预览条目上限；未受门控则返回 null。 */
internal fun activeCorpusPreviewLimit(
    route: TemplateRoute?,
    entitlements: PlanEntitlements,
): Int? {
    if (route == null || !isRankPreviewGated(route, entitlements)) return null
    return DiscoverRankPolicy.specOf(route)?.previewLimit
}

/** 供无 Fragment 持有的自定义 View 通过 Hilt SingletonComponent EntryPoint 上报珍藏入口点击。 */
internal fun trackCorpusEntryFromContext(
    context: Context,
    entry: Analytics.CorpusEntry,
    scope: Analytics.CorpusScope,
) {
    val ep = runCatching {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            CorpusTopicGate.CorpusTopicGateEntryPoint::class.java,
        )
    }.getOrNull() ?: return
    ep.analytics().corpusEntry(
        entry = entry,
        scope = scope,
        currentTier = ep.planEntitlements().currentCorpusUserTier(),
    )
}

internal fun CorpusHubTab.toAnalyticsScope(): Analytics.CorpusScope = when (this) {
    CorpusHubTab.EXPLORE -> Analytics.CorpusScope.EXPLORE
    CorpusHubTab.CHANNELS -> Analytics.CorpusScope.CHANNELS
    CorpusHubTab.TAGS -> Analytics.CorpusScope.TAGS
    CorpusHubTab.STATS -> Analytics.CorpusScope.STATS
}

internal fun CorpusSearchScope.toAnalyticsScope(): Analytics.CorpusScope = when (this) {
    CorpusSearchScope.WORKS -> Analytics.CorpusScope.WORKS
    CorpusSearchScope.ARTISTS -> Analytics.CorpusScope.ARTISTS
    CorpusSearchScope.CORPUS -> Analytics.CorpusScope.CORPUS
}

internal fun CorpusWorksQuery.toAnalyticsScope(): Analytics.CorpusScope = when (selector) {
    is CorpusSelector.All -> Analytics.CorpusScope.EXPLORE
    is CorpusSelector.Tag -> Analytics.CorpusScope.TAG_DETAIL
    is CorpusSelector.Artist -> Analytics.CorpusScope.ARTIST_WORKS
    is CorpusSelector.Keyword -> Analytics.CorpusScope.CORPUS
}

internal fun CorpusWorkKind.toFilterValue(): Analytics.CorpusFilterValue = when (this) {
    CorpusWorkKind.ILLUST -> Analytics.CorpusFilterValue.ILLUST
    CorpusWorkKind.NOVEL -> Analytics.CorpusFilterValue.NOVEL
}

internal fun CorpusWorkSort.toFilterValue(): Analytics.CorpusFilterValue = when (this) {
    CorpusWorkSort.ROAM -> Analytics.CorpusFilterValue.ROAM
    CorpusWorkSort.POPULAR -> Analytics.CorpusFilterValue.POPULAR
    CorpusWorkSort.NEW -> Analytics.CorpusFilterValue.NEW
    CorpusWorkSort.SHELF -> Analytics.CorpusFilterValue.SHELF
}

internal fun minBookmarksToFilterValue(minBookmarks: Int): Analytics.CorpusFilterValue = when {
    minBookmarks <= 0 -> Analytics.CorpusFilterValue.BM_ANY
    minBookmarks <= 1_000 -> Analytics.CorpusFilterValue.BM_1K
    minBookmarks <= 5_000 -> Analytics.CorpusFilterValue.BM_5K
    minBookmarks <= 10_000 -> Analytics.CorpusFilterValue.BM_10K
    else -> Analytics.CorpusFilterValue.BM_30K
}

internal fun v2WorkTypeToFilterValue(workType: String): Analytics.CorpusFilterValue = when (workType) {
    RankType.MANGA -> Analytics.CorpusFilterValue.MANGA
    RankType.NOVEL -> Analytics.CorpusFilterValue.NOVEL
    else -> Analytics.CorpusFilterValue.ILLUST
}

internal fun v2WorkTypeToSubmode(workType: String): Analytics.CorpusSearchSubmode = when (workType) {
    RankType.MANGA -> Analytics.CorpusSearchSubmode.MANGA
    RankType.NOVEL -> Analytics.CorpusSearchSubmode.NOVEL
    else -> Analytics.CorpusSearchSubmode.ILLUST
}

internal fun v2AiToFilterValue(ai: String?): Analytics.CorpusFilterValue = when (ai) {
    "exclude" -> Analytics.CorpusFilterValue.EXCLUDE
    AI_ONLY -> Analytics.CorpusFilterValue.ONLY
    else -> Analytics.CorpusFilterValue.ALL
}

internal fun v2LengthToFilterValue(length: String?): Analytics.CorpusFilterValue = when (length) {
    NOVEL_LENGTH_SHORT -> Analytics.CorpusFilterValue.SHORT
    NOVEL_LENGTH_MEDIUM -> Analytics.CorpusFilterValue.MEDIUM
    NOVEL_LENGTH_LONG -> Analytics.CorpusFilterValue.LONG
    else -> Analytics.CorpusFilterValue.ALL
}

internal fun artistSortToFilterValue(sort: String): Analytics.CorpusFilterValue =
    if (sort == "avg") Analytics.CorpusFilterValue.AVG else Analytics.CorpusFilterValue.TOTAL

internal fun artistSortToSubmode(sort: String): Analytics.CorpusSearchSubmode =
    if (sort == "avg") Analytics.CorpusSearchSubmode.AVG else Analytics.CorpusSearchSubmode.TOTAL

internal fun corpusModeToFilterValue(mode: CorpusSearchSelectorMode): Analytics.CorpusFilterValue =
    if (mode == CorpusSearchSelectorMode.TAG) Analytics.CorpusFilterValue.TAG else Analytics.CorpusFilterValue.KEYWORD

internal fun corpusModeToSubmode(mode: CorpusSearchSelectorMode): Analytics.CorpusSearchSubmode =
    if (mode == CorpusSearchSelectorMode.TAG) Analytics.CorpusSearchSubmode.TAG else Analytics.CorpusSearchSubmode.KEYWORD

internal fun PersonalTopicSourceKind.toChannelMethod(): Analytics.CorpusChannelMethod = when (this) {
    PersonalTopicSourceKind.PINNED -> Analytics.CorpusChannelMethod.PINNED
    PersonalTopicSourceKind.RECENT_SEARCH -> Analytics.CorpusChannelMethod.RECENT_SEARCH
    PersonalTopicSourceKind.PROFILE -> Analytics.CorpusChannelMethod.PROFILE
}

internal fun corpusQueryTermCount(raw: String): Int {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return 0
    return trimmed.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
}

/**
 * 追踪珍藏数据流的首屏结果质量（`corpus_feed_result`）：
 * - 按 `FeedUiState.refreshGeneration` 去重，翻页追加、收藏回写或转屏重建绝不重复上报；
 * - 仅在网络首屏真实落定（`hasLoadedOnce && refresh is Idle && !itemsFromCache`）时上报一次；
 * - 当处于免费预览门控态（[previewLimit] != null）时，与 [DiscoverRankPolicy.sliceForPreview] 同口径：
 *   仅在确实发生截断或仍有下一页时判定 `PREVIEW` 并按展示上限裁剪 `item_count`，稀疏列表直接记 `OK`；
 * - 结论优先级：`LOCKED` > `EMPTY` > `INCOMPLETE` > `PREVIEW` > `OK`。
 */
internal class CorpusFeedResultReporter {
    private var lastReportedGeneration: Int = 0

    fun restoreState(savedInstanceState: Bundle?, key: String = STATE_KEY) {
        if (savedInstanceState != null) {
            lastReportedGeneration = savedInstanceState.getInt(key, 0)
        }
    }

    fun saveState(outState: Bundle, key: String = STATE_KEY) {
        outState.putInt(key, lastReportedGeneration)
    }

    fun onStateCommitted(
        analytics: Analytics,
        scope: Analytics.CorpusScope,
        submode: Analytics.CorpusSearchSubmode,
        state: FeedUiState,
        contentCount: Int,
        isLocked: Boolean,
        previewLimit: Int? = null,
        isIncomplete: Boolean = false,
        currentTier: Analytics.UserTier,
    ) {
        if (!state.hasLoadedOnce || state.refresh !is LoadState.Idle || state.itemsFromCache) return
        if (state.refreshGeneration <= lastReportedGeneration) return
        lastReportedGeneration = state.refreshGeneration

        val safeCount = contentCount.coerceAtLeast(0)
        val displayedCount: Int
        val truncatedByPreview: Boolean
        if (previewLimit != null && previewLimit > 0 && safeCount > 0) {
            val truncated = safeCount > previewLimit
            displayedCount = minOf(safeCount, previewLimit)
            truncatedByPreview = !state.reachedEnd || truncated
        } else {
            displayedCount = safeCount
            truncatedByPreview = false
        }

        val result = when {
            isLocked && displayedCount == 0 -> Analytics.CorpusFeedResult.LOCKED
            displayedCount == 0 -> Analytics.CorpusFeedResult.EMPTY
            isIncomplete -> Analytics.CorpusFeedResult.INCOMPLETE
            truncatedByPreview -> Analytics.CorpusFeedResult.PREVIEW
            else -> Analytics.CorpusFeedResult.OK
        }
        analytics.corpusFeedResult(
            scope = scope,
            result = result,
            submode = submode,
            itemCount = displayedCount,
            currentTier = currentTier,
        )
    }

    companion object {
        private const val STATE_KEY = "corpus_feed_result_reported_gen"
    }
}

private val WHITESPACE_REGEX = Regex("\\s+")
