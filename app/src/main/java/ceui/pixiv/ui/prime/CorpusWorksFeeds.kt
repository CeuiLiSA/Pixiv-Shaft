package ceui.pixiv.ui.prime

import android.os.Bundle
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.utils.DensityUtil
import ceui.lisa.view.SpacesItemWithOptionalHeadDecoration
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.shaftapi.CorpusWorkPage
import ceui.pixiv.ui.common.IllustDetailFeedPagination
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedLayoutManager
import ceui.pixiv.ui.common.NovelFeedFragment
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.withMirroredBookmarks
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankPreviewPaging
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/**
 * `/v1/corpus/works` 的不可变查询规约。
 * 选择器互斥、排序合法性及收藏门槛均在这里收口，确保不会发出非法组合请求。
 */
data class CorpusWorksQuery(
    val selector: CorpusSelector = CorpusSelector.All,
    val kind: CorpusWorkKind = CorpusWorkKind.ILLUST,
    val sort: CorpusWorkSort = CorpusWorkSort.defaultFor(selector),
    val minBookmarks: Int = 0,
    val excludeAi: Boolean = false,
) {
    val effectiveSort: CorpusWorkSort get() = sort.effectiveFor(selector)
    val normalizedMinBookmarks: Int? get() = FirstPartyApiSupport.normalizeMinBookmarks(minBookmarks)

    fun allowsFirstPagePreview(): Boolean = FirstPartyApiSupport.corpusWorksAllowsPreview(
        selector = selector,
        kind = kind,
        sort = effectiveSort,
        minBookmarks = normalizedMinBookmarks,
        excludeAi = excludeAi,
        isFirstPage = true,
    )

    fun hasActiveFilters(): Boolean = minBookmarks > 0 || excludeAi
}

/** 供嵌入式子列表（插画 / 小说 / 用户）向宿主汇报滚动与接收安全区留白的轻量契约。 */
internal interface CorpusScrollablePage {
    fun canScrollVerticallyUp(): Boolean
    fun applyBottomPadding(bottomPx: Int)
    fun scrollPageToTop()
    fun triggerRefresh()
}

/** 宿主用于监听子列表拿到的封面向大气 Hero 喂图。 */
internal interface CorpusHeroCoverListener {
    fun onCorpusHeroCoverCandidate(url: String)

    fun onCorpusHeroCoverCandidate(url: String, replace: Boolean) {
        onCorpusHeroCoverCandidate(url)
    }
}

/** 宿主用于监听空态「重置筛选」按钮回调。 */
internal interface CorpusResetFilterHost {
    fun onResetCorpusFilters()
}

private const val ARG_SELECTOR_KIND = "cw_sel_kind"
private const val ARG_SELECTOR_TEXT = "cw_sel_text"
private const val ARG_SELECTOR_ARTIST = "cw_sel_artist"
private const val ARG_SORT = "cw_sort"
private const val ARG_MIN_BOOKMARKS = "cw_min_bm"
private const val ARG_EXCLUDE_AI = "cw_no_ai"
private const val ARG_GATE_ROUTE = "cw_gate_route"
private const val ARG_INNER_REFRESH = "cw_inner_refresh"
private const val ARG_ANALYTICS_SCOPE = "cw_analytics_scope"

private const val SEL_ALL = "all"
private const val SEL_TAG = "tag"
private const val SEL_KEYWORD = "keyword"
private const val SEL_ARTIST = "artist"

