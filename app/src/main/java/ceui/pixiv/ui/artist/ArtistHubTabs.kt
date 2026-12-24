package ceui.pixiv.ui.artist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.shaftapi.ArtistHubHotTag
import ceui.pixiv.shaftapi.ArtistHubToolBucket
import ceui.pixiv.ui.artlist.ARTLIST_CONTENT_MAX_WIDTH_DP
import ceui.pixiv.ui.artlist.ArtlistDropdownTrigger
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.CorpusHeroCoverListener
import ceui.pixiv.ui.prime.CorpusScrollablePage
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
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
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

// ── Shared chip pill builder for Artist Hub tabs ─────────────────────────────

internal fun styleArtistFilterPill(
    pill: LinearLayout,
    palette: V3Palette,
    selected: Boolean,
    accentFill: Boolean = false,
) {
    val ctx = pill.context
    val fill = when {
        selected && accentFill -> 0xFF059669.toInt()
        selected -> palette.primary
        else -> palette.cardFill
    }
    val stroke = if (selected) Color.TRANSPARENT else palette.cardHairline
    val ink = if (selected) Color.WHITE else ctx.color(R.color.v3_text_1)
    pill.background = ctx.ripple(
        shape(ctx.dpF(999f), fill, stroke, ctx.hairlinePx()),
        shape(ctx.dpF(999f), Color.WHITE),
    )
    (pill.getChildAt(0) as? TextView)?.apply {
        setTextColor(ink)
        typeface = ctx.v3Font(if (selected) 700 else 500)
    }
}

internal fun buildArtistFilterPill(
    ctx: Context,
    palette: V3Palette,
    text: CharSequence,
    selected: Boolean,
    accentFill: Boolean = false,
    onClick: () -> Unit,
): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = ctx.dp(34)
    setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
    isClickable = true
    isFocusable = true
    pressScale(0.95f)
    setOnClickListener { v ->
        WitHaptics.tick(v)
        onClick()
    }
    addView(
        ctx.label(text, 12.5f, if (selected) 700 else 500, ctx.color(R.color.v3_text_1)).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        },
        LinearLayout.LayoutParams(-2, -2),
    )
    styleArtistFilterPill(this, palette, selected, accentFill)
}

// ── Tab 0: Multi-dimensional Explore ─────────────────────────────────────────

