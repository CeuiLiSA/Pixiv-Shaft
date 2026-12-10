package ceui.pixiv.ui.prime

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.lisa.utils.DensityUtil
import ceui.lisa.view.SpacesItemWithOptionalHeadDecoration
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.ui.common.IllustDetailFeedPagination
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedLayoutManager
import ceui.pixiv.ui.common.withMirroredBookmarks
import ceui.pixiv.ui.common.setUpToolbar
import ceui.pixiv.ui.common.tintMenuIconsWhite
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankPreviewPaging
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 「热门搜索」里一个标签的作品 —— 二级页。
 *
 * 数据来自 pixshaft-api 作品库的 `/v1/corpus/works?tag=…`，按收藏数从高到低，所以它天然是
 * 这个标签的一面高收藏墙；库越大，墙越好。
 *
 * 和 [PrimeTagDetailFragment] 的两条规矩这里同样成立：
 * - **游标分页**。库是六位数条目且每天在长，offset 翻到深处要先走完前面所有条目，游标不用；
 *   服务端实测第 200 页和第 1 页一样快。游标不透明，原样回传即可。
 * - **不合池**（见 [poolableBeansOf]）。库里是入库那一刻的快照，`is_bookmarked` 更是在服务端
 *   入库时就被删掉的（那是取页那个账号的状态，不是读者的），喂进 ObjectPool 会拿旧值盖掉
 *   用户刚点出来的收藏/关注态。
 */
@AndroidEntryPoint
class CorpusTagDetailFragment : IllustFeedFragment(R.layout.fragment_toolbar_feed) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)

    override val feedViewModel by feedViewModels<String> {
        val tag = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty()
        val planEntitlements = entitlements
        FeedSource { cursor ->
            val r18 = corpusMaxRestrict()
            val resumed = RankPreviewPaging.isResume(cursor)
            val requestCursor = cursor.takeUnless { resumed }
            val hasMax = !isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, planEntitlements)
            val (page, stripAuthors) = coroutineScope {
                val authorsDeferred = if (cursor == null && hasMax) {
                    async { CorpusTopicSupport.fetchTopicAuthorsForStrip(tag, r18, hasMaxAccess = true) }
                } else {
                    null
                }
                // 服务端的分级上限只为省流量（库里一半以上是 R-18，用户关着的时候没必要下行再
                // 丢掉）。真正说了算的还是下面 IllustFeedItem.of 里那套全局过滤，两边都过一遍。
                val worksPage = Client.pixshaft.corpusWorks(
                    limit = PAGE_SIZE,
                    cursor = requestCursor,
                    r18 = r18,
                    tag = tag,
                )
                worksPage to authorsDeferred?.await().orEmpty()
            }
            // IllustFeedItem.of 走全局过滤，而 judgeTag/judgeUserID 各是**每个作品一次**
            // 同步 Room 查询 + 把每条屏蔽规则 Gson 反序列化一遍。FeedViewModel 在
            // viewModelScope（主线程）上调 load，Retrofit 的 suspend 恢复后仍在主线程——
            // 一页 30 条就是 60 次主线程磁盘读，翻页时直接掉帧。FeedSource 的契约写的是
            // 「自己做重 IO / 解析要切 Dispatchers」，PixivFeedSource 也是这么做的。
            val items = withContext(Dispatchers.Default) {
                page.illusts.mapNotNull { illust -> IllustFeedItem.of(illust) }
            }
            val works = items.withMirroredBookmarks()
            val feedItems: List<FeedItem> = if (cursor == null && stripAuthors.isNotEmpty() && works.isNotEmpty()) {
                listOf(TopicAuthorsStripItem(tag = tag, authors = stripAuthors)) + works
            } else {
                works
            }
            FeedPage(
                feedItems,
                RankPreviewPaging.nextCursor(
                    serverNext = page.next_cursor,
                    preview = page.preview,
                    itemCount = page.illusts.size,
                    previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                    resumed = resumed,
                ),
            )
        }
    }

    override val detailContinuationCursor: String? get() = null

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val gated = isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)
        // 若 MAX 在会话中途过期，必须同时剥离已挂载的 CorpusContinueItem，防止点按绕过翻页门控。
        val sanitized = if (gated) {
            visibleItems.filterNot { it.isCorpusContinueItem() }
        } else {
            visibleItems
        }
        return applyRankPreviewGate(
            route = TemplateRoute.CORPUS_TAG_DETAIL,
            entitlements = entitlements,
            analytics = analytics,
            visibleItems = sanitized,
            state = state,
            isAuxiliaryItem = { it is TopicAuthorsStripItem },
        )
    }

    override fun createDetailFeedPagination(): IllustDetailFeedPagination? =
        if (isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)) {
            null
        } else {
            IllustDetailFeedPagination(feedViewModel) { feedViewModel.continueCorpusPaging() }
        }

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun onListReady(listView: RecyclerView) {
        val manager = listView.layoutManager
        listView.addItemDecoration(
            if (manager is JustifiedLayoutManager) {
                JustifiedItemDecoration(manager, edgeHeaderAtTop = true)
            } else {
                SpacesItemWithOptionalHeadDecoration(DensityUtil.dp2px(8.0f))
            }
        )
    }

    override fun onCreateRenderers() = super.onCreateRenderers() +
        topicAuthorsStripRenderer(illustGlide) { topicTag ->
            openTopicAuthorsOrGate(topicTag)
        } +
        feedViewModel.corpusPagingContinuationRenderer() +
        rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        if (!isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)) {
            feedViewModel.offerCorpusPagingContinuation()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setUpToolbar(binding, feedBinding.feedListView)
        val tag = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty()
        binding.toolbarTitle.text = tag
        observeRankEntitlement(entitlements, TemplateRoute.CORPUS_TAG_DETAIL, analytics) {
            rerenderFeedState()
            if (!isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)) {
                feedViewModel.offerCorpusPagingContinuation()
            }
        }
        if (CorpusTopicSupport.isAvailable()) {
            CorpusTopicSupport.withNormalizedSingleTopicTag(viewLifecycleOwner.lifecycleScope, tag) { topicTag ->
                if (topicTag != null) {
                    binding.toolbar.menu.add(R.string.corpus_topic_authors).apply {
                        setIcon(R.drawable.ic_setcat_person)
                        setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                        setOnMenuItemClickListener {
                            openTopicAuthorsOrGate(topicTag)
                            true
                        }
                    }
                    binding.toolbar.tintMenuIconsWhite()
                }
            }
        }
    }

    private fun openTopicAuthorsOrGate(topicTag: String) {
        if (isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_TAG_DETAIL, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_TAG_DETAIL,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                )
            }
        } else {
            CorpusTopicNavigation.openAuthors(requireContext(), topicTag)
        }
    }

    companion object {
        /** 服务端同样把 limit 卡在 30，两边一起改才有意义。 */
        private const val PAGE_SIZE = 30

        fun newInstance(tag: String): CorpusTagDetailFragment {
            return CorpusTagDetailFragment().apply {
                arguments = bundleOf(CorpusTagsFragment.ARG_TAG to tag)
            }
        }
    }
}

internal fun corpusMaxRestrict(): Int = if (Shaft.sSettings.isR18FilterTempEnable) 0 else 2
