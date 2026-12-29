package ceui.pixiv.ui.recommend

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.CellSeriesV3Binding
import ceui.lisa.databinding.FragmentCorpusShowcaseBinding
import ceui.lisa.utils.Params
import ceui.lisa.view.LinearItemDecoration
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.shaftapi.NovelWorkItem
import ceui.pixiv.shaftapi.SeriesWorkItem
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_OVERLAP_DP
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.NovelFeedFragment
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.PreviewImageTransitionFactory
import ceui.pixiv.ui.common.withMirroredBookmarks
import ceui.pixiv.ui.detail.IllustSeriesFragment
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.novel.NovelSeriesFragment
import ceui.pixiv.ui.prime.CorpusAtmosphericHeroBase
import ceui.pixiv.ui.prime.CorpusCurvedSheetHeaderView
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.prime.styleFloatingChromeButton
import ceui.pixiv.ui.series.SeriesCard
import ceui.pixiv.ui.series.SeriesCardModel
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.utils.clearGlideOnRecycle
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.utils.ppppx
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.material.appbar.AppBarLayout
import com.google.gson.JsonElement
import dagger.hilt.android.AndroidEntryPoint
import java.text.NumberFormat
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 现代 V3 发现榜单宿主的回调协议：子 feed 在拿到首屏数据时上报首位 SFW 封面图与榜单总数，
 * 驱动顶部液态玻璃氛围 Hero 的动态模糊背景、主题取色与数量徽标。
 */
internal interface HarvestRankShowcaseHost {
    fun onShowcaseHeroMeta(coverUrl: String?, totalCount: Int?)
}

internal interface HarvestBottomPaddingHost {
    fun applyBottomPadding(bottomPx: Int)
}

data class HarvestRankOption(
    val key: String,
    @param:StringRes @get:StringRes val labelRes: Int,
)

/**
 * 4 个全新 `pixshaft-api` MAX 发现榜共用的现代 2026 V3 展示容器（对齐 `CorpusTagDetailFragment`）：
 * - 全出血动态氛围模糊 Hero + 封面提色渐变遮罩 + 浮空玻璃返回栏（随滚动平滑显隐标题）；
 * - 顶部 26dp 弧面抽屉随滚动收起为 0dp，内置触感胶囊分段栏（支持二级排序切换胶囊）；
 * - 非 MAX 用户切换非默认分榜或排序时弹出 [RankUpgradeSheet]，首屏严格保持 30 项免费预览。
 */
