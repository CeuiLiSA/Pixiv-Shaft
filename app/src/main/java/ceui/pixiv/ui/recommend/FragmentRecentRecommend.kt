package ceui.pixiv.ui.recommend

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.databinding.FragmentRankWithPickerBinding
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu

/**
 * 当前最热 — 打自建服务端 shaft-api-v2 的 `recent/works`。三个类型 tab：
 *   插画 (`type=illust`) / 漫画 (`type=manga`) / 小说 (`type=novel`)
 *
 * 采用与年代收藏榜、本月新作榜一致的两层顶栏架构（[R.layout.fragment_rank_with_picker]）：
 * - Toolbar 右侧磨砂胶囊（[RankToolbarPickerPill]）展示当前窗口口径（实时 / 日榜 / 周榜 / 月榜），
 *   点击直接从胶囊液态展开 [WitLiquidGlassMenu] 并高亮当前选中项；
 * - 切换窗口通过重建 ViewPager 的 [FragmentStatePagerAdapter] 干净刷新三类型子页，同时保持当前类型 tab。
 */
class FragmentRecentRecommend : Fragment(R.layout.fragment_rank_with_picker) {

    private val binding by viewBinding(FragmentRankWithPickerBinding::bind)

    // (window 值给 server / 透传 null = 实时, label 资源)。顺序即菜单顺序。
    private val windowOptions: List<Pair<String?, Int>> = listOf(
        null to R.string.recent_window_live,
        "day" to R.string.recent_window_day,
        "week" to R.string.recent_window_week,
        "month" to R.string.recent_window_month,
    )

    private var currentWindow: String? = null
    private var currentTypePos: Int = 0
    private var activeWindowMenu: WitLiquidGlassMenu? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        savedInstanceState?.let {
            currentWindow = it.getString(KEY_WINDOW)
            currentTypePos = it.getInt(KEY_TYPE_POS, 0)
        }

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.current_hot)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        binding.rankLoading.visibility = View.GONE

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                currentTypePos = position
            }
        })

        binding.pickerPill.setOnClickListener { showWindowMenu() }
        applyWindow(currentWindow, restorePos = currentTypePos)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_WINDOW, currentWindow)
        outState.putInt(KEY_TYPE_POS, currentTypePos)
    }

    override fun onDestroyView() {
        activeWindowMenu?.dismiss(animated = false)
        activeWindowMenu = null
        super.onDestroyView()
    }

    /** 从顶栏胶囊展开液态玻璃菜单，带当前选中勾选态与胶囊箭头旋转联动。 */
    private fun showWindowMenu() {
        val ctx = context ?: return
        val barBg = ToolbarThemeColors.background(ctx)
        val menu = WitLiquidGlassMenu.show(binding.pickerPill.anchorSurface) {
            borderless = true
            startPlatterColor = barBg
            onDismiss = {
                activeWindowMenu = null
                if (view != null) {
                    binding.pickerPill.setExpanded(false)
                }
            }
            windowOptions.forEach { (window, labelRes) ->
                item(
                    label = getString(labelRes),
                    checked = window == currentWindow,
                ) {
                    if (window != currentWindow) {
                        applyWindow(window, restorePos = binding.viewPager.currentItem)
                    }
                }
            }
        }
        activeWindowMenu = menu
        binding.pickerPill.setExpanded(menu != null)
    }

    /**
     * 重建三个类型 tab，带上 [window]。[restorePos] 保持用户停留的类型 tab（插画 / 漫画 / 小说）。
     */
    private fun applyWindow(window: String?, restorePos: Int) {
        currentWindow = window
        val labelRes = windowOptions.firstOrNull { it.first == window }?.second
            ?: R.string.recent_window_live
        val windowLabel = getString(labelRes)
        binding.pickerPill.render(
            RankSelectorState.Ready(
                label = windowLabel,
                contentDescription = "${getString(R.string.current_hot)}, $windowLabel",
            ),
        )

        val titles = listOf(
            getString(R.string.type_illust),
            getString(R.string.type_manga),
            getString(R.string.type_novel),
        )
        val fragments: List<Fragment> = listOf(
            HotWorksIllustFeedFragment.newInstance(
                HotWorksSource.RECENT, HotWorksIllustFeedFragment.TYPE_ILLUST, window,
            ),
            HotWorksIllustFeedFragment.newInstance(
                HotWorksSource.RECENT, HotWorksIllustFeedFragment.TYPE_MANGA, window,
            ),
            HotWorksNovelFeedFragment.newInstance(HotWorksSource.RECENT, window),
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

    companion object {
        private const val KEY_WINDOW = "recent_recommend_window"
        private const val KEY_TYPE_POS = "recent_recommend_type_pos"
    }
}
