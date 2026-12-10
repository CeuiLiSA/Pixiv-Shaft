package ceui.pixiv.ui.recommend

import android.os.Bundle
import android.view.View
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.databinding.FragmentRankPickerPageBinding
import ceui.lisa.network.ShaftApiV2Client
import ceui.lisa.utils.Common
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 「顶栏胶囊 + V3 Bento Sheet + feed」的榜单子页基类：年代收藏榜（[YearRankPageFragment]）
 * 按类型（插画 / 漫画 / 小说）各有一页，挂在 [YearRankFragment] 的 ViewPager 里。
 *
 * 子页本身不绘制 TabLayout 下方的额外选择条，而是通过 [RankSelectorHost] 将当前选中年份与
 * 权限提示实时同步给宿主 Toolbar 右侧的 [RankToolbarPickerPill]；点击胶囊后由当前可见子页
 * 在 `childFragmentManager` 上弹出 [RankPickerSheet]（V3 Bento 网格），选完将 child feed
 * 整页 replace。
 *
 * 懒加载：选项列表在 [onResume] 才拉（宿主 ViewPager 是 RESUME_ONLY_CURRENT），避免三 tab
 * 齐射后端接口；feed 子页 `autoLoad = false`，replace 进来即 RESUMED 拉首屏。
 */
abstract class RankPickerPageFragment : Fragment(R.layout.fragment_rank_picker_page), RankPickerSheet.Host {

    /** 一条可选项。[key] 是服务端稳定 enum 语义（如年份），[label]/[sublabel] 是展示文案。 */
    protected class Option(
        val key: String,
        val label: String,
        val sublabel: String,
        val count: Int,
    )

    private val binding by viewBinding(FragmentRankPickerPageBinding::bind)

    /** 服务端 enum（[RankType]），决定拉哪一类的选项列表与 feed。 */
    protected val type: String by lazy(LazyThreadSafetyMode.NONE) {
        requireArguments().getString(ARG_TYPE) ?: RankType.ILLUST
    }

    internal val rankType: String get() = type

    /** 选项列表（本页每次建 view 拉一次，sheet 每次打开复用）。 */
    private var options: List<Option> = emptyList()

    /** 当前展示的选项 key。重建后靠它恢复顶栏胶囊文案与 sheet 选中态；feed 由 FM 自己带回来。 */
    private var currentKey: String? = null

    /** 本次 view 生命周期内是否已经发起过选项拉取（onResume 可能跑多次，只拉一次）。 */
    private var optionsRequested = false

    private var selectorState: RankSelectorState = RankSelectorState.Loading

    @get:StringRes protected abstract val pickTitleRes: Int
    @get:StringRes protected abstract val loadFailedRes: Int
    protected abstract val logTag: String
    protected open val pickerStyle: RankPickerSheet.Style get() = RankPickerSheet.Style.YEAR_GRID
    abstract val entitlements: PlanEntitlements
    abstract val analytics: Analytics
    protected open val gateRoute: TemplateRoute? get() = null

    private val requiredTier: MembershipTier
        get() = gateRoute?.let(DiscoverRankPolicy::requiredTierOf) ?: MembershipTier.FREE

    /** 拉 [type] 类型的选项列表（主线程调用，挂起到网络回来）。 */
    protected abstract suspend fun fetchOptions(type: String): List<Option>

    /** [type] 类型下、选项 [key] 的 feed 子页（autoLoad = false，无 toolbar）。 */
    protected abstract fun createFeed(type: String, key: String): Fragment

    internal fun currentSelectorState(): RankSelectorState = selectorState

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        currentKey = savedInstanceState?.getString(KEY_CURRENT)
        optionsRequested = false
        binding.rankLoading.visibility = View.GONE

        // 重建路径：先用恢复的 key 更新顶栏胶囊，不等网络往返。
        val restored = currentKey
        if (restored != null) {
            updateSelectorForKey(restored)
        } else {
            publishSelectorState(RankSelectorState.Loading)
        }

        if (childFragmentManager.findFragmentByTag(RankPickerSheet.TAG) != null) {
            (parentFragment as? RankSelectorHost)?.onPagePickerExpandedChanged(type, true)
        }