abstract class HarvestRankShowcaseFragment :
    Fragment(R.layout.fragment_corpus_showcase),
    HarvestRankShowcaseHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var settingsProvider: SettingsProvider

    protected abstract val rankRoute: TemplateRoute

    @get:StringRes
    protected abstract val titleRes: Int

    @get:StringRes
    protected abstract val subtitleRes: Int

    protected abstract val primaryOptions: List<HarvestRankOption>

    protected open val sortOptions: List<HarvestRankOption> = emptyList()

    protected abstract fun createFeedFragment(primaryKey: String, sortKey: String?): Fragment

    private val glide: RequestManager by lazy { Glide.with(this) }

    private var binding: FragmentCorpusShowcaseBinding? = null
    private var heroView: HarvestRankHeroView? = null
    private var sheetHeader: CorpusCurvedSheetHeaderView? = null
    private var filterBar: HarvestRankFilterBarView? = null

    private var selectedPrimaryIdx: Int = 0
    private var selectedSortIdx: Int = 0
    private var statusBarInset: Int = 0
    private var navBarInset: Int = 0
    private var appliedToolbarHeightPx: Int = -1
    private var lastAppBarOffset: Int = 0
    private var topChromeOverHero: Boolean? = null
    private var mountedKey: String? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        val b = FragmentCorpusShowcaseBinding.bind(view)
        binding = b
        val ctx = requireContext()

        savedInstanceState?.let {
            selectedPrimaryIdx = it.getInt(KEY_PRIMARY_IDX, 0)
            selectedSortIdx = it.getInt(KEY_SORT_IDX, 0)
        }
        if (isRankPreviewGated(rankRoute, entitlements)) {
            selectedPrimaryIdx = 0
            selectedSortIdx = 0
        } else {
            selectedPrimaryIdx = selectedPrimaryIdx.coerceIn(0, primaryOptions.lastIndex)
            selectedSortIdx = if (sortOptions.isEmpty()) 0 else selectedSortIdx.coerceIn(0, sortOptions.lastIndex)
        }

        setupChrome(b)
        setupAppBar(b)
        syncGlassQuality()

        b.topBarContainer.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 0 && h != appliedToolbarHeightPx) {
                v.post { syncToolbarMetrics() }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            statusBarInset = bars.top
            navBarInset = bars.bottom
            b.topBarContainer.updatePadding(top = bars.top)
            syncToolbarMetrics()
            (currentFeedChild() as? HarvestBottomPaddingHost)?.applyBottomPadding(navBarInset + ctx.dp(20))
            insets
        }
        ViewCompat.requestApplyInsets(view)

        mountCurrentFeed()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                entitlements.snapshot.collect {
                    if ((selectedPrimaryIdx != 0 || selectedSortIdx != 0) &&
                        isRankPreviewGated(rankRoute, entitlements)
                    ) {
                        selectedPrimaryIdx = 0
                        selectedSortIdx = 0
                        filterBar?.bindSelection(selectedPrimaryIdx, selectedSortIdx)
                        mountCurrentFeed()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
        syncAppBarCollapse(lastAppBarOffset)
        applyStatusBarAppearance(topChromeOverHero ?: true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PRIMARY_IDX, selectedPrimaryIdx)
        outState.putInt(KEY_SORT_IDX, selectedSortIdx)
    }

    override fun onDestroyView() {
        filterBar = null
        sheetHeader = null
        heroView?.recycleBackdrop()
        heroView = null
        binding = null
        topChromeOverHero = null
        appliedToolbarHeightPx = -1
        lastAppBarOffset = 0
        mountedKey = null
        super.onDestroyView()
    }

    override fun onShowcaseHeroMeta(coverUrl: String?, totalCount: Int?) {
        if (!isAdded || binding == null) return
        if (!coverUrl.isNullOrBlank()) {
            heroView?.bindBackdropUrl(coverUrl)
        }
        if (totalCount != null && totalCount > 0) {
            heroView?.bindTotalCount(totalCount)
        }
    }

    private fun setupChrome(b: FragmentCorpusShowcaseBinding) {
        b.topBarTitle.text = getString(titleRes)
        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
    }

    private fun setupAppBar(b: FragmentCorpusShowcaseBinding) {
        val ctx = requireContext()
        val hero = HarvestRankHeroView(
            context = ctx,
            glide = glide,
            title = getString(titleRes),
            subtitle = getString(subtitleRes),
        ).also { heroView = it }

        val sheet = CorpusCurvedSheetHeaderView(ctx).also { sheetHeader = it }
        val bar = HarvestRankFilterBarView(
            context = ctx,
            primaryLabels = primaryOptions.map { getString(it.labelRes) },
            sortLabels = sortOptions.map { getString(it.labelRes) },
            onSelectPrimary = { idx -> handleSelectionChange(primaryIdx = idx, sortIdx = selectedSortIdx) },
            onSelectSort = { idx -> handleSelectionChange(primaryIdx = selectedPrimaryIdx, sortIdx = idx) },
        ).also { filterBar = it }
        bar.bindSelection(selectedPrimaryIdx, selectedSortIdx)
        sheet.addView(bar, LinearLayout.LayoutParams(-1, -2))

        b.showcaseAppBar.removeAllViews()
        b.showcaseAppBar.addView(
            hero,
            AppBarLayout.LayoutParams(-1, -2).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        b.showcaseAppBar.addView(
            sheet,
            AppBarLayout.LayoutParams(-1, -2).apply {
                scrollFlags = 0
                topMargin = -ctx.dp(ARTLIST_SHEET_OVERLAP_DP)
            },
        )
        syncToolbarMetrics()
        b.showcaseAppBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
    }

    private fun handleSelectionChange(primaryIdx: Int, sortIdx: Int) {
        if (primaryIdx == selectedPrimaryIdx && sortIdx == selectedSortIdx) return
        val requiresMax = primaryIdx != 0 || sortIdx != 0
        if (requiresMax && isRankPreviewGated(rankRoute, entitlements)) {
            filterBar?.bindSelection(selectedPrimaryIdx, selectedSortIdx)
            if (showRankUpgradeSheet(rankRoute, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = rankRoute,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        selectedPrimaryIdx = primaryIdx
        selectedSortIdx = sortIdx
        filterBar?.bindSelection(selectedPrimaryIdx, selectedSortIdx)
        mountCurrentFeed()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                entitlements.snapshot.collect {
                    if ((selectedPrimaryIdx != 0 || selectedSortIdx != 0) &&
                        isRankPreviewGated(rankRoute, entitlements)
                    ) {
                        selectedPrimaryIdx = 0
                        selectedSortIdx = 0
                        filterBar?.bindSelection(selectedPrimaryIdx, selectedSortIdx)
                        mountCurrentFeed()
                    }
                }
            }
        }
    }

    private fun mountCurrentFeed() {
        val b = binding ?: return
        val primaryKey = primaryOptions[selectedPrimaryIdx].key
        val sortKey = sortOptions.getOrNull(selectedSortIdx)?.key
        val key = "${rankRoute.name}:$primaryKey:${sortKey.orEmpty()}"
        val existing = currentFeedChild()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? HarvestBottomPaddingHost)?.applyBottomPadding(navBarInset + requireContext().dp(20))
            return
        }
        mountedKey = key
        val child = createFeedFragment(primaryKey, sortKey)
        if (isAdded && !childFragmentManager.isStateSaved) {
            childFragmentManager.beginTransaction()
                .replace(b.showcaseContentHost.id, child, key)
                .commit()
            b.showcaseContentHost.post {
                (currentFeedChild() as? HarvestBottomPaddingHost)
                    ?.applyBottomPadding(navBarInset + requireContext().dp(20))
            }
        }
    }

    private fun currentFeedChild(): Fragment? =
        binding?.showcaseContentHost?.id?.let { childFragmentManager.findFragmentById(it) }

    private fun effectiveToolbarHeightPx(): Int {
        val measured = binding?.topBarContainer?.height ?: 0
        return if (measured > 0) measured else statusBarInset + requireContext().dp(52)
    }

    private fun syncToolbarMetrics() {
        val b = binding ?: return
        val toolbarH = effectiveToolbarHeightPx()
        heroView?.applyTopToolbarHeight(toolbarH)
        if (b.topBarScrim.layoutParams.height != toolbarH) {
            b.topBarScrim.updateLayoutParams { height = toolbarH }
        }
        if (toolbarH != appliedToolbarHeightPx) {
            appliedToolbarHeightPx = toolbarH
            syncAppBarCollapse(lastAppBarOffset)
        }
    }

    private fun syncAppBarCollapse(verticalOffset: Int) {
        lastAppBarOffset = verticalOffset
        val b = binding ?: return
        val total = b.showcaseAppBar.totalScrollRange
        val fraction = if (total > 0) (abs(verticalOffset).toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f

        sheetHeader?.updateCollapseFraction(fraction)
        val chromeAlpha = ((fraction - 0.52f) / 0.48f).coerceIn(0f, 1f)
        b.topBarScrim.alpha = chromeAlpha
        b.topTitleGroup.alpha = chromeAlpha

        val overHero = fraction < 0.72f
        if (topChromeOverHero != overHero) {
            topChromeOverHero = overHero
            val ctx = requireContext()
            val palette = V3Palette.from(ctx)
            styleFloatingChromeButton(ctx, palette, b.navBackPill, b.navBackIcon, overHero)
            applyStatusBarAppearance(overHero)
        }
    }

    private fun applyStatusBarAppearance(overHero: Boolean) {
        val ctx = context ?: return
        val palette = V3Palette.from(ctx)
        activity?.window?.let { window ->
            val useLightIcons = overHero || palette.isDark
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !useLightIcons
        }
    }

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        binding?.showcaseGlassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
    }

    companion object {
        private const val KEY_PRIMARY_IDX = "harvest_rank_primary_idx"
        private const val KEY_SORT_IDX = "harvest_rank_sort_idx"
    }
}

