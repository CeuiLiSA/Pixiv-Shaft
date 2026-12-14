package ceui.pixiv.ui.artlist

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import ceui.lisa.R
import ceui.lisa.databinding.FragmentArtlistsBinding
import ceui.pixiv.witstudio.motion.WitMorphPillView
import ceui.pixiv.witstudio.motion.WitMotionCurves
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal typealias ArtlistSearchMorphPillView = WitMorphPillView

/**
 * Pure, deterministic choreography math for the Browse <-> Search shared-element transition in
 * [ArtlistsFragment], built on top of `:witstudio`'s shared [WitMotionCurves].
 */
internal object ArtlistSearchMotionMath {
    const val SPRING_SCALE = WitMotionCurves.SPRING_SCALE
    const val SPRING_MIN_VISIBLE_CHANGE = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
    const val ENTER_STIFFNESS = WitMotionCurves.ENTER_STIFFNESS
    const val ENTER_DAMPING = WitMotionCurves.ENTER_DAMPING
    const val EXIT_STIFFNESS = WitMotionCurves.EXIT_STIFFNESS
    const val EXIT_DAMPING = WitMotionCurves.EXIT_DAMPING
    const val MAX_STAGGER_SLOTS = 8
    const val MAX_BROWSE_CARD_STAGGER = 5

    fun lerp(start: Float, end: Float, fraction: Float): Float =
        WitMotionCurves.lerp(start, end, fraction)

    fun segmentProgress(p: Float, start: Float, end: Float): Float =
        WitMotionCurves.segmentProgress(p, start, end)

    fun smoothstep(t: Float): Float = WitMotionCurves.smoothstep(t)

    fun easeOutCubic(t: Float): Float = WitMotionCurves.easeOutCubic(t)

    fun easeInOutCubic(t: Float): Float = WitMotionCurves.easeInOutCubic(t)

    fun predictiveBackScrubProgress(backProgress: Float): Float =
        WitMotionCurves.predictiveBackScrubProgress(backProgress)

    fun asymmetricVeilAlpha(p: Float, entering: Boolean): Float =
        if (entering) {
            smoothstep(segmentProgress(p, 0.04f, 0.72f))
        } else {
            smoothstep(segmentProgress(p, 0.04f, 0.86f))
        }

    fun asymmetricPanelContentAlpha(p: Float, entering: Boolean, staggerIndex: Int): Float =
        if (entering) {
            val slot = staggerIndex.coerceIn(0, MAX_STAGGER_SLOTS)
            val stagger = slot * 0.042f
            val start = 0.16f + stagger
            val end = (0.76f + stagger * 0.85f).coerceAtMost(0.96f)
            smoothstep(segmentProgress(p, start, end))
        } else {
            smoothstep(segmentProgress(p, 0.62f, 0.96f))
        }

    fun browseChromeVisibility(
        p: Float,
        entering: Boolean,
        enterFadeEnd: Float,
        exitAppearStart: Float,
        exitAppearEnd: Float,
    ): Float {
        val c = p.coerceIn(0f, 1f)
        return if (entering) {
            1f - smoothstep(segmentProgress(c, 0f, enterFadeEnd))
        } else {
            val t = ((exitAppearStart - c) / (exitAppearStart - exitAppearEnd).coerceAtLeast(0.01f))
                .coerceIn(0f, 1f)
            smoothstep(t)
        }
    }

    fun searchChromeVisibility(
        p: Float,
        entering: Boolean,
        enterAppearStart: Float,
        enterAppearEnd: Float,
        exitFadeStart: Float,
        exitFadeEnd: Float,
    ): Float {
        val c = p.coerceIn(0f, 1f)
        return if (entering) {
            smoothstep(segmentProgress(c, enterAppearStart, enterAppearEnd))
        } else {
            smoothstep(segmentProgress(c, exitFadeEnd, exitFadeStart))
        }
    }

    fun browseCardExitAlpha(p: Float, cardIndex: Int): Float {
        val u = (1f - p.coerceIn(0f, 1f))
        return WitMotionCurves.staggerAlpha(
            u = u,
            slot = cardIndex,
            maxSlots = MAX_BROWSE_CARD_STAGGER,
            baseStart = 0.14f,
            step = 0.08f,
            window = 0.62f,
        )
    }

    fun browseCardExitOffsetFactor(p: Float, cardIndex: Int): Float {
        val u = (1f - p.coerceIn(0f, 1f))
        val slot = cardIndex.coerceIn(0, MAX_BROWSE_CARD_STAGGER)
        val start = 0.06f + slot * 0.055f
        val end = (0.96f + slot * 0.008f).coerceAtMost(1f)
        return 1f - segmentProgress(u, start, end)
    }

    fun chromeHairlineMultiplier(p: Float, keepInSearch: Boolean): Float {
        val c = p.coerceIn(0f, 1f)
        val browseEnd = 1f - smoothstep(segmentProgress(c, 0f, 0.22f))
        if (!keepInSearch) return browseEnd
        val searchEnd = smoothstep(segmentProgress(c, 0.78f, 1f))
        return max(browseEnd, searchEnd)
    }

    fun panelChildOffsetFactor(p: Float, entering: Boolean, staggerIndex: Int): Float {
        if (entering) {
            val slot = staggerIndex.coerceIn(0, MAX_STAGGER_SLOTS)
            val stagger = slot * 0.032f
            val start = 0.10f + stagger
            val end = (0.86f + stagger * 0.45f).coerceAtMost(1.0f)
            val linear = ((p - start) / (end - start).coerceAtLeast(0.01f))
            if (linear <= 0f) return 1f
            if (linear >= 1f) {
                return (-(linear - 1f) * 0.45f).coerceAtLeast(-0.08f)
            }
            return 1f - easeOutCubic(linear)
        }
        val t = segmentProgress(p, 0.54f, 1.0f)
        return (1f - t) * 0.52f
    }

    fun magnifierPulseScale(p: Float, baseScale: Float): Float =
        WitMotionCurves.magnifierPulseScale(p, baseScale)

    fun sheenProgress(p: Float, entering: Boolean): Float =
        WitMotionCurves.sheenProgress(p, entering)

    fun sheenEnvelopeAlpha(sheenT: Float, isDark: Boolean): Float =
        WitMotionCurves.sheenEnvelopeAlpha(sheenT, isDark)

    fun focusAuraAlpha(p: Float, entering: Boolean, isDark: Boolean): Float =
        WitMotionCurves.focusAuraAlpha(p, entering, isDark)

    fun strokeBreathFactor(p: Float): Float = WitMotionCurves.strokeBreathFactor(p)

    fun interpolatePillRect(browse: RectF, search: RectF, progress: Float, out: RectF) =
        WitMotionCurves.interpolatePillRect(browse, search, progress, out)
}

/**
 * Coordinates the spring-physics Browse <-> Search shared-element transition, asymmetric stage
 * reveal, staggered search-panel entrance, frosted top-edge height glide, floating create-dock
 * choreography, and Android 14+ predictive back scrubbing for [ArtlistsFragment].
 */