@AndroidEntryPoint
internal class ArtistHubExploreTabFragment :
    Fragment(),
    CorpusScrollablePage,
    CorpusHeroCoverListener {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var toolbar: ArtistExploreToolbarView? = null
    private var feedContainer: FrameLayout? = null
    private var mountedKey: String? = null
    private var bottomPaddingPx: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
        }

        toolbar = ArtistExploreToolbarView(
            context = ctx,
            onSelectKind = { kind -> updateQueryOrGate { it.copy(kind = kind) } },
            onSelectSort = { sort -> updateQueryOrGate { it.copy(sort = sort) } },
            onToggleRequest = { enabled -> updateQueryOrGate { it.copy(acceptRequest = enabled) } },
            onToggleProfile = { enabled -> updateQueryOrGate { it.copy(hasProfile = enabled) } },
            onToggleExcludeAi = { enabled -> updateQueryOrGate { it.copy(excludeAi = enabled) } },
            onReset = { parentHub?.hubModel?.resetExploreFilters() },
            readQuery = { parentHub?.hubModel?.exploreQuery?.value ?: ArtistHubQuery() },
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        val host = FrameLayout(ctx)
        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_explore_feed_host }
        host.addView(feedContainer, FrameLayout.LayoutParams(-1, -1))
        root.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(hubModel.exploreQuery, hubModel.viewerKey) { q, viewer -> q to viewer }
                        .collect { (q, viewer) ->
                            toolbar?.bind(q)
                            syncFeedMount(q, viewer)
                        }
                }
                launch {
                    entitlements.snapshot.collect { snap ->
                        val cur = hubModel.exploreQuery.value
                        if (!snap.hasRankAccess(MembershipTier.MAX) && !cur.allowsFirstPagePreview()) {
                            hubModel.resetExploreFilters()
                        } else {
                            syncFeedMount(cur, hubModel.viewerKey.value)
                        }
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        toolbar?.dismissMenus()
        toolbar = null
        feedContainer = null
        mountedKey = null
        super.onDestroyView()
    }

    override fun onCorpusHeroCoverCandidate(url: String) {
        parentHub?.onCorpusHeroCoverCandidate(url)
    }

    override fun canScrollVerticallyUp(): Boolean =
        (currentChildFeed() as? CorpusScrollablePage)?.canScrollVerticallyUp() == true

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? CorpusScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val hub = parentHub?.hubModel
        if (hub?.statsState?.value is ArtistHubStatsState.Error) {
            hub.ensureStatsLoaded()
        }
        (currentChildFeed() as? CorpusScrollablePage)?.triggerRefresh()
    }

    private fun updateQueryOrGate(transform: (ArtistHubQuery) -> ArtistHubQuery) {
        val current = parentHub?.hubModel?.exploreQuery?.value ?: ArtistHubQuery()
        val candidate = transform(current)
        if (candidate == current) return
        if (!entitlements.hasAccess(MembershipTier.MAX) && !candidate.allowsFirstPagePreview()) {
            if (showRankUpgradeSheet(TemplateRoute.ARTIST_HUB, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.ARTIST_HUB,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            toolbar?.bind(current)
            return
        }
        parentHub?.hubModel?.updateExploreQuery(transform)
    }

    private fun syncFeedMount(query: ArtistHubQuery, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }
}

private class ArtistExploreToolbarView(
    context: Context,
    private val onSelectKind: (ArtistHubKind) -> Unit,
    private val onSelectSort: (ArtistHubSort) -> Unit,
    private val onToggleRequest: (Boolean) -> Unit,
    private val onToggleProfile: (Boolean) -> Unit,
    private val onToggleExcludeAi: (Boolean) -> Unit,
    private val onReset: () -> Unit,
    private val readQuery: () -> ArtistHubQuery,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private var activeMenu: WitLiquidGlassMenu? = null
    private var currentQuery = ArtistHubQuery()
    private var hasBoundOnce = false

    private val kindTrigger = ArtlistDropdownTrigger(context).apply {
        setOnClickListener { openKindMenu() }
    }
    private val sortTrigger = ArtlistDropdownTrigger(context).apply {
        setOnClickListener { openSortMenu() }
    }
    private val filterTrigger = ArtlistDropdownTrigger(context).apply {
        setOnClickListener { openFilterMenu() }
    }

    private val activeStrip = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), 0, context.dp(16), context.dp(8))
        isVisible = false
    }
    private val activeChipsRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val activeScroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(activeChipsRow, LayoutParams(-2, -2))
    }
    private val resetBtn = context.label(
        context.getString(R.string.artist_hub_filter_reset),
        12f,
        600,
        palette.textAccent,
    ).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(34)
        setPadding(context.dp(10), context.dp(4), context.dp(4), context.dp(4))
        background = context.ripple(null, shape(context.dpF(10f), Color.WHITE))
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        setOnClickListener { v ->
            WitHaptics.tick(v)
            onReset()
        }
    }

    private val mainRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(6))
        addView(kindTrigger, LayoutParams(-2, -2))
        addView(View(context), LayoutParams(context.dp(8), 1, 1f))
        addView(sortTrigger, LayoutParams(-2, -2))
        addView(
            filterTrigger,
            LayoutParams(-2, -2).apply { marginStart = context.dp(4) },
        )
    }

    private val mainScroller = HorizontalScrollView(context).apply {
        isFillViewport = true
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(mainRow, FrameLayout.LayoutParams(-2, -2))
    }

    init {
        orientation = VERTICAL
        addView(
            mainScroller,
            LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        activeStrip.addView(activeScroller, LayoutParams(0, -2, 1f))
        activeStrip.addView(resetBtn, LayoutParams(-2, -2))
        addView(
            activeStrip,
            LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        addView(
            View(context).apply {
                setBackgroundColor(palette.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(-1, context.hairlinePx()),
        )
        bind(currentQuery)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val capped = minOf(MeasureSpec.getSize(widthMeasureSpec), context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (mainScroller.layoutParams.width != capped) mainScroller.layoutParams.width = capped
        if (activeStrip.layoutParams.width != capped) activeStrip.layoutParams.width = capped
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun dismissMenus() {
        activeMenu?.dismiss()
        activeMenu = null
    }

    fun bind(query: ArtistHubQuery) {
        if (hasBoundOnce && query == currentQuery) return
        hasBoundOnce = true
        currentQuery = query
        val kindLabel = when (query.kind) {
            ArtistHubKind.ALL -> context.getString(R.string.artist_hub_kind_all)
            ArtistHubKind.ILLUST -> context.getString(R.string.artist_hub_kind_illust)
            ArtistHubKind.MANGA -> context.getString(R.string.artist_hub_kind_manga)
            ArtistHubKind.NOVEL -> context.getString(R.string.artist_hub_kind_novel)
        }
        kindTrigger.render(
            label = kindLabel,
            tone = if (query.kind == ArtistHubKind.ALL) {
                ArtlistDropdownTrigger.Tone.NEUTRAL
            } else {
                ArtlistDropdownTrigger.Tone.ACCENT
            },
        )

        val sortLabel = when (query.sort) {
            ArtistHubSort.POPULAR -> context.getString(R.string.artist_hub_sort_short_popular)
            ArtistHubSort.P50 -> context.getString(R.string.artist_hub_sort_short_p50)
            ArtistHubSort.RECENT -> context.getString(R.string.artist_hub_sort_short_recent)
            ArtistHubSort.PROLIFIC -> context.getString(R.string.artist_hub_sort_short_prolific)
        }
        sortTrigger.render(
            label = sortLabel,
            tone = if (query.sort == ArtistHubSort.POPULAR) {
                ArtlistDropdownTrigger.Tone.NEUTRAL
            } else {
                ArtlistDropdownTrigger.Tone.ACCENT
            },
            leadingIconRes = R.drawable.ic_v3_sort_24,
        )

        val filterCount = (if (query.acceptRequest) 1 else 0) +
            (if (query.hasProfile) 1 else 0) +
            (if (query.excludeAi) 1 else 0)
        val filterLabel = if (filterCount == 0) {
            context.getString(R.string.artist_hub_filter_title)
        } else {
            context.getString(R.string.artist_hub_filter_count, filterCount)
        }
        filterTrigger.render(
            label = filterLabel,
            tone = if (filterCount > 0) ArtlistDropdownTrigger.Tone.ACCENT else ArtlistDropdownTrigger.Tone.NEUTRAL,
        )

        activeChipsRow.removeAllViews()
        if (query.acceptRequest) {
            activeChipsRow.addView(removableChip(context.getString(R.string.artist_hub_filter_request_only)) { onToggleRequest(false) })
        }
        if (query.hasProfile) {
            activeChipsRow.addView(removableChip(context.getString(R.string.artist_hub_filter_profile_only)) { onToggleProfile(false) })
        }
        if (query.excludeAi) {
            activeChipsRow.addView(removableChip(context.getString(R.string.artist_hub_filter_exclude_ai)) { onToggleExcludeAi(false) })
        }
        activeStrip.isVisible = activeChipsRow.isNotEmpty()
        activeMenu?.refreshToggles()
    }

    private fun removableChip(text: CharSequence, onRemove: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(10), context.dp(5), context.dp(8), context.dp(5))
            val bg = shape(context.dpF(999f), palette.alpha15, palette.alpha30, context.hairlinePx())
            background = context.ripple(bg, shape(context.dpF(999f), Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                onRemove()
            }
            addView(context.label(text, 11.5f, 600, palette.textAccent).apply { maxLines = 1 }, LayoutParams(-2, -2))
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(context.dp(13), context.dp(13)).apply { marginStart = context.dp(4) },
            )
            layoutParams = LayoutParams(-2, -2).apply { marginEnd = context.dp(6) }
        }

    private fun openKindMenu() {
        dismissMenus()
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(kindTrigger.anchorSurface) {
            borderless = true
            startPlatterColor = kindTrigger.platterColor
            palette = V3Palette.from(context)
            onDismiss = {
                kindTrigger.setExpanded(false)
                if (activeMenu === opened) activeMenu = null
            }
            item(context.getString(R.string.artist_hub_kind_all), checked = currentQuery.kind == ArtistHubKind.ALL) {
                onSelectKind(ArtistHubKind.ALL)
            }
            item(context.getString(R.string.artist_hub_kind_illust), checked = currentQuery.kind == ArtistHubKind.ILLUST) {
                onSelectKind(ArtistHubKind.ILLUST)
            }
            item(context.getString(R.string.artist_hub_kind_manga), checked = currentQuery.kind == ArtistHubKind.MANGA) {
                onSelectKind(ArtistHubKind.MANGA)
            }
            item(context.getString(R.string.artist_hub_kind_novel), checked = currentQuery.kind == ArtistHubKind.NOVEL) {
                onSelectKind(ArtistHubKind.NOVEL)
            }
        }
        opened = menu
        activeMenu = menu
        kindTrigger.setExpanded(menu != null)
    }

    private fun openSortMenu() {
        dismissMenus()
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(sortTrigger.anchorSurface) {
            borderless = true
            startPlatterColor = sortTrigger.platterColor
            palette = V3Palette.from(context)
            onDismiss = {
                sortTrigger.setExpanded(false)
                if (activeMenu === opened) activeMenu = null
            }
            item(context.getString(R.string.artist_hub_sort_popular), checked = currentQuery.sort == ArtistHubSort.POPULAR) {
                onSelectSort(ArtistHubSort.POPULAR)
            }
            item(context.getString(R.string.artist_hub_sort_p50), checked = currentQuery.sort == ArtistHubSort.P50) {
                onSelectSort(ArtistHubSort.P50)
            }
            item(context.getString(R.string.artist_hub_sort_recent), checked = currentQuery.sort == ArtistHubSort.RECENT) {
                onSelectSort(ArtistHubSort.RECENT)
            }
            item(context.getString(R.string.artist_hub_sort_prolific), checked = currentQuery.sort == ArtistHubSort.PROLIFIC) {
                onSelectSort(ArtistHubSort.PROLIFIC)
            }
        }
        opened = menu
        activeMenu = menu
        sortTrigger.setExpanded(menu != null)
    }

    private fun openFilterMenu() {
        dismissMenus()
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(filterTrigger.anchorSurface) {
            borderless = true
            startPlatterColor = filterTrigger.platterColor
            palette = V3Palette.from(context)
            onDismiss = {
                filterTrigger.setExpanded(false)
                if (activeMenu === opened) activeMenu = null
            }
            switchItem(
                label = context.getString(R.string.artist_hub_filter_request_only),
                isChecked = { readQuery().acceptRequest },
                onToggle = onToggleRequest,
            )
            switchItem(
                label = context.getString(R.string.artist_hub_filter_profile_only),
                isChecked = { readQuery().hasProfile },
                onToggle = onToggleProfile,
            )
            switchItem(
                label = context.getString(R.string.artist_hub_filter_exclude_ai),
                isChecked = { readQuery().excludeAi },
                onToggle = onToggleExcludeAi,
            )
        }
        opened = menu
        activeMenu = menu
        filterTrigger.setExpanded(menu != null)
    }
}

// ── Tab 1: Pixiv Request Plaza (约稿广场) ─────────────────────────────────────

@AndroidEntryPoint
internal class ArtistHubRequestTabFragment : Fragment(), CorpusScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var tagsRow: LinearLayout? = null
    private var sortTrigger: ArtlistDropdownTrigger? = null
    private var activeMenu: WitLiquidGlassMenu? = null
    private var feedContainer: FrameLayout? = null
    private var mountedKey: String? = null
    private var renderedTagSignature: List<String> = emptyList()
    private var renderedSelectedTag: String? = null
    private var hasRenderedTags: Boolean = false
    private var bottomPaddingPx: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
        }

        // Top tag pills + sort row
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        }
        tagsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(tagsRow, ViewGroup.LayoutParams(-2, -2))
        }
        bar.addView(scroller, LinearLayout.LayoutParams(0, -2, 1f))
        sortTrigger = ArtlistDropdownTrigger(ctx).apply {
            setOnClickListener { openSortMenu() }
        }
        bar.addView(
            sortTrigger,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(6) },
        )
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()),
        )

        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_request_feed_host }
        root.addView(feedContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    hubModel.statsState,
                    hubModel.requestTag,
                    hubModel.requestSort,
                    hubModel.viewerKey,
                ) { state, tag, sort, viewer ->
                    RequestTabUiState(state, tag, sort, viewer)
                }.collect { ui ->
                    val tags = (ui.statsState as? ArtistHubStatsState.Ready)?.stats?.hot_tags
                        ?.filter { it.request_count > 0 }
                        .orEmpty()
                    renderRequestTags(tags, ui.requestTag)
                    bindSortTrigger(ui.requestSort)
                    syncFeedMount(ui.requestTag, ui.requestSort, ui.viewer)
                }
            }
        }
    }

    override fun onDestroyView() {
        activeMenu?.dismiss()
        activeMenu = null
        tagsRow = null
        sortTrigger = null
        feedContainer = null
        mountedKey = null
        renderedTagSignature = emptyList()
        renderedSelectedTag = null
        hasRenderedTags = false
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        (currentChildFeed() as? CorpusScrollablePage)?.canScrollVerticallyUp() == true

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? CorpusScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val hub = parentHub?.hubModel
        if (hub?.statsState?.value is ArtistHubStatsState.Error) {
            hub.ensureStatsLoaded()
        }
        (currentChildFeed() as? CorpusScrollablePage)?.triggerRefresh()
    }

    private fun renderRequestTags(tags: List<ArtistHubHotTag>, selectedTag: String?) {
        val ctx = context ?: return
        val row = tagsRow ?: return
        val palette = V3Palette.from(ctx)
        val topTags = tags.take(20)
        val signature = topTags.map { "${it.name}:${it.request_count}" }
        if (hasRenderedTags && signature == renderedTagSignature) {
            if (selectedTag == renderedSelectedTag) return
            renderedSelectedTag = selectedTag
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as? LinearLayout ?: continue
                styleArtistFilterPill(pill, palette, selected = pill.tag == selectedTag, accentFill = true)
            }
            return
        }
        hasRenderedTags = true
        renderedTagSignature = signature
        renderedSelectedTag = selectedTag
        row.removeAllViews()

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                palette = palette,
                text = ctx.getString(R.string.artist_hub_request_all_tags),
                selected = selectedTag == null,
                accentFill = true,
            ) {
                parentHub?.hubModel?.selectRequestTag(null)
            }.apply { tag = null },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
        )

        topTags.forEach { tagItem ->
            row.addView(
                buildArtistFilterPill(
                    ctx = ctx,
                    palette = palette,
                    text = "#${tagItem.name} · ${tagItem.request_count}",
                    selected = selectedTag == tagItem.name,
                    accentFill = true,
                ) {
                    parentHub?.hubModel?.selectRequestTag(tagItem.name)
                }.apply { tag = tagItem.name },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
            )
        }
    }

    private fun bindSortTrigger(sort: ArtistHubSort) {
        val ctx = context ?: return
        val label = when (sort) {
            ArtistHubSort.POPULAR -> ctx.getString(R.string.artist_hub_sort_short_popular)
            ArtistHubSort.P50 -> ctx.getString(R.string.artist_hub_sort_short_p50)
            ArtistHubSort.RECENT -> ctx.getString(R.string.artist_hub_sort_short_recent)
            ArtistHubSort.PROLIFIC -> ctx.getString(R.string.artist_hub_sort_short_prolific)
        }
        sortTrigger?.render(
            label = label,
            tone = if (sort == ArtistHubSort.POPULAR) {
                ArtlistDropdownTrigger.Tone.NEUTRAL
            } else {
                ArtlistDropdownTrigger.Tone.ACCENT
            },
            leadingIconRes = R.drawable.ic_v3_sort_24,
        )
    }

    private fun openSortMenu() {
        val ctx = context ?: return
        val trigger = sortTrigger ?: return
        val current = parentHub?.hubModel?.requestSort?.value ?: ArtistHubSort.POPULAR
        activeMenu?.dismiss()
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(trigger.anchorSurface) {
            borderless = true
            startPlatterColor = trigger.platterColor
            palette = V3Palette.from(ctx)
            onDismiss = {
                trigger.setExpanded(false)
                if (activeMenu === opened) activeMenu = null
            }
            item(ctx.getString(R.string.artist_hub_sort_popular), checked = current == ArtistHubSort.POPULAR) {
                parentHub?.hubModel?.selectRequestSort(ArtistHubSort.POPULAR)
            }
            item(ctx.getString(R.string.artist_hub_sort_p50), checked = current == ArtistHubSort.P50) {
                parentHub?.hubModel?.selectRequestSort(ArtistHubSort.P50)
            }
            item(ctx.getString(R.string.artist_hub_sort_recent), checked = current == ArtistHubSort.RECENT) {
                parentHub?.hubModel?.selectRequestSort(ArtistHubSort.RECENT)
            }
        }
        opened = menu
        activeMenu = menu
        trigger.setExpanded(menu != null)
    }

    private fun syncFeedMount(tag: String?, sort: ArtistHubSort, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        val query = ArtistHubQuery(
            apiTab = "request",
            sort = sort,
            tag = tag,
            acceptRequest = true,
        )
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }

    private data class RequestTabUiState(
        val statsState: ArtistHubStatsState,
        val requestTag: String?,
        val requestSort: ArtistHubSort,
        val viewer: ArtistHubViewerKey,
    )
}