private class HarvestRankHeroView(
    context: Context,
    glide: RequestManager,
    title: String,
    subtitle: String,
) : CorpusAtmosphericHeroBase(context, glide) {

    private val countPill: TextView = context.label("", 10.5f, 700, 0xF0FFFFFF.toInt()).apply {
        setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
        background = shape(context.dpF(999f), 0x26FFFFFF, 0x3DFFFFFF, context.hairlinePx())
        isVisible = false
    }

    init {
        val badgeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                context.label(
                    context.getString(R.string.harvest_rank_eyebrow_max),
                    10.5f,
                    700,
                    0xF0FFFFFF.toInt(),
                ).apply {
                    letterSpacing = 0.08f
                    setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
                    background = shape(context.dpF(999f), 0x33FFFFFF, 0x4DFFFFFF, context.hairlinePx())
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(8) },
            )
            addView(countPill, LinearLayout.LayoutParams(-2, -2))
        }
        heroContent.addView(badgeRow, LinearLayout.LayoutParams(-1, -2))

        val titleView = context.label(title, 24f, 700, Color.WHITE).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(context.dpF(5f), 0f, context.dpF(1.5f), 0x55000000)
        }
        heroContent.addView(
            titleView,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )

        val subtitleView = context.label(subtitle, 13f, 500, 0xDEFFFFFF.toInt()).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroContent.addView(
            subtitleView,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(5) },
        )
    }

    fun bindTotalCount(total: Int) {
        val formatted = NumberFormat.getIntegerInstance().format(total)
        countPill.text = context.getString(R.string.harvest_rank_total_count, formatted)
        if (!countPill.isVisible) {
            countPill.alpha = 0f
            countPill.isVisible = true
            countPill.animate().alpha(1f).setDuration(220L).start()
        }
    }
}

