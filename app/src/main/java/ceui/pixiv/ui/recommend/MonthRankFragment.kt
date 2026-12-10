package ceui.pixiv.ui.recommend

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.lifecycle.lifecycleScope
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.databinding.FragmentRankWithPickerBinding
import ceui.lisa.network.ShaftApiV2
import ceui.lisa.network.ShaftApiV2Client
import ceui.lisa.utils.Common
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 本月新作榜 — 打自建服务端 shaft-api-v2 的 `discover/most-bookmarked?month=YYYY-MM`。
 *
 * 采用现代两层顶栏架构（[R.layout.fragment_rank_with_picker]）：
 * - Toolbar 左侧标题 + 右侧磨砂月份胶囊（[RankToolbarPickerPill]），点击弹出按年分组的
 *   V3 月历 Bento 网格 [RankPickerSheet]（列表来自 `/discover/months`，降序最多 36 个月）；
 * - 下方仅保留 插画 / 漫画 / 小说 三格 TabLayout，内容流紧接其下，消除 Toolbar 与 TabLayout
 *   之间多余的下拉条；换月份通过重建 ViewPager 的 FSPA 干净刷新三类型 feed。
 *
 * 月份列表按 illust 拉一次（样本最全、三类共用）；子 tab `autoLoad = false` +
 * `BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT`，只有可见 tab 拉首屏，避免配额浪费。
 */
