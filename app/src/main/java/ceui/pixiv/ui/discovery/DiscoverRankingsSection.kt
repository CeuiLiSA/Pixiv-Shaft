package ceui.pixiv.ui.discovery

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnLayout
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.IllustAIType
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.MutedUserStore
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import kotlin.math.roundToInt

/**
 * Modernized Shaft rankings hub hosted inside the Home Discovery tab ([ceui.lisa.fragments.FragmentCenter]).
 *
 * Replaces the legacy 20-chip Flexbox wall with a 4-tier V3 hierarchy:
 * 1. Live Hero showcase card ("Current Hot") backed by the live discovery stream + starry fallback
 * 2. 4-column quick-access tiles for the highest-frequency core charts
 * 3. Typographic underline category tabs (Featured / Works / Artists / Tags / Time)
 * 4. Editorial ranking cards with real SFW `square_medium` covers + curated vector badge fallback
 */
class DiscoverRankingsSection @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    private val routeAvailability: (TemplateRoute) -> Boolean = DiscoverRankPolicy::isAvailable,
    private val heroArtworkFilter: (Illust) -> Boolean = ::isSafeHeroArtwork,
    private val rankCoverFilter: (TemplateRoute, RankCoverCandidate) -> Boolean = ::isSafeRankCoverCandidate,
) : LinearLayout(context, attrs) {

    fun interface OnRankClickListener {
        fun onRankClick(route: TemplateRoute)
    }

    private val colors = DiscoverRankingsColors(context)
    private var clickListener: OnRankClickListener? = null
    private var glide: RequestManager? = null
    private val heroSources = linkedMapOf<String, List<Illust>>()
    private var displayedHeroIllustId: Long = 0L
    private val rankCoverSources = linkedMapOf<String, Map<TemplateRoute, List<RankCoverCandidate>>>()
    private val manualRankCovers = linkedMapOf<TemplateRoute, String>()
    private var resolvedRankCovers: Map<TemplateRoute, String> = emptyMap()

    private val quickEntries: List<QuickRankEntry> = DiscoverRankingsCatalog.quickEntries(routeAvailability)
    private val categoryTabs: List<DiscoverRankCategoryTab> = DiscoverRankingsCatalog.categoryTabs(routeAvailability)
    private var activeCategory: DiscoverRankCategory? = categoryTabs.firstOrNull()?.category

    private val heroCard = DiscoverRankingHeroCard(context, colors).apply {
        id = R.id.discover_rank_hero
        setOnClickListener { v ->
            WitHaptics.tick(v)
            dispatchClick(DiscoverRankingsCatalog.heroRoute)
        }
    }

    private val quickGrid = QuickRankGrid(context).apply {
        id = R.id.discover_rank_quick_grid
    }

    private val categoryTabBar: RankingCategoryTabBar? = if (categoryTabs.isNotEmpty()) {
        RankingCategoryTabBar(
            context = context,
            colors = colors,
            labels = categoryTabs.map { context.getString(it.category.labelRes) },
            onSelect = { index ->
                categoryTabs.getOrNull(index)?.let { selectCategory(it.category, animateContent = true) }
            },
        ).apply {
            id = R.id.discover_rank_tab_bar
        }
    } else {
        null
    }

    private val cardGrid = RankingCardGridLayout(context).apply {
        id = R.id.discover_rank_card_grid
    }

    private val cardsByRoute = linkedMapOf<TemplateRoute, RankingItemCard>()

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(0, context.dp(24), 0, 0)

        // ── Section Heading (aligned with DiscoverArtlistSection) ──
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(20), 0, context.dp(20), context.dp(14))
            addView(
                View(context).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(colors.accentBarStart, colors.accentBarEnd),
                    ).apply {
                        cornerRadius = context.dpF(99f)
                    }
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(context.dp(4), context.dp(18)).apply { marginEnd = context.dp(9) },
            )
            addView(
                context.label(
                    context.getString(R.string.shaft_rankings),
                    19f,
                    700,
                    colors.pageInk,
                ).apply {
                    lineHeightRatio(1.35f)
                    ViewCompat.setAccessibilityHeading(this, true)
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ── L1: Live Hero Card ──
        if (routeAvailability(DiscoverRankingsCatalog.heroRoute)) {
            addView(
                heroCard,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(20)
                    marginEnd = context.dp(20)
                },
            )
        }

        // ── L2: 4-Column Quick-Access Core Charts ──
        if (quickEntries.isNotEmpty()) {
            quickEntries.forEach { entry ->
                val tile = QuickRankTile(context, colors, entry).apply {
                    setOnClickListener { v ->
                        WitHaptics.tick(v)
                        dispatchClick(entry.route)
                    }
                }
                quickGrid.addView(tile)
            }
            addView(
                quickGrid,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(20)
                    marginEnd = context.dp(20)
                    topMargin = context.dp(16)
                },
            )
        }

        // ── L3: Typographic Underline Category Tabs ──
        categoryTabBar?.let { tabBar ->
            addView(
                tabBar,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(14)
                },
            )
        }

        // ── L4: Curated Ranking Cards ──
        addView(
            cardGrid,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(20)
                marginEnd = context.dp(20)
                topMargin = context.dp(10)
            },
        )

        activeCategory?.let { initial ->
            categoryTabBar?.select(0, animate = false)
            renderCategoryCards(initial, animateContent = false)
        }
    }

    fun setOnRankClickListener(listener: OnRankClickListener?) {
        clickListener = listener
    }

    fun attachGlide(requestManager: RequestManager) {
        glide = requestManager
        if (heroSources.isNotEmpty()) {
            applyHeroArtwork()
        }
        applyRankCoversToVisibleCards()
    }

    @JvmOverloads
    fun bindHeroArtworks(artworks: List<Illust>?, sourceKey: String = "default") {
        if (artworks.isNullOrEmpty()) {
            heroSources.remove(sourceKey)
        } else {
            heroSources[sourceKey] = artworks
        }
        applyHeroArtwork()
    }

    fun refreshHeroArtwork() {
        if (heroSources.isEmpty()) return
        applyHeroArtwork()
    }

    @JvmOverloads
    fun bindRankCoverCandidates(
        covers: Map<TemplateRoute, List<RankCoverCandidate>>?,
        sourceKey: String = "default",
    ) {
        if (covers.isNullOrEmpty()) {
            rankCoverSources.remove(sourceKey)
        } else {
            rankCoverSources[sourceKey] = covers
        }
        applyRankCovers()
    }

    fun refreshRankCovers() {
        if (rankCoverSources.isEmpty() && manualRankCovers.isEmpty()) return
        applyRankCovers()
    }

    fun clearOnDestroyView() {
        heroCard.clearArtwork(glide)
        cardsByRoute.values.forEach { it.clearCover(glide) }
        categoryTabBar?.cancelAnimation()
        cardGrid.animate().cancel()
        glide = null
        clickListener = null
        displayedHeroIllustId = 0L
    }

    /** Direct per-route cover override; persists across category tab switches and late [attachGlide]. */
    fun bindRankCover(route: TemplateRoute, url: String?) {
        if (url.isNullOrBlank()) {
            manualRankCovers.remove(route)
        } else {
            manualRankCovers[route] = url.trim()
        }
        applyRankCovers()
    }

    @VisibleForTesting
    internal fun selectCategory(category: DiscoverRankCategory, animateContent: Boolean = false) {
        val tabIndex = categoryTabs.indexOfFirst { it.category == category }
        if (tabIndex < 0) return
        val changed = activeCategory != category
        activeCategory = category
        categoryTabBar?.select(tabIndex, animate = animateContent && changed)
        if (changed) {
            renderCategoryCards(category, animateContent = animateContent)
        }
    }

    @VisibleForTesting
    internal fun currentCategory(): DiscoverRankCategory? = activeCategory

    @VisibleForTesting
    internal fun availableCategories(): List<DiscoverRankCategory> = categoryTabs.map { it.category }

    @VisibleForTesting
    internal fun visibleCardRoutes(): List<TemplateRoute> =
        (0 until cardGrid.childCount)
            .mapNotNull { cardGrid.getChildAt(it) as? RankingItemCard }
            .filter { it.visibility == VISIBLE }
            .map { it.entry.route }

    @VisibleForTesting
    internal fun quickTileRoutes(): List<TemplateRoute> =
        (0 until quickGrid.childCount)
            .mapNotNull { quickGrid.getChildAt(it) as? QuickRankTile }
            .filter { it.visibility == VISIBLE }
            .map { it.entry.route }

    @VisibleForTesting
    internal fun resolvedRankCoverUrl(route: TemplateRoute): String? = resolvedRankCovers[route]

    @VisibleForTesting
    internal fun visibleCardCoverUrl(route: TemplateRoute): String? = cardsByRoute[route]?.boundCoverUrl

    private fun renderCategoryCards(category: DiscoverRankCategory, animateContent: Boolean) {
        val tab = categoryTabs.firstOrNull { it.category == category } ?: return
        cardsByRoute.values.forEach { it.clearCover(glide) }
        cardGrid.removeAllViews()
        cardsByRoute.clear()
        tab.items.forEach { entry ->
            val card = RankingItemCard(context, colors, entry).apply {
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    dispatchClick(entry.route)
                }
            }
            cardsByRoute[entry.route] = card
            cardGrid.addView(card)
        }
        applyRankCoversToVisibleCards()
        cardGrid.animate().cancel()
        if (animateContent && motionEnabled()) {
            cardGrid.alpha = 0.25f
            cardGrid.animate()
                .alpha(1f)
                .setDuration(150L)
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        } else {
            cardGrid.alpha = 1f
        }
    }

    private fun applyRankCovers() {
        val merged = linkedMapOf<TemplateRoute, List<RankCoverCandidate>>()
        rankCoverSources.values.forEach { source ->
            source.forEach { (route, candidates) ->
                if (candidates.isNotEmpty()) {
                    merged[route] = candidates
                }
            }
        }
        val next = LinkedHashMap<TemplateRoute, String>(
            DiscoverRankingsCatalog.resolveRankCovers(merged, rankCoverFilter),
        )
        manualRankCovers.forEach { (route, url) ->
            if (DiscoverRankingsCatalog.isValidSquareCoverUrl(url)) {
                next[route] = url
            }
        }
        resolvedRankCovers = next
        applyRankCoversToVisibleCards()
    }

    private fun applyRankCoversToVisibleCards() {
        val rm = glide ?: return
        cardsByRoute.forEach { (route, card) ->
            card.bindCoverUrl(resolvedRankCovers[route], rm)
        }
    }

    private fun applyHeroArtwork() {
        val merged = heroSources.values.flatten()
        val picked = DiscoverRankingsCatalog.pickHeroArtwork(merged, heroArtworkFilter)
        if (picked == null) {
            if (displayedHeroIllustId != 0L) {
                displayedHeroIllustId = 0L
                heroCard.clearArtwork(glide)
            }
            return
        }
        if (picked.id == displayedHeroIllustId && !heroCard.artworkLoadFailed) return
        val rm = glide ?: return
        displayedHeroIllustId = picked.id
        heroCard.bindArtwork(picked, rm)
    }

    private fun dispatchClick(route: TemplateRoute) {
        clickListener?.onRankClick(route)
    }
}

