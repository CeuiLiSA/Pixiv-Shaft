package ceui.pixiv.ui.prime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import ceui.lisa.R
import ceui.lisa.transformer.CpuBlurTransformation
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.ui.artlist.ARTLIST_CONTENT_MAX_WIDTH_DP
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_CORNER_DP
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_OVERLAP_DP
import ceui.pixiv.ui.artlist.ArtlistDropdownTrigger
import ceui.pixiv.ui.artlist.ArtlistRatingSegmentedControl
import ceui.pixiv.ui.artlist.artlistHeroFallbackDrawable
import ceui.pixiv.ui.artlist.artlistHeroScrimDrawable
import ceui.pixiv.ui.artlist.artlistThemeAccentGradientColors
import ceui.pixiv.ui.artlist.extractCoverAccentColor
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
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
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.tabs.TabLayout

/**
 * Shared full-bleed atmospheric backdrop stage (mirrors [ceui.pixiv.ui.artlist.ArtlistHeroView]):
 * blurred artwork backdrop + extracted accent multi-stop scrim + clean responsive 720dp column
 * + exact `minimumHeight = toolbarHeightPx + ARTLIST_SHEET_OVERLAP_DP` so the overlapping 26dp
 * curved sheet pins flush against the collapsed floating top chrome.
 */
internal open class CorpusAtmosphericHeroBase(
    context: Context,
    protected val glide: RequestManager,
) : FrameLayout(context) {

    protected val palette: V3Palette = V3Palette.from(context)
    protected val overlapPx: Int = context.dp(ARTLIST_SHEET_OVERLAP_DP)
    private var appliedToolbarHeightPx = -1
    private var boundCoverUrl: String? = UNSET_KEY
    private var pendingBackdropTask: Runnable? = null

    private val heroBackdrop = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = artlistHeroFallbackDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val heroScrim = View(context).apply {
        background = artlistHeroScrimDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    protected val heroContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(
            context.dp(16),
            context.dp(60),
            context.dp(16),
            overlapPx + context.dp(18),
        )
    }

    init {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        addView(heroBackdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(heroScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            heroContent,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullWidth, context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (heroContent.layoutParams.width != capped) {
            heroContent.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun applyTopToolbarHeight(toolbarHeightPx: Int) {
        if (toolbarHeightPx <= 0 || toolbarHeightPx == appliedToolbarHeightPx) return
        appliedToolbarHeightPx = toolbarHeightPx
        minimumHeight = toolbarHeightPx + overlapPx
        heroContent.updatePadding(top = toolbarHeightPx + context.dp(6))
    }

    fun bindBackdropUrl(coverUrl: String?) {
        val normalized = coverUrl?.trim().takeIf { !it.isNullOrEmpty() }
        if (normalized == boundCoverUrl) return
        boundCoverUrl = normalized
        pendingBackdropTask?.let(heroBackdrop::removeCallbacks)
        pendingBackdropTask = null

        if (normalized == null) {
            glide.clear(heroBackdrop)
            heroBackdrop.setImageDrawable(null)
            heroBackdrop.background = artlistHeroFallbackDrawable(palette.primary)
            heroScrim.background = artlistHeroScrimDrawable(palette.primary)
            return
        }

        val url = GlideUtil.getUrl(normalized)
        glide.asBitmap()
            .load(url)
            .transform(CpuBlurTransformation(HERO_BLUR_RADIUS, HERO_BLUR_SAMPLING))
            .listener(object : RequestListener<Bitmap> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Bitmap>,
                    isFirstResource: Boolean,
                ): Boolean {
                    heroScrim.background = artlistHeroScrimDrawable(palette.primary)
                    return false
                }

                override fun onResourceReady(
                    resource: Bitmap,
                    model: Any,
                    target: Target<Bitmap>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    val accent = extractCoverAccentColor(resource, palette.primary)
                    val task = Runnable {
                        if (boundCoverUrl == normalized) {
                            heroScrim.background = artlistHeroScrimDrawable(accent)
                        }
                    }
                    pendingBackdropTask = task
                    heroBackdrop.post(task)
                    return false
                }
            })
            .into(heroBackdrop)
    }

    fun recycleBackdrop() {
        pendingBackdropTask?.let(heroBackdrop::removeCallbacks)
        pendingBackdropTask = null
        boundCoverUrl = UNSET_KEY
        glide.clear(heroBackdrop)
    }

    protected fun buildGlassPill(
        text: CharSequence,
        @DrawableRes iconRes: Int = 0,
        onClick: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(34)
        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        val fill = shape(context.dpF(999f), 0x2BFFFFFF, 0x3DFFFFFF, context.hairlinePx())
        background = if (onClick != null) {
            context.ripple(fill, shape(context.dpF(999f), Color.WHITE))
        } else {
            fill
        }
        if (iconRes != 0) {
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(0xF0FFFFFF.toInt())
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(context.dp(14), context.dp(14)).apply {
                    marginEnd = context.dp(5)
                },
            )
        }
        addView(
            context.label(text, 12f, 600, Color.WHITE).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                onClick()
            }
        }
    }

    companion object {
        private const val UNSET_KEY = "__unset__"
        private const val HERO_BLUR_RADIUS = 22
        private const val HERO_BLUR_SAMPLING = 4
    }
}

