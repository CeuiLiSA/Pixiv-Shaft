package ceui.pixiv.ui.artlist

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import ceui.lisa.R
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font

/**
 * Editorial typographic primary-destination tab bar for [ArtlistsFragment].
 *
 * Separates top-level navigation (`发现画单 / 为你推荐 / 我创建的 / 我收藏的`) from secondary
 * filter/sort controls by removing pill bubbles completely: active items use bold primary ink +
 * a smoothly gliding theme-gradient underline indicator, while inactive items stay calm muted ink.
 */
internal class ArtlistScopeTabBar(
    context: Context,
    labels: List<CharSequence>,
    showDivider: Boolean = true,
    private val onSelect: (Int) -> Unit,
    private val onReselect: ((Int) -> Unit)? = null,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private val surfaceBg = context.color(R.color.v3_bg)
    private val indicatorGradientColors = artlistThemeAccentGradientColors(palette, surfaceBg)
    private val activeTextColor = context.color(R.color.v3_text_1)
    private val idleTextColor = context.color(R.color.v3_text_2)
    private val tabPadX = context.dp(12)
    private val baseOuterEdgePad = context.dp(4) // 4dp + 12dp tab padding = 16dp optical card edge
    private val maxColumnWidth = context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP)

    private var selectedIndex = -1
    private var laidOut = false

    private val track = IndicatorTrackLayout(context)
    private val strip = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val scroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipToPadding = false
        setPaddingRelative(baseOuterEdgePad, 0, baseOuterEdgePad, 0)
        addView(track, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }
    private val divider = View(context).apply {
        setBackgroundColor(palette.cardHairline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val tabViews: List<TextView>

    init {
        orientation = VERTICAL
        track.addView(strip, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (showDivider) {
            addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, context.hairlinePx()))
        }

        tabViews = labels.mapIndexed { index, text ->
            buildTab(text, index).also { tab ->
                tab.setOnClickListener { v ->
                    if (index == selectedIndex) {
                        WitHaptics.tick(v)
                        onReselect?.invoke(index)
                    } else {
                        WitHaptics.selection(v)
                        select(index, animate = true)
                        onSelect(index)
                    }
                }
                strip.addView(tab, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val edge = maxOf(baseOuterEdgePad, (w - maxColumnWidth) / 2 + baseOuterEdgePad)
        if (scroller.paddingStart != edge || scroller.paddingEnd != edge) {
            scroller.setPaddingRelative(edge, 0, edge, 0)
        }
    }

    override fun onDetachedFromWindow() {
        track.cancelAnimation()
        super.onDetachedFromWindow()
    }

    fun setDividerVisible(visible: Boolean) {
        divider.isVisible = visible
    }

    fun select(index: Int, animate: Boolean = false) {
        if (index !in tabViews.indices) return
        val changed = selectedIndex != index
        selectedIndex = index
        tabViews.forEachIndexed { i, tab ->
            val selected = i == index
            tab.isSelected = selected
            tab.typeface = context.v3Font(if (selected) 700 else 500)
            tab.setTextColor(if (selected) activeTextColor else idleTextColor)
            tab.textSize = if (selected) 15f else 14.5f
        }
        val target = tabViews[index]
        track.moveIndicatorTo(target, animate = animate && changed && laidOut && motionEnabled())
        if (changed) {
            revealInScroll(target)
        }
    }

    private fun buildTab(text: CharSequence, index: Int): TextView =
        context.label(text, 14.5f, 500, idleTextColor).apply {
            gravity = Gravity.CENTER
            isSingleLine = true
            maxLines = 1
            minHeight = context.dp(48)
            setPadding(tabPadX, context.dp(10), tabPadX, context.dp(12))
            background = ZeroPaddingInsetDrawable(
                RippleDrawable(
                    ColorStateList.valueOf(palette.alpha15),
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
            val edge = scroller.paddingStart + tabPadX
            val left = tab.left - edge
            val right = tab.right + edge - scroller.width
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

    private inner class IndicatorTrackLayout(context: Context) : FrameLayout(context) {
        private val indicatorHeightPx = context.dpF(3f)
        private val indicatorBottomOffsetPx = context.dpF(1f)
        private val indicatorMinWidthPx = context.dpF(20f)
        private val indicatorMaxWidthPx = context.dpF(34f)
        private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val indicatorRect = RectF()

        private var indicatorLeft = -1f
        private var indicatorRight = -1f
        private var shaderStart = Float.NaN
        private var shaderEnd = Float.NaN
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
                invalidate()
            }
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (indicatorLeft < 0f || indicatorRight <= indicatorLeft || height <= 0) return
            val bottom = height - indicatorBottomOffsetPx
            val top = bottom - indicatorHeightPx
            indicatorRect.set(indicatorLeft, top, indicatorRight, bottom)
            if (shaderStart != indicatorLeft || shaderEnd != indicatorRight) {
                shaderStart = indicatorLeft
                shaderEnd = indicatorRight
                indicatorPaint.shader = LinearGradient(
                    indicatorLeft,
                    0f,
                    indicatorRight,
                    0f,
                    indicatorGradientColors[0],
                    indicatorGradientColors[1],
                    Shader.TileMode.CLAMP,
                )
            }
            val radius = indicatorHeightPx * 0.5f
            canvas.drawRoundRect(indicatorRect, radius, radius, indicatorPaint)
        }

        private fun applyTargetBounds(target: TextView, animate: Boolean) {
            val (targetLeft, targetRight) = indicatorSpanFor(target)
            animator?.cancel()
            animator = null
            if (!animate || indicatorLeft < 0f || indicatorRight <= indicatorLeft) {
                indicatorLeft = targetLeft
                indicatorRight = targetRight
                invalidate()
                return
            }
            val startLeft = indicatorLeft
            val startRight = indicatorRight
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220L
                interpolator = FastOutSlowInInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    indicatorLeft = startLeft + (targetLeft - startLeft) * t
                    indicatorRight = startRight + (targetRight - startRight) * t
                    invalidate()
                }
                start()
            }
        }

        private fun indicatorSpanFor(tab: TextView): Pair<Float, Float> {
            val contentWidth = (tab.width - tab.paddingStart - tab.paddingEnd).toFloat().coerceAtLeast(0f)
            val desiredWidth = (contentWidth * 0.62f).coerceIn(indicatorMinWidthPx, indicatorMaxWidthPx)
            val clampedWidth = desiredWidth.coerceAtMost(tab.width.toFloat())
            val centerX = tab.left + tab.width * 0.5f
            return (centerX - clampedWidth * 0.5f) to (centerX + clampedWidth * 0.5f)
        }
    }
}

/**
 * Quiet V3 sliding segmented capsule for mutually exclusive content ratings (`全部 | 全年龄 | NSFW`).
 *
 * Uses a neutral surface track with a gliding elevated card thumb so rating selection never clashes
 * with purple primary actions or shouts red when NSFW is not selected; NSFW blooms into harmonized
 * rose only when explicitly active.
 */
internal class ArtlistRatingSegmentedControl(
    context: Context,
    private val options: List<Option>,
    private val onSelect: (String) -> Unit,
) : FrameLayout(context) {

    internal data class Option(
        val key: String,
        val label: CharSequence,
        val roseAccent: Boolean = false,
    )

    private val palette = V3Palette.from(context)
    private val surfaceBg = context.color(R.color.v3_bg)
    private val activeNeutralText = context.color(R.color.v3_text_1)
    private val idleText = context.color(R.color.v3_text_2)
    private val activeRoseText = ArtlistRoseAccent.textColor(palette)
    private val neutralThumbFill = if (palette.isDark) {
        ColorUtils.blendARGB(palette.cardFill, Color.WHITE, 0.08f)
    } else {
        palette.cardFill
    }
    private val roseThumbFill = ColorUtils.compositeColors(
        ArtlistRoseAccent.badgeFill(palette),
        neutralThumbFill,
    )
    private val neutralThumbStroke = palette.cardHairline
    private val roseThumbStroke = ArtlistRoseAccent.badgeStroke(palette)

    private var selectedIndex = 0
    private var laidOut = false
    private val track = SlidingTrackLayout(context)
    private val segments: List<TextView>

    init {
        minimumHeight = context.dp(44)
        clipChildren = false
        clipToPadding = false

        val trackFill = ColorUtils.compositeColors(palette.alpha08, surfaceBg)
        val insetPad = context.dp(3)
        track.minimumHeight = context.dp(34)
        track.background = shape(context.dpF(999f), trackFill, palette.cardHairline, context.hairlinePx())
        track.setPadding(insetPad, insetPad, insetPad, insetPad)

        segments = options.mapIndexed { index, opt ->
            context.label(opt.label, 12.5f, 500, idleText).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                minHeight = context.dp(28)
                setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
                isClickable = true
                isFocusable = true
                pressScale(0.96f)
                setOnClickListener { v ->
                    if (index != selectedIndex) {
                        WitHaptics.selection(v)
                        selectKey(opt.key, animate = true)
                        onSelect(opt.key)
                    } else {
                        WitHaptics.tick(v)
                    }
                }
                ViewCompat.setAccessibilityDelegate(
                    this,
                    object : AccessibilityDelegateCompat() {
                        override fun onInitializeAccessibilityNodeInfo(
                            host: View,
                            info: AccessibilityNodeInfoCompat,
                        ) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = Button::class.java.name
                            info.isSelected = index == selectedIndex
                        }
                    },
                )
                track.addView(this, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
            }
        }

        addView(
            track,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
        )
        renderLabels()
    }

    override fun onDetachedFromWindow() {
        track.cancelAnimation()
        super.onDetachedFromWindow()
    }

    fun selectKey(key: String, animate: Boolean = false) {
        val index = options.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: 0
        val changed = selectedIndex != index
        selectedIndex = index
        renderLabels()
        val target = segments[index]
        val isRose = options[index].roseAccent
        track.moveThumbTo(
            target = target,
            rose = isRose,
            animate = animate && changed && laidOut && motionEnabled(),
        )
        if (!laidOut) {
            target.doOnLayout { laidOut = true }
        }
    }

    private fun renderLabels() {
        segments.forEachIndexed { index, tv ->
            val selected = index == selectedIndex
            val isRose = options[index].roseAccent
            tv.isSelected = selected
            tv.typeface = context.v3Font(if (selected) (if (isRose) 700 else 600) else 500)
            tv.setTextColor(
                when {
                    selected && isRose -> activeRoseText
                    selected -> activeNeutralText
                    else -> idleText
                },
            )
        }
    }

    private inner class SlidingTrackLayout(context: Context) : LinearLayout(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.hairlinePx().toFloat()
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (palette.isDark) 0x26000000 else 0x12000000
        }
        private val thumbRect = RectF()
        private val shadowRect = RectF()
        private val shadowOffsetYPx = context.dpF(1f)

        private var thumbLeft = -1f
        private var thumbRight = -1f
        private var currentFill = neutralThumbFill
        private var currentStroke = neutralThumbStroke
        private var activeTarget: View? = null
        private var activeRose = false
        private var animator: ValueAnimator? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setWillNotDraw(false)
        }

        fun moveThumbTo(target: View, rose: Boolean, animate: Boolean) {
            activeTarget = target
            activeRose = rose
            if (target.width > 0) {
                applyThumb(target, rose, animate)
            } else {
                target.doOnLayout {
                    if (activeTarget === target) {
                        applyThumb(target, rose, animate = false)
                    }
                }
            }
        }

        fun cancelAnimation() {
            animator?.cancel()
            animator = null
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val target = activeTarget ?: return
            if (animator?.isRunning != true && target.width > 0) {
                thumbLeft = target.left.toFloat()
                thumbRight = target.right.toFloat()
                currentFill = if (activeRose) roseThumbFill else neutralThumbFill
                currentStroke = if (activeRose) roseThumbStroke else neutralThumbStroke
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (thumbLeft < 0f || thumbRight <= thumbLeft || height <= 0) return
            val top = paddingTop.toFloat()
            val bottom = (height - paddingBottom).toFloat()
            if (bottom <= top) return
            val radius = (bottom - top) * 0.5f

            if (!palette.isDark) {
                shadowRect.set(thumbLeft, top + shadowOffsetYPx, thumbRight, bottom + shadowOffsetYPx)
                canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)
            }
            thumbRect.set(thumbLeft, top, thumbRight, bottom)
            fillPaint.color = currentFill
            canvas.drawRoundRect(thumbRect, radius, radius, fillPaint)

            val halfStroke = strokePaint.strokeWidth * 0.5f
            thumbRect.inset(halfStroke, halfStroke)
            strokePaint.color = currentStroke
            canvas.drawRoundRect(thumbRect, radius, radius, strokePaint)
        }

        private fun applyThumb(target: View, rose: Boolean, animate: Boolean) {
            val targetLeft = target.left.toFloat()
            val targetRight = target.right.toFloat()
            val targetFill = if (rose) roseThumbFill else neutralThumbFill
            val targetStroke = if (rose) roseThumbStroke else neutralThumbStroke

            animator?.cancel()
            animator = null
            if (!animate || thumbLeft < 0f || thumbRight <= thumbLeft) {
                thumbLeft = targetLeft
                thumbRight = targetRight
                currentFill = targetFill
                currentStroke = targetStroke
                invalidate()
                return
            }

            val startLeft = thumbLeft
            val startRight = thumbRight
            val startFill = currentFill
            val startStroke = currentStroke
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 200L
                interpolator = FastOutSlowInInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    thumbLeft = startLeft + (targetLeft - startLeft) * t
                    thumbRight = startRight + (targetRight - startRight) * t
                    currentFill = ColorUtils.blendARGB(startFill, targetFill, t)
                    currentStroke = ColorUtils.blendARGB(startStroke, targetStroke, t)
                    invalidate()
                }
                start()
            }
        }
    }
}