private fun CorpusWorksQuery.toArgs(
    gateRoute: TemplateRoute?,
    innerRefreshEnabled: Boolean,
    analyticsScope: Analytics.CorpusScope,
): Bundle = bundleOf(
    ARG_SELECTOR_KIND to when (selector) {
        is CorpusSelector.All -> SEL_ALL
        is CorpusSelector.Tag -> SEL_TAG
        is CorpusSelector.Keyword -> SEL_KEYWORD
        is CorpusSelector.Artist -> SEL_ARTIST
    },
    ARG_SELECTOR_TEXT to when (selector) {
        is CorpusSelector.Tag -> selector.value
        is CorpusSelector.Keyword -> selector.value
        else -> null
    },
    ARG_SELECTOR_ARTIST to (selector as? CorpusSelector.Artist)?.userId,
    ARG_SORT to effectiveSort.apiValue,
    ARG_MIN_BOOKMARKS to minBookmarks,
    ARG_EXCLUDE_AI to excludeAi,
    ARG_GATE_ROUTE to gateRoute?.name,
    ARG_INNER_REFRESH to innerRefreshEnabled,
    ARG_ANALYTICS_SCOPE to analyticsScope.name,
)

private fun Bundle?.readAnalyticsScope(fallback: CorpusWorksQuery): Analytics.CorpusScope =
    this?.getString(ARG_ANALYTICS_SCOPE)
        ?.let { name -> runCatching { Analytics.CorpusScope.valueOf(name) }.getOrNull() }
        ?: fallback.toAnalyticsScope()

private fun Bundle.readCorpusWorksQuery(kind: CorpusWorkKind): CorpusWorksQuery {
    val selector = when (getString(ARG_SELECTOR_KIND)) {
        SEL_TAG -> getString(ARG_SELECTOR_TEXT)?.takeIf { it.isNotBlank() }?.let(CorpusSelector::Tag)
            ?: CorpusSelector.All
        SEL_KEYWORD -> getString(ARG_SELECTOR_TEXT)?.takeIf { it.isNotBlank() }?.let(CorpusSelector::Keyword)
            ?: CorpusSelector.All
        SEL_ARTIST -> getLong(ARG_SELECTOR_ARTIST, 0L).takeIf { it > 0L }?.let(CorpusSelector::Artist)
            ?: CorpusSelector.All
        else -> CorpusSelector.All
    }
    return CorpusWorksQuery(
        selector = selector,
        kind = kind,
        sort = CorpusWorkSort.fromApi(getString(ARG_SORT)),
        minBookmarks = getInt(ARG_MIN_BOOKMARKS, 0).coerceAtLeast(0),
        excludeAi = getBoolean(ARG_EXCLUDE_AI, false),
    )
}

/**
 * 封装 `/v1/corpus/works` 的漫游 seed 轮换与旧服务端向后兼容回退：
 * - 首屏加载（含下拉刷新）重置回退态并生成不与上次重复的随机 `seed`；
 * - 若尚未发布 `sort=roam` 的旧服务端在首屏返回 `400`（MAX 票据穿透 `paidRankGate` 后参数被拒）
 *   或非 MAX 预览态返回 `403`（旧 `paidRankGate` 拒绝 `sort!=popular` 预览），立即锁定本轮会话回退到
 *   `sort=popular` 并重试，确保本轮后续游标翻页统一沿用 `popular` 协议，直到下次下拉刷新重新探测 `roam`。
 */
internal class CorpusWorksRoamSession(
    private val fetchPage: suspend (sort: CorpusWorkSort, seed: Int?, cursor: String?) -> CorpusWorkPage,
) {
    @Volatile
    private var lastRoamSeed: Int? = null

    @Volatile
    private var fallbackToPopular: Boolean = false

    suspend fun load(
        requestedSort: CorpusWorkSort,
        requestCursor: String?,
        allowForbiddenPreviewFallback: Boolean,
    ): CorpusWorkPage {
        val isFirstPage = requestCursor == null
        if (isFirstPage) {
            fallbackToPopular = false
        }
        val activeSort = if (requestedSort == CorpusWorkSort.ROAM && fallbackToPopular) {
            CorpusWorkSort.POPULAR
        } else {
            requestedSort
        }
        val roamSeed = if (activeSort == CorpusWorkSort.ROAM && isFirstPage) {
            FirstPartyApiSupport.nextRoamSeed(lastRoamSeed).also { lastRoamSeed = it }
        } else {
            null
        }
        return try {
            fetchPage(activeSort, roamSeed, requestCursor)
        } catch (http: HttpException) {
            val shouldFallback = activeSort == CorpusWorkSort.ROAM &&
                isFirstPage &&
                (http.code() == 400 || (allowForbiddenPreviewFallback && http.code() == 403))
            if (shouldFallback) {
                fallbackToPopular = true
                fetchPage(CorpusWorkSort.POPULAR, null, null)
            } else {
                throw http
            }
        }
    }
}

