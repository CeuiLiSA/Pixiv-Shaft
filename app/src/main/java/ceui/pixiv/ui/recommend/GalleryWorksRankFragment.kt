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
import ceui.pixiv.ui.common.IllustFeedFragment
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
 * 神仙图集榜（多图合集 / 设定集榜）—— 打自建服务端 pixshaft-api 的 `/v1/discover/gallery-works`。
 *
 * 剔除画法教程与连载漫画（避免与系列榜/全年龄榜重合），按收藏率 × 页数丰富度 × 新鲜度排，
 * 三个严格互斥的固定 tab：
 * - 精选图集（`8p`，8–14P 插画图集，默认且支持 MAX 预览）
 * - 超厚画集（`15p`，≥15P 插画设定集/换装集/画集）
 * - 独立短篇（`story`，≥8P 非连载短篇故事漫画）
 */
@AndroidEntryPoint
class GalleryWorksRankFragment : Fragment(R.layout.fragment_year_rank) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentYearRankBinding::bind)

    private var currentTierPos: Int = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedInstanceState?.let {
            currentTierPos = it.getInt(KEY_TIER_POS, 0)
        }

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.gallery_works_rank_title)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        binding.yearsLoading.visibility = View.GONE

        val tiers = TIERS
        val titles = tiers.map { getString(tierTitleRes(it)) }

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                if (position != 0 && isRankPreviewGated(TemplateRoute.GALLERY_WORKS, entitlements)) {
                    binding.viewPager.setCurrentItem(0, false)
                    if (showRankUpgradeSheet(TemplateRoute.GALLERY_WORKS, RankUpgradeSheet.Trigger.PICKER)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.GALLERY_WORKS,
                            trigger = Analytics.RankGateTrigger.PICKER,
                            method = Analytics.RankGateBlockMethod.PICKER,
                        )
                    }
                    return
                }
                currentTierPos = position
            }
        })

        @Suppress("DEPRECATION")
        binding.viewPager.adapter = object : FragmentStatePagerAdapter(
            childFragmentManager,
            BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
        ) {
            override fun getItem(position: Int): Fragment =
                GalleryWorksIllustFeedFragment.newInstance(tiers[position])

            override fun getCount(): Int = titles.size

            override fun getPageTitle(position: Int): CharSequence = titles[position]
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        val pos = if (isRankPreviewGated(TemplateRoute.GALLERY_WORKS, entitlements)) {
            0
        } else {
            currentTierPos.coerceIn(0, titles.lastIndex)
        }
        currentTierPos = pos
        binding.viewPager.setCurrentItem(pos, false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TIER_POS, currentTierPos)
    }

    companion object {
        private const val KEY_TIER_POS = "gallery_works_tier_pos"
        const val TIER_8P = "8p"
        const val TIER_15P = "15p"
        const val TIER_STORY = "story"
        private val TIERS = listOf(TIER_8P, TIER_15P, TIER_STORY)

        @StringRes
        fun tierTitleRes(tier: String): Int = when (tier) {
            TIER_15P -> R.string.gallery_works_tab_15p
            TIER_STORY -> R.string.gallery_works_tab_story
            else -> R.string.gallery_works_tab_8p
        }

        @JvmStatic
        fun newInstance(): GalleryWorksRankFragment = GalleryWorksRankFragment()
    }
}

@AndroidEntryPoint
class GalleryWorksIllustFeedFragment : IllustFeedFragment() {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val tier: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_TIER)) {
            GalleryWorksRankFragment.TIER_15P -> GalleryWorksRankFragment.TIER_15P
            GalleryWorksRankFragment.TIER_STORY -> GalleryWorksRankFragment.TIER_STORY
            else -> GalleryWorksRankFragment.TIER_8P
        }
    }

    override val feedViewModel by feedViewModels(autoLoad = false) {
        val t = tier
        GalleryWorksFeedSource(tier = t)
    }

    override val detailContinuationCursor: String? get() = null

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.GALLERY_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(TemplateRoute.GALLERY_WORKS, entitlements, analytics, visibleItems, state)

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.GALLERY_WORKS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_TIER = "gallery_works_tier"

        @JvmStatic
        fun newInstance(tier: String): GalleryWorksIllustFeedFragment {
            return GalleryWorksIllustFeedFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_TIER, tier)
                }
            }
        }
    }
}

class GalleryWorksFeedSource(
    private val tier: String = GalleryWorksRankFragment.TIER_8P,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.galleryWorks(
            tier = tier,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        val items = withContext(Dispatchers.Default) {
            page.items.mapNotNull(SingleWorksFeedSource::mapPageWorkItem)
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
}
