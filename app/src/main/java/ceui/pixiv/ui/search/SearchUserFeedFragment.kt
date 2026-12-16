package ceui.pixiv.ui.search

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.viewmodel.SearchModel
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.UserPreviewResponse
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.pixiv.PixivFeedSource
import ceui.pixiv.feeds.pixiv.pixivFeedSource
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.common.toUserFeedItems
import ceui.pixiv.ui.prime.CorpusNavigation
import ceui.pixiv.ui.prime.CorpusTopicGate
import ceui.pixiv.ui.prime.currentCorpusUserTier
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.FirstPartyApiSupport
import ceui.pixiv.ui.prime.FirstPartyQueryValidation
import ceui.pixiv.ui.prime.TopicAuthorsStripItem
import ceui.pixiv.ui.prime.topicAuthorsStripRenderer
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 搜索「用户」tab（feeds 框架版，替代 legacy FragmentSearchUser + UAdapter）。复用 [UserFeedFragment]
 * 的用户卡渲染 / 关注切换 / LIKED_USER 广播同步，只加搜索特有逻辑：读 activity-scoped [SearchModel]
 * 最新 keyword 响应式重搜（observe nowGo → keyword 非空就 refresh，一比一换掉 legacy 的
 * repo.update + autoRefresh）。数据源不快照 keyword，见 [searchUserSource]。
 */
@AndroidEntryPoint
class SearchUserFeedFragment : UserFeedFragment() {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val searchModel: SearchModel by lazy(LazyThreadSafetyMode.NONE) {
        ViewModelProvider(requireActivity())[SearchModel::class.java]
    }

    override val feedViewModel by feedViewModels(autoLoad = false) {
        // 零捕获：捕获的是 activity-scoped SearchModel（生命周期 ≥ Activity，不是 Fragment），先取局部 val
        val searchModel = ViewModelProvider(requireActivity())[SearchModel::class.java]
        val planEntitlements = entitlements
        SearchUserFeedSource(searchModel) { planEntitlements.hasAccess(MembershipTier.MAX) }
    }

    override val emptyStateText: CharSequence
        get() = SearchRiskPolicy.withheldQuery(searchModel.keyword.value)?.let { query ->
            getString(R.string.search_results_withheld_notice, query)
        } ?: super.emptyStateText

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() +
            topicAuthorsStripRenderer(userGlide) { topicTag ->
                CorpusTopicGate.openAuthors(this, entitlements, analytics, topicTag)
            } +
            artistAliasFallbackRenderer { query ->
                analytics.corpusEntry(
                    entry = Analytics.CorpusEntry.SEARCH_USER_ALIAS,
                    scope = Analytics.CorpusScope.ARTISTS,
                    currentTier = entitlements.currentCorpusUserTier(),
                )
                CorpusNavigation.openSearch(
                    context = requireContext(),
                    initialTab = CorpusNavigation.SEARCH_TAB_ARTISTS,
                    initialQuery = query,
                )
            }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 搜索触发：keyword 非空才重搜（对齐 legacy FragmentSearchUser 的 guard）。
        searchModel.nowGo.observe(viewLifecycleOwner) {
            if (!searchModel.keyword.value.isNullOrBlank()) {
                feedViewModel.refresh()
            }
        }
    }

    companion object {
        @JvmStatic
        fun newInstance(): SearchUserFeedFragment = SearchUserFeedFragment()
    }
}