/**
 * Compact anchored trigger for [ceui.pixiv.witstudio.widget.WitLiquidGlassMenu] sort & rating menus.
 *
 * Keeps a comfortable 44dp touch target wrapping a crisp 32dp capsule surface with optional leading
 * icon and a chevron that rotates smoothly `0° ↔ 180°` in sync with the Liquid Glass menu state.
 */
internal class ArtlistDropdownTrigger(
    context: Context,
) : FrameLayout(context) {

    internal enum class Tone {
        NEUTRAL,
        ACCENT,
        ROSE,
    }

    private val palette = V3Palette.from(context)
    private val surfaceBg = context.color(R.color.v3_bg)

    private val leadingIcon = ImageView(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val labelView = context.label("", 12.5f, 600, context.color(R.color.v3_text_1)).apply {
        fontFeatureSettings = "tnum"
        isSingleLine = true
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val chevronView = ImageView(context).apply {
        setImageResource(R.drawable.ic_baseline_keyboard_arrow_down_24)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val surface = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isDuplicateParentStateEnabled = true
        minimumHeight = context.dp(32)
        setPadding(context.dp(10), context.dp(5), context.dp(6), context.dp(5))
        addView(
            leadingIcon,
            LinearLayout.LayoutParams(context.dp(15), context.dp(15)).apply {
                marginEnd = context.dp(4)
            },
        )
        addView(
            labelView,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            chevronView,
            LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply {
                marginStart = context.dp(2)
            },
        )
    }

    /** Anchor passed to [ceui.pixiv.witstudio.widget.WitLiquidGlassMenu.show] for exact droplet morphing. */
    val anchorSurface: View get() = surface

    private var expanded = false
    private var currentPlatterColor = ColorUtils.compositeColors(palette.alpha08, surfaceBg)

    val platterColor: Int get() = currentPlatterColor

    init {
        minimumHeight = context.dp(44)
        minimumWidth = context.dp(44)
        isClickable = true
        isFocusable = true
        clipChildren = false
        clipToPadding = false
        pressScale(0.95f)

        addView(
            surface,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
        )
        ViewCompat.setAccessibilityDelegate(
            this,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            },
        )
    }

    fun render(
        label: CharSequence,
        tone: Tone = Tone.NEUTRAL,
        @DrawableRes leadingIconRes: Int = 0,
        contentDescriptionText: CharSequence = label,
    ) {
        labelView.text = label
        contentDescription = contentDescriptionText

        val fg = when (tone) {
            Tone.NEUTRAL -> context.color(R.color.v3_text_1)
            Tone.ACCENT -> palette.textAccent
            Tone.ROSE -> ArtlistRoseAccent.textColor(palette)
        }
        val iconTint = when (tone) {
            Tone.NEUTRAL -> context.color(R.color.v3_text_2)
            Tone.ACCENT -> palette.textAccent
            Tone.ROSE -> ArtlistRoseAccent.textColor(palette)
        }
        val fill = when (tone) {
            Tone.NEUTRAL -> ColorUtils.compositeColors(palette.alpha08, surfaceBg)
            Tone.ACCENT -> ColorUtils.compositeColors(palette.alpha15, surfaceBg)
            Tone.ROSE -> ColorUtils.compositeColors(ArtlistRoseAccent.badgeFill(palette), surfaceBg)
        }
        val stroke = when (tone) {
            Tone.NEUTRAL -> palette.cardHairline
            Tone.ACCENT -> palette.alpha30
            Tone.ROSE -> ArtlistRoseAccent.badgeStroke(palette)
        }
        currentPlatterColor = fill

        labelView.setTextColor(fg)
        labelView.typeface = context.v3Font(if (tone == Tone.ROSE) 700 else 600)
        chevronView.imageTintList = ColorStateList.valueOf(iconTint)

        if (leadingIconRes != 0) {
            leadingIcon.setImageResource(leadingIconRes)
            leadingIcon.imageTintList = ColorStateList.valueOf(iconTint)
            leadingIcon.isVisible = true
        } else {
            leadingIcon.isVisible = false
        }

        val pill = shape(context.dpF(999f), fill, stroke, context.hairlinePx())
        surface.background = context.ripple(pill, shape(context.dpF(999f), Color.WHITE))
    }

    fun setExpanded(expanded: Boolean) {
        if (this.expanded == expanded) return
        this.expanded = expanded
        val targetRotation = if (expanded) 180f else 0f
        chevronView.animate().cancel()
        if (motionEnabled()) {
            chevronView.animate()
                .rotation(targetRotation)
                .setDuration(190L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            chevronView.rotation = targetRotation
        }
    }
}