/**
 * Curved overlapping V3 sheet cap with Material [TabLayout] (mirrors `ArtlistStickyTabBarView`).
 * Smoothly flattens its 26dp top corners to 0dp as the atmospheric Hero collapses into the top chrome.
 */
internal class CorpusStickyTabBarView(
    context: Context,
    private val labels: List<CharSequence>,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private val maxCornerRadiusPx = context.dpF(ARTLIST_SHEET_CORNER_DP.toFloat())
    private var currentCornerRadiusPx = maxCornerRadiusPx

    private val sheetBackground = GradientDrawable().apply {
        setColor(context.color(R.color.v3_bg))
        cornerRadii = floatArrayOf(
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            0f,
            0f,
            0f,
            0f,
        )
    }

    private val labelViews: List<TextView> = labels.mapIndexed { idx, text ->
        context.label(
            text,
            15f,
            if (idx == 0) 700 else 500,
            context.color(if (idx == 0) R.color.v3_text_1 else R.color.v3_text_2),
        ).apply {
            gravity = Gravity.CENTER
            maxLines = 1
        }
    }

    val tabLayout: TabLayout = (
        LayoutInflater.from(context).inflate(
            R.layout.view_artlist_tab_layout,
            this,
            false,
        ) as TabLayout
        ).apply {
        val gradient = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            artlistThemeAccentGradientColors(palette, context.color(R.color.v3_bg)),
        ).apply {
            cornerRadius = context.dpF(99f)
            setSize(-1, context.dp(3))
        }
        setSelectedTabIndicator(InsetDrawable(gradient, context.dp(4), 0, context.dp(4), 0))
        setSelectedTabIndicatorColor(Color.TRANSPARENT)
        tabRippleColor = ColorStateList.valueOf(palette.alpha20)
    }

    private val tabRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(6), context.dp(6), context.dp(12), 0)
        addView(tabLayout, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(48)))
    }

    private val divider = View(context).apply {
        setBackgroundColor(palette.cardHairline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = VERTICAL
        background = sheetBackground
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        addView(
            tabRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )
        addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, context.hairlinePx()))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullWidth, context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (tabRow.layoutParams.width != capped) {
            tabRow.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun configureTab(tab: TabLayout.Tab, position: Int) {
        val tv = labelViews.getOrNull(position) ?: return
        (tv.parent as? ViewGroup)?.removeView(tv)
        tab.customView = tv
        tab.contentDescription = labels.getOrNull(position)
        tab.view.minimumWidth = 0
        tab.view.setPaddingRelative(context.dp(14), 0, context.dp(14), 0)
    }

    fun setActiveTab(activePosition: Int) {
        labelViews.forEachIndexed { idx, tv ->
            val active = idx == activePosition
            tv.typeface = context.v3Font(if (active) 700 else 500)
            tv.setTextColor(context.color(if (active) R.color.v3_text_1 else R.color.v3_text_2))
        }
    }

    fun updateCollapseFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val targetRadius = maxCornerRadiusPx * (1f - clamped)
        if (kotlin.math.abs(targetRadius - currentCornerRadiusPx) < 0.25f) return
        currentCornerRadiusPx = targetRadius
        sheetBackground.cornerRadii = floatArrayOf(
            targetRadius,
            targetRadius,
            targetRadius,
            targetRadius,
            0f,
            0f,
            0f,
            0f,
        )
    }
}

/**
 * Curved overlapping sheet cap for single-stream pages (`CorpusTagDetailFragment`, `CorpusArtistWorksFragment`)
 * that hosts [CorpusFilterToolbarView] cleanly right under the Hero.
 */
