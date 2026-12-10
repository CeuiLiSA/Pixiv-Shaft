package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.transformer.CpuBlurTransformation
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.api.model.Illust
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.discovery.DiscoverViewModel
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import kotlin.math.max

/**
 * Editorial Artlist showcase hosted inside the Home Discovery tab ([ceui.lisa.fragments.FragmentCenter]).
 *
 * Mirrors the redesigned Artlist List & 1st-level Detail visual language:
 * - Glowing vertical gradient accent bar + editorial heading + live stats subtitle + "See all" action
 * - Zero-latency curated lane pills (Featured / Recommended / Fresh) matching [ceui.pixiv.ui.v3.V3FilterPillBar]
 * - Cover-tinted atmospheric gallery cards with 1:1 stacked cover deck, 4-tile curated artwork preview
 *   filmstrip (strictly obeying mute & AI-blur masks), multi-hue WCAG-verified tag chips, curator footer,
 *   and in-place heart save with spring pop + [WitHaptics]
 * - Responsive personal utility bar ("My Artlists" / "Create Artlist") and graceful offline/empty fallback.
 */
class DiscoverArtlistSection @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    interface Callbacks {
        fun onOpenArtlist(item: Artlist)
        fun onToggleSave(item: Artlist)
        fun onEditArtlist(item: Artlist)
        fun onOpenOwner(uid: Long)
        fun onExploreAll(scope: String)
        fun onOpenMine(scope: String)
        fun onCreateArtlist()
        fun onRetry()
    }

    internal enum class Lane(val scopeForSeeAll: String) {
        FEATURED("all"),
        RECOMMENDED("recommended"),
        FRESH("all"),
    }

    private val palette = V3Palette.from(context)
    private val accentCache = LruCache<String, Int>(64)
    private var glide: RequestManager? = null
    private var callbacks: Callbacks? = null

    private var latestState: DiscoverViewModel.ArtlistShowcaseState =
        DiscoverViewModel.ArtlistShowcaseState(loading = true)
    private var activeLane: Lane = Lane.FEATURED
    private var renderedLane: Lane? = null
    private var renderedItems: List<Artlist> = emptyList()
    private var renderedSavingIds: Set<Long> = emptySet()
    private var renderedTotalCount: Int = 0
    private var showingSkeleton: Boolean = true
    private var currentCardWidthPx: Int = computeCardWidthPx(0)
    private var currentStageHeightPx: Int = 0
    private var currentCardHeightPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT
    private var currentShowBodyPlaceholder: Boolean = false
    private val measurePrototype by lazy(LazyThreadSafetyMode.NONE) {
        DiscoverArtlistCardView(context = context, glide = null, accentCache = null)
    }

    // ── Header ──────────────────────────────────────────────────────────────────
    private val subtitleView = context.label(
        context.getString(R.string.artlist_discover_subtitle_fallback),
        12f,
        500,
        context.color(R.color.v3_text_2),
    ).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val seeAllButton = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(48)
        setPadding(context.dp(10), 0, context.dp(2), 0)
        background = context.ripple(null, shape(context.dpF(12f), Color.WHITE))
        isClickable = true
        isFocusable = true
        pressScale(0.96f)
        addView(
            context.label(context.getString(R.string.string_167), 13f, 600, palette.textAccent).apply {
                maxLines = 1
            },
            LayoutParams(-2, -2),
        )
        addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_v3_chevron_24)
                imageTintList = ColorStateList.valueOf(palette.textAccent)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(context.dp(16), context.dp(16)).apply { marginStart = context.dp(2) },
        )
        setOnClickListener { v ->
            WitHaptics.tick(v)
            callbacks?.onExploreAll(activeLane.scopeForSeeAll)
        }
    }

    // ── Lane Filter Strip ───────────────────────────────────────────────────────
    private val lanePillRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val laneScroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
        setPadding(context.dp(20), context.dp(2), context.dp(20), context.dp(4))
        addView(lanePillRow, LayoutParams(-2, -2))
        isVisible = false
    }
    private val laneChips = linkedMapOf<Lane, TextView>()

    // ── Horizontal Carousel ─────────────────────────────────────────────────────
    private val skeletonAdapter = DiscoverArtlistSkeletonAdapter(
        count = 3,
        cardWidthProvider = { currentCardWidthPx },
    )
    private val galleryAdapter = DiscoverArtlistAdapter(
        layoutSpecProvider = {
            DiscoverCardLayoutSpec(
                widthPx = currentCardWidthPx,
                stageHeightPx = currentStageHeightPx,
                cardHeightPx = currentCardHeightPx,
                showBodyPlaceholder = currentShowBodyPlaceholder,
            )
        },
        glideProvider = { glide ?: Glide.with(this) },
        accentCache = accentCache,
        onOpenArtlist = { callbacks?.onOpenArtlist(it) },
        onToggleSave = { callbacks?.onToggleSave(it) },
        onEditArtlist = { callbacks?.onEditArtlist(it) },
        onOpenOwner = { callbacks?.onOpenOwner(it) },
        onExploreAll = { callbacks?.onExploreAll(activeLane.scopeForSeeAll) },
    )
    private val railLayoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
    private val galleryRail = RecyclerView(context).apply {
        layoutManager = railLayoutManager
        clipToPadding = false
        isNestedScrollingEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        itemAnimator = null
        setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(4))
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                val pos = parent.getChildAdapterPosition(view)
                if (pos >= 0 && pos < state.itemCount - 1) {
                    outRect.right = context.dp(12)
                }
            }
        })
        adapter = skeletonAdapter
    }

    // ── Fallback Card (Offline Error / Empty) ───────────────────────────────────
    private val fallbackTitle = context.label("", 15.5f, 700, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.3f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val fallbackDesc = context.label("", 13f, 400, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.48f)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }
    private val fallbackPrimaryBtn = context.artlistButton("", primary = true) {
        if (latestState.error != null) callbacks?.onRetry() else callbacks?.onCreateArtlist()
    }
    private val fallbackSecondaryBtn = context.artlistButton(
        context.getString(R.string.artlist_explore),
        primary = false,
    ) {
        callbacks?.onExploreAll("all")
    }
    private val fallbackCard = LinearLayout(context).apply {
        orientation = VERTICAL
        background = context.cardSurface(22)
        setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        isVisible = false

        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                context.iconTile(R.drawable.ic_collections_black_24dp, size = 44),
                LayoutParams(context.dp(44), context.dp(44)),
            )
            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(fallbackTitle, LayoutParams(-1, -2))
                addView(fallbackDesc, LayoutParams(-1, -2).apply { topMargin = context.dp(3) })
            }
            addView(textCol, LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
        }
        addView(top, LayoutParams(-1, -2))

        val actions = ArtlistQuickActionsLayout(context).apply {
            addView(fallbackPrimaryBtn)
            addView(fallbackSecondaryBtn)
        }
        addView(actions, LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
    }

    // ── Personal Utility Bar ("My Artlists" / "Create Artlist") ─────────────────
    private val myArtlistsLabel = context.label(
        context.getString(R.string.artlist_mine_title),
        13.5f,
        600,
        context.color(R.color.v3_text_1),
    ).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val myArtlistsBtn = buildUtilityPill(
        iconRes = R.drawable.ic_collections_black_24dp,
        textView = myArtlistsLabel,
        tinted = false,
    ) { v ->
        WitHaptics.tick(v)
        val stats = latestState.stats
        val scope = if (stats.viewerCreatedCount == 0 && stats.viewerSavedCount > 0) "saved" else "mine"
        callbacks?.onOpenMine(scope)
    }

    private val createArtlistLabel = context.label(
        context.getString(R.string.artlist_create),
        13.5f,
        600,
        palette.textAccent,
    ).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val createArtlistBtn = buildUtilityPill(
        iconRes = R.drawable.ic_add_black_24dp,
        textView = createArtlistLabel,
        tinted = true,
    ) { v ->
        WitHaptics.selection(v)
        callbacks?.onCreateArtlist()
    }

    private val quickActionsRow = ArtlistQuickActionsLayout(context).apply {
        addView(myArtlistsBtn)
        addView(createArtlistBtn)
    }

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false

        // Assemble Header
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(20), context.dp(24), context.dp(14), context.dp(6))
        }
        val titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                View(context).apply {
                    background = artlistAccentBarDrawable(palette, context.dpF(99f))
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(context.dp(4), context.dp(18)).apply { marginEnd = context.dp(9) },
            )
            addView(
                context.label(context.getString(R.string.artlist_title), 18f, 700, context.color(R.color.v3_text_1)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    ViewCompat.setAccessibilityHeading(this, true)
                },
                LayoutParams(-2, -2),
            )
        }
        val titleCol = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(titleRow, LayoutParams(-1, -2))
            addView(
                subtitleView,
                LayoutParams(-1, -2).apply {
                    marginStart = context.dp(13)
                    topMargin = context.dp(2)
                },
            )
        }
        header.addView(titleCol, LayoutParams(0, -2, 1f))
        header.addView(seeAllButton, LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        addView(header, LayoutParams(-1, -2))

        // Assemble Lane Pills
        Lane.entries.forEach { lane ->
            val labelRes = when (lane) {
                Lane.FEATURED -> R.string.artlist_discover_lane_featured
                Lane.RECOMMENDED -> R.string.artlist_recommended
                Lane.FRESH -> R.string.artlist_discover_lane_fresh
            }
            val chip = buildLaneChip(context.getString(labelRes)).apply {
                setOnClickListener { v ->
                    if (activeLane != lane) {
                        WitHaptics.selection(v)
                        selectLane(lane, scrollToStart = true)
                    }
                }
            }
            laneChips[lane] = chip
            lanePillRow.addView(
                chip,
                LayoutParams(-2, -2).apply {
                    if (lanePillRow.childCount > 0) marginStart = context.dp(8)
                },
            )
        }
        addView(laneScroller, LayoutParams(-1, -2))

        // Assemble Gallery Carousel & Fallback Card
        addView(galleryRail, LayoutParams(-1, -2))
        addView(
            fallbackCard,
            LayoutParams(-1, -2).apply {
                setMargins(context.dp(20), context.dp(6), context.dp(20), context.dp(2))
            },
        )

        // Assemble Personal Utility Bar
        addView(
            quickActionsRow,
            LayoutParams(-1, -2).apply {
                setMargins(context.dp(20), context.dp(10), context.dp(20), 0)
            },
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val nextWidth = computeCardWidthPx(w)
        if (nextWidth != currentCardWidthPx) {
            currentCardWidthPx = nextWidth
            if (!showingSkeleton && renderedItems.isNotEmpty()) {
                recomputeUniformHeights(renderedItems)
            }
            galleryRail.post {
                if (showingSkeleton) {
                    skeletonAdapter.notifyDataSetChanged()
                } else {
                    galleryAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    fun attachGlide(requestManager: RequestManager) {
        glide = requestManager
    }

    fun setCallbacks(callbacks: Callbacks?) {
        this.callbacks = callbacks
    }

    fun render(state: DiscoverViewModel.ArtlistShowcaseState) {
        latestState = state
        updateHeaderStats(state.stats)
        updateUtilityBar(state)

        if (state.loading && !state.hasAnyContent) {
            laneScroller.isVisible = false
            fallbackCard.isVisible = false
            galleryRail.isVisible = true
            quickActionsRow.isVisible = true
            if (!showingSkeleton) {
                showingSkeleton = true
                galleryRail.adapter = skeletonAdapter
            }
            return
        }

        if (!state.hasAnyContent) {
            laneScroller.isVisible = false
            galleryRail.isVisible = false
            fallbackCard.isVisible = true
            quickActionsRow.isVisible = false
            bindFallbackCard(state.error)
            return
        }

        fallbackCard.isVisible = false
        galleryRail.isVisible = true
        quickActionsRow.isVisible = true

        val availableLanes = availableLanesFor(state)
        if (activeLane !in availableLanes) {
            activeLane = availableLanes.first()
        }
        updateLanePills(availableLanes)
        selectLane(activeLane, scrollToStart = false)
    }

    fun refreshVisibleMasks() {
        if (!showingSkeleton && galleryRail.isVisible) {
            if (renderedItems.isNotEmpty()) {
                recomputeUniformHeights(renderedItems)
            }
            galleryAdapter.notifyDataSetChanged()
        }
    }

    fun clearOnDestroyView() {
        galleryRail.adapter = null
        glide = null
        callbacks = null
    }

    @VisibleForTesting
    internal fun currentActiveLane(): Lane = activeLane

    @VisibleForTesting
    internal fun visibleCardCountForTest(): Int =
        if (showingSkeleton || !galleryRail.isVisible) 0 else galleryAdapter.itemCount

    @VisibleForTesting
    internal fun isFallbackVisibleForTest(): Boolean = fallbackCard.isVisible

    @VisibleForTesting
    internal fun uniformCardHeightPxForTest(): Int = currentCardHeightPx

    @VisibleForTesting
    internal fun uniformStageHeightPxForTest(): Int = currentStageHeightPx

    @VisibleForTesting
    internal fun galleryRecyclerForTest(): RecyclerView = galleryRail

    @VisibleForTesting
    internal fun selectLaneForTest(lane: Lane) {
        if (lane in availableLanesFor(latestState)) {
            selectLane(lane, scrollToStart = true)
        }
    }

    private fun availableLanesFor(state: DiscoverViewModel.ArtlistShowcaseState): List<Lane> {
        val lanes = ArrayList<Lane>(3)
        if (state.featured.isNotEmpty()) lanes.add(Lane.FEATURED)
        if (state.recommended.isNotEmpty()) lanes.add(Lane.RECOMMENDED)
        if (state.fresh.isNotEmpty()) lanes.add(Lane.FRESH)
        return lanes
    }

    private fun itemsForLane(state: DiscoverViewModel.ArtlistShowcaseState, lane: Lane): List<Artlist> =
        when (lane) {
            Lane.FEATURED -> state.featured
            Lane.RECOMMENDED -> state.recommended
            Lane.FRESH -> state.fresh
        }

    private fun selectLane(lane: Lane, scrollToStart: Boolean) {
        val laneChanged = renderedLane != lane
        activeLane = lane
        laneChips.forEach { (k, chip) -> applyLaneChipStyle(chip, selected = k == lane) }

        val items = itemsForLane(latestState, lane)
        val savingIds = latestState.savingIds
        val totalCount = latestState.stats.totalArtlists
        val switchingFromSkeleton = showingSkeleton

        if (switchingFromSkeleton) {
            showingSkeleton = false
            galleryRail.adapter = galleryAdapter
        }

        val onlyQuickStateChanged = !switchingFromSkeleton &&
            !laneChanged &&
            renderedTotalCount == totalCount &&
            renderedItems.size == items.size &&
            renderedItems.indices.all { i ->
                val prev = renderedItems[i]
                val next = items[i]
                prev.id == next.id &&
                    prev.name == next.name &&
                    prev.description == next.description &&
                    prev.coverMediaId == next.coverMediaId &&
                    prev.cover?.id == next.cover?.id &&
                    prev.previewWorks?.size == next.previewWorks?.size
            }

        renderedLane = lane
        renderedItems = items
        renderedSavingIds = savingIds
        renderedTotalCount = totalCount

        if (onlyQuickStateChanged) {
            galleryAdapter.updateQuickStates(items, savingIds)
        } else {
            recomputeUniformHeights(items)
            galleryAdapter.submit(items, savingIds, totalCount)
            if (scrollToStart || laneChanged) {
                railLayoutManager.scrollToPositionWithOffset(0, 0)
            }
        }
    }

    /**
     * Measures the active lane's items (<= 8, text/visibility only with zero Glide requests) at the
     * current card width so every gallery card and the trailing portal card share identical stage and
     * overall heights, producing razor-straight top, horizon, and bottom lines across the rail.
     */
    private fun recomputeUniformHeights(items: List<Artlist>) {
        if (items.isEmpty()) {
            currentStageHeightPx = 0
            currentCardHeightPx = ViewGroup.LayoutParams.WRAP_CONTENT
            currentShowBodyPlaceholder = false
            return
        }
        val viewerUid = SessionManager.loggedInUid
        val hasAnyBodyBlock = items.any { item ->
            resolveSafeDiscoverPreviews(item).isNotEmpty() ||
                item.topTags.orEmpty().any { it.name.isNotBlank() } ||
                item.description.isNotBlank()
        }
        currentShowBodyPlaceholder = hasAnyBodyBlock
        val widthSpec = MeasureSpec.makeMeasureSpec(currentCardWidthPx, MeasureSpec.EXACTLY)
        val unboundedH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var maxStageH = 0
        for (item in items) {
            val isOwner = viewerUid > 0L && item.uid == viewerUid
            measurePrototype.bindForMeasure(
                item = item,
                isOwner = isOwner,
                hasQuickAction = isOwner || viewerUid > 0L,
                showBodyPlaceholder = hasAnyBodyBlock,
            )
            measurePrototype.applyUniformHeights(stageHeightPx = 0, cardHeightPx = ViewGroup.LayoutParams.WRAP_CONTENT)
            measurePrototype.measure(widthSpec, unboundedH)
            maxStageH = max(maxStageH, measurePrototype.measuredStageHeight())
        }

        var maxCardH = 0
        for (item in items) {
            val isOwner = viewerUid > 0L && item.uid == viewerUid
            measurePrototype.bindForMeasure(
                item = item,
                isOwner = isOwner,
                hasQuickAction = isOwner || viewerUid > 0L,
                showBodyPlaceholder = hasAnyBodyBlock,
            )
            measurePrototype.applyUniformHeights(stageHeightPx = maxStageH, cardHeightPx = ViewGroup.LayoutParams.WRAP_CONTENT)
            measurePrototype.measure(widthSpec, unboundedH)
            maxCardH = max(maxCardH, measurePrototype.measuredHeight)
        }

        currentStageHeightPx = maxStageH
        currentCardHeightPx = maxCardH.coerceAtLeast(context.dp(156))
    }

    private fun updateHeaderStats(stats: ArtlistDiscoverStats) {
        subtitleView.text = if (stats.totalArtlists > 0 && stats.totalWorks > 0) {
            context.getString(
                R.string.artlist_discover_subtitle_stats,
                formatCompactMetric(stats.totalArtlists.toLong()),
                formatCompactMetric(stats.totalWorks.toLong()),
            )
        } else {
            context.getString(R.string.artlist_discover_subtitle_fallback)
        }
    }

    private fun updateUtilityBar(state: DiscoverViewModel.ArtlistShowcaseState) {
        val mineTotal = state.stats.viewerCreatedCount + state.stats.viewerSavedCount
        myArtlistsLabel.text = if (mineTotal > 0) {
            context.getString(R.string.artlist_discover_mine_count, formatCompactMetric(mineTotal.toLong()))
        } else {
            context.getString(R.string.artlist_mine_title)
        }
    }

    private fun updateLanePills(available: List<Lane>) {
        laneScroller.isVisible = available.size >= 2
        if (!laneScroller.isVisible) return
        var firstVisible = true
        Lane.entries.forEach { lane ->
            val chip = laneChips[lane] ?: return@forEach
            val shown = lane in available
            chip.isVisible = shown
            if (shown) {
                (chip.layoutParams as? LayoutParams)?.marginStart = if (firstVisible) 0 else context.dp(8)
                firstVisible = false
            }
            applyLaneChipStyle(chip, selected = lane == activeLane)
        }
    }

    private fun bindFallbackCard(error: String?) {
        if (!error.isNullOrBlank()) {
            fallbackTitle.setText(R.string.artlist_discover_error_title)
            fallbackDesc.text = error
            fallbackPrimaryBtn.setText(R.string.artlist_discover_retry)
        } else {
            fallbackTitle.setText(R.string.artlist_discover_empty_title)
            fallbackDesc.setText(R.string.artlist_discover_empty_desc)
            fallbackPrimaryBtn.setText(R.string.artlist_create)
        }
    }

    private fun buildLaneChip(text: CharSequence): TextView =
        context.label(text, 13f, 500, context.color(R.color.v3_text_2)).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            isSingleLine = true
            minHeight = context.dp(48)
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
            isClickable = true
            isFocusable = true
            pressScale(0.96f)
            applyLaneChipStyle(this, selected = false)
        }

    private fun applyLaneChipStyle(chip: TextView, selected: Boolean) {
        val insetY = context.dp(7)
        val stroke = context.hairlinePx()
        val pill = shape(
            context.dpF(999f),
            if (selected) palette.alpha20 else palette.alpha08,
            if (selected) palette.alpha30 else palette.alpha15,
            stroke,
        )
        chip.background = ZeroPaddingInsetDrawable(pill, 0, insetY, 0, insetY)
        chip.setTextColor(if (selected) palette.textAccent else context.color(R.color.v3_text_2))
        chip.typeface = context.v3Font(if (selected) 600 else 500)
        chip.isSelected = selected
    }

    private fun buildUtilityPill(
        iconRes: Int,
        textView: TextView,
        tinted: Boolean,
        onClick: (View) -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
        background = if (tinted) {
            context.ripple(
                palette.pillSecondary(context.dpF(16f), context.hairlinePx()),
                shape(context.dpF(16f), Color.WHITE),
            )
        } else {
            context.cardSurface(16)
        }
        isClickable = true
        isFocusable = true
        pressScale(0.96f)
        addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(palette.textAccent)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(context.dp(18), context.dp(18)).apply { marginEnd = context.dp(7) },
        )
        addView(textView, LayoutParams(-2, -2))
        setOnClickListener(onClick)
    }

    private fun computeCardWidthPx(containerWidthPx: Int): Int {
        val w = if (containerWidthPx > 0) containerWidthPx else resources.displayMetrics.widthPixels
        val minCard = context.dp(248)
        val maxCard = if (w >= context.dp(600)) context.dp(296) else context.dp(282)
        return (w - context.dp(44)).coerceIn(minCard, maxCard)
    }
}

/** Filters showcase preview works strictly through mute & AI-blur boundaries and avoids single-cover duplication. */
internal fun resolveSafeDiscoverPreviews(item: Artlist): List<Pair<Illust, String>> {
    val coverId = item.cover?.id ?: 0L
    val hasCustomCover = item.coverImage?.previewUrl?.isNotBlank() == true
    val raw = item.previewWorks.orEmpty()
    val seen = HashSet<Long>(raw.size)
    val safe = ArrayList<Pair<Illust, String>>(4)
    for (work in raw) {
        if (work.id > 0L && !seen.add(work.id)) continue
        if (IllustNovelFilter.shouldHideAi(work)) continue
        val url = artlistCoverUrl(work) ?: continue
        safe.add(work to url)
        if (safe.size >= 4) break
    }
    if (!hasCustomCover && safe.size == 1 && safe[0].first.id == coverId && coverId > 0L) {
        return emptyList()
    }
    return safe
}

private data class DiscoverCardLayoutSpec(
    val widthPx: Int,
    val stageHeightPx: Int,
    val cardHeightPx: Int,
    val showBodyPlaceholder: Boolean,
)

private class DiscoverArtlistAdapter(
    private val layoutSpecProvider: () -> DiscoverCardLayoutSpec,
    private val glideProvider: () -> RequestManager,
    private val accentCache: LruCache<String, Int>,
    private val onOpenArtlist: (Artlist) -> Unit,
    private val onToggleSave: (Artlist) -> Unit,
    private val onEditArtlist: (Artlist) -> Unit,
    private val onOpenOwner: (Long) -> Unit,
    private val onExploreAll: () -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<Artlist> = emptyList()
    private var savingIds: Set<Long> = emptySet()
    private var totalArtlists: Int = 0

    init {
        setHasStableIds(true)
    }

    private val showPortal: Boolean
        get() = items.size >= PORTAL_MIN_ITEMS

    fun submit(newItems: List<Artlist>, newSavingIds: Set<Long>, totalCount: Int) {
        items = newItems
        savingIds = newSavingIds
        totalArtlists = totalCount
        notifyDataSetChanged()
    }

    fun updateQuickStates(newItems: List<Artlist>, newSavingIds: Set<Long>) {
        val oldItems = items
        val oldSaving = savingIds
        items = newItems
        savingIds = newSavingIds
        for (i in newItems.indices) {
            val prev = oldItems.getOrNull(i)
            val next = newItems[i]
            val prevBusy = prev != null && prev.id in oldSaving
            val nextBusy = next.id in newSavingIds
            if (prev == null ||
                prev.saved != next.saved ||
                prev.saveCount != next.saveCount ||
                prev.workCount != next.workCount ||
                prevBusy != nextBusy
            ) {
                notifyItemChanged(i, PAYLOAD_QUICK_STATE)
            }
        }
    }

    override fun getItemCount(): Int = items.size + if (showPortal) 1 else 0

    override fun getItemViewType(position: Int): Int =
        if (position < items.size) TYPE_CARD else TYPE_PORTAL

    override fun getItemId(position: Int): Long =
        if (position < items.size) items[position].id else PORTAL_ITEM_ID

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        when (viewType) {
            TYPE_PORTAL -> PortalHolder(DiscoverArtlistPortalCard(parent.context))
            else -> CardHolder(
                DiscoverArtlistCardView(
                    context = parent.context,
                    glide = glideProvider(),
                    accentCache = accentCache,
                ),
            )
        }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is CardHolder -> {
                val item = items[position]
                bindCardFull(holder.card, item)
            }
            is PortalHolder -> {
                val spec = layoutSpecProvider()
                holder.portal.bind(totalArtlists, spec.cardHeightPx, onExploreAll)
            }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (holder is CardHolder && payloads.contains(PAYLOAD_QUICK_STATE) && position < items.size) {
            val item = items[position]
            val viewerUid = SessionManager.loggedInUid
            val isOwner = viewerUid > 0L && item.uid == viewerUid
            val saveBusy = item.id in savingIds
            holder.card.bindQuickState(
                item = item,
                isOwner = isOwner,
                saveBusy = saveBusy,
                onQuickActionClick = quickActionFor(item, viewerUid, isOwner),
            )
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is CardHolder) {
            holder.card.recycle()
        }
    }

    private fun bindCardFull(card: DiscoverArtlistCardView, item: Artlist) {
        val spec = layoutSpecProvider()
        card.setTargetWidthPx(spec.widthPx)
        card.applyUniformHeights(spec.stageHeightPx, spec.cardHeightPx)
        val viewerUid = SessionManager.loggedInUid
        val isOwner = viewerUid > 0L && item.uid == viewerUid
        val saveBusy = item.id in savingIds
        card.bind(
            item = item,
            isOwner = isOwner,
            saveBusy = saveBusy,
            ownerAvatarUrl = resolveCachedCuratorAvatar(item, viewerUid),
            showBodyPlaceholder = spec.showBodyPlaceholder,
            onQuickActionClick = quickActionFor(item, viewerUid, isOwner),
            onOwnerClick = if (item.uid > 0L) ({ onOpenOwner(item.uid) }) else null,
            onClick = { onOpenArtlist(item) },
        )
    }

    private fun quickActionFor(item: Artlist, viewerUid: Long, isOwner: Boolean): (() -> Unit)? = when {
        isOwner -> ({ onEditArtlist(item) })
        viewerUid > 0L -> ({ onToggleSave(item) })
        else -> null
    }

    private class CardHolder(val card: DiscoverArtlistCardView) : RecyclerView.ViewHolder(card)
    private class PortalHolder(val portal: DiscoverArtlistPortalCard) : RecyclerView.ViewHolder(portal)

    companion object {
        private const val TYPE_CARD = 0
        private const val TYPE_PORTAL = 1
        private const val PORTAL_MIN_ITEMS = 3
        private const val PORTAL_ITEM_ID = -101L
        private const val PAYLOAD_QUICK_STATE = "quick_state"
    }
}

/**
 * Horizontal editorial gallery card designed specifically for the Discovery Tab Artlist Showcase:
 * 1. Full-bleed cover-tinted atmospheric stage with 1:1 stacked cover deck, editorial title,
 *    context signal pill, tabular metrics, and in-place frosted heart/edit action.
 * 2. Clean V3 card body hosting a 4-tile curated artwork preview filmstrip (with +N overflow pill),
 *    multi-hue WCAG-verified `#tag` chips (or gradient-bar curator note fallback), and curator footer.
 */
internal class DiscoverArtlistCardView(
    context: Context,
    private val glide: RequestManager? = null,
    private val accentCache: LruCache<String, Int>? = null,
) : FrameLayout(context) {

    private val palette = V3Palette.from(context)
    private val requestManager: RequestManager
        get() = glide ?: Glide.with(this)

    private var targetWidthPx: Int = context.dp(282)
    private var boundCoverKey: String? = UNSET_KEY
    private var boundAvatarUrl: String? = UNSET_KEY
    private val boundPreviewUrls = arrayOfNulls<String>(4)
    private var lastSavedListId: Long = -1L
    private var lastSavedState: Boolean? = null
    private var pendingBackdropTask: Runnable? = null

    private val cardContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.cardSurface(22)
        clipToOutline = true
        isClickable = true
        isFocusable = true
        pressScale(0.985f)
    }
    private val outlineOverlay = View(context).apply {
        background = shape(context.dpF(22f), Color.TRANSPARENT, palette.cardHairline, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    // ── Atmospheric Top Stage ───────────────────────────────────────────────────
    private val stageBackdrop = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = artlistHeroFallbackDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val stageScrim = View(context).apply {
        background = artlistCardScrimDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val stackBack2 = View(context).apply {
        background = shape(context.dpF(12f), 0x26FFFFFF, 0x24FFFFFF, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val stackBack1 = View(context).apply {
        background = shape(context.dpF(14f), 0x3BFFFFFF, 0x30FFFFFF, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val coverImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverPlaceholder = ImageView(context).apply {
        setImageResource(R.drawable.ic_collections_black_24dp)
        imageTintList = ColorStateList.valueOf(0x99FFFFFF.toInt())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverBorder = View(context).apply {
        background = shape(context.dpF(15f), Color.TRANSPARENT, 0x4DFFFFFF, context.dp(1).coerceAtLeast(2))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverCountBadge = context.label("", 9.5f, 700, Color.WHITE).apply {
        fontFeatureSettings = "tnum"
        setPadding(context.dp(5), context.dp(2), context.dp(5), context.dp(2))
        background = shape(context.dpF(99f), 0xAD090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
        maxLines = 1
    }
    private val coverFrame = FrameLayout(context).apply {
        background = shape(context.dpF(15f), 0x33000000)
        clipToOutline = true
        elevation = context.dpF(4f)
        addView(coverImage, LayoutParams(-1, -1))
        addView(coverPlaceholder, LayoutParams(context.dp(26), context.dp(26), Gravity.CENTER))
        addView(coverBorder, LayoutParams(-1, -1))
        addView(
            coverCountBadge,
            LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = context.dp(4)
                bottomMargin = context.dp(4)
            },
        )
    }
    private val coverDeck = FrameLayout(context).apply {
        addView(stackBack2, LayoutParams(context.dp(56), context.dp(56), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(
            stackBack1,
            LayoutParams(context.dp(66), context.dp(66), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(4)
            },
        )
        addView(
            coverFrame,
            LayoutParams(context.dp(76), context.dp(76), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(8)
            },
        )
    }

    private val titleView = context.label("", 15.5f, 700, Color.WHITE).apply {
        lineHeightRatio(1.24f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        if (Build.VERSION.SDK_INT >= 29) {
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        }
        setShadowLayer(context.dpF(3f), 0f, context.dpF(1f), 0x52000000)
    }
    private val contextPill = context.label("", 10f, 600, 0xF5FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.02f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
    }
    private val updatedView = context.label("", 10.5f, 500, 0xD6FFFFFF.toInt()).apply {
        setPadding(0, context.dp(2), 0, context.dp(2))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isVisible = false
    }
    private val metaRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val stageContainer = FrameLayout(context)
    private val bodySlot = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val metricsView = context.label("", 12f, 500, 0xDEFFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        lineHeightRatio(1.3f)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val quickActionCircle = FrameLayout(context).apply {
        background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
    }
    private val quickActionIcon = ImageView(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val quickActionBtn = FrameLayout(context).apply {
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        isClickable = true
        isFocusable = true
        pressScale(0.90f)
        isVisible = false
        quickActionCircle.addView(quickActionIcon, LayoutParams(context.dp(17), context.dp(17), Gravity.CENTER))
        addView(quickActionCircle, LayoutParams(context.dp(34), context.dp(34), Gravity.CENTER))
    }

    private val stageInner = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(108)
        setPadding(context.dp(13), context.dp(12), context.dp(4), context.dp(12))
    }

    // ── Bottom V3 Surface (Filmstrip + Tags / Note + Curator Footer) ────────────
    private val previewTiles = ArrayList<FrameLayout>(4)
    private val previewImages = ArrayList<ImageView>(4)
    private val previewOverflowBadge = context.label("", 10f, 700, Color.WHITE).apply {
        fontFeatureSettings = "tnum"
        setPadding(context.dp(5), context.dp(1), context.dp(5), context.dp(1))
        background = shape(context.dpF(99f), 0xBA090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
        maxLines = 1
        isVisible = false
    }
    private val previewStrip = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(context.dp(13), context.dp(11), context.dp(13), 0)
        isVisible = false
    }

    private val tagRow = SingleLineChipRow(context, gapPx = context.dp(6)).apply {
        setPadding(context.dp(13), context.dp(9), context.dp(13), 0)
        isVisible = false
    }

    private val noteBar = View(context).apply {
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(palette.primary, palette.scrollProgressMid),
        ).apply { cornerRadius = context.dpF(99f) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val descriptionView = context.label("", 12.5f, 400, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.44f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val noteRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(context.dp(13), context.dp(10), context.dp(13), 0)
        addView(noteBar, LinearLayout.LayoutParams(context.dp(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
            marginEnd = context.dp(8)
        })
        addView(descriptionView, LinearLayout.LayoutParams(0, -2, 1f))
        isVisible = false
    }

    private val footerDivider = View(context).apply {
        setBackgroundColor(palette.cardHairline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val curatorMonogram = context.label("", 10.5f, 700, palette.textAccent).apply {
        gravity = Gravity.CENTER
        background = shape(context.dpF(999f), palette.alpha15)
    }
    private val curatorAvatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), Color.TRANSPARENT)
        clipToOutline = true
        isVisible = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val curatorAvatarRing = FrameLayout(context).apply {
        background = shape(context.dpF(999f), Color.TRANSPARENT, palette.cardHairline, context.hairlinePx())
        setPadding(context.dp(1), context.dp(1), context.dp(1), context.dp(1))
        addView(curatorMonogram, LayoutParams(-1, -1))
        addView(curatorAvatar, LayoutParams(-1, -1))
    }
    private val curatorName = context.label("", 12.5f, 600, context.color(R.color.v3_text_1)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val curatorTapGroup = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(44)
        setPadding(0, context.dp(4), context.dp(6), context.dp(4))
        addView(curatorAvatarRing, LinearLayout.LayoutParams(context.dp(24), context.dp(24)))
        addView(curatorName, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(7) })
    }
    private val artistCountView = context.label("", 11.5f, 500, context.color(R.color.v3_text_2)).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        isVisible = false
    }
    private val footerChevron = ImageView(context).apply {
        setImageResource(R.drawable.ic_v3_chevron_24)
        imageTintList = ColorStateList.valueOf(V3Palette.withAlpha(context.color(R.color.v3_text_2), 0.72f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val curatorFooter = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(13), context.dp(2), context.dp(10), context.dp(4))
        addView(curatorTapGroup, LinearLayout.LayoutParams(0, -2, 1f))
        addView(artistCountView, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(2) })
        addView(footerChevron, LinearLayout.LayoutParams(context.dp(16), context.dp(16)))
    }

    init {
        layoutParams = RecyclerView.LayoutParams(targetWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

        // Assemble Stage (single-line metaRow keeps stage height crisp & predictable across sibling cards)
        metaRow.addView(contextPill, LinearLayout.LayoutParams(-2, -2))
        metaRow.addView(
            updatedView,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(6) },
        )

        val identityCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView, LinearLayout.LayoutParams(-1, -2))
            addView(metaRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
            addView(metricsView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
        }
        stageInner.addView(coverDeck, LinearLayout.LayoutParams(context.dp(76), context.dp(84)))
        stageInner.addView(identityCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(11) })
        stageInner.addView(
            quickActionBtn,
            LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                gravity = Gravity.TOP
            },
        )
        stageContainer.addView(stageBackdrop, LayoutParams(-1, -1))
        stageContainer.addView(stageScrim, LayoutParams(-1, -1))
        stageContainer.addView(stageInner, LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))

        // Prebuild 4 Preview Filmstrip Tiles
        repeat(4) { idx ->
            val img = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val tileBorder = View(context).apply {
                background = shape(context.dpF(10f), Color.TRANSPARENT, palette.cardHairline, context.hairlinePx())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val tile = FrameLayout(context).apply {
                background = shape(context.dpF(10f), context.color(R.color.v3_surface_2))
                clipToOutline = true
                addView(img, LayoutParams(-1, -1))
                addView(tileBorder, LayoutParams(-1, -1))
                isVisible = false
            }
            previewImages.add(img)
            previewTiles.add(tile)
            previewStrip.addView(
                tile,
                LinearLayout.LayoutParams(0, context.dp(52), 1f).apply {
                    if (idx > 0) marginStart = context.dp(5)
                },
            )
        }

        bodySlot.addView(previewStrip, LinearLayout.LayoutParams(-1, -2))
        bodySlot.addView(tagRow, LinearLayout.LayoutParams(-1, -2))
        bodySlot.addView(noteRow, LinearLayout.LayoutParams(-1, -2))

        cardContent.addView(stageContainer, LinearLayout.LayoutParams(-1, -2))
        cardContent.addView(bodySlot, LinearLayout.LayoutParams(-1, -2))
        cardContent.addView(
            footerDivider,
            LinearLayout.LayoutParams(-1, context.hairlinePx()).apply {
                setMargins(context.dp(13), context.dp(10), context.dp(13), 0)
            },
        )
        cardContent.addView(curatorFooter, LinearLayout.LayoutParams(-1, -2))

        addView(cardContent, LayoutParams(-1, -2))
        addView(outlineOverlay, LayoutParams(-1, -1))
    }

    fun setTargetWidthPx(widthPx: Int) {
        if (widthPx <= 0 || targetWidthPx == widthPx) return
        targetWidthPx = widthPx
        val lp = layoutParams ?: RecyclerView.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (lp.width != widthPx) {
            lp.width = widthPx
            layoutParams = lp
        }
    }

    fun applyUniformHeights(stageHeightPx: Int, cardHeightPx: Int) {
        val targetStageMin = stageHeightPx.coerceAtLeast(context.dp(108))
        if (stageContainer.minimumHeight != targetStageMin) {
            stageContainer.minimumHeight = targetStageMin
        }
        val stageLp = stageContainer.layoutParams
        val desiredStageH = if (stageHeightPx > 0) targetStageMin else ViewGroup.LayoutParams.WRAP_CONTENT
        if (stageLp.height != desiredStageH) {
            stageLp.height = desiredStageH
            stageContainer.layoutParams = stageLp
        }
        val lp = layoutParams ?: RecyclerView.LayoutParams(targetWidthPx, cardHeightPx)
        val desiredH = if (cardHeightPx > 0) cardHeightPx else ViewGroup.LayoutParams.WRAP_CONTENT
        if (lp.height != desiredH) {
            lp.height = desiredH
            layoutParams = lp
        }
        val contentLp = cardContent.layoutParams
        val desiredContentH = if (cardHeightPx > 0) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        if (contentLp.height != desiredContentH) {
            contentLp.height = desiredContentH
            cardContent.layoutParams = contentLp
        }
        val bodyLp = bodySlot.layoutParams as LinearLayout.LayoutParams
        val desiredBodyH = if (cardHeightPx > 0) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
        val desiredWeight = if (cardHeightPx > 0) 1f else 0f
        if (bodyLp.height != desiredBodyH || bodyLp.weight != desiredWeight) {
            bodyLp.height = desiredBodyH
            bodyLp.weight = desiredWeight
            bodySlot.layoutParams = bodyLp
        }
    }

    internal fun measuredStageHeight(): Int = stageContainer.measuredHeight

    /** Lightweight text & visibility bind for offscreen uniform-height measurement (zero Glide work). */
    internal fun bindForMeasure(
        item: Artlist,
        isOwner: Boolean,
        hasQuickAction: Boolean,
        showBodyPlaceholder: Boolean,
    ) {
        titleView.text = item.name
        bindContextPill(item, isOwner)
        val ts = if (item.updatedAt > 0L) item.updatedAt else item.createdAt
        val rel = formatArtlistRelativeTime(context, ts)
        updatedView.isVisible = rel.isNotBlank()
        if (updatedView.isVisible) updatedView.text = rel
        metricsView.text = buildCardMetrics(item)
        quickActionBtn.isVisible = hasQuickAction
        stageInner.setPaddingRelative(
            context.dp(13),
            context.dp(12),
            context.dp(if (hasQuickAction) 4 else 13),
            context.dp(12),
        )

        val safePreviews = resolveSafeDiscoverPreviews(item)
        previewStrip.isVisible = safePreviews.isNotEmpty()
        for (i in 0 until 4) {
            previewTiles[i].isVisible = i < safePreviews.size
        }

        val tags = item.topTags.orEmpty().filter { it.name.isNotBlank() }.take(3)
        bindTags(tags)
        bindNoteAndBodyVisibility(item, safePreviews.isNotEmpty(), tags.isNotEmpty(), showBodyPlaceholder)

        val author = item.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, item.uid) }
        curatorName.text = author
        artistCountView.isVisible = item.distinctArtistCount >= 2
        if (artistCountView.isVisible) {
            artistCountView.text = context.getString(R.string.artlist_discover_artists_count, item.distinctArtistCount)
        }
    }

    fun bind(
        item: Artlist,
        isOwner: Boolean,
        saveBusy: Boolean,
        ownerAvatarUrl: String?,
        showBodyPlaceholder: Boolean = false,
        onQuickActionClick: (() -> Unit)?,
        onOwnerClick: (() -> Unit)?,
        onClick: (() -> Unit)?,
    ) {
        // 1. Cover deck & atmospheric backdrop
        stackBack1.isVisible = item.workCount >= 2
        stackBack2.isVisible = item.workCount >= 3
        coverCountBadge.text = if (item.workCount > 0) {
            formatCompactMetric(item.workCount.toLong())
        } else {
            context.getString(R.string.artlist_detail_public_tag)
        }

        val coverModel = artlistCoverModel(item)
        val coverKey = artlistCoverKey(coverModel)
        if (boundCoverKey != coverKey) {
            boundCoverKey = coverKey
            bindCover(coverModel, coverKey)
        }

        // 2. Title, signal pill, updated time, metrics & quick action
        titleView.text = item.name
        bindContextPill(item, isOwner)
        val ts = if (item.updatedAt > 0L) item.updatedAt else item.createdAt
        val rel = formatArtlistRelativeTime(context, ts)
        updatedView.isVisible = rel.isNotBlank()
        if (updatedView.isVisible) {
            updatedView.text = rel
        }
        bindQuickState(item, isOwner, saveBusy, onQuickActionClick)

        // 3. Curated 4-tile artwork preview filmstrip
        val safePreviews = resolveSafeDiscoverPreviews(item)
        bindPreviewStrip(safePreviews, item.workCount)

        // 4. Multi-hue thematic tags OR curator description note
        val tags = item.topTags.orEmpty().filter { it.name.isNotBlank() }.take(3)
        bindTags(tags)
        bindNoteAndBodyVisibility(item, safePreviews.isNotEmpty(), tags.isNotEmpty(), showBodyPlaceholder)

        // 5. Curator footer
        val author = item.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, item.uid) }
        curatorName.text = author
        curatorMonogram.text = curatorInitial(author)
        if (boundAvatarUrl != ownerAvatarUrl) {
            boundAvatarUrl = ownerAvatarUrl
            if (ownerAvatarUrl.isNullOrBlank()) {
                requestManager.clear(curatorAvatar)
                curatorAvatar.setImageDrawable(null)
                curatorAvatar.isVisible = false
                curatorMonogram.isVisible = true
            } else {
                curatorAvatar.isVisible = true
                curatorMonogram.isVisible = true
                requestManager.load(GlideUtil.getUrl(ownerAvatarUrl))
                    .circleCrop()
                    .into(curatorAvatar)
            }
        }
        if (onOwnerClick != null && item.uid > 0L) {
            curatorTapGroup.background = context.ripple(null, shape(context.dpF(10f), Color.WHITE))
            curatorTapGroup.isClickable = true
            curatorTapGroup.isFocusable = true
            curatorTapGroup.setOnClickListener { onOwnerClick() }
        } else {
            curatorTapGroup.background = null
            curatorTapGroup.isClickable = false
            curatorTapGroup.isFocusable = false
            curatorTapGroup.setOnClickListener(null)
        }

        artistCountView.isVisible = item.distinctArtistCount >= 2
        if (artistCountView.isVisible) {
            artistCountView.text = context.getString(R.string.artlist_discover_artists_count, item.distinctArtistCount)
        }

        cardContent.setOnClickListener { onClick?.invoke() }
    }

    fun bindQuickState(
        item: Artlist,
        isOwner: Boolean,
        saveBusy: Boolean,
        onQuickActionClick: (() -> Unit)?,
    ) {
        metricsView.text = buildCardMetrics(item)
        if (onQuickActionClick == null) {
            quickActionBtn.isVisible = false
            quickActionBtn.setOnClickListener(null)
            resetQuickActionScale()
            stageInner.setPaddingRelative(context.dp(13), context.dp(12), context.dp(13), context.dp(12))
            return
        }
        stageInner.setPaddingRelative(context.dp(13), context.dp(12), context.dp(4), context.dp(12))
        quickActionBtn.isVisible = true
        quickActionBtn.isEnabled = !saveBusy
        quickActionBtn.alpha = if (saveBusy) 0.52f else 1f

        val sameList = lastSavedListId == item.id
        if (isOwner) {
            resetQuickActionScale()
            quickActionBtn.contentDescription = context.getString(R.string.artlist_edit)
            quickActionCircle.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
            quickActionIcon.setImageResource(R.drawable.ic_collections_black_24dp)
            quickActionIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            lastSavedListId = item.id
            lastSavedState = null
            quickActionBtn.setOnClickListener { v ->
                WitHaptics.tick(v)
                onQuickActionClick()
            }
        } else {
            val saved = item.saved
            quickActionBtn.contentDescription = context.getString(
                if (saved) R.string.artlist_collected else R.string.artlist_collect,
            )
            if (saved) {
                quickActionCircle.background = shape(context.dpF(999f), 0x52F43F5E, 0x88FB7185.toInt(), context.hairlinePx())
                quickActionIcon.setImageResource(R.drawable.ic_favorite_black_24dp)
                quickActionIcon.imageTintList = ColorStateList.valueOf(0xFFFF6B81.toInt())
                if (sameList && lastSavedState == false && motionEnabled()) {
                    quickActionIcon.animate().cancel()
                    quickActionIcon.scaleX = 0.72f
                    quickActionIcon.scaleY = 0.72f
                    quickActionIcon.animate().scaleX(1.22f).scaleY(1.22f).setDuration(140)
                        .withEndAction {
                            quickActionIcon.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                        }.start()
                } else {
                    resetQuickActionScale()
                }
            } else {
                resetQuickActionScale()
                quickActionCircle.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
                quickActionIcon.setImageResource(R.drawable.ic_favorite_border_black_24dp)
                quickActionIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            }
            lastSavedListId = item.id
            lastSavedState = saved
            quickActionBtn.setOnClickListener { v ->
                if (!saveBusy) {
                    WitHaptics.toggle(v, !saved)
                    onQuickActionClick()
                }
            }
        }
    }

    private fun bindNoteAndBodyVisibility(
        item: Artlist,
        hasPreviews: Boolean,
        hasTags: Boolean,
        showBodyPlaceholder: Boolean,
    ) {
        val hasDesc = item.description.isNotBlank()
        val showDesc = hasDesc && (!hasTags || !hasPreviews)
        val showQuietPlaceholder = !showDesc && !hasPreviews && !hasTags && showBodyPlaceholder
        noteRow.isVisible = showDesc || showQuietPlaceholder
        if (showDesc) {
            noteBar.alpha = 1f
            descriptionView.alpha = 1f
            descriptionView.maxLines = if (!hasPreviews) 2 else 1
            descriptionView.text = item.description
        } else if (showQuietPlaceholder) {
            noteBar.alpha = 0.42f
            descriptionView.alpha = 0.78f
            descriptionView.maxLines = 1
            descriptionView.setText(R.string.artlist_detail_info_visibility_public)
        }
        val hasBodyContent = previewStrip.isVisible || tagRow.isVisible || noteRow.isVisible
        bodySlot.isVisible = hasBodyContent
        footerDivider.isVisible = hasBodyContent
    }

    private fun bindContextPill(item: Artlist, isOwner: Boolean) {
        when {
            item.overlapCount > 0 -> {
                contextPill.text = context.getString(R.string.artlist_overlap_badge, item.overlapCount)
                contextPill.setTextColor(Color.WHITE)
                contextPill.background = shape(context.dpF(999f), 0x45FFFFFF, 0x66FFFFFF, context.hairlinePx())
            }
            isOwner -> {
                contextPill.text = context.getString(R.string.artlist_mine_title)
                contextPill.setTextColor(0xF5FFFFFF.toInt())
                contextPill.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x42FFFFFF, context.hairlinePx())
            }
            item.highlightReason == "trending" -> {
                contextPill.text = context.getString(R.string.artlist_discover_badge_trending)
                contextPill.setTextColor(Color.WHITE)
                contextPill.background = shape(context.dpF(999f), 0x3DFFFFFF, 0x5CFFFFFF, context.hairlinePx())
            }
            item.highlightReason == "fresh" -> {
                contextPill.text = context.getString(R.string.artlist_discover_badge_fresh)
                contextPill.setTextColor(0xF2FFFFFF.toInt())
                contextPill.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
            }
            else -> {
                contextPill.text = context.getString(R.string.artlist_detail_id_badge, item.id)
                contextPill.setTextColor(0xEEFFFFFF.toInt())
                contextPill.background = shape(context.dpF(999f), 0x26FFFFFF, 0x36FFFFFF, context.hairlinePx())
            }
        }
    }

    private fun bindPreviewStrip(safePreviews: List<Pair<Illust, String>>, totalWorks: Int) {
        if (safePreviews.isEmpty()) {
            previewStrip.isVisible = false
            (previewOverflowBadge.parent as? ViewGroup)?.removeView(previewOverflowBadge)
            for (i in 0 until 4) {
                if (boundPreviewUrls[i] != null) {
                    boundPreviewUrls[i] = null
                    requestManager.clear(previewImages[i])
                    previewImages[i].setImageDrawable(null)
                }
                previewTiles[i].isVisible = false
            }
            return
        }

        previewStrip.isVisible = true
        val shown = safePreviews.size
        val placeholderBg = context.color(R.color.v3_surface_2)
        for (i in 0 until 4) {
            val tile = previewTiles[i]
            val img = previewImages[i]
            if (i < shown) {
                tile.isVisible = true
                val url = safePreviews[i].second
                if (boundPreviewUrls[i] != url) {
                    boundPreviewUrls[i] = url
                    requestManager.load(GlideUtil.getUrl(url))
                        .centerCrop()
                        .placeholder(ColorDrawable(placeholderBg))
                        .into(img)
                }
            } else {
                tile.isVisible = false
                if (boundPreviewUrls[i] != null) {
                    boundPreviewUrls[i] = null
                    requestManager.clear(img)
                    img.setImageDrawable(null)
                }
            }
        }

        val overflow = totalWorks - shown
        (previewOverflowBadge.parent as? ViewGroup)?.removeView(previewOverflowBadge)
        if (overflow > 0) {
            previewOverflowBadge.text = "+${formatCompactMetric(overflow.toLong())}"
            previewOverflowBadge.isVisible = true
            previewTiles[shown - 1].addView(
                previewOverflowBadge,
                LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = context.dp(4)
                    bottomMargin = context.dp(4)
                },
            )
        } else {
            previewOverflowBadge.isVisible = false
        }
    }

    private fun bindTags(tags: List<ArtlistInsightsTag>) {
        tagRow.removeAllViews()
        tagRow.isVisible = tags.isNotEmpty()
        if (tags.isEmpty()) return
        tags.forEachIndexed { idx, tag ->
            val colors = artlistTagChipColors(palette, palette.cardFill, idx, selected = false)
            val labelText = tag.translatedName?.takeIf { it.isNotBlank() } ?: tag.name
            val sb = SpannableStringBuilder("#").apply {
                setSpan(ForegroundColorSpan(colors.hashColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val start = length
                append(labelText)
                setSpan(ForegroundColorSpan(colors.textColor), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val chip = context.label(sb, 11f, 600, colors.textColor).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                background = shape(context.dpF(999f), colors.fill, colors.stroke, context.hairlinePx())
            }
            tagRow.addView(chip, ViewGroup.LayoutParams(-2, -2))
        }
    }

    private fun bindCover(coverModel: Any?, coverKey: String?) {
        pendingBackdropTask?.let(stageBackdrop::removeCallbacks)
        pendingBackdropTask = null
        if (coverModel == null) {
            requestManager.clear(coverImage)
            requestManager.clear(stageBackdrop)
            coverImage.setImageDrawable(null)
            coverPlaceholder.isVisible = true
            stageBackdrop.setImageDrawable(null)
            stageBackdrop.background = artlistHeroFallbackDrawable(palette.primary)
            stageScrim.background = artlistCardScrimDrawable(palette.primary)
            return
        }
        coverPlaceholder.isVisible = false
        val cachedAccent = coverKey?.let { accentCache?.get(it) }
        stageScrim.background = artlistCardScrimDrawable(cachedAccent ?: palette.primary)
        requestManager.clear(stageBackdrop)
        stageBackdrop.setImageDrawable(null)
        stageBackdrop.background = artlistHeroFallbackDrawable(cachedAccent ?: palette.primary)

        val coverPx = context.dp(76).coerceAtLeast(96)
        requestManager.asBitmap()
            .load(coverModel)
            .override(coverPx, coverPx)
            .centerCrop()
            .placeholder(ColorDrawable(0x26000000))
            .listener(object : RequestListener<Bitmap> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Bitmap>,
                    isFirstResource: Boolean,
                ): Boolean = false

                override fun onResourceReady(
                    resource: Bitmap,
                    model: Any,
                    target: Target<Bitmap>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    val accent = cachedAccent ?: extractCoverAccentColor(resource, palette.primary).also { extracted ->
                        if (coverKey != null) accentCache?.put(coverKey, extracted)
                    }
                    if (cachedAccent == null) {
                        stageScrim.background = artlistCardScrimDrawable(accent)
                    }
                    pendingBackdropTask?.let(stageBackdrop::removeCallbacks)
                    val task = Runnable {
                        pendingBackdropTask = null
                        if (boundCoverKey != coverKey) return@Runnable
                        requestManager.load(coverModel)
                            .override(BACKDROP_SIZE_PX, BACKDROP_SIZE_PX)
                            .centerCrop()
                            .transform(CpuBlurTransformation(BACKDROP_BLUR_RADIUS, BACKDROP_BLUR_SAMPLING))
                            .into(stageBackdrop)
                    }
                    pendingBackdropTask = task
                    stageBackdrop.post(task)
                    return false
                }
            })
            .into(coverImage)
    }

    private fun buildCardMetrics(item: Artlist): CharSequence {
        val sb = SpannableStringBuilder()
        fun appendStat(num: String, unit: String) {
            if (sb.isNotEmpty()) sb.append("  ·  ")
            val start = sb.length
            sb.append(num)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(Color.WHITE), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ")
            sb.append(unit)
        }
        appendStat(formatCompactMetric(item.workCount.toLong()), context.getString(R.string.artlist_detail_unit_works))
        appendStat(formatCompactMetric(item.saveCount.toLong()), context.getString(R.string.artlist_detail_unit_saves))
        return sb
    }

    private fun resetQuickActionScale() {
        quickActionIcon.animate().cancel()
        quickActionIcon.scaleX = 1f
        quickActionIcon.scaleY = 1f
    }

    fun recycle() {
        pendingBackdropTask?.let(stageBackdrop::removeCallbacks)
        pendingBackdropTask = null
        resetQuickActionScale()
        boundCoverKey = UNSET_KEY
        boundAvatarUrl = UNSET_KEY
        lastSavedListId = -1L
        lastSavedState = null
        requestManager.clear(coverImage)
        requestManager.clear(stageBackdrop)
        requestManager.clear(curatorAvatar)
        for (i in 0 until 4) {
            boundPreviewUrls[i] = null
            requestManager.clear(previewImages[i])
        }
    }

    @VisibleForTesting
    internal fun setCoverBitmapForTest(bitmap: Bitmap) {
        requestManager.clear(coverImage)
        requestManager.clear(stageBackdrop)
        coverPlaceholder.isVisible = false
        coverImage.setImageBitmap(bitmap)
        stageBackdrop.setImageBitmap(bitmap)
        val accent = extractCoverAccentColor(bitmap, palette.primary)
        stageScrim.background = artlistCardScrimDrawable(accent)
    }

    companion object {
        private const val UNSET_KEY = "__unset__"
        private const val BACKDROP_SIZE_PX = 96
        private const val BACKDROP_BLUR_RADIUS = 14
        private const val BACKDROP_BLUR_SAMPLING = 2
    }
}

/** Trailing "Explore All Artlists" portal card at the end of the horizontal showcase carousel. */
private class DiscoverArtlistPortalCard(context: Context) : LinearLayout(context) {
    private val palette = V3Palette.from(context)
    private val subtitle = context.label("", 11.5f, 500, context.color(R.color.v3_text_2)).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        lineHeightRatio(1.38f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        layoutParams = RecyclerView.LayoutParams(context.dp(136), ViewGroup.LayoutParams.WRAP_CONTENT)
        minimumHeight = context.dp(156)
        setPadding(context.dp(14), context.dp(16), context.dp(14), context.dp(16))
        background = context.ripple(
            shape(context.dpF(22f), palette.alpha08, palette.alpha20, context.hairlinePx()),
            shape(context.dpF(22f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.97f)

        val circle = FrameLayout(context).apply {
            background = palette.pillSecondary(context.dpF(999f), context.hairlinePx())
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.baseline_arrow_forward_24)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER),
            )
        }
        addView(circle, LayoutParams(context.dp(44), context.dp(44)))
        addView(
            context.label(
                context.getString(R.string.artlist_discover_more_title),
                14f,
                700,
                context.color(R.color.v3_text_1),
            ).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
            LayoutParams(-1, -2).apply { topMargin = context.dp(12) },
        )
        addView(subtitle, LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
    }

    fun bind(totalArtlists: Int, cardHeightPx: Int, onClick: () -> Unit) {
        val desiredH = if (cardHeightPx > 0) cardHeightPx else ViewGroup.LayoutParams.WRAP_CONTENT
        val lp = layoutParams ?: RecyclerView.LayoutParams(context.dp(136), desiredH)
        if (lp.height != desiredH) {
            lp.height = desiredH
            layoutParams = lp
        }
        subtitle.text = if (totalArtlists > 0) {
            context.getString(R.string.artlist_discover_more_subtitle, formatCompactMetric(totalArtlists.toLong()))
        } else {
            context.getString(R.string.artlist_discover_more_fallback)
        }
        setOnClickListener { v ->
            WitHaptics.tick(v)
            onClick()
        }
    }
}

/** Geometric skeleton matching [DiscoverArtlistCardView] dimensions so loading produces zero height jump. */
private class DiscoverArtlistSkeletonAdapter(
    private val count: Int,
    private val cardWidthProvider: () -> Int,
) : RecyclerView.Adapter<DiscoverArtlistSkeletonAdapter.Holder>() {

    class Holder(val view: DiscoverArtlistSkeletonCardView) : RecyclerView.ViewHolder(view)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(DiscoverArtlistSkeletonCardView(parent.context))

    override fun getItemCount(): Int = count

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.view.setTargetWidthPx(cardWidthProvider())
    }
}

private class DiscoverArtlistSkeletonCardView(context: Context) : LinearLayout(context) {
    private val palette = V3Palette.from(context)
    private var targetWidthPx = context.dp(282)

    init {
        orientation = VERTICAL
        layoutParams = RecyclerView.LayoutParams(targetWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        background = context.cardSurface(22)
        clipToOutline = true

        val blockColor = context.color(R.color.v3_surface_2)
        val stageBg = shape(0f, palette.alpha08)
        val stage = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = stageBg
            minimumHeight = context.dp(108)
            setPadding(context.dp(13), context.dp(14), context.dp(13), context.dp(14))

            addView(
                View(context).apply { background = shape(context.dpF(15f), blockColor) },
                LayoutParams(context.dp(76), context.dp(76)),
            )
            val lines = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(
                    View(context).apply { background = shape(context.dpF(6f), blockColor) },
                    LayoutParams(-1, context.dp(16)),
                )
                addView(
                    View(context).apply { background = shape(context.dpF(8f), blockColor) },
                    LayoutParams(context.dp(92), context.dp(14)).apply { topMargin = context.dp(9) },
                )
                addView(
                    View(context).apply { background = shape(context.dpF(5f), blockColor) },
                    LayoutParams(context.dp(120), context.dp(12)).apply { topMargin = context.dp(9) },
                )
            }
            addView(lines, LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
        }

        val tiles = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(context.dp(13), context.dp(11), context.dp(13), 0)
            repeat(4) { i ->
                addView(
                    View(context).apply { background = shape(context.dpF(10f), blockColor) },
                    LayoutParams(0, context.dp(52), 1f).apply {
                        if (i > 0) marginStart = context.dp(5)
                    },
                )
            }
        }

        val tags = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(context.dp(13), context.dp(9), context.dp(13), 0)
            addView(
                View(context).apply { background = shape(context.dpF(999f), blockColor) },
                LayoutParams(context.dp(58), context.dp(20)),
            )
            addView(
                View(context).apply { background = shape(context.dpF(999f), blockColor) },
                LayoutParams(context.dp(72), context.dp(20)).apply { marginStart = context.dp(6) },
            )
        }

        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(13), context.dp(12), context.dp(13), context.dp(12))
            addView(
                View(context).apply { background = shape(context.dpF(999f), blockColor) },
                LayoutParams(context.dp(24), context.dp(24)),
            )
            addView(
                View(context).apply { background = shape(context.dpF(5f), blockColor) },
                LayoutParams(context.dp(96), context.dp(12)).apply { marginStart = context.dp(8) },
            )
        }

        addView(stage, LayoutParams(-1, -2))
        addView(tiles, LayoutParams(-1, -2))
        addView(tags, LayoutParams(-1, -2))
        addView(footer, LayoutParams(-1, -2))
    }

    fun setTargetWidthPx(widthPx: Int) {
        if (widthPx <= 0 || targetWidthPx == widthPx) return
        targetWidthPx = widthPx
        val lp = layoutParams ?: RecyclerView.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (lp.width != widthPx) {
            lp.width = widthPx
            layoutParams = lp
        }
    }
}

/**
 * Single-line horizontal chip row that omits trailing chips that would overflow available width,
 * keeping tag rows crisp without awkward mid-word clipping on narrow cards or enlarged fonts.
 */
private class SingleLineChipRow(
    context: Context,
    private val gapPx: Int,
) : ViewGroup(context) {

    private var visibleCount = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val unboundedH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var usedWidth = 0
        var maxHeight = 0
        visibleCount = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val remaining = if (visibleCount == 0) availWidth else (availWidth - usedWidth - gapPx)
            if (visibleCount > 0 && remaining <= 0) break
            child.measure(
                MeasureSpec.makeMeasureSpec(remaining.coerceAtLeast(0), MeasureSpec.AT_MOST),
                unboundedH,
            )
            val needed = if (visibleCount == 0) child.measuredWidth else (usedWidth + gapPx + child.measuredWidth)
            if (visibleCount > 0 && needed > availWidth) break
            usedWidth = needed
            maxHeight = max(maxHeight, child.measuredHeight)
            visibleCount++
        }
        val totalW = paddingLeft + usedWidth + paddingRight
        val totalH = paddingTop + maxHeight + paddingBottom
        setMeasuredDimension(
            resolveSize(totalW, widthMeasureSpec),
            resolveSize(totalH, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val innerH = (b - t) - paddingTop - paddingBottom
        var cursor = if (rtl) (r - l) - paddingRight else paddingLeft
        var placed = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            if (placed < visibleCount) {
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val top = paddingTop + (innerH - ch) / 2
                if (rtl) {
                    val left = cursor - cw
                    child.layout(left, top, cursor, top + ch)
                    cursor = left - gapPx
                } else {
                    child.layout(cursor, top, cursor + cw, top + ch)
                    cursor += cw + gapPx
                }
                placed++
            } else {
                child.layout(0, 0, 0, 0)
            }
        }
    }

    override fun drawChild(canvas: android.graphics.Canvas, child: View, drawingTime: Long): Boolean {
        if (child.width <= 0 || child.height <= 0) return false
        return super.drawChild(canvas, child, drawingTime)
    }
}