// ── Tab 2: Discover Artists by Tag (题材找画师) ────────────────────────────────

@AndroidEntryPoint
internal class ArtistHubTagsTabFragment : Fragment(), CorpusScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var tagsRow: LinearLayout? = null
    private var reqTogglePill: LinearLayout? = null
    private var feedContainer: FrameLayout? = null
    private var statusContainer: LinearLayout? = null
    private var statusProgress: ProgressBar? = null
    private var statusMessage: TextView? = null
    private var statusRetryBtn: LinearLayout? = null
    private var mountedKey: String? = null
    private var renderedTagSignature: List<String> = emptyList()
    private var renderedSelectedTag: String? = null
    private var hasRenderedTags: Boolean = false
    private var renderedReqOnly: Boolean? = null
    private var bottomPaddingPx: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        }
        tagsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(tagsRow, ViewGroup.LayoutParams(-2, -2))
        }
        bar.addView(scroller, LinearLayout.LayoutParams(0, -2, 1f))
        val togglePill = buildArtistFilterPill(
            ctx = ctx,
            palette = palette,
            text = ctx.getString(R.string.artist_hub_badge_request),
            selected = false,
            accentFill = true,
        ) {
            parentHub?.hubModel?.toggleTagRequestOnly()
        }.also { reqTogglePill = it }
        bar.addView(
            togglePill,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(6) },
        )
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()),
        )

        val body = FrameLayout(ctx)
        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_tags_feed_host }
        body.addView(feedContainer, FrameLayout.LayoutParams(-1, -1))

        val progress = ProgressBar(ctx).apply { isVisible = false }.also { statusProgress = it }
        val message = ctx.label(
            ctx.getString(R.string.artist_hub_unavailable),
            13.5f,
            500,
            ctx.color(R.color.v3_text_2),
        ).apply {
            gravity = Gravity.CENTER
            isVisible = false
        }.also { statusMessage = it }
        val retryBtn = buildArtistFilterPill(
            ctx = ctx,
            palette = palette,
            text = ctx.getString(R.string.corpus_stats_retry),
            selected = true,
        ) {
            parentHub?.hubModel?.ensureStatsLoaded()
        }.apply { isVisible = false }.also { statusRetryBtn = it }

        statusContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dp(32), ctx.dp(56), ctx.dp(32), ctx.dp(32))
            isVisible = false
            addView(progress, LinearLayout.LayoutParams(ctx.dp(28), ctx.dp(28)))
            addView(message, LinearLayout.LayoutParams(-2, -2))
            addView(retryBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(14) })
        }
        body.addView(statusContainer, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    hubModel.statsState,
                    hubModel.selectedTag,
                    hubModel.tagRequestOnly,
                    hubModel.viewerKey,
                ) { state, tag, reqOnly, viewer ->
                    TagsTabUiState(state, tag, reqOnly, viewer)
                }.collect { ui ->
                    val tags = (ui.statsState as? ArtistHubStatsState.Ready)?.stats?.hot_tags.orEmpty()
                    if (ui.selectedTag == null && tags.isNotEmpty()) {
                        hubModel.selectTag(tags.first().name)
                        return@collect
                    }
                    renderTags(tags, ui.selectedTag)
                    renderRequestToggle(ui.tagRequestOnly)
                    renderFallbackStatus(ui.statsState, ui.selectedTag)
                    syncFeedMount(ui.selectedTag, ui.tagRequestOnly, ui.viewer)
                }
            }
        }
    }

    override fun onDestroyView() {
        tagsRow = null
        reqTogglePill = null
        feedContainer = null
        statusContainer = null
        statusProgress = null
        statusMessage = null
        statusRetryBtn = null
        mountedKey = null
        renderedTagSignature = emptyList()
        renderedSelectedTag = null
        hasRenderedTags = false
        renderedReqOnly = null
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        (currentChildFeed() as? CorpusScrollablePage)?.canScrollVerticallyUp() == true

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? CorpusScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val child = currentChildFeed() as? CorpusScrollablePage
        if (child != null) {
            val hub = parentHub?.hubModel
            if (hub?.statsState?.value is ArtistHubStatsState.Error) {
                hub.ensureStatsLoaded()
            }
            child.triggerRefresh()
        } else {
            parentHub?.hubModel?.ensureStatsLoaded()
        }
    }

    private fun renderFallbackStatus(state: ArtistHubStatsState, selectedTag: String?) {
        val container = statusContainer ?: return
        if (!selectedTag.isNullOrBlank()) {
            container.isVisible = false
            return
        }
        when (state) {
            ArtistHubStatsState.Loading -> {
                container.isVisible = true
                statusProgress?.isVisible = true
                statusMessage?.isVisible = false
                statusRetryBtn?.isVisible = false
            }
            ArtistHubStatsState.Error -> {
                container.isVisible = true
                statusProgress?.isVisible = false
                statusMessage?.isVisible = true
                statusRetryBtn?.isVisible = true
            }
            is ArtistHubStatsState.Ready -> {
                val empty = state.stats.hot_tags.isEmpty()
                container.isVisible = empty
                statusProgress?.isVisible = false
                statusMessage?.isVisible = empty
                statusRetryBtn?.isVisible = empty
            }
        }
    }

    private fun renderTags(tags: List<ArtistHubHotTag>, selectedTag: String?) {
        val ctx = context ?: return
        val row = tagsRow ?: return
        val palette = V3Palette.from(ctx)
        val hasCustomPinned = selectedTag != null && tags.none { it.name == selectedTag }
        val signature = buildList(tags.size + 1) {
            if (hasCustomPinned) add("custom:$selectedTag")
            tags.forEach { add("${it.name}:${it.artist_count}") }
        }
        if (hasRenderedTags && signature == renderedTagSignature) {
            if (selectedTag == renderedSelectedTag) return
            renderedSelectedTag = selectedTag
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as? LinearLayout ?: continue
                styleArtistFilterPill(pill, palette, selected = pill.tag == selectedTag)
            }
            return
        }
        hasRenderedTags = true
        renderedTagSignature = signature
        renderedSelectedTag = selectedTag
        row.removeAllViews()

        // If user clicked a tag chip from an artist card that isn't in hot_tags, keep it pinned first!
        if (hasCustomPinned && selectedTag != null) {
            row.addView(
                buildArtistFilterPill(ctx, palette, "#$selectedTag", selected = true) {
                    parentHub?.hubModel?.selectTag(selectedTag)
                }.apply { tag = selectedTag },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
            )
        }
        tags.forEach { tagItem ->
            row.addView(
                buildArtistFilterPill(
                    ctx = ctx,
                    palette = palette,
                    text = "#${tagItem.name} · ${tagItem.artist_count}",
                    selected = selectedTag == tagItem.name,
                ) {
                    parentHub?.hubModel?.selectTag(tagItem.name)
                }.apply { tag = tagItem.name },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
            )
        }
    }

    private fun renderRequestToggle(reqOnly: Boolean) {
        if (renderedReqOnly == reqOnly) return
        val ctx = context ?: return
        val pill = reqTogglePill ?: return
        renderedReqOnly = reqOnly
        styleArtistFilterPill(pill, V3Palette.from(ctx), selected = reqOnly, accentFill = true)
    }

    private fun syncFeedMount(tag: String?, reqOnly: Boolean, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        if (tag.isNullOrBlank()) {
            val existing = currentChildFeed()
            if (existing != null && isAdded && !childFragmentManager.isStateSaved) {
                childFragmentManager.beginTransaction().remove(existing).commit()
                mountedKey = null
            }
            return
        }
        val query = ArtistHubQuery(
            apiTab = "all",
            tag = tag,
            acceptRequest = reqOnly,
        )
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }

    private data class TagsTabUiState(
        val statsState: ArtistHubStatsState,
        val selectedTag: String?,
        val tagRequestOnly: Boolean,
        val viewer: ArtistHubViewerKey,
    )
}