internal class CorpusCurvedSheetHeaderView(
    context: Context,
) : LinearLayout(context) {

    private val maxCornerRadiusPx = context.dpF(ARTLIST_SHEET_CORNER_DP.toFloat())
    private var currentCornerRadiusPx = maxCornerRadiusPx

    private val sheetBackground = GradientDrawable().apply {
        setColor(context.color(R.color.v3_bg))
        cornerRadii = floatArrayOf(
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            0f,
            0f,
            0f,
            0f,
        )
    }

    init {
        orientation = VERTICAL
        background = sheetBackground
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    fun updateCollapseFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val targetRadius = maxCornerRadiusPx * (1f - clamped)
        if (kotlin.math.abs(targetRadius - currentCornerRadiusPx) < 0.25f) return
        currentCornerRadiusPx = targetRadius
        sheetBackground.cornerRadii = floatArrayOf(
            targetRadius,
            targetRadius,
            targetRadius,
            targetRadius,
            0f,
            0f,
            0f,
            0f,
        )
    }
}

/**
 * Split V3 control bar for `/v1/corpus/works` screens:
 * - Left: quiet sliding segmented control (`插画 | 小说`)
 * - Right: anchored Liquid Glass dropdown triggers (`排序` + `筛选: 最低收藏门槛 / 排除 AI`)
 * - Optional compact active-filter summary strip when non-default filters are active.
 */
