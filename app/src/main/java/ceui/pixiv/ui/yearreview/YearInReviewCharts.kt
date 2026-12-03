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
import ceui.pixiv.shaftapi.YearInReviewDayCount
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.v3Font
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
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
        val gap = context.dpF(if (count > 10) 3.5f else 5f)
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
 * - 支持浏览 / 收藏 / 下载三种序列，点按或滑动选中任意月份实时更新详情并触发微震动。
 */
internal class YearInReviewMonthlyChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val monthByIndex = arrayOfNulls<YearInReviewMonth>(12)
    private var monthLabels: List<String> = (1..12).map { it.toString() }
    private var peakMonthNumber: Int? = null
    private var selectedIndex: Int = 0
    private var seriesMode: MonthlySeriesMode = MonthlySeriesMode.BROWSING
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
        mode: MonthlySeriesMode,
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
        seriesMode = mode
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

    fun finishRevealImmediately() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealProgress = 1f
        invalidate()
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
        return when (seriesMode) {
            MonthlySeriesMode.BROWSING -> (month.browsing ?: 0).coerceAtLeast(0)
            MonthlySeriesMode.BOOKMARKS -> (month.actions?.bookmark ?: 0).coerceAtLeast(0)
            MonthlySeriesMode.DOWNLOADS -> (month.actions?.download ?: 0).coerceAtLeast(0)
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

            trackPaint.color = if (isSelected) {
                ColorUtils.setAlphaComponent(c.accent, if (c.isDark) 44 else 30)
            } else {
                c.chartTrack
            }
            barRect.set(barLeft, topReserve, barRight, chartBottom)
            canvas.drawRoundRect(barRect, corner, corner, trackPaint)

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
                    drawMiniStar(canvas, cx, starY, context.dpF(5f), c.sparkle, dotPaint, starPath)
                }
            }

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

    fun finishSweepImmediately() {
        animator?.cancel()
        animator = null
        sweepFraction = 1f
        invalidate()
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

            val angleRad = (-90.0 + targetSweep) * PI / 180.0
            val endX = cx + (radius * cos(angleRad)).toFloat()
            val endY = cy + (radius * sin(angleRad)).toFloat()
            dotPaint.color = ColorUtils.blendARGB(metric.color, Color.WHITE, 0.35f)
            canvas.drawCircle(endX, endY, stroke * 0.24f, dotPaint)
        }
    }
}

/**
 * 全年日历热力图（GitHub / Steam Replay 风格）：
 * - 按周一到周日 7 行 × 全年 53 周排列，自动标注月份；
 * - 切入时按周列从左到右水波亮起；
 * - 支持点按/滑动任意日期格查看当日数据并触发微震动。
 */