// ── Tab 3: Spotlight Profiles & Drawing Tool Lenses (特色档案) ─────────────────

@AndroidEntryPoint
internal class ArtistHubArchiveTabFragment : Fragment(), CorpusScrollablePage {

    private val parentHub: ArtistHubFragment?
        get() = parentFragment as? ArtistHubFragment

    private var lensRow: LinearLayout? = null
    private var feedContainer: FrameLayout? = null
    private var mountedKey: String? = null
    private var renderedToolSignature: List<String> = emptyList()
    private var renderedActiveKey: String? = null
    private var hasRenderedLenses: Boolean = false
    private var bottomPaddingPx: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
        }

        lensRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(lensRow, ViewGroup.LayoutParams(-2, -2))
        }
        root.addView(scroller, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()),
        )

        feedContainer = FrameLayout(ctx).apply { id = R.id.artist_hub_archive_feed_host }
        root.addView(feedContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    hubModel.statsState,
                    hubModel.archiveLens,
                    hubModel.selectedTool,
                    hubModel.viewerKey,
                ) { state, lens, tool, viewer ->
                    ArchiveTabUiState(state, lens, tool, viewer)
                }.collect { ui ->
                    val tools = (ui.statsState as? ArtistHubStatsState.Ready)?.stats?.tool_buckets.orEmpty()
                    renderLenses(tools, ui.lens, ui.selectedTool)
                    syncFeedMount(ui.lens, ui.selectedTool, ui.viewer)
                }
            }
        }
    }

    override fun onDestroyView() {
        lensRow = null
        feedContainer = null
        mountedKey = null
        renderedToolSignature = emptyList()
        renderedActiveKey = null
        hasRenderedLenses = false
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        (currentChildFeed() as? CorpusScrollablePage)?.canScrollVerticallyUp() == true

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPx)
    }

    override fun scrollPageToTop() {
        (currentChildFeed() as? CorpusScrollablePage)?.scrollPageToTop()
    }

    override fun triggerRefresh() {
        val hub = parentHub?.hubModel
        if (hub?.statsState?.value is ArtistHubStatsState.Error) {
            hub.ensureStatsLoaded()
        }
        (currentChildFeed() as? CorpusScrollablePage)?.triggerRefresh()
    }

    private fun renderLenses(
        tools: List<ArtistHubToolBucket>,
        lens: ArtistHubArchiveLens,
        selectedTool: String?,
    ) {
        val ctx = context ?: return
        val row = lensRow ?: return
        val palette = V3Palette.from(ctx)
        val activeKey = when (lens) {
            ArtistHubArchiveLens.PROLIFIC -> "prolific"
            ArtistHubArchiveLens.SERIES -> "series"
            ArtistHubArchiveLens.TOOL -> "tool:${selectedTool.orEmpty()}"
        }
        val signature = tools.map { "${it.key}:${it.count}" }
        if (hasRenderedLenses && signature == renderedToolSignature) {
            if (activeKey == renderedActiveKey) return
            renderedActiveKey = activeKey
            for (i in 0 until row.childCount) {
                val pill = row.getChildAt(i) as? LinearLayout ?: continue
                styleArtistFilterPill(pill, palette, selected = pill.tag == activeKey)
            }
            return
        }
        hasRenderedLenses = true
        renderedToolSignature = signature
        renderedActiveKey = activeKey
        row.removeAllViews()

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                palette = palette,
                text = ctx.getString(R.string.artist_hub_lens_prolific),
                selected = activeKey == "prolific",
            ) {
                parentHub?.hubModel?.selectArchiveLens(ArtistHubArchiveLens.PROLIFIC)
            }.apply { tag = "prolific" },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
        )

        row.addView(
            buildArtistFilterPill(
                ctx = ctx,
                palette = palette,
                text = ctx.getString(R.string.artist_hub_lens_series),
                selected = activeKey == "series",
            ) {
                parentHub?.hubModel?.selectArchiveLens(ArtistHubArchiveLens.SERIES)
            }.apply { tag = "series" },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
        )

        tools.forEach { bucket ->
            val toolTag = "tool:${bucket.key}"
            row.addView(
                buildArtistFilterPill(
                    ctx = ctx,
                    palette = palette,
                    text = "${bucket.label} · ${bucket.count}",
                    selected = activeKey == toolTag,
                ) {
                    parentHub?.hubModel?.selectArchiveTool(bucket.key)
                }.apply { tag = toolTag },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
            )
        }
    }

    private fun syncFeedMount(lens: ArtistHubArchiveLens, tool: String?, viewer: ArtistHubViewerKey) {
        val container = feedContainer ?: return
        val query = when (lens) {
            ArtistHubArchiveLens.PROLIFIC -> ArtistHubQuery(apiTab = "prolific", sort = ArtistHubSort.PROLIFIC)
            ArtistHubArchiveLens.SERIES -> ArtistHubQuery(apiTab = "series", sort = ArtistHubSort.POPULAR)
            ArtistHubArchiveLens.TOOL -> ArtistHubQuery(apiTab = "all", tool = tool ?: "csp", hasProfile = true)
        }
        val key = query.mountKey(viewer.uid, viewer.r18)
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
            return
        }
        if (!isAdded || childFragmentManager.isStateSaved) return
        mountedKey = key
        childFragmentManager.beginTransaction()
            .replace(container.id, ArtistHubFeedFragment.newDirectory(query, viewer.r18), key)
            .commit()
        container.post {
            (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }

    private data class ArchiveTabUiState(
        val statsState: ArtistHubStatsState,
        val lens: ArtistHubArchiveLens,
        val selectedTool: String?,
        val viewer: ArtistHubViewerKey,
    )
}