/** In-memory safety guard for the Discovery Hero backdrop: zero DB I/O on UI thread. */
private fun isSafeHeroArtwork(illust: Illust): Boolean {
    val mutedWork = runCatching { IllustMuteStore.isMuted(illust.id) }.getOrDefault(false)
    if (mutedWork) return false
    val authorId = illust.user?.id ?: 0L
    val mutedUser = authorId > 0L && runCatching { MutedUserStore.isMuted(authorId) }.getOrDefault(false)
    if (mutedUser) return false
    val aiBlocked = runCatching {
        IllustNovelFilter.shouldHideAi(illust) || IllustNovelFilter.shouldBlurAi(illust)
    }.getOrDefault(false)
    return !aiBlocked
}

/**
 * In-memory safety guard for Discover ranking `square_medium` thumbnails: zero DB I/O on UI thread.
 * Respects muted works/authors and the user's AI hide/blur preference (exempting [TemplateRoute.AI_RANK]).
 */
private fun isSafeRankCoverCandidate(route: TemplateRoute, candidate: RankCoverCandidate): Boolean {
    if (candidate.id > 0L && runCatching { IllustMuteStore.isMuted(candidate.id) }.getOrDefault(false)) {
        return false
    }
    if (candidate.userId > 0L && runCatching { MutedUserStore.isMuted(candidate.userId) }.getOrDefault(false)) {
        return false
    }
    if (route != TemplateRoute.AI_RANK && candidate.aiType == IllustAIType.CreatedByAI) {
        val hideAi = runCatching { Shaft.sSettings?.isDeleteAIIllust == true }.getOrDefault(false)
        if (hideAi) return false
    }
    return true
}

