package ceui.pixiv.ui.search

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.RecyNovelBinding
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.model.ListNovel
import ceui.loxia.Novel
import ceui.pixiv.actions.Nana7miSearchTelemetry
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.nana7mi.host.ShaftNana7miSession
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import ceui.lisa.repo.SearchNovelRepo
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivSearchParamUtil
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.lisa.viewmodel.SearchModel
import ceui.pixiv.feeds.FeedCacheBypass
import ceui.pixiv.feeds.FeedCell
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.NovelFeedFragment
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.PAYLOAD_NOVEL_FOLLOW_MARKER
import ceui.pixiv.ui.common.observeR18FilterChanges
import ceui.pixiv.ui.common.openUserActivity
import ceui.pixiv.ui.novel.NovelSeriesFragment
import ceui.pixiv.utils.ppppx
import ceui.pixiv.utils.setOnClick
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ceui.pixiv.ui.usage.observeNana7miQuotaNotice
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.detail.showV3Menu

/**
 * 搜索「小说」tab（feeds 框架版，替代 legacy FragmentSearchNovel + SearchNovelRepo + NAdapter）。
 * 卡片复用 [NovelFeedFragment]。数据源包裹既有 [SearchNovelRepo]（无损、零发散，同插画 tab 思路），
 * 过滤走 repo 自己的 Mapper（含搜索 R18 三态 + 仅看 AI），过滤后直接用统一 Novel 建条目。
 *
 * 「系列作品归纳」（issue #1016）开启时整条列表改走网页 ajax（`gs=1`），见
 * [SearchNovelSeriesWebSource]；此时列表里会混进 [SearchNovelSeriesFeedItem] 系列卡。
 *
 * 响应式重搜：observe nowGo → 命中小说标签匹配档才 refresh（对齐 legacy TAG_MATCH_VALUE_NOVEL guard）。
 */
@AndroidEntryPoint
class SearchNovelFeedFragment : NovelFeedFragment() {

    @Inject lateinit var nana7miSession: ShaftNana7miSession

    @Inject lateinit var nana7miSearchTelemetry: Nana7miSearchTelemetry

    @Inject lateinit var remoteAppConfig: RemoteAppConfig

    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    override fun novelTitlesForTranslation(): List<String> =
        super.novelTitlesForTranslation() + feedViewModel.uiState.value.visibleItems
            .filterIsInstance<SearchNovelSeriesFeedItem>().mapNotNull { it.novel.title }

    private var searchRefreshPending = false
    private var syncVisibilityJob: Job? = null

    private val searchModel: SearchModel by lazy(LazyThreadSafetyMode.NONE) {
        ViewModelProvider(requireActivity())[SearchModel::class.java]
    }

    private val loadedSpec: LoadedSearchSpec by lazy(LazyThreadSafetyMode.NONE) {
        ViewModelProvider(this)[LoadedSearchSpec::class.java]
    }

    /** 系列卡的封面 / 头像；与基类小说卡同一个 RequestManager（Glide.with(Fragment) 解析结果一致）。 */
    private val seriesGlide: RequestManager by lazy { Glide.with(this) }

    override val feedViewModel by feedViewModels(autoLoad = false) {
        val searchModel = ViewModelProvider(requireActivity())[SearchModel::class.java]
        val session = nana7miSession
        val telemetry = nana7miSearchTelemetry
        val config = remoteAppConfig
        val mirror = bookmarkMirror
        val loadedSpec = loadedSpec
        SearchNovelFeedSource(searchModel, loadedSpec) {
            SearchNovelRepo(
                null, null, null, null, null, null, null, null,
                nana7miSessionService = session,
                nana7miTelemetryService = telemetry,
                remoteAppConfig = config,
                bookmarkMirror = mirror,
            )
        }
    }

    /**
     * 归纳模式下数据来自 www.pixiv.net：匿名视角看不到 R-18，空结果多半是没登录网页而不是真没搜到。
     * 引导与 [ceui.pixiv.ui.user.UserNovelByTagFeedFragment] 同一套（那页同因同解）。
     */
    override val emptyStateText: CharSequence
        get() {
            SearchRiskPolicy.withheldQuery(searchModel.keyword.value)?.let { query ->
                return getString(R.string.search_results_withheld_notice, query)
            }
            if (canBypassSearchCache()) return getString(R.string.search_cache_empty)
            return if (!isGroupBySeries() || SessionManager.hasWebCookie) {
                super.emptyStateText
            } else {
                getString(R.string.search_novel_group_by_series_empty_need_web_login)
            }
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() {
            if (SearchRiskPolicy.shouldWithhold(searchModel.keyword.value)) return null
            if (canBypassSearchCache()) {
                return getString(R.string.search_cache_bypass) to {
                    if (canBypassSearchCache()) feedViewModel.refreshBypassingCache()
                }
            }
            return if (!isGroupBySeries() || SessionManager.hasWebCookie) {
                null
            } else {
                getString(R.string.street_web_login_confirm) to {
                    startActivity(
                        Intent(requireContext(), TemplateActivity::class.java).apply {
                            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.WEB_HOME.key)
                            putExtra(Params.AUTO_WEB_LOGIN, true)
                        }
                    )
                }
            }
        }

