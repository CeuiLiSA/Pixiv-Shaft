package ceui.pixiv.ui.yearreview

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.v3Font
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 顶部 Story 分段进度指示条（Spotify Wrapped / Instagram Stories 风格）。
 * 支持显示任意章节数、平滑填充当前页进度、并支持直接点击分段跳页。
 */
internal class YearInReviewProgressBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var segmentCount: Int = 1
    private var activeIndex: Int = 0
    private var activeFillProgress: Float = 1f
    private var onSegmentSelected: ((Int) -> Unit)? = null

    @ColorInt private var fillColor: Int = Color.WHITE

    @ColorInt private var trackColor: Int = 0x33FFFFFF

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var fillAnimator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
    }

    fun setOnSegmentSelectedListener(listener: (Int) -> Unit) {
        onSegmentSelected = listener
    }

    fun setColors(@ColorInt active: Int, @ColorInt track: Int) {
        if (fillColor == active && trackColor == track) return
        fillColor = active
        trackColor = track
        invalidate()
    }

    fun configure(count: Int, index: Int, animateCurrent: Boolean) {
        val safeCount = count.coerceAtLeast(1)
        val safeIndex = index.coerceIn(0, safeCount - 1)
        val changed = safeCount != segmentCount || safeIndex != activeIndex
        segmentCount = safeCount
        activeIndex = safeIndex
        contentDescription = context.getString(R.string.year_review_page_progress_cd, safeIndex + 1, safeCount)
        if (!changed && fillAnimator == null) {
            invalidate()
            return
        }
        fillAnimator?.cancel()
        if (animateCurrent && motionEnabled()) {
            activeFillProgress = 0.08f
            fillAnimator = ValueAnimator.ofFloat(0.08f, 1f).apply {
                duration = 320L
                interpolator = DecelerateInterpolator(2f)
                addUpdateListener {
                    activeFillProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            activeFillProgress = 1f
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        fillAnimator?.cancel()
        fillAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = context.dp(40)
        setMeasuredDimension(
            resolveSize(context.dp(240), widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && segmentCount > 1 && width > 0) {
            val usableW = (width - paddingLeft - paddingRight).coerceAtLeast(1)
            val relX = (event.x - paddingLeft).coerceIn(0f, usableW.toFloat())
            val tapped = ((relX / usableW) * segmentCount).toInt().coerceIn(0, segmentCount - 1)
            if (tapped != activeIndex) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onSegmentSelected?.invoke(tapped)
            }
            performClick()
            return true
        }
        return event.actionMasked == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = segmentCount.coerceAtLeast(1)
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val availableW = right - left
        if (availableW <= 0f) return

        val barH = context.dpF(3.5f)
        val gap = context.dpF(5f)
        val segW = (availableW - gap * (count - 1)) / count
        if (segW <= 1f) return
        val top = (height - barH) / 2f
        val radius = barH / 2f

        for (i in 0 until count) {
            val segLeft = left + i * (segW + gap)
            val segRight = segLeft + segW

            barPaint.color = trackColor
            rect.set(segLeft, top, segRight, top + barH)
            canvas.drawRoundRect(rect, radius, radius, barPaint)

            val fillRatio = when {
                i < activeIndex -> 1f
                i == activeIndex -> activeFillProgress
                else -> 0f
            }
            if (fillRatio > 0f) {
                barPaint.color = fillColor
                val filledW = max(barH, segW * fillRatio)
                rect.set(segLeft, top, (segLeft + filledW).coerceAtMost(segRight), top + barH)
                canvas.drawRoundRect(rect, radius, radius, barPaint)
            }
        }
    }
}

/**
 * 12 个月交互式动态柱状图：
 * - 切入页面时 12 根柱体依次错峰弹升；
 * - 自动标记年度峰值月份（星芒亮点）；
 * - 支持点按或滑动选中任意月份，实时更新上方详情面板并触发微震动。
 */
internal class YearInReviewMonthlyChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val monthByIndex = arrayOfNulls<YearInReviewMonth>(12)
    private var monthLabels: List<String> = (1..12).map { it.toString() }
    private var peakMonthNumber: Int? = null
    private var selectedIndex: Int = 0
    private var showBookmarkMode: Boolean = false
    private var colors: YearInReviewChapterColors? = null
    private var revealProgress: Float = 1f
    private var revealAnimator: ValueAnimator? = null
    private var onMonthSelected: ((Int, YearInReviewMonth?) -> Unit)? = null

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()
    private val starPath = Path()
    private var selectedBarShader: LinearGradient? = null
    private var peakBarShader: LinearGradient? = null
    private var normalBarShader: LinearGradient? = null
    private var cachedShaderTop: Float = -1f
    private var cachedShaderBottom: Float = -1f
    private var cachedShaderColors: YearInReviewChapterColors? = null

    fun setOnMonthSelectedListener(listener: (monthNumber: Int, data: YearInReviewMonth?) -> Unit) {
        onMonthSelected = listener
    }

    fun bind(
        months: List<YearInReviewMonth>,
        labels: List<String>,
        peakMonth: Int?,
        selectedMonth: Int,
        bookmarkMode: Boolean,
        chapterColors: YearInReviewChapterColors,
    ) {
        monthByIndex.fill(null)
        for (m in months) {
            if (m.month in 1..12) {
                monthByIndex[m.month - 1] = m
            }
        }
        monthLabels = if (labels.size == 12) labels else (1..12).map { it.toString() }
        peakMonthNumber = peakMonth
        selectedIndex = (selectedMonth - 1).coerceIn(0, 11)
        showBookmarkMode = bookmarkMode
        colors = chapterColors
        labelPaint.typeface = context.v3Font(600)
        labelPaint.textSize = context.dpF(10.5f)
        invalidate()
    }

    fun setSelectedMonth(monthNumber: Int) {
        val next = (monthNumber - 1).coerceIn(0, 11)
        if (next == selectedIndex) return
        selectedIndex = next
        invalidate()
    }

    fun playRevealAnimation() {
        revealAnimator?.cancel()
        if (!motionEnabled()) {
            revealProgress = 1f
            invalidate()
            return
        }
        revealProgress = 0f
        revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 680L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                revealProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(context.dp(300), widthMeasureSpec),
            resolveSize(context.dp(188), heightMeasureSpec),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                selectAtX(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                selectAtX(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun selectAtX(x: Float) {
        val left = paddingLeft.toFloat()
        val usableW = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val idx = (((x - left) / usableW) * 12f).toInt().coerceIn(0, 11)
        if (idx != selectedIndex) {
            selectedIndex = idx
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onMonthSelected?.invoke(idx + 1, monthByIndex[idx])
            invalidate()
        }
    }

    private fun valueFor(month: YearInReviewMonth?): Int {
        if (month == null) return 0
        return if (showBookmarkMode) {
            (month.actions?.bookmark ?: 0).coerceAtLeast(0)
        } else {
            (month.browsing ?: 0).coerceAtLeast(0)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = colors ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        val left = paddingLeft.toFloat()
        val right = w - paddingRight.toFloat()
        val usableW = right - left
        if (usableW <= 0f || h <= 0f) return

        val topReserve = context.dpF(22f)
        val bottomLabelH = context.dpF(26f)
        val chartBottom = h - bottomLabelH
        val chartHeight = (chartBottom - topReserve).coerceAtLeast(context.dpF(32f))

        val maxValue = (0 until 12).maxOf { valueFor(monthByIndex[it]) }.coerceAtLeast(1)
        val slotW = usableW / 12f
        val barW = (slotW * 0.56f).coerceIn(context.dpF(8f), context.dpF(22f))
        val corner = barW / 2f
        ensureBarShaders(topReserve, chartBottom, c)

        for (i in 0 until 12) {
            val cx = left + slotW * (i + 0.5f)
            val barLeft = cx - barW / 2f
            val barRight = cx + barW / 2f
            val monthData = monthByIndex[i]
            val value = valueFor(monthData)
            val isSelected = i == selectedIndex
            val isPeak = peakMonthNumber == i + 1

            // 背景细轨道
            trackPaint.color = if (isSelected) {
                ColorUtils.setAlphaComponent(c.accent, if (c.isDark) 44 else 30)
            } else {
                c.chartTrack
            }
            barRect.set(barLeft, topReserve, barRight, chartBottom)
            canvas.drawRoundRect(barRect, corner, corner, trackPaint)

            // 错峰入场进度：第 i 根在 [i*0.032, i*0.032 + 0.62] 区间内平滑生长
            val start = i * 0.032f
            val localT = ((revealProgress - start) / 0.62f).coerceIn(0f, 1f)
            val eased = 1f - (1f - localT) * (1f - localT) * (1f - localT)

            if (value > 0) {
                val ratio = (value.toFloat() / maxValue.toFloat()).coerceIn(0.08f, 1f)
                val barH = max(barW, chartHeight * ratio * eased)
                val barTop = chartBottom - barH
                barPaint.shader = when {
                    isSelected -> selectedBarShader
                    isPeak -> peakBarShader
                    else -> normalBarShader
                }
                barRect.set(barLeft, barTop, barRight, chartBottom)
                canvas.drawRoundRect(barRect, corner, corner, barPaint)
                barPaint.shader = null

                if (isPeak && eased > 0.6f) {
                    val starY = (barTop - context.dpF(10f)).coerceAtLeast(context.dpF(8f))
                    drawMiniStar(canvas, cx, starY, context.dpF(5f), c.sparkle)
                }
            }

            // 月份数字标签
            labelPaint.color = if (isSelected) c.accent else c.inkSecondary
            labelPaint.typeface = context.v3Font(if (isSelected) 700 else 500)
            canvas.drawText(monthLabels[i], cx, h - context.dpF(6f), labelPaint)
        }
    }

    private fun ensureBarShaders(top: Float, bottom: Float, c: YearInReviewChapterColors) {
        if (cachedShaderTop == top && cachedShaderBottom == bottom && cachedShaderColors == c && selectedBarShader != null) {
            return
        }
        cachedShaderTop = top
        cachedShaderBottom = bottom
        cachedShaderColors = c
        val mutedBottom = ColorUtils.setAlphaComponent(c.chartSecondary, if (c.isDark) 96 else 92)
        val mutedTop = ColorUtils.setAlphaComponent(c.accentFill, if (c.isDark) 170 else 155)
        selectedBarShader = LinearGradient(0f, top, 0f, bottom, c.accentFill, c.chartSecondary, Shader.TileMode.CLAMP)
        peakBarShader = LinearGradient(0f, top, 0f, bottom, c.accent, mutedBottom, Shader.TileMode.CLAMP)
        normalBarShader = LinearGradient(0f, top, 0f, bottom, mutedTop, mutedBottom, Shader.TileMode.CLAMP)
    }

    private fun drawMiniStar(canvas: Canvas, cx: Float, cy: Float, r: Float, @ColorInt color: Int) {
        starPath.reset()
        starPath.moveTo(cx, cy - r)
        starPath.lineTo(cx + r * 0.28f, cy - r * 0.28f)
        starPath.lineTo(cx + r, cy)
        starPath.lineTo(cx + r * 0.28f, cy + r * 0.28f)
        starPath.lineTo(cx, cy + r)
        starPath.lineTo(cx - r * 0.28f, cy + r * 0.28f)
        starPath.lineTo(cx - r, cy)
        starPath.lineTo(cx - r * 0.28f, cy - r * 0.28f)
        starPath.close()
        dotPaint.color = color
        canvas.drawPath(starPath, dotPaint)
    }
}

/**
 * 浏览与互动交集三环同心圆弧图（Activity Rings 风格），直观展示收藏 / 下载 / 关注三项重合量。
 */
internal class YearInReviewOverlapRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class RingMetric(
        val ratio: Float,
        @param:ColorInt val color: Int,
    )

    private var rings: List<RingMetric> = emptyList()

    @ColorInt private var trackColor: Int = 0x22FFFFFF
    private var sweepFraction: Float = 1f
    private var animator: ValueAnimator? = null

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arcRect = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(metrics: List<RingMetric>, @ColorInt track: Int) {
        rings = metrics.take(3)
        trackColor = track
        invalidate()
    }

    fun playSweepAnimation() {
        animator?.cancel()
        if (!motionEnabled()) {
            sweepFraction = 1f
            invalidate()
            return
        }
        sweepFraction = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 760L
            interpolator = OvershootInterpolator(0.6f)
            addUpdateListener {
                sweepFraction = (it.animatedValue as Float).coerceIn(0f, 1.04f)
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = context.dp(172)
        setMeasuredDimension(resolveSize(side, widthMeasureSpec), resolveSize(side, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rings.isEmpty()) return
        val size = min(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val stroke = context.dpF(12f)
        val ringGap = context.dpF(8f)
        ringPaint.strokeWidth = stroke

        rings.forEachIndexed { index, metric ->
            val radius = (size / 2f) - stroke / 2f - index * (stroke + ringGap) - context.dpF(4f)
            if (radius <= stroke) return@forEachIndexed
            arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

            ringPaint.color = trackColor
            canvas.drawArc(arcRect, 0f, 360f, false, ringPaint)

            val targetSweep = (metric.ratio.coerceIn(0.06f, 1f) * 320f * sweepFraction).coerceAtMost(355f)
            ringPaint.color = metric.color
            canvas.drawArc(arcRect, -90f, targetSweep, false, ringPaint)

            // 弧线末端高亮小光点
            val angleRad = (-90.0 + targetSweep) * PI / 180.0
            val endX = cx + (radius * cos(angleRad)).toFloat()
            val endY = cy + (radius * sin(angleRad)).toFloat()
            dotPaint.color = ColorUtils.blendARGB(metric.color, Color.WHITE, 0.35f)
            canvas.drawCircle(endX, endY, stroke * 0.24f, dotPaint)
        }
    }
}

/**
 * 终章纪念卡的艺术票券容器：30dp 外角、细腻渐变微光边框与底部虚线齿孔装饰，
 * 传承 V3 App 推荐计划票券美学，用于页面呈现与离屏导出分享图。
 */
internal class YearInReviewTicketCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private var colors: YearInReviewChapterColors? = null
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val cardRect = RectF()
    private val ticketPath = Path()
    private val notchPath = Path()
    private var cachedPathW = -1
    private var cachedPathH = -1
    private var cachedFillShader: LinearGradient? = null
    private var cachedShaderColors: YearInReviewChapterColors? = null

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
    }

    fun applyChapterColors(chapterColors: YearInReviewChapterColors) {
        colors = chapterColors
        cachedFillShader = null
        cachedShaderColors = null
        strokePaint.strokeWidth = context.dpF(1.2f)
        strokePaint.color = chapterColors.cardStroke
        dashPaint.strokeWidth = context.dpF(1f)
        dashPaint.color = chapterColors.cardStroke
        dashPaint.pathEffect = DashPathEffect(floatArrayOf(context.dpF(5f), context.dpF(4f)), 0f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = colors ?: return super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = context.dpF(28f)
        val dividerY = h - context.dpF(62f)
        val hasNotches = dividerY > context.dpF(120f)
        val notchR = context.dpF(9f)
        val inset = strokePaint.strokeWidth / 2f

        if (cachedPathW != width || cachedPathH != height) {
            cachedPathW = width
            cachedPathH = height
            cachedFillShader = null
            ticketPath.reset()
            cardRect.set(inset, inset, w - inset, h - inset)
            ticketPath.addRoundRect(cardRect, radius, radius, Path.Direction.CW)
            if (hasNotches) {
                notchPath.reset()
                notchPath.addCircle(0f, dividerY, notchR, Path.Direction.CW)
                notchPath.addCircle(w, dividerY, notchR, Path.Direction.CW)
                ticketPath.op(notchPath, Path.Op.DIFFERENCE)
            }
        }

        if (cachedFillShader == null || cachedShaderColors != c) {
            cachedShaderColors = c
            cachedFillShader = LinearGradient(0f, 0f, w, h, c.cardElevatedFill, c.cardFill, Shader.TileMode.CLAMP)
        }
        fillPaint.shader = cachedFillShader
        canvas.drawPath(ticketPath, fillPaint)
        fillPaint.shader = null

        if (hasNotches) {
            canvas.drawLine(notchR + context.dpF(8f), dividerY, w - notchR - context.dpF(8f), dividerY, dashPaint)
        }
        canvas.drawPath(ticketPath, strokePaint)
        super.onDraw(canvas)
    }
}
