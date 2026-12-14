package ceui.pixiv.witstudio.motion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.theme.hairlinePx
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Corner-preserving shared-element stadium capsule overlay for Search / Filter morph transitions.
 *
 * Unlike `scaleX` on a ViewGroup (which squashes semicircular caps and distorts icons), this view
 * draws the live interpolated `RectF` with true `radius = min(w, h) / 2`, smooth fill/stroke
 * blending, an ambient theme focus aura, and an optional diagonal liquid-glass sheen on enter.
 *
 * Built-in layout guard: [onMeasure] uses [resolveSize] against a bounded default height so
 * revealing this overlay inside a `wrap_content` header host can never inflate the host to full
 * viewport height and crush sibling tab/filter rows.
 */
public class WitMorphPillView @JvmOverloads public constructor(
    context: Context,
    private val defaultHeightDp: Float = 52f,
) : View(context) {

    private val density: Float = context.resources.displayMetrics.density
    private val pillRect = RectF()
    private val auraRect = RectF()
    private val strokeRect = RectF()
    private val pillPath = Path()
    private val sheenMatrix = Matrix()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    @ColorInt
    private var browseFillColor: Int = Color.TRANSPARENT

    @ColorInt
    private var searchFillColor: Int = Color.TRANSPARENT

    @ColorInt
    private var browseStrokeColor: Int = Color.TRANSPARENT

    @ColorInt
    private var searchStrokeColor: Int = Color.TRANSPARENT

    @ColorInt
    private var glowColor: Int = Color.TRANSPARENT

    @ColorInt
    private var sheenColor: Int = Color.WHITE

    private var isDark: Boolean = false
    private var baseStrokePx: Float = context.hairlinePx().toFloat()

    private var active: Boolean = false
    private var entering: Boolean = true
    private var isRtl: Boolean = false
    private var progress: Float = 0f
    private var sheenWidthCache: Float = -1f
    private var sheenColorCache: Int = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    public fun configurePalette(
        @ColorInt browseFill: Int,
        @ColorInt searchFill: Int,
        @ColorInt browseStroke: Int,
        @ColorInt searchStroke: Int,
        @ColorInt glow: Int,
        @ColorInt sheen: Int,
        dark: Boolean,
        strokePx: Float,
    ) {
        browseFillColor = browseFill
        searchFillColor = searchFill
        browseStrokeColor = browseStroke
        searchStrokeColor = searchStroke
        glowColor = glow
        sheenColor = sheen
        isDark = dark
        baseStrokePx = strokePx.coerceAtLeast(1f)
        sheenWidthCache = -1f
    }

    public fun render(
        browseRect: RectF,
        searchRect: RectF,
        progress: Float,
        entering: Boolean,
        isRtl: Boolean,
    ) {
        if (browseRect.width() <= 0f || searchRect.width() <= 0f) return
        this.progress = progress
        this.entering = entering
        this.isRtl = isRtl
        this.active = true
        WitMotionCurves.interpolatePillRect(browseRect, searchRect, progress, pillRect)
        invalidate()
    }

    public fun clearRender() {
        active = false
        visibility = GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fallbackHeight = (defaultHeightDp * density).roundToInt().coerceAtLeast(1)
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(fallbackHeight, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (!active || pillRect.width() <= 0f || pillRect.height() <= 0f) return
        val pClamped = progress.coerceIn(0f, 1f)
        val radius = min(pillRect.width(), pillRect.height()) * 0.5f

        val auraAlpha = WitMotionCurves.focusAuraAlpha(pClamped, entering, isDark)
        if (auraAlpha > 0.004f) {
            val auraWidth = 2.6f * density
            val expand = 1.4f * density
            auraRect.set(
                pillRect.left - expand,
                pillRect.top - expand,
                pillRect.right + expand,
                pillRect.bottom + expand,
            )
            auraPaint.strokeWidth = auraWidth
            auraPaint.color = ColorUtils.setAlphaComponent(glowColor, (auraAlpha * 255f).roundToInt().coerceIn(0, 255))
            val auraRadius = min(auraRect.width(), auraRect.height()) * 0.5f
            canvas.drawRoundRect(auraRect, auraRadius, auraRadius, auraPaint)
        }

        fillPaint.color = ColorUtils.blendARGB(browseFillColor, searchFillColor, pClamped)
        canvas.drawRoundRect(pillRect, radius, radius, fillPaint)

        val sheenT = WitMotionCurves.sheenProgress(pClamped, entering)
        val sheenAlpha = WitMotionCurves.sheenEnvelopeAlpha(sheenT, isDark)
        if (sheenAlpha > 0.004f) {
            val bandW = max(pillRect.width() * 0.42f, 56f * density)
            ensureSheenShader(bandW)
            val travelStart = if (isRtl) pillRect.right + bandW * 0.35f else pillRect.left - bandW * 1.15f
            val travelEnd = if (isRtl) pillRect.left - bandW * 1.15f else pillRect.right + bandW * 0.35f
            val offsetX = WitMotionCurves.lerp(travelStart, travelEnd, sheenT)
            sheenMatrix.setTranslate(offsetX, pillRect.top)
            sheenPaint.shader?.setLocalMatrix(sheenMatrix)
            sheenPaint.alpha = (sheenAlpha * 255f).roundToInt().coerceIn(0, 255)
            pillPath.rewind()
            pillPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(pillPath)
            canvas.drawRect(pillRect, sheenPaint)
            canvas.restoreToCount(save)
        }

        val strokeW = baseStrokePx * WitMotionCurves.strokeBreathFactor(pClamped)
        val halfStroke = strokeW * 0.5f
        strokeRect.set(
            pillRect.left + halfStroke,
            pillRect.top + halfStroke,
            pillRect.right - halfStroke,
            pillRect.bottom - halfStroke,
        )
        strokePaint.strokeWidth = strokeW
        strokePaint.color = ColorUtils.blendARGB(browseStrokeColor, searchStrokeColor, pClamped)
        val strokeRadius = max(0f, min(strokeRect.width(), strokeRect.height()) * 0.5f)
        canvas.drawRoundRect(strokeRect, strokeRadius, strokeRadius, strokePaint)
    }

    private fun ensureSheenShader(bandWidth: Float) {
        if (sheenWidthCache == bandWidth && sheenColorCache == sheenColor && sheenPaint.shader != null) return
        sheenWidthCache = bandWidth
        sheenColorCache = sheenColor
        val transparent = ColorUtils.setAlphaComponent(sheenColor, 0)
        val softMid = ColorUtils.setAlphaComponent(sheenColor, 200)
        val peak = ColorUtils.setAlphaComponent(sheenColor, 255)
        sheenPaint.shader = LinearGradient(
            0f,
            0f,
            bandWidth,
            bandWidth * 0.32f,
            intArrayOf(transparent, softMid, peak, softMid, transparent),
            floatArrayOf(0f, 0.32f, 0.50f, 0.68f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
}
