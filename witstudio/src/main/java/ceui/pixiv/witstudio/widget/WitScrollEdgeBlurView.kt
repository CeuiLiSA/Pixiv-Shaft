package ceui.pixiv.witstudio.widget

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.withStyledAttributes
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.R
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.widget.internal.WitLiquidGlassBackend
import ceui.pixiv.witstudio.widget.internal.WitLiquidGlassBackdrop
import ceui.pixiv.witstudio.widget.internal.WitLiquidGlassBudget
import ceui.pixiv.witstudio.widget.internal.WitScrollEdgeCurve
import ceui.pixiv.witstudio.widget.internal.WitScrollEdgeHardRenderer
import ceui.pixiv.witstudio.widget.internal.WitScrollEdgeRenderer
import ceui.pixiv.witstudio.widget.internal.WitScrollEdgeStandardRenderer
import ceui.pixiv.witstudio.widget.internal.WitScrollEdgeUltraRenderer
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pixel-calibrated iOS 26 `UIScrollEdgeEffect` (`.soft` style) progressive edge blur view.
 *
 * Add as a direct sibling above the scrolling content child inside a [WitLiquidGlassLayout] or
 * [WitLiquidGlassCoordinatorLayout], and place floating navigation chrome (title bar, buttons,
 * tabs) above this view so foreground chrome stays razor-sharp while scrolling content melts
 * smoothly into progressive Gaussian blur and a borderless atmospheric veil.
 *
 * Rendering tiers (automatically synced with [WitLiquidGlassQuality]):
 * - [WitLiquidGlassQuality.ULTRA] (API 33+): 4-level hardware Gaussian pyramid + AGSL per-pixel
 *   continuous variable-radius progressive blur, vibrancy preservation, luminance-adaptive veil,
 *   and IGN OLED anti-banding dithering.
 * - [WitLiquidGlassQuality.STANDARD] (API 31+): lightweight downscaled HWUI Gaussian blur masked
 *   by a smooth multi-stop vertical alpha curve + soft veil.
 * - [WitLiquidGlassQuality.NONE] / API < 31 / low-RAM / software canvas: zero-GPU smooth eased
 *   gradient fallback preserving floating header legibility without any hard divider line.
 */
