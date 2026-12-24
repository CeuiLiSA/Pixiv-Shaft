package ceui.pixiv.ui.prime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.network.ShaftApiV2
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.CorpusTag
import ceui.pixiv.ui.artlist.ARTLIST_CONTENT_MAX_WIDTH_DP
import ceui.pixiv.ui.artlist.ArtlistRatingSegmentedControl
import ceui.pixiv.ui.artlist.artlistSectionHeader
import ceui.pixiv.ui.artlist.artlistTagChipColors
import ceui.pixiv.ui.common.addUserCardDecoration
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankPreviewPaging
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import java.text.NumberFormat
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

// ── Tab 0: Full-Corpus Works Explore ─────────────────────────────────────────

@AndroidEntryPoint
internal class CorpusExploreTabFragment :
    Fragment(),
    CorpusScrollablePage,
    CorpusHeroCoverListener,
    CorpusResetFilterHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val parentHub: CorpusHubFragment?
        get() = parentFragment as? CorpusHubFragment

    private var filterToolbar: CorpusFilterToolbarView? = null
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

        val toolbar = CorpusFilterToolbarView(
            context = ctx,
            allowShelfSort = false,
            onSelectKind = { kind ->
                updateQueryOrGate(
                    filterKey = Analytics.CorpusFilterKey.KIND,
                    filterValue = kind.toFilterValue(),
                    method = Analytics.CorpusFilterMethod.CONTROL,
                ) { it.copy(kind = kind) }
            },
            onSelectSort = { sort ->
                updateQueryOrGate(
                    filterKey = Analytics.CorpusFilterKey.SORT,
                    filterValue = sort.toFilterValue(),
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(sort = sort) }
            },
            onSelectMinBookmarks = { min ->
                updateQueryOrGate(
                    filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                    filterValue = minBookmarksToFilterValue(min),
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(minBookmarks = min) }
            },
            onToggleExcludeAi = { noAi ->
                updateQueryOrGate(
                    filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                    filterValue = if (noAi) Analytics.CorpusFilterValue.ON else Analytics.CorpusFilterValue.OFF,
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(excludeAi = noAi) }
            },
            onResetFilters = {
                analytics.corpusFilter(
                    scope = Analytics.CorpusScope.EXPLORE,
                    key = Analytics.CorpusFilterKey.RESET,
                    value = Analytics.CorpusFilterValue.RESET,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusFilterMethod.CONTROL,
                )
                parentHub?.hubModel?.resetExploreFilters()
            },
            readExcludeAi = { parentHub?.hubModel?.exploreQuery?.value?.excludeAi == true },
            onRemoveMinBookmarksChip = {
                updateQueryOrGate(
                    filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                    filterValue = Analytics.CorpusFilterValue.BM_ANY,
                    method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                ) { it.copy(minBookmarks = 0) }
            },
            onRemoveExcludeAiChip = {
                updateQueryOrGate(
                    filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                    filterValue = Analytics.CorpusFilterValue.OFF,
                    method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                ) { it.copy(excludeAi = false) }
            },
        ).also { filterToolbar = it }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        val host = FrameLayout(ctx)
        feedContainer = FrameLayout(ctx).apply { id = R.id.corpus_explore_feed_host }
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
                    hubModel.exploreQuery.collect { q ->
                        filterToolbar?.bind(q)
                        syncFeedMount(q)
                    }
                }
                launch {
                    entitlements.snapshot.collect { snapshot ->
                        val cur = hubModel.exploreQuery.value
                        if (!snapshot.hasRankAccess(MembershipTier.MAX) && !cur.allowsFirstPagePreview()) {
                            hubModel.updateExploreQuery {
                                it.copy(
                                    kind = CorpusWorkKind.ILLUST,
                                    sort = CorpusWorkSort.ROAM,
                                    minBookmarks = 0,
                                    excludeAi = false,
                                )
                            }
                        } else {
                            syncFeedMount(cur)
                        }
                    }
                }
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        syncFeedMount(hubModel.exploreQuery.value)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        filterToolbar?.dismissMenus()
        filterToolbar = null
        feedContainer = null
        mountedKey = null
        super.onDestroyView()
    }

    override fun onCorpusHeroCoverCandidate(url: String) {
        parentHub?.onCorpusHeroCoverCandidate(url)
    }

    override fun onCorpusHeroCoverCandidate(url: String, replace: Boolean) {
        parentHub?.onCorpusHeroCoverCandidate(url, replace = replace)
    }

    override fun onResetCorpusFilters() {
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.EXPLORE,
            key = Analytics.CorpusFilterKey.RESET,
            value = Analytics.CorpusFilterValue.RESET,
            currentTier = entitlements.currentCorpusUserTier(),
            method = Analytics.CorpusFilterMethod.EMPTY_STATE,
        )
        parentHub?.hubModel?.resetExploreFilters()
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
        (currentChildFeed() as? CorpusScrollablePage)?.triggerRefresh()
    }

    private fun updateQueryOrGate(
        filterKey: Analytics.CorpusFilterKey,
        filterValue: Analytics.CorpusFilterValue,
        method: Analytics.CorpusFilterMethod,
        transform: (CorpusWorksQuery) -> CorpusWorksQuery,
    ) {
        val current = parentHub?.hubModel?.exploreQuery?.value ?: CorpusWorksQuery()
        val candidate = transform(current)
        if (candidate == current) return
        if (!entitlements.hasAccess(MembershipTier.MAX) && !candidate.allowsFirstPagePreview()) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_LIBRARY,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            filterToolbar?.bind(current, animate = true)
            return
        }
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.EXPLORE,
            key = filterKey,
            value = filterValue,
            currentTier = entitlements.currentCorpusUserTier(),
            method = method,
        )
        parentHub?.hubModel?.updateExploreQuery(transform)
    }

    private fun syncFeedMount(query: CorpusWorksQuery) {
        val container = feedContainer ?: return
        val uid = SessionManager.loggedInUid
        val key = "$uid:${query.kind}:${query.effectiveSort}:${query.minBookmarks}:${query.excludeAi}"
        val existing = currentChildFeed()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
            return
        }
        mountedKey = key

        val child: Fragment = when (query.kind) {
            CorpusWorkKind.ILLUST -> CorpusWorksIllustFeedFragment.newInstance(
                query = query,
                gateRoute = TemplateRoute.CORPUS_LIBRARY,
                innerRefreshEnabled = true,
            )
            CorpusWorkKind.NOVEL -> CorpusWorksNovelFeedFragment.newInstance(
                query = query,
                gateRoute = TemplateRoute.CORPUS_LIBRARY,
                innerRefreshEnabled = true,
            )
        }
        if (isAdded && !childFragmentManager.isStateSaved) {
            childFragmentManager.beginTransaction()
                .replace(container.id, child, key)
                .commit()
            container.post {
                (currentChildFeed() as? CorpusScrollablePage)?.applyBottomPadding(bottomPaddingPx)
            }
        }
    }

    private fun currentChildFeed(): Fragment? =
        feedContainer?.id?.let { childFragmentManager.findFragmentById(it) }
}