    private fun isGroupBySeries(): Boolean = searchModel.groupBySeries.value == true

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> {
        return super.onCreateRenderers() + novelSeriesCardRenderer()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 撞热度排序额度时结果会静默降级成预览，这条提示是用户唯一能知道原因的地方。
        observeNana7miQuotaNotice()
        viewLifecycleOwner.observeR18FilterChanges(requireContext(), ::syncItemVisibility)
        searchModel.nowGo.observe(viewLifecycleOwner) {
            // 命中本地策略时不受普通搜索类型限制：小说页也要清空旧结果。
            val shouldWithhold = SearchRiskPolicy.shouldWithhold(searchModel.keyword.value)
            if (shouldWithhold) {
                // 只走本地空页，离屏执行也不会产生请求；先于横滑可见阶段清掉旧数据。
                searchRefreshPending = false
                feedViewModel.refresh()
            } else if (PixivSearchParamUtil.TAG_MATCH_VALUE_NOVEL.contains(searchModel.searchType.value)) {
                val isResumed = viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                if (canSyncInPlace()) {
                    // 网络 URL 未变：就地上下屏，不发请求、不丢位置
                    searchRefreshPending = false
                    if (isResumed) {
                        deferSyncItemVisibilityWithSpinner()
                    } else {
                        syncItemVisibility()
                    }
                } else if (isResumed) {
                    searchRefreshPending = false
                    feedViewModel.refresh()
                } else {
                    searchRefreshPending = true
                }
            } else {
                searchRefreshPending = false
            }
        }
    }

    private fun canBypassSearchCache(): Boolean {
        val state = feedViewModel.uiState.value
        if (!state.showEmptyState || state.cacheBypass != FeedCacheBypass.Available ||
            SearchRiskPolicy.shouldWithhold(searchModel.keyword.value)
        ) return false
        val spec = buildNovelNetworkSpec(searchModel)
        return !spec.groupBySeries &&
            loadedSpec.spec == spec &&
            canOfferSearchCacheBypass(spec.sortType, searchModel.r18Restriction.value) &&
            remoteAppConfig.nana7miSearchCacheBypassEnabled
    }

    /** 口径同 [SearchIllustFeedFragment] 的同名方法。 */
    private fun canSyncInPlace(): Boolean {
        val state = feedViewModel.uiState.value
        return state.hasLoadedOnce && state.refresh is LoadState.Idle &&
            loadedSpec.spec == buildNovelNetworkSpec(searchModel)
    }

    /**
     * 前台点击搜索条件 sheet 弹窗的搜索后，若网络 URL 未变，
     * 转动假加载环等待 sheet 收起动画结束，再执行就地上下屏。
     */
    private fun deferSyncItemVisibilityWithSpinner() {
        syncVisibilityJob?.cancel()
        syncVisibilityJob = viewLifecycleOwner.lifecycleScope.launch {
            setRefreshSpinnerActive(true)
            try {
                delay(SHEET_DISMISS_DELAY_MS)
                syncItemVisibility()
            } finally {
                setRefreshSpinnerActive(false)
            }
        }
    }

    private fun setRefreshSpinnerActive(active: Boolean) {
        if (view != null) {
            runCatching { feedBinding.feedRefreshLayout.isRefreshing = active }
        }
    }

    override fun onDestroyView() {
        syncVisibilityJob?.cancel()
        syncVisibilityJob = null
        super.onDestroyView()
    }