public class WitScrollEdgeBlurView @JvmOverloads public constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    public enum class Edge {
        TOP,
        BOTTOM,
    }

    public enum class Style {
        /** Borderless progressive variable-radius blur (`UIScrollEdgeEffect.Style.soft`). */
        SOFT,

        /** Uniform frosted chrome bar + adaptive hairline edge (`UIScrollEdgeEffect.Style.hard`). */
        HARD,
    }

    public var edge: Edge = Edge.TOP
        set(value) {
            if (field == value) return
            field = value
            invalidateOptics()
            (parent as? View)?.invalidate()
        }

    public var style: Style = Style.SOFT
        set(value) {
            if (field == value) return
            field = value
            if (Build.VERSION.SDK_INT >= 31) {
                discardRenderer()
            }
            invalidateOptics()
            requestLayout()
            (parent as? View)?.invalidate()
        }

    /**
     * Visibility multiplier (`0..1`) for the bottom/top hairline drawn by [Style.HARD]. Useful
     * when transitioning a collapsing chrome header so the hairline fades cleanly instead of
     * sweeping across a tab row.
     */
    public var hairlineAlpha: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            if (style == Style.HARD) {
                invalidateOpticsLocalOnly()
            }
        }

    /**
     * Protected chrome height (px) from the active edge (for example `statusBarHeight` for
     * status-bar-only intrusion, or `statusBarHeight + headerBarHeight` for a floating top bar).
     * When `layout_height="wrap_content"`, this view automatically measures to
     * `anchorHeightPx + ceil(featherHeightDp * density)`.
     */
    public var anchorHeightPx: Int = 0
        set(value) {
            val clamped = value.coerceAtLeast(0)
            if (field == clamped) return
            field = clamped
            invalidateOptics()
            requestLayout()
        }

    /**
     * Optional animated visible anchor height (px) inside the already laid-out bounds
     * (`< 0` follows [anchorHeightPx]). Updating this during scroll-driven chrome collapse or
     * expansion adjusts the optical blur & veil span with **zero** `requestLayout()` passes and
     * **zero** RenderNode FBO reallocations.
     */
    public var visualAnchorHeightPx: Int = -1
        set(value) {
            val normalized = if (value < 0) -1 else value
            if (field == normalized) return
            val previous = field
            field = normalized
            val hardZeroFlipped = style == Style.HARD &&
                ((if (previous >= 0) previous else anchorHeightPx) <= 0) !=
                ((if (normalized >= 0) normalized else anchorHeightPx) <= 0)
            val softCropFlipped = style == Style.SOFT && (previous < 0) != (normalized < 0)
            if (hardZeroFlipped || softCropFlipped) {
                invalidateOptics()
                (parent as? View)?.invalidate()
            } else {
                invalidateOpticsLocalOnly()
            }
        }

    /** Soft melt-out tail length (dp) below [anchorHeightPx] where blur & veil dissolve to zero. */
    public var featherHeightDp: Float = WitScrollEdgeCurve.DEFAULT_FEATHER_DP
        set(value) {
            val clamped = value.coerceIn(4f, 120f)
            if (field == clamped) return
            field = clamped
            invalidateOptics()
            requestLayout()
        }

    /** Peak Gaussian blur radius (dp) reached at the screen edge in [WitLiquidGlassQuality.ULTRA]. */
    public var maxBlurRadiusDp: Float = WitScrollEdgeCurve.DEFAULT_MAX_BLUR_DP
        set(value) {
            val clamped = value.coerceIn(WitScrollEdgeCurve.MIN_BLUR_DP, WitScrollEdgeCurve.MAX_BLUR_DP)
            if (field == clamped) return
            field = clamped
            invalidateOptics()
            (parent as? View)?.invalidate()
        }

    /**
     * Optional explicit surface color blended by the soft veil (`null` resolves `wit_bg` for the
     * current theme polarity).
     */
    @get:ColorInt
    @setparam:ColorInt
    public var scrimColor: Int? = null
        set(value) {
            if (field == value) return
            field = value
            invalidateOpticsLocalOnly()
        }

    /** Overall strength multiplier (`0..1`) applied to the soft surface veil. */
    public var scrimStrength: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidateOpticsLocalOnly()
        }

    public var tone: WitLiquidGlassView.Tone = WitLiquidGlassView.Tone.THEME
        set(value) {
            if (field == value) return
            field = value
            invalidateOpticsLocalOnly()
        }

    /**
     * Explicit rendering quality override; `null` inherits the parent [WitLiquidGlassHost.quality]
     * or [WitLiquidGlassQuality.defaultQuality].
     */
    public var quality: WitLiquidGlassQuality? = null
        set(value) {
            if (field == value) return
            field = value
            if (Build.VERSION.SDK_INT >= 31) {
                discardRenderer()
            }
            invalidateOptics()
            (parent as? View)?.invalidate()
        }

    /**
     * When live blur is inactive ([WitLiquidGlassQuality.NONE], API < 31, low RAM, or software
     * canvas), `true` keeps the fallback gradient near-opaque across [anchorHeightPx] so floating
     * header text remains crisp over unblurred scrolling content; `false` renders a lighter
     * translucent status-bar scrim.
     */
    public var isOpaqueHeaderFallback: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidateOptics()
        }

    public val effectiveQuality: WitLiquidGlassQuality
        get() = quality ?: (parent as? WitLiquidGlassHost)?.quality ?: WitLiquidGlassQuality.defaultQuality

    private var palette = V3Palette.from(context)
    private val isDark: Boolean
        get() = when (tone) {
            WitLiquidGlassView.Tone.THEME -> palette.isDark
            WitLiquidGlassView.Tone.LIGHT -> false
            WitLiquidGlassView.Tone.DARK -> true
        }
    private val density: Float get() = resources.displayMetrics.density
    private val featherHeightPx: Float get() = ceil(featherHeightDp * density)

    private var renderer: WitScrollEdgeRenderer? = null
    private var lastCanvasEdge: Int = 4096
    private var liveOpticsDirty: Boolean = true
    private var fallbackOpticsDirty: Boolean = true
    private var suppressNextHostInvalidate: Boolean = false

    // Cached PatchPlan eliminating 2-3x per-frame allocations at 120Hz scroll.
    private var cachedPatchW: Int = -1
    private var cachedPatchH: Int = -1
    private var cachedPatchDensity: Float = -1f
    private var cachedPatchCanvasEdge: Int = -1
    private var cachedPatchQuality: WitLiquidGlassQuality? = null
    private var cachedPatchStyle: Style? = null
    private var cachedPatchMaxBlurDp: Float = -1f
    private var cachedPatchHardActive: Boolean = false
    private var cachedPatchInnerCrop: Boolean = true
    private var cachedPatchRefractionAvailable: Boolean = true
    private var cachedPatchPlan: WitLiquidGlassBudget.PatchPlan? = null

    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackHairlinePaint = Paint()
    private var fallbackShader: LinearGradient? = null

    internal val hasLiveBackdrop: Boolean
        get() = Build.VERSION.SDK_INT >= 31 && renderer?.hasBackdrop == true

    internal fun consumeSkipHostInvalidate(): Boolean {
        if (!suppressNextHostInvalidate) return false
        suppressNextHostInvalidate = false
        return true
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO

        context.withStyledAttributes(attrs, R.styleable.WitScrollEdgeBlurView, defStyleAttr) {
            edge = Edge.entries.getOrElse(getInt(R.styleable.WitScrollEdgeBlurView_wit_scrollEdge, 0)) { Edge.TOP }
            style = Style.entries.getOrElse(getInt(R.styleable.WitScrollEdgeBlurView_wit_scrollEdgeStyle, 0)) { Style.SOFT }
            anchorHeightPx = getDimensionPixelSize(R.styleable.WitScrollEdgeBlurView_wit_edgeAnchorHeight, 0)
            featherHeightDp = getDimension(
                R.styleable.WitScrollEdgeBlurView_wit_edgeFeatherHeight,
                WitScrollEdgeCurve.DEFAULT_FEATHER_DP * density,
            ) / density
            maxBlurRadiusDp = getDimension(
                R.styleable.WitScrollEdgeBlurView_wit_edgeMaxBlurRadius,
                WitScrollEdgeCurve.DEFAULT_MAX_BLUR_DP * density,
            ) / density
            if (hasValue(R.styleable.WitScrollEdgeBlurView_wit_edgeScrimColor)) {
                scrimColor = getColor(R.styleable.WitScrollEdgeBlurView_wit_edgeScrimColor, Color.TRANSPARENT)
            }
            scrimStrength = getFloat(R.styleable.WitScrollEdgeBlurView_wit_edgeScrimStrength, 1f)
            isOpaqueHeaderFallback = getBoolean(
                R.styleable.WitScrollEdgeBlurView_wit_edgeOpaqueHeaderFallback,
                true,
            )
            tone = WitLiquidGlassView.Tone.entries.getOrElse(
                getInt(R.styleable.WitScrollEdgeBlurView_wit_glassTone, 0),
            ) { WitLiquidGlassView.Tone.THEME }
            val qIdx = getInt(R.styleable.WitScrollEdgeBlurView_wit_glassQuality, -1)
            if (qIdx >= 0) {
                quality = WitLiquidGlassQuality.fromOrdinal(qIdx)
            }
        }
    }

    /** Convenience helper for setting [anchorHeightPx] in dp. */
    public fun setAnchorHeightDp(dp: Float) {
        anchorHeightPx = ceil(dp.coerceAtLeast(0f) * density).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = if (style == Style.HARD) {
            anchorHeightPx.coerceAtLeast(0)
        } else {
            (anchorHeightPx + featherHeightPx.toInt()).coerceAtLeast(0)
        }
        val measuredW = getDefaultSize(suggestedMinimumWidth, widthMeasureSpec)
        val measuredH = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(measuredW, measuredH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateOptics()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        palette = V3Palette.from(context)
        invalidateOptics()
    }

    internal fun planPatch(canvasEdge: Int): WitLiquidGlassBudget.PatchPlan {
        lastCanvasEdge = canvasEdge
        val q = effectiveQuality
        val w = width
        val h = height
        if (!q.isLiveEnabled || w <= 0 || h <= 0) {
            return EMPTY_PATCH_PLAN
        }
        val activeHard = if (style == Style.HARD) {
            (if (visualAnchorHeightPx >= 0) visualAnchorHeightPx else anchorHeightPx) > 0
        } else {
            true
        }
        if (style == Style.HARD && !activeHard) {
            return EMPTY_PATCH_PLAN
        }
        val d = density
        val allowInnerCrop = visualAnchorHeightPx < 0
        val refractionAvailable = WitLiquidGlassBackend.REFRACTION.available
        val cached = cachedPatchPlan
        if (cached != null &&
            cachedPatchW == w &&
            cachedPatchH == h &&
            cachedPatchDensity == d &&
            cachedPatchCanvasEdge == canvasEdge &&
            cachedPatchQuality == q &&
            cachedPatchStyle == style &&
            cachedPatchMaxBlurDp == maxBlurRadiusDp &&
            cachedPatchHardActive == activeHard &&
            cachedPatchInnerCrop == allowInnerCrop &&
            cachedPatchRefractionAvailable == refractionAvailable
        ) {
            return cached
        }

        val computed = if (style == Style.HARD) {
            val hardPlan = WitScrollEdgeCurve.planHardPass(
                width = w,
                height = h,
                density = d,
                canvasEdge = canvasEdge,
                maxBlurDp = maxBlurRadiusDp,
            )
            WitLiquidGlassBudget.PatchPlan(hardPlan?.pixels ?: 0L, 1f)
        } else {
            val ultra = q == WitLiquidGlassQuality.ULTRA && Build.VERSION.SDK_INT >= 33 && refractionAvailable
            val plan = WitScrollEdgeCurve.planPyramid(
                width = w,
                height = h,
                density = d,
                canvasEdge = canvasEdge,
                ultra = ultra,
                maxBlurDp = maxBlurRadiusDp,
                allowInnerCrop = allowInnerCrop,
            )
            WitLiquidGlassBudget.PatchPlan(plan.totalPixels, 1f)
        }
        cachedPatchW = w
        cachedPatchH = h
        cachedPatchDensity = d
        cachedPatchCanvasEdge = canvasEdge
        cachedPatchQuality = q
        cachedPatchStyle = style
        cachedPatchMaxBlurDp = maxBlurRadiusDp
        cachedPatchHardActive = activeHard
        cachedPatchInnerCrop = allowInnerCrop
        cachedPatchRefractionAvailable = refractionAvailable
        cachedPatchPlan = computed
        return computed
    }

    internal fun onHostQualityChanged() {
        if (quality != null) return
        if (Build.VERSION.SDK_INT >= 31) {
            discardRenderer()
        }
        invalidateOptics()
    }

    @RequiresApi(31)
    internal fun updateBackdrop(
        backdrop: WitLiquidGlassBackdrop?,
        parentScrollX: Int,
        parentScrollY: Int,
        renderScale: Float = 1f,
    ) {
        if (backdrop == null || !effectiveQuality.isLiveEnabled || !WitLiquidGlassBackend.BACKDROP.available) {
            discardRenderer()
            return
        }
        if (renderer?.backend?.available == false) discardRenderer()
        val wantUltra = effectiveQuality == WitLiquidGlassQuality.ULTRA && Build.VERSION.SDK_INT >= 33 &&
            WitLiquidGlassBackend.REFRACTION.available
        val wantHard = style == Style.HARD
        val wantRuntimeStd = !wantHard && !wantUltra && Build.VERSION.SDK_INT >= 33 &&
            WitLiquidGlassBackend.REFRACTION.available
        val rendererMatches = when (val r = renderer) {
            null -> true
            is WitScrollEdgeHardRenderer -> wantHard && r.useUltraShader == wantUltra
            is WitScrollEdgeUltraRenderer -> !wantHard && wantUltra
            is WitScrollEdgeStandardRenderer -> !wantHard && !wantUltra && r.useRuntimeMask == wantRuntimeStd
            else -> false
        }
        if (!rendererMatches) {
            discardRenderer()
        }
        val current = renderer ?: createRenderer(wantHard, wantUltra, wantRuntimeStd)?.also {
            renderer = it
            liveOpticsDirty = true
        } ?: return

        val hadBackdrop = current.hasBackdrop
        val changed = WitLiquidGlassBackend.BACKDROP.attempt {
            current.updateBackdrop(
                view = this,
                backdrop = backdrop,
                parentScrollX = parentScrollX,
                parentScrollY = parentScrollY,
                density = density,
                canvasEdge = lastCanvasEdge,
                maxBlurDp = maxBlurRadiusDp,
                isTopEdge = edge == Edge.TOP,
                allowInnerCrop = visualAnchorHeightPx < 0,
            )
        }
        if (changed == null) {
            discardRenderer()
        } else if (changed) {
            invalidateOptics()
        } else if (hadBackdrop != current.hasBackdrop) {
            invalidate()
        }
    }

    @RequiresApi(31)
    private fun createRenderer(hard: Boolean, ultra: Boolean, runtimeStd: Boolean): WitScrollEdgeRenderer? {
        if (hard) {
            if (ultra && Build.VERSION.SDK_INT >= 33) {
                WitLiquidGlassBackend.REFRACTION.attempt { WitScrollEdgeHardRenderer(useUltraShader = true) }
                    ?.let { return it }
            }
            return WitLiquidGlassBackend.BACKDROP.attempt { WitScrollEdgeHardRenderer(useUltraShader = false) }
        }
        if (ultra && Build.VERSION.SDK_INT >= 33) {
            WitLiquidGlassBackend.REFRACTION.attempt { WitScrollEdgeUltraRenderer() }?.let { return it }
        }
        if (runtimeStd && Build.VERSION.SDK_INT >= 33) {
            WitLiquidGlassBackend.REFRACTION.attempt { WitScrollEdgeStandardRenderer(useRuntimeMask = true) }
                ?.let { return it }
        }
        return WitLiquidGlassBackend.BACKDROP.attempt { WitScrollEdgeStandardRenderer(useRuntimeMask = false) }
    }

    @RequiresApi(31)
    private fun discardRenderer() {
        val current = renderer ?: return
        renderer = null
        if (current.clearBackdrop()) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val resolvedScrim = resolveScrimColor()
        val dark = isDark
        val isTop = edge == Edge.TOP
        val isHard = style == Style.HARD
        val effectiveFeather = if (isHard) 0f else featherHeightPx.coerceIn(1f, h.toFloat())
        val rawAnchor = if (visualAnchorHeightPx >= 0) visualAnchorHeightPx else anchorHeightPx
        val effectiveAnchor = if (isHard) {
            rawAnchor.toFloat().coerceIn(0f, h.toFloat())
        } else {
            rawAnchor.toFloat().coerceIn(0f, (h.toFloat() - effectiveFeather).coerceAtLeast(0f))
        }

        if (Build.VERSION.SDK_INT >= 31 && isHardwareAccelerated && canvas.isHardwareAccelerated &&
            effectiveQuality.isLiveEnabled
        ) {
            val current = renderer
            if (current != null && current.hasBackdrop) {
                val drawn = current.backend.attempt {
                    if (liveOpticsDirty) {
                        current.updateOptics(
                            width = w,
                            height = h,
                            anchorHeightPx = effectiveAnchor,
                            featherHeightPx = effectiveFeather,
                            density = density,
                            isDark = dark,
                            isTopEdge = isTop,
                            scrimColor = resolvedScrim,
                            scrimStrength = scrimStrength,
                            hairlineAlpha = hairlineAlpha,
                        )
                        liveOpticsDirty = false
                    }
                    current.draw(canvas, w, h)
                }
                if (drawn != null) return
                discardRenderer()
            }
        }

        if (isHard) {
            drawHardFallback(canvas, w.toFloat(), h.toFloat(), effectiveAnchor, dark, isTop, resolvedScrim)
            return
        }

        if (fallbackOpticsDirty || fallbackShader == null) {
            rebuildFallbackShader(h, effectiveAnchor, effectiveFeather, dark, isTop, resolvedScrim)
            fallbackOpticsDirty = false
        }
        val shader = fallbackShader ?: return
        fallbackPaint.shader = shader
        val spanH = (effectiveAnchor + effectiveFeather).coerceIn(0f, h.toFloat())
        if (isTop) {
            canvas.drawRect(0f, 0f, w.toFloat(), spanH, fallbackPaint)
        } else {
            canvas.drawRect(0f, h.toFloat() - spanH, w.toFloat(), h.toFloat(), fallbackPaint)
        }
        fallbackPaint.shader = null
    }

    private fun drawHardFallback(
        canvas: Canvas,
        width: Float,
        height: Float,
        spanH: Float,
        dark: Boolean,
        isTop: Boolean,
        @ColorInt scrim: Int,
    ) {
        if (spanH <= 0.5f) return
        val opaque = scrim or Color.BLACK
        val fillAlpha = (scrimStrength.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        fallbackPaint.shader = null
        fallbackPaint.color = ColorUtils.setAlphaComponent(opaque, fillAlpha)
        val drawTop = if (isTop) 0f else height - spanH
        val drawBottom = if (isTop) spanH else height
        canvas.drawRect(0f, drawTop, width, drawBottom, fallbackPaint)

        val baseHairlineAlpha = if (dark) {
            WitScrollEdgeCurve.HARD_HAIRLINE_ALPHA_DARK
        } else {
            WitScrollEdgeCurve.HARD_HAIRLINE_ALPHA_LIGHT
        }
        val resolvedHairlineAlpha = (baseHairlineAlpha * hairlineAlpha.coerceIn(0f, 1f))
            .roundToInt()
            .coerceIn(0, 255)
        if (resolvedHairlineAlpha > 0) {
            val hairlinePx = ceil(0.5f * density).coerceAtLeast(1f)
            fallbackHairlinePaint.color = if (dark) {
                Color.argb(resolvedHairlineAlpha, 255, 255, 255)
            } else {
                Color.argb(resolvedHairlineAlpha, 0, 0, 0)
            }
            if (isTop) {
                canvas.drawRect(0f, (drawBottom - hairlinePx).coerceAtLeast(drawTop), width, drawBottom, fallbackHairlinePaint)
            } else {
                canvas.drawRect(0f, drawTop, width, (drawTop + hairlinePx).coerceAtMost(drawBottom), fallbackHairlinePaint)
            }
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            if (Build.VERSION.SDK_INT >= 31) renderer?.clearBackdrop()
        } else {
            invalidateOptics()
        }
    }

    override fun onDetachedFromWindow() {
        if (Build.VERSION.SDK_INT >= 31) discardRenderer()
        fallbackShader = null
        super.onDetachedFromWindow()
    }

    @ColorInt
    private fun resolveScrimColor(): Int {
        scrimColor?.let { return it or Color.BLACK }
        return when (tone) {
            WitLiquidGlassView.Tone.THEME -> ContextCompat.getColor(context, R.color.wit_bg)
            WitLiquidGlassView.Tone.LIGHT -> 0xFFF8F7FC.toInt()
            WitLiquidGlassView.Tone.DARK -> 0xFF101014.toInt()
        }
    }

    private fun rebuildFallbackShader(
        height: Int,
        anchorH: Float,
        featherH: Float,
        dark: Boolean,
        isTop: Boolean,
        @ColorInt scrim: Int,
    ) {
        if (height <= 0) {
            fallbackShader = null
            return
        }
        val (pos, alphas) = WitScrollEdgeCurve.buildFallbackAlphaStops(
            anchorH = anchorH,
            featherH = featherH,
            isDark = dark,
            opaqueHeaderFallback = isOpaqueHeaderFallback,
            scrimStrength = scrimStrength,
        )
        val opaque = scrim or Color.BLACK
        val colors = IntArray(alphas.size) { i -> ColorUtils.setAlphaComponent(opaque, alphas[i]) }
        val spanH = (anchorH + featherH).coerceIn(1f, height.toFloat())
        val y0 = if (isTop) 0f else height.toFloat()
        val y1 = if (isTop) spanH else height.toFloat() - spanH
        fallbackShader = LinearGradient(0f, y0, 0f, y1, colors, pos, Shader.TileMode.CLAMP)
    }

    private fun invalidateOptics() {
        liveOpticsDirty = true
        fallbackOpticsDirty = true
        if (!hasLiveBackdrop) {
            fallbackShader = null
        }
        invalidate()
    }

    private fun invalidateOpticsLocalOnly() {
        liveOpticsDirty = true
        fallbackOpticsDirty = true
        if (hasLiveBackdrop) {
            suppressNextHostInvalidate = true
            try {
                invalidate()
            } finally {
                suppressNextHostInvalidate = false
            }
        } else {
            fallbackShader = null
            invalidate()
        }
    }

    private companion object {
        private val EMPTY_PATCH_PLAN = WitLiquidGlassBudget.PatchPlan(0L, 1f)
    }
}
