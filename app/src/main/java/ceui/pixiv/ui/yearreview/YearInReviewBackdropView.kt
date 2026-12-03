package ceui.pixiv.ui.yearreview

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 全屏活态渐变背景舞台：
 *
 * - 底层垂直渐变 + 三层柔和径向光晕（Mesh-like Ambient Orbs）+ V3 标志性几何轨道与四角星芒；
 * - 跟随 `ViewPager2` 的连续滚动位置（[setScrollProgress]）做帧级色彩插值与视差平移；
 * - 静息时做克制的低频呼吸漂移；关闭系统动画或不可见时自动停帧，零后台耗电。
 */
internal class YearInReviewBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var chapterPalettes: List<YearInReviewChapterColors> =
        listOf(YearInReviewChapterColors.forChapter(V3Palette.from(context), ChapterTone.COVER))
    private var activeColors: YearInReviewChapterColors = chapterPalettes.first()
    private var continuousPosition: Float = 0f
    private var driftPhase: Float = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val starPath = Path()
    private val orbitRect = RectF()

    private var cachedBgW = -1
    private var cachedBgH = -1
    private var cachedBgTop = 0
    private var cachedBgBottom = 0

    // 三个以原点为圆心的光球 Shader 缓存：静息漂移仅平移画布，每帧零 Shader/数组分配
    private val orbShaders = arrayOfNulls<RadialGradient>(3)
    private val orbCachedColors = IntArray(3)
    private val orbCachedRadii = IntArray(3)
    private val orbStops = floatArrayOf(0f, 0.46f, 1f)
    private val orbColorBuf = IntArray(3)

    private var driftAnimator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
    }

    fun setChapterPalettes(palettes: List<YearInReviewChapterColors>) {
        if (palettes.isEmpty()) return
        chapterPalettes = palettes
        updateActiveColors()
        invalidate()
    }

    fun setScrollProgress(position: Int, offset: Float) {
        val maxIndex = (chapterPalettes.size - 1).coerceAtLeast(0)
        val clamped = (position + offset).coerceIn(0f, maxIndex.toFloat())
        if (continuousPosition == clamped) return
        continuousPosition = clamped
        updateActiveColors()
        invalidate()
    }

    private fun updateActiveColors() {
        val list = chapterPalettes
        if (list.isEmpty()) return
        val index = continuousPosition.toInt().coerceIn(0, list.lastIndex)
        val next = (index + 1).coerceAtMost(list.lastIndex)
        val fraction = (continuousPosition - index).coerceIn(0f, 1f)
        activeColors = YearInReviewChapterColors.lerp(list[index], list[next], fraction)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startDriftIfNeeded()
    }

    override fun onDetachedFromWindow() {
        stopDrift()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            startDriftIfNeeded()
        } else {
            stopDrift()
        }
    }

    private fun startDriftIfNeeded() {
        if (!motionEnabled() || driftAnimator != null) return
        driftAnimator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 16_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                driftPhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopDrift() {
        driftAnimator?.cancel()
        driftAnimator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val colors = activeColors
        ensureBackgroundShader(w, h, colors.bgTop, colors.bgBottom)
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val motionFactor = if (motionEnabled()) 1f else 0f
        val driftX = cos(driftPhase) * w * 0.045f * motionFactor
        val driftY = sin(driftPhase * 0.85f) * h * 0.035f * motionFactor
        val parallax = continuousPosition

        val minDim = min(w, h)
        val maxDim = max(w, h)

        // 三层极光光晕：随页码沿不同轨道慢速游走，产生“翻进下一幕”的空间感
        val orb1X = w * (0.18f + 0.14f * cos(parallax * 1.05f)) + driftX
        val orb1Y = h * (0.16f + 0.08f * sin(parallax * 0.85f)) + driftY
        drawSoftOrb(canvas, 0, orb1X, orb1Y, maxDim * 0.56f, colors.orbPrimary)

        val orb2X = w * (0.86f - 0.16f * sin(parallax * 0.92f)) - driftX * 0.8f
        val orb2Y = h * (0.76f - 0.12f * cos(parallax * 0.78f)) - driftY * 0.7f
        drawSoftOrb(canvas, 1, orb2X, orb2Y, maxDim * 0.60f, colors.orbSecondary)

        val orb3X = w * (0.55f + 0.20f * sin(parallax * 1.35f + 0.7f)) + driftX * 0.5f
        val orb3Y = h * (0.44f + 0.14f * cos(parallax * 1.15f)) - driftY * 0.5f
        drawSoftOrb(canvas, 2, orb3X, orb3Y, minDim * 0.72f, colors.orbTertiary)

        // V3 标志性细轨道环与星芒（低对比度，不抢正文阅读）
        drawOrbits(canvas, w, h, parallax, driftPhase * motionFactor, colors)
        drawSparkles(canvas, w, h, parallax, driftPhase * motionFactor, colors)
        drawSubtleGridDots(canvas, w, h, colors)
    }

    private fun ensureBackgroundShader(w: Float, h: Float, @ColorInt top: Int, @ColorInt bottom: Int) {
        val wi = w.toInt()
        val hi = h.toInt()
        if (cachedBgW == wi && cachedBgH == hi && cachedBgTop == top && cachedBgBottom == bottom) return
        cachedBgW = wi
        cachedBgH = hi
        cachedBgTop = top
        cachedBgBottom = bottom
        bgPaint.shader = LinearGradient(0f, 0f, w * 0.25f, h, top, bottom, Shader.TileMode.CLAMP)
    }

    private fun drawSoftOrb(
        canvas: Canvas,
        slot: Int,
        cx: Float,
        cy: Float,
        radius: Float,
        @ColorInt color: Int,
    ) {
        if (radius <= 1f || Color.alpha(color) == 0) return
        val radiusKey = radius.toInt()
        var shader = orbShaders[slot]
        if (shader == null || orbCachedColors[slot] != color || orbCachedRadii[slot] != radiusKey) {
            orbColorBuf[0] = color
            orbColorBuf[1] = ColorUtils.setAlphaComponent(color, (Color.alpha(color) * 0.42f).toInt())
            orbColorBuf[2] = ColorUtils.setAlphaComponent(color, 0)
            shader = RadialGradient(0f, 0f, radius, orbColorBuf, orbStops, Shader.TileMode.CLAMP)
            orbShaders[slot] = shader
            orbCachedColors[slot] = color
            orbCachedRadii[slot] = radiusKey
        }
        orbPaint.shader = shader
        val save = canvas.save()
        canvas.translate(cx, cy)
        canvas.drawCircle(0f, 0f, radius, orbPaint)
        canvas.restoreToCount(save)
    }

    private fun drawOrbits(
        canvas: Canvas,
        w: Float,
        h: Float,
        parallax: Float,
        phase: Float,
        colors: YearInReviewChapterColors,
    ) {
        linePaint.color = colors.orbitStroke
        linePaint.strokeWidth = context.dpF(1f)

        val save1 = canvas.save()
        val rx1 = max(w, h) * 0.52f
        val ry1 = rx1 * 0.54f
        val cx1 = w * (0.58f - 0.06f * sin(parallax * 0.8f))
        val cy1 = h * 0.22f
        canvas.rotate(-18f + parallax * 14f + sin(phase) * 2.5f, cx1, cy1)
        orbitRect.set(cx1 - rx1, cy1 - ry1, cx1 + rx1, cy1 + ry1)
        canvas.drawOval(orbitRect, linePaint)
        canvas.restoreToCount(save1)

        val save2 = canvas.save()
        val rx2 = max(w, h) * 0.48f
        val ry2 = rx2 * 0.50f
        val cx2 = w * (0.36f + 0.07f * cos(parallax * 0.7f))
        val cy2 = h * 0.84f
        canvas.rotate(22f - parallax * 11f - cos(phase) * 2.5f, cx2, cy2)
        orbitRect.set(cx2 - rx2, cy2 - ry2, cx2 + rx2, cy2 + ry2)
        canvas.drawOval(orbitRect, linePaint)
        canvas.restoreToCount(save2)
    }

    private fun drawSparkles(
        canvas: Canvas,
        w: Float,
        h: Float,
        parallax: Float,
        phase: Float,
        colors: YearInReviewChapterColors,
    ) {
        val alphaPulse1 = (0.72f + 0.28f * sin(phase * 1.4f)).coerceIn(0.4f, 1f)
        val alphaPulse2 = (0.72f + 0.28f * cos(phase * 1.2f + 1.1f)).coerceIn(0.4f, 1f)

        val x1 = w * (0.84f - 0.05f * sin(parallax * 1.1f))
        val y1 = h * (0.18f + 0.03f * cos(parallax))
        drawFourPointStar(
            canvas,
            x1,
            y1,
            context.dpF(11f),
            ColorUtils.setAlphaComponent(colors.sparkle, (Color.alpha(colors.sparkle) * alphaPulse1).toInt()),
        )

        val x2 = w * (0.14f + 0.04f * cos(parallax * 0.9f))
        val y2 = h * (0.72f - 0.04f * sin(parallax * 1.2f))
        drawFourPointStar(
            canvas,
            x2,
            y2,
            context.dpF(8f),
            ColorUtils.setAlphaComponent(colors.sparkle, (Color.alpha(colors.sparkle) * alphaPulse2).toInt()),
        )

        dotPaint.color = ColorUtils.setAlphaComponent(colors.sparkle, (Color.alpha(colors.sparkle) * 0.65f).toInt())
        canvas.drawCircle(w * 0.22f, h * 0.24f, context.dpF(2.5f), dotPaint)
        canvas.drawCircle(w * 0.80f, h * 0.66f, context.dpF(2.2f), dotPaint)
    }

    private fun drawFourPointStar(canvas: Canvas, cx: Float, cy: Float, radius: Float, @ColorInt color: Int) {
        val inner = radius * 0.24f
        starPath.reset()
        starPath.moveTo(cx, cy - radius)
        starPath.quadTo(cx + inner * 0.4f, cy - inner * 0.4f, cx + radius, cy)
        starPath.quadTo(cx + inner * 0.4f, cy + inner * 0.4f, cx, cy + radius)
        starPath.quadTo(cx - inner * 0.4f, cy + inner * 0.4f, cx - radius, cy)
        starPath.quadTo(cx - inner * 0.4f, cy - inner * 0.4f, cx, cy - radius)
        starPath.close()
        dotPaint.color = color
        canvas.drawPath(starPath, dotPaint)
    }

    private fun drawSubtleGridDots(canvas: Canvas, w: Float, h: Float, colors: YearInReviewChapterColors) {
        val dotColor = ColorUtils.setAlphaComponent(colors.inkPrimary, if (colors.isDark) 14 else 11)
        dotPaint.color = dotColor
        val step = context.dpF(28f)
        val dotRadius = context.dpF(1f)
        // 只在边角点缀局部点阵，营造杂志印刷版面感，避免全屏杂乱
        val cols = 5
        val rows = 4
        val startX = w - step * cols - context.dpF(12f)
        val startY = context.dpF(84f)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                canvas.drawCircle(startX + c * step, startY + r * step, dotRadius, dotPaint)
            }
        }
    }
}