/**
 * `/v1/corpus/works` 插画/漫画数据源。
 * 严格遵守接入指南：选择器互斥、服务端与客户端双重收藏门槛校验、画师 ID 复核、不污染 ObjectPool。
 */
internal class CorpusWorksIllustFeedSource(
    private val query: CorpusWorksQuery,
    private val hasMaxAccess: () -> Boolean,
) : FeedSource<String> {

    private var roamSession: CorpusWorksRoamSession? = null

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val requestCursor = cursor.takeUnless { resumed }
        val isFirstPage = requestCursor == null
        val maxAccess = hasMaxAccess()
        val previewEligible = query.allowsFirstPagePreview() && isFirstPage
        if (!maxAccess && !previewEligible) {
            return FeedPage(emptyList(), null)
        }

        val tagParam = (query.selector as? CorpusSelector.Tag)?.value
        val keywordParam = (query.selector as? CorpusSelector.Keyword)?.value
        val artistParam = (query.selector as? CorpusSelector.Artist)?.userId?.let(FirstPartyApiSupport::validateArtistId)
        if (query.selector is CorpusSelector.Artist && artistParam == null) {
            return FeedPage(emptyList(), null)
        }

        val minBm = query.normalizedMinBookmarks
        val aiParam = if (query.excludeAi) "exclude" else null
        val session = roamSession ?: CorpusWorksRoamSession { sort, seed, reqCursor ->
            Client.pixshaft.corpusWorks(
                limit = FirstPartyApiSupport.CORPUS_PAGE_SIZE,
                cursor = reqCursor,
                r18 = corpusMaxRestrict(),
                tag = tagParam,
                keyword = keywordParam,
                artist = artistParam,
                kind = CorpusWorkKind.ILLUST.apiValue,
                sort = sort.apiValue,
                seed = seed,
                ai = aiParam,
                minBookmarks = minBm,
            )
        }.also { roamSession = it }
        val page = session.load(
            requestedSort = query.effectiveSort,
            requestCursor = requestCursor,
            allowForbiddenPreviewFallback = !maxAccess && previewEligible,
        )

        val rawIllusts = page.safeIllusts()
        // 不再用快照 payload.total_bookmarks 复核 minBookmarks：服务端 corpus-build 会原地抬高
        // 索引列 works.bookmarks（MAX）而不重写只追加的旧 payload，按旧快照二次过滤会误丢 60%~80% 新晋高赞作品。
        val items = withContext(Dispatchers.Default) {
            rawIllusts.mapNotNull { illust ->
                if (artistParam != null && illust.user?.id != artistParam) return@mapNotNull null
                IllustFeedItem.of(illust.withBookmarked(false))
            }
        }
        val mirrored = items.withMirroredBookmarks()
        val next = RankPreviewPaging.nextCursor(
            serverNext = page.next_cursor,
            preview = page.preview,
            itemCount = rawIllusts.size,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            resumed = resumed,
        )
        return FeedPage(mirrored, next)
    }
}

/**
 * `/v1/corpus/works?kind=novel` 小说数据源。
 */
