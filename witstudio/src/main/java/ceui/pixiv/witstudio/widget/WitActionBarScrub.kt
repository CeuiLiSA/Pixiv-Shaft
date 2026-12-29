package ceui.pixiv.witstudio.widget

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign

/**
 * 悬浮动作胶囊与批量操作栏的统一单手滑选控制器。
 *
 * 将「点按」与「横向滑选」合并为同一状态机：
 * - 按下即命中当前槽位，呈现胶囊内缩高光与按压微膨胀，手指在槽位间横向滑动实时切换命中并触发 [WitHaptics.tick]；
 * - 横向拖动时整条胶囊按栏宽归一化做 `EaseOut` 映射的 `±4dp` 跟手弹性微移，松手后经 [SpringAnimation] 平滑回弹；
 * - 兼容子槽位原生 `OnClickListener` 与 `OnLongClickListener`：长按到达阈值且未进入滑选时触发 `performLongClick()`，
 *   并抑制后续松手点击；直接 `performClick()` 与无障碍事件保持完全可用。
 */
public class WitActionBarScrub private constructor(
    private val container: ViewGroup,
    private val glassView: WitLiquidGlassView?,
    private val slotsProvider: () -> List<View>,
) {
    private val density: Float get() = container.resources.displayMetrics.density
    private val touchSlop: Int = ViewConfiguration.get(container.context).scaledTouchSlop
    private val longPressTimeoutMs: Long = ViewConfiguration.getLongPressTimeout().toLong()
    private val mainHandler: Handler = Handler(Looper.getMainLooper())

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downLocalX: Float = 0f
    private var downLocalY: Float = 0f
    private var dragging: Boolean = false
    private var longPressed: Boolean = false
    private var hoveredSlot: View? = null

    private var appliedNudgeTx: Float = 0f
    private var nudgeSpring: SpringAnimation? = null

    private var pressScale: Float = 1f
    private var pressScaleSpring: SpringAnimation? = null

    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val highlightRect = RectF()
    private val localPoint = FloatArray(2)

    private val longPressRunnable = Runnable {
        val target = hoveredSlot
        if (activePointerId == MotionEvent.INVALID_POINTER_ID || dragging || longPressed) return@Runnable
        if (target != null && target.isEnabled && target.isLongClickable) {
            longPressed = true
            clearHover(animate = true)
            releasePressAndNudge()
            target.performLongClick()
        }
    }

    private val glassOverlay: WitLiquidGlassOverlay? =
        if (glassView != null) {
            object : WitLiquidGlassOverlay {
                override val isActive: Boolean get() = enabled

                override fun onDispatchTouchEvent(event: MotionEvent): Boolean =
                    handleContainerTouch(event)

                override fun dispatchDraw(canvas: Canvas, drawChildren: (Canvas) -> Unit) {
                    drawHighlightPill(canvas)
                    drawChildren(canvas)
                }

                override fun onWindowVisibilityChanged(visibility: Int) {
                    if (visibility != View.VISIBLE) {
                        cancelActiveGesture(immediate = true)
                    }
                }

                override fun onDetachedFromWindow() {
                    cancelActiveGesture(immediate = true)
                }

                override fun cancelActiveGesture() {
                    cancelActiveGesture(immediate = true)
                }
            }
        } else {
            null
        }

    /** 开关滑选托管；关闭时回退为标准点击分发。 */
    public var enabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) cancelActiveGesture(immediate = true)
        }

    /** 分组模式下刷新子槽位的触摸代理（当动态增删动作按钮时调用）。 */
    @SuppressLint("ClickableViewAccessibility")
    public fun syncGroupTouchListeners() {
        if (glassView != null) return
        val groupTouchListener = View.OnTouchListener { view, event ->
            if (!enabled) return@OnTouchListener false
            handleForwardedTouch(view, event)
        }
        container.setOnTouchListener(groupTouchListener)
        for (slot in slotsProvider()) {
            slot.setOnTouchListener(groupTouchListener)
        }
    }

    private fun handleForwardedTouch(sourceView: View, event: MotionEvent): Boolean {
        if (container.visibility != View.VISIBLE || container.alpha <= 0.05f) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!toContainerLocal(sourceView, event.x, event.y, localPoint)) return false
            val localX = localPoint[0]
            val localY = localPoint[1]
            val hit = hitTestLocal(localX, localY) ?: return false
            container.parent?.requestDisallowInterceptTouchEvent(true)
            return handleActionDown(event.getPointerId(0), event.rawX, event.rawY, localX, localY, hit)
        }
        if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
            return false
        }
        return handleOngoingMotion(event)
    }

    private fun handleContainerTouch(event: MotionEvent): Boolean {
        if (!enabled || container.visibility != View.VISIBLE || container.alpha <= 0.05f) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTestLocal(event.x, event.y) ?: return false
                container.parent?.requestDisallowInterceptTouchEvent(true)
                return handleActionDown(event.getPointerId(0), event.rawX, event.rawY, event.x, event.y, hit)
            }
            else -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                return handleOngoingMotion(event)
            }
        }
    }

    private fun handleActionDown(
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        localX: Float,
        localY: Float,
        initialHit: View,
    ): Boolean {
        cancelSpringsOnly()
        activePointerId = pointerId
        downRawX = rawX
        downRawY = rawY
        downLocalX = localX
        downLocalY = localY
        dragging = false
        longPressed = false

        setHoveredSlot(initialHit, playHaptic = false)
        animatePressBloom(pressed = true)
        glassView?.updateOverlayOpticalTouch(localX, localY, 1f)
        scheduleLongPressIfSupported(initialHit)
        return true
    }

    private fun handleOngoingMotion(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val rawX = pointerRawX(event, idx)
                val rawY = pointerRawY(event, idx)
                val dx = rawX - downRawX
                val dy = rawY - downRawY
                val localX = downLocalX + dx
                val localY = downLocalY + dy
                if (!longPressed && !dragging && hypot(dx, dy) > touchSlop) {
                    dragging = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
                if (!longPressed) {
                    if (dragging) {
                        val targetNudge = computeHorizontalNudgePx(
                            dragDeltaPx = dx,
                            barWidthPx = container.width.toFloat(),
                            maxNudgePx = MAX_NUDGE_DP * density,
                        )
                        applyNudgeTx(targetNudge)
                    }
                    val hit = hitTestLocal(localX, localY)
                    if (hit !== hoveredSlot) {
                        setHoveredSlot(hit, playHaptic = hit != null)
                        if (hit == null) {
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                    }
                    glassView?.updateOverlayOpticalTouch(localX, localY, 1f)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointerId) {
                    finishGesture(commit = true)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                finishGesture(commit = true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                finishGesture(commit = false)
                return true
            }
        }
        return true
    }

    private fun finishGesture(commit: Boolean) {
        mainHandler.removeCallbacks(longPressRunnable)
        container.parent?.requestDisallowInterceptTouchEvent(false)
        val slotToClick = if (commit && !longPressed) hoveredSlot else null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
        longPressed = false
        clearHover(animate = true)
        releasePressAndNudge()
        if (slotToClick != null && slotToClick.isEnabled && slotToClick.visibility == View.VISIBLE) {
            slotToClick.performClick()
        }
    }

    private fun cancelActiveGesture(immediate: Boolean) {
        mainHandler.removeCallbacks(longPressRunnable)
        container.parent?.requestDisallowInterceptTouchEvent(false)
        activePointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
        longPressed = false
        clearHover(animate = !immediate)
        if (immediate) {
            cancelSpringsOnly()
            applyNudgeTx(0f)
            applyPressScale(1f)
            glassView?.updateOverlayOpticalTouch(container.width * 0.5f, container.height * 0.5f, 0f)
        } else {
            releasePressAndNudge()
        }
    }

    private fun scheduleLongPressIfSupported(slot: View) {
        mainHandler.removeCallbacks(longPressRunnable)
        if (slot.isLongClickable && slot.isEnabled) {
            mainHandler.postDelayed(longPressRunnable, longPressTimeoutMs)
        }
    }

    private fun setHoveredSlot(next: View?, playHaptic: Boolean) {
        val prev = hoveredSlot
        if (prev === next) return
        if (prev != null) {
            setSlotVisualPressed(prev, pressed = false, animate = true)
        }
        hoveredSlot = next
        if (next != null) {
            setSlotVisualPressed(next, pressed = true, animate = true)
            if (playHaptic) {
                WitHaptics.tick(container)
            }
        }
        container.invalidate()
    }

    private fun clearHover(animate: Boolean) {
        val prev = hoveredSlot ?: return
        hoveredSlot = null
        setSlotVisualPressed(prev, pressed = false, animate = animate)
        container.invalidate()
    }

    private fun setSlotVisualPressed(slot: View, pressed: Boolean, animate: Boolean) {
        if (glassView == null) {
            slot.isPressed = pressed
        }
        val targetScale = if (pressed) {
            if (glassView != null) GLASS_SLOT_SINK_SCALE else GROUP_SLOT_SINK_SCALE
        } else {
            1f
        }
        slot.animate().cancel()
        if (!animate || !motionEnabled()) {
            slot.scaleX = targetScale
            slot.scaleY = targetScale
            return
        }
        slot.animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(if (pressed) SLOT_PRESS_MS else SLOT_RELEASE_MS)
            .setInterpolator(SLOT_INTERPOLATOR)
            .start()
    }

    private fun drawHighlightPill(canvas: Canvas) {
        val slot = hoveredSlot ?: return
        if (slot.visibility != View.VISIBLE || slot.width <= 0 || slot.height <= 0) return
        val bounds = slotRectInContainer(slot, highlightRect) ?: return
        val extraX = HIGHLIGHT_EXTRA_H_DP * density
        bounds.inset(-extraX, 0f)
        bounds.left = bounds.left.coerceAtLeast(HIGHLIGHT_EDGE_INSET_DP * density)
        bounds.right = bounds.right.coerceAtMost(container.width - HIGHLIGHT_EDGE_INSET_DP * density)
        val isDark = glassView?.isDarkSurface == true
        highlightPaint.color = if (isDark) {
            Color.argb(26, 255, 255, 255)
        } else {
            Color.argb(16, 0, 0, 0)
        }
        val radius = bounds.height() * 0.5f
        canvas.drawRoundRect(bounds, radius, radius, highlightPaint)
    }

    private fun slotRectInContainer(slot: View, out: RectF): RectF? {
        var left = slot.left.toFloat()
        var top = slot.top.toFloat()
        var current: Any? = slot.parent
        while (current is View && current !== container) {
            left += current.left
            top += current.top
            current = current.parent
        }
        if (current !== container) return null
        out.set(left, top, left + slot.width, top + slot.height)
        return out
    }

    private fun hitTestLocal(localX: Float, localY: Float): View? {
        val slots = visibleSlots()
        if (slots.isEmpty()) return null
        val slackX = HORIZONTAL_CANCEL_SLACK_DP * density
        val slackY = VERTICAL_CANCEL_SLACK_DP * density
        if (localX < -slackX || localX > container.width + slackX) return null
        if (localY < -slackY || localY > container.height + slackY) return null
        val rect = RectF()
        val matched = ArrayList<View>(slots.size)
        val centers = FloatArray(slots.size)
        val lefts = FloatArray(slots.size)
        val rights = FloatArray(slots.size)
        for (slot in slots) {
            val r = slotRectInContainer(slot, rect) ?: continue
            val idx = matched.size
            matched.add(slot)
            lefts[idx] = r.left
            rights[idx] = r.right
            centers[idx] = r.centerX()
        }
        val idx = hitTestSlotIndex(localX, lefts, rights, centers, matched.size)
        val hit = if (idx in matched.indices) matched[idx] else null
        return hit?.takeIf { it.isEnabled }
    }

    private fun toContainerLocal(sourceView: View, x: Float, y: Float, out: FloatArray): Boolean {
        var lx = x
        var ly = y
        var current: View = sourceView
        while (current !== container) {
            lx += current.left + current.translationX
            ly += current.top + current.translationY
            val parent = current.parent
            if (parent !is View) return false
            lx -= parent.scrollX
            ly -= parent.scrollY
            current = parent
        }
        out[0] = lx
        out[1] = ly
        return true
    }

    private fun pointerRawX(event: MotionEvent, pointerIndex: Int): Float =
        when {
            pointerIndex == 0 -> event.rawX
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> event.getRawX(pointerIndex)
            else -> event.rawX + (event.getX(pointerIndex) - event.x)
        }

    private fun pointerRawY(event: MotionEvent, pointerIndex: Int): Float =
        when {
            pointerIndex == 0 -> event.rawY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> event.getRawY(pointerIndex)
            else -> event.rawY + (event.getY(pointerIndex) - event.y)
        }

    private fun visibleSlots(): List<View> =
        slotsProvider().filter { it.visibility == View.VISIBLE && it.width > 0 }

    private fun animatePressBloom(pressed: Boolean) {
        if (glassView == null) return
        val target = if (pressed) GLASS_BAR_PRESS_SCALE else 1f
        pressScaleSpring?.cancel()
        if (!motionEnabled()) {
            applyPressScale(target)
            return
        }
        val holder = FloatValueHolder(pressScale * SPRING_SCALE)
        pressScaleSpring = SpringAnimation(holder).apply {
            spring = SpringForce(target * SPRING_SCALE).apply {
                stiffness = PRESS_SPRING_STIFFNESS
                dampingRatio = PRESS_SPRING_DAMPING
            }
            minimumVisibleChange = 1f
            addUpdateListener { _, value, _ ->
                applyPressScale(value / SPRING_SCALE)
            }
            addEndListener { _, canceled, _, _ ->
                if (!canceled) {
                    applyPressScale(target)
                }
            }
            start()
        }
    }

    private fun releasePressAndNudge() {
        animatePressBloom(pressed = false)
        glassView?.updateOverlayOpticalTouch(container.width * 0.5f, container.height * 0.5f, 0f)
        nudgeSpring?.cancel()
        if (!motionEnabled() || abs(appliedNudgeTx) < 0.25f) {
            applyNudgeTx(0f)
            return
        }
        val holder = FloatValueHolder(appliedNudgeTx)
        nudgeSpring = SpringAnimation(holder).apply {
            spring = SpringForce(0f).apply {
                stiffness = NUDGE_REBOUND_STIFFNESS
                dampingRatio = NUDGE_REBOUND_DAMPING
            }
            minimumVisibleChange = 0.5f
            addUpdateListener { _, value, _ ->
                applyNudgeTx(value)
            }
            addEndListener { _, canceled, _, _ ->
                if (!canceled) applyNudgeTx(0f)
            }
            start()
        }
    }

    private fun applyNudgeTx(targetNudgePx: Float) {
        val delta = targetNudgePx - appliedNudgeTx
        if (abs(delta) < 0.001f) return
        container.translationX += delta
        appliedNudgeTx = targetNudgePx
    }

    private fun applyPressScale(scale: Float) {
        pressScale = scale
        if (container.width > 0 && container.height > 0) {
            container.pivotX = container.width * 0.5f
            container.pivotY = container.height * 0.5f
        }
        container.scaleX = scale
        container.scaleY = scale
    }

    private fun cancelSpringsOnly() {
        nudgeSpring?.cancel()
        nudgeSpring = null
        pressScaleSpring?.cancel()
        pressScaleSpring = null
    }

    public companion object {
        internal const val MAX_NUDGE_DP: Float = 4f
        private const val HORIZONTAL_CANCEL_SLACK_DP: Float = 56f
        private const val VERTICAL_CANCEL_SLACK_DP: Float = 56f
        private const val HIGHLIGHT_EXTRA_H_DP: Float = 3f
        private const val HIGHLIGHT_EDGE_INSET_DP: Float = 4f
        private const val GLASS_BAR_PRESS_SCALE: Float = 1.045f
        private const val GLASS_SLOT_SINK_SCALE: Float = 0.94f
        private const val GROUP_SLOT_SINK_SCALE: Float = 0.96f
        private const val SLOT_PRESS_MS: Long = 130L
        private const val SLOT_RELEASE_MS: Long = 160L
        private const val SPRING_SCALE: Float = 1000f
        private const val PRESS_SPRING_STIFFNESS: Float = 340f
        private const val PRESS_SPRING_DAMPING: Float = 0.78f
        private const val NUDGE_REBOUND_STIFFNESS: Float = 300f
        private const val NUDGE_REBOUND_DAMPING: Float = 1.0f
        private val SLOT_INTERPOLATOR = DecelerateInterpolator(1.6f)

        /**
         * 挂载到液态玻璃动作胶囊（[WitLiquidGlassView]），以 overlay 托管整条胶囊的统一滑选、
         * 槽位高光、玻璃光学跟随与 `±4dp` 跟手弹性微移。
         */
        @JvmStatic
        public fun attachGlass(
            glassView: WitLiquidGlassView,
            slotsProvider: () -> List<View>,
        ): WitActionBarScrub {
            glassView.overlay?.cancelActiveGesture()
            val controller = WitActionBarScrub(glassView, glassView, slotsProvider)
            glassView.overlay = controller.glassOverlay
            return controller
        }

        /**
         * 挂载到常规横向动作栏容器（如批量选择底栏），通过子项触摸代理实现跨段滑选、
         * `±4dp` 跟手弹性微移与触感刻度，不改动按钮原有点击监听。
         */
        @JvmStatic
        public fun attachGroup(
            container: ViewGroup,
            slotsProvider: () -> List<View>,
        ): WitActionBarScrub {
            val controller = WitActionBarScrub(container, null, slotsProvider)
            container.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit

                    override fun onViewDetachedFromWindow(v: View) {
                        controller.cancelActiveGesture(immediate = true)
                    }
                },
            )
            controller.syncGroupTouchListeners()
            return controller
        }

        /**
         * 计算横向拖拽产生的弹性微移（px）：按容器宽度归一化到 `[-1, 1]`，经三次缓出压到 `±maxNudgePx`。
         */
        internal fun computeHorizontalNudgePx(
            dragDeltaPx: Float,
            barWidthPx: Float,
            maxNudgePx: Float,
        ): Float {
            if (!dragDeltaPx.isFinite() || !barWidthPx.isFinite() || barWidthPx <= 1f || maxNudgePx <= 0f) {
                return 0f
            }
            val fraction = (dragDeltaPx / barWidthPx).coerceIn(-1f, 1f)
            val a = abs(fraction)
            // 三次缓出：起手跟手灵敏、临近上限柔和收紧。
            val eased = 1f - (1f - a) * (1f - a) * (1f - a)
            return maxNudgePx * fraction.sign * eased
        }

        /**
         * 槽位横向命中测试：优先返回精确落入 `[left, right]` 的槽位；落在缝隙或胶囊两侧内边距时吸附到最近槽位。
         */
        internal fun hitTestSlotIndex(
            x: Float,
            lefts: FloatArray,
            rights: FloatArray,
            centers: FloatArray,
            count: Int,
        ): Int {
            if (count <= 0 || !x.isFinite()) return -1
            for (i in 0 until count) {
                if (x >= lefts[i] && x <= rights[i]) return i
            }
            var bestIdx = 0
            var bestDist = abs(x - centers[0])
            for (i in 1 until count) {
                val d = abs(x - centers[i])
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            return bestIdx
        }
    }
}
