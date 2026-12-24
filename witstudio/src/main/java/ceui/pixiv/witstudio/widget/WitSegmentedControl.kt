package ceui.pixiv.witstudio.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.annotation.StringRes
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnLayout
import ceui.pixiv.witstudio.R
import ceui.pixiv.witstudio.haptic.ThresholdHapticState
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.internal.WitLiquidGlassPhysics
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * Quiet V3 sliding segmented capsule with 120Hz coupled spring physics, asymmetric liquid-stretch
 * glide, tactile press bloom, interactive finger drag-to-scrub, rubber-band edge wall squish,
 * and continuous real-time label illumination.
 *
 * Built on [WitLiquidGlassPhysics] so segmented switches across the app share the exact same
 * physical weight and crisp haptic rhythm as [WitLiquidGlassTabBar], while keeping a calm V3
 * recessed track and luminous elevated pill thumb when settled.
 */
public open class WitSegmentedControl @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** Segment definition with optional per-item active accent colors (e.g. rose for NSFW). */
    public data class Item(
        val key: String,
        val label: CharSequence,
        @param:ColorInt val activeTextColor: Int? = null,
        @param:ColorInt val activeThumbFill: Int? = null,
        @param:ColorInt val activeThumbStroke: Int? = null,
        val activeFontWeight: Int = 600,
    )

    /** Selection callback interface (Java & Kotlin friendly). */
    public interface OnSegmentSelectedListener {
        public fun onSelect(index: Int, key: String)
        public fun onReselect(index: Int, key: String) {}
    }

    /** Segment layout bounds in track-local coordinates. */
    internal data class SegmentBounds(
        val left: Float,
        val right: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(1f)
        val center: Float get() = (left + right) * 0.5f
    }

    internal class MutableThumbGeometry(
        var left: Float = 0f,
        var right: Float = 0f,
        var top: Float = 0f,
        var bottom: Float = 0f,
        var lift: Float = 0f,
        var velocityStretch: Float = 0f,
        var trackScaleX: Float = 1f,
        var trackScaleY: Float = 1f,
        var trackShiftX: Float = 0f,
    )

    internal data class ThumbGeometry(
        val left: Float,
        val right: Float,
        val top: Float,
        val bottom: Float,
        val lift: Float,
        val velocityStretch: Float,
        val trackScaleX: Float,
        val trackScaleY: Float,
        val trackShiftX: Float,
    )

    internal data class EdgeOverDrag(
        val targetCenterX: Float,
        val overShiftPx: Float,
        val wallSquish: Float,
    )

    /**
     * Pure deterministic coupled spring physics engine for the sliding capsule thumb.
     * Substepped at 240Hz for frame-rate independence and independently unit-testable without
     * Android Choreographer dependencies.
     */
    internal class ThumbPhysics {
        val leftEdge = WitLiquidGlassPhysics.SpringState(0f, 0f)
        val rightEdge = WitLiquidGlassPhysics.SpringState(0f, 0f)
        val pressLift = WitLiquidGlassPhysics.SpringState(0f, 0f)
        val velocityStretch = WitLiquidGlassPhysics.SpringState(0f, 0f)
        val wallSquish = WitLiquidGlassPhysics.SpringState(0f, 0f)
        val trackScale = WitLiquidGlassPhysics.SpringState(1f, 0f)
        val trackShiftX = WitLiquidGlassPhysics.SpringState(0f, 0f)
        val colorBlend = WitLiquidGlassPhysics.SpringState(1f, 0f)

        var pressed: Boolean = false
        var dragging: Boolean = false
        var targetLeft: Float = 0f
        var targetRight: Float = 0f
        var targetWallSquish: Float = 0f
        var targetTrackShiftX: Float = 0f
        var initialized: Boolean = false

        val currentCenter: Float get() = (leftEdge.value + rightEdge.value) * 0.5f
        val targetCenter: Float get() = (targetLeft + targetRight) * 0.5f

        fun snapTo(left: Float, right: Float) {
            leftEdge.snap(left)
            rightEdge.snap(right)
            pressLift.snap(0f)
            velocityStretch.snap(0f)
            wallSquish.snap(0f)
            trackScale.snap(1f)
            trackShiftX.snap(0f)
            colorBlend.snap(1f)
            targetLeft = left
            targetRight = right
            targetWallSquish = 0f
            targetTrackShiftX = 0f
            pressed = false
            dragging = false
            initialized = true
        }

        fun setTarget(left: Float, right: Float) {
            targetLeft = left
            targetRight = right
        }

        fun beginColorTransition() {
            colorBlend.snap(0f)
        }

        fun pulseReselect() {
            pressLift.velocity = max(pressLift.velocity, RESELECT_PULSE_VELOCITY)
        }

        fun step(dtSec: Float, density: Float): Boolean {
            val totalDt = dtSec.coerceIn(0f, WitLiquidGlassPhysics.MAX_FRAME_DT_SEC)
            if (totalDt <= 0f) return !isSettled()

            val steps = max(1, (totalDt / WitLiquidGlassPhysics.MAX_PHYSICS_SUBSTEP_SEC).toInt() + 1)
            val subDt = totalDt / steps
            val safeDensity = density.coerceAtLeast(0.5f)

            val liftTarget = if (pressed) 1f else 0f
            val liftStiff = if (pressed) LIFT_PRESS_STIFFNESS else LIFT_RELEASE_STIFFNESS
            val liftDamp = if (pressed) LIFT_PRESS_DAMPING else LIFT_RELEASE_DAMPING

            val trackTargetScale = if (pressed) TRACK_PRESS_SCALE else 1f
            val trackStiff = if (pressed) TRACK_PRESS_STIFFNESS else TRACK_RELEASE_STIFFNESS
            val trackDamp = if (pressed) TRACK_PRESS_DAMPING else TRACK_RELEASE_DAMPING

            val effWallSquish = if (dragging) targetWallSquish else 0f
            val effTrackShiftX = if (dragging) targetTrackShiftX else 0f
            val shiftStiff = if (dragging) PULL_ACTIVE_STIFFNESS else TRACK_RELEASE_STIFFNESS
            val shiftDamp = if (dragging) PULL_ACTIVE_DAMPING else TRACK_RELEASE_DAMPING

            val blendZonePx = ASYMMETRIC_BLEND_ZONE_DP * safeDensity

            repeat(steps) {
                val centerDelta = targetCenter - currentCenter
                val dirStrength = (abs(centerDelta) / blendZonePx).coerceIn(0f, 1f)
                val movingRight = centerDelta > 0f

                val leftStiff: Float
                val leftDamp: Float
                val rightStiff: Float
                val rightDamp: Float
                if (dragging) {
                    leftStiff = DRAG_STIFFNESS
                    leftDamp = DRAG_DAMPING
                    rightStiff = DRAG_STIFFNESS
                    rightDamp = DRAG_DAMPING
                } else {
                    val leftGoalStiff = if (movingRight) TRAILING_STIFFNESS else LEADING_STIFFNESS
                    val leftGoalDamp = if (movingRight) TRAILING_DAMPING else LEADING_DAMPING
                    val rightGoalStiff = if (movingRight) LEADING_STIFFNESS else TRAILING_STIFFNESS
                    val rightGoalDamp = if (movingRight) LEADING_DAMPING else TRAILING_DAMPING
                    leftStiff = SETTLE_STIFFNESS + (leftGoalStiff - SETTLE_STIFFNESS) * dirStrength
                    leftDamp = SETTLE_DAMPING + (leftGoalDamp - SETTLE_DAMPING) * dirStrength
                    rightStiff = SETTLE_STIFFNESS + (rightGoalStiff - SETTLE_STIFFNESS) * dirStrength
                    rightDamp = SETTLE_DAMPING + (rightGoalDamp - SETTLE_DAMPING) * dirStrength
                }

                leftEdge.step(targetLeft, leftStiff, leftDamp, subDt)
                rightEdge.step(targetRight, rightStiff, rightDamp, subDt)
                pressLift.step(liftTarget, liftStiff, liftDamp, subDt)
                trackScale.step(trackTargetScale, trackStiff, trackDamp, subDt)
                trackShiftX.step(effTrackShiftX, shiftStiff, shiftDamp, subDt)
                wallSquish.step(effWallSquish, WALL_SQUISH_STIFFNESS, WALL_SQUISH_DAMPING, subDt)
                colorBlend.step(1f, COLOR_BLEND_STIFFNESS, COLOR_BLEND_DAMPING, subDt)

                val centerVelPxPerSec = (leftEdge.velocity + rightEdge.velocity) * 0.5f
                val vxDpPerSec = abs(centerVelPxPerSec) / safeDensity
                val velTarget = (vxDpPerSec / VEL_NORM_DP_PER_SEC).coerceIn(0f, 1f)
                velocityStretch.step(velTarget, VEL_STRETCH_STIFFNESS, VEL_STRETCH_DAMPING, subDt)
            }

            if (isSettled()) {
                leftEdge.snap(targetLeft)
                rightEdge.snap(targetRight)
                pressLift.snap(liftTarget)
                velocityStretch.snap(0f)
                wallSquish.snap(effWallSquish)
                trackScale.snap(trackTargetScale)
                trackShiftX.snap(effTrackShiftX)
                colorBlend.snap(1f)
                return false
            }
            return true
        }

        fun isSettled(): Boolean {
            val liftTarget = if (pressed) 1f else 0f
            val trackTargetScale = if (pressed) TRACK_PRESS_SCALE else 1f
            val effWallSquish = if (dragging) targetWallSquish else 0f
            val effTrackShiftX = if (dragging) targetTrackShiftX else 0f
            return leftEdge.isSettled(targetLeft, 0.30f, 3.5f) &&
                rightEdge.isSettled(targetRight, 0.30f, 3.5f) &&
                pressLift.isSettled(liftTarget, 0.004f, 0.04f) &&
                velocityStretch.isSettled(0f, 0.005f, 0.04f) &&
                wallSquish.isSettled(effWallSquish, 0.005f, 0.04f) &&
                trackScale.isSettled(trackTargetScale, 0.0008f, 0.01f) &&
                trackShiftX.isSettled(effTrackShiftX, 0.20f, 2.5f) &&
                colorBlend.isSettled(1f, 0.005f, 0.04f)
        }

        fun evaluateGeometry(
            baseTop: Float,
            baseBottom: Float,
            density: Float,
        ): ThumbGeometry {
            val out = MutableThumbGeometry()
            evaluateGeometryInto(baseTop, baseBottom, density, out)
            return ThumbGeometry(
                left = out.left,
                right = out.right,
                top = out.top,
                bottom = out.bottom,
                lift = out.lift,
                velocityStretch = out.velocityStretch,
                trackScaleX = out.trackScaleX,
                trackScaleY = out.trackScaleY,
                trackShiftX = out.trackShiftX,
            )
        }

        fun evaluateGeometryInto(
            baseTop: Float,
            baseBottom: Float,
            density: Float,
            out: MutableThumbGeometry,
        ) {
            val safeDensity = density.coerceAtLeast(0.5f)
            val baseH = (baseBottom - baseTop).coerceAtLeast(1f)
            val baseCy = (baseTop + baseBottom) * 0.5f
            val rawLeft = leftEdge.value
            val rawRight = rightEdge.value
            val cx = (rawLeft + rawRight) * 0.5f
            val rawW = abs(rawRight - rawLeft).coerceAtLeast(baseH)

            val liftVal = pressLift.value.coerceIn(-0.18f, 1.20f)
            val liftActive = liftVal.coerceIn(0f, 1f)
            val vStretch = velocityStretch.value.coerceIn(VEL_REBOUND_MIN, 1.15f)
            val wSquish = wallSquish.value.coerceIn(WALL_SQUISH_REBOUND_MIN, 1.15f)

            val bloomW = rawW + PRESS_BLOOM_W_DP * safeDensity * liftVal
            val bloomH = baseH + PRESS_BLOOM_H_DP * safeDensity * liftVal

            val velScaleX = 1f + VEL_STRETCH_X_MAX * vStretch
            val velScaleY = 1f - VEL_SQUASH_Y_MAX * vStretch
            val wallScaleX = 1f - WALL_SQUASH_X_MAX * wSquish
            val wallScaleY = 1f + WALL_BULGE_Y_MAX * wSquish

            val finalH = (bloomH * velScaleY * wallScaleY).coerceAtLeast(baseH * 0.78f)
            val finalW = max(bloomW * velScaleX * wallScaleX, finalH)

            out.left = cx - finalW * 0.5f
            out.right = cx + finalW * 0.5f
            out.top = baseCy - finalH * 0.5f
            out.bottom = baseCy + finalH * 0.5f
            out.lift = liftActive
            out.velocityStretch = vStretch
            out.trackScaleX = trackScale.value
            out.trackScaleY = trackScale.value
            out.trackShiftX = trackShiftX.value
        }
    }

    private var palette = V3Palette.from(context)
    private val contextInitialIsDark = palette.isDark
    private val contextSurfaceBg = context.color(R.color.wit_bg)
    private val contextIdleText = context.color(R.color.wit_text_2)

    @ColorInt
    private var surfaceBg: Int = contextSurfaceBg

    @ColorInt
    private var idleText: Int = contextIdleText

    @ColorInt
    private var activeThemeText: Int = 0

    @ColorInt
    private var neutralThumbFill: Int = 0

    @ColorInt
    private var neutralThumbStroke: Int = 0

    @ColorInt
    private var thumbShadowTint: Int = Color.BLACK

    private val density: Float = resources.displayMetrics.density.coerceAtLeast(0.5f)
    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var segmentTextSizePx: Float
    private var segmentHorizontalPaddingPx: Int
    private var fillWidth: Boolean

    private var items: List<Item> = emptyList()
    private val segmentViews = ArrayList<SegmentLabelView>(4)
    private var selectedIndex: Int = 0
    private var listener: OnSegmentSelectedListener? = null

    private val track = SlidingTrackLayout(context)
    private val physics = ThumbPhysics()
    private val scratchGeometry = MutableThumbGeometry()
    private val scratchRevealRect = Rect()
    private val wallBumpState = ThresholdHapticState(
        activateThreshold = WALL_BUMP_ACTIVATE,
        deactivateThreshold = WALL_BUMP_DEACTIVATE,
    )

    // Active pointer tracking in unscaled track coordinates
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downTrackX: Float = 0f
    private var downTrackY: Float = 0f
    private var downTimeMs: Long = 0L
    private var dragGrabOffsetX: Float = 0f
    private var initialSelectedIndex: Int = 0
    private var currentHoverIndex: Int = 0
    private var didDrag: Boolean = false
    private var crossedOtherSegment: Boolean = false
    private var yieldHorizontalDragToScrollParent: Boolean = false
    private var pendingReleaseAtMs: Long = 0L

    private var frameLoopRunning: Boolean = false
    private var lastFrameUptimeMs: Long = 0L
    private var laidOut: Boolean = false

    private var startFillColor: Int = 0
    private var targetFillColor: Int = 0
    private var startStrokeColor: Int = 0
    private var targetStrokeColor: Int = 0
    private var currentFillColor: Int = 0
    private var currentStrokeColor: Int = 0

    private val frameRunnable = object : Runnable {
        override fun run() {
            frameLoopRunning = false
            if (!isAttachedToWindow || segmentViews.isEmpty()) {
                return
            }
            val now = SystemClock.uptimeMillis()
            if (pendingReleaseAtMs > 0L) {
                val minReached = now >= downTimeMs + MIN_TAP_BLOOM_MS
                val targetWidth = (physics.targetRight - physics.targetLeft).coerceAtLeast(1f)
                val arrivedClose = abs(physics.currentCenter - physics.targetCenter) <= targetWidth * 0.25f
                if (now >= pendingReleaseAtMs || (minReached && arrivedClose)) {
                    pendingReleaseAtMs = 0L
                    physics.pressed = false
                    physics.dragging = false
                    physics.targetWallSquish = 0f
                    physics.targetTrackShiftX = 0f
                }
            }
            val dtSec = if (lastFrameUptimeMs > 0L) {
                (now - lastFrameUptimeMs).coerceAtLeast(1L) / 1000f
            } else {
                1f / 60f
            }
            lastFrameUptimeMs = now

            val keepRunning = physics.step(dtSec, density) || pendingReleaseAtMs > 0L
            applyFrameVisuals()
            if (keepRunning) {
                scheduleNextFrame()
            } else {
                lastFrameUptimeMs = 0L
                applySettledLabelState()
            }
        }
    }

    init {
        val ta = context.obtainStyledAttributes(attrs, R.styleable.WitSegmentedControl)
        segmentTextSizePx = ta.getDimension(
            R.styleable.WitSegmentedControl_wit_segmentTextSize,
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, DEFAULT_TEXT_SIZE_SP, resources.displayMetrics),
        )
        segmentHorizontalPaddingPx = ta.getDimensionPixelSize(
            R.styleable.WitSegmentedControl_wit_segmentHorizontalPadding,
            context.dp(DEFAULT_HORIZONTAL_PADDING_DP),
        )
        fillWidth = ta.getBoolean(
            R.styleable.WitSegmentedControl_wit_segmentFillWidth,
            false,
        )
        ta.recycle()

        minimumHeight = context.dp(44)
        clipChildren = false
        clipToPadding = false

        val insetPad = context.dp(3)
        track.minimumHeight = context.dp(34)
        track.setPadding(insetPad, insetPad, insetPad, insetPad)
        applyTheme(palette)

        addView(
            track,
            LayoutParams(
                if (fillWidth) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL,
            ),
        )
    }

    /**
     * When `true`, the track stretches to match this control's width and divides space equally
     * across segments (`0dp` + `weight = 1f`). When `false` (default), segments hug their natural
     * text widths and shrink proportionally only when constrained.
     */
    public fun setFillWidth(fill: Boolean) {
        if (fillWidth == fill) return
        fillWidth = fill
        val trackLp = track.layoutParams as? LayoutParams
        if (trackLp != null) {
            trackLp.width = if (fill) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
            track.layoutParams = trackLp
        }
        segmentViews.forEach { tv ->
            tv.layoutParams = buildSegmentLayoutParams(tv)
        }
        track.requestLayout()
    }

    /** Updates segment label text size in `sp` for future and currently attached segments. */
    public fun setSegmentTextSizeSp(sp: Float) {
        val nextPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        if (abs(nextPx - segmentTextSizePx) < 0.01f) return
        segmentTextSizePx = nextPx
        segmentViews.forEach { tv ->
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, nextPx)
            if (!fillWidth) {
                (tv.layoutParams as? LinearLayout.LayoutParams)?.weight = tv.desiredNaturalWidthPx.coerceAtLeast(1f)
            }
        }
        track.requestLayout()
    }

    /** Updates segment horizontal inner padding in `px` for future and currently attached segments. */
    public fun setSegmentHorizontalPaddingPx(px: Int) {
        if (px == segmentHorizontalPaddingPx) return
        segmentHorizontalPaddingPx = px
        val verticalPad = context.dp(4)
        segmentViews.forEach { tv ->
            tv.setPadding(px, verticalPad, px, verticalPad)
            if (!fillWidth) {
                (tv.layoutParams as? LinearLayout.LayoutParams)?.weight = tv.desiredNaturalWidthPx.coerceAtLeast(1f)
            }
        }
        track.requestLayout()
    }

    /** Re-derives track, pill surface, theme hairline rim, shadow tint, and active text colors from [newPalette]. */
    @JvmOverloads
    public fun applyTheme(newPalette: V3Palette = V3Palette.from(context)) {
        palette = newPalette
        surfaceBg = if (palette.isDark == contextInitialIsDark) {
            contextSurfaceBg
        } else if (palette.isDark) {
            DARK_SURFACE_FALLBACK
        } else {
            LIGHT_SURFACE_FALLBACK
        }
        idleText = if (palette.isDark == contextInitialIsDark) {
            contextIdleText
        } else if (palette.isDark) {
            DARK_IDLE_TEXT_FALLBACK
        } else {
            LIGHT_IDLE_TEXT_FALLBACK
        }
        val trackFill = if (palette.isDark) {
            ColorUtils.compositeColors(palette.alpha10, surfaceBg)
        } else {
            ColorUtils.compositeColors(
                palette.alpha10,
                ColorUtils.blendARGB(surfaceBg, Color.BLACK, 0.02f),
            )
        }
        neutralThumbFill = if (palette.isDark) {
            ColorUtils.compositeColors(
                palette.alpha15,
                ColorUtils.blendARGB(palette.cardFill, Color.WHITE, 0.08f),
            )
        } else {
            ColorUtils.blendARGB(palette.cardFill, Color.WHITE, 0.62f)
        }
        neutralThumbStroke = ColorUtils.setAlphaComponent(
            palette.textAccent,
            if (palette.isDark) 0x48 else 0x34,
        )
        activeThemeText = ensureReadableOn(
            foreground = palette.textAccent,
            background = neutralThumbFill,
            goLighter = palette.isDark,
        )
        thumbShadowTint = if (palette.isDark) {
            Color.BLACK
        } else {
            ColorUtils.blendARGB(Color.BLACK, palette.primary, 0.14f)
        }

        track.background = shape(context.dpF(999f), trackFill, palette.cardHairline, context.hairlinePx())
        track.updateThemeShaders()
        val currentItem = items.getOrNull(selectedIndex)
        if (currentItem != null) {
            applyTargetColors(currentItem, animate = false)
            applySettledLabelState()
        } else {
            startFillColor = neutralThumbFill
            targetFillColor = neutralThumbFill
            currentFillColor = neutralThumbFill
            startStrokeColor = neutralThumbStroke
            targetStrokeColor = neutralThumbStroke
            currentStrokeColor = neutralThumbStroke
            track.invalidate()
        }
    }

    /** Current resolved active label text color derived from [V3Palette] (guaranteed >= 4.5:1 on thumb). */
    @get:ColorInt
    public val resolvedActiveTextColor: Int
        get() = activeThemeText

    /** Current resolved resting thumb fill color derived from [V3Palette]. */
    @get:ColorInt
    public val resolvedThumbFillColor: Int
        get() = neutralThumbFill

    /** Current resolved resting thumb border color derived from [V3Palette]. */
    @get:ColorInt
    public val resolvedThumbStrokeColor: Int
        get() = neutralThumbStroke

    /** Current selected segment index (`0`-based), or `-1` when empty. */
    public val selectedSegmentIndex: Int
        get() = if (items.isEmpty()) -1 else selectedIndex

    /** Current selected segment key, or `null` when empty. */
    public val selectedKey: String?
        get() = items.getOrNull(selectedIndex)?.key

    /** Populates segments using string resources (keys default to their string index `"0"`, `"1"`, ...). */
    public fun setSegments(@StringRes vararg titleResIds: Int) {
        setItems(
            titleResIds.mapIndexed { idx, resId ->
                Item(key = idx.toString(), label = context.getString(resId))
            },
        )
    }

    /** Populates segments with explicit keys, labels, and optional per-item active accent colors. */
    public fun setItems(newItems: List<Item>) {
        cancelAnimationAndTouch()
        items = newItems.toList()
        selectedIndex = 0
        laidOut = false
        physics.initialized = false
        track.removeAllViews()
        segmentViews.clear()

        val verticalPad = context.dp(4)
        val minSegHeight = context.dp(28)

        items.forEachIndexed { index, item ->
            val tv = SegmentLabelView(
                context = context,
                textSizePx = segmentTextSizePx,
                activeWeight = item.activeFontWeight,
            ).apply {
                text = item.label
                typeface = context.v3Font(500)
                setTextColor(idleText)
                gravity = Gravity.CENTER
                isSingleLine = true
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                minHeight = minSegHeight
                setPadding(segmentHorizontalPaddingPx, verticalPad, segmentHorizontalPaddingPx, verticalPad)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    handleProgrammaticOrA11yClick(index)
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
            }
            segmentViews.add(tv)
            track.addView(tv, buildSegmentLayoutParams(tv))
        }

        if (items.isNotEmpty()) {
            applyTargetColors(items[0], animate = false)
            applySettledLabelState()
            segmentViews[0].doOnLayout {
                laidOut = true
                if (!physics.initialized && selectedIndex in segmentViews.indices) {
                    val seg = segmentViews[selectedIndex]
                    if (seg.width > 0) {
                        physics.snapTo(seg.left.toFloat(), seg.right.toFloat())
                        applyFrameVisuals()
                        applySettledLabelState()
                    }
                }
            }
        } else {
            track.invalidate()
        }
    }

    /**
     * Submits a new list of [Item]s while preserving in-flight animations and selection when keys
     * and accent definitions are unchanged (for example when unread/item count suffixes update live).
     */
    @JvmOverloads
    public fun submitItems(
        newItems: List<Item>,
        selectedKey: String? = null,
        animate: Boolean = false,
    ) {
        val sameStructure = newItems.size == items.size &&
            newItems.indices.all { i ->
                val prev = items[i]
                val next = newItems[i]
                prev.key == next.key &&
                    prev.activeTextColor == next.activeTextColor &&
                    prev.activeThumbFill == next.activeThumbFill &&
                    prev.activeThumbStroke == next.activeThumbStroke &&
                    prev.activeFontWeight == next.activeFontWeight
            }

        if (sameStructure) {
            items = newItems.toList()
            var labelChanged = false
            for (i in newItems.indices) {
                val tv = segmentViews[i]
                val nextLabel = newItems[i].label
                if (tv.text?.toString() != nextLabel.toString()) {
                    tv.text = nextLabel
                    if (!fillWidth) {
                        (tv.layoutParams as? LinearLayout.LayoutParams)?.weight =
                            tv.desiredNaturalWidthPx.coerceAtLeast(1f)
                    }
                    labelChanged = true
                }
            }
            if (labelChanged) {
                track.requestLayout()
            }
            if (selectedKey != null) {
                selectKey(selectedKey, animate)
            }
            return
        }

        setItems(newItems)
        if (selectedKey != null) {
            selectKey(selectedKey, animate = false)
        }
    }

    private fun buildSegmentLayoutParams(tv: SegmentLabelView): LinearLayout.LayoutParams =
        if (fillWidth) {
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        } else {
            // Proportional weight on wrap_content: natural fit when space permits,
            // proportional shrinking (long labels yield first) when constrained on narrow screens.
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                weight = tv.desiredNaturalWidthPx.coerceAtLeast(1f)
            }
        }

    public fun setOnSegmentSelectedListener(listener: OnSegmentSelectedListener?) {
        this.listener = listener
    }

    /**
     * Programmatically selects a segment by key without invoking [OnSegmentSelectedListener].
     *
     * Redundant calls targeting the already-selected index (for example synchronous state-flow
     * round-trips triggered inside `onSelect`) intentionally preserve any in-flight spring motion
     * instead of cancelling and snapping the thumb.
     */
    @JvmOverloads
    public fun selectKey(key: String, animate: Boolean = false) {
        if (items.isEmpty()) return
        val index = items.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: 0
        selectIndex(index, animate)
    }

    /**
     * Programmatically selects a segment by index without invoking [OnSegmentSelectedListener].
     * Safe for ViewModel / configuration-change restoration.
     */
    @JvmOverloads
    public fun selectIndex(index: Int, animate: Boolean = false) {
        if (index !in items.indices) return
        val changed = selectedIndex != index
        if (!changed && physics.initialized) {
            // Preserve active in-flight glide (e.g. synchronous StateFlow or FragmentRight
            // renderModeChrome() feedback immediately after user tap/drag).
            return
        }
        selectedIndex = index
        val item = items[index]
        val shouldAnimate = animate && changed && laidOut && motionEnabled() &&
            activePointerId == MotionEvent.INVALID_POINTER_ID
        applyTargetColors(item, animate = shouldAnimate)
        moveThumbToIndex(index, animate = shouldAnimate)
        if (changed) {
            revealSegmentInScrollAncestor(index, smooth = shouldAnimate)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE) {
            snapAndStopLoop()
        }
    }

    override fun onDetachedFromWindow() {
        cancelAnimationAndTouch()
        super.onDetachedFromWindow()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled || segmentViews.isEmpty()) return false
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || segmentViews.isEmpty()) return false
        val bounds = collectSegmentBounds() ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                pendingReleaseAtMs = 0L
                downTrackX = toUnscaledTrackX(event.x)
                downTrackY = toUnscaledTrackY(event.y)
                downTimeMs = SystemClock.uptimeMillis()
                didDrag = false
                crossedOtherSegment = false
                wallBumpState.reset()

                initialSelectedIndex = selectedIndex.coerceIn(0, bounds.lastIndex)
                val touchedIndex = nearestSegmentIndex(bounds, downTrackX)
                currentHoverIndex = touchedIndex

                // Shield horizontal scrub from parent ViewPager; when nested inside an actually
                // overflowing HorizontalScrollView, let the scroller own horizontal drags so
                // off-screen segments remain reachable while taps still animate cleanly.
                yieldHorizontalDragToScrollParent = findOverflowingHorizontalScroller() != null
                if (!yieldHorizontalDragToScrollParent) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }

                if (!physics.initialized) {
                    val initB = bounds[initialSelectedIndex]
                    physics.snapTo(initB.left, initB.right)
                }

                if (!motionEnabled()) {
                    return true
                }

                physics.pressed = true
                physics.dragging = false
                physics.targetWallSquish = 0f
                physics.targetTrackShiftX = 0f

                if (touchedIndex == initialSelectedIndex) {
                    dragGrabOffsetX = physics.currentCenter - downTrackX
                    val initB = bounds[initialSelectedIndex]
                    physics.setTarget(initB.left, initB.right)
                } else {
                    // Touching a non-selected segment gives an immediate crisp anticipation
                    // toward it; dragging further converts smoothly into direct scrubbing.
                    val touchedB = bounds[touchedIndex]
                    dragGrabOffsetX = touchedB.center - downTrackX
                    physics.setTarget(touchedB.left, touchedB.right)
                    applyTargetColors(items[touchedIndex], animate = true)
                }

                if (!frameLoopRunning) {
                    physics.step(1f / 120f, density)
                    applyFrameVisuals()
                }
                startFrameLoop()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val pointerIdx = event.findPointerIndex(activePointerId)
                if (pointerIdx < 0) return true

                val x = toUnscaledTrackX(event.getX(pointerIdx))
                val y = toUnscaledTrackY(event.getY(pointerIdx))
                val dx = x - downTrackX
                val dy = y - downTrackY

                // Yield cleanly to vertical page scrolling when vertical movement dominates before drag begins.
                if (!didDrag && abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.25f) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    finishGesture(event, bounds, cancelled = true)
                    return false
                }

                if (yieldHorizontalDragToScrollParent) {
                    if (abs(dx) > touchSlop) {
                        finishGesture(event, bounds, cancelled = true)
                        return false
                    }
                    return true
                }

                if (!didDrag && abs(dx) > touchSlop * 0.45f) {
                    didDrag = true
                }

                if (didDrag && motionEnabled()) {
                    physics.dragging = true
                    val travelNorm = (abs(dx) / (36f * density)).coerceIn(0f, 1f)
                    val desiredCenterX = x + dragGrabOffsetX * (1f - travelNorm)
                    val range = minMaxCenters(bounds)
                    val edge = computeEdgeOverDrag(desiredCenterX, range.first, range.second, density)

                    val interpWidth = interpolateWidthAt(bounds, edge.targetCenterX.coerceIn(range.first, range.second))
                    val halfW = interpWidth * 0.5f
                    physics.setTarget(edge.targetCenterX - halfW, edge.targetCenterX + halfW)
                    physics.targetWallSquish = edge.wallSquish
                    physics.targetTrackShiftX = sign(edge.overShiftPx) * TRACK_PULL_MAX_DP * density * edge.wallSquish

                    if (wallBumpState.update(edge.wallSquish) == ThresholdHapticState.Transition.ACTIVATED) {
                        WitHaptics.softBump(this, 0.30f)
                    }

                    val hover = nearestSegmentIndex(bounds, edge.targetCenterX)
                    if (hover != currentHoverIndex) {
                        currentHoverIndex = hover
                        if (hover != initialSelectedIndex) {
                            crossedOtherSegment = true
                        }
                        applyTargetColors(items[hover], animate = true)
                        WitHaptics.selection(this)
                    }
                    startFrameLoop()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val pointerId = event.getPointerId(event.actionIndex)
                if (pointerId == activePointerId) {
                    finishGesture(event, bounds, cancelled = false)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                finishGesture(event, bounds, cancelled = false)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                finishGesture(event, bounds, cancelled = true)
                return true
            }
        }
        return activePointerId != MotionEvent.INVALID_POINTER_ID
    }

    private fun finishGesture(
        event: MotionEvent,
        bounds: List<SegmentBounds>,
        cancelled: Boolean,
    ) {
        parent?.requestDisallowInterceptTouchEvent(false)
        val pointerIdx = event.findPointerIndex(activePointerId)
        val upX = if (pointerIdx >= 0) toUnscaledTrackX(event.getX(pointerIdx)) else downTrackX
        val upY = if (pointerIdx >= 0) toUnscaledTrackY(event.getY(pointerIdx)) else downTrackY
        activePointerId = MotionEvent.INVALID_POINTER_ID
        wallBumpState.reset()

        val farVerticalCancel = !didDrag && abs(upY - track.height * 0.5f) > max(height.toFloat(), context.dpF(44f)) * 1.8f
        val targetIndex = when {
            cancelled || farVerticalCancel -> initialSelectedIndex.coerceIn(0, bounds.lastIndex)
            didDrag -> nearestSegmentIndex(bounds, physics.targetCenter)
            else -> nearestSegmentIndex(bounds, upX)
        }
        val wasDragged = didDrag
        val wasCrossed = crossedOtherSegment
        didDrag = false
        crossedOtherSegment = false
        yieldHorizontalDragToScrollParent = false

        val finalBounds = bounds[targetIndex]
        val changed = targetIndex != initialSelectedIndex
        selectedIndex = targetIndex
        applySettledSelectionFlags()
        applyTargetColors(items[targetIndex], animate = motionEnabled())

        if (!motionEnabled()) {
            physics.snapTo(finalBounds.left, finalBounds.right)
            applyFrameVisuals()
            applySettledLabelState()
        } else {
            physics.dragging = false
            physics.targetWallSquish = 0f
            physics.targetTrackShiftX = 0f
            physics.setTarget(finalBounds.left, finalBounds.right)

            val span = abs(targetIndex - initialSelectedIndex)
            val bloomWindowMs = if (!wasDragged && span > 0) {
                (MIN_TAP_BLOOM_MS + span * 24L).coerceAtMost(MAX_TAP_BLOOM_MS)
            } else {
                MIN_TAP_BLOOM_MS
            }
            val elapsedMs = SystemClock.uptimeMillis() - downTimeMs
            if (!cancelled && !farVerticalCancel && elapsedMs < bloomWindowMs &&
                (physics.pressLift.value < 0.65f || (!wasDragged && span > 0))
            ) {
                physics.pressed = true
                pendingReleaseAtMs = downTimeMs + bloomWindowMs
            } else {
                physics.pressed = false
                pendingReleaseAtMs = 0L
            }
            if (!cancelled && !farVerticalCancel && !changed && !wasDragged && !wasCrossed) {
                physics.pulseReselect()
            }
            startFrameLoop()
        }

        if (!cancelled && !farVerticalCancel && targetIndex in items.indices) {
            val key = items[targetIndex].key
            if (changed) {
                revealSegmentInScrollAncestor(targetIndex, smooth = motionEnabled())
                if (!wasDragged) {
                    WitHaptics.selection(this)
                }
                listener?.onSelect(targetIndex, key)
            } else if (!wasDragged && !wasCrossed) {
                WitHaptics.tick(this)
                listener?.onReselect(targetIndex, key)
            }
        }
    }

    private fun handleProgrammaticOrA11yClick(index: Int) {
        if (index !in items.indices) return
        val key = items[index].key
        if (index != selectedIndex) {
            WitHaptics.selection(this)
            selectedIndex = index
            val shouldAnimate = laidOut && motionEnabled()
            applyTargetColors(items[index], animate = shouldAnimate)
            if (shouldAnimate) {
                val bounds = collectSegmentBounds()
                if (bounds != null && index in bounds.indices) {
                    if (!physics.initialized) {
                        val b = bounds[index]
                        physics.snapTo(b.left, b.right)
                    } else {
                        downTimeMs = SystemClock.uptimeMillis()
                        physics.pressed = true
                        physics.dragging = false
                        physics.setTarget(bounds[index].left, bounds[index].right)
                        pendingReleaseAtMs = downTimeMs + MIN_TAP_BLOOM_MS
                        startFrameLoop()
                    }
                } else {
                    moveThumbToIndex(index, animate = false)
                }
            } else {
                moveThumbToIndex(index, animate = false)
            }
            applySettledSelectionFlags()
            revealSegmentInScrollAncestor(index, smooth = shouldAnimate)
            listener?.onSelect(index, key)
        } else {
            WitHaptics.tick(this)
            if (laidOut && motionEnabled() && physics.initialized) {
                physics.pulseReselect()
                startFrameLoop()
            }
            listener?.onReselect(index, key)
        }
    }

    private fun moveThumbToIndex(index: Int, animate: Boolean) {
        val targetView = segmentViews.getOrNull(index) ?: return
        applySettledSelectionFlags()
        if (targetView.width > 0) {
            val left = targetView.left.toFloat()
            val right = targetView.right.toFloat()
            if (!animate || !physics.initialized) {
                removeCallbacks(frameRunnable)
                frameLoopRunning = false
                lastFrameUptimeMs = 0L
                pendingReleaseAtMs = 0L
                physics.snapTo(left, right)
                applyFrameVisuals()
                applySettledLabelState()
            } else {
                physics.dragging = false
                physics.pressed = false
                pendingReleaseAtMs = 0L
                physics.setTarget(left, right)
                startFrameLoop()
            }
        } else {
            targetView.doOnLayout {
                laidOut = true
                if (selectedIndex == index && targetView.width > 0) {
                    physics.snapTo(targetView.left.toFloat(), targetView.right.toFloat())
                    applyFrameVisuals()
                    applySettledLabelState()
                }
            }
        }
    }

    private fun applyTargetColors(item: Item, animate: Boolean) {
        val nextFill = item.activeThumbFill ?: neutralThumbFill
        val nextStroke = item.activeThumbStroke ?: neutralThumbStroke
        if (!animate || !motionEnabled() || !physics.initialized) {
            startFillColor = nextFill
            targetFillColor = nextFill
            currentFillColor = nextFill
            startStrokeColor = nextStroke
            targetStrokeColor = nextStroke
            currentStrokeColor = nextStroke
            physics.colorBlend.snap(1f)
        } else if (nextFill != targetFillColor || nextStroke != targetStrokeColor) {
            startFillColor = currentFillColor
            targetFillColor = nextFill
            startStrokeColor = currentStrokeColor
            targetStrokeColor = nextStroke
            physics.beginColorTransition()
        }
    }

    private fun startFrameLoop() {
        if (frameLoopRunning || !isAttachedToWindow) return
        frameLoopRunning = true
        if (lastFrameUptimeMs == 0L) {
            lastFrameUptimeMs = SystemClock.uptimeMillis()
        }
        postOnAnimation(frameRunnable)
    }

    private fun scheduleNextFrame() {
        if (frameLoopRunning || !isAttachedToWindow) return
        frameLoopRunning = true
        postOnAnimation(frameRunnable)
    }

    private fun snapAndStopLoop() {
        removeCallbacks(frameRunnable)
        frameLoopRunning = false
        lastFrameUptimeMs = 0L
        pendingReleaseAtMs = 0L
        activePointerId = MotionEvent.INVALID_POINTER_ID
        didDrag = false
        crossedOtherSegment = false
        yieldHorizontalDragToScrollParent = false
        wallBumpState.reset()
        val seg = segmentViews.getOrNull(selectedIndex)
        if (seg != null && seg.width > 0) {
            items.getOrNull(selectedIndex)?.let { applyTargetColors(it, animate = false) }
            physics.snapTo(seg.left.toFloat(), seg.right.toFloat())
            applyFrameVisuals()
            applySettledLabelState()
        } else {
            track.scaleX = 1f
            track.scaleY = 1f
            track.translationX = 0f
        }
    }

    private fun cancelAnimationAndTouch() {
        parent?.requestDisallowInterceptTouchEvent(false)
        removeCallbacks(frameRunnable)
        frameLoopRunning = false
        lastFrameUptimeMs = 0L
        pendingReleaseAtMs = 0L
        activePointerId = MotionEvent.INVALID_POINTER_ID
        didDrag = false
        crossedOtherSegment = false
        yieldHorizontalDragToScrollParent = false
        wallBumpState.reset()
        track.scaleX = 1f
        track.scaleY = 1f
        track.translationX = 0f
        segmentViews.forEach { tv ->
            tv.scaleX = 1f
            tv.scaleY = 1f
        }
    }

    private fun applyFrameVisuals() {
        val baseTop = track.paddingTop.toFloat()
        val baseBottom = (track.height - track.paddingBottom).toFloat()
        if (baseBottom <= baseTop) return

        physics.evaluateGeometryInto(baseTop, baseBottom, density, scratchGeometry)

        val colorT = physics.colorBlend.value.coerceIn(0f, 1f)
        currentFillColor = ColorUtils.blendARGB(startFillColor, targetFillColor, colorT)
        currentStrokeColor = ColorUtils.blendARGB(startStrokeColor, targetStrokeColor, colorT)

        track.scaleX = scratchGeometry.trackScaleX
        track.scaleY = scratchGeometry.trackScaleY
        track.translationX = scratchGeometry.trackShiftX

        // Real-time continuous label illumination & subtle tactile micro-lift as the pill glides over each segment.
        val tLeft = scratchGeometry.left
        val tRight = scratchGeometry.right
        val lift = scratchGeometry.lift
        val motion = motionEnabled()
        for (i in segmentViews.indices) {
            val tv = segmentViews[i]
            val segW = tv.width.toFloat()
            if (segW <= 0f) continue
            val overlap = (min(tRight, tv.right.toFloat()) - max(tLeft, tv.left.toFloat())).coerceAtLeast(0f)
            val coverage = (overlap / segW).coerceIn(0f, 1f)
            val blend = smoothstep(0.15f, 0.85f, coverage)
            val activeColor = items[i].activeTextColor ?: activeThemeText
            tv.setTextColor(ColorUtils.blendARGB(idleText, activeColor, blend))

            val microScale = if (motion && lift > 0.004f) {
                1f + LABEL_LIFT_SCALE_BOOST * blend * lift
            } else {
                1f
            }
            if (tv.scaleX != microScale) {
                tv.scaleX = microScale
                tv.scaleY = microScale
            }
        }

        track.invalidate()
    }

    private fun applySettledSelectionFlags() {
        for (i in segmentViews.indices) {
            val tv = segmentViews[i]
            val selected = i == selectedIndex
            tv.isSelected = selected
            val targetWeight = if (selected) items[i].activeFontWeight else 500
            tv.setFontWeightIfChanged(targetWeight)
        }
    }

    private fun applySettledLabelState() {
        for (i in segmentViews.indices) {
            val tv = segmentViews[i]
            val selected = i == selectedIndex
            val item = items[i]
            tv.isSelected = selected
            tv.setFontWeightIfChanged(if (selected) item.activeFontWeight else 500)
            tv.setTextColor(if (selected) (item.activeTextColor ?: activeThemeText) else idleText)
            if (tv.scaleX != 1f || tv.scaleY != 1f) {
                tv.scaleX = 1f
                tv.scaleY = 1f
            }
        }
        track.scaleX = 1f
        track.scaleY = 1f
        track.translationX = 0f
        track.invalidate()
    }

    private fun collectSegmentBounds(): List<SegmentBounds>? {
        if (segmentViews.isEmpty()) return null
        val out = ArrayList<SegmentBounds>(segmentViews.size)
        for (tv in segmentViews) {
            if (tv.width <= 0) return null
            out.add(SegmentBounds(tv.left.toFloat(), tv.right.toFloat()))
        }
        return out
    }

    private fun findOverflowingHorizontalScroller(): HorizontalScrollView? {
        var p = parent
        while (p is View) {
            if (p is HorizontalScrollView && (p.canScrollHorizontally(-1) || p.canScrollHorizontally(1))) {
                return p
            }
            p = p.parent
        }
        return null
    }

    private fun revealSegmentInScrollAncestor(index: Int, smooth: Boolean) {
        val seg = segmentViews.getOrNull(index) ?: return
        var p = parent
        var scroller: HorizontalScrollView? = null
        while (p is View) {
            if (p is HorizontalScrollView) {
                scroller = p
                break
            }
            p = p.parent
        }
        val host = scroller ?: return
        val contentChild = host.getChildAt(0) ?: return
        val runReveal = {
            val viewportWidth = host.width - host.paddingLeft - host.paddingRight
            if (viewportWidth > 0 && seg.width > 0 && seg.isAttachedToWindow) {
                scratchRevealRect.set(0, 0, seg.width, seg.height)
                try {
                    host.offsetDescendantRectToMyCoords(seg, scratchRevealRect)
                    val margin = context.dp(6)
                    val segLeft = scratchRevealRect.left + host.scrollX - host.paddingLeft - margin
                    val segRight = scratchRevealRect.right + host.scrollX - host.paddingLeft + margin
                    val maxScroll = (contentChild.width - viewportWidth).coerceAtLeast(0)
                    val target = when {
                        segLeft < host.scrollX -> segLeft
                        segRight > host.scrollX + viewportWidth -> segRight - viewportWidth
                        else -> null
                    }?.coerceIn(0, maxScroll)
                    if (target != null && target != host.scrollX) {
                        if (smooth && laidOut) host.smoothScrollTo(target, 0) else host.scrollTo(target, 0)
                    }
                } catch (_: IllegalArgumentException) {
                    // View detached between layout & callback.
                }
            }
        }
        if (seg.width > 0 && host.width > 0) {
            runReveal()
        } else {
            seg.doOnLayout { runReveal() }
        }
    }

    private fun toUnscaledTrackX(parentLocalX: Float): Float {
        val rawInTrack = parentLocalX - track.left - track.translationX
        val sx = track.scaleX.takeIf { abs(it) > 0.01f } ?: 1f
        return track.pivotX + (rawInTrack - track.pivotX) / sx
    }

    private fun toUnscaledTrackY(parentLocalY: Float): Float {
        val rawInTrack = parentLocalY - track.top - track.translationY
        val sy = track.scaleY.takeIf { abs(it) > 0.01f } ?: 1f
        return track.pivotY + (rawInTrack - track.pivotY) / sy
    }

    /**
     * Label cell whose unconstrained natural width is locked to its active (bold/semibold) advance
     * so toggling weight `500 ↔ 600` never shifts sibling segments horizontally, while still obeying
     * `EXACTLY` measurements when [LinearLayout] proportionally shrinks labels on narrow screens.
     */
    private class SegmentLabelView(
        context: Context,
        textSizePx: Float,
        private val activeWeight: Int,
    ) : AppCompatTextView(context) {

        private var appliedWeight: Int = -1
        private var ready: Boolean = false
        var desiredNaturalWidthPx: Float = 0f
            private set

        init {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            includeFontPadding = false
            if (Build.VERSION.SDK_INT >= 28) isFallbackLineSpacing = true
            ready = true
            recomputeNaturalWidth()
        }

        override fun setText(text: CharSequence?, type: BufferType?) {
            super.setText(text, type)
            if (ready) recomputeNaturalWidth()
        }

        override fun setTextSize(unit: Int, size: Float) {
            super.setTextSize(unit, size)
            if (ready) recomputeNaturalWidth()
        }

        override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
            super.setPadding(left, top, right, bottom)
            if (ready) recomputeNaturalWidth()
        }

        fun setFontWeightIfChanged(weight: Int) {
            if (appliedWeight == weight) return
            appliedWeight = weight
            typeface = context.v3Font(weight)
        }

        private fun recomputeNaturalWidth() {
            if (!ready) return
            val label = text?.toString().orEmpty()
            val measurePaint = TextPaint(paint).apply {
                typeface = context.v3Font(activeWeight)
            }
            val textW = if (label.isEmpty()) 0f else ceil(measurePaint.measureText(label).toDouble()).toFloat()
            desiredNaturalWidthPx = textW + paddingLeft + paddingRight
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            if (mode == MeasureSpec.EXACTLY) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val targetW = ceil(desiredNaturalWidthPx.toDouble()).toInt().coerceAtLeast(suggestedMinimumWidth)
            val resolvedW = if (mode == MeasureSpec.AT_MOST) {
                min(targetW, MeasureSpec.getSize(widthMeasureSpec))
            } else {
                targetW
            }
            super.onMeasure(MeasureSpec.makeMeasureSpec(resolvedW, MeasureSpec.EXACTLY), heightMeasureSpec)
        }
    }

    private inner class SlidingTrackLayout(context: Context) : LinearLayout(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fallbackShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.hairlinePx().toFloat()
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val thumbRect = RectF()
        private val fallbackShadowRect = RectF()
        private val shaderMatrix = Matrix()
        private var sheenShader: LinearGradient = buildSheenShader(palette.isDark)

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setWillNotDraw(false)
        }

        fun updateThemeShaders() {
            sheenShader = buildSheenShader(palette.isDark)
        }

        private fun buildSheenShader(isDark: Boolean): LinearGradient = LinearGradient(
            0f,
            0f,
            0f,
            1f,
            if (isDark) {
                intArrayOf(0x1EFFFFFF, 0x06FFFFFF, 0x00FFFFFF, 0x08FFFFFF)
            } else {
                intArrayOf(0x36FFFFFF, 0x0EFFFFFF, 0x00FFFFFF, 0x0AFFFFFF)
            },
            floatArrayOf(0f, 0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val seg = segmentViews.getOrNull(selectedIndex) ?: return
            if (seg.width <= 0) return
            laidOut = true
            if (!physics.initialized) {
                physics.snapTo(seg.left.toFloat(), seg.right.toFloat())
                applyFrameVisuals()
                applySettledLabelState()
            } else if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                if (frameLoopRunning) {
                    physics.setTarget(seg.left.toFloat(), seg.right.toFloat())
                } else {
                    physics.snapTo(seg.left.toFloat(), seg.right.toFloat())
                    applyFrameVisuals()
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!physics.initialized || height <= 0) return
            val baseTop = paddingTop.toFloat()
            val baseBottom = (height - paddingBottom).toFloat()
            if (baseBottom <= baseTop) return

            physics.evaluateGeometryInto(baseTop, baseBottom, density, scratchGeometry)
            val left = scratchGeometry.left
            val right = scratchGeometry.right
            val top = scratchGeometry.top
            val bottom = scratchGeometry.bottom
            if (right <= left || bottom <= top) return

            val radius = min(right - left, bottom - top) * 0.5f
            val lift = scratchGeometry.lift

            // 1. Single smooth Gaussian elevation shadow + luminous pill body (zero layered rings).
            thumbRect.set(left, top, right, bottom)
            fillPaint.color = currentFillColor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val shadowBlur = density * (if (palette.isDark) 3.2f + 4.4f * lift else 2.6f + 4.2f * lift)
                val shadowDy = density * (1.0f + 1.5f * lift)
                val shadowAlpha = if (palette.isDark) {
                    (58 + 26 * lift).toInt().coerceIn(0, 255)
                } else {
                    (28 + 18 * lift).toInt().coerceIn(0, 255)
                }
                fillPaint.setShadowLayer(
                    shadowBlur,
                    0f,
                    shadowDy,
                    ColorUtils.setAlphaComponent(thumbShadowTint, shadowAlpha),
                )
            } else {
                fillPaint.clearShadowLayer()
                val dy = density * (0.85f + 0.55f * lift)
                val alpha = if (palette.isDark) (44 + 16 * lift).toInt() else (18 + 8 * lift).toInt()
                fallbackShadowPaint.color = ColorUtils.setAlphaComponent(thumbShadowTint, alpha.coerceIn(0, 255))
                fallbackShadowRect.set(left, top + dy, right, bottom + dy)
                canvas.drawRoundRect(fallbackShadowRect, radius, radius, fallbackShadowPaint)
            }
            canvas.drawRoundRect(thumbRect, radius, radius, fillPaint)

            // 2. Subtle top-down ceramic/glass sheen inside the pill.
            val rw = (right - left).coerceAtLeast(1f)
            val rh = (bottom - top).coerceAtLeast(1f)
            shaderMatrix.setScale(rw, rh)
            shaderMatrix.postTranslate(left, top)
            sheenShader.setLocalMatrix(shaderMatrix)
            sheenPaint.shader = sheenShader
            sheenPaint.alpha = ((0.52f + 0.48f * lift) * 255f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(thumbRect, radius, radius, sheenPaint)

            // 3. Single crisp theme-harmonized hairline border (brightens gently while pressed/gliding).
            val halfStroke = strokePaint.strokeWidth * 0.5f
            thumbRect.inset(halfStroke, halfStroke)
            val baseStrokeAlpha = Color.alpha(currentStrokeColor)
            val liftedStrokeAlpha = (baseStrokeAlpha + (26 * lift).toInt()).coerceIn(0, 255)
            strokePaint.color = ColorUtils.setAlphaComponent(currentStrokeColor, liftedStrokeAlpha)
            val strokeR = (radius - halfStroke).coerceAtLeast(0f)
            canvas.drawRoundRect(thumbRect, strokeR, strokeR, strokePaint)
        }
    }

    public companion object {
        internal const val DEFAULT_TEXT_SIZE_SP: Float = 12.5f
        internal const val DEFAULT_HORIZONTAL_PADDING_DP: Int = 10

        internal const val LEADING_STIFFNESS: Float = 560f
        internal const val LEADING_DAMPING: Float = 0.72f
        internal const val TRAILING_STIFFNESS: Float = 320f
        internal const val TRAILING_DAMPING: Float = 0.78f
        internal const val SETTLE_STIFFNESS: Float = 450f
        internal const val SETTLE_DAMPING: Float = 0.74f
        internal const val ASYMMETRIC_BLEND_ZONE_DP: Float = 16f

        internal const val DRAG_STIFFNESS: Float = 740f
        internal const val DRAG_DAMPING: Float = 0.86f

        internal const val LIFT_PRESS_STIFFNESS: Float = 420f
        internal const val LIFT_PRESS_DAMPING: Float = 0.68f
        internal const val LIFT_RELEASE_STIFFNESS: Float = 340f
        internal const val LIFT_RELEASE_DAMPING: Float = 0.74f

        internal const val TRACK_PRESS_SCALE: Float = 1.018f
        internal const val TRACK_PRESS_STIFFNESS: Float = 360f
        internal const val TRACK_PRESS_DAMPING: Float = 0.68f
        internal const val TRACK_RELEASE_STIFFNESS: Float = 290f
        internal const val TRACK_RELEASE_DAMPING: Float = 0.64f
        internal const val PULL_ACTIVE_STIFFNESS: Float = 460f
        internal const val PULL_ACTIVE_DAMPING: Float = 0.82f

        internal const val VEL_STRETCH_STIFFNESS: Float = 310f
        internal const val VEL_STRETCH_DAMPING: Float = 0.58f
        internal const val VEL_NORM_DP_PER_SEC: Float = 540f
        internal const val VEL_STRETCH_X_MAX: Float = 0.095f
        internal const val VEL_SQUASH_Y_MAX: Float = 0.085f
        internal const val VEL_REBOUND_MIN: Float = -0.18f

        internal const val WALL_SQUISH_STIFFNESS: Float = 380f
        internal const val WALL_SQUISH_DAMPING: Float = 0.72f
        internal const val MAX_OVER_TRAVEL_DP: Float = 2.0f
        internal const val OVER_DRAG_SCALE_DP: Float = 28f
        internal const val TRACK_PULL_MAX_DP: Float = 3.2f
        internal const val WALL_SQUASH_X_MAX: Float = 0.065f
        internal const val WALL_BULGE_Y_MAX: Float = 0.060f
        internal const val WALL_SQUISH_REBOUND_MIN: Float = -0.16f

        internal const val COLOR_BLEND_STIFFNESS: Float = 460f
        internal const val COLOR_BLEND_DAMPING: Float = 0.88f

        internal const val PRESS_BLOOM_W_DP: Float = 2.2f
        internal const val PRESS_BLOOM_H_DP: Float = 1.6f
        internal const val LABEL_LIFT_SCALE_BOOST: Float = 0.032f
        internal const val RESELECT_PULSE_VELOCITY: Float = 3.2f

        internal const val MIN_TAP_BLOOM_MS: Long = 105L
        internal const val MAX_TAP_BLOOM_MS: Long = 165L

        private const val WALL_BUMP_ACTIVATE: Float = 0.34f
        private const val WALL_BUMP_DEACTIVATE: Float = 0.16f
        private const val DARK_SURFACE_FALLBACK: Int = 0xFF08080C.toInt()
        private const val LIGHT_SURFACE_FALLBACK: Int = 0xFFFAFAFA.toInt()
        private const val DARK_IDLE_TEXT_FALLBACK: Int = 0xFFB0B3C2.toInt()
        private const val LIGHT_IDLE_TEXT_FALLBACK: Int = 0xFF636878.toInt()

        internal fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        internal fun minMaxCenters(bounds: List<SegmentBounds>): Pair<Float, Float> {
            var minC = Float.POSITIVE_INFINITY
            var maxC = Float.NEGATIVE_INFINITY
            for (b in bounds) {
                val c = b.center
                if (c < minC) minC = c
                if (c > maxC) maxC = c
            }
            return minC to maxC
        }

        /** Finds the segment index whose center is nearest to [x] (works identically in LTR & RTL). */
        internal fun nearestSegmentIndex(bounds: List<SegmentBounds>, x: Float): Int {
            var bestIdx = 0
            var bestDist = Float.POSITIVE_INFINITY
            for (i in bounds.indices) {
                val d = abs(x - bounds[i].center)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            return bestIdx
        }

        /** Smoothly interpolates thumb width across variable-width segments in both LTR & RTL. */
        internal fun interpolateWidthAt(bounds: List<SegmentBounds>, centerX: Float): Float {
            if (bounds.isEmpty()) return 0f
            if (bounds.size == 1) return bounds[0].width
            val sorted = bounds.sortedBy { it.center }
            if (centerX <= sorted.first().center) return sorted.first().width
            if (centerX >= sorted.last().center) return sorted.last().width
            for (i in 0 until sorted.lastIndex) {
                val a = sorted[i]
                val b = sorted[i + 1]
                if (centerX in a.center..b.center) {
                    val span = (b.center - a.center).coerceAtLeast(1f)
                    val t = smoothstep(0f, 1f, (centerX - a.center) / span)
                    return a.width + (b.width - a.width) * t
                }
            }
            return sorted.last().width
        }

        /** Guarantees WCAG AA >= 4.5:1 contrast for [foreground] on opaque [background], preserving hue. */
        @ColorInt
        internal fun ensureReadableOn(
            @ColorInt foreground: Int,
            @ColorInt background: Int,
            goLighter: Boolean,
            minRatio: Double = 4.5,
        ): Int {
            val opaqueFg = ColorUtils.setAlphaComponent(foreground, 255)
            val opaqueBg = ColorUtils.setAlphaComponent(background, 255)
            if (ColorUtils.calculateContrast(opaqueFg, opaqueBg) >= minRatio) {
                return opaqueFg
            }
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(opaqueFg, hsl)
            val step = if (goLighter) 0.03f else -0.03f
            var candidate = opaqueFg
            repeat(30) {
                hsl[2] = (hsl[2] + step).coerceIn(0.05f, 0.96f)
                candidate = ColorUtils.HSLToColor(hsl)
                if (ColorUtils.calculateContrast(candidate, opaqueBg) >= minRatio) {
                    return candidate
                }
            }
            return if (goLighter) Color.WHITE else Color.BLACK
        }

        /** Computes hyperbolic rubber-band over-drag shift and wall squish `[0..1]`. */
        internal fun computeEdgeOverDrag(
            fingerCenterX: Float,
            minCenterX: Float,
            maxCenterX: Float,
            density: Float,
        ): EdgeOverDrag {
            val clamped = fingerCenterX.coerceIn(minCenterX, maxCenterX)
            val excess = fingerCenterX - clamped
            if (abs(excess) <= 0.001f) {
                return EdgeOverDrag(clamped, 0f, 0f)
            }
            val safeDensity = density.coerceAtLeast(0.5f)
            val unit = WitLiquidGlassPhysics.rubberBandUnit(excess, OVER_DRAG_SCALE_DP * safeDensity)
            val shift = unit * MAX_OVER_TRAVEL_DP * safeDensity
            val squish = abs(unit).coerceIn(0f, 1f)
            return EdgeOverDrag(clamped + shift, shift, squish)
        }
    }
}