/** Color tokens derived from host [V3Palette] with strict >= 4.5:1 readability checks. */
internal class DiscoverRankingsColors(context: Context) {
    val palette: V3Palette = V3Palette.from(context)
    val pageBg: Int = context.color(R.color.v3_bg)
    val pageInk: Int = readable(context.color(R.color.v3_text_1), pageBg)
    val pageSecondary: Int = readable(context.color(R.color.v3_text_2), pageBg)
    val cardFill: Int = palette.cardFill
    val cardHairline: Int = palette.cardHairline
    val cardInk: Int = readable(context.color(R.color.v3_text_1), cardFill)
    val cardSecondary: Int = readable(context.color(R.color.v3_text_2), cardFill)
    val tabActiveInk: Int = readable(palette.textAccent, pageBg)
    val accentBarStart: Int = tabActiveInk
    val accentBarEnd: Int = readable(shiftHue(tabActiveInk, 34f), pageBg)
    val heroStageDark: Int = darkStageTint(palette.primary, satScale = 0.52f, lum = 0.08f, hueDelta = -6f)
    val heroLiveAccent: Int = readable(0xFF7CF4EA.toInt(), heroStageDark, minRatio = 7.0)
    val heroTitleColor: Int = Color.WHITE
    val heroSubtitleColor: Int = readable(Color.argb(224, 255, 255, 255), heroStageDark, minRatio = 7.0)

    data class QuickTilePalette(
        @get:ColorInt val fill: Int,
        @get:ColorInt val stroke: Int,
        @get:ColorInt val iconTint: Int,
    )