private class HarvestRankFilterBarView(
    context: Context,
    primaryLabels: List<String>,
    sortLabels: List<String>,
    private val onSelectPrimary: (Int) -> Unit,
    private val onSelectSort: (Int) -> Unit,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private val primaryPills = ArrayList<TextView>(primaryLabels.size)
    private val sortPills = ArrayList<TextView>(sortLabels.size)

    init {
        orientation = VERTICAL
        setPadding(0, context.dp(12), 0, 0)

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), 0, context.dp(14), context.dp(10))
        }

        val primaryStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        primaryLabels.forEachIndexed { idx, label ->
            val pill = buildCapsule(label) {
                WitHaptics.tick(it)
                onSelectPrimary(idx)
            }
            primaryPills.add(pill)
            primaryStrip.addView(
                pill,
                LayoutParams(-2, -2).apply {
                    if (idx < primaryLabels.lastIndex) marginEnd = context.dp(8)
                },
            )
        }
        val primaryScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(primaryStrip, LayoutParams(-2, -2))
        }
        row.addView(primaryScroll, LayoutParams(0, -2, 1f))

        if (sortLabels.size >= 2) {
            val sortContainer = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
                background = shape(
                    context.dpF(999f),
                    context.color(R.color.v3_surface_2),
                    palette.cardHairline,
                    context.hairlinePx(),
                )
            }
            sortLabels.forEachIndexed { idx, label ->
                val pill = buildCompactSortPill(label) {
                    WitHaptics.tick(it)
                    onSelectSort(idx)
                }
                sortPills.add(pill)
                sortContainer.addView(pill, LayoutParams(-2, -2))
            }
            row.addView(
                sortContainer,
                LayoutParams(-2, -2).apply { marginStart = context.dp(8) },
            )
        }

        addView(row, LayoutParams(-1, -2))
        addView(
            View(context).apply {
                setBackgroundColor(palette.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(-1, context.hairlinePx()),
        )
    }

    private fun buildCapsule(label: String, onClick: (View) -> Unit): TextView =
        context.label(label, 12.5f, 600, context.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(34)
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener(onClick)
        }

    private fun buildCompactSortPill(label: String, onClick: (View) -> Unit): TextView =
        context.label(label, 11.5f, 600, context.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(28)
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener(onClick)
        }

    fun bindSelection(primaryIdx: Int, sortIdx: Int) {
        primaryPills.forEachIndexed { idx, pill ->
            val active = idx == primaryIdx
            pill.setTextColor(if (active) Color.WHITE else context.color(R.color.v3_text_2))
            val fill = if (active) {
                shape(context.dpF(999f), palette.primary)
            } else {
                shape(context.dpF(999f), context.color(R.color.v3_surface_2), palette.cardHairline, context.hairlinePx())
            }
            pill.background = context.ripple(fill, shape(context.dpF(999f), Color.WHITE))
        }
        sortPills.forEachIndexed { idx, pill ->
            val active = idx == sortIdx
            pill.setTextColor(if (active) palette.primary else context.color(R.color.v3_text_2))
            pill.background = if (active) {
                shape(context.dpF(999f), context.color(R.color.v3_bg), palette.cardHairline, context.hairlinePx())
            } else {
                null
            }
        }
    }
}

/**
 * 新锐黑马榜 —— 打自建服务端 pixshaft-api 的 `/v1/discover/rising-works`。
 * 两个固定分榜：近 30 天飙升（`30d`，默认且支持 MAX 预览）、近 90 天飙升（`90d`）。
 */
@AndroidEntryPoint
class RisingWorksRankFragment : HarvestRankShowcaseFragment() {

    override val rankRoute: TemplateRoute get() = TemplateRoute.RISING_WORKS
    override val titleRes: Int get() = R.string.rising_works_rank_title
    override val subtitleRes: Int get() = R.string.discover_rank_desc_rising_works
    override val primaryOptions: List<HarvestRankOption> = listOf(
        HarvestRankOption(WINDOW_30D, R.string.rising_works_tab_30d),
        HarvestRankOption(WINDOW_90D, R.string.rising_works_tab_90d),
    )

    override fun createFeedFragment(primaryKey: String, sortKey: String?): Fragment =
        RisingWorksIllustFeedFragment.newInstance(primaryKey)

    companion object {
        const val WINDOW_30D = "30d"
        const val WINDOW_90D = "90d"

        @JvmStatic
        fun newInstance(): RisingWorksRankFragment = RisingWorksRankFragment()
    }
}

@AndroidEntryPoint
class RisingWorksIllustFeedFragment : IllustFeedFragment(), HarvestBottomPaddingHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val window: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_WINDOW)) {
            RisingWorksRankFragment.WINDOW_90D -> RisingWorksRankFragment.WINDOW_90D
            else -> RisingWorksRankFragment.WINDOW_30D
        }
    }

    private var lastReportedCover: String? = null
    private var lastReportedTotal: Int? = null
    private var pendingBottomPaddingPx: Int = 0

    override val feedViewModel by feedViewModels(autoLoad = true) {
        val w = window
        RisingWorksFeedSource(window = w)
    }

    override val detailContinuationCursor: String? get() = null

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.RISING_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val cover = firstSfwIllustCover(visibleItems)
        val total = HarvestRankTotalCache.totalFor(TemplateRoute.RISING_WORKS, window)
        if ((cover != null && cover != lastReportedCover) || (total != null && total != lastReportedTotal)) {
            if (cover != null) lastReportedCover = cover
            if (total != null) lastReportedTotal = total
            (parentFragment as? HarvestRankShowcaseHost)?.onShowcaseHeroMeta(lastReportedCover, lastReportedTotal)
        }
        return applyRankPreviewGate(TemplateRoute.RISING_WORKS, entitlements, analytics, visibleItems, state)
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        if (pendingBottomPaddingPx > 0) {
            listView.clipToPadding = false
            listView.updatePadding(bottom = pendingBottomPaddingPx)
        }
    }

    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.clipToPadding = false
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.RISING_WORKS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_WINDOW = "rising_works_window"

        @JvmStatic
        fun newInstance(window: String): RisingWorksIllustFeedFragment =
            RisingWorksIllustFeedFragment().apply {
                arguments = Bundle().apply { putString(ARG_WINDOW, window) }
            }
    }
}