internal class CorpusWorksNovelFeedSource(
    private val query: CorpusWorksQuery,
    private val hasMaxAccess: () -> Boolean,
) : FeedSource<String> {

    private var roamSession: CorpusWorksRoamSession? = null

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val requestCursor = cursor.takeUnless { resumed }
        if (!hasMaxAccess()) return FeedPage(emptyList(), null)
        val tagParam = (query.selector as? CorpusSelector.Tag)?.value
        val keywordParam = (query.selector as? CorpusSelector.Keyword)?.value
        val artistParam = (query.selector as? CorpusSelector.Artist)?.userId?.let(FirstPartyApiSupport::validateArtistId)
        if (query.selector is CorpusSelector.Artist && artistParam == null) {
            return FeedPage(emptyList(), null)
        }
        val minBm = query.normalizedMinBookmarks
        val aiParam = if (query.excludeAi) "exclude" else null
        val session = roamSession ?: CorpusWorksRoamSession { sort, seed, reqCursor ->
            Client.pixshaft.corpusWorks(
                limit = FirstPartyApiSupport.CORPUS_PAGE_SIZE,
                cursor = reqCursor,
                r18 = corpusMaxRestrict(),
                tag = tagParam,
                keyword = keywordParam,
                artist = artistParam,
                kind = CorpusWorkKind.NOVEL.apiValue,
                sort = sort.apiValue,
                seed = seed,
                ai = aiParam,
                minBookmarks = minBm,
            )
        }.also { roamSession = it }
        val page = session.load(
            requestedSort = query.effectiveSort,
            requestCursor = requestCursor,
            allowForbiddenPreviewFallback = false,
        )
        val rawNovels = page.safeNovels()
        // 同插画侧：服务端索引 bookmarks 为最新真源，不按只追加的旧快照 total_bookmarks 误过滤。
        val items = withContext(Dispatchers.Default) {
            rawNovels.mapNotNull { novel ->
                if (artistParam != null && novel.user?.id != artistParam) return@mapNotNull null
                NovelFeedItem.of(novel.copy(is_bookmarked = false))
            }
        }
        val next = RankPreviewPaging.nextCursor(
            serverNext = page.next_cursor,
            preview = page.preview,
            itemCount = rawNovels.size,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            resumed = resumed,
        )
        return FeedPage(items.withMirroredBookmarks(), next)
    }
}

/** 嵌入式作品库插画瀑布流（供 作品库中心 / 标签详情 / 画师收录 / 极速搜 复用）。 */
@AndroidEntryPoint
class CorpusWorksIllustFeedFragment : IllustFeedFragment(), CorpusScrollablePage {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val query: CorpusWorksQuery by lazy(LazyThreadSafetyMode.NONE) {
        requireArguments().readCorpusWorksQuery(CorpusWorkKind.ILLUST)
    }

    private val gateRoute: TemplateRoute? by lazy(LazyThreadSafetyMode.NONE) {
        arguments?.getString(ARG_GATE_ROUTE)?.let { runCatching { TemplateRoute.valueOf(it) }.getOrNull() }
    }

    private val analyticsScope: Analytics.CorpusScope by lazy(LazyThreadSafetyMode.NONE) {
        arguments.readAnalyticsScope(query)
    }

    private val feedResultReporter = CorpusFeedResultReporter()
    private var pendingBottomPaddingPx = 0
    private var lastHeroGeneration = 0

    override val refreshEnabled: Boolean
        get() = arguments?.getBoolean(ARG_INNER_REFRESH, true) ?: true

    override val applyBottomSafeInset: Boolean get() = false