    /**
     * 就地重算屏上每条小说的显隐（过滤已收藏 / R-18 限制），不发网络请求、保留滚动锚点。
     */
    fun syncItemVisibility(): Boolean {
        if (canSyncInPlace()) feedViewModel.markItemsReused()
        val bookmarkFilter = searchModel.sessionBookmarkFilter.value
            ?: Shaft.sSettings.isSearchFilterBookmarked
        val r18Restriction = searchModel.r18Restriction.value ?: 0
        val globalR18Filter = Shaft.sSettings.isR18FilterTempEnable
        val onlyAi = searchModel.onlyAi.value == true
        val excludeAi = searchModel.sessionExcludeAi.value
            ?: (runCatching { Shaft.sSettings?.isDeleteAIIllust }.getOrNull() ?: false)
        return applyItemVisibility { item ->
            when (item) {
                is NovelFeedItem -> {
                    val wantHidden = shouldHideSearchNovel(
                        novel = item.novel,
                        bookmarkFilter = bookmarkFilter,
                        r18Restriction = r18Restriction,
                        globalR18FilterOn = globalR18Filter,
                        onlyAi = onlyAi,
                        excludeAi = excludeAi,
                        supportsBlur = true,
                    )
                    if (item.hidden == wantHidden) item else item.withHidden(wantHidden)
                }
                is SearchNovelSeriesFeedItem -> {
                    val wantHidden = shouldHideSearchNovel(
                        novel = item.novel,
                        bookmarkFilter = bookmarkFilter,
                        r18Restriction = r18Restriction,
                        globalR18FilterOn = globalR18Filter,
                        onlyAi = onlyAi,
                        excludeAi = excludeAi,
                        supportsBlur = false,
                    )
                    if (item.hidden == wantHidden) item else item.withHidden(wantHidden)
                }
                else -> item
            }
        }.also { changed -> if (!changed) refreshEmptyState() }
    }

    override fun onResume() {
        val hadExistingLoad = feedViewModel.uiState.value.let {
            it.hasLoadedOnce || it.refresh is LoadState.Loading
        }
        super.onResume()
        if (searchRefreshPending) {
            searchRefreshPending = false
            if (hadExistingLoad) {
                if (canSyncInPlace()) {
                    syncItemVisibility()
                } else {
                    feedViewModel.refresh()
                }
            }
        }
    }

    /**
     * 归纳模式下的「系列」卡。刻意复用主力小说卡布局 [RecyNovelBinding]：同一屏里系列与单篇
     * 混排，长得不一样反而更难扫读。差异只有三处——
     *   - 系列那行文本改成「全 N 话 / 已完结」（单篇卡那行是「系列: xxx」）；
     *   - 爱心隐藏：系列的官方动作是「加入关注列表(watchlist)」而不是收藏，别摆一个点了没用的心；
     *   - 整卡 / 封面点击进小说系列页，而不是小说详情。
     */
    private fun novelSeriesCardRenderer() =
        feedRenderer<SearchNovelSeriesFeedItem, RecyNovelBinding>(
            inflate = RecyNovelBinding::inflate,
            create = { cell ->
                cell.binding.like.isVisible = false
                cell.binding.root.setOnClick {
                    cell.itemOrNull?.let { openNovelSeriesPage(it.seriesId) }
                }
                cell.binding.cover.setOnClick {
                    cell.itemOrNull?.let { openNovelSeriesPage(it.seriesId) }
                }
                cell.binding.userHead.setOnClick { cell.itemOrNull?.let { openSeriesAuthor(it.novel) } }
                cell.binding.author.setOnClick { cell.itemOrNull?.let { openSeriesAuthor(it.novel) } }
                val translateMenu = View.OnLongClickListener {
                    if (cell.itemOrNull == null) return@OnLongClickListener false
                    ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                    showV3Menu("NovelSeriesTitleMenu") { addNovelTitleTranslationMenu(this) }
                    true
                }
                listOf(
                    cell.binding.root, cell.binding.cover, cell.binding.userHead,
                    cell.binding.author, cell.binding.series, cell.binding.novelTag,
                ).forEach { it.setOnLongClickListener(translateMenu) }
            },
            recycle = { cell ->
                seriesGlide.clear(cell.binding.cover)
                seriesGlide.clear(cell.binding.userHead)
            },
            bindPayloads = { cell, payloads ->
                if (payloads.all { it === PAYLOAD_NOVEL_FOLLOW_MARKER }) {
                    renderNovelFollowedBadge(
                        cell.binding,
                        cell.item.novel.user,
                        spoilered = false,
                        trustAuthorField = false,
                    )
                    true
                } else {
                    false
                }
            },
        ) { cell -> bindNovelSeriesCard(cell) }

    override fun onNovelFollowedAuthorMarkerChanged() {
        super.onNovelFollowedAuthorMarkerChanged()
        val adapter = feedAdapter ?: return
        adapter.currentList.forEachIndexed { index, item ->
            if (item is SearchNovelSeriesFeedItem) {
                adapter.notifyItemChanged(index, PAYLOAD_NOVEL_FOLLOW_MARKER)
            }
        }
    }

