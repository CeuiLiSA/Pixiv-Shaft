package ceui.pixiv.ui.recommend

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.databinding.FragmentRankWithPickerBinding
import ceui.pixiv.ui.common.viewBinding

/**
 * 年代收藏榜 — 打自建服务端 shaft-api-v2 的 `discover/most-bookmarked?type=&year=YYYY`。
 *
 * 采用现代两层顶栏架构（[R.layout.fragment_rank_with_picker]）：
 * - Toolbar 左侧标题 + 右侧磨砂年份胶囊（[RankToolbarPickerPill]），点击弹出 V3 Bento 年份网格
 *   [RankPickerSheet]（未解锁 MAX 时走升级说明 Sheet）；
 * - 下方仅保留 插画 / 漫画 / 小说 三格 TabLayout，内容流紧接其下，消除 TabLayout 下方多余的下拉条；
 * - 三个类型各自独立记录所选年份，左右切换 Tab 时顶栏胶囊即时同步当前类型页的年份状态。
 */
class YearRankFragment : Fragment(R.layout.fragment_rank_with_picker), RankSelectorHost {

    private val binding by viewBinding(FragmentRankWithPickerBinding::bind)

    private val types: List<String> = RankType.ALL
    private val pageStates = HashMap<String, RankSelectorState>()
    private var currentTypePos: Int = 0

    private val currentType: String
        get() = types.getOrElse(currentTypePos) { RankType.ILLUST }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        currentTypePos = savedInstanceState?.getInt(KEY_TYPE_POS, 0) ?: currentTypePos
        currentTypePos = currentTypePos.coerceIn(0, types.lastIndex)

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.year_rank_title)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        binding.rankLoading.visibility = View.GONE
        binding.pickerPill.render(RankSelectorState.Loading)
        binding.pickerPill.setOnClickListener { currentPage()?.openPicker() }

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                currentTypePos = position
                syncToolbarPill()
            }
        })

        val titles = types.map { getString(RankType.titleRes(it)) }
        @Suppress("DEPRECATION")
        binding.viewPager.adapter = object : FragmentStatePagerAdapter(
            childFragmentManager,
            BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT,
        ) {
            override fun getItem(position: Int): Fragment = YearRankPageFragment.newInstance(types[position])
            override fun getCount(): Int = titles.size
            override fun getPageTitle(position: Int): CharSequence = titles[position]
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        binding.viewPager.setCurrentItem(currentTypePos, false)
        syncToolbarPill()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TYPE_POS, currentTypePos)
    }

    override fun onPageSelectorStateChanged(type: String, state: RankSelectorState) {
        pageStates[type] = state
        if (view != null && type == currentType) {
            binding.pickerPill.render(state)
        }
    }

    override fun onPagePickerExpandedChanged(type: String, expanded: Boolean) {
        if (view != null && type == currentType) {
            binding.pickerPill.setExpanded(expanded)
        }
    }

    private fun syncToolbarPill() {
        val activeType = currentType
        val state = pageStates[activeType]
            ?: currentPage()?.currentSelectorState()
            ?: RankSelectorState.Loading
        binding.pickerPill.render(state)
        val pickerOpen = currentPage()?.childFragmentManager?.findFragmentByTag(RankPickerSheet.TAG) != null
        binding.pickerPill.setExpanded(pickerOpen, animate = false)
    }

    private fun currentPage(): YearRankPageFragment? {
        val activeType = currentType
        return childFragmentManager.fragments
            .filterIsInstance<YearRankPageFragment>()
            .firstOrNull { it.rankType == activeType }
    }

    companion object {
        private const val KEY_TYPE_POS = "year_rank_type_pos"

        @JvmStatic
        fun newInstance(): YearRankFragment = YearRankFragment()
    }
}
