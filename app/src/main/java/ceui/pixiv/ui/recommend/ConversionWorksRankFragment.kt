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
import ceui.pixiv.shaftapi.ConversionWorkItem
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
 * 一眼沦陷榜（高收藏转化率 / 必藏神图榜）—— 打自建服务端 pixshaft-api 的 `/v1/discover/conversion-works`。
 *
 * 两个固定 tab：全站必藏（`all`，默认且支持 MAX 预览）/ 小众遗珠（`gem`，低曝光高命中）。
 * 复用 `fragment_year_rank`（toolbar + TabLayout + ViewPager）与 `BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT`
 * + 子页 `autoLoad = false`，未解锁 MAX 时拦截切往非默认 tab 并弹出升级说明 Sheet。
 */
@AndroidEntryPoint
class ConversionWorksRankFragment : Fragment(R.layout.fragment_year_rank) {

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
        binding.toolbarTitle.text = getString(R.string.conversion_works_rank_title)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        binding.yearsLoading.visibility = View.GONE

        val scopes = SCOPES
        val titles = scopes.map { getString(scopeTitleRes(it)) }

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                if (position != 0 && isRankPreviewGated(TemplateRoute.CONVERSION_WORKS, entitlements)) {
                    binding.viewPager.setCurrentItem(0, false)
                    if (showRankUpgradeSheet(TemplateRoute.CONVERSION_WORKS, RankUpgradeSheet.Trigger.PICKER)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.CONVERSION_WORKS,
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
                ConversionWorksIllustFeedFragment.newInstance(scopes[position])

            override fun getCount(): Int = titles.size

            override fun getPageTitle(position: Int): CharSequence = titles[position]
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        val pos = if (isRankPreviewGated(TemplateRoute.CONVERSION_WORKS, entitlements)) {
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
        private const val KEY_SCOPE_POS = "conversion_works_scope_pos"
        const val SCOPE_ALL = "all"
        const val SCOPE_GEM = "gem"
        private val SCOPES = listOf(SCOPE_ALL, SCOPE_GEM)

        @StringRes
        fun scopeTitleRes(scope: String): Int = when (scope) {
            SCOPE_GEM -> R.string.conversion_works_tab_gem
            else -> R.string.conversion_works_tab_all
        }

        @JvmStatic
        fun newInstance(): ConversionWorksRankFragment = ConversionWorksRankFragment()
    }
}

/**
 * 一眼沦陷榜的单个 scope tab。复用 [IllustFeedFragment] 双列瀑布流，
 * 顶部琥珀角标展示近期站内净收藏数，收藏态清零后经本地镜像回填。
 */
@AndroidEntryPoint
class ConversionWorksIllustFeedFragment : IllustFeedFragment() {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val scope: String by lazy(LazyThreadSafetyMode.NONE) {
        if (requireArguments().getString(ARG_SCOPE) == ConversionWorksRankFragment.SCOPE_GEM) {
            ConversionWorksRankFragment.SCOPE_GEM
        } else {
            ConversionWorksRankFragment.SCOPE_ALL
        }
    }

    override val feedViewModel by feedViewModels(autoLoad = false) {
        val s = scope
        ConversionWorksFeedSource(scope = s)
    }

    // pixshaft-api 的 cursor 是不透明分页令牌，不是 Pixiv app-api nextUrl；别漏进详情页 pager。
    override val detailContinuationCursor: String? get() = null

    // 榜单 bean 来自服务端快照，收藏/关注态与当前用户无关，不喂详情推荐池。
    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.CONVERSION_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(TemplateRoute.CONVERSION_WORKS, entitlements, analytics, visibleItems, state)

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.CONVERSION_WORKS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_SCOPE = "conversion_works_scope"

        @JvmStatic
        fun newInstance(scope: String): ConversionWorksIllustFeedFragment {
            return ConversionWorksIllustFeedFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SCOPE, scope)
                }
            }
        }
    }
}

class ConversionWorksFeedSource(
    private val scope: String = ConversionWorksRankFragment.SCOPE_ALL,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.conversionWorks(
            scope = scope,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        val items = withContext(Dispatchers.Default) {
            page.items.mapNotNull(::mapWorkItem)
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
        private fun mapWorkItem(item: ConversionWorkItem): IllustFeedItem? {
            val bean = item.bean ?: return null
            val pillScore = if (item.net_bookmarks > 0) {
                item.net_bookmarks.toFloat()
            } else {
                item.pixiv_bookmarks.toFloat()
            }
            return IllustFeedItem.of(
                bean.withTrendingScore(pillScore).withBookmarked(false),
            )
        }
    }
}