    fun quickTilePalette(tone: QuickTileTone): QuickTilePalette {
        val isDark = palette.isDark
        val (fill, rawIcon) = when (tone) {
            QuickTileTone.ROSE -> if (isDark) {
                0xFF391F29.toInt() to 0xFFFF7AA8.toInt()
            } else {
                0xFFFDE8F0.toInt() to 0xFFC22D65.toInt()
            }

            QuickTileTone.BLUE -> if (isDark) {
                0xFF1A2C40.toInt() to 0xFF69BAFF.toInt()
            } else {
                0xFFE6F2FF.toInt() to 0xFF1766B8.toInt()
            }

            QuickTileTone.VIOLET -> if (isDark) {
                0xFF2B2042.toInt() to 0xFFB89CFF.toInt()
            } else {
                0xFFEFE8FF.toInt() to 0xFF6340C2.toInt()
            }

            QuickTileTone.EMERALD -> if (isDark) {
                0xFF18352A.toInt() to 0xFF5AE2B0.toInt()
            } else {
                0xFFE5F7EF.toInt() to 0xFF127850.toInt()
            }
        }
        val icon = readable(rawIcon, fill, minRatio = 4.5)
        val stroke = V3Palette.withAlpha(icon, if (isDark) 0.24f else 0.20f)
        return QuickTilePalette(fill = fill, stroke = stroke, iconTint = icon)
    }

    companion object {
        @ColorInt
        fun shiftHue(@ColorInt color: Int, degrees: Float): Int {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(color, hsl)
            hsl[0] = ((hsl[0] + degrees) % 360f + 360f) % 360f
            return ColorUtils.HSLToColor(hsl)
        }

        @ColorInt
        fun readable(
            @ColorInt foreground: Int,
            @ColorInt background: Int,
            minRatio: Double = 4.5,
        ): Int {
            val opaqueBg = ColorUtils.setAlphaComponent(background, 255)
            val opaqueFg = ColorUtils.compositeColors(foreground, opaqueBg)
            if (ColorUtils.calculateContrast(opaqueFg, opaqueBg) >= minRatio) return opaqueFg
            val target = if (ColorUtils.calculateContrast(Color.WHITE, opaqueBg) >
                ColorUtils.calculateContrast(Color.BLACK, opaqueBg)
            ) {
                Color.WHITE
            } else {
                Color.BLACK
            }
            for (step in 1..100) {
                val candidate = ColorUtils.blendARGB(opaqueFg, target, step / 100f)
                if (ColorUtils.calculateContrast(candidate, opaqueBg) >= minRatio) return candidate
            }
            return target
        }
    }
}

/**
 * L1 Hero Card ("Current Hot") with live artwork backdrop, directional scrim, LIVE wave badge,
 * inline trailing arrow, and accessible single-action semantics.
 */