// ── Tab 1: Custom Interest Channels ──────────────────────────────────────────

@AndroidEntryPoint
internal class CorpusChannelsTabFragment : Fragment(), CorpusScrollablePage {

    @Inject lateinit var channelStore: CorpusChannelStore

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    private val parentHub: CorpusHubFragment?
        get() = parentFragment as? CorpusHubFragment

    private var scrollView: NestedScrollView? = null
    private var contentColumn: LinearLayout? = null
    private var smartHost: LinearLayout? = null
    private var channelsHost: LinearLayout? = null
    private var activeMenu: WitLiquidGlassMenu? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(24))
        }.also { contentColumn = it }

        smartHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        channelsHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        column.addView(smartHost, LinearLayout.LayoutParams(-1, -2))
        column.addView(channelsHost, LinearLayout.LayoutParams(-1, -2))

        val centeredWrapper = object : FrameLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = minOf(MeasureSpec.getSize(widthMeasureSpec), ctx.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
                if (column.layoutParams.width != capped) {
                    column.layoutParams.width = capped
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        }

        return NestedScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setBackgroundColor(ctx.color(R.color.v3_bg))
            addView(centeredWrapper, ViewGroup.LayoutParams(-1, -2))
            scrollView = this
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyBottomPadding(parentHub?.currentBottomPaddingPx() ?: 0)
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    hubModel.smartTopicSource.collect { source ->
                        renderSmartCard(source)
                    }
                }
                launch {
                    hubModel.channels.collect { list ->
                        renderUserChannels(list)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        activeMenu?.dismiss()
        activeMenu = null
        scrollView = null
        contentColumn = null
        smartHost = null
        channelsHost = null
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        scrollView?.canScrollVertically(-1) == true

    override fun applyBottomPadding(bottomPx: Int) {
        contentColumn?.updatePadding(bottom = bottomPx)
    }

    override fun scrollPageToTop() {
        scrollView?.smoothScrollTo(0, 0)
    }

    override fun triggerRefresh() {
        parentHub?.hubModel?.refreshSmartTopicSource()
    }

    private fun renderSmartCard(source: PersonalTopicSource?) {
        val ctx = context ?: return
        val host = smartHost ?: return
        host.removeAllViews()
        if (source == null || source.tags.isEmpty()) {
            host.isVisible = false
            return
        }
        host.isVisible = true
        val palette = V3Palette.from(ctx)
        val pageBg = ctx.color(R.color.v3_bg)
        val title = CorpusTopicSupport.titleFor(ctx, source.kind)
        val summary = CorpusTopicSupport.formatTagSummary(ctx, source.tags)

        val fill = ColorUtils.compositeColors(palette.alpha10, palette.cardFill)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(16))
            background = ctx.ripple(
                shape(ctx.dpF(22f), fill, palette.alpha30, ctx.hairlinePx()),
                shape(ctx.dpF(22f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.98f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                analytics.corpusChannel(
                    action = Analytics.CorpusChannelAction.OPEN_SMART,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = source.kind.toChannelMethod(),
                    itemCount = source.tags.size,
                )
                CorpusTopicNavigation.openUpdates(
                    context = ctx,
                    tags = source.tags,
                    title = title,
                    subtitle = summary,
                )
            }
        }

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ctx.label(ctx.getString(R.string.corpus_channel_smart_eyebrow), 10.5f, 700, palette.textAccent).apply {
                    letterSpacing = 0.06f
                    setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
                    background = shape(ctx.dpF(999f), palette.alpha20)
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_v3_chevron_24)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)),
            )
        }
        card.addView(topRow, LinearLayout.LayoutParams(-1, -2))
        card.addView(
            ctx.label(title, 17f, 700, ctx.color(R.color.v3_text_1)),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) },
        )
        card.addView(
            buildTagPillFlow(ctx, palette, pageBg, source.tags.take(8)),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) },
        )
        host.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(18) })
    }

    private fun renderUserChannels(channels: List<CorpusChannel>) {
        val ctx = context ?: return
        val host = channelsHost ?: return
        host.removeAllViews()

        host.addView(
            ctx.artlistSectionHeader(
                title = ctx.getString(R.string.corpus_channel_section_mine),
                countText = if (channels.isNotEmpty()) channels.size.toString() else null,
            ),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(12) },
        )

        if (channels.isEmpty()) {
            val emptyCard = buildEditorialGateCard(
                context = ctx,
                iconRes = R.drawable.ic_loyalty_black_24dp,
                title = ctx.getString(R.string.corpus_channel_empty_title),
                subtitle = ctx.getString(R.string.corpus_channel_empty_desc),
                ctaText = ctx.getString(R.string.corpus_channel_empty_cta),
            ) {
                CorpusChannelEditorSheet.showCreate(
                    fm = parentHub?.childFragmentManager ?: parentFragmentManager,
                    suggestedTags = parentHub?.hubModel?.hotSuggestedTags?.value.orEmpty(),
                    entry = Analytics.CorpusChannelEntry.CHANNELS_EMPTY,
                )
            }
            host.addView(emptyCard, LinearLayout.LayoutParams(-1, -2))
            return
        }

        val palette = V3Palette.from(ctx)
        val pageBg = ctx.color(R.color.v3_bg)

        channels.forEach { channel ->
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(10), ctx.dp(14))
                background = ctx.cardSurface(22)
                isClickable = true
                isFocusable = true
                pressScale(0.98f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    analytics.corpusChannel(
                        action = Analytics.CorpusChannelAction.OPEN_CUSTOM,
                        currentTier = entitlements.currentCorpusUserTier(),
                        method = if (channel.excludeAi) {
                            Analytics.CorpusChannelMethod.EXCLUDE_AI
                        } else {
                            Analytics.CorpusChannelMethod.INCLUDE_AI
                        },
                        itemCount = channel.tags.size,
                    )
                    val summary = CorpusTopicSupport.formatTagSummary(ctx, channel.tags)
                    CorpusTopicNavigation.openUpdates(
                        context = ctx,
                        tags = channel.tags,
                        title = channel.name,
                        subtitle = summary,
                        excludeAiOverride = channel.excludeAi,
                    )
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    ctx.label(channel.name, 16.5f, 700, ctx.color(R.color.v3_text_1)).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
                val metaText = buildString {
                    append(ctx.getString(R.string.corpus_channel_count_badge, channel.tags.size))
                    if (channel.excludeAi) {
                        append(" · ")
                        append(ctx.getString(R.string.corpus_channel_exclude_ai_badge))
                    }
                }
                addView(
                    ctx.label(metaText, 12f, 500, ctx.color(R.color.v3_text_2)).apply {
                        fontFeatureSettings = "tnum"
                        maxLines = 1
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
                )
            }
            topRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

            val moreBtn = ImageView(ctx).apply {
                setImageResource(ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert)
                imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
                isClickable = true
                isFocusable = true
                contentDescription = ctx.getString(R.string.more_actions)
                setOnClickListener { anchor ->
                    WitHaptics.tick(anchor)
                    showChannelMenu(anchor, channel)
                }
            }
            topRow.addView(moreBtn, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))

            card.addView(topRow, LinearLayout.LayoutParams(-1, -2))
            card.addView(
                buildTagPillFlow(ctx, palette, pageBg, channel.tags),
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = ctx.dp(10)
                    marginEnd = ctx.dp(6)
                },
            )
            host.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(12) })
        }
    }

    private fun buildTagPillFlow(
        ctx: Context,
        palette: V3Palette,
        pageBg: Int,
        tags: List<String>,
    ): FlexboxLayout = FlexboxLayout(ctx).apply {
        flexWrap = FlexWrap.WRAP
        tags.forEachIndexed { idx, tag ->
            val colors = artlistTagChipColors(palette, pageBg, idx, selected = false)
            val pill = ctx.label("#$tag", 12f, 600, colors.textColor).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
                background = shape(ctx.dpF(999f), colors.fill, colors.stroke, ctx.hairlinePx())
            }
            addView(
                pill,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = ctx.dp(6)
                    bottomMargin = ctx.dp(6)
                },
            )
        }
    }

    private fun showChannelMenu(anchor: View, channel: CorpusChannel) {
        val ctx = context ?: return
        activeMenu?.dismiss()
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(anchor) {
            borderless = true
            transparentBackground = true
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            palette = V3Palette.from(ctx)
            onDismiss = {
                if (activeMenu === opened) activeMenu = null
            }
            item(ctx.getString(R.string.corpus_channel_menu_edit)) {
                CorpusChannelEditorSheet.showEdit(
                    fm = parentHub?.childFragmentManager ?: parentFragmentManager,
                    channel = channel,
                    suggestedTags = parentHub?.hubModel?.hotSuggestedTags?.value.orEmpty(),
                    entry = Analytics.CorpusChannelEntry.CHANNEL_MENU,
                )
            }
            item(ctx.getString(R.string.corpus_channel_menu_rename)) {
                showRenameDialog(channel)
            }
            divider()
            item(ctx.getString(R.string.corpus_channel_menu_delete), destructive = true) {
                deleteWithUndo(channel)
            }
        }
        opened = menu
        activeMenu = menu
    }

    private fun showRenameDialog(channel: CorpusChannel) {
        val ctx = context ?: return
        val builder = WitDialog.EditTextDialogBuilder(ctx)
        builder.setTitle(R.string.corpus_channel_menu_rename)
            .setDefaultText(channel.name)
            .setPlaceholder(ctx.getString(R.string.corpus_channel_editor_name_hint))
            .addAction(ctx.getString(R.string.cancel)) { dialog, _ -> dialog.dismiss() }
            .addAction(ctx.getString(android.R.string.ok)) { dialog, _ ->
                val newName = builder.editText.text?.toString().orEmpty()
                viewLifecycleOwner.lifecycleScope.launch {
                    val renamed = channelStore.renameChannel(channel.id, newName)
                    if (renamed != null && renamed.name != channel.name) {
                        analytics.corpusChannel(
                            action = Analytics.CorpusChannelAction.RENAME,
                            currentTier = entitlements.currentCorpusUserTier(),
                            entry = Analytics.CorpusChannelEntry.CHANNEL_MENU,
                            itemCount = renamed.tags.size,
                        )
                    }
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun deleteWithUndo(channel: CorpusChannel) {
        val ctx = context ?: return
        val anchorView = view ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val removed = channelStore.deleteChannel(channel.id) ?: return@launch
            analytics.corpusChannel(
                action = Analytics.CorpusChannelAction.DELETE,
                currentTier = entitlements.currentCorpusUserTier(),
                entry = Analytics.CorpusChannelEntry.CHANNEL_MENU,
                itemCount = removed.second.tags.size,
            )
            Snackbar.make(
                anchorView,
                ctx.getString(R.string.corpus_channel_deleted_toast, removed.second.name),
                Snackbar.LENGTH_LONG,
            ).setAction(R.string.corpus_channel_undo) {
                viewLifecycleOwner.lifecycleScope.launch {
                    if (channelStore.restoreChannel(removed.second, removed.first)) {
                        analytics.corpusChannel(
                            action = Analytics.CorpusChannelAction.UNDO_DELETE,
                            currentTier = entitlements.currentCorpusUserTier(),
                            entry = Analytics.CorpusChannelEntry.CHANNEL_MENU,
                            itemCount = removed.second.tags.size,
                        )
                    }
                }
            }.show()
        }
    }
}

// ── Tab 2: Upgraded Editorial Corpus Tags Catalog ────────────────────────────

@AndroidEntryPoint
internal class CorpusTagsTabFragment : FeedFragment(), CorpusScrollablePage {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var channelStore: CorpusChannelStore

    private val parentHub: CorpusHubFragment?
        get() = parentFragment as? CorpusHubFragment

    private val previewGlide: RequestManager by lazy { Glide.with(this) }
    private val numberFormat = NumberFormat.getIntegerInstance()
    private val feedResultReporter = CorpusFeedResultReporter()
    private var localQuery: String = ""
    private var lastTrackedLocalFilter: String = ""
    private var localFilterTrackJob: Job? = null
    private var bottomPaddingPx: Int = 0
    private var activeMenu: WitLiquidGlassMenu? = null

    override val emptyStateText: CharSequence
        get() = if (localQuery.isNotBlank()) {
            getString(R.string.corpus_tags_filter_empty, localQuery)
        } else {
            super.emptyStateText
        }

    override val feedViewModel by feedViewModels<String>(autoLoad = false) {
        FeedSource { cursor ->
            val list = Client.pixshaft.corpusTags(
                limit = CATALOG_LIMIT,
                minWorks = SHELF_MIN_WORKS,
                r18 = corpusMaxRestrict(),
            )
            FeedPage(
                list.tags.map { CorpusTagItemHolder(it) },
                RankPreviewPaging.nextCursor(
                    serverNext = null,
                    preview = list.preview,
                    itemCount = list.tags.size,
                    previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                    resumed = RankPreviewPaging.isResume(cursor),
                ),
            )
        }
    }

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

        // Compact recessed local tag filter capsule
        val filterInput = EditText(ctx).apply {
            background = null
            hint = ctx.getString(R.string.corpus_tags_filter_hint)
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            textSize = 13.5f
            typeface = ctx.v3Font(500)
            isSingleLine = true
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
        }
        val clearBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_black_24dp)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
            isVisible = false
            isClickable = true
            isFocusable = true
            setOnClickListener { filterInput.text?.clear() }
        }
        filterInput.doAfterTextChanged { editable ->
            val q = editable?.toString()?.trim().orEmpty()
            clearBtn.isVisible = q.isNotEmpty()
            if (localQuery != q) {
                localQuery = q
                rerenderFeedState()
                localFilterTrackJob?.cancel()
                if (q.isEmpty()) {
                    lastTrackedLocalFilter = ""
                } else {
                    localFilterTrackJob = viewLifecycleOwner.lifecycleScope.launch {
                        delay(LOCAL_FILTER_TRACK_DEBOUNCE_MS)
                        if (localQuery == q && q != lastTrackedLocalFilter) {
                            lastTrackedLocalFilter = q
                            val previewLimit = activeCorpusPreviewLimit(TemplateRoute.CORPUS_LIBRARY, entitlements)
                            val allTags = feedViewModel.uiState.value.visibleItems
                                .filterIsInstance<CorpusTagItemHolder>()
                            val visiblePool = if (previewLimit != null) allTags.take(previewLimit) else allTags
                            val matchedCount = visiblePool.count { it.tag.name.contains(q, ignoreCase = true) }
                            analytics.corpusTagAction(
                                scope = Analytics.CorpusScope.TAGS,
                                action = Analytics.CorpusTagAction.LOCAL_FILTER,
                                currentTier = entitlements.currentCorpusUserTier(),
                                itemCount = matchedCount,
                            )
                        }
                    }
                }
            }
        }
        val filterPill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(40)
            setPadding(ctx.dp(12), 0, ctx.dp(8), 0)
            background = shape(
                ctx.dpF(999f),
                ColorUtils.compositeColors(palette.alpha08, ctx.color(R.color.v3_bg)),
                palette.cardHairline,
                ctx.hairlinePx(),
            )
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_search_black_24dp)
                    imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ctx.dp(17), ctx.dp(17)),
            )
            addView(filterInput, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearBtn, LinearLayout.LayoutParams(ctx.dp(32), ctx.dp(32)))
        }
        val filterWrap = object : FrameLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = minOf(MeasureSpec.getSize(widthMeasureSpec), ctx.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
                if (filterPill.layoutParams.width != capped - ctx.dp(32)) {
                    filterPill.layoutParams.width = (capped - ctx.dp(32)).coerceAtLeast(0)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(4))
            addView(filterPill, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        }

        val feedView = super.onCreateView(inflater, root, savedInstanceState)
        root.addView(filterWrap, LinearLayout.LayoutParams(-1, -2))
        root.addView(feedView, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        bottomPaddingPx = parentHub?.currentBottomPaddingPx() ?: 0
        observeRankEntitlement(entitlements, TemplateRoute.CORPUS_LIBRARY, analytics) { rerenderFeedState() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun onDestroyView() {
        localFilterTrackJob?.cancel()
        localFilterTrackJob = null
        activeMenu?.dismiss()
        activeMenu = null
        super.onDestroyView()
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val gated = applyRankPreviewGate(
            TemplateRoute.CORPUS_LIBRARY,
            entitlements,
            analytics,
            visibleItems,
            state,
        )
        val q = localQuery
        if (q.isEmpty()) return gated
        return gated.filter { item ->
            item !is CorpusTagItemHolder || item.tag.name.contains(q, ignoreCase = true)
        }
    }

    override fun onListReady(listView: RecyclerView) {
        listView.itemAnimator = null
        listView.clipToPadding = false
        listView.addUserCardDecoration()
        if (bottomPaddingPx > 0) {
            listView.updatePadding(bottom = bottomPaddingPx)
        }
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val tags = state.visibleItems.filterIsInstance<CorpusTagItemHolder>()
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.TAGS,
            submode = Analytics.CorpusSearchSubmode.TAGS_CATALOG,
            state = state,
            contentCount = tags.size,
            isLocked = false,
            previewLimit = activeCorpusPreviewLimit(TemplateRoute.CORPUS_LIBRARY, entitlements),
            currentTier = entitlements.currentCorpusUserTier(),
        )
        if (tags.isNotEmpty()) {
            parentHub?.hubModel?.publishHotSuggestedTags(tags.take(16).map { it.tag.name }, tags.size)
            val firstCover = tags.firstNotNullOfOrNull { it.tag.preview.firstOrNull() }
            if (!firstCover.isNullOrBlank()) {
                parentHub?.hubModel?.offerHeroCover(firstCover)
            }
        }
    }

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        TagShelfSkeletonView(requireContext())

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        editorialTagRenderer(),
        rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        },
    )

    override fun canScrollVerticallyUp(): Boolean =
        view != null && feedBinding.feedListView.canScrollVertically(-1)

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        if (view != null) {
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun scrollPageToTop() {
        if (view != null) feedBinding.feedListView.scrollToPosition(0)
    }

    override fun triggerRefresh() {
        feedViewModel.refresh()
    }

    private fun editorialTagRenderer() = feedRenderer<CorpusTagItemHolder, EditorialTagCardBinding>(
        inflate = { inflater, parent, _ -> EditorialTagCardBinding.create(inflater.context, parent) },
        create = { cell ->
            val card = cell.binding.cardView
            card.setOnClickListener {
                val tag = cell.itemOrNull?.tag ?: return@setOnClickListener
                val tier = entitlements.currentCorpusUserTier()
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAGS,
                    action = Analytics.CorpusTagAction.OPEN_DETAIL,
                    currentTier = tier,
                    method = Analytics.CorpusInteractionMethod.CARD,
                )
                analytics.corpusEntry(
                    entry = Analytics.CorpusEntry.TAGS_TAB_CARD,
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    currentTier = tier,
                )
                CorpusNavigation.openTagDetail(requireContext(), tag.name)
            }
            card.moreButton.setOnClickListener { anchor ->
                val tag = cell.itemOrNull?.tag ?: return@setOnClickListener
                WitHaptics.tick(anchor)
                showTagMenu(anchor, tag, Analytics.CorpusInteractionMethod.MENU)
            }
            card.setOnLongClickListener { v ->
                val tag = cell.itemOrNull?.tag ?: return@setOnLongClickListener true
                WitHaptics.prepareLongClick(v)
                showTagMenu(card.moreButton, tag, Analytics.CorpusInteractionMethod.LONG_CLICK)
                true
            }
        },
        recycle = { cell -> cell.binding.cardView.clearImages(previewGlide) },
    ) { cell ->
        val tag = cell.item.tag
        cell.binding.cardView.bind(
            tag = tag,
            countLabel = getString(R.string.corpus_tag_work_count, numberFormat.format(tag.count)),
            glide = previewGlide,
        )
    }

    private fun showTagMenu(
        anchor: View,
        tag: CorpusTag,
        triggerMethod: Analytics.CorpusInteractionMethod,
    ) {
        val ctx = context ?: return
        activeMenu?.dismiss()
        val topicTag = CorpusTopicSupport.normalizeSingleTopicTag(tag.name)
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(anchor) {
            borderless = true
            transparentBackground = true
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            palette = V3Palette.from(ctx)
            onDismiss = {
                if (activeMenu === opened) activeMenu = null
            }
            if (topicTag != null) {
                item(ctx.getString(R.string.corpus_topic_authors)) {
                    analytics.corpusTagAction(
                        scope = Analytics.CorpusScope.TAGS,
                        action = Analytics.CorpusTagAction.MENU_AUTHORS,
                        currentTier = entitlements.currentCorpusUserTier(),
                        method = triggerMethod,
                    )
                    openTopicAuthorsOrGate(topicTag)
                }
                item(ctx.getString(R.string.corpus_tags_action_add_channel)) {
                    analytics.corpusTagAction(
                        scope = Analytics.CorpusScope.TAGS,
                        action = Analytics.CorpusTagAction.MENU_ADD_CHANNEL,
                        currentTier = entitlements.currentCorpusUserTier(),
                        method = triggerMethod,
                    )
                    showAddTagToChannelDialog(
                        channelStore = channelStore,
                        tag = topicTag,
                        suggestedTags = parentHub?.hubModel?.hotSuggestedTags?.value.orEmpty(),
                        analytics = analytics,
                        entitlements = entitlements,
                        entry = Analytics.CorpusChannelEntry.TAG_MENU,
                    )
                }
            }
            item(ctx.getString(R.string.v3_tag_menu_copy_original)) {
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAGS,
                    action = Analytics.CorpusTagAction.MENU_COPY,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = triggerMethod,
                )
                Common.copy(ctx, tag.name)
            }
        }
        opened = menu
        activeMenu = menu
    }

    private fun openTopicAuthorsOrGate(topicTag: String) {
        if (isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_LIBRARY,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                )
            }
        } else {
            CorpusTopicNavigation.openAuthors(requireContext(), topicTag)
        }
    }

    companion object {
        private const val CATALOG_LIMIT = 200
        private const val SHELF_MIN_WORKS = 30
        private const val LOCAL_FILTER_TRACK_DEBOUNCE_MS = 600L
    }
}