    override val detailContinuationCursor: String? get() = null

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override val emptyStateText: CharSequence
        get() = when {
            !entitlements.hasAccess(MembershipTier.MAX) && !query.allowsFirstPagePreview() ->
                getString(
                    if (query.selector is CorpusSelector.Artist) {
                        R.string.corpus_artist_works_locked_subtitle
                    } else {
                        R.string.corpus_explore_locked_subtitle
                    },
                )
            query.selector is CorpusSelector.Artist ->
                getString(R.string.corpus_artist_works_empty)
            else ->
                getString(R.string.corpus_works_empty)
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() {
            if (!entitlements.hasAccess(MembershipTier.MAX) && !query.allowsFirstPagePreview()) {
                val targetRoute = gateRoute ?: TemplateRoute.CORPUS_LIBRARY
                return getString(R.string.corpus_explore_locked_cta) to {
                    if (showRankUpgradeSheet(targetRoute)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = targetRoute,
                            trigger = Analytics.RankGateTrigger.PAGINATION,
                            method = Analytics.RankGateBlockMethod.CTA,
                        )
                    }
                }
            }
            if (query.hasActiveFilters() && (parentFragment is CorpusResetFilterHost || activity is CorpusResetFilterHost)) {
                return getString(R.string.corpus_works_empty_reset) to {
                    (parentFragment as? CorpusResetFilterHost ?: activity as? CorpusResetFilterHost)?.onResetCorpusFilters()
                }
            }
            return null
        }

    override val feedViewModel by feedViewModels<String>(autoLoad = false) {
        val localQuery = query
        val localEntitlements = entitlements
        CorpusWorksIllustFeedSource(localQuery) {
            localEntitlements.hasAccess(MembershipTier.MAX)
        }
    }