internal class DiscoverRankingHeroCard(
    context: Context,
    private val colors: DiscoverRankingsColors,
) : FrameLayout(context) {

    private val radiusPx = context.dpF(26f)
    private val backdrop = HeroAmbientBackdropView(context, colors.palette.primary)
    private val artworkView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val scrim = HeroScrimView(context, colors.palette.primary)
    private val borderOverlay = View(context).apply {
        val isDark = colors.palette.isDark
        background = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(Color.TRANSPARENT)
            setStroke(
                context.hairlinePx(),
                if (isDark) Color.argb(38, 255, 255, 255) else Color.argb(26, 0, 0, 0),
            )
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val titleText = context.getString(R.string.daily_recommendations)
    private val subtitleText = context.getString(R.string.discover_rank_desc_daily)

    private val titleView = context.label(buildTitleWithArrow(context, titleText), 23f, 700, colors.heroTitleColor).apply {
        lineHeightRatio(1.28f)
    }

    private val subtitleView = context.label(subtitleText, 13f, 400, colors.heroSubtitleColor).apply {
        lineHeightRatio(1.48f)
    }

    var hasLoadedArtwork: Boolean = false
        private set

    var artworkLoadFailed: Boolean = false
        private set

    @VisibleForTesting
    internal var bindRequestCount: Int = 0
        private set

    init {
        minimumHeight = context.dp(146)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        foreground = RippleDrawable(
            ColorStateList.valueOf(Color.argb(46, 255, 255, 255)),
            null,
            shape(radiusPx, Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.97f)
        contentDescription = listOf(titleText, subtitleText).joinToString("，")
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        addView(backdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(artworkView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(20), context.dp(20), context.dp(20), context.dp(20))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

            val badgeRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.baseline_auto_awesome_24)
                        imageTintList = ColorStateList.valueOf(colors.heroLiveAccent)
                    },
                    LinearLayout.LayoutParams(context.dp(14), context.dp(14)),
                )
                addView(
                    context.label(
                        context.getString(R.string.discover_rank_hero_daily_badge),
                        11f,
                        800,
                        colors.heroLiveAccent,
                    ).apply {
                        letterSpacing = 0.14f
                    },
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dp(6)
                    },
                )
            }
            addView(badgeRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(
                titleView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(10)
                },
            )
            addView(
                subtitleView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(6)
                },
            )
        }
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        addView(borderOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun bindArtwork(illust: Illust, requestManager: RequestManager) {
        val glideUrl = GlideUtil.getLargeImage(illust) ?: GlideUtil.getMediumImg(illust)
        if (glideUrl == null) {
            clearArtwork(requestManager)
            return
        }
        hasLoadedArtwork = false
        artworkLoadFailed = false
        bindRequestCount++
        artworkView.animate().cancel()
        requestManager
            .load(glideUrl)
            .listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable>,
                    isFirstResource: Boolean,
                ): Boolean {
                    hasLoadedArtwork = false
                    artworkLoadFailed = true
                    artworkView.alpha = 0f
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    hasLoadedArtwork = true
                    artworkLoadFailed = false
                    if (dataSource == DataSource.MEMORY_CACHE || !motionEnabled()) {
                        artworkView.alpha = 1f
                    } else {
                        artworkView.alpha = 0f
                        artworkView.animate().alpha(1f).setDuration(240L).start()
                    }
                    return false
                }
            })
            .into(artworkView)
    }

    fun clearArtwork(requestManager: RequestManager?) {
        hasLoadedArtwork = false
        artworkLoadFailed = false
        bindRequestCount++
        artworkView.animate().cancel()
        if (requestManager != null) {
            requestManager.clear(artworkView)
        } else {
            artworkView.setImageDrawable(null)
        }
        artworkView.alpha = 0f
    }

    private fun buildTitleWithArrow(context: Context, title: CharSequence): CharSequence {
        val arrow = ContextCompat.getDrawable(context, R.drawable.baseline_arrow_forward_24)
            ?.mutate()
            ?.apply { setTint(colors.heroTitleColor) }
            ?: return title
        val size = context.dp(20)
        arrow.setBounds(0, 0, size, size)
        return SpannableStringBuilder(title).apply {
            append('\u00A0')
            val start = length
            append(" ")
            setSpan(TrailingIconSpan(arrow, context.dp(4)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

private class TrailingIconSpan(
    private val drawable: Drawable,
    private val startGapPx: Int,
) : ReplacementSpan() {
    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int = startGapPx + drawable.bounds.width()

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val hostFm = paint.fontMetrics
        val centerY = y + (hostFm.ascent + hostFm.descent) / 2f
        val drawTop = (centerY - drawable.bounds.height() / 2f).roundToInt()
        canvas.save()
        canvas.translate(x + startGapPx, drawTop.toFloat())
        drawable.draw(canvas)
        canvas.restore()
    }
}

/**
 * L2 4-column quick-access grid; gracefully wraps to 2x2 on very narrow / 200%-font layouts
 * so every localized label remains legible without squeezing or clipping.
 */
internal class QuickRankGrid(context: Context) : ViewGroup(context) {
    private val colGap = context.dp(10)
    private val rowGap = context.dp(10)
    private var columns = 4
    private val rowHeights = ArrayList<Int>(2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val children = visibleChildren()
        if (children.isEmpty()) {
            setMeasuredDimension(width, 0)
            return
        }
        val fontScale = resources.configuration.fontScale
        columns = when {
            children.size <= 2 -> children.size
            fontScale >= 1.45f && width < context.dp(420) -> 2
            (width - colGap * (children.size - 1)) / children.size < context.dp(72) -> 2
            else -> minOf(4, children.size)
        }
        val cellWidth = ((width - colGap * (columns - 1)).coerceAtLeast(0)) / columns
        val rows = (children.size + columns - 1) / columns
        rowHeights.clear()
        var totalHeight = 0
        for (row in 0 until rows) {
            val start = row * columns
            val end = minOf(start + columns, children.size)
            var maxH = 0
            for (i in start until end) {
                children[i].measure(
                    MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                maxH = maxOf(maxH, children[i].measuredHeight)
            }
            for (i in start until end) {
                children[i].measure(
                    MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY),
                )
            }
            rowHeights.add(maxH)
            totalHeight += maxH
            if (row > 0) totalHeight += rowGap
        }
        setMeasuredDimension(width, resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val children = visibleChildren()
        if (children.isEmpty()) return
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val cellWidth = ((width - colGap * (columns - 1)).coerceAtLeast(0)) / columns
        var y = 0
        rowHeights.forEachIndexed { row, rowH ->
            val start = row * columns
            val end = minOf(start + columns, children.size)
            for (i in start until end) {
                val col = i - start
                val x = if (rtl) {
                    width - (col + 1) * cellWidth - col * colGap
                } else {
                    col * (cellWidth + colGap)
                }
                children[i].layout(x, y, x + cellWidth, y + rowH)
            }
            y += rowH + rowGap
        }
    }

    private fun visibleChildren(): List<View> =
        (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
}

internal class QuickRankTile(
    context: Context,
    colors: DiscoverRankingsColors,
    val entry: QuickRankEntry,
) : LinearLayout(context) {

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
        background = context.ripple(null, shape(context.dpF(16f), Color.WHITE))
        isClickable = true
        isFocusable = true
        pressScale(0.95f)

        val tileColors = colors.quickTilePalette(entry.tone)
        val iconBox = FrameLayout(context).apply {
            background = shape(
                radiusPx = context.dpF(17f),
                fill = tileColors.fill,
                stroke = tileColors.stroke,
                strokePx = context.hairlinePx(),
            )
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(
                ImageView(context).apply {
                    setImageResource(entry.iconRes)
                    imageTintList = ColorStateList.valueOf(tileColors.iconTint)
                },
                FrameLayout.LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER),
            )
        }
        val title = context.getString(entry.titleRes)
        val titleView = context.label(title, 12f, 500, colors.pageInk).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            lineHeightRatio(1.32f)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        contentDescription = title
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(iconBox, LayoutParams(context.dp(54), context.dp(54)))
        addView(
            titleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            },
        )
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/**
 * L3 typographic underline tab bar.
 *
 * Distributes tabs evenly edge-to-edge when all labels fit (mirroring the clean reference layout)
 * and automatically switches to smooth horizontal scrolling when localized labels or 200% font
 * scaling exceed the viewport width.
 */
internal class RankingCategoryTabBar(
    context: Context,
    private val colors: DiscoverRankingsColors,
    labels: List<CharSequence>,
    private val onSelect: (Int) -> Unit,
) : FrameLayout(context) {

    private var selectedIndex = -1
    private var laidOut = false
    private val edgePad = context.dp(20)
    private val tabPadX = context.dp(10)

    private val track = IndicatorTrackLayout(context, colors.tabActiveInk)
    private val strip = AdaptiveTabStrip(context)
    private val scroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
        setPaddingRelative(edgePad, 0, edgePad, 0)
        addView(track, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private val tabViews: List<TextView>

    init {
        track.addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        tabViews = labels.mapIndexed { index, text ->
            buildTab(text, index).also { tab ->
                tab.setOnClickListener { v ->
                    if (index != selectedIndex) {
                        WitHaptics.selection(v)
                        select(index, animate = true)
                        onSelect(index)
                    }
                }
                strip.addView(tab)
            }
        }
    }

    override fun onDetachedFromWindow() {
        cancelAnimation()
        super.onDetachedFromWindow()
    }

    fun cancelAnimation() {
        track.cancelAnimation()
    }

    fun select(index: Int, animate: Boolean) {
        if (index !in tabViews.indices) return
        val changed = selectedIndex != index
        selectedIndex = index
        tabViews.forEachIndexed { i, tab ->
            val selected = i == index
            tab.isSelected = selected
            tab.typeface = context.v3Font(if (selected) 700 else 500)
            tab.setTextColor(if (selected) colors.tabActiveInk else colors.pageSecondary)
            tab.textSize = if (selected) 15f else 14.5f
        }
        val target = tabViews[index]
        track.moveIndicatorTo(target, animate = animate && changed && laidOut && motionEnabled())
        if (changed) {
            revealInScroll(target)
        }
    }

    private fun buildTab(text: CharSequence, index: Int): TextView =
        context.label(text, 14.5f, 500, colors.pageSecondary).apply {
            gravity = Gravity.CENTER
            isSingleLine = true
            maxLines = 1
            minWidth = context.dp(48)
            minHeight = context.dp(48)
            setPadding(tabPadX, context.dp(10), tabPadX, context.dp(12))
            background = ZeroPaddingInsetDrawable(
                RippleDrawable(
                    ColorStateList.valueOf(colors.palette.alpha15),
                    null,
                    shape(context.dpF(10f), Color.WHITE),
                ),
                context.dp(2),
                context.dp(4),
                context.dp(2),
                context.dp(4),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.96f)
            ViewCompat.setAccessibilityDelegate(
                this,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.isSelected = index == selectedIndex
                    }
                },
            )
        }

    private fun revealInScroll(tab: TextView) {
        tab.doOnLayout {
            val left = tab.left
            val right = tab.right - (scroller.width - scroller.paddingStart - scroller.paddingEnd)
            val target = when {
                left < scroller.scrollX -> left.coerceAtLeast(0)
                right > scroller.scrollX -> right.coerceAtLeast(0)
                else -> null
            }
            if (target != null) {
                if (laidOut && motionEnabled()) {
                    scroller.smoothScrollTo(target, 0)
                } else {
                    scroller.scrollTo(target, 0)
                }
            }
            laidOut = true
        }
    }

    /** Distributes tabs evenly when they fit, or expands naturally for horizontal scrolling. */
    private class AdaptiveTabStrip(context: Context) : ViewGroup(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availableW = MeasureSpec.getSize(widthMeasureSpec)
            val count = childCount
            if (count == 0) {
                setMeasuredDimension(availableW, 0)
                return
            }
            val naturalWidths = IntArray(count)
            var totalNatural = 0
            var maxH = 0
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            for (i in 0 until count) {
                val child = getChildAt(i)
                child.measure(unspecified, unspecified)
                naturalWidths[i] = child.measuredWidth
                totalNatural += child.measuredWidth
                maxH = maxOf(maxH, child.measuredHeight)
            }
            val distributeEvenly = availableW > 0 && totalNatural <= availableW
            val finalW = if (distributeEvenly) {
                val extra = availableW - totalNatural
                val perChildExtra = extra / count
                val remainder = extra % count
                for (i in 0 until count) {
                    val w = naturalWidths[i] + perChildExtra + if (i < remainder) 1 else 0
                    getChildAt(i).measure(
                        MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY),
                    )
                }
                availableW
            } else {
                for (i in 0 until count) {
                    getChildAt(i).measure(
                        MeasureSpec.makeMeasureSpec(naturalWidths[i], MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY),
                    )
                }
                totalNatural
            }
            setMeasuredDimension(finalW, resolveSize(maxH, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            var x = if (rtl) width else 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                val cw = child.measuredWidth
                if (rtl) {
                    x -= cw
                    child.layout(x, 0, x + cw, child.measuredHeight)
                } else {
                    child.layout(x, 0, x + cw, child.measuredHeight)
                    x += cw
                }
            }
        }
    }

    private class IndicatorTrackLayout(
        context: Context,
        @ColorInt indicatorColor: Int,
    ) : FrameLayout(context) {
        private val indicatorHeightPx = context.dpF(3f)
        private val indicatorBottomOffsetPx = context.dpF(2f)
        private val indicatorMinWidthPx = context.dpF(22f)
        private val indicatorMaxWidthPx = context.dpF(36f)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = indicatorColor
        }
        private val rect = RectF()
        private var indicatorLeft = -1f
        private var indicatorRight = -1f
        private var activeTarget: TextView? = null
        private var animator: ValueAnimator? = null

        init {
            setWillNotDraw(false)
        }

        fun moveIndicatorTo(target: TextView, animate: Boolean) {
            activeTarget = target
            if (target.width > 0) {
                applyTargetBounds(target, animate)
            } else {
                target.doOnLayout {
                    if (activeTarget === target) {
                        applyTargetBounds(target, animate = false)
                    }
                }
            }
        }

        fun cancelAnimation() {
            animator?.cancel()
            animator = null
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            val target = activeTarget ?: return
            if (animator?.isRunning != true && target.width > 0) {
                val (l, r) = indicatorSpanFor(target)
                indicatorLeft = l
                indicatorRight = r
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (indicatorRight <= indicatorLeft) return
            val bottom = height - indicatorBottomOffsetPx
            val top = bottom - indicatorHeightPx
            rect.set(indicatorLeft, top, indicatorRight, bottom)
            val radius = indicatorHeightPx / 2f
            canvas.drawRoundRect(rect, radius, radius, paint)
        }

        private fun applyTargetBounds(target: TextView, animate: Boolean) {
            val (targetL, targetR) = indicatorSpanFor(target)
            cancelAnimation()
            if (!animate || indicatorRight <= indicatorLeft) {
                indicatorLeft = targetL
                indicatorRight = targetR
                invalidate()
                return
            }
            val startL = indicatorLeft
            val startR = indicatorRight
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220L
                interpolator = FastOutSlowInInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    indicatorLeft = startL + (targetL - startL) * t
                    indicatorRight = startR + (targetR - startR) * t
                    invalidate()
                }
                start()
            }
        }

        private fun indicatorSpanFor(tab: TextView): Pair<Float, Float> {
            val textWidth = tab.paint.measureText(tab.text?.toString().orEmpty())
            val maxFit = (tab.width - context.dpF(8f)).coerceAtLeast(indicatorMinWidthPx)
            val width = textWidth.coerceIn(indicatorMinWidthPx, minOf(indicatorMaxWidthPx, maxFit))
            val center = (tab.left + tab.right) / 2f
            return (center - width / 2f) to (center + width / 2f)
        }
    }
}