private class EditorialTagCardBinding(val cardView: EditorialCorpusTagCardView) : ViewBinding {
    override fun getRoot(): View = cardView

    companion object {
        fun create(context: Context, parent: ViewGroup): EditorialTagCardBinding {
            val view = EditorialCorpusTagCardView(context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            return EditorialTagCardBinding(view)
        }
    }
}

/**
 * Modern 22dp V3 Editorial Tag Card:
 * 3-slot 1:1 rounded artwork mosaic strip (2dp seams) + bottom-end dark glass count pill
 * + Montserrat Bold `#TagName` + trailing 44dp Liquid Glass menu trigger.
 */
private class EditorialCorpusTagCardView(context: Context) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private val previewSlots: List<ImageView>
    private val countPill = context.label("", 11f, 700, Color.WHITE).apply {
        fontFeatureSettings = "tnum"
        setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
        background = shape(context.dpF(999f), 0xA8090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
        maxLines = 1
    }
    private val hashAccent = context.label("#", 16f, 700, palette.textAccent)
    private val tagTitle = context.label("", 16f, 700, context.color(R.color.v3_text_1)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val moreButton = ImageView(context).apply {
        setImageResource(ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert)
        imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_2))
        setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
        background = context.ripple(null, shape(context.dpF(999f), Color.WHITE))
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.more_actions)
    }

    init {
        orientation = VERTICAL
        background = context.cardSurface(22)
        clipToOutline = true
        isClickable = true
        isFocusable = true

        val mosaicFrame = FrameLayout(context)
        val mosaicRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setBackgroundColor(palette.cardFill)
        }
        val gap = context.dp(2)
        previewSlots = List(3) { idx ->
            SquarePreviewImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(context.color(R.color.v3_surface_2))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                mosaicRow.addView(
                    this,
                    LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 2) marginEnd = gap
                    },
                )
            }
        }
        mosaicFrame.addView(mosaicRow, FrameLayout.LayoutParams(-1, -2))
        mosaicFrame.addView(
            countPill,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = context.dp(10)
                bottomMargin = context.dp(10)
            },
        )
        addView(mosaicFrame, LayoutParams(-1, -2))

        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(10), context.dp(8), context.dp(10))
            addView(hashAccent, LayoutParams(-2, -2).apply { marginEnd = context.dp(3) })
            addView(tagTitle, LayoutParams(0, -2, 1f))
            addView(moreButton, LayoutParams(context.dp(44), context.dp(44)))
        }
        addView(footer, LayoutParams(-1, -2))
    }

    fun bind(tag: CorpusTag, countLabel: String, glide: RequestManager) {
        tagTitle.text = tag.name
        countPill.text = countLabel
        previewSlots.forEachIndexed { idx, iv ->
            val url = tag.preview.getOrNull(idx)
            if (url.isNullOrBlank()) {
                glide.clear(iv)
                iv.setImageDrawable(null)
            } else {
                glide.load(GlideUtil.getUrl(url))
                    .placeholder(R.color.v3_surface_2)
                    .into(iv)
            }
        }
    }

    fun clearImages(glide: RequestManager) {
        previewSlots.forEach { glide.clear(it) }
    }
}