class RisingWorksFeedSource(
    private val window: String = RisingWorksRankFragment.WINDOW_30D,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.risingWorks(
            window = window,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        HarvestRankTotalCache.record(TemplateRoute.RISING_WORKS, window, page.total)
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

/**
 * 精选动图榜 —— 打自建服务端 pixshaft-api 的 `/v1/discover/ugoira-works`。
 * 两个固定分榜：全部精选（`all`，默认且支持 MAX 预览）、半年新作（`recent`）。
 */
@AndroidEntryPoint
class UgoiraWorksRankFragment : HarvestRankShowcaseFragment() {

    override val rankRoute: TemplateRoute get() = TemplateRoute.UGOIRA_WORKS
    override val titleRes: Int get() = R.string.ugoira_works_rank_title
    override val subtitleRes: Int get() = R.string.discover_rank_desc_ugoira_works
    override val primaryOptions: List<HarvestRankOption> = listOf(
        HarvestRankOption(SCOPE_ALL, R.string.ugoira_works_tab_all),
        HarvestRankOption(SCOPE_RECENT, R.string.ugoira_works_tab_recent),
    )

    override fun createFeedFragment(primaryKey: String, sortKey: String?): Fragment =
        UgoiraWorksIllustFeedFragment.newInstance(primaryKey)

    companion object {
        const val SCOPE_ALL = "all"
        const val SCOPE_RECENT = "recent"

        @JvmStatic
        fun newInstance(): UgoiraWorksRankFragment = UgoiraWorksRankFragment()
    }
}

@AndroidEntryPoint
class UgoiraWorksIllustFeedFragment : IllustFeedFragment(), HarvestBottomPaddingHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val scope: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_SCOPE)) {
            UgoiraWorksRankFragment.SCOPE_RECENT -> UgoiraWorksRankFragment.SCOPE_RECENT
            else -> UgoiraWorksRankFragment.SCOPE_ALL
        }
    }

    private var lastReportedCover: String? = null
    private var lastReportedTotal: Int? = null
    private var pendingBottomPaddingPx: Int = 0

    override val feedViewModel by feedViewModels(autoLoad = true) {
        val s = scope
        UgoiraWorksFeedSource(scope = s)
    }

    override val detailContinuationCursor: String? get() = null

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.UGOIRA_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val cover = firstSfwIllustCover(visibleItems)
        val total = HarvestRankTotalCache.totalFor(TemplateRoute.UGOIRA_WORKS, scope)
        if ((cover != null && cover != lastReportedCover) || (total != null && total != lastReportedTotal)) {
            if (cover != null) lastReportedCover = cover
            if (total != null) lastReportedTotal = total
            (parentFragment as? HarvestRankShowcaseHost)?.onShowcaseHeroMeta(lastReportedCover, lastReportedTotal)
        }
        return applyRankPreviewGate(TemplateRoute.UGOIRA_WORKS, entitlements, analytics, visibleItems, state)
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        if (pendingBottomPaddingPx > 0) {
            listView.clipToPadding = false
            listView.updatePadding(bottom = pendingBottomPaddingPx)
        }
    }

    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.clipToPadding = false
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.UGOIRA_WORKS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_SCOPE = "ugoira_works_scope"

        @JvmStatic
        fun newInstance(scope: String): UgoiraWorksIllustFeedFragment =
            UgoiraWorksIllustFeedFragment().apply {
                arguments = Bundle().apply { putString(ARG_SCOPE, scope) }
            }
    }
}