@AndroidEntryPoint
class MonthRankFragment : Fragment(R.layout.fragment_rank_with_picker), RankPickerSheet.Host {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentRankWithPickerBinding::bind)

    /** 月份列表（本次进入页面拉一次，sheet 每次打开复用）。 */
    private var buckets: List<ShaftApiV2.MonthBucket> = emptyList()

    /** 当前展示的月份 `YYYY-MM`。重建后靠它恢复顶栏胶囊文案与 sheet 选中态。 */
    private var currentMonth: String? = null
    private var currentTypePos: Int = 0
    private var monthsLoading: Boolean = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedInstanceState?.let {
            currentMonth = it.getString(KEY_CURRENT_MONTH)
            currentTypePos = it.getInt(KEY_TYPE_POS, 0)
        }

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.month_rank_title)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        monthsLoading = false
        binding.pickerPill.render(RankSelectorState.Loading)
        binding.pickerPill.setOnClickListener { openPicker() }

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                currentTypePos = position
            }
        })

        // 重建路径：先用恢复的 currentMonth 装回 pager（内部同步刷新顶栏胶囊），不等网络往返。
        currentMonth?.let {
            applyMonth(it, restorePos = currentTypePos)
        }

        if (childFragmentManager.findFragmentByTag(RankPickerSheet.TAG) != null) {
            binding.pickerPill.setExpanded(true, animate = false)
        }

        observeRankEntitlement(entitlements) {
            currentMonth?.let(::bindSelector)
        }

        loadMonths()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_MONTH, currentMonth)
        outState.putInt(KEY_TYPE_POS, currentTypePos)
    }

    /** 拉月份列表。失败提示 + 关页面（首装）；CancellationException 原样 rethrow。 */
    private fun loadMonths() {
        if (monthsLoading) return
        monthsLoading = true
        val firstBuild = currentMonth == null
        binding.rankLoading.visibility = if (firstBuild) View.VISIBLE else View.GONE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val months = try {
                    ShaftApiV2Client.service.discoverMonths(type = RankType.ILLUST).months.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Timber.tag("MonthRank").w(e, "discoverMonths failed")
                    binding.rankLoading.visibility = View.GONE
                    Common.showToast(getString(R.string.month_rank_load_failed))
                    if (firstBuild) {
                        activity?.finish()
                    }
                    return@launch
                }
                binding.rankLoading.visibility = View.GONE
                if (months.isEmpty()) {
                    Common.showToast(getString(R.string.month_rank_load_failed))
                    if (firstBuild) {
                        activity?.finish()
                    }
                    return@launch
                }
                buckets = months
                val month = currentMonth ?: months.first().month
                if (firstBuild) {
                    applyMonth(month, restorePos = currentTypePos)
                } else {
                    bindSelector(month)
                }
            } finally {
                monthsLoading = false
            }
        }
    }

    /**
     * 切到 [month]：重建三个类型 tab + 刷新顶栏胶囊。[restorePos] 保持用户停留的类型 tab。
     * 选同一月由 [onRankOptionPicked] 挡掉，不白重载。
     */
    private fun applyMonth(month: String, restorePos: Int) {
        currentMonth = month
        bindSelector(month)

        val titles = listOf(
            getString(R.string.type_illust),
            getString(R.string.type_manga),
            getString(R.string.type_novel),
        )
        val fragments: List<Fragment> = listOf(
            BookmarkRankIllustFeedFragment.newInstance(
                type = RankType.ILLUST,
                month = month,
                gateRoute = TemplateRoute.MONTH_RANK,
            ),
            BookmarkRankIllustFeedFragment.newInstance(
                type = RankType.MANGA,
                month = month,
                gateRoute = TemplateRoute.MONTH_RANK,
            ),
            BookmarkRankNovelFeedFragment.newInstance(
                month = month,
                gateRoute = TemplateRoute.MONTH_RANK,
            ),
        )

        @Suppress("DEPRECATION")
        binding.viewPager.adapter = object : FragmentStatePagerAdapter(
            childFragmentManager,
            BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
        ) {
            override fun getItem(position: Int): Fragment = fragments[position]
            override fun getCount(): Int = titles.size
            override fun getPageTitle(position: Int): CharSequence = titles[position]
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        val pos = restorePos.coerceIn(0, titles.size - 1)
        currentTypePos = pos
        binding.viewPager.setCurrentItem(pos, false)
    }

    /** 顶栏月份胶囊：`2026-12`；未解锁 PRO 时附带微胶囊提示，计数留在按年分组的月历网格内展示。 */
    private fun bindSelector(month: String) {
        val bucket = buckets.find { it.month == month }
        val accessibleDesc = if (bucket != null && bucket.count > 0) {
            "${getString(R.string.month_rank_pick)}, $month, ${formatRankCount(bucket.count)}"
        } else {
            "${getString(R.string.month_rank_pick)}, $month"
        }
        val required = DiscoverRankPolicy.requiredTierOf(TemplateRoute.MONTH_RANK)
        binding.pickerPill.render(
            RankSelectorState.Ready(
                label = month,
                badgeTier = required,
                unlocked = entitlements.hasAccess(required),
                contentDescription = accessibleDesc,
            ),
        )
    }

    private fun openPicker() {
        val required = DiscoverRankPolicy.requiredTierOf(TemplateRoute.MONTH_RANK)
        if (!entitlements.hasAccess(required)) {
            if (showRankUpgradeSheet(TemplateRoute.MONTH_RANK, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.MONTH_RANK,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        if (buckets.isEmpty()) {
            loadMonths()
            return
        }
        val opened = RankPickerSheet.show(
            childFragmentManager,
            title = getString(R.string.month_rank_pick),
            keys = buckets.map { it.month }.toTypedArray(),
            labels = buckets.map { it.month }.toTypedArray(),
            sublabels = buckets.map { "" }.toTypedArray(),
            counts = buckets.map { it.count }.toIntArray(),
            selected = buckets.indexOfFirst { it.month == currentMonth },
            style = RankPickerSheet.Style.MONTH_GRID,
        )
        if (opened) {
            binding.pickerPill.setExpanded(true)
        }
    }

    override fun onRankOptionPicked(key: String) {
        if (key == currentMonth) return
        applyMonth(key, restorePos = currentTypePos)
    }

    override fun onRankPickerDismissed() {
        if (view != null) {
            binding.pickerPill.setExpanded(false)
        }
    }

    override fun onDestroyView() {
        monthsLoading = false
        super.onDestroyView()
    }

    companion object {
        private const val KEY_CURRENT_MONTH = "month_rank_current_month"
        private const val KEY_TYPE_POS = "month_rank_type_pos"

        @JvmStatic
        fun newInstance(): MonthRankFragment = MonthRankFragment()
    }
}