    override fun canLoadMore(state: FeedUiState): Boolean {
        val route = gateRoute
        return super.canLoadMore(state) && (route == null || !isRankPreviewGated(route, entitlements))
    }

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val route = gateRoute
        val gated = route != null && isRankPreviewGated(route, entitlements)
        val sanitized = if (gated) {
            visibleItems.filterNot { it.isCorpusContinueItem() }
        } else {
            visibleItems
        }
        return if (route != null) {
            applyRankPreviewGate(
                route = route,
                entitlements = entitlements,
                analytics = analytics,
                visibleItems = sanitized,
                state = state,
            )
        } else {
            sanitized
        }
    }

    override fun createDetailFeedPagination(): IllustDetailFeedPagination? {
        val route = gateRoute
        return if (route != null && isRankPreviewGated(route, entitlements)) {
            null
        } else {
            IllustDetailFeedPagination(feedViewModel) { feedViewModel.continueCorpusPaging() }
        }
    }

    override fun onListReady(listView: RecyclerView) {
        listView.clipToPadding = false
        val manager = listView.layoutManager
        listView.addItemDecoration(
            if (manager is JustifiedLayoutManager) {
                JustifiedItemDecoration(manager, edgeHeaderAtTop = false)
            } else {
                SpacesItemWithOptionalHeadDecoration(DensityUtil.dp2px(8.0f))
            },
        )
        if (pendingBottomPaddingPx > 0) {
            listView.updatePadding(bottom = pendingBottomPaddingPx)
        }
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() +
            feedViewModel.corpusPagingContinuationRenderer {
                val loadedCount = feedViewModel.uiState.value.visibleItems.count { it is IllustFeedItem }
                analytics.corpusFeedAction(
                    scope = analyticsScope,
                    action = Analytics.CorpusFeedAction.CONTINUE_PAGING,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.ILLUST,
                    itemCount = loadedCount,
                )
            } +
            rankUpgradeFooterRenderer(analytics, entitlements) {
                showRankUpgradeSheet(it.route, previewCount = it.previewCount)
            }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val route = gateRoute
        val previewLimit = activeCorpusPreviewLimit(route, entitlements)
        val illustCount = state.visibleItems.count { it is IllustFeedItem }
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = analyticsScope,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = state,
            contentCount = illustCount,
            isLocked = !entitlements.hasAccess(MembershipTier.MAX) && !query.allowsFirstPagePreview(),
            previewLimit = previewLimit,
            currentTier = entitlements.currentCorpusUserTier(),
        )
        if (previewLimit == null) {
            feedViewModel.offerCorpusPagingContinuation()
        }
        val shouldOfferHero = lastHeroGeneration == 0 ||
            (query.effectiveSort == CorpusWorkSort.ROAM && state.refreshGeneration > lastHeroGeneration)
        if (shouldOfferHero && state.refreshGeneration > 0) {
            val cover = state.visibleItems
                .filterIsInstance<IllustFeedItem>()
                .firstOrNull { !it.illust.isR18File() && !it.illust.image_urls?.medium.isNullOrBlank() }
                ?.illust?.image_urls?.let { it.large ?: it.medium }
            if (!cover.isNullOrBlank()) {
                val replace = lastHeroGeneration > 0
                lastHeroGeneration = state.refreshGeneration
                (parentFragment as? CorpusHeroCoverListener ?: activity as? CorpusHeroCoverListener)
                    ?.onCorpusHeroCoverCandidate(cover, replace = replace)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        var wasLocked = !entitlements.hasAccess(MembershipTier.MAX)
        observeRankEntitlement(entitlements, gateRoute, analytics) { snapshot ->
            val nowLocked = !snapshot.hasRankAccess(MembershipTier.MAX)
            if (wasLocked && !nowLocked) {
                feedViewModel.refresh()
            } else {
                rerenderFeedState()
                if (!nowLocked) feedViewModel.offerCorpusPagingContinuation()
            }
            wasLocked = nowLocked
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun canScrollVerticallyUp(): Boolean =
        view != null && feedBinding.feedListView.canScrollVertically(-1)

    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun scrollPageToTop() {
        if (view != null) feedBinding.feedListView.scrollToPosition(0)
    }

    override fun triggerRefresh() {
        feedViewModel.refresh()
    }

    companion object {
        fun newInstance(
            query: CorpusWorksQuery,
            gateRoute: TemplateRoute? = TemplateRoute.CORPUS_LIBRARY,
            innerRefreshEnabled: Boolean = true,
            analyticsScope: Analytics.CorpusScope = query.toAnalyticsScope(),
        ): CorpusWorksIllustFeedFragment = CorpusWorksIllustFeedFragment().apply {
            arguments = query.toArgs(gateRoute, innerRefreshEnabled, analyticsScope)
        }
    }
}

/** 嵌入式作品库小说列表（供 作品库中心 / 标签详情 / 画师收录 / 极速搜 复用）。 */
@AndroidEntryPoint
class CorpusWorksNovelFeedFragment : NovelFeedFragment(), CorpusScrollablePage {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val query: CorpusWorksQuery by lazy(LazyThreadSafetyMode.NONE) {
        requireArguments().readCorpusWorksQuery(CorpusWorkKind.NOVEL)
    }

    private val gateRoute: TemplateRoute? by lazy(LazyThreadSafetyMode.NONE) {
        arguments?.getString(ARG_GATE_ROUTE)?.let { runCatching { TemplateRoute.valueOf(it) }.getOrNull() }
    }

    private val analyticsScope: Analytics.CorpusScope by lazy(LazyThreadSafetyMode.NONE) {
        arguments.readAnalyticsScope(query)
    }

    private val feedResultReporter = CorpusFeedResultReporter()
    private var pendingBottomPaddingPx = 0

    override val refreshEnabled: Boolean
        get() = arguments?.getBoolean(ARG_INNER_REFRESH, true) ?: true

    override val applyBottomSafeInset: Boolean get() = false

    override val trustItemFollowState: Boolean get() = false

    override val emptyStateText: CharSequence
        get() = when {
            !entitlements.hasAccess(MembershipTier.MAX) ->
                getString(
                    if (query.selector is CorpusSelector.Artist) {
                        R.string.corpus_artist_works_locked_subtitle
                    } else {
                        R.string.corpus_explore_locked_subtitle
                    },
                )
            query.selector is CorpusSelector.Artist ->
                getString(R.string.corpus_artist_works_empty)
            else ->
                getString(R.string.corpus_works_empty)
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() {
            if (!entitlements.hasAccess(MembershipTier.MAX)) {
                val targetRoute = gateRoute ?: TemplateRoute.CORPUS_LIBRARY
                return getString(R.string.corpus_explore_locked_cta) to {
                    if (showRankUpgradeSheet(targetRoute)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = targetRoute,
                            trigger = Analytics.RankGateTrigger.PAGINATION,
                            method = Analytics.RankGateBlockMethod.CTA,
                        )
                    }
                }
            }
            if (query.hasActiveFilters() && (parentFragment is CorpusResetFilterHost || activity is CorpusResetFilterHost)) {
                return getString(R.string.corpus_works_empty_reset) to {
                    (parentFragment as? CorpusResetFilterHost ?: activity as? CorpusResetFilterHost)?.onResetCorpusFilters()
                }
            }
            return null
        }

    override val feedViewModel by feedViewModels<String>(autoLoad = false) {
        val localQuery = query
        val localEntitlements = entitlements
        CorpusWorksNovelFeedSource(localQuery) {
            localEntitlements.hasAccess(MembershipTier.MAX)
        }
    }

    override fun canLoadMore(state: FeedUiState): Boolean {
        val route = gateRoute
        return super.canLoadMore(state) && (route == null || !isRankPreviewGated(route, entitlements))
    }

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val route = gateRoute
        val gated = route != null && isRankPreviewGated(route, entitlements)
        val sanitized = if (gated) {
            visibleItems.filterNot { it.isCorpusContinueItem() }
        } else {
            visibleItems
        }
        return if (route != null) {
            applyRankPreviewGate(
                route = route,
                entitlements = entitlements,
                analytics = analytics,
                visibleItems = sanitized,
                state = state,
            )
        } else {
            sanitized
        }
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() +
            feedViewModel.corpusPagingContinuationRenderer {
                val loadedCount = feedViewModel.uiState.value.visibleItems.count { it is NovelFeedItem }
                analytics.corpusFeedAction(
                    scope = analyticsScope,
                    action = Analytics.CorpusFeedAction.CONTINUE_PAGING,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.NOVEL,
                    itemCount = loadedCount,
                )
            } +
            rankUpgradeFooterRenderer(analytics, entitlements) {
                showRankUpgradeSheet(it.route, previewCount = it.previewCount)
            }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.clipToPadding = false
        if (pendingBottomPaddingPx > 0) {
            listView.updatePadding(bottom = pendingBottomPaddingPx)
        }
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val hasMax = entitlements.hasAccess(MembershipTier.MAX)
        val novelCount = state.visibleItems.count { it is NovelFeedItem }
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = analyticsScope,
            submode = Analytics.CorpusSearchSubmode.NOVEL,
            state = state,
            contentCount = novelCount,
            isLocked = !hasMax,
            previewLimit = null,
            currentTier = entitlements.currentCorpusUserTier(),
        )
        if (hasMax) {
            feedViewModel.offerCorpusPagingContinuation()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        var wasLocked = !entitlements.hasAccess(MembershipTier.MAX)
        observeRankEntitlement(entitlements, gateRoute, analytics) { snapshot ->
            val nowLocked = !snapshot.hasRankAccess(MembershipTier.MAX)
            if (wasLocked && !nowLocked) {
                feedViewModel.refresh()
            } else if (wasLocked != nowLocked) {
                rerenderFeedState()
            }
            wasLocked = nowLocked
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun canScrollVerticallyUp(): Boolean =
        view != null && feedBinding.feedListView.canScrollVertically(-1)

    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun scrollPageToTop() {
        if (view != null) feedBinding.feedListView.scrollToPosition(0)
    }

    override fun triggerRefresh() {
        feedViewModel.refresh()
    }

    companion object {
        fun newInstance(
            query: CorpusWorksQuery,
            gateRoute: TemplateRoute? = TemplateRoute.CORPUS_LIBRARY,
            innerRefreshEnabled: Boolean = true,
            analyticsScope: Analytics.CorpusScope = query.toAnalyticsScope(),
        ): CorpusWorksNovelFeedFragment = CorpusWorksNovelFeedFragment().apply {
            arguments = query.toArgs(gateRoute, innerRefreshEnabled, analyticsScope)
        }
    }
}