/** 用户搜索的政策门控包装层：拦截判断永远先于 [Client.appApi] 调用。 */
class SearchUserFeedSource(
    private val searchModel: SearchModel,
    private val hasTopicAccess: () -> Boolean = CorpusTopicSupport::hasTopicAccess,
) : FeedSource<String> {

    private var generationSource: PixivFeedSource<UserPreviewResponse>? = null

    override suspend fun load(cursor: String?): FeedPage<String> {
        if (cursor != null) {
            return generationSource?.load(cursor) ?: FeedPage(emptyList(), null)
        }

        val keywordSnapshot = searchModel.keyword.value?.trim().orEmpty()
        val shouldWithhold = if (SearchRiskPolicy.isWarmedUp()) {
            SearchRiskPolicy.shouldWithhold(keywordSnapshot)
        } else {
            withContext(Dispatchers.Default) {
                SearchRiskPolicy.shouldWithhold(keywordSnapshot)
            }
        }
        if (shouldWithhold) {
            generationSource = null
            return FeedPage(emptyList(), null)
        }
        val singleTag = CorpusTopicSupport.extractSingleSearchTag(keywordSnapshot)
        val source = pixivFeedSource<UserPreviewResponse>(
            initialFetch = {
                if (keywordSnapshot.isEmpty()) {
                    UserPreviewResponse()
                } else {
                    Client.appApi.searchUser(keywordSnapshot)
                }
            },
        ) { resp, _ -> resp.user_previews.toUserFeedItems() }
        generationSource = source
        val (page, stripAuthors) = coroutineScope {
            val authorsDeferred = if (singleTag != null && hasTopicAccess()) {
                async { CorpusTopicSupport.fetchTopicAuthorsForStrip(singleTag, hasMaxAccess = true) }
            } else {
                null
            }
            source.load(null) to authorsDeferred?.await().orEmpty()
        }
        val items = ArrayList<FeedItem>(page.items.size + 2)
        if (singleTag != null && stripAuthors.isNotEmpty()) {
            items.add(
                TopicAuthorsStripItem(
                    tag = singleTag,
                    authors = stripAuthors,
                    showTagInHeader = true,
                    wrapInCard = true,
                ),
            )
        }
        items.addAll(page.items)
        if (CorpusTopicSupport.isAvailable() &&
            FirstPartyApiSupport.validateQuery(keywordSnapshot, FirstPartyApiSupport.V2_MAX_QUERY_CHARS, checkRisk = false)
                is FirstPartyQueryValidation.Valid
        ) {
            items.add(ArtistAliasFallbackItem(keywordSnapshot))
        }
        return page.copy(items = items)
    }
}

private data class ArtistAliasFallbackItem(val query: String) : FeedItem {
    override val feedKey: Any get() = "artist_alias_fallback:$query"
}

private class ArtistAliasFallbackBinding(val card: ArtistAliasFallbackCardView) : ViewBinding {
    override fun getRoot(): View = card
}

private fun artistAliasFallbackRenderer(
    onOpenAliasSearch: (String) -> Unit,
) = feedRenderer<ArtistAliasFallbackItem, ArtistAliasFallbackBinding>(
    inflate = { inflater, _, _ -> ArtistAliasFallbackBinding(ArtistAliasFallbackCardView(inflater.context)) },
    fullSpan = true,
    create = { cell ->
        cell.binding.card.setOnClickListener { v ->
            val q = cell.itemOrNull?.query ?: return@setOnClickListener
            WitHaptics.tick(v)
            onOpenAliasSearch(q)
        }
    },
) { cell ->
    cell.binding.card.bind(cell.item.query)
}

private class ArtistAliasFallbackCardView(context: Context) : LinearLayout(context) {
    private val descView = context.label("", 12.5f, 400, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.38f)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        val palette = V3Palette.from(context)
        val fill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        background = context.ripple(
            shape(context.dpF(22f), fill, palette.cardHairline, context.hairlinePx()),
            shape(context.dpF(22f), Color.WHITE),
        )
        setPadding(context.dp(16), context.dp(14), context.dp(14), context.dp(14))
        isClickable = true
        isFocusable = true
        pressScale(0.985f)

        val textCol = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(
                context.label(
                    context.getString(R.string.corpus_search_user_fallback_title),
                    14.5f,
                    700,
                    context.color(R.color.v3_text_1),
                ),
                LayoutParams(-1, -2),
            )
            addView(descView, LayoutParams(-1, -2).apply { topMargin = context.dp(3) })
        }
        addView(textCol, LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(10) })
        addView(
            context.label(
                context.getString(R.string.corpus_search_user_fallback_cta),
                12.5f,
                700,
                palette.textAccent,
            ).apply {
                gravity = Gravity.CENTER
                minHeight = context.dp(36)
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                background = palette.pillSecondary(context.dpF(999f), context.hairlinePx())
            },
            LayoutParams(-2, -2),
        )
    }

    fun bind(query: String) {
        descView.text = context.getString(R.string.corpus_search_user_fallback_desc, query)
    }
}