class UgoiraWorksFeedSource(
    private val scope: String = UgoiraWorksRankFragment.SCOPE_ALL,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.ugoiraWorks(
            scope = scope,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        HarvestRankTotalCache.record(TemplateRoute.UGOIRA_WORKS, scope, page.total)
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

/**
 * 精选连载榜 —— 打自建服务端 pixshaft-api 的 `/v1/discover/series-works`。
 * 主切换：漫画连载（默认且支持 MAX 预览）/ 小说连载；内联排序胶囊：按热度 / 最近更新。
 */
@AndroidEntryPoint
class SeriesWorksRankFragment : HarvestRankShowcaseFragment() {

    override val rankRoute: TemplateRoute get() = TemplateRoute.SERIES_WORKS
    override val titleRes: Int get() = R.string.series_works_rank_title
    override val subtitleRes: Int get() = R.string.discover_rank_desc_series_works
    override val primaryOptions: List<HarvestRankOption> = listOf(
        HarvestRankOption(KIND_MANGA, R.string.series_works_tab_manga),
        HarvestRankOption(KIND_NOVEL, R.string.series_works_tab_novel),
    )
    override val sortOptions: List<HarvestRankOption> = listOf(
        HarvestRankOption(SORT_POPULAR, R.string.series_works_sort_popular),
        HarvestRankOption(SORT_RECENT, R.string.series_works_sort_recent),
    )

    override fun createFeedFragment(primaryKey: String, sortKey: String?): Fragment =
        SeriesWorksFeedFragment.newInstance(
            kind = primaryKey,
            sort = sortKey ?: SORT_POPULAR,
        )

    companion object {
        const val KIND_MANGA = "manga"
        const val KIND_NOVEL = "novel"
        const val SORT_POPULAR = "popular"
        const val SORT_RECENT = "recent"

        @JvmStatic
        fun newInstance(): SeriesWorksRankFragment = SeriesWorksRankFragment()
    }
}

@AndroidEntryPoint
class SeriesWorksFeedFragment : FeedFragment(), HarvestBottomPaddingHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val kind: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_KIND)) {
            SeriesWorksRankFragment.KIND_NOVEL -> SeriesWorksRankFragment.KIND_NOVEL
            else -> SeriesWorksRankFragment.KIND_MANGA
        }
    }

    private val sort: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_SORT)) {
            SeriesWorksRankFragment.SORT_RECENT -> SeriesWorksRankFragment.SORT_RECENT
            else -> SeriesWorksRankFragment.SORT_POPULAR
        }
    }

    private val seriesGlide: RequestManager by lazy { Glide.with(this) }
    private val coverTransition by lazy(LazyThreadSafetyMode.NONE) {
        DrawableTransitionOptions().transition(PreviewImageTransitionFactory(requireContext()))
    }
    private var lastReportedCover: String? = null
    private var lastReportedTotal: Int? = null
    private var pendingBottomPaddingPx: Int = 0

    override val feedViewModel by feedViewModels(autoLoad = true) {
        val k = kind
        val s = sort
        SeriesWorksFeedSource(kind = k, sort = s)
    }

    override val applyBottomSafeInset: Boolean = false

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.SERIES_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val cover = HarvestRankTotalCache.heroCoverFor(TemplateRoute.SERIES_WORKS, "$kind:$sort")
        val total = HarvestRankTotalCache.totalFor(TemplateRoute.SERIES_WORKS, "$kind:$sort")
        if ((cover != null && cover != lastReportedCover) || (total != null && total != lastReportedTotal)) {
            if (cover != null) lastReportedCover = cover
            if (total != null) lastReportedTotal = total
            (parentFragment as? HarvestRankShowcaseHost)?.onShowcaseHeroMeta(lastReportedCover, lastReportedTotal)
        }
        return applyRankPreviewGate(TemplateRoute.SERIES_WORKS, entitlements, analytics, visibleItems, state)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.SERIES_WORKS, analytics) { rerenderFeedState() }
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        seriesRenderer(),
        rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        },
    )

    override fun onListReady(listView: RecyclerView) {
        listView.addItemDecoration(LinearItemDecoration(12.ppppx))
        if (pendingBottomPaddingPx > 0) {
            listView.clipToPadding = false
            listView.updatePadding(bottom = pendingBottomPaddingPx)
        }
    }

    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.clipToPadding = false
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    private fun seriesRenderer() =
        feedRenderer<SeriesRankFeedItem, CellSeriesV3Binding>(
            inflate = CellSeriesV3Binding::inflate,
            create = { cell ->
                SeriesCard.setup(cell.binding)
                cell.binding.root.setOnClick { cell.itemOrNull?.let { openSeries(it) } }
                cell.binding.userHead.setOnClick { cell.itemOrNull?.let { openAuthor(it) } }
                cell.binding.author.setOnClick { cell.itemOrNull?.let { openAuthor(it) } }
            },
            recycle = { cell ->
                cell.binding.cover.clearGlideOnRecycle()
                cell.binding.userHead.clearGlideOnRecycle()
            },
        ) { cell ->
            val item = cell.item
            SeriesCard.bind(
                cell.binding,
                SeriesCardModel(
                    title = item.title,
                    coverUrl = item.coverUrl,
                    countText = getString(R.string.episode_number, item.workCount),
                    subtitle = getString(
                        R.string.series_total_bookmarks,
                        formatRankCount(item.totalBookmarks),
                    ),
                    subtitleAccent = true,
                    authorName = item.userName,
                    authorHeadUrl = item.userHeadUrl,
                    rank = item.rank,
                ),
                seriesGlide,
                coverTransition = coverTransition,
            )
        }

    private fun openSeries(item: SeriesRankFeedItem) {
        if (item.seriesId == 0L) return
        val intent = Intent(requireContext(), TemplateActivity::class.java)
        if (item.type == RankType.NOVEL) {
            intent.putExtra(NovelSeriesFragment.ARG_SERIES_ID, item.seriesId)
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOVEL_SERIES.key)
        } else {
            intent.putExtra(IllustSeriesFragment.ARG_SERIES_ID, item.seriesId)
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANGA_SERIES_DETAIL.key)
        }
        startActivity(intent)
    }

    private fun openAuthor(item: SeriesRankFeedItem) {
        if (item.userId == 0L) return
        startActivity(
            Intent(requireContext(), UActivity::class.java).apply {
                putExtra(Params.USER_ID, item.userId)
            },
        )
    }

    companion object {
        private const val ARG_KIND = "series_works_kind"
        private const val ARG_SORT = "series_works_sort"

        @JvmStatic
        fun newInstance(kind: String, sort: String): SeriesWorksFeedFragment =
            SeriesWorksFeedFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_KIND, kind)
                    putString(ARG_SORT, sort)
                }
            }
    }
}