    private fun bindNovelSeriesCard(cell: FeedCell<SearchNovelSeriesFeedItem, RecyNovelBinding>) {
        val b = cell.binding
        val item = cell.item
        val novel = item.novel
        val ctx = b.root.context
        val palette = V3Palette.from(ctx)

        seriesGlide.load(GlideUtil.getUrl(novel.resolvedCoverUrl()))
            .override(80.ppppx, 119.ppppx)
            .placeholder(R.color.v3_surface_2)
            .error(R.color.v3_surface_2)
            .transition(DrawableTransitionOptions.withCrossFade())
            .into(b.cover)

        b.title.text = novelDisplayTitle(novel.title)
        b.series.isVisible = true
        b.series.setTextColor(palette.textAccent)
        b.series.text = ctx.getString(
            if (item.isConcluded) R.string.search_novel_series_card_concluded
            else R.string.search_novel_series_card_ongoing,
            item.episodeCount,
        )
        b.author.text = novel.user?.name ?: ""
        b.date.text = novel.create_date?.take(10) ?: ""
        b.bookmarkCount.text = (novel.total_bookmarks ?: 0).toString()
        b.howManyWord.text = ctx.getString(
            R.string.v3_novel_word_count,
            (novel.text_length ?: 0).toString(),
        )
        // AI 角标：官方 novel_ai_type==2 或标签命中（issue #1252，与屏蔽/详情页同口径）
        b.badgeAi.isVisible = IllustNovelFilter.isAiWork(novel)

        val tags = if (Shaft.sSettings.isShowNovelCardTags) novel.tags.orEmpty() else emptyList()
        b.novelTag.compact = true
        b.novelTag.searchIndex = 1
        b.novelTag.showHashPrefix = false
        b.novelTag.showTranslation = Shaft.sSettings.isShowNovelCardTagTranslations
        b.novelTag.maxTags = if (Shaft.sSettings.isCollapseNovelCardTags) 6 else -1
        b.novelTag.setTags(tags)
        b.novelTag.isVisible = tags.isNotEmpty()

        novel.user?.let { seriesGlide.load(GlideUtil.getHead(it)).into(b.userHead) }
        // 网页系列搜索返回的作品不含可信的 is_followed，走 ObjectPool + 本地关注镜像解析
        renderNovelFollowedBadge(b, novel.user, spoilered = false, trustAuthorField = false)
    }

    private fun openNovelSeriesPage(seriesId: Long) {
        startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
            putExtra(NovelSeriesFragment.ARG_SERIES_ID, seriesId)
            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOVEL_SERIES.key)
        })
    }

    private fun openSeriesAuthor(novel: Novel) {
        novel.user?.id?.takeIf { it > 0L }?.let { openUserActivity(it) }
    }

    companion object {
        private const val SHEET_DISMISS_DELAY_MS = 350L

        @JvmStatic
        fun newInstance(): SearchNovelFeedFragment = SearchNovelFeedFragment()
    }
}

/**
 * 搜索小说数据源。两条路二选一，**在 load(null) 那一刻定死**，整代翻页都走同一条：
 *   - 「系列作品归纳」关（默认）：包裹 [SearchNovelRepo]（同插画 tab），游标 = next_url；
 *   - 开：走 [SearchNovelSeriesWebSource]（网页 `gs=1`），游标 = 页码。
 *
 * 两条路的游标格式不同，所以不能每页现读开关——那会让上一代的 next_url 落到页码那条路上。
 * 用户切开关必定触发一次搜索（sheet 提交 → nowGo → refresh），refresh 从 load(null) 起，
 * 模式自然跟着换。
 */
