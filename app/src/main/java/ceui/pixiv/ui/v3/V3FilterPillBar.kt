package ceui.pixiv.ui.v3

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnLayout
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.lisa.R
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.motion.WitMotionCurves
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import kotlin.math.max

/**
 * V3 页内单选筛选胶囊条（对齐 `CommunityNotificationFragment` 互动通知筛选条规范）：
 * - 全圆胶囊（999dp）、34dp 可见高度 + 上下各 7dp 透明沿组成 48dp 触控热区；
 * - 未选：`alpha08` 底 + `alpha15` 描边 + `v3_text_2` 500 字重；
 * - 选中：弹簧滑动高亮胶囊（`alpha20` 底 + `alpha30` 描边）+ `textAccent` 600 字重平滑变色；
 * - 满宽横滑无裁边渐隐，底部配通栏 1px `hairline_divider`；宽屏（> 720dp）左右留白与 720dp 内容列对齐。
 */
internal class V3FilterPillBar(
    context: Context,
    labels: List<CharSequence>,
    showDivider: Boolean = true,
    onSelect: (Int) -> Unit,
) : LinearLayout(context) {

    internal var motionEnabledProvider: () -> Boolean = ::motionEnabled

    private val palette = V3Palette.from(context)
    private val surfaceBg = context.color(R.color.v3_bg)
    private val idleTextColor = context.color(R.color.v3_text_2)
    private val activeTextColor = palette.textAccent
    private val insetY = context.dp(7)
    private val basePadX = context.dp(16)
    private val padY = context.dp(6)
    private val maxColumnWidth = context.dp(720)
    private val strokePx = context.hairlinePx().toFloat().coerceAtLeast(1f)
    private var selectedIndex = -1
    private var laidOut = false

    private val strip = GlidingPillStrip(context)

    private val scroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipToPadding = false
        setPadding(basePadX, padY, basePadX, padY)
        addView(strip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private val divider = View(context).apply {
        setBackgroundResource(R.drawable.hairline_divider)
    }

    private val chips: List<TextView>

    init {
        orientation = VERTICAL
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (showDivider) {
            addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, 1))
        }

        chips = labels.mapIndexed { index, text ->
            buildChip(text).also { chip ->
                chip.setOnClickListener {
                    if (index != selectedIndex) {
                        WitHaptics.selection(it)
                    }
                    onSelect(index)
                }
                strip.addView(
                    chip,
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        if (index > 0) marginStart = context.dp(8)
                    },
                )
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val edge = maxOf(basePadX, (w - maxColumnWidth) / 2 + basePadX)
        if (scroller.paddingStart != edge || scroller.paddingEnd != edge) {
            scroller.setPaddingRelative(edge, padY, edge, padY)
        }
    }

    override fun onDetachedFromWindow() {
        strip.cancelAnimation()
        super.onDetachedFromWindow()
    }

    fun select(index: Int) {
        if (index !in chips.indices) return
        val previousIndex = selectedIndex
        val changed = previousIndex != index
        selectedIndex = index
        val shouldAnimate = changed && laidOut && previousIndex in chips.indices && motionEnabledProvider()
        chips.forEachIndexed { i, chip ->
            val selected = i == index
            chip.isSelected = selected
            chip.typeface = context.v3Font(if (selected) 600 else 500)
            if (!shouldAnimate) {
                chip.setTextColor(if (selected) activeTextColor else idleTextColor)
                applyChipBackground(chip, selected = selected)
            } else {
                // Any chip outside the active transition pair (e.g., from an interrupted prior
                // glide A -> B -> C) must immediately settle back to idle instead of staying tinted.
                if (i != index && i != previousIndex) {
                    chip.setTextColor(idleTextColor)
                }
                // Keep inactive pill stroke calm while the spring highlight capsule glides into place.
                applyChipBackground(chip, selected = false)
            }
        }
        strip.moveHighlightTo(
            target = chips[index],
            fromChip = chips.getOrNull(previousIndex),
            animate = shouldAnimate,
        )
        if (changed) {
            revealInScroll(chips[index])
        }
    }

    internal fun activePillBoundsForTest(): RectF = strip.currentBoundsCopy()

    private fun buildChip(text: CharSequence): TextView = context.label(text, 13f, 500, idleTextColor).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        isSingleLine = true
        minHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
        isClickable = true
        isFocusable = true
        pressScale()
        applyChipBackground(this, selected = false)
    }

    private fun applyChipBackground(chip: TextView, selected: Boolean) {
        if (selected) {
            // Selected fill + stroke are painted by GlidingPillStrip behind the chip for zero seam.
            chip.background = null
            return
        }
        val pillBg = shape(context.dpF(999f), palette.alpha08, palette.alpha15, context.hairlinePx())
        chip.background = ZeroPaddingInsetDrawable(pillBg, 0, insetY, 0, insetY)
    }

    private fun revealInScroll(chip: TextView) {
        chip.doOnLayout {
            val contentWidth = scroller.width - scroller.paddingLeft - scroller.paddingRight
            if (contentWidth <= 0) return@doOnLayout
            val target = when {
                chip.left < scroller.scrollX -> chip.left
                chip.right > scroller.scrollX + contentWidth -> chip.right - contentWidth
                else -> null
            }?.coerceAtLeast(0)
            if (target != null) {
                if (laidOut && motionEnabledProvider()) scroller.smoothScrollTo(target, 0) else scroller.scrollTo(target, 0)
            }
            laidOut = true
        }
    }

    private inner class GlidingPillStrip(context: Context) : LinearLayout(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ColorUtils.compositeColors(palette.alpha20, surfaceBg)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = palette.alpha30
        }
        private val pillRect = RectF()
        private val strokeRect = RectF()
        private var currentLeft = -1f
        private var currentRight = -1f
        private var activeTarget: TextView? = null
        private var springAnim: SpringAnimation? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setWillNotDraw(false)
        }

        fun currentBoundsCopy(): RectF = RectF(pillRect)

        fun moveHighlightTo(target: TextView, fromChip: TextView?, animate: Boolean) {
            activeTarget = target
            if (target.width > 0) {
                applyTarget(target, fromChip, animate)
            } else {
                target.doOnLayout {
                    if (activeTarget === target) {
                        applyTarget(target, fromChip = null, animate = false)
                    }
                }
            }
        }

        fun cancelAnimation() {
            springAnim?.cancel()
            springAnim = null
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val target = activeTarget ?: return
            if (springAnim?.isRunning != true && target.width > 0) {
                currentLeft = target.left.toFloat()
                currentRight = target.right.toFloat()
                updatePillRect(target)
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (pillRect.width() <= 0f || pillRect.height() <= 0f) return
            val radius = pillRect.height() * 0.5f
            canvas.drawRoundRect(pillRect, radius, radius, fillPaint)
            val halfStroke = strokePx * 0.5f
            strokeRect.set(
                pillRect.left + halfStroke,
                pillRect.top + halfStroke,
                pillRect.right - halfStroke,
                pillRect.bottom - halfStroke,
            )
            val strokeRadius = max(0f, strokeRect.height() * 0.5f)
            canvas.drawRoundRect(strokeRect, strokeRadius, strokeRadius, strokePaint)
        }

        private fun applyTarget(target: TextView, fromChip: TextView?, animate: Boolean) {
            val targetLeft = target.left.toFloat()
            val targetRight = target.right.toFloat()
            springAnim?.cancel()
            springAnim = null
            if (!animate || currentLeft < 0f || currentRight <= currentLeft) {
                currentLeft = targetLeft
                currentRight = targetRight
                updatePillRect(target)
                chips.forEach { chip ->
                    val isTarget = chip === target
                    chip.setTextColor(if (isTarget) activeTextColor else idleTextColor)
                    applyChipBackground(chip, selected = isTarget)
                }
                invalidate()
                return
            }
            val startLeft = currentLeft
            val startRight = currentRight
            val targetStartColor = target.currentTextColor
            val fromStartColor = fromChip?.currentTextColor ?: activeTextColor
            val holder = FloatValueHolder(0f)
            val anim = SpringAnimation(holder).apply {
                spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                    stiffness = WitMotionCurves.PILL_STIFFNESS
                    dampingRatio = WitMotionCurves.PILL_DAMPING
                }
                minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
                addUpdateListener { _, value, _ ->
                    val rawP = value / WitMotionCurves.SPRING_SCALE
                    val pClamped = rawP.coerceIn(0f, 1f)
                    currentLeft = WitMotionCurves.lerp(startLeft, targetLeft, rawP)
                    currentRight = WitMotionCurves.lerp(startRight, targetRight, rawP)
                    if (currentRight < currentLeft + 1f) {
                        currentRight = currentLeft + 1f
                    }
                    updatePillRect(target)
                    val colorT = WitMotionCurves.smoothstep(pClamped)
                    target.setTextColor(ColorUtils.blendARGB(targetStartColor, activeTextColor, colorT))
                    if (fromChip != null && fromChip !== target) {
                        fromChip.setTextColor(ColorUtils.blendARGB(fromStartColor, idleTextColor, colorT))
                    }
                    invalidate()
                }
                addEndListener { sAnim, _, _, _ ->
                    if (springAnim === sAnim) springAnim = null
                    if (activeTarget === target) {
                        currentLeft = target.left.toFloat()
                        currentRight = target.right.toFloat()
                        updatePillRect(target)
                        chips.forEach { chip ->
                            val isTarget = chip === target
                            chip.setTextColor(if (isTarget) activeTextColor else idleTextColor)
                            if (isTarget) applyChipBackground(chip, selected = true)
                        }
                        invalidate()
                    }
                }
            }
            springAnim = anim
            anim.start()
        }

        private fun updatePillRect(target: TextView) {
            val top = (target.top + insetY).toFloat()
            val bottom = (target.bottom - insetY).toFloat().coerceAtLeast(top + 1f)
            pillRect.set(currentLeft, top, currentRight, bottom)
        }
    }
}