class SeriesWorksFeedSource(
    private val kind: String = SeriesWorksRankFragment.KIND_MANGA,
    private val sort: String = SeriesWorksRankFragment.SORT_POPULAR,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.seriesWorks(
            kind = kind,
            sort = sort,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        HarvestRankTotalCache.record(TemplateRoute.SERIES_WORKS, "$kind:$sort", page.total)
        val (items, firstSfwCover) = withContext(Dispatchers.Default) {
            val mapped = page.items.mapIndexedNotNull { idx, item -> mapSeriesWorkItem(item, idx + 1) }
            val sfwCover = page.items.firstNotNullOfOrNull { extractSfwHeroCoverUrl(it.bean) }
            mapped to sfwCover
        }
        HarvestRankTotalCache.recordHeroCover(
            route = TemplateRoute.SERIES_WORKS,
            slice = "$kind:$sort",
            coverUrl = firstSfwCover,
            replace = cursor == null,
        )
        return FeedPage(
            items,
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
        internal fun mapSeriesWorkItem(item: SeriesWorkItem, fallbackRank: Int): SeriesRankFeedItem? {
            if (item.series_id <= 0L) return null
            val type = if (item.kind == SeriesWorksRankFragment.KIND_NOVEL) RankType.NOVEL else RankType.MANGA
            return SeriesRankFeedItem(
                type = type,
                seriesId = item.series_id,
                title = item.title,
                workCount = item.work_count,
                totalBookmarks = item.total_bookmarks,
                userId = item.user?.id ?: 0L,
                userName = item.user?.name.orEmpty(),
                userHeadUrl = item.user?.profile_image_urls?.medium,
                coverUrl = extractCoverUrl(item.bean),
                rank = item.position.takeIf { it > 0 } ?: fallbackRank,
            )
        }

        internal fun extractCoverUrl(bean: JsonElement?): String? {
            val obj = bean?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val urls = obj.get("image_urls")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            return urls.get("medium").asNonBlankString()
                ?: urls.get("large").asNonBlankString()
                ?: urls.get("square_medium").asNonBlankString()
        }

        internal fun extractSfwHeroCoverUrl(bean: JsonElement?): String? {
            val obj = bean?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val xRestrict = obj.get("x_restrict")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asInt ?: return null
            if (xRestrict != 0) return null
            val tags = obj.get("tags")?.takeIf { it.isJsonArray }?.asJsonArray
            if (tags != null) {
                for (el in tags) {
                    val tagName = el?.takeIf { it.isJsonObject }?.asJsonObject?.get("name").asNonBlankString()
                        ?: continue
                    if (tagName.equals("R-18", ignoreCase = true) || tagName.equals("R-18G", ignoreCase = true)) {
                        return null
                    }
                }
            }
            return extractCoverUrl(obj)?.takeIf { it.startsWith("https://") }
        }

        private fun JsonElement?.asNonBlankString(): String? =
            this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
    }
}

/**
 * 精选小说榜 —— 打自建服务端 pixshaft-api 的 `/v1/discover/novel-works`。
 * 篇幅切换：全部精选（默认且支持 MAX 预览）/ 短篇 / 中篇 / 长篇；内联排序胶囊：按热度 / 最近更新。
 */
@AndroidEntryPoint
class NovelWorksRankFragment : HarvestRankShowcaseFragment() {

    override val rankRoute: TemplateRoute get() = TemplateRoute.NOVEL_WORKS
    override val titleRes: Int get() = R.string.novel_works_rank_title
    override val subtitleRes: Int get() = R.string.discover_rank_desc_novel_works
    override val primaryOptions: List<HarvestRankOption> = listOf(
        HarvestRankOption(LENGTH_ALL, R.string.novel_works_tab_all),
        HarvestRankOption(LENGTH_SHORT, R.string.novel_works_tab_short),
        HarvestRankOption(LENGTH_MEDIUM, R.string.novel_works_tab_medium),
        HarvestRankOption(LENGTH_LONG, R.string.novel_works_tab_long),
    )
    override val sortOptions: List<HarvestRankOption> = listOf(
        HarvestRankOption(SORT_POPULAR, R.string.series_works_sort_popular),
        HarvestRankOption(SORT_RECENT, R.string.series_works_sort_recent),
    )

    override fun createFeedFragment(primaryKey: String, sortKey: String?): Fragment =
        NovelWorksFeedFragment.newInstance(
            length = primaryKey,
            sort = sortKey ?: SORT_POPULAR,
        )

    companion object {
        const val LENGTH_ALL = "all"
        const val LENGTH_SHORT = "short"
        const val LENGTH_MEDIUM = "medium"
        const val LENGTH_LONG = "long"
        const val SORT_POPULAR = "popular"
        const val SORT_RECENT = "recent"

        @JvmStatic
        fun newInstance(): NovelWorksRankFragment = NovelWorksRankFragment()
    }
}

@AndroidEntryPoint
class NovelWorksFeedFragment : NovelFeedFragment(), HarvestBottomPaddingHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val length: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_LENGTH)) {
            NovelWorksRankFragment.LENGTH_SHORT -> NovelWorksRankFragment.LENGTH_SHORT
            NovelWorksRankFragment.LENGTH_MEDIUM -> NovelWorksRankFragment.LENGTH_MEDIUM
            NovelWorksRankFragment.LENGTH_LONG -> NovelWorksRankFragment.LENGTH_LONG
            else -> NovelWorksRankFragment.LENGTH_ALL
        }
    }

    private val sort: String by lazy(LazyThreadSafetyMode.NONE) {
        when (requireArguments().getString(ARG_SORT)) {
            NovelWorksRankFragment.SORT_RECENT -> NovelWorksRankFragment.SORT_RECENT
            else -> NovelWorksRankFragment.SORT_POPULAR
        }
    }

    private var lastReportedCover: String? = null
    private var lastReportedTotal: Int? = null
    private var pendingBottomPaddingPx: Int = 0

    override val trustItemFollowState: Boolean get() = false

    override val feedViewModel by feedViewModels(autoLoad = true) {
        val len = length
        val s = sort
        NovelWorksFeedSource(length = len, sort = s)
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.NOVEL_WORKS, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val cover = visibleItems.asSequence()
            .filterIsInstance<NovelFeedItem>()
            .map { it.novel }
            .filter { (it.x_restrict ?: 0) == 0 }
            .mapNotNull { it.image_urls?.medium ?: it.image_urls?.large ?: it.image_urls?.square_medium }
            .firstOrNull { it.startsWith("https://") }
        val total = HarvestRankTotalCache.totalFor(TemplateRoute.NOVEL_WORKS, "$length:$sort")
        if ((cover != null && cover != lastReportedCover) || (total != null && total != lastReportedTotal)) {
            if (cover != null) lastReportedCover = cover
            if (total != null) lastReportedTotal = total
            (parentFragment as? HarvestRankShowcaseHost)?.onShowcaseHeroMeta(lastReportedCover, lastReportedTotal)
        }
        return applyRankPreviewGate(TemplateRoute.NOVEL_WORKS, entitlements, analytics, visibleItems, state)
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        if (pendingBottomPaddingPx > 0) {
            listView.clipToPadding = false
            listView.updatePadding(bottom = pendingBottomPaddingPx)
        }
    }

    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.clipToPadding = false
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeRankEntitlement(entitlements, TemplateRoute.NOVEL_WORKS, analytics) {
            rerenderFeedState()
        }
    }

    companion object {
        private const val ARG_LENGTH = "novel_works_length"
        private const val ARG_SORT = "novel_works_sort"

        @JvmStatic
        fun newInstance(length: String, sort: String = NovelWorksRankFragment.SORT_POPULAR): NovelWorksFeedFragment =
            NovelWorksFeedFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_LENGTH, length)
                    putString(ARG_SORT, sort)
                }
            }
    }
}