class SearchNovelFeedSource(
    private val searchModel: SearchModel,
    /** 首页成功落地后记下本代网络入参，供 Fragment 判断条件变更要不要重新请求。 */
    private val loadedSpec: LoadedSearchSpec,
    /** 只在首页真正要发请求时才调；风险拦截命中的首页不会建 Repo。 */
    private val repoFactory: () -> SearchNovelRepo,
) : FeedSource<String> {

    private var repo: SearchNovelRepo? = null
    private val webSource by lazy(LazyThreadSafetyMode.NONE) {
        SearchNovelSeriesWebSource(searchModel)
    }
    /** 本代用的是不是归纳模式；null = 还没加载过第一页。 */
    private var groupedGeneration: Boolean? = null

    @Volatile
    private var cacheEvidence = SearchCacheEvidence()

    override suspend fun load(cursor: String?): FeedPage<String> =
        loadPage(cursor, bypassCache = false)

    override suspend fun loadFirstPageBypassingCache(): FeedPage<String> =
        loadPage(null, bypassCache = true)

    private suspend fun loadPage(cursor: String?, bypassCache: Boolean): FeedPage<String> {
        val evidence = if (cursor == null) {
            SearchCacheEvidence(bypassCache).also { cacheEvidence = it }
        } else {
            cacheEvidence
        }
        // 首页固定本代 keyword；翻页沿用本代 repo / 网页参数，不受尚未提交的输入草稿影响。
        val keywordSnapshot = if (cursor == null) searchModel.keyword.value.orEmpty() else null
        if (keywordSnapshot != null) {
            val shouldWithhold = if (SearchRiskPolicy.isWarmedUp()) {
                SearchRiskPolicy.shouldWithhold(keywordSnapshot)
            } else {
                withContext(Dispatchers.Default) {
                    SearchRiskPolicy.shouldWithhold(keywordSnapshot)
                }
            }
            if (shouldWithhold) {
                loadedSpec.spec = buildNovelNetworkSpec(searchModel, keywordSnapshot)
                return FeedPage(emptyList(), null)
            }
        }
        val grouped = if (cursor == null) {
            (searchModel.groupBySeries.value == true).also { groupedGeneration = it }
        } else {
            groupedGeneration ?: (searchModel.groupBySeries.value == true)
        }
        if (grouped) {
            return if (cursor == null) {
                // 入参与请求同一刻快照，理由见下方 app-api 路径
                val keyword = requireNotNull(keywordSnapshot)
                val spec = buildNovelNetworkSpec(searchModel, keyword)
                webSource.loadFirstPage(keyword).also { loadedSpec.spec = spec }
            } else {
                webSource.load(cursor)
            }
        }
        val r = repo ?: repoFactory().also { repo = it }
        var fromCache: Boolean? = null
        val onBorrowedResult: (Boolean) -> Unit = { fromCache = it }
        val list: ListNovel = if (cursor == null) {
            r.update(searchModel, keywordSnapshot)
            // 入参必须与 update 同一刻快照：请求挂起期间 SearchModel 会随键入 / 条件面板实时变，
            // 回来再读会把没发出去的条件记成「已加载」，下次提交被误判为 URL 未变而不重搜。
            val spec = buildNovelNetworkSpec(searchModel, requireNotNull(keywordSnapshot))
            r.initApi(evidence.bypassCache, onBorrowedResult).also {
                currentCoroutineContext().ensureActive()
                loadedSpec.spec = spec
            }
        } else {
            r.nextUrl = cursor
            r.initNextApi(evidence.bypassCache, onBorrowedResult)
        }
        val confirmedZeroR18 = list.novels.hasConfirmedZeroR18 { it.x_restrict } &&
            list.ranking_novels.orEmpty().hasConfirmedZeroR18 { it.x_restrict }
        val items = withContext(Dispatchers.Default) {
            @Suppress("UNCHECKED_CAST")
            val filtered = r.mapper().apply(list)
            // FilterMapper 已做完搜索通用过滤。R-18 限制与过滤已收藏改为 feeds 侧「只打标记、不丢条目」
            // （支持零请求就地上下屏，不破坏关掉开关原地放回的能力）。
            val bookmarkFilter = searchModel.sessionBookmarkFilter.value
                ?: Shaft.sSettings.isSearchFilterBookmarked
            val r18Restriction = searchModel.r18Restriction.value ?: 0
            val globalR18Filter = Shaft.sSettings.isR18FilterTempEnable
            val onlyAi = searchModel.onlyAi.value == true
            val excludeAi = searchModel.sessionExcludeAi.value
                ?: (runCatching { Shaft.sSettings?.isDeleteAIIllust }.getOrNull() ?: false)
            filtered.list.orEmpty().mapNotNull { novel ->
                val isHidden = shouldHideSearchNovel(
                    novel = novel,
                    bookmarkFilter = bookmarkFilter,
                    r18Restriction = r18Restriction,
                    globalR18FilterOn = globalR18Filter,
                    onlyAi = onlyAi,
                    excludeAi = excludeAi,
                    supportsBlur = true,
                )
                NovelFeedItem(novel, hidden = isHidden)
            }
        }
        return FeedPage(
            items,
            list.nextUrl?.takeIf { it.isNotEmpty() },
            cacheBypass = evidence.record(fromCache, confirmedZeroR18),
        )
    }

}