/**
 * L4 adaptive ranking card grid: single column on phones / large fonts, equal-height 2-column
 * grid on tablets and wide windows (>= 560dp).
 */
internal class RankingCardGridLayout(context: Context) : ViewGroup(context) {
    private val colGap = context.dp(12)
    private val rowGap = context.dp(10)
    private var columns = 1
    private val rowHeights = ArrayList<Int>(4)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val children = visibleChildren()
        if (children.isEmpty()) {
            setMeasuredDimension(width, 0)
            return
        }
        columns = if (width >= context.dp(560) && resources.configuration.fontScale <= 1.3f && children.size >= 2) {
            2
        } else {
            1
        }
        val cardWidth = ((width - colGap * (columns - 1)).coerceAtLeast(0)) / columns
        val rows = (children.size + columns - 1) / columns
        rowHeights.clear()
        var totalHeight = 0
        for (row in 0 until rows) {
            val start = row * columns
            val end = minOf(start + columns, children.size)
            var maxH = 0
            for (i in start until end) {
                children[i].measure(
                    MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                maxH = maxOf(maxH, children[i].measuredHeight)
            }
            if (columns > 1) {
                for (i in start until end) {
                    children[i].measure(
                        MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY),
                    )
                }
            }
            rowHeights.add(maxH)
            totalHeight += maxH
            if (row > 0) totalHeight += rowGap
        }
        setMeasuredDimension(width, resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val children = visibleChildren()
        if (children.isEmpty()) return
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val cardWidth = ((width - colGap * (columns - 1)).coerceAtLeast(0)) / columns
        var y = 0
        rowHeights.forEachIndexed { row, rowH ->
            val start = row * columns
            val end = minOf(start + columns, children.size)
            for (i in start until end) {
                val col = i - start
                val x = if (rtl) {
                    width - (col + 1) * cardWidth - col * colGap
                } else {
                    col * (cardWidth + colGap)
                }
                children[i].layout(x, y, x + cardWidth, y + rowH)
            }
            y += rowH + rowGap
        }
    }