private class SquarePreviewImageView(context: Context) : androidx.appcompat.widget.AppCompatImageView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

// ── Tab 3: Live Bento Observatory (`trending/stats` + local workspace pulse) ─

@AndroidEntryPoint
internal class CorpusStatsTabFragment : Fragment(), CorpusScrollablePage {

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    private val parentHub: CorpusHubFragment?
        get() = parentFragment as? CorpusHubFragment

    private var scrollView: NestedScrollView? = null
    private var contentColumn: LinearLayout? = null
    private var pulseHost: LinearLayout? = null
    private var workspaceHost: LinearLayout? = null
    private var selectedWindowKey: String = WINDOW_WEEK

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(24))
        }.also { contentColumn = it }

        pulseHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        workspaceHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        column.addView(pulseHost, LinearLayout.LayoutParams(-1, -2))
        column.addView(workspaceHost, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(22) })

        val centeredWrapper = object : FrameLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = minOf(MeasureSpec.getSize(widthMeasureSpec), ctx.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
                if (column.layoutParams.width != capped) {
                    column.layoutParams.width = capped
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        }

        return NestedScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setBackgroundColor(ctx.color(R.color.v3_bg))
            addView(centeredWrapper, ViewGroup.LayoutParams(-1, -2))
            scrollView = this
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyBottomPadding(parentHub?.currentBottomPaddingPx() ?: 0)
        val hubModel = parentHub?.hubModel ?: return

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    hubModel.trendingStats.collect { state -> renderPulseSection(state) }
                }
                launch {
                    combine(hubModel.channels, hubModel.catalogTagCount) { channels, tagCount ->
                        channels to tagCount
                    }.collect { (channels, tagCount) ->
                        renderWorkspaceSection(channels, tagCount)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        scrollView = null
        contentColumn = null
        pulseHost = null
        workspaceHost = null
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        scrollView?.canScrollVertically(-1) == true

    override fun applyBottomPadding(bottomPx: Int) {
        contentColumn?.updatePadding(bottom = bottomPx)
    }

    override fun scrollPageToTop() {
        scrollView?.smoothScrollTo(0, 0)
    }

    override fun triggerRefresh() {
        parentHub?.hubModel?.loadTrendingStats()
    }

    private fun renderPulseSection(state: StatsLoadState<ShaftApiV2.TrendingStatsResponse>) {
        val ctx = context ?: return
        val host = pulseHost ?: return
        val palette = V3Palette.from(ctx)
        host.removeAllViews()
        host.addView(
            ctx.artlistSectionHeader(ctx.getString(R.string.corpus_stats_section_pulse)),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(10) },
        )

        when (state) {
            StatsLoadState.Loading -> {
                host.addView(buildStatsSkeletonCard(ctx, palette), LinearLayout.LayoutParams(-1, -2))
            }
            StatsLoadState.Error -> {
                host.addView(
                    buildStatsErrorCard(ctx, palette) {
                        analytics.corpusFeedAction(
                            scope = Analytics.CorpusScope.STATS,
                            action = Analytics.CorpusFeedAction.STATS_RETRY,
                            currentTier = entitlements.currentCorpusUserTier(),
                        )
                        parentHub?.hubModel?.loadTrendingStats()
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
            }
            is StatsLoadState.Ready -> {
                val data = state.data
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ctx.card(22)
                    setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(16))
                }

                val metricsRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                fun bindWindowMetrics(key: String) {
                    metricsRow.removeAllViews()
                    val window = when (key) {
                        WINDOW_DAY -> data.windows?.day
                        WINDOW_MONTH -> data.windows?.month
                        else -> data.windows?.week
                    }
                    metricsRow.addView(
                        bentoTile(
                            ctx,
                            palette,
                            FirstPartyApiSupport.formatCompactCount(window?.total_events),
                            ctx.getString(R.string.corpus_stats_events),
                        ),
                        LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = ctx.dp(10) },
                    )
                    metricsRow.addView(
                        bentoTile(
                            ctx,
                            palette,
                            FirstPartyApiSupport.formatCompactCount(window?.active_clients),
                            ctx.getString(R.string.corpus_stats_active_clients),
                        ),
                        LinearLayout.LayoutParams(0, -1, 1f),
                    )
                }

                val segmented = ArtlistRatingSegmentedControl(
                    context = ctx,
                    options = listOf(
                        ArtlistRatingSegmentedControl.Option(WINDOW_DAY, ctx.getString(R.string.corpus_stats_window_day)),
                        ArtlistRatingSegmentedControl.Option(WINDOW_WEEK, ctx.getString(R.string.corpus_stats_window_week)),
                        ArtlistRatingSegmentedControl.Option(WINDOW_MONTH, ctx.getString(R.string.corpus_stats_window_month)),
                    ),
                    onSelect = { key ->
                        if (selectedWindowKey != key) {
                            selectedWindowKey = key
                            val filterValue = when (key) {
                                WINDOW_DAY -> Analytics.CorpusFilterValue.DAY
                                WINDOW_MONTH -> Analytics.CorpusFilterValue.MONTH
                                else -> Analytics.CorpusFilterValue.WEEK
                            }
                            analytics.corpusFilter(
                                scope = Analytics.CorpusScope.STATS,
                                key = Analytics.CorpusFilterKey.STATS_WINDOW,
                                value = filterValue,
                                currentTier = entitlements.currentCorpusUserTier(),
                                method = Analytics.CorpusFilterMethod.CONTROL,
                            )
                        }
                        bindWindowMetrics(key)
                    },
                )
                segmented.selectKey(selectedWindowKey, animate = false)
                bindWindowMetrics(selectedWindowKey)

                card.addView(segmented, LinearLayout.LayoutParams(-2, -2))
                card.addView(metricsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

                // 3-window rolling comparison strip (24h · 7d · 30d)
                val summaryRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                val windows = listOf(
                    ctx.getString(R.string.corpus_stats_window_day) to data.windows?.day?.total_events,
                    ctx.getString(R.string.corpus_stats_window_week) to data.windows?.week?.total_events,
                    ctx.getString(R.string.corpus_stats_window_month) to data.windows?.month?.total_events,
                )
                windows.forEachIndexed { idx, (label, total) ->
                    val cell = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(ctx.dp(10), ctx.dp(9), ctx.dp(10), ctx.dp(9))
                        background = shape(
                            ctx.dpF(12f),
                            ColorUtils.compositeColors(palette.alpha08, palette.cardFill),
                        )
                        addView(
                            ctx.label(
                                FirstPartyApiSupport.formatCompactCount(total),
                                14.5f,
                                700,
                                ctx.color(R.color.v3_text_1),
                            ).apply {
                                fontFeatureSettings = "tnum"
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            },
                            LinearLayout.LayoutParams(-1, -2),
                        )
                        addView(
                            ctx.label(label, 11f, 500, ctx.color(R.color.v3_text_2)).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            },
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
                        )
                    }
                    summaryRow.addView(
                        cell,
                        LinearLayout.LayoutParams(0, -2, 1f).apply {
                            if (idx < windows.lastIndex) marginEnd = ctx.dp(8)
                        },
                    )
                }
                card.addView(summaryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })

                card.addView(
                    View(ctx).apply { setBackgroundColor(palette.cardHairline) },
                    LinearLayout.LayoutParams(-1, ctx.hairlinePx()).apply {
                        topMargin = ctx.dp(14)
                        bottomMargin = ctx.dp(10)
                    },
                )
                card.addView(
                    ctx.label(
                        ctx.getString(
                            R.string.corpus_stats_last_aggregate,
                            FirstPartyApiSupport.formatStatsTimestamp(ctx, data.last_aggregate_at),
                        ),
                        12f,
                        500,
                        ctx.color(R.color.v3_text_2),
                    ).apply { fontFeatureSettings = "tnum" },
                    LinearLayout.LayoutParams(-1, -2),
                )
                card.addView(
                    ctx.label(ctx.getString(R.string.corpus_stats_clients_note), 11.5f, 400, ctx.color(R.color.v3_text_2)).apply {
                        lineHeightRatio(1.38f)
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) },
                )
                host.addView(card, LinearLayout.LayoutParams(-1, -2))
            }
        }
    }

    private fun renderWorkspaceSection(channels: List<CorpusChannel>, catalogTagCount: Int) {
        val ctx = context ?: return
        val host = workspaceHost ?: return
        val palette = V3Palette.from(ctx)
        host.removeAllViews()
        host.addView(
            ctx.artlistSectionHeader(ctx.getString(R.string.corpus_stats_section_workspace)),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(10) },
        )

        val uniqueChannelTags = channels.asSequence().flatMap { it.tags.asSequence() }.distinct().count()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
        }

        val tilesRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        tilesRow.addView(
            bentoTile(
                ctx,
                palette,
                channels.size.toString(),
                ctx.getString(R.string.corpus_stats_channels_count),
            ),
            LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = ctx.dp(10) },
        )
        tilesRow.addView(
            bentoTile(
                ctx,
                palette,
                uniqueChannelTags.toString(),
                ctx.getString(R.string.corpus_stats_subscribed_tags),
            ),
            LinearLayout.LayoutParams(0, -1, 1f),
        )
        card.addView(tilesRow, LinearLayout.LayoutParams(-1, -2))

        if (catalogTagCount > 0) {
            val catalogRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                background = shape(
                    ctx.dpF(14f),
                    ColorUtils.compositeColors(palette.alpha08, palette.cardFill),
                )
                addView(
                    ctx.label(ctx.getString(R.string.corpus_stats_hot_tags_loaded), 12.5f, 500, ctx.color(R.color.v3_text_2)),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(
                    ctx.label(
                        catalogTagCount.toString(),
                        15f,
                        700,
                        ctx.color(R.color.v3_text_1),
                    ).apply { fontFeatureSettings = "tnum" },
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            card.addView(catalogRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })
        }

        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchBtn = ctx.label(
            ctx.getString(R.string.corpus_search_entry_action_search),
            13f,
            700,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(42)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            background = ctx.ripple(
                palette.pillPrimary(ctx.dpF(999f)),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                analytics.corpusEntry(
                    entry = Analytics.CorpusEntry.HUB_STATS_SEARCH,
                    scope = Analytics.CorpusScope.WORKS,
                    currentTier = entitlements.currentCorpusUserTier(),
                )
                CorpusNavigation.openSearch(ctx)
            }
        }
        val channelBtn = ctx.label(
            ctx.getString(R.string.corpus_channel_new),
            13f,
            600,
            palette.textAccent,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(42)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            background = ctx.ripple(
                palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                CorpusChannelEditorSheet.showCreate(
                    fm = parentHub?.childFragmentManager ?: parentFragmentManager,
                    suggestedTags = parentHub?.hubModel?.hotSuggestedTags?.value.orEmpty(),
                    entry = Analytics.CorpusChannelEntry.STATS_TAB,
                )
            }
        }
        actionRow.addView(searchBtn, LinearLayout.LayoutParams(-2, -2))
        actionRow.addView(channelBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(10) })
        card.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(14) })

        host.addView(card, LinearLayout.LayoutParams(-1, -2))
    }

    private fun bentoTile(
        ctx: Context,
        palette: V3Palette,
        value: String,
        labelText: String,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(14), ctx.dp(14), ctx.dp(14), ctx.dp(14))
        background = shape(
            ctx.dpF(16f),
            ColorUtils.compositeColors(palette.alpha08, palette.cardFill),
        )
        addView(
            ctx.label(value, 21f, 700, ctx.color(R.color.v3_text_1)).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        addView(
            ctx.label(labelText, 12f, 500, ctx.color(R.color.v3_text_2)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
        )
    }

    private fun buildStatsSkeletonCard(ctx: Context, palette: V3Palette): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val blockColor = ctx.color(R.color.v3_surface_2)
            row.addView(
                View(ctx).apply { background = shape(ctx.dpF(16f), blockColor) },
                LinearLayout.LayoutParams(0, ctx.dp(74), 1f).apply { marginEnd = ctx.dp(10) },
            )
            row.addView(
                View(ctx).apply { background = shape(ctx.dpF(16f), blockColor) },
                LinearLayout.LayoutParams(0, ctx.dp(74), 1f),
            )
            addView(row, LinearLayout.LayoutParams(-1, -2))
            addView(
                View(ctx).apply { background = shape(ctx.dpF(8f), blockColor) },
                LinearLayout.LayoutParams(ctx.dp(180), ctx.dp(12)).apply { topMargin = ctx.dp(14) },
            )
        }

    private fun buildStatsErrorCard(
        ctx: Context,
        palette: V3Palette,
        onRetry: () -> Unit,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ctx.card(22)
        setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
        addView(
            ctx.label(
                ctx.getString(R.string.corpus_stats_unavailable),
                13f,
                500,
                ctx.color(R.color.v3_text_2),
            ).apply { lineHeightRatio(1.4f) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ctx.dp(12) },
        )
        addView(
            ctx.label(ctx.getString(R.string.corpus_stats_retry), 12.5f, 700, palette.textAccent).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(40)
                setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
                background = ctx.ripple(
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    onRetry()
                }
            },
            LinearLayout.LayoutParams(-2, -2),
        )
    }

    companion object {
        private const val WINDOW_DAY = "day"
        private const val WINDOW_WEEK = "week"
        private const val WINDOW_MONTH = "month"
    }
}