        if (gateRoute != null) {
            observeRankEntitlement(entitlements) { currentKey?.let(::updateSelectorForKey) }
        }
    }

    override fun onResume() {
        super.onResume()
        publishSelectorState(selectorState)
        if (!optionsRequested) {
            optionsRequested = true
            loadOptions()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT, currentKey)
    }

    /** 拉选项列表。失败 toast + 顶栏胶囊显重试（点它重拉）；CancellationException 原样 rethrow。 */
    private fun loadOptions() {
        val firstBuild = childFragmentManager.findFragmentById(R.id.feed_container) == null
        binding.rankLoading.visibility = if (firstBuild) View.VISIBLE else View.GONE
        if (currentKey == null) {
            publishSelectorState(RankSelectorState.Loading)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val type = type
            val fetched = try {
                fetchOptions(type)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.tag(logTag).w(e, "load options failed type=$type")
                emptyList()
            }
            binding.rankLoading.visibility = View.GONE
            if (fetched.isEmpty()) {
                Common.showToast(getString(loadFailedRes))
                if (currentKey == null) {
                    publishSelectorState(
                        RankSelectorState.Error(
                            label = getString(R.string.retry),
                            contentDescription = getString(loadFailedRes),
                        ),
                    )
                }
                optionsRequested = false
                return@launch
            }
            options = fetched
            val key = currentKey ?: fetched.first().key
            if (firstBuild) {
                showOption(key)
            } else {
                currentKey = key
                updateSelectorForKey(key)
            }
        }
    }

    /** 切到 [key]：换 feed 子页 + 刷新顶栏胶囊。选同一个由 [onRankOptionPicked] 挡掉，不白重载。 */
    private fun showOption(key: String) {
        currentKey = key
        updateSelectorForKey(key)
        childFragmentManager.commit(allowStateLoss = true) {
            replace(R.id.feed_container, createFeed(type, key))
        }
    }

    private fun updateSelectorForKey(key: String) {
        val option = options.find { it.key == key }
        val displayLabel = option?.label ?: key
        val accessibleDesc = if (option != null && option.count > 0) {
            "${getString(pickTitleRes)}, $displayLabel, ${formatRankCount(option.count)}"
        } else {
            "${getString(pickTitleRes)}, $displayLabel"
        }
        publishSelectorState(
            RankSelectorState.Ready(
                label = displayLabel,
                badgeTier = requiredTier,
                unlocked = entitlements.hasAccess(requiredTier),
                contentDescription = accessibleDesc,
            ),
        )
    }

    private fun publishSelectorState(state: RankSelectorState) {
        selectorState = state
        (parentFragment as? RankSelectorHost)?.onPageSelectorStateChanged(type, state)
    }

    internal fun openPicker() {
        // 首装拉选项失败时（尚无任何年份与预览内容），点「重试」必须直接重拉首屏，
        // 不能被 PRO/MAX 切年份门控截胡，否则未开通会员的用户会永久卡死在空白页。
        if (currentKey == null && options.isEmpty()) {
            if (!optionsRequested) {
                optionsRequested = true
                loadOptions()
            }
            return
        }
        val route = gateRoute
        if (route != null && !entitlements.hasAccess(requiredTier)) {
            if (showRankUpgradeSheet(route, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = route,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        if (options.isEmpty()) {
            if (!optionsRequested) {
                optionsRequested = true
                loadOptions()
            }
            return
        }
        val opened = RankPickerSheet.show(
            childFragmentManager,
            title = getString(pickTitleRes),
            keys = options.map { it.key }.toTypedArray(),
            labels = options.map { it.label }.toTypedArray(),
            sublabels = options.map { it.sublabel }.toTypedArray(),
            counts = options.map { it.count }.toIntArray(),
            selected = options.indexOfFirst { it.key == currentKey },
            style = pickerStyle,
        )
        if (opened) {
            (parentFragment as? RankSelectorHost)?.onPagePickerExpandedChanged(type, true)
        }
    }

    override fun onRankOptionPicked(key: String) {
        if (key == currentKey) return
        showOption(key)
    }

    override fun onRankPickerDismissed() {
        (parentFragment as? RankSelectorHost)?.onPagePickerExpandedChanged(type, false)
    }

    companion object {
        private const val KEY_CURRENT = "rank_picker_page_current"
        internal const val ARG_TYPE = "rank_picker_page_type"

        internal fun typeArgs(type: String): Bundle = Bundle().apply { putString(ARG_TYPE, type) }
    }
}

/**
 * 年代榜的某个类型页：选项来自 `/discover/years?type=`（年份降序 + 每年作品数），feed 是
 * `discover/most-bookmarked?type=&year=`。
 *
 * 分布高度倾斜（如 2026 年占半壁、2007 年仅数十件），V3 Bento 年份网格会在每张卡内展示作品数
 * 与相对占比微条，选年前即一眼看清各年代体量。
 */
@AndroidEntryPoint
class YearRankPageFragment : RankPickerPageFragment() {

    @Inject override lateinit var entitlements: PlanEntitlements

    @Inject override lateinit var analytics: Analytics

    override val pickTitleRes: Int get() = R.string.year_rank_pick
    override val loadFailedRes: Int get() = R.string.year_rank_load_failed
    override val logTag: String get() = "YearRank"
    override val pickerStyle: RankPickerSheet.Style get() = RankPickerSheet.Style.YEAR_GRID
    override val gateRoute: TemplateRoute get() = TemplateRoute.YEAR_RANK

    override suspend fun fetchOptions(type: String): List<Option> {
        val years = ShaftApiV2Client.service.discoverYears(type = type).years.orEmpty()
        return years.map { Option(key = it.year, label = it.year, sublabel = "", count = it.count) }
    }

    override fun createFeed(type: String, key: String): Fragment = if (type == RankType.NOVEL) {
        BookmarkRankNovelFeedFragment.newInstance(year = key, gateRoute = TemplateRoute.YEAR_RANK)
    } else {
        BookmarkRankIllustFeedFragment.newInstance(type = type, year = key, gateRoute = TemplateRoute.YEAR_RANK)
    }

    companion object {
        @JvmStatic
        fun newInstance(type: String): YearRankPageFragment =
            YearRankPageFragment().apply { arguments = typeArgs(type) }
    }
}