class NovelWorksFeedSource(
    private val length: String = NovelWorksRankFragment.LENGTH_ALL,
    private val sort: String = NovelWorksRankFragment.SORT_POPULAR,
    private val limit: Int = 30,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val resumed = RankPreviewPaging.isResume(cursor)
        val page = Client.pixshaft.novelWorks(
            length = length,
            sort = sort,
            r18 = corpusMaxRestrict(),
            limit = limit,
            cursor = cursor.takeUnless { resumed },
        )
        HarvestRankTotalCache.record(TemplateRoute.NOVEL_WORKS, "$length:$sort", page.total)
        val items = withContext(Dispatchers.Default) {
            page.items.mapNotNull(::mapNovelWorkItem)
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
        internal fun mapNovelWorkItem(item: NovelWorkItem): NovelFeedItem? {
            val bean = item.bean ?: return null
            val score = if (item.pixiv_bookmarks > 0) item.pixiv_bookmarks.toFloat() else null
            return NovelFeedItem.of(bean.copy(is_bookmarked = false), trendingScore = score)
        }
    }
}

private object HarvestRankTotalCache {
    private val totals = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val heroCovers = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun record(route: TemplateRoute, slice: String, total: Int) {
        if (total > 0) totals["${route.name}:$slice"] = total
    }

    fun totalFor(route: TemplateRoute, slice: String): Int? = totals["${route.name}:$slice"]

    fun recordHeroCover(route: TemplateRoute, slice: String, coverUrl: String?, replace: Boolean) {
        val key = "${route.name}:$slice"
        if (coverUrl != null) {
            if (replace) heroCovers[key] = coverUrl else heroCovers.putIfAbsent(key, coverUrl)
        } else if (replace) {
            heroCovers.remove(key)
        }
    }

    fun heroCoverFor(route: TemplateRoute, slice: String): String? = heroCovers["${route.name}:$slice"]
}

private fun firstSfwIllustCover(items: List<FeedItem>): String? =
    items.asSequence()
        .filterIsInstance<IllustFeedItem>()
        .map { it.illust }
        .filter { !it.isR18File() }
        .mapNotNull { it.image_urls?.medium ?: it.image_urls?.large ?: it.image_urls?.square_medium }
        .firstOrNull { it.startsWith("https://") }