internal class ArtlistSearchTransitionController(
    private val binding: FragmentArtlistsBinding,
    private val palette: V3Palette,
    private val motionEnabledProvider: () -> Boolean = ::motionEnabled,
) {
    private val context: Context = binding.root.context
    private val surfaceBg: Int = context.color(R.color.v3_bg)
    private val mutedIconColor: Int = context.color(R.color.v3_text_2)
    private val accentIconColor: Int = palette.textAccent

    private val morphPillView = ArtlistSearchMorphPillView(context)
    private val panelBgDrawable = ColorDrawable(surfaceBg)

    private val browsePillRect = RectF()
    private val searchPillRect = RectF()
    private val browseIconRect = RectF()
    private val searchIconRect = RectF()
    private val browseHintRect = RectF()
    private val searchEditRect = RectF()

    private var savedBrowsePillBg: Drawable? = null
    private var savedSearchPillBg: Drawable? = null
    private var pillBackgroundsDetached = false

    private var browseChromeHeightPx = 0
    private var searchChromeHeightPx = 0
    private var filtersCollapseTravelPx = 0
    private var initialSubFilterCollapsePx = 0f
    private var browseSubFiltersInitialHeight = 0

    private var browseHintWasVisible = true
    private var browseBellWasVisible = false
    private var animateBrowseSubFilters = false
    private var subFiltersKeptVisibleInSearch = false
    private var participateLandingPanel = false
    private var dockParticipates = false
    private var staggerBrowseCardsOnExit = false
    private var savedScrollEdgeHairlineAlpha = -1f
    private val animatedBrowseCards = ArrayList<View>(ArtlistSearchMotionMath.MAX_BROWSE_CARD_STAGGER + 1)
    private var pendingBrowseChromeCallback: ((Int) -> Unit)? = null

    private val springHolder = FloatValueHolder(0f)
    private var springAnimation: SpringAnimation? = null
    private var pendingPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var pendingSettledCallback: (() -> Unit)? = null
    private var secondaryLandingAnimator: View? = null
    private var pendingLandingHide = false

    var currentProgress: Float = 0f
        private set
    var targetSearch: Boolean = false
        private set
    var isTransitioning: Boolean = false
        private set
    var isScrubbingBack: Boolean = false
        private set

    val isActive: Boolean
        get() = isTransitioning || isScrubbingBack

    init {
        val searchFill = ColorUtils.compositeColors(palette.alpha08, surfaceBg)
        val sheenTint = if (palette.isDark) palette.textAccent else Color.WHITE
        morphPillView.configurePalette(
            browseFill = searchFill,
            searchFill = searchFill,
            browseStroke = palette.cardHairline,
            searchStroke = palette.alpha30,
            glow = palette.primary,
            sheen = sheenTint,
            dark = palette.isDark,
            strokePx = context.hairlinePx().toFloat(),
        )
        // Insert morph capsule surface behind both header rows so icons & input draw cleanly above it.
        // Use explicit 52dp height (matching top_header_row / top_search_bar_row) rather than
        // MATCH_PARENT so revealing morphPillView inside wrap_content top_header_host never expands
        // top_chrome_container to full viewport height.
        if (morphPillView.parent == null) {
            binding.topHeaderHost.addView(
                morphPillView,
                0,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(52)),
            )
        }
        // Allow gliding magnifier, flanking button tucks, and outer focus aura without harsh clipping.
        binding.topHeaderHost.clipChildren = false
        binding.topHeaderHost.clipToPadding = false
        binding.topHeaderRow.clipChildren = false
        binding.topHeaderRow.clipToPadding = false
        binding.topSearchBarRow.clipChildren = false
        binding.topSearchBarRow.clipToPadding = false
        binding.searchInputPill.clipChildren = false
        binding.searchInputPill.clipToPadding = false
        binding.topChromeContainer.clipChildren = false

        // Use a dedicated mutable ColorDrawable for the search panel veil so backdrop opacity and
        // inner staggered cards can animate on independent asymmetric curves.
        binding.artlistSearchPanel.background = panelBgDrawable
    }

    /**
     * Immediately places every view in its exact steady state with zero residual transforms.
     * Used for initial layout, configuration restore, and reduced-motion (`!motionEnabled()`) mode.
     */
    fun snapTo(
        searching: Boolean,
        picking: Boolean,
        showLanding: Boolean,
        dockShouldShowInBrowse: Boolean,
    ) {
        cancelRunningMotion(restoreSteadyState = false)
        targetSearch = searching
        currentProgress = if (searching) 1f else 0f
        isTransitioning = false
        isScrubbingBack = false
        pendingSettledCallback = null

        restorePillBackgrounds()
        morphPillView.clearRender()

        binding.topHeaderRow.isVisible = !searching
        binding.topSearchBarRow.isVisible = searching
        binding.artlistFilters.isVisible = !picking && !searching

        resetHeaderRowTransforms()
        resetSearchBarRowTransforms()
        resetChromeRowsTransforms()
        resetFeedTransforms()

        binding.topScrollEdge.visualAnchorHeightPx = -1
        restoreScrollEdgeHairline()

        binding.artlistSearchPanel.animate().cancel()
        binding.artlistSearchPanel.isVisible = showLanding
        panelBgDrawable.alpha = 255
        binding.artlistSearchPanel.alpha = 1f
        binding.artlistSearchPanel.translationY = 0f
        resetPanelChildrenTransforms()

        if (searching || picking) {
            binding.createDockGlass.animate().cancel()
            binding.createDockGlass.isVisible = false
            resetDockTransforms()
        } else if (dockShouldShowInBrowse) {
            resetDockTransforms()
            binding.createDockGlass.isVisible = true
        }
    }

    /**
     * Launches the full shared-element Browse -> Search spring choreography.
     *
     * If already mid-transition (e.g., user tapped Search while still exiting Search), smoothly
     * reverses the active spring from its current position and velocity with zero discontinuity.
     */
    fun animateToSearch(
        showLanding: Boolean,
        dockWasVisible: Boolean,
        currentSubFilterCollapsePx: Float,
        onBeforeStart: () -> Unit = {},
        onSettled: () -> Unit = {},
    ) {
        if (!motionEnabledProvider()) {
            onBeforeStart()
            snapTo(
                searching = true,
                picking = false,
                showLanding = showLanding,
                dockShouldShowInBrowse = dockWasVisible,
            )
            onSettled()
            return
        }

        if (isTransitioning || isScrubbingBack) {
            if (pendingPreDrawListener != null && !isScrubbingBack) {
                // Pre-draw hasn't fired yet (ultra-fast double tap); snap cleanly to Search.
                cancelPendingPreDraw()
                onBeforeStart()
                snapTo(
                    searching = true,
                    picking = false,
                    showLanding = showLanding,
                    dockShouldShowInBrowse = dockWasVisible,
                )
                onSettled()
                return
            }
            if (pendingPreDrawListener == null && browsePillRect.width() > 0f && searchPillRect.width() > 0f) {
                // Mid-flight reversal: preserve live spring momentum back toward Search.
                isScrubbingBack = false
                isTransitioning = true
                targetSearch = true
                pendingSettledCallback = onSettled
                onBeforeStart()
                setInteractiveTargetForFlight(entering = true)
                startSpringTo(targetProgress = 1f, entering = true)
                return
            }
            cancelPendingPreDraw()
            isScrubbingBack = false
            isTransitioning = false
        }

        cancelPendingPreDraw()
        targetSearch = true
        isTransitioning = true
        isScrubbingBack = false
        pendingSettledCallback = onSettled
        participateLandingPanel = showLanding
        dockParticipates = dockWasVisible
        staggerBrowseCardsOnExit = false
        resetAnimatedBrowseCards()
        captureScrollEdgeHairline()
        pendingBrowseChromeCallback = null
        subFiltersKeptVisibleInSearch = !showLanding
        initialSubFilterCollapsePx = currentSubFilterCollapsePx.coerceAtLeast(0f)

        val subH = binding.artlistSubFilters.height
        animateBrowseSubFilters = binding.artlistSubFilters.isVisible &&
            subH > 0 &&
            initialSubFilterCollapsePx < (subH - 1)
        browseSubFiltersInitialHeight = if (animateBrowseSubFilters) subH else 0

        // Expose both header rows & landing panel so Android computes exact final bounds before draw.
        binding.topHeaderRow.isVisible = true
        binding.topSearchBarRow.isVisible = true
        if (showLanding) {
            binding.artlistSearchPanel.animate().cancel()
            binding.artlistSearchPanel.alpha = 1f
            binding.artlistSearchPanel.translationY = 0f
            binding.artlistSearchPanel.isVisible = true
        }
        onBeforeStart()

        schedulePreDrawStart(startProgress = 0f, endProgress = 1f, entering = true)
    }

    /**
     * Launches the full reverse shared-element Search -> Browse spring choreography.
     */
    fun animateToBrowse(
        wasShowingLanding: Boolean,
        showBrowseSubFilters: Boolean,
        dockShouldShowInBrowse: Boolean,
        feedWillReload: Boolean,
        onBeforeStart: () -> Unit = {},
        onBrowseChromeMeasured: (Int) -> Unit = {},
        onSettled: () -> Unit = {},
    ) {
        if (!motionEnabledProvider()) {
            onBeforeStart()
            snapTo(
                searching = false,
                picking = false,
                showLanding = false,
                dockShouldShowInBrowse = dockShouldShowInBrowse,
            )
            onSettled()
            return
        }

        if (isTransitioning || isScrubbingBack) {
            if (pendingPreDrawListener != null && !isScrubbingBack) {
                // Pre-draw for Enter hasn't fired yet (instant Cancel); snap cleanly back to Browse.
                cancelPendingPreDraw()
                onBeforeStart()
                snapTo(
                    searching = false,
                    picking = false,
                    showLanding = false,
                    dockShouldShowInBrowse = dockShouldShowInBrowse,
                )
                onSettled()
                return
            }
            if (pendingPreDrawListener == null && browsePillRect.width() > 0f && searchPillRect.width() > 0f) {
                val newlyExposedSubFilters = showBrowseSubFilters &&
                    binding.artlistSubFilters.isVisible &&
                    binding.artlistSubFilters.height <= 0
                // Mid-flight reversal or predictive-back commit: launch straight from current progress & velocity.
                isScrubbingBack = false
                isTransitioning = true
                targetSearch = false
                dockParticipates = dockShouldShowInBrowse
                binding.artlistFilters.isVisible = true
                if (dockParticipates && !binding.createDockGlass.isVisible) {
                    binding.createDockGlass.isVisible = true
                }
                pendingBrowseChromeCallback = onBrowseChromeMeasured
                pendingSettledCallback = onSettled
                onBeforeStart()
                animateBrowseSubFilters = showBrowseSubFilters && binding.artlistSubFilters.isVisible
                setInteractiveTargetForFlight(entering = false)
                if (newlyExposedSubFilters) {
                    // Sub-filter row was just populated on predictive-back commit; measure it once pre-draw
                    // and continue smoothly from the exact scrubbed progress without resetting to 1f.
                    schedulePreDrawStart(startProgress = currentProgress, endProgress = 0f, entering = false)
                } else {
                    if (browseChromeHeightPx > 0) onBrowseChromeMeasured(browseChromeHeightPx)
                    applyProgress(currentProgress)
                    startSpringTo(targetProgress = 0f, entering = false)
                }
                return
            }
            cancelPendingPreDraw()
            isScrubbingBack = false
            isTransitioning = false
        }

        cancelPendingPreDraw()
        targetSearch = false
        isTransitioning = true
        isScrubbingBack = false
        pendingBrowseChromeCallback = onBrowseChromeMeasured
        pendingSettledCallback = onSettled
        participateLandingPanel = wasShowingLanding && binding.artlistSearchPanel.isVisible
        dockParticipates = dockShouldShowInBrowse
        staggerBrowseCardsOnExit = participateLandingPanel && !feedWillReload
        if (staggerBrowseCardsOnExit) {
            captureVisibleBrowseCards()
        } else {
            resetAnimatedBrowseCards()
        }
        captureScrollEdgeHairline()
        initialSubFilterCollapsePx = 0f
        subFiltersKeptVisibleInSearch = !wasShowingLanding && showBrowseSubFilters
        animateBrowseSubFilters = showBrowseSubFilters

        // Expose browse header, tabs, and dock so Android lays out exact destination rects pre-draw.
        binding.topHeaderRow.isVisible = true
        binding.topSearchBarRow.isVisible = true
        binding.artlistFilters.isVisible = true
        if (dockParticipates) {
            binding.createDockGlass.animate().cancel()
            binding.createDockGlass.isVisible = true
        }
        onBeforeStart()

        schedulePreDrawStart(startProgress = 1f, endProgress = 0f, entering = false)
    }

    /**
     * Begins an interactive Android 14+ predictive back scrub from Search toward Browse.
     */
    fun onBackStarted(
        wasShowingLanding: Boolean,
        showBrowseSubFilters: Boolean,
        dockShouldShowInBrowse: Boolean,
    ) {
        if (!motionEnabledProvider()) return
        if (isScrubbingBack) return
        // Cancel any lingering enter spring and begin live finger scrub from current pose.
        springAnimation?.cancel()
        springAnimation = null
        cancelPendingPreDraw()

        val alreadyPrepared = isTransitioning && browsePillRect.width() > 0f && searchPillRect.width() > 0f
        isScrubbingBack = true
        isTransitioning = false
        targetSearch = false
        pendingSettledCallback = null

        if (alreadyPrepared) {
            applyProgress(currentProgress)
            return
        }

        participateLandingPanel = wasShowingLanding && binding.artlistSearchPanel.isVisible
        dockParticipates = dockShouldShowInBrowse
        staggerBrowseCardsOnExit = participateLandingPanel
        if (staggerBrowseCardsOnExit) {
            captureVisibleBrowseCards()
        } else {
            resetAnimatedBrowseCards()
        }
        captureScrollEdgeHairline()
        pendingBrowseChromeCallback = null
        initialSubFilterCollapsePx = 0f
        subFiltersKeptVisibleInSearch = !wasShowingLanding && binding.artlistSubFilters.isVisible
        animateBrowseSubFilters = showBrowseSubFilters || subFiltersKeptVisibleInSearch

        binding.topHeaderRow.isVisible = true
        binding.topSearchBarRow.isVisible = true
        binding.artlistFilters.isVisible = true
        if (dockParticipates) {
            binding.createDockGlass.animate().cancel()
            binding.createDockGlass.isVisible = true
        }

        val root = binding.root
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            private var edgeExpandedOnce = false

            override fun onPreDraw(): Boolean {
                val vto = root.viewTreeObserver
                if (pendingPreDrawListener !== this) {
                    if (vto.isAlive) vto.removeOnPreDrawListener(this)
                    return true
                }
                if (!isScrubbingBack) {
                    if (vto.isAlive) vto.removeOnPreDrawListener(this)
                    pendingPreDrawListener = null
                    return true
                }
                captureGeometry()
                if (!edgeExpandedOnce && ensureScrollEdgeCoversFlight(initialVisualAnchorPx = searchChromeHeightPx)) {
                    edgeExpandedOnce = true
                    return false
                }
                if (vto.isAlive) vto.removeOnPreDrawListener(this)
                pendingPreDrawListener = null
                detachPillBackgrounds()
                currentProgress = 1f
                applyProgress(1f)
                return true
            }
        }
        pendingPreDrawListener = listener
        root.viewTreeObserver.addOnPreDrawListener(listener)
        root.invalidate()
    }

    /** Updates the live visual scrub pose as the user drags the predictive-back edge gesture. */
    fun onBackProgressed(backProgress: Float) {
        if (!isScrubbingBack || !motionEnabledProvider()) return
        val mapped = ArtlistSearchMotionMath.predictiveBackScrubProgress(backProgress)
        currentProgress = mapped
        if (pendingPreDrawListener == null && browsePillRect.width() > 0f && searchPillRect.width() > 0f) {
            applyProgress(mapped)
        }
    }

    /** Springs cleanly back into Search steady-state when the user cancels a predictive back swipe. */
    fun onBackCancelled(onRestoredSearch: () -> Unit = {}) {
        if (!isScrubbingBack) return
        isScrubbingBack = false
        if (pendingPreDrawListener != null) {
            cancelPendingPreDraw()
            snapTo(
                searching = true,
                picking = false,
                showLanding = participateLandingPanel,
                dockShouldShowInBrowse = dockParticipates,
            )
            onRestoredSearch()
            return
        }
        targetSearch = true
        isTransitioning = true
        pendingSettledCallback = onRestoredSearch
        setInteractiveTargetForFlight(entering = true)
        startSpringTo(targetProgress = 1f, entering = true)
    }

    /**
     * Smoothly fades/glides the Search Discovery Landing panel when switching between empty-query
     * landing and active search results while already inside Search mode.
     */
    fun animateLandingPanelVisibility(show: Boolean) {
        val panel = binding.artlistSearchPanel
        if (isActive) {
            // Let the primary Browse <-> Search choreography manage panel visibility.
            participateLandingPanel = show
            return
        }
        panel.animate().cancel()
        secondaryLandingAnimator = null
        pendingLandingHide = false

        if (!motionEnabledProvider()) {
            panelBgDrawable.alpha = 255
            panel.alpha = 1f
            panel.translationY = 0f
            resetPanelChildrenTransforms()
            panel.isVisible = show
            return
        }

        if (show) {
            if (panel.isVisible && panel.alpha >= 0.99f) return
            panelBgDrawable.alpha = 255
            panel.alpha = 0f
            panel.translationY = 0f
            panel.isVisible = true
            panel.animate()
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(FastOutSlowInInterpolator())
                .setListener(null)
                .start()
            animatePanelChildrenQuickReveal()
        } else {
            if (!panel.isVisible) return
            pendingLandingHide = true
            secondaryLandingAnimator = panel
            panel.animate()
                .alpha(0f)
                .translationY(-context.dpF(10f))
                .setDuration(155L)
                .setInterpolator(FastOutSlowInInterpolator())
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!pendingLandingHide) return
                        pendingLandingHide = false
                        secondaryLandingAnimator = null
                        panel.isVisible = false
                        panel.alpha = 1f
                        panel.translationY = 0f
                        resetPanelChildrenTransforms()
                    }
                })
                .start()
        }
    }

    /**
     * Plays a subtle one-shot staggered entrance when the Fragment launches directly into Search
     * mode via `ArtlistNavigation.search` (`savedInstanceState == null`).
     */
    fun playInitialSearchLandingEntrance() {
        if (!motionEnabledProvider() || !binding.artlistSearchPanel.isVisible) return
        binding.root.post {
            if (binding.artlistSearchPanel.isVisible && !isActive) {
                animatePanelChildrenQuickReveal()
            }
        }
    }

    /** Crisp micro pop-in / pop-out for the search input clear (`×`) button. */
    fun animateClearButtonVisibility(show: Boolean) {
        val btn = binding.searchClearBtn
        btn.animate().cancel()
        if (!motionEnabledProvider() || isActive) {
            btn.alpha = if (show) 1f else 0f
            btn.scaleX = 1f
            btn.scaleY = 1f
            btn.isVisible = show
            return
        }
        if (show) {
            if (btn.isVisible && btn.alpha >= 0.99f) return
            btn.alpha = 0f
            btn.scaleX = 0.65f
            btn.scaleY = 0.65f
            btn.isVisible = true
            btn.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(150L)
                .setInterpolator(FastOutSlowInInterpolator())
                .setListener(null)
                .start()
        } else {
            if (!btn.isVisible) return
            btn.animate()
                .alpha(0f)
                .scaleX(0.65f)
                .scaleY(0.65f)
                .setDuration(120L)
                .setInterpolator(FastOutSlowInInterpolator())
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        btn.isVisible = false
                        btn.alpha = 1f
                        btn.scaleX = 1f
                        btn.scaleY = 1f
                    }
                })
                .start()
        }
    }

    /** Smooth reveal when the search results filter row (`N 个画单` + sort/rating) appears. */
    fun animateSearchSubFiltersReveal() {
        val sub = binding.artlistSubFilters
        if (!motionEnabledProvider() || isActive || !sub.isVisible) return
        sub.animate().cancel()
        sub.alpha = 0f
        sub.translationY = -context.dpF(12f)
        sub.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(FastOutSlowInInterpolator())
            .setListener(null)
            .start()
    }

    fun updateDockBrowseEligibility(shouldShowInBrowse: Boolean) {
        dockParticipates = shouldShowInBrowse
    }

    fun destroy() {
        cancelRunningMotion(restoreSteadyState = false)
        binding.artlistSearchPanel.animate().cancel()
        binding.searchClearBtn.animate().cancel()
        binding.artlistSubFilters.animate().cancel()
        cancelPanelChildrenAnimators()
        resetFeedTransforms()
        restoreScrollEdgeHairline()
        binding.topScrollEdge.visualAnchorHeightPx = -1
        restorePillBackgrounds()
        morphPillView.clearRender()
        (morphPillView.parent as? ViewGroup)?.removeView(morphPillView)
        pendingBrowseChromeCallback = null
        pendingSettledCallback = null
    }

    @VisibleForTesting
    internal fun morphPillViewForTest(): ArtlistSearchMorphPillView = morphPillView

    @VisibleForTesting
    internal fun applyProgressForTest(p: Float) {
        currentProgress = p
        applyProgress(p)
    }

    private fun schedulePreDrawStart(startProgress: Float, endProgress: Float, entering: Boolean) {
        val root = binding.root
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            private var edgeExpandedOnce = false

            override fun onPreDraw(): Boolean {
                val vto = root.viewTreeObserver
                if (pendingPreDrawListener !== this) {
                    if (vto.isAlive) vto.removeOnPreDrawListener(this)
                    return true
                }
                if (!isTransitioning) {
                    if (vto.isAlive) vto.removeOnPreDrawListener(this)
                    pendingPreDrawListener = null
                    return true
                }

                captureGeometry()
                if (!entering && browseChromeHeightPx > 0) {
                    val cb = pendingBrowseChromeCallback
                    pendingBrowseChromeCallback = null
                    cb?.invoke(browseChromeHeightPx)
                }
                val initialEdgePx = ArtlistSearchMotionMath.lerp(
                    browseChromeHeightPx.toFloat(),
                    searchChromeHeightPx.toFloat(),
                    startProgress.coerceIn(0f, 1f),
                ).roundToInt()
                if (!edgeExpandedOnce && ensureScrollEdgeCoversFlight(initialVisualAnchorPx = initialEdgePx)) {
                    edgeExpandedOnce = true
                    return false
                }
                if (vto.isAlive) vto.removeOnPreDrawListener(this)
                pendingPreDrawListener = null
                detachPillBackgrounds()
                setInteractiveTargetForFlight(entering = entering)
                currentProgress = startProgress
                applyProgress(startProgress)
                startSpringTo(targetProgress = endProgress, entering = entering)
                return true
            }
        }
        pendingPreDrawListener = listener
        root.viewTreeObserver.addOnPreDrawListener(listener)
        root.invalidate()
    }

    private fun startSpringTo(targetProgress: Float, entering: Boolean) {
        val targetValue = targetProgress * ArtlistSearchMotionMath.SPRING_SCALE
        val stiffness = if (entering) ArtlistSearchMotionMath.ENTER_STIFFNESS else ArtlistSearchMotionMath.EXIT_STIFFNESS
        val damping = if (entering) ArtlistSearchMotionMath.ENTER_DAMPING else ArtlistSearchMotionMath.EXIT_DAMPING
        val running = springAnimation
        if (running != null && running.isRunning) {
            // Retarget the live spring directly so real velocity carries seamlessly across reversal.
            running.spring.stiffness = stiffness
            running.spring.dampingRatio = damping
            running.animateToFinalPosition(targetValue)
            return
        }
        running?.cancel()
        springHolder.value = currentProgress * ArtlistSearchMotionMath.SPRING_SCALE
        val spring = SpringAnimation(springHolder).apply {
            spring = SpringForce(targetValue).apply {
                this.stiffness = stiffness
                this.dampingRatio = damping
            }
            minimumVisibleChange = ArtlistSearchMotionMath.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                if (!isTransitioning) return@addUpdateListener
                val p = value / ArtlistSearchMotionMath.SPRING_SCALE
                currentProgress = p
                applyProgress(p)
            }
            addEndListener { anim, canceled, _, _ ->
                if (springAnimation === anim) {
                    springAnimation = null
                }
                if (!canceled && isTransitioning) {
                    finishTransition()
                }
            }
        }
        springAnimation = spring
        spring.start()
    }

    private fun finishTransition() {
        val settledInSearch = targetSearch
        val callback = pendingSettledCallback
        pendingSettledCallback = null
        isTransitioning = false
        isScrubbingBack = false
        currentProgress = if (settledInSearch) 1f else 0f

        restorePillBackgrounds()
        morphPillView.clearRender()

        binding.topHeaderRow.isVisible = !settledInSearch
        binding.topSearchBarRow.isVisible = settledInSearch
        binding.artlistFilters.isVisible = !settledInSearch
        if (settledInSearch && !subFiltersKeptVisibleInSearch) {
            binding.artlistSubFilters.isVisible = false
        }

        resetHeaderRowTransforms()
        resetSearchBarRowTransforms()
        resetChromeRowsTransforms()
        resetFeedTransforms()
        binding.topScrollEdge.visualAnchorHeightPx = -1
        restoreScrollEdgeHairline()

        binding.artlistSearchPanel.isVisible = settledInSearch && participateLandingPanel
        panelBgDrawable.alpha = 255
        binding.artlistSearchPanel.alpha = 1f
        binding.artlistSearchPanel.translationY = 0f
        resetPanelChildrenTransforms()

        resetDockTransforms()
        binding.createDockGlass.isVisible = !settledInSearch && dockParticipates

        callback?.invoke()
    }

    private fun ensureScrollEdgeCoversFlight(initialVisualAnchorPx: Int): Boolean {
        val requiredAnchor = max(browseChromeHeightPx, searchChromeHeightPx)
        binding.topScrollEdge.visualAnchorHeightPx = initialVisualAnchorPx.coerceAtLeast(0)
        if (requiredAnchor > 0 && binding.topScrollEdge.anchorHeightPx < requiredAnchor) {
            binding.topScrollEdge.anchorHeightPx = requiredAnchor
            return true
        }
        return false
    }

    private fun captureGeometry() {
        val host = binding.topHeaderHost
        rectRelativeTo(binding.topSearchPill, host, browsePillRect)
        rectRelativeTo(binding.searchInputPill, host, searchPillRect)
        rectRelativeTo(binding.topSearchIcon, host, browseIconRect)
        rectRelativeTo(binding.searchLeadingIcon, host, searchIconRect)
        rectRelativeTo(binding.topSearchHint, host, browseHintRect)
        rectRelativeTo(binding.searchInputEdit, host, searchEditRect)

        browseHintWasVisible = binding.topSearchHint.isVisible
        browseBellWasVisible = binding.topBellHost.isVisible

        val chromeTopPad = binding.topChromeContainer.paddingTop
        val headerH = binding.topHeaderHost.height.takeIf { it > 0 } ?: context.dp(52)
        if (morphPillView.layoutParams != null && morphPillView.layoutParams.height != headerH) {
            morphPillView.layoutParams = morphPillView.layoutParams.apply { height = headerH }
        }

        val filtersH = binding.artlistFilters.height.coerceAtLeast(0)
        val subH = if (animateBrowseSubFilters) {
            binding.artlistSubFilters.height.takeIf { it > 0 } ?: browseSubFiltersInitialHeight
        } else {
            0
        }

        if (subFiltersKeptVisibleInSearch) {
            // Search Results mode: sub-filters stay visible in Search; only tabs collapse/unfurl.
            searchChromeHeightPx = chromeTopPad + headerH + subH
            browseChromeHeightPx = chromeTopPad + headerH + filtersH + subH
            filtersCollapseTravelPx = filtersH.coerceAtLeast(1)
        } else {
            // Search Landing mode: both tabs and visible sub-filters collapse/unfurl cleanly.
            val visibleSubH = (subH - initialSubFilterCollapsePx.roundToInt()).coerceAtLeast(0)
            searchChromeHeightPx = chromeTopPad + headerH
            browseChromeHeightPx = chromeTopPad + headerH + filtersH + visibleSubH
            filtersCollapseTravelPx = (filtersH + visibleSubH).coerceAtLeast(1)
        }
    }

    private fun applyProgress(p: Float) {
        val pClamped = p.coerceIn(0f, 1f)
        val entering = targetSearch && !isScrubbingBack
        val isRtl = binding.topHeaderHost.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val dir = if (isRtl) -1f else 1f

        // 1. Shared-element morphing pill capsule
        morphPillView.isVisible = true
        morphPillView.render(browsePillRect, searchPillRect, p, entering = entering, isRtl = isRtl)

        // 2. Single living magnifier icon gliding seamlessly between Browse and Search positions
        binding.topSearchIcon.alpha = 0f
        binding.searchLeadingIcon.alpha = 1f
        val iconDx = browseIconRect.centerX() - searchIconRect.centerX()
        val iconDy = browseIconRect.centerY() - searchIconRect.centerY()
        binding.searchLeadingIcon.translationX = iconDx * (1f - p)
        binding.searchLeadingIcon.translationY = iconDy * (1f - p)
        val baseIconScale = if (searchIconRect.width() > 0f && browseIconRect.width() > 0f) {
            browseIconRect.width() / searchIconRect.width()
        } else {
            17f / 18f
        }
        val iconScale = ArtlistSearchMotionMath.magnifierPulseScale(pClamped, baseIconScale)
        binding.searchLeadingIcon.scaleX = iconScale
        binding.searchLeadingIcon.scaleY = iconScale
        val iconTint = ColorUtils.blendARGB(
            mutedIconColor,
            accentIconColor,
            ArtlistSearchMotionMath.easeOutCubic(pClamped),
        )
        binding.searchLeadingIcon.imageTintList = ColorStateList.valueOf(iconTint)

        // 3. Browse hint glides smoothly with pill edge and clears before colliding with Search hint
        if (browseHintWasVisible) {
            val pillStartDelta = if (isRtl) {
                ArtlistSearchMotionMath.lerp(browsePillRect.right, searchPillRect.right, p) - browsePillRect.right
            } else {
                ArtlistSearchMotionMath.lerp(browsePillRect.left, searchPillRect.left, p) - browsePillRect.left
            }
            binding.topSearchHint.translationX = pillStartDelta * 0.72f
            setAlphaHwuiSafe(
                binding.topSearchHint,
                ArtlistSearchMotionMath.browseChromeVisibility(
                    p = pClamped,
                    entering = entering,
                    enterFadeEnd = 0.28f,
                    exitAppearStart = 0.52f,
                    exitAppearEnd = 0.08f,
                ),
            )
        }

        // 4. Search input text rides on the exact same horizontal track as the gliding magnifier
        // so the icon and leading character maintain a constant gap and never collide mid-flight.
        binding.searchInputEdit.translationX = iconDx * (1f - p)
        val editAlpha = ArtlistSearchMotionMath.searchChromeVisibility(
            p = pClamped,
            entering = entering,
            enterAppearStart = 0.26f,
            enterAppearEnd = 0.74f,
            exitFadeStart = 0.96f,
            exitFadeEnd = 0.58f,
        )
        setAlphaHwuiSafe(binding.searchInputEdit, editAlpha)
        if (binding.searchClearBtn.isVisible) {
            setAlphaHwuiSafe(binding.searchClearBtn, editAlpha)
            val clearScale = 0.78f + 0.22f * editAlpha
            binding.searchClearBtn.scaleX = clearScale
            binding.searchClearBtn.scaleY = clearScale
        }

        // 5. Flanking controls: back arrow & bell tuck smoothly outward; "取消" glides cleanly inward
        val backVis = ArtlistSearchMotionMath.browseChromeVisibility(
            p = pClamped,
            entering = entering,
            enterFadeEnd = 0.42f,
            exitAppearStart = 0.78f,
            exitAppearEnd = 0.12f,
        )
        setAlphaHwuiSafe(binding.navBackContainer, backVis)
        binding.navBackContainer.translationX = -dir * context.dpF(16f) * (1f - backVis)
        val backScale = 0.82f + 0.18f * backVis
        binding.navBackContainer.scaleX = backScale
        binding.navBackContainer.scaleY = backScale

        if (browseBellWasVisible) {
            val bellVis = ArtlistSearchMotionMath.browseChromeVisibility(
                p = pClamped,
                entering = entering,
                enterFadeEnd = 0.40f,
                exitAppearStart = 0.76f,
                exitAppearEnd = 0.12f,
            )
            setAlphaHwuiSafe(binding.topBellHost, bellVis)
            binding.topBellHost.translationX = dir * context.dpF(16f) * (1f - bellVis)
            val bellScale = 0.82f + 0.18f * bellVis
            binding.topBellHost.scaleX = bellScale
            binding.topBellHost.scaleY = bellScale
        }

        val cancelT = ArtlistSearchMotionMath.searchChromeVisibility(
            p = pClamped,
            entering = entering,
            enterAppearStart = 0.24f,
            enterAppearEnd = 0.78f,
            exitFadeStart = 0.96f,
            exitFadeEnd = 0.56f,
        )
        setAlphaHwuiSafe(binding.searchCancelBtn, cancelT)
        binding.searchCancelBtn.translationX = dir * context.dpF(22f) * (1f - p)
        val cancelScale = 0.88f + 0.12f * cancelT
        binding.searchCancelBtn.scaleX = cancelScale
        binding.searchCancelBtn.scaleY = cancelScale

        // 6. Tab bar & sub-filter row: crisp short-travel glide + staggered direction-aware unfurl.
        val filtersVis = ArtlistSearchMotionMath.browseChromeVisibility(
            p = pClamped,
            entering = entering,
            enterFadeEnd = 0.44f,
            exitAppearStart = 0.92f,
            exitAppearEnd = 0.18f,
        )
        binding.artlistFilters.clipBounds = null
        setAlphaHwuiSafe(binding.artlistFilters, filtersVis)
        binding.artlistFilters.translationY = -context.dpF(16f) * (1f - filtersVis)

        if (animateBrowseSubFilters && binding.artlistSubFilters.isVisible) {
            binding.artlistSubFilters.clipBounds = null
            if (subFiltersKeptVisibleInSearch) {
                setAlphaHwuiSafe(binding.artlistSubFilters, 1f)
                binding.artlistSubFilters.translationY = -filtersCollapseTravelPx * pClamped
            } else {
                val baseAlpha = if (browseSubFiltersInitialHeight > 0) {
                    (1f - (initialSubFilterCollapsePx / browseSubFiltersInitialHeight.toFloat()) * 1.15f).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val subVis = ArtlistSearchMotionMath.browseChromeVisibility(
                    p = pClamped,
                    entering = entering,
                    enterFadeEnd = 0.36f,
                    exitAppearStart = 0.84f,
                    exitAppearEnd = 0.12f,
                )
                setAlphaHwuiSafe(binding.artlistSubFilters, baseAlpha * subVis)
                binding.artlistSubFilters.translationY = -(initialSubFilterCollapsePx + context.dpF(20f) * (1f - subVis))
            }
        }

        val visualChromeH = ArtlistSearchMotionMath.lerp(
            browseChromeHeightPx.toFloat(),
            searchChromeHeightPx.toFloat(),
            pClamped,
        ).roundToInt().coerceAtLeast(0)
        binding.topScrollEdge.visualAnchorHeightPx = visualChromeH
        if (savedScrollEdgeHairlineAlpha >= 0f) {
            binding.topScrollEdge.hairlineAlpha = savedScrollEdgeHairlineAlpha *
                ArtlistSearchMotionMath.chromeHairlineMultiplier(
                    p = pClamped,
                    keepInSearch = subFiltersKeptVisibleInSearch,
                )
        }

        // 7. Spatial Z-depth stage motion on Enter, and silky staggered card cascade on Browse return.
        val feedRoot = binding.feedRoot.root
        if (staggerBrowseCardsOnExit && animatedBrowseCards.isNotEmpty()) {
            feedRoot.scaleX = 1f
            feedRoot.scaleY = 1f
            feedRoot.translationY = 0f
            feedRoot.alpha = 1f
            applyStaggeredBrowseCardsExit(pClamped)
        } else {
            if (feedRoot.width > 0) {
                feedRoot.pivotX = feedRoot.width * 0.5f
                feedRoot.pivotY = min(browseChromeHeightPx.toFloat(), feedRoot.height * 0.45f)
            }
            if (participateLandingPanel) {
                val depthT = if (entering) pClamped else ArtlistSearchMotionMath.segmentProgress(pClamped, 0.06f, 0.88f)
                val depthScale = 1f - 0.032f * depthT
                feedRoot.scaleX = depthScale
                feedRoot.scaleY = depthScale
                feedRoot.translationY = -context.dpF(8f) * depthT
                feedRoot.alpha = 1f
            } else {
                val exitT = ArtlistSearchMotionMath.segmentProgress(pClamped, 0.06f, 0.88f)
                val exitScale = 1f - 0.020f * exitT
                feedRoot.scaleX = exitScale
                feedRoot.scaleY = exitScale
                feedRoot.translationY = context.dpF(8f) * exitT
                feedRoot.alpha = 1f
            }
        }

        // 8. Asymmetric Search Discovery Veil + Staggered spring cascade on prompt card & history chips
        if (participateLandingPanel && binding.artlistSearchPanel.isVisible) {
            val veilAlpha = ArtlistSearchMotionMath.asymmetricVeilAlpha(pClamped, entering = entering)
            panelBgDrawable.alpha = (veilAlpha * 255f).roundToInt().coerceIn(0, 255)
            binding.artlistSearchPanel.alpha = 1f
            applyStaggeredPanelChildren(p, pClamped, entering)
        }

        // 9. Floating Liquid Glass Create Dock ("+ 创建画单") buoyant tuck-away / spring-back
        if (dockParticipates) {
            val dockVis = ArtlistSearchMotionMath.browseChromeVisibility(
                p = pClamped,
                entering = entering,
                enterFadeEnd = 0.38f,
                exitAppearStart = 0.72f,
                exitAppearEnd = 0.08f,
            )
            binding.createDockGlass.isVisible = dockVis > 0.005f
            binding.createDockGlass.alpha = dockVis
            binding.createDockGlass.translationY = context.dpF(24f) * (1f - dockVis)
            val dockScale = 0.86f + 0.14f * dockVis
            binding.createDockGlass.scaleX = dockScale
            binding.createDockGlass.scaleY = dockScale
        }
    }

    private fun captureVisibleBrowseCards() {
        resetAnimatedBrowseCards()
        val listView = binding.feedRoot.feedListView
        val count = listView.childCount
        if (count <= 0) return
        val visible = ArrayList<View>(count)
        for (i in 0 until count) {
            val child = listView.getChildAt(i) ?: continue
            if (child.isVisible && child.height > 0) {
                visible.add(child)
            }
        }
        visible.sortBy { it.top }
        val limit = min(visible.size, ArtlistSearchMotionMath.MAX_BROWSE_CARD_STAGGER + 1)
        for (i in 0 until limit) {
            animatedBrowseCards.add(visible[i])
        }
    }

    private fun applyStaggeredBrowseCardsExit(pClamped: Float) {
        val baseTravel = context.dpF(24f)
        val stepTravel = context.dpF(8f)
        for (i in animatedBrowseCards.indices) {
            val card = animatedBrowseCards[i]
            val alpha = ArtlistSearchMotionMath.browseCardExitAlpha(pClamped, cardIndex = i)
            val offsetFactor = ArtlistSearchMotionMath.browseCardExitOffsetFactor(pClamped, cardIndex = i)
            if (card.width > 0) {
                card.pivotX = card.width * 0.5f
                card.pivotY = 0f
            }
            setAlphaHwuiSafe(card, alpha)
            card.translationY = (baseTravel + i * stepTravel) * offsetFactor
            val scale = 0.962f + 0.038f * (1f - offsetFactor)
            card.scaleX = scale
            card.scaleY = scale
        }
    }

    private fun resetAnimatedBrowseCards() {
        for (i in animatedBrowseCards.indices) {
            resetSingleView(animatedBrowseCards[i])
        }
        animatedBrowseCards.clear()
    }

    private fun captureScrollEdgeHairline() {
        if (savedScrollEdgeHairlineAlpha < 0f) {
            savedScrollEdgeHairlineAlpha = binding.topScrollEdge.hairlineAlpha
        }
    }

    private fun restoreScrollEdgeHairline() {
        if (savedScrollEdgeHairlineAlpha >= 0f) {
            binding.topScrollEdge.hairlineAlpha = savedScrollEdgeHairlineAlpha
            savedScrollEdgeHairlineAlpha = -1f
        }
    }

    private fun applyStaggeredPanelChildren(p: Float, pClamped: Float, entering: Boolean) {
        val inner = binding.artlistSearchPanelInner
        var slot = 0
        for (i in 0 until inner.childCount) {
            val child = inner.getChildAt(i)
            if (child is ArtlistWrapLayout) {
                // Micro-stagger individual recent search history chips for an expressive wave.
                for (c in 0 until child.childCount) {
                    val chip = child.getChildAt(c)
                    applyPanelItemPose(
                        view = chip,
                        p = p,
                        pClamped = pClamped,
                        entering = entering,
                        slot = slot,
                        maxOffsetPx = context.dpF(16f),
                        scaleFrom = 0.90f,
                    )
                    slot++
                }
            } else {
                val maxOffset = if (slot == 0) context.dpF(24f) else context.dpF(20f)
                val scaleFrom = if (slot == 0) 0.955f else 0.97f
                applyPanelItemPose(
                    view = child,
                    p = p,
                    pClamped = pClamped,
                    entering = entering,
                    slot = slot,
                    maxOffsetPx = maxOffset,
                    scaleFrom = scaleFrom,
                )
                slot++
            }
        }
    }

    private fun applyPanelItemPose(
        view: View,
        p: Float,
        pClamped: Float,
        entering: Boolean,
        slot: Int,
        maxOffsetPx: Float,
        scaleFrom: Float,
    ) {
        val alpha = ArtlistSearchMotionMath.asymmetricPanelContentAlpha(pClamped, entering = entering, staggerIndex = slot)
        val offsetFactor = ArtlistSearchMotionMath.panelChildOffsetFactor(p, entering = entering, staggerIndex = slot)
        setAlphaHwuiSafe(view, alpha)
        view.translationY = maxOffsetPx * offsetFactor
        val clampedScaleProgress = (1f - offsetFactor.coerceIn(0f, 1f))
        val scale = scaleFrom + (1f - scaleFrom) * clampedScaleProgress
        view.scaleX = scale
        view.scaleY = scale
    }

    /**
     * When a View transitions `GONE -> VISIBLE` and starts at `alpha == 0f` before its first draw,
     * HWUI skips recording its display list into the parent `RenderNode`; subsequent render-thread
     * `setAlpha()` calls alone do not re-record the parent until invalidated. Invalidating the view
     * and its parent on `0 -> >0` guarantees immediate first-frame rendering.
     */
    private fun setAlphaHwuiSafe(view: View, nextAlpha: Float) {
        val clamped = nextAlpha.coerceIn(0f, 1f)
        val wasZero = view.alpha <= 0.001f
        view.alpha = clamped
        if (wasZero && clamped > 0.001f) {
            view.invalidate()
            (view.parent as? View)?.invalidate()
        }
    }

    private fun animatePanelChildrenQuickReveal() {
        val inner = binding.artlistSearchPanelInner
        val interp = FastOutSlowInInterpolator()
        var slot = 0
        for (i in 0 until inner.childCount) {
            val child = inner.getChildAt(i)
            if (child is ArtlistWrapLayout) {
                for (c in 0 until child.childCount) {
                    animateSingleQuickReveal(child.getChildAt(c), slot, context.dpF(12f), 0.94f, interp)
                    slot++
                }
            } else {
                animateSingleQuickReveal(child, slot, context.dpF(16f), 0.97f, interp)
                slot++
            }
        }
    }

    private fun animateSingleQuickReveal(
        view: View,
        slot: Int,
        offsetPx: Float,
        scaleFrom: Float,
        interpolator: FastOutSlowInInterpolator,
    ) {
        val clampedSlot = slot.coerceAtMost(ArtlistSearchMotionMath.MAX_STAGGER_SLOTS)
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = offsetPx
        view.scaleX = scaleFrom
        view.scaleY = scaleFrom
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(clampedSlot * 24L)
            .setDuration(240L)
            .setInterpolator(interpolator)
            .start()
    }

    private fun setInteractiveTargetForFlight(entering: Boolean) {
        // Keep the active destination control tappable mid-flight for instant interruption.
        binding.searchInputEdit.isClickable = entering
        binding.searchInputEdit.isFocusableInTouchMode = entering
        binding.searchCancelBtn.isClickable = entering
        binding.topSearchContainer.isClickable = !entering
    }

    private fun detachPillBackgrounds() {
        if (pillBackgroundsDetached) return
        savedBrowsePillBg = binding.topSearchPill.background
        savedSearchPillBg = binding.searchInputPill.background
        binding.topSearchPill.background = null
        binding.searchInputPill.background = null
        pillBackgroundsDetached = true
    }

    private fun restorePillBackgrounds() {
        if (!pillBackgroundsDetached) return
        savedBrowsePillBg?.let { binding.topSearchPill.background = it }
        savedSearchPillBg?.let { binding.searchInputPill.background = it }
        savedBrowsePillBg = null
        savedSearchPillBg = null
        pillBackgroundsDetached = false
    }

    private fun resetHeaderRowTransforms() {
        binding.navBackContainer.alpha = 1f
        binding.navBackContainer.translationX = 0f
        binding.navBackContainer.scaleX = 1f
        binding.navBackContainer.scaleY = 1f

        binding.topBellHost.alpha = 1f
        binding.topBellHost.translationX = 0f
        binding.topBellHost.scaleX = 1f
        binding.topBellHost.scaleY = 1f

        binding.topSearchIcon.alpha = 1f
        binding.topSearchHint.alpha = 1f
        binding.topSearchHint.translationX = 0f
        binding.topSearchContainer.isClickable = true
    }

    private fun resetSearchBarRowTransforms() {
        binding.searchLeadingIcon.alpha = 1f
        binding.searchLeadingIcon.translationX = 0f
        binding.searchLeadingIcon.translationY = 0f
        binding.searchLeadingIcon.scaleX = 1f
        binding.searchLeadingIcon.scaleY = 1f
        binding.searchLeadingIcon.imageTintList = ColorStateList.valueOf(accentIconColor)

        binding.searchInputEdit.alpha = 1f
        binding.searchInputEdit.translationX = 0f
        binding.searchInputEdit.isClickable = true
        binding.searchInputEdit.isFocusableInTouchMode = true

        binding.searchClearBtn.alpha = 1f
        binding.searchClearBtn.scaleX = 1f
        binding.searchClearBtn.scaleY = 1f

        binding.searchCancelBtn.alpha = 1f
        binding.searchCancelBtn.translationX = 0f
        binding.searchCancelBtn.scaleX = 1f
        binding.searchCancelBtn.scaleY = 1f
        binding.searchCancelBtn.isClickable = true
    }

    private fun resetChromeRowsTransforms() {
        binding.artlistFilters.alpha = 1f
        binding.artlistFilters.translationY = 0f
        binding.artlistFilters.clipBounds = null

        binding.artlistSubFilters.alpha = 1f
        binding.artlistSubFilters.translationY = 0f
        binding.artlistSubFilters.clipBounds = null
    }

    private fun resetFeedTransforms() {
        val feedRoot = binding.feedRoot.root
        feedRoot.alpha = 1f
        feedRoot.scaleX = 1f
        feedRoot.scaleY = 1f
        feedRoot.translationY = 0f
        staggerBrowseCardsOnExit = false
        resetAnimatedBrowseCards()
    }

    private fun resetDockTransforms() {
        binding.createDockGlass.alpha = 1f
        binding.createDockGlass.translationY = 0f
        binding.createDockGlass.scaleX = 1f
        binding.createDockGlass.scaleY = 1f
    }

    private fun resetPanelChildrenTransforms() {
        cancelPanelChildrenAnimators()
        val inner = binding.artlistSearchPanelInner
        for (i in 0 until inner.childCount) {
            val child = inner.getChildAt(i)
            resetSingleView(child)
            if (child is ArtlistWrapLayout) {
                for (c in 0 until child.childCount) {
                    resetSingleView(child.getChildAt(c))
                }
            }
        }
    }

    private fun cancelPanelChildrenAnimators() {
        val inner = binding.artlistSearchPanelInner
        for (i in 0 until inner.childCount) {
            val child = inner.getChildAt(i)
            child.animate().cancel()
            if (child is ArtlistWrapLayout) {
                for (c in 0 until child.childCount) {
                    child.getChildAt(c).animate().cancel()
                }
            }
        }
    }

    private fun resetSingleView(view: View) {
        view.alpha = 1f
        view.translationY = 0f
        view.scaleX = 1f
        view.scaleY = 1f
    }

    private fun cancelRunningMotion(restoreSteadyState: Boolean) {
        cancelPendingPreDraw()
        springAnimation?.cancel()
        springAnimation = null
        secondaryLandingAnimator?.animate()?.cancel()
        secondaryLandingAnimator = null
        pendingLandingHide = false
        if (restoreSteadyState) {
            resetFeedTransforms()
            restoreScrollEdgeHairline()
            binding.topScrollEdge.visualAnchorHeightPx = -1
            restorePillBackgrounds()
            morphPillView.clearRender()
        }
    }

    private fun cancelPendingPreDraw() {
        pendingPreDrawListener?.let { listener ->
            val vto = binding.root.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(listener)
        }
        pendingPreDrawListener = null
    }

    companion object {
        internal fun rectRelativeTo(descendant: View, ancestor: ViewGroup, out: RectF) {
            var left = descendant.left.toFloat()
            var top = descendant.top.toFloat()
            var current = descendant.parent
            while (current is View && current !== ancestor) {
                left += current.left
                top += current.top
                current = current.parent
            }
            out.set(left, top, left + descendant.width, top + descendant.height)
        }
    }
}