    private fun visibleChildren(): List<View> =
        (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
}

/**
 * Editorial ranking list card: 22dp V3 surface, 60dp 1:1 rounded `square_medium` cover with
 * curated vector badge art fallback underneath, bold title + concrete one-line description,
 * and subtle trailing chevron.
 */
internal class RankingItemCard(
    context: Context,
    colors: DiscoverRankingsColors,
    val entry: RankCardEntry,
) : LinearLayout(context) {

    private val coverRadiusPx = context.dpF(14f)
    private val badgeArt = RankingBadgeArtView(context, entry.artStyle, entry.iconRes, colors.palette.isDark)
    private val coverImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverBorderOverlay = View(context).apply {
        val isDark = colors.palette.isDark
        background = GradientDrawable().apply {
            cornerRadius = coverRadiusPx
            setColor(Color.TRANSPARENT)
            setStroke(
                context.hairlinePx(),
                if (isDark) Color.argb(32, 255, 255, 255) else Color.argb(20, 0, 0, 0),
            )
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    var boundCoverUrl: String? = null
        private set

    var hasLoadedCover: Boolean = false
        private set

    private var coverLoadFailed: Boolean = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(84)
        setPaddingRelative(context.dp(12), context.dp(12), context.dp(14), context.dp(12))
        background = context.cardSurface(22)
        isClickable = true
        isFocusable = true
        pressScale(0.97f)

        val thumbFrame = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, coverRadiusPx)
                }
            }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(badgeArt, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(coverImageView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(coverBorderOverlay, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        val title = context.getString(entry.titleRes)
        val subtitle = context.getString(entry.subtitleRes)
        val textCol = LinearLayout(context).apply {
            orientation = VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(
                context.label(title, 16f, 600, colors.cardInk).apply {
                    lineHeightRatio(1.34f)
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
            addView(
                context.label(subtitle, 12.5f, 400, colors.cardSecondary).apply {
                    lineHeightRatio(1.42f)
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(4)
                },
            )
        }

        val chevron = ImageView(context).apply {
            setImageResource(R.drawable.ic_v3_chevron_24)
            imageTintList = ColorStateList.valueOf(V3Palette.withAlpha(colors.cardSecondary, 0.72f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        contentDescription = listOf(title, subtitle).joinToString("，")
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        val thumbSize = context.dp(60)
        addView(thumbFrame, LayoutParams(thumbSize, thumbSize))
        addView(
            textCol,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(14)
                marginEnd = context.dp(10)
            },
        )
        addView(chevron, LayoutParams(context.dp(20), context.dp(20)))
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun bindCoverUrl(url: String?, requestManager: RequestManager) {
        val normalized = url?.trim()?.takeIf { it.isNotEmpty() }
        if (normalized == null) {
            clearCover(requestManager)
            return
        }
        if (normalized == boundCoverUrl && !coverLoadFailed) return
        val glideUrl = GlideUtil.getUrl(normalized)
        if (glideUrl == null) {
            clearCover(requestManager)
            return
        }
        boundCoverUrl = normalized
        hasLoadedCover = false
        coverLoadFailed = false
        coverImageView.animate().cancel()
        coverImageView.alpha = 0f
        requestManager
            .load(glideUrl)
            .listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable>,
                    isFirstResource: Boolean,
                ): Boolean {
                    hasLoadedCover = false
                    coverLoadFailed = true
                    coverImageView.alpha = 0f
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    hasLoadedCover = true
                    coverLoadFailed = false
                    if (dataSource == DataSource.MEMORY_CACHE || !motionEnabled()) {
                        coverImageView.alpha = 1f
                    } else {
                        coverImageView.alpha = 0f
                        coverImageView.animate().alpha(1f).setDuration(200L).start()
                    }
                    return false
                }
            })
            .into(coverImageView)
    }

    fun clearCover(requestManager: RequestManager?) {
        boundCoverUrl = null
        hasLoadedCover = false
        coverLoadFailed = false
        coverImageView.animate().cancel()
        if (requestManager != null) {
            requestManager.clear(coverImageView)
        } else {
            coverImageView.setImageDrawable(null)
        }
        coverImageView.alpha = 0f
    }
}
