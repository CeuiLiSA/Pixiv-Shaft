package ceui.pixiv.ui.recommend

import android.content.Context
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
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.shaftapi.ConsistentArtistPreview
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 无废片 / 中位数实力画师榜 —— 打自建服务端 pixshaft-api 的 `/v1/discover/consistent-artists`。
 *
 * 三个固定 tab：中位数榜（`p50`，默认且支持 MAX 预览）/ 无废片率（`hit_rate`）/ 保底下限（`p25`）。
 * 复用 `fragment_year_rank`（toolbar + TabLayout + ViewPager）与 `BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT`
 * + 子页 `autoLoad = false`，只有可见 tab 才拉网络；未解锁 MAX 时拦截切往非默认 tab 并弹出升级说明 Sheet。
 */
@AndroidEntryPoint
class ConsistentArtistsRankFragment : Fragment(R.layout.fragment_year_rank) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentYearRankBinding::bind)

    private var currentSortPos: Int = 0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedInstanceState?.let {
            currentSortPos = it.getInt(KEY_SORT_POS, 0)
        }

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.consistent_artists_rank_title)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        binding.yearsLoading.visibility = View.GONE

        val sorts = SORTS
        val titles = sorts.map { getString(sortTitleRes(it)) }

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                if (position != 0 && isRankPreviewGated(TemplateRoute.CONSISTENT_ARTISTS, entitlements)) {
                    binding.viewPager.setCurrentItem(0, false)
                    if (showRankUpgradeSheet(TemplateRoute.CONSISTENT_ARTISTS, RankUpgradeSheet.Trigger.PICKER)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.CONSISTENT_ARTISTS,
                            trigger = Analytics.RankGateTrigger.PICKER,
                            method = Analytics.RankGateBlockMethod.PICKER,
                        )
                    }
                    return
                }
                currentSortPos = position
            }
        })

        @Suppress("DEPRECATION")
        binding.viewPager.adapter = object : FragmentStatePagerAdapter(
            childFragmentManager,
            BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
        ) {
            override fun getItem(position: Int): Fragment =
                ConsistentArtistsFeedFragment.newInstance(sorts[position])

            override fun getCount(): Int = titles.size

            override fun getPageTitle(position: Int): CharSequence = titles[position]
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        val pos = if (isRankPreviewGated(TemplateRoute.CONSISTENT_ARTISTS, entitlements)) {
            0
        } else {
            currentSortPos.coerceIn(0, titles.lastIndex)
        }
        currentSortPos = pos
        binding.viewPager.setCurrentItem(pos, false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SORT_POS, currentSortPos)
    }

    companion object {
        private const val KEY_SORT_POS = "consistent_artists_sort_pos"
        const val SORT_P50 = "p50"
        const val SORT_HIT_RATE = "hit_rate"
        const val SORT_P25 = "p25"
        private val SORTS = listOf(SORT_P50, SORT_HIT_RATE, SORT_P25)

        @StringRes
        fun sortTitleRes(sort: String): Int = when (sort) {
            SORT_HIT_RATE -> R.string.consistent_artists_tab_hit_rate
            SORT_P25 -> R.string.consistent_artists_tab_p25
            else -> R.string.consistent_artists_tab_p50
        }

        @JvmStatic
        fun newInstance(): ConsistentArtistsRankFragment = ConsistentArtistsRankFragment()
    }
}

/**
 * 无废片画师榜的单个 sort tab。复用 [UserFeedFragment] 的 V3 三格代表作用户卡 + 关注同步，
 * 并在底部摘要行展示中位数收藏 / 达标率 / 保底下限指标。
 */
