package ceui.pixiv.ui.recommend

import android.os.Bundle
import android.view.View
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.viewbinding.ViewBinding
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.databinding.FragmentYearRankBinding
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.shaftapi.PageWorkItem
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.common.withMirroredBookmarks
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 精品单图完稿榜 —— 打自建服务端 pixshaft-api 的 `/v1/discover/single-works`。
 *
 * 严格限定 `page_count == 1` 且 `type == illust`（高清、排除动图/多图/落书杂图/教程），
 * 按收藏转化密度 × 现代新鲜度排（与全站收藏榜、全年龄榜、浏览量榜去重），三个固定 tab：
 * - 高口碑精绘（`all`，默认且支持 MAX 预览）
 * - 原创完稿（`original`，纯原创无同人）
 * - 半年新神图（`recent`，近 180 天新作）
 */
@AndroidEntryPoint
class SingleWorksRankFragment : Fragment(R.layout.fragment_year_rank) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentYearRankBinding::bind)

    private var currentScopePos: Int = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedInstanceState?.let {
            currentScopePos = it.getInt(KEY_SCOPE_POS, 0)
        }

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.single_works_rank_title)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        binding.yearsLoading.visibility = View.GONE

        val scopes = SCOPES
        val titles = scopes.map { getString(scopeTitleRes(it)) }

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                if (position != 0 && isRankPreviewGated(TemplateRoute.SINGLE_WORKS, entitlements)) {
                    binding.viewPager.setCurrentItem(0, false)
                    if (showRankUpgradeSheet(TemplateRoute.SINGLE_WORKS, RankUpgradeSheet.Trigger.PICKER)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.SINGLE_WORKS,
                            trigger = Analytics.RankGateTrigger.PICKER,
                            method = Analytics.RankGateBlockMethod.PICKER,
                        )
                    }
                    return
                }
                currentScopePos = position
            }
        })

        @Suppress("DEPRECATION")
        binding.viewPager.adapter = object : FragmentStatePagerAdapter(
            childFragmentManager,
            BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
        ) {
            override fun getItem(position: Int): Fragment =
                SingleWorksIllustFeedFragment.newInstance(scopes[position])

            override fun getCount(): Int = titles.size

            override fun getPageTitle(position: Int): CharSequence = titles[position]
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        val pos = if (isRankPreviewGated(TemplateRoute.SINGLE_WORKS, entitlements)) {
            0
        } else {
            currentScopePos.coerceIn(0, titles.lastIndex)
        }
        currentScopePos = pos
        binding.viewPager.setCurrentItem(pos, false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SCOPE_POS, currentScopePos)
    }

    companion object {
        private const val KEY_SCOPE_POS = "single_works_scope_pos"
        const val SCOPE_ALL = "all"
        const val SCOPE_ORIGINAL = "original"
        const val SCOPE_RECENT = "recent"
        private val SCOPES = listOf(SCOPE_ALL, SCOPE_ORIGINAL, SCOPE_RECENT)

        @StringRes
        fun scopeTitleRes(scope: String): Int = when (scope) {
            SCOPE_ORIGINAL -> R.string.single_works_tab_original
            SCOPE_RECENT -> R.string.single_works_tab_recent
            else -> R.string.single_works_tab_all
        }

        @JvmStatic
        fun newInstance(): SingleWorksRankFragment = SingleWorksRankFragment()
    }
}

@AndroidEntryPoint
class SingleWorksIllustFeedFragment : IllustFeedFragment() {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val scope: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_SCOPE)) {
            SingleWorksRankFragment.SCOPE_ORIGINAL -> SingleWorksRankFragment.SCOPE_ORIGINAL
            SingleWorksRankFragment.SCOPE_RECENT -> SingleWorksRankFragment.SCOPE_RECENT
            else -> SingleWorksRankFragment.SCOPE_ALL
        }
    }

    override val feedViewModel by feedViewModels(autoLoad = false) {
        val s = scope
        SingleWorksFeedSource(scope = s)
    }

    override val detailContinuationCursor: String? get() = null

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.SINGLE_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(TemplateRoute.SINGLE_WORKS, entitlements, analytics, visibleItems, state)

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.SINGLE_WORKS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_SCOPE = "single_works_scope"

        @JvmStatic
        fun newInstance(scope: String): SingleWorksIllustFeedFragment {
            return SingleWorksIllustFeedFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SCOPE, scope)
                }
            }
        }
    }
}

class SingleWorksFeedSource(
    private val scope: String = SingleWorksRankFragment.SCOPE_ALL,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.singleWorks(
            scope = scope,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        val items = withContext(Dispatchers.Default) {
            page.items.mapNotNull(::mapPageWorkItem)
        }
        return FeedPage(
            items.withMirroredBookmarks(),
            RankPreviewPaging.nextCursor(
                page.next_cursor,
                page.preview,
                page.items.size,
                DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                resumed,
            ),
        )
    }

    companion object {
        internal fun mapPageWorkItem(item: PageWorkItem): IllustFeedItem? {
            val bean = item.bean ?: return null
            val score = if (item.pixiv_bookmarks > 0) item.pixiv_bookmarks.toFloat() else null
            return IllustFeedItem.of(
                bean.withTrendingScore(score).withBookmarked(false),
            )
        }
    }
}
