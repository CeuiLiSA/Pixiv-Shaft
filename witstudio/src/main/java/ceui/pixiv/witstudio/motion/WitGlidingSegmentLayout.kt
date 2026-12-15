package ceui.pixiv.witstudio.motion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.core.view.isVisible
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.min

/**
 * Horizontal [LinearLayout] that draws a spring-gliding capsule indicator behind whichever visible
 * child currently has `isSelected == true`.
 *
 * Designed as a drop-in replacement for static segmented switches (e.g. Library Public/Private
 * switcher, Discover lane strip) so selection changes glide with shared spring physics while
 * respecting RTL, reduced motion, and layout changes without extra wrapper hierarchies.
 */
public class WitGlidingSegmentLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.TRANSPARENT
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.TRANSPARENT
        strokeWidth = 0f
    }
    private val pillRect = RectF()
    private val springHolder = FloatValueHolder(0f)

    private var indicatorEnabled = false
    private var pillCornerRadiusPx = -1f
    private var pillInsetVerticalPx = 0f
    private var pillInsetHorizontalPx = 0f
    private var hasPillPosition = false
    private var curLeft = 0f
    private var curTop = 0f
    private var curRight = 0f
    private var curBottom = 0f
    private var startLeft = 0f
    private var startTop = 0f
    private var startRight = 0f
    private var startBottom = 0f
    private var targetLeft = 0f
    private var targetTop = 0f
    private var targetRight = 0f
    private var targetBottom = 0f
    private var lastSelectedView: View? = null
    private var glideSpring: SpringAnimation? = null

    init {
        orientation = HORIZONTAL
        setWillNotDraw(false)
    }

    /** Configures the capsule paint & geometry and enables drawing the gliding pill. */
    @JvmOverloads
    public fun configureGlidingPill(
        @ColorInt fillColor: Int,
        @ColorInt strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Float = 0f,
        cornerRadiusPx: Float = -1f,
        insetVerticalPx: Float = 0f,
        insetHorizontalPx: Float = 0f,
    ) {
        fillPaint.color = fillColor
        strokePaint.color = strokeColor
        strokePaint.strokeWidth = strokeWidthPx
        pillCornerRadiusPx = cornerRadiusPx
        pillInsetVerticalPx = insetVerticalPx
        pillInsetHorizontalPx = insetHorizontalPx
        indicatorEnabled = fillColor != Color.TRANSPARENT || (strokeColor != Color.TRANSPARENT && strokeWidthPx > 0f)
        invalidate()
    }

    /**
     * Synchronizes the indicator with the currently selected visible child (`child.isSelected`).
     * Snaps immediately on the first layout pass or when system motion is disabled.
     */
    @JvmOverloads
    public fun syncSelection(animate: Boolean = true) {
        val selected = findSelectedChild()
        if (selected == null) {
            glideSpring?.cancel()
            glideSpring = null
            hasPillPosition = false
            lastSelectedView = null
            invalidate()
            return
        }
        if (selected.width <= 0 || selected.height <= 0) {
            lastSelectedView = selected
            return
        }
        val nextLeft = selected.left + pillInsetHorizontalPx
        val nextTop = selected.top + pillInsetVerticalPx
        val nextRight = selected.right - pillInsetHorizontalPx
        val nextBottom = selected.bottom - pillInsetVerticalPx
        if (nextRight <= nextLeft || nextBottom <= nextTop) return

        val shouldAnimate = animate &&
            indicatorEnabled &&
            hasPillPosition &&
            lastSelectedView !== selected &&
            motionEnabled()
        lastSelectedView = selected

        if (!shouldAnimate) {
            glideSpring?.cancel()
            glideSpring = null
            curLeft = nextLeft
            curTop = nextTop
            curRight = nextRight
            curBottom = nextBottom
            targetLeft = nextLeft
            targetTop = nextTop
            targetRight = nextRight
            targetBottom = nextBottom
            hasPillPosition = true
            invalidate()
            return
        }

        startLeft = curLeft
        startTop = curTop
        startRight = curRight
        startBottom = curBottom
        targetLeft = nextLeft
        targetTop = nextTop
        targetRight = nextRight
        targetBottom = nextBottom

        glideSpring?.cancel()
        springHolder.value = 0f
        glideSpring = SpringAnimation(springHolder).apply {
            spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                stiffness = WitMotionCurves.PILL_STIFFNESS
                dampingRatio = WitMotionCurves.PILL_DAMPING
            }
            minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                val t = value / WitMotionCurves.SPRING_SCALE
                curLeft = WitMotionCurves.lerp(startLeft, targetLeft, t)
                curTop = WitMotionCurves.lerp(startTop, targetTop, t)
                curRight = WitMotionCurves.lerp(startRight, targetRight, t)
                curBottom = WitMotionCurves.lerp(startBottom, targetBottom, t)
                invalidate()
            }
            addEndListener { _, canceled, _, _ ->
                if (!canceled) {
                    curLeft = targetLeft
                    curTop = targetTop
                    curRight = targetRight
                    curBottom = targetBottom
                    invalidate()
                }
            }
            start()
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val selected = findSelectedChild() ?: return
        if (selected.width <= 0 || selected.height <= 0) return
        val nextLeft = selected.left + pillInsetHorizontalPx
        val nextTop = selected.top + pillInsetVerticalPx
        val nextRight = selected.right - pillInsetHorizontalPx
        val nextBottom = selected.bottom - pillInsetVerticalPx
        if (nextRight <= nextLeft || nextBottom <= nextTop) return

        if (glideSpring?.isRunning == true && lastSelectedView === selected) {
            targetLeft = nextLeft
            targetTop = nextTop
            targetRight = nextRight
            targetBottom = nextBottom
            return
        }
        curLeft = nextLeft
        curTop = nextTop
        curRight = nextRight
        curBottom = nextBottom
        targetLeft = nextLeft
        targetTop = nextTop
        targetRight = nextRight
        targetBottom = nextBottom
        lastSelectedView = selected
        hasPillPosition = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!indicatorEnabled || !hasPillPosition) return
        val w = curRight - curLeft
        val h = curBottom - curTop
        if (w <= 0f || h <= 0f) return
        pillRect.set(curLeft, curTop, curRight, curBottom)
        val radius = if (pillCornerRadiusPx >= 0f) {
            min(pillCornerRadiusPx, min(w, h) * 0.5f)
        } else {
            min(w, h) * 0.5f
        }
        if (fillPaint.color != Color.TRANSPARENT) {
            canvas.drawRoundRect(pillRect, radius, radius, fillPaint)
        }
        if (strokePaint.color != Color.TRANSPARENT && strokePaint.strokeWidth > 0f) {
            val half = strokePaint.strokeWidth * 0.5f
            pillRect.inset(half, half)
            canvas.drawRoundRect(pillRect, (radius - half).coerceAtLeast(0f), (radius - half).coerceAtLeast(0f), strokePaint)
        }
    }

    override fun onDetachedFromWindow() {
        glideSpring?.cancel()
        glideSpring = null
        super.onDetachedFromWindow()
    }

    public fun currentPillBoundsForTest(out: RectF): Boolean {
        if (!hasPillPosition) return false
        out.set(curLeft, curTop, curRight, curBottom)
        return true
    }

    private fun findSelectedChild(): View? {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child != null && child.isVisible && child.isSelected) {
                return child
            }
        }
        return null
    }
}