/** Responsive 2-column pill row that cleanly stacks into 1 column on narrow screens or enlarged fonts. */
private class ArtlistQuickActionsLayout(context: Context) : ViewGroup(context) {
    private val gap = context.dp(10)
    private var twoColumns = true

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val innerW = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val visible = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        if (visible.isEmpty()) {
            setMeasuredDimension(resolveSize(paddingLeft + paddingRight, widthMeasureSpec), resolveSize(paddingTop + paddingBottom, heightMeasureSpec))
            return
        }
        twoColumns = visible.size == 2 && innerW >= context.dp(296) && resources.configuration.fontScale <= 1.3f
        val cellW = if (twoColumns) (innerW - gap) / 2 else innerW
        val unboundedH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        visible.forEach { child ->
            child.measure(MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY), unboundedH)
        }
        val contentH = if (twoColumns) {
            val tallest = visible.maxOf { it.measuredHeight }
            visible.forEach { child ->
                child.measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(tallest, MeasureSpec.EXACTLY),
                )
            }
            tallest
        } else {
            visible.sumOf { it.measuredHeight } + gap * (visible.size - 1)
        }
        setMeasuredDimension(width, resolveSize(paddingTop + contentH + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var pos = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            val x = if (twoColumns) {
                if (rtl) (r - l) - paddingRight - pos - cw else paddingLeft + pos
            } else {
                paddingLeft
            }
            val y = if (twoColumns) paddingTop else paddingTop + pos
            child.layout(x, y, x + cw, y + ch)
            pos += (if (twoColumns) cw else ch) + gap
        }
    }
}