internal class YearInReviewHeatmapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private data class DayCell(
        val col: Int,
        val row: Int,
        val date: String,
        val count: Int,
        val month: Int,
    )

    private var cells: List<DayCell> = emptyList()
    private var totalCols: Int = 53
    private var maxCount: Int = 1
    private var selectedDate: String? = null
    private var colors: YearInReviewChapterColors? = null
    private var revealProgress: Float = 1f
    private var revealAnimator: ValueAnimator? = null
    private var onDaySelected: ((date: String, count: Int) -> Unit)? = null

    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val monthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }
    private val rect = RectF()
    private val monthStartCols = IntArray(12) { -1 }

    // 布局参数缓存，供触控命中计算复用
    private var gridLeft = 0f
    private var gridTop = 0f
    private var cellStep = 1f
    private var cellSize = 1f

    fun setOnDaySelectedListener(listener: (date: String, count: Int) -> Unit) {
        onDaySelected = listener
    }

    fun bind(
        year: Int,
        daily: List<YearInReviewDayCount>,
        chapterColors: YearInReviewChapterColors,
        initialSelectedDate: String? = null,
    ) {
        colors = chapterColors
        val countMap = HashMap<String, Int>(daily.size * 2)
        for (item in daily) {
            if (item.date.isNotBlank() && item.count > 0) {
                countMap[item.date] = item.count
            }
        }
        maxCount = countMap.values.maxOrNull()?.coerceAtLeast(1) ?: 1

        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val cal = Calendar.getInstance(tz).apply {
            clear()
            set(year, Calendar.JANUARY, 1, 0, 0, 0)
        }
        val firstDow = ((cal.get(Calendar.DAY_OF_WEEK) + 5) % 7) // Monday = 0 .. Sunday = 6
        monthStartCols.fill(-1)

        val built = ArrayList<DayCell>(366)
        var maxCol = 0
        var dayIndex = 0
        while (cal.get(Calendar.YEAR) == year) {
            val month = cal.get(Calendar.MONTH) // 0..11
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val slot = firstDow + dayIndex
            val col = slot / 7
            val row = slot % 7
            if (col > maxCol) maxCol = col
            if (day == 1 && month in 0..11) {
                monthStartCols[month] = col
            }
            val iso = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, day)
            built.add(DayCell(col, row, iso, countMap[iso] ?: 0, month + 1))
            cal.add(Calendar.DAY_OF_YEAR, 1)
            dayIndex++
        }
        cells = built
        totalCols = (maxCol + 1).coerceAtLeast(1)
        selectedDate = initialSelectedDate
            ?: daily.maxByOrNull { it.count }?.takeIf { it.count > 0 }?.date
        monthPaint.typeface = context.v3Font(600)
        monthPaint.textSize = context.dpF(9.5f)
        strokePaint.strokeWidth = context.dpF(1.3f)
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
            duration = 720L
            interpolator = DecelerateInterpolator(2.0f)
            addUpdateListener {
                revealProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun finishRevealImmediately() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealProgress = 1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).takeIf { it > 0 } ?: context.dp(320)
        val availW = (w - paddingLeft - paddingRight).coerceAtLeast(context.dp(200))
        val step = availW.toFloat() / totalCols.toFloat()
        val labelTop = context.dpF(16f)
        val gridH = step * 7f
        val desiredH = (labelTop + gridH + paddingTop + paddingBottom + context.dpF(4f)).toInt()
            .coerceIn(context.dp(74), context.dp(132))
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(desiredH, heightMeasureSpec))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                selectAt(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                selectAt(event.x, event.y)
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

    private fun selectAt(x: Float, y: Float) {
        if (cells.isEmpty() || cellStep <= 0f) return
        val col = ((x - gridLeft) / cellStep).toInt().coerceIn(0, totalCols - 1)
        val row = ((y - gridTop) / cellStep).toInt().coerceIn(0, 6)
        val match = cells.firstOrNull { it.col == col && it.row == row } ?: return
        if (match.date != selectedDate) {
            selectedDate = match.date
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onDaySelected?.invoke(match.date, match.count)
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = colors ?: return
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val availW = right - left
        if (availW <= 0f || cells.isEmpty()) return

        val topLabelH = context.dpF(15f)
        val step = availW / totalCols.toFloat()
        val gap = (step * 0.24f).coerceIn(context.dpF(1.2f), context.dpF(2.4f))
        val size = (step - gap).coerceAtLeast(context.dpF(2f))
        val radius = (size * 0.30f).coerceAtLeast(context.dpF(1f))

        gridLeft = left
        gridTop = paddingTop + topLabelH
        cellStep = step
        cellSize = size

        // 月份刻度标签（每隔 1 个月或有足够间距才画，避免窄屏撞字）
        monthPaint.color = c.inkSecondary
        var lastLabelX = -1000f
        val minLabelGap = context.dpF(18f)
        for (m in 0 until 12) {
            val col = monthStartCols[m]
            if (col < 0) continue
            val x = left + col * step
            if (x - lastLabelX >= minLabelGap) {
                canvas.drawText((m + 1).toString(), x, paddingTop + context.dpF(10.5f), monthPaint)
                lastLabelX = x
            }
        }

        val tier1 = ColorUtils.setAlphaComponent(c.accentFill, if (c.isDark) 78 else 64)
        val tier2 = ColorUtils.setAlphaComponent(c.accentFill, if (c.isDark) 138 else 124)
        val tier3 = ColorUtils.setAlphaComponent(c.accentFill, if (c.isDark) 202 else 190)
        val tier4 = c.accentFill

        for (cell in cells) {
            val colThreshold = (cell.col.toFloat() / totalCols.toFloat()) * 0.72f
            val localT = ((revealProgress - colThreshold) / 0.28f).coerceIn(0f, 1f)
            val x = left + cell.col * step
            val y = gridTop + cell.row * step
            rect.set(x, y, x + size, y + size)

            if (cell.count <= 0 || localT <= 0.05f) {
                cellPaint.color = c.chartTrack
            } else {
                val ratio = cell.count.toFloat() / maxCount.toFloat()
                val base = when {
                    ratio <= 0.25f -> tier1
                    ratio <= 0.52f -> tier2
                    ratio <= 0.78f -> tier3
                    else -> tier4
                }
                cellPaint.color = if (localT >= 0.99f) {
                    base
                } else {
                    ColorUtils.blendARGB(c.chartTrack, base, localT)
                }
            }
            canvas.drawRoundRect(rect, radius, radius, cellPaint)

            if (cell.date == selectedDate) {
                strokePaint.color = c.inkPrimary
                canvas.drawRoundRect(rect, radius, radius, strokePaint)
            }
        }
    }
}

/**
 * 24 小时交互式作息节律柱状图：
 * - 展示 00..23 时的分布，自动星标峰值小时；
 * - 支持点按或左右拖划查看每个小时的精确计数。
 */
internal class YearInReviewHourlyChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val values = IntArray(24)
    private var peakHour: Int? = null
    private var selectedHour: Int = 22
    private var colors: YearInReviewChapterColors? = null
    private var revealProgress: Float = 1f
    private var revealAnimator: ValueAnimator? = null
    private var onHourSelected: ((hour: Int, count: Int) -> Unit)? = null

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val starPath = Path()

    fun setOnHourSelectedListener(listener: (hour: Int, count: Int) -> Unit) {
        onHourSelected = listener
    }

    fun bind(
        byHour: List<Int>,
        chapterColors: YearInReviewChapterColors,
        initialHour: Int? = null,
    ) {
        for (h in 0 until 24) {
            values[h] = byHour.getOrNull(h)?.coerceAtLeast(0) ?: 0
        }
        val maxVal = values.maxOrNull() ?: 0
        peakHour = if (maxVal > 0) values.indexOfFirst { it == maxVal } else null
        selectedHour = (initialHour ?: peakHour ?: 21).coerceIn(0, 23)
        colors = chapterColors
        labelPaint.typeface = context.v3Font(600)
        labelPaint.textSize = context.dpF(10f)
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
            duration = 640L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                revealProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun finishRevealImmediately() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealProgress = 1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(context.dp(300), widthMeasureSpec),
            resolveSize(context.dp(132), heightMeasureSpec),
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
        val idx = (((x - left) / usableW) * 24f).toInt().coerceIn(0, 23)
        if (idx != selectedHour) {
            selectedHour = idx
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onHourSelected?.invoke(idx, values[idx])
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = colors ?: return
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val usableW = right - left
        if (usableW <= 0f || height <= 0) return

        val topReserve = context.dpF(18f)
        val bottomLabelH = context.dpF(22f)
        val chartBottom = height - bottomLabelH
        val chartH = (chartBottom - topReserve).coerceAtLeast(context.dpF(24f))
        val maxVal = values.maxOrNull()?.coerceAtLeast(1) ?: 1
        val slotW = usableW / 24f
        val barW = (slotW * 0.62f).coerceIn(context.dpF(4f), context.dpF(12f))
        val corner = barW / 2f

        val normalColor = ColorUtils.setAlphaComponent(c.accentFill, if (c.isDark) 152 else 138)
        for (h in 0 until 24) {
            val cx = left + slotW * (h + 0.5f)
            val barLeft = cx - barW / 2f
            val barRight = cx + barW / 2f
            val isSelected = h == selectedHour
            val isPeak = h == peakHour

            trackPaint.color = if (isSelected) {
                ColorUtils.setAlphaComponent(c.accent, if (c.isDark) 44 else 30)
            } else {
                c.chartTrack
            }
            rect.set(barLeft, topReserve, barRight, chartBottom)
            canvas.drawRoundRect(rect, corner, corner, trackPaint)

            val v = values[h]
            val start = h * 0.018f
            val localT = ((revealProgress - start) / 0.56f).coerceIn(0f, 1f)
            val eased = 1f - (1f - localT) * (1f - localT) * (1f - localT)
            if (v > 0) {
                val ratio = (v.toFloat() / maxVal.toFloat()).coerceIn(0.08f, 1f)
                val barH = max(barW, chartH * ratio * eased)
                val barTop = chartBottom - barH
                barPaint.color = when {
                    isSelected -> c.accentFill
                    isPeak -> c.accent
                    else -> normalColor
                }
                rect.set(barLeft, barTop, barRight, chartBottom)
                canvas.drawRoundRect(rect, corner, corner, barPaint)

                if (isPeak && eased > 0.6f) {
                    val starY = (barTop - context.dpF(8f)).coerceAtLeast(context.dpF(6f))
                    drawMiniStar(canvas, cx, starY, context.dpF(4.2f), c.sparkle, dotPaint, starPath)
                }
            }

            if (h == 0 || h == 6 || h == 12 || h == 18 || h == 23) {
                labelPaint.color = if (isSelected) c.accent else c.inkSecondary
                labelPaint.typeface = context.v3Font(if (isSelected) 700 else 500)
                canvas.drawText(String.format(Locale.US, "%02d", h), cx, height - context.dpF(4f), labelPaint)
            }
        }
    }
}

/**
 * 紧凑型垂直柱状图（用于星期分布 / 四个季度 / 12 个月活跃或下载趋势），支持错峰弹升动效。
 */
internal class YearInReviewMiniBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class Entry(
        val label: String,
        val value: Int,
        val highlight: Boolean = false,
    )

    private var entries: List<Entry> = emptyList()
    private var colors: YearInReviewChapterColors? = null
    private var showValueTop: Boolean = true
    private var revealProgress: Float = 1f
    private var revealAnimator: ValueAnimator? = null

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(
        items: List<Entry>,
        chapterColors: YearInReviewChapterColors,
        showTopValues: Boolean = true,
    ) {
        entries = items
        colors = chapterColors
        showValueTop = showTopValues
        labelPaint.typeface = context.v3Font(600)
        labelPaint.textSize = context.dpF(10.5f)
        valuePaint.typeface = context.v3Font(700)
        valuePaint.textSize = context.dpF(10f)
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
            duration = 600L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                revealProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun finishRevealImmediately() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealProgress = 1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(context.dp(280), widthMeasureSpec),
            resolveSize(context.dp(106), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = colors ?: return
        if (entries.isEmpty()) return
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val usableW = right - left
        if (usableW <= 0f || height <= 0) return

        val topReserve = if (showValueTop) context.dpF(18f) else context.dpF(6f)
        val bottomLabelH = context.dpF(22f)
        val chartBottom = height - bottomLabelH
        val chartH = (chartBottom - topReserve).coerceAtLeast(context.dpF(20f))

        val maxVal = entries.maxOf { it.value }.coerceAtLeast(1)
        val slotW = usableW / entries.size.toFloat()
        val barW = (slotW * 0.52f).coerceIn(context.dpF(7f), context.dpF(26f))
        val corner = barW / 2f
        val mutedColor = ColorUtils.setAlphaComponent(c.accentFill, if (c.isDark) 150 else 135)

        entries.forEachIndexed { idx, entry ->
            val cx = left + slotW * (idx + 0.5f)
            val barLeft = cx - barW / 2f
            val barRight = cx + barW / 2f

            trackPaint.color = c.chartTrack
            rect.set(barLeft, topReserve, barRight, chartBottom)
            canvas.drawRoundRect(rect, corner, corner, trackPaint)

            val start = (idx * 0.04f).coerceAtMost(0.45f)
            val localT = ((revealProgress - start) / 0.55f).coerceIn(0f, 1f)
            val eased = 1f - (1f - localT) * (1f - localT) * (1f - localT)
            val isPeak = entry.highlight || (entry.value == maxVal && maxVal > 0)

            if (entry.value > 0) {
                val ratio = (entry.value.toFloat() / maxVal.toFloat()).coerceIn(0.10f, 1f)
                val barH = max(barW * 0.8f, chartH * ratio * eased)
                val barTop = chartBottom - barH
                barPaint.color = if (isPeak) c.accentFill else mutedColor
                rect.set(barLeft, barTop, barRight, chartBottom)
                canvas.drawRoundRect(rect, corner, corner, barPaint)

                if (showValueTop && eased > 0.7f) {
                    valuePaint.color = if (isPeak) c.accent else c.inkSecondary
                    canvas.drawText(
                        compactNumber(entry.value),
                        cx,
                        (barTop - context.dpF(5f)).coerceAtLeast(context.dpF(11f)),
                        valuePaint,
                    )
                }
            }

            labelPaint.color = if (isPeak) c.accent else c.inkSecondary
            labelPaint.typeface = context.v3Font(if (isPeak) 700 else 500)
            canvas.drawText(entry.label, cx, height - context.dpF(4f), labelPaint)
        }
    }

    private fun compactNumber(value: Int): String = when {
        value >= 10_000 -> String.format(Locale.US, "%.1fw", value / 10_000f)
        value >= 1_000 -> String.format(Locale.US, "%.1fk", value / 1_000f)
        else -> value.toString()
    }
}

/**
 * 分段比例横条（带错峰伸展动效，用于体裁 / 构图 / 热度 / 年代 / 收藏库分布）。
 */
internal class YearInReviewStackedBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class Segment(
        val value: Int,
        @param:ColorInt val color: Int,
    )

    private var segments: List<Segment> = emptyList()

    @ColorInt private var trackColor: Int = 0x22FFFFFF
    private var revealProgress: Float = 1f
    private var revealAnimator: ValueAnimator? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(items: List<Segment>, @ColorInt track: Int) {
        segments = items.filter { it.value > 0 }
        trackColor = track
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
            duration = 560L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                revealProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun finishRevealImmediately() {
        revealAnimator?.cancel()
        revealAnimator = null
        revealProgress = 1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(context.dp(240), widthMeasureSpec),
            resolveSize(context.dp(10), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f

        paint.color = trackColor
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, paint)

        val total = segments.sumOf { it.value }.toFloat()
        if (total <= 0f || segments.isEmpty()) return

        val gap = if (segments.size > 1) context.dpF(3.5f) else 0f
        val totalTrackW = (w - gap * (segments.size - 1)).coerceAtLeast(1f)
        val usableW = totalTrackW * revealProgress
        val minSegW = if (revealProgress > 0.1f) min(h * 0.6f, usableW / segments.size.toFloat()) else 0f
        val widths = computeStackedWidths(segments.map { it.value }, usableW, minSegW)
        var cursor = 0f
        segments.forEachIndexed { idx, seg ->
            val segW = widths[idx]
            val right = (cursor + segW).coerceAtMost(w)
            if (right > cursor) {
                paint.color = seg.color
                rect.set(cursor, 0f, right, h)
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
            cursor = right + if (idx < segments.lastIndex) gap else 0f
        }
    }
}

internal fun computeStackedWidths(
    values: List<Int>,
    usableWidth: Float,
    minSegmentWidth: Float,
): FloatArray {
    val n = values.size
    val out = FloatArray(n)
    if (n == 0 || usableWidth <= 0f) return out
    val total = values.sumOf { it.coerceAtLeast(0) }.toFloat()
    if (total <= 0f) return out
    val floor = minSegmentWidth.coerceIn(0f, usableWidth / n.toFloat())
    val pinned = BooleanArray(n)
    var remainingW = usableWidth
    var remainingSum = total
    while (true) {
        var newlyPinned = false
        for (i in 0 until n) {
            if (pinned[i]) continue
            val share = remainingW * (values[i].coerceAtLeast(0) / remainingSum)
            if (share < floor) {
                pinned[i] = true
                out[i] = floor
                remainingW = (remainingW - floor).coerceAtLeast(0f)
                remainingSum -= values[i].coerceAtLeast(0)
                newlyPinned = true
            }
        }
        if (!newlyPinned || remainingSum <= 0f) break
    }
    if (remainingSum > 0f) {
        for (i in 0 until n) {
            if (!pinned[i]) {
                out[i] = remainingW * (values[i].coerceAtLeast(0) / remainingSum)
            }
        }
    }
    return out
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

private fun drawMiniStar(
    canvas: Canvas,
    cx: Float,
    cy: Float,
    r: Float,
    @ColorInt color: Int,
    paint: Paint,
    path: Path,
) {
    path.reset()
    path.moveTo(cx, cy - r)
    path.lineTo(cx + r * 0.28f, cy - r * 0.28f)
    path.lineTo(cx + r, cy)
    path.lineTo(cx + r * 0.28f, cy + r * 0.28f)
    path.lineTo(cx, cy + r)
    path.lineTo(cx - r * 0.28f, cy + r * 0.28f)
    path.lineTo(cx - r, cy)
    path.lineTo(cx - r * 0.28f, cy - r * 0.28f)
    path.close()
    paint.color = color
    canvas.drawPath(path, paint)
}