internal class CorpusFilterToolbarView(
    context: Context,
    private val allowShelfSort: Boolean = false,
    private val onSelectKind: (CorpusWorkKind) -> Unit,
    private val onSelectSort: (CorpusWorkSort) -> Unit,
    private val onSelectMinBookmarks: (Int) -> Unit,
    private val onToggleExcludeAi: (Boolean) -> Unit,
    private val onResetFilters: () -> Unit,
    private val readExcludeAi: (() -> Boolean)? = null,
    private val onRemoveMinBookmarksChip: (() -> Unit)? = null,
    private val onRemoveExcludeAiChip: (() -> Unit)? = null,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private var activeMenu: WitLiquidGlassMenu? = null
    private var currentQuery: CorpusWorksQuery = CorpusWorksQuery()

    private val kindControl = ArtlistRatingSegmentedControl(
        context = context,
        options = listOf(
            ArtlistRatingSegmentedControl.Option(
                CorpusWorkKind.ILLUST.apiValue,
                context.getString(R.string.corpus_kind_illust),
            ),
            ArtlistRatingSegmentedControl.Option(
                CorpusWorkKind.NOVEL.apiValue,
                context.getString(R.string.corpus_kind_novel),
            ),
        ),
        onSelect = { key -> onSelectKind(CorpusWorkKind.fromApi(key)) },
    )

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

    private val activeSummaryChips = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val activeScroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(activeSummaryChips, LayoutParams(-2, -2))
    }

    private val resetBtn = context.label(
        context.getString(R.string.corpus_filter_reset),
        12f,
        600,
        palette.textAccent,
    ).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(36)
        setPadding(context.dp(10), context.dp(4), context.dp(4), context.dp(4))
        background = context.ripple(null, shape(context.dpF(10f), Color.WHITE))
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        setOnClickListener { v ->
            WitHaptics.tick(v)
            onResetFilters()
        }
    }

    private val mainRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), context.dp(8), context.dp(12), context.dp(6))
        addView(kindControl, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(View(context), LayoutParams(context.dp(8), 1, 1f))
        addView(sortTrigger, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(
            filterTrigger,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(4)
            },
        )
    }

    private val mainRowScroller = HorizontalScrollView(context).apply {
        isFillViewport = true
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(mainRow, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private val bottomDivider = View(context).apply {
        setBackgroundColor(palette.cardHairline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        addView(
            mainRowScroller,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )
        activeStrip.addView(activeScroller, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        activeStrip.addView(resetBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(
            activeStrip,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )
        addView(bottomDivider, LayoutParams(LayoutParams.MATCH_PARENT, context.hairlinePx()))
        bind(currentQuery, animate = false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullWidth, context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (mainRowScroller.layoutParams.width != capped) {
            mainRowScroller.layoutParams.width = capped
        }
        if (activeStrip.layoutParams.width != capped) {
            activeStrip.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun dismissMenus() {
        activeMenu?.dismiss()
        activeMenu = null
    }

    fun bind(query: CorpusWorksQuery, animate: Boolean = true) {
        currentQuery = query
        kindControl.selectKey(query.kind.apiValue, animate = animate)

        val effectiveSort = query.effectiveSort
        val defaultSort = CorpusWorkSort.defaultFor(query.selector)
        val sortLabel = when (effectiveSort) {
            CorpusWorkSort.ROAM -> context.getString(R.string.corpus_sort_short_roam)
            CorpusWorkSort.POPULAR -> context.getString(R.string.corpus_sort_short_popular)
            CorpusWorkSort.NEW -> context.getString(R.string.corpus_sort_short_new)
            CorpusWorkSort.SHELF -> context.getString(R.string.corpus_sort_short_shelf)
        }
        sortTrigger.render(
            label = sortLabel,
            tone = if (effectiveSort == defaultSort) {
                ArtlistDropdownTrigger.Tone.NEUTRAL
            } else {
                ArtlistDropdownTrigger.Tone.ACCENT
            },
            leadingIconRes = R.drawable.ic_v3_sort_24,
        )

        val activeCount = (if (query.minBookmarks > 0) 1 else 0) + (if (query.excludeAi) 1 else 0)
        val filterLabel = when {
            activeCount == 0 -> context.getString(R.string.corpus_filter_title)
            query.minBookmarks > 0 && !query.excludeAi ->
                "${FirstPartyApiSupport.formatCompactBookmark(query.minBookmarks.toDouble())}+"
            activeCount == 1 && query.excludeAi -> context.getString(R.string.corpus_search_ai_exclude)
            else -> context.getString(R.string.corpus_search_more_filters_count, activeCount)
        }
        filterTrigger.render(
            label = filterLabel,
            tone = if (activeCount > 0) {
                ArtlistDropdownTrigger.Tone.ACCENT
            } else {
                ArtlistDropdownTrigger.Tone.NEUTRAL
            },
        )

        activeSummaryChips.removeAllViews()
        if (query.minBookmarks > 0) {
            val text = context.getString(
                R.string.corpus_filter_bookmarks_threshold,
                FirstPartyApiSupport.formatCompactBookmark(query.minBookmarks.toDouble()),
            )
            activeSummaryChips.addView(
                buildRemovableChip(text) {
                    onRemoveMinBookmarksChip?.invoke() ?: onSelectMinBookmarks(0)
                },
            )
        }
        if (query.excludeAi) {
            activeSummaryChips.addView(
                buildRemovableChip(context.getString(R.string.corpus_filter_exclude_ai)) {
                    onRemoveExcludeAiChip?.invoke() ?: onToggleExcludeAi(false)
                }.apply {
                    if (activeSummaryChips.isNotEmpty()) {
                        (layoutParams as? MarginLayoutParams)?.marginStart = context.dp(6)
                    }
                },
            )
        }
        activeStrip.isVisible = activeSummaryChips.isNotEmpty()
        activeMenu?.refreshToggles()
    }

    private fun buildRemovableChip(labelText: CharSequence, onRemove: () -> Unit): LinearLayout =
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
            addView(
                context.label(labelText, 11.5f, 600, palette.textAccent).apply {
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                },
                LayoutParams(-2, -2),
            )
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(context.dp(13), context.dp(13)).apply {
                    marginStart = context.dp(4)
                },
            )
            layoutParams = LayoutParams(-2, -2).apply { marginEnd = context.dp(6) }
        }

    private fun openSortMenu() {
        dismissMenus()
        val current = currentQuery.effectiveSort
        var openedMenu: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(sortTrigger.anchorSurface) {
            borderless = true
            startPlatterColor = sortTrigger.platterColor
            palette = V3Palette.from(context)
            onDismiss = {
                sortTrigger.setExpanded(false)
                if (activeMenu === openedMenu) activeMenu = null
            }
            if (currentQuery.selector is CorpusSelector.All) {
                item(
                    label = context.getString(R.string.corpus_sort_roam),
                    checked = current == CorpusWorkSort.ROAM,
                ) { onSelectSort(CorpusWorkSort.ROAM) }
            }
            item(
                label = context.getString(R.string.corpus_sort_popular),
                checked = current == CorpusWorkSort.POPULAR,
            ) { onSelectSort(CorpusWorkSort.POPULAR) }
            item(
                label = context.getString(R.string.corpus_sort_new),
                checked = current == CorpusWorkSort.NEW,
            ) { onSelectSort(CorpusWorkSort.NEW) }
            if (allowShelfSort && currentQuery.selector is CorpusSelector.Keyword) {
                item(
                    label = context.getString(R.string.corpus_sort_shelf),
                    checked = current == CorpusWorkSort.SHELF,
                ) { onSelectSort(CorpusWorkSort.SHELF) }
            }
        }
        openedMenu = menu
        activeMenu = menu
        sortTrigger.setExpanded(menu != null)
    }

    private fun openFilterMenu() {
        dismissMenus()
        val currentMin = currentQuery.minBookmarks
        var openedMenu: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(filterTrigger.anchorSurface) {
            borderless = true
            startPlatterColor = filterTrigger.platterColor
            palette = V3Palette.from(context)
            onDismiss = {
                filterTrigger.setExpanded(false)
                if (activeMenu === openedMenu) activeMenu = null
            }
            switchItem(
                label = context.getString(R.string.corpus_filter_exclude_ai),
                isChecked = { readExcludeAi?.invoke() ?: currentQuery.excludeAi },
                onToggle = { enabled -> onToggleExcludeAi(enabled) },
            )
            divider()
            FirstPartyApiSupport.BOOKMARK_THRESHOLDS.forEach { threshold ->
                val text = if (threshold == 0) {
                    context.getString(R.string.corpus_filter_bookmarks_any)
                } else {
                    context.getString(
                        R.string.corpus_filter_bookmarks_threshold,
                        FirstPartyApiSupport.formatCompactBookmark(threshold.toDouble()),
                    )
                }
                item(label = text, checked = currentMin == threshold) {
                    onSelectMinBookmarks(threshold)
                }
            }
        }
        openedMenu = menu
        activeMenu = menu
        filterTrigger.setExpanded(menu != null)
    }
}

/** Shared helper for adapting floating top chrome colors between dark Hero backdrop and `v3_bg`. */
internal fun styleFloatingChromeButton(
    context: Context,
    palette: V3Palette,
    pillBgView: View,
    iconView: ImageView,
    overHero: Boolean,
) {
    val radius = context.dpF(999f)
    if (overHero) {
        pillBgView.background = shape(radius, 0x42000000, 0x33FFFFFF, context.hairlinePx())
        iconView.imageTintList = ColorStateList.valueOf(Color.WHITE)
    } else {
        val fill = ColorUtils.compositeColors(palette.alpha08, context.color(R.color.v3_bg))
        pillBgView.background = shape(radius, fill, palette.cardHairline, context.hairlinePx())
        iconView.imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_1))
    }
}

/** Shared V3 Editorial Lock Card used when an entire stream requires MAX / PRO access. */
internal fun buildEditorialGateCard(
    context: Context,
    @DrawableRes iconRes: Int,
    title: CharSequence,
    subtitle: CharSequence,
    ctaText: CharSequence,
    onCtaClick: () -> Unit,
): LinearLayout {
    val palette = V3Palette.from(context)
    return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(24), context.dp(28), context.dp(24), context.dp(24))
        background = shape(
            context.dpF(22f),
            palette.cardFill,
            palette.cardHairline,
            context.hairlinePx(),
        )

        val r = context.dpF(17f)
        val cut = context.dpF(7f)
        val iconTile = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(r, r, r, r, r, r, cut, cut)
                setColor(palette.alpha20)
            }
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(context.dp(26), context.dp(26), Gravity.CENTER),
            )
        }
        addView(iconTile, LinearLayout.LayoutParams(context.dp(56), context.dp(56)))

        addView(
            context.label(title, 18f, 700, context.color(R.color.v3_text_1)).apply {
                gravity = Gravity.CENTER
                if (Build.VERSION.SDK_INT >= 29) {
                    breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
                }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(16)
            },
        )
        addView(
            context.label(subtitle, 13.5f, 400, context.color(R.color.v3_text_2)).apply {
                gravity = Gravity.CENTER
                lineHeightRatio(1.45f)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(8)
            },
        )

        val cta = context.label(ctaText, 14.5f, 700, palette.onPrimary).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(48)
            setPadding(context.dp(26), context.dp(12), context.dp(26), context.dp(12))
            background = context.ripple(
                palette.pillPrimary(context.dpF(999f)),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.96f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                onCtaClick()
            }
        }
        addView(
            cta,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(20)
            },
        )
    }
}