@AndroidEntryPoint
class ConsistentArtistsFeedFragment : UserFeedFragment(
    ceui.pixiv.feeds.R.layout.fragment_feed,
    fadePreviewImagesOnLoad = true,
) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val sort: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_SORT)) {
            ConsistentArtistsRankFragment.SORT_HIT_RATE -> ConsistentArtistsRankFragment.SORT_HIT_RATE
            ConsistentArtistsRankFragment.SORT_P25 -> ConsistentArtistsRankFragment.SORT_P25
            else -> ConsistentArtistsRankFragment.SORT_P50
        }
    }

    override val feedViewModel by feedViewModels(autoLoad = false) {
        // 零 Fragment 捕获：只传递基本值与 applicationContext。
        val s = sort
        val appContext = requireContext().applicationContext
        ConsistentArtistsFeedSource(appContext = appContext, sort = s)
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.CONSISTENT_ARTISTS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(TemplateRoute.CONSISTENT_ARTISTS, entitlements, analytics, visibleItems, state)

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.CONSISTENT_ARTISTS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_SORT = "consistent_artists_sort"

        @JvmStatic
        fun newInstance(sort: String): ConsistentArtistsFeedFragment {
            return ConsistentArtistsFeedFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SORT, sort)
                }
            }
        }
    }
}

class ConsistentArtistsFeedSource(
    private val appContext: Context,
    private val sort: String = ConsistentArtistsRankFragment.SORT_P50,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.consistentArtists(
            kind = "illust",
            sort = sort,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        val items = withContext(Dispatchers.Default) {
            page.user_previews.mapNotNull { mapArtist(appContext, sort, it) }
        }
        return FeedPage(
            items,
            RankPreviewPaging.nextCursor(
                page.next_cursor,
                page.preview,
                page.user_previews.size,
                DiscoverRankPolicy.CONSISTENT_ARTISTS_PREVIEW_LIMIT,
                resumed,
            ),
        )
    }

    companion object {
        private fun mapArtist(
            context: Context,
            sort: String,
            item: ConsistentArtistPreview,
        ): UserFeedItem? {
            val user = item.user ?: return null
            if (user.id == 0L) return null
            val illusts = item.illusts.map { it.copy(is_bookmarked = false) }
            val novels = item.novels.map { it.copy(is_bookmarked = false) }
            return UserFeedItem(
                preview = UserPreview(
                    illusts = illusts,
                    user = user.copy(is_followed = false),
                    novels = novels,
                ),
                rankBadge = formatBadge(context, sort, item),
            )
        }

        private fun formatBadge(
            context: Context,
            sort: String,
            item: ConsistentArtistPreview,
        ): String? {
            val stats = item.stats ?: return item.badge_text?.takeIf { it.isNotBlank() }
            val p50Text = formatCompactCount(context, stats.p50_bookmarks)
            val p25Text = formatCompactCount(context, stats.p25_bookmarks)
            val thresholdText = formatCompactCount(context, stats.hit_threshold)
            val hitPct = (stats.hit_rate * 100.0).roundToInt().coerceIn(0, 100)
            return when (sort) {
                ConsistentArtistsRankFragment.SORT_HIT_RATE -> context.getString(
                    R.string.consistent_artist_badge_hit_rate,
                    hitPct,
                    thresholdText,
                    p50Text,
                )
                ConsistentArtistsRankFragment.SORT_P25 -> context.getString(
                    R.string.consistent_artist_badge_p25,
                    p25Text,
                    p50Text,
                    stats.work_count,
                )
                else -> context.getString(
                    R.string.consistent_artist_badge_p50,
                    p50Text,
                    hitPct,
                    thresholdText,
                    stats.work_count,
                )
            }
        }

        private fun formatCompactCount(context: Context, value: Int): String {
            if (value < 1000) return value.toString()
            val lang = context.resources.configuration.locales[0]?.language.orEmpty()
            return if (lang == "zh") {
                when {
                    value >= 10_000 -> "${trimOneDecimal(value / 10_000.0)}万"
                    else -> "${trimOneDecimal(value / 1_000.0)}千"
                }
            } else {
                when {
                    value >= 1_000_000 -> "${trimOneDecimal(value / 1_000_000.0)}M"
                    else -> "${trimOneDecimal(value / 1_000.0)}k"
                }
            }
        }

        private fun trimOneDecimal(v: Double): String {
            val formatted = String.format(Locale.US, "%.1f", v)
            return if (formatted.endsWith(".0")) formatted.dropLast(2) else formatted
        }
    }
}
