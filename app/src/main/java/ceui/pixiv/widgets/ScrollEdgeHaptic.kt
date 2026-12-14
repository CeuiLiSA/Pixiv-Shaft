package ceui.pixiv.widgets

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.appcompat.app.AppCompatViewInflater
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import ceui.lisa.activities.Shaft
import ceui.pixiv.witstudio.haptic.DiscreteStepHapticTracker
import ceui.pixiv.witstudio.haptic.ThresholdHapticState
import ceui.pixiv.witstudio.haptic.VelocityImpactCurve
import ceui.pixiv.witstudio.haptic.WitHaptics
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.tabs.TabLayout
import kotlin.math.abs

/**
 * 滑到边缘的触感（#1193）：用户拖动或惯性滑动把列表 / 滚动页带到首端或末端的那一下软撞触感，
 * 强度随到达边缘时的滚动速度平滑缩放（慢拖轻触、甩动惯性撞停沉稳但不刺手）；
 * 停在边缘上继续拉不重复震，离开边缘再回来才算下一次。代码触发的滚动（回顶按钮、恢复位置、
 * 设置搜索跳转到某一行）不震。
 *
 * 判定用滚动回调而不是 EdgeEffect：feed 框架的 fragment_feed 等二十多处列表是
 * `overScrollMode="never"`，那种列表根本不会调用 EdgeEffect。
 */
private class ScrollEdgeTracker {

    /** 当前停靠的边缘：-1 首端、1 末端、0 不在边缘。已停靠的边缘不再重复震。 */
    private var restingEdge = 0

    /**
     * 每次实际发生滚动后调用。[direction] 是这次滚动的方向，[canGoOn] 是滚完之后还能不能
     * 继续往这个方向滚。返回 true 表示这次滚动刚好撞上边缘。
     */
    fun onScrolled(direction: Int, canGoOn: Boolean): Boolean {
        if (canGoOn) {
            restingEdge = 0
            return false
        }
        if (restingEdge == direction) return false
        restingEdge = direction
        return true
    }
}

private fun View.playScrollEdgeHaptic(stepPx: Int) {
    if (Shaft.sSettings?.isScrollEdgeHapticEnable == false) return
    val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
    val intensity = VelocityImpactCurve.intensityFromStepDp(abs(stepPx) / density)
    WitHaptics.softBump(this, intensity, WitHaptics.Channel.SCROLL_EDGE)
}

/** RecyclerView 版：只有经过 DRAGGING 的那一轮滚动（含松手后的惯性）才算用户手势。 */
private class ScrollEdgeHapticListener : RecyclerView.OnScrollListener() {

    private val tracker = ScrollEdgeTracker()
    private var userScrolling = false

    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
        when (newState) {
            RecyclerView.SCROLL_STATE_DRAGGING -> userScrolling = true
            RecyclerView.SCROLL_STATE_IDLE -> userScrolling = false
        }
    }

    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
        val vertical = recyclerView.layoutManager?.canScrollVertically() ?: return
        val delta = if (vertical) dy else dx
        if (delta == 0) return
        val direction = if (delta > 0) 1 else -1
        val canGoOn = if (vertical) {
            recyclerView.canScrollVertically(direction)
        } else {
            recyclerView.canScrollHorizontally(direction)
        }
        if (tracker.onScrolled(direction, canGoOn) && userScrolling) {
            recyclerView.playScrollEdgeHaptic(delta)
        }
    }
}

/**
 * NestedScrollView 版（发现页、详情页、设置页等整页滚动的容器）。
 *
 * 它没有滚动状态回调，用户手势按「手指按着」或「这次手势甩出的惯性」认定；惯性没撞到边就
 * 停下时标记会留到下一次按下，期间若有代码把它滚到边缘会多震一下，可以接受。
 * 覆写 onScrollChanged 而不是 setOnScrollChangeListener：那是单监听位，BottomBarAutoHide 在用。
 */
private class ScrollEdgeHapticNestedScrollView(
    context: Context,
    attrs: AttributeSet?,
) : NestedScrollView(context, attrs) {

    private val tracker = ScrollEdgeTracker()
    private var touching = false
    private var flinging = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                flinging = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun fling(velocityY: Int) {
        flinging = true
        super.fling(velocityY)
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        val delta = t - oldt
        if (delta == 0) return
        val direction = if (delta > 0) 1 else -1
        if (tracker.onScrolled(direction, canScrollVertically(direction)) && (touching || flinging)) {
            flinging = false
            playScrollEdgeHaptic(delta)
        }
    }
}

/**
 * 全 App 统一带「越槛落锁 / 退回解扣」触感的下拉刷新容器：
 * - 拉过触发阈值（默认 64dp，与 AndroidX `SwipeRefreshLayout` 内部 `mTotalDragDistance` 对齐）
 *   时给一次清脆的 [WitHaptics.thresholdActivate]；
 * - 改变主意推回滞回线（84% 阈值）以内时给一次更轻的 [WitHaptics.thresholdDeactivate]；
 * - 精准兼容 `CoordinatorLayout + AppBarLayout` 嵌套折叠头场景：只有在折叠头展开完毕、
 *   转圈真正开始下拉之后才累积距离，绝不提前误震。
 */
open class HapticSwipeRefreshLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SwipeRefreshLayout(context, attrs) {

    private val thresholdState = ThresholdHapticState(
        activateThreshold = 1f,
        deactivateThreshold = ThresholdHapticState.DEFAULT_HYSTERESIS_RATIO,
    )
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var triggerDistancePx: Float = (DEFAULT_TRIGGER_DP * resources.displayMetrics.density)
        .toInt()
        .toFloat()
        .coerceAtLeast(1f)

    // NestedScrolling 路径状态（RecyclerView / NestedScrollView）
    private var nestedPullActive = false
    private var nestedPullPx = 0f
    private var lastParentConsumedY = 0
    private var lastParentOffsetY = 0

    // 直接触摸路径状态（非 NestedScroll 子 View，如 WebView / 空态）
    private var touchPointerId = MotionEvent.INVALID_POINTER_ID
    private var touchDownY = 0f
    private var touchInitialMotionY = 0f
    private var touchDragging = false

    override fun setDistanceToTriggerSync(distance: Int) {
        super.setDistanceToTriggerSync(distance)
        if (distance > 0) {
            triggerDistancePx = distance.toFloat()
        }
    }

    override fun setRefreshing(refreshing: Boolean) {
        super.setRefreshing(refreshing)
        if (refreshing) {
            nestedPullPx = 0f
            touchDragging = false
            thresholdState.reset()
        }
    }

    override fun onStartNestedScroll(child: View, target: View, nestedScrollAxes: Int): Boolean {
        val accepted = super.onStartNestedScroll(child, target, nestedScrollAxes)
        if (accepted) {
            nestedPullActive = true
            nestedPullPx = 0f
            thresholdState.reset()
        }
        return accepted
    }

    override fun onNestedPreScroll(target: View, dx: Int, dy: Int, consumed: IntArray) {
        if (dy > 0 && nestedPullPx > 0f) {
            nestedPullPx = (nestedPullPx - dy).coerceAtLeast(0f)
            if (isEnabled && !isRefreshing) {
                updatePullRatio(nestedPullPx / triggerDistancePx)
            }
        }
        super.onNestedPreScroll(target, dx, dy, consumed)
    }

    override fun dispatchNestedScroll(
        dxConsumed: Int,
        dyConsumed: Int,
        dxUnconsumed: Int,
        dyUnconsumed: Int,
        offsetInWindow: IntArray?,
        type: Int,
        consumed: IntArray,
    ) {
        val beforeConsumedY = consumed[1]
        super.dispatchNestedScroll(
            dxConsumed,
            dyConsumed,
            dxUnconsumed,
            dyUnconsumed,
            offsetInWindow,
            type,
            consumed,
        )
        lastParentConsumedY = consumed[1] - beforeConsumedY
        lastParentOffsetY = offsetInWindow?.getOrNull(1) ?: 0
    }

    override fun onNestedScroll(
        target: View,
        dxConsumed: Int,
        dyConsumed: Int,
        dxUnconsumed: Int,
        dyUnconsumed: Int,
        type: Int,
        consumed: IntArray,
    ) {
        lastParentConsumedY = 0
        lastParentOffsetY = 0
        super.onNestedScroll(target, dxConsumed, dyConsumed, dxUnconsumed, dyUnconsumed, type, consumed)
        if (type != ViewCompat.TYPE_TOUCH || !isEnabled || isRefreshing) return
        val unconsumedAfterParent = dyUnconsumed - lastParentConsumedY
        val remaining = if (unconsumedAfterParent == 0) {
            dyUnconsumed + lastParentOffsetY
        } else {
            unconsumedAfterParent
        }
        if (remaining < 0 && !canChildScrollUp()) {
            nestedPullPx += abs(remaining).toFloat()
            updatePullRatio(nestedPullPx / triggerDistancePx)
        }
    }

    override fun onStopNestedScroll(target: View) {
        super.onStopNestedScroll(target)
        nestedPullActive = false
        nestedPullPx = 0f
        thresholdState.reset()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touchPointerId = ev.getPointerId(0)
            touchDownY = ev.y
            touchDragging = false
            thresholdState.reset()
        }
        val wasDragging = touchDragging
        val intercepted = super.onInterceptTouchEvent(ev)
        if (intercepted && !wasDragging) {
            touchDragging = true
            touchInitialMotionY = touchDownY + touchSlop
        }
        return intercepted
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val handled = super.onTouchEvent(ev)
        if (nestedPullActive || !isEnabled || isRefreshing || canChildScrollUp()) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchDragging = false
                touchPointerId = MotionEvent.INVALID_POINTER_ID
                thresholdState.reset()
            }
            return handled
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchPointerId = ev.getPointerId(0)
                touchDownY = ev.y
                touchDragging = false
                thresholdState.reset()
            }
            MotionEvent.ACTION_MOVE -> {
                val index = ev.findPointerIndex(touchPointerId)
                if (index >= 0) {
                    val y = ev.getY(index)
                    if (!touchDragging && y - touchDownY > touchSlop) {
                        touchDragging = true
                        touchInitialMotionY = touchDownY + touchSlop
                    }
                    if (touchDragging) {
                        val overscrollTop = (y - touchInitialMotionY) * DIRECT_DRAG_RATE
                        updatePullRatio(overscrollTop / triggerDistancePx)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val index = ev.actionIndex
                if (index >= 0) {
                    touchPointerId = ev.getPointerId(index)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = ev.actionIndex
                if (ev.getPointerId(pointerIndex) == touchPointerId) {
                    val newIndex = if (pointerIndex == 0) 1 else 0
                    if (newIndex < ev.pointerCount) {
                        touchPointerId = ev.getPointerId(newIndex)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchDragging = false
                touchPointerId = MotionEvent.INVALID_POINTER_ID
                thresholdState.reset()
            }
        }
        return handled
    }

    private fun updatePullRatio(ratio: Float) {
        when (thresholdState.update(ratio.coerceAtLeast(0f))) {
            ThresholdHapticState.Transition.ACTIVATED -> WitHaptics.thresholdActivate(this)
            ThresholdHapticState.Transition.DEACTIVATED -> WitHaptics.thresholdDeactivate(this)
            ThresholdHapticState.Transition.NONE -> Unit
        }
    }

    private companion object {
        const val DEFAULT_TRIGGER_DP = 64f
        const val DIRECT_DRAG_RATE = 0.5f
    }
}

/**
 * 全 App `SwitchCompat` 统一带不对称物理拨片触感（开清脆落锁 / 关轻柔解扣）：
 * 仅响应用户点击（含整行 `performClick()`）与横向拖动，代码 `setChecked()` 零误震。
 */
private class HapticSwitchCompat(
    context: Context,
    attrs: AttributeSet?,
) : SwitchCompat(context, attrs) {

    private var toggledInToggle = false

    override fun toggle() {
        val before = isChecked
        super.toggle()
        if (isChecked != before) {
            toggledInToggle = true
            WitHaptics.toggle(this, isChecked)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val before = isChecked
        toggledInToggle = false
        return try {
            super.onTouchEvent(ev)
        } finally {
            if (!toggledInToggle && isChecked != before) {
                WitHaptics.toggle(this, isChecked)
            }
        }
    }
}

/** 全 App XML 里的 `MaterialSwitch` 同款不对称物理拨片触感。 */
private class HapticMaterialSwitch(
    context: Context,
    attrs: AttributeSet?,
) : MaterialSwitch(context, attrs) {

    private var toggledInToggle = false

    override fun toggle() {
        val before = isChecked
        super.toggle()
        if (isChecked != before) {
            toggledInToggle = true
            WitHaptics.toggle(this, isChecked)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val before = isChecked
        toggledInToggle = false
        return try {
            super.onTouchEvent(ev)
        } finally {
            if (!toggledInToggle && isChecked != before) {
                WitHaptics.toggle(this, isChecked)
            }
        }
    }
}

/**
 * 全 App `SeekBar` 统一带机械表冠微刻度 + 首尾端停触感：
 * 覆写 `onTouchEvent` 而不占 `OnSeekBarChangeListener` 单槽位，代码 `setProgress()` 零误震。
 */
private class HapticSeekBar(
    context: Context,
    attrs: AttributeSet?,
) : AppCompatSeekBar(context, attrs) {

    private val stepTracker = DiscreteStepHapticTracker(minIntervalMs = 30L)
    private var userTouching = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return super.onTouchEvent(event)
        val minVal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) min else 0
        val maxVal = max
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                userTouching = true
                val (bucket, _, _) = DiscreteStepHapticTracker.quantize(progress, minVal, maxVal)
                stepTracker.reset(bucket)
            }
        }
        val handled = super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (userTouching) {
                    val (bucket, bMin, bMax) = DiscreteStepHapticTracker.quantize(progress, minVal, maxVal)
                    when (stepTracker.onStep(bucket, bMin, bMax, SystemClock.uptimeMillis())) {
                        DiscreteStepHapticTracker.StepSignal.TICK -> WitHaptics.tick(this)
                        DiscreteStepHapticTracker.StepSignal.BOUNDARY -> WitHaptics.softBump(this, 0.30f)
                        DiscreteStepHapticTracker.StepSignal.NONE -> Unit
                    }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    userTouching = false
                    stepTracker.reset()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                userTouching = false
                stepTracker.reset()
            }
        }
        return handled
    }
}

/**
 * 全 App `TabLayout` 统一带清脆拨片切换触感：
 * 仅在用户手指实际点击本 TabLayout 触发切换时发 [WitHaptics.selection]（重选当前 Tab 发极轻
 * [WitHaptics.tick]），初始化、旋转重建与 ViewPager 被动同步一律静音。
 */
private class HapticTabLayout(
    context: Context,
    attrs: AttributeSet?,
) : TabLayout(context, attrs) {

    private var lastUserTouchMs: Long = 0L
    private var lastSelectedPosition: Int = Tab.INVALID_POSITION

    init {
        addOnTabSelectedListener(object : OnTabSelectedListener {
            override fun onTabSelected(tab: Tab) {
                val prev = lastSelectedPosition
                lastSelectedPosition = tab.position
                if (prev != Tab.INVALID_POSITION && prev != tab.position && isFromRecentUserTap()) {
                    WitHaptics.selection(tab.view)
                }
            }

            override fun onTabUnselected(tab: Tab) = Unit

            override fun onTabReselected(tab: Tab) {
                if (isFromRecentUserTap()) {
                    WitHaptics.tick(tab.view)
                }
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_UP) {
            lastUserTouchMs = SystemClock.uptimeMillis()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isFromRecentUserTap(): Boolean =
        isAttachedToWindow &&
            isLaidOut &&
            lastUserTouchMs > 0L &&
            SystemClock.uptimeMillis() - lastUserTouchMs <= USER_TAP_WINDOW_MS

    private companion object {
        const val USER_TAP_WINDOW_MS = 450L
    }
}

/**
 * 通过 AppTheme 的 `viewInflaterClass` 接管全 App 布局里的核心滚动与交互控件，零侵入赋予统一
 * 高标准触感，不用逐页接线：
 * - `RecyclerView` / `NestedScrollView`：动量感知边缘撞边触感（受设置开关控制）；
 * - `SwipeRefreshLayout`：下拉刷新越槛落锁 / 退回解扣触感；
 * - `SwitchCompat` / `MaterialSwitch`：不对称物理开关拨动触感；
 * - `SeekBar`：机械刻度微震 + 首尾端停触感；
 * - `TabLayout`：用户点击切 Tab 的清脆拨片触感。
 *
 * 其余控件交还 AppCompat 默认流程。AppCompat 按类名反射实例化本类，keep 规则见 proguard-rules.pro。
 */
class ShaftViewInflater : AppCompatViewInflater() {

    override fun createSeekBar(context: Context, attrs: AttributeSet?): AppCompatSeekBar =
        HapticSeekBar(context, attrs)

    // 参数照 AppCompat 的 Java 签名声明为可空：它们没有 @NonNull 标注，写成非空类型 Kotlin
    // 会在入口插空检查，任何传 null 的调用方都会在这里崩，而默认流程本身容忍 attrs 为 null。
    override fun createView(context: Context?, name: String?, attrs: AttributeSet?): View? {
        if (context == null) return null
        return when (name) {
            RECYCLER_VIEW_TAG -> RecyclerView(context, attrs).apply {
                addOnScrollListener(ScrollEdgeHapticListener())
            }
            NESTED_SCROLL_VIEW_TAG -> ScrollEdgeHapticNestedScrollView(context, attrs)
            SWIPE_REFRESH_LAYOUT_TAG -> HapticSwipeRefreshLayout(context, attrs)
            SWITCH_COMPAT_TAG -> HapticSwitchCompat(context, attrs)
            MATERIAL_SWITCH_TAG -> HapticMaterialSwitch(context, attrs)
            APPCOMPAT_SEEK_BAR_TAG -> HapticSeekBar(context, attrs)
            TAB_LAYOUT_TAG -> HapticTabLayout(context, attrs)
            else -> null
        }
    }

    private companion object {
        const val RECYCLER_VIEW_TAG = "androidx.recyclerview.widget.RecyclerView"
        const val NESTED_SCROLL_VIEW_TAG = "androidx.core.widget.NestedScrollView"
        const val SWIPE_REFRESH_LAYOUT_TAG = "androidx.swiperefreshlayout.widget.SwipeRefreshLayout"
        const val SWITCH_COMPAT_TAG = "androidx.appcompat.widget.SwitchCompat"
        const val MATERIAL_SWITCH_TAG = "com.google.android.material.materialswitch.MaterialSwitch"
        const val APPCOMPAT_SEEK_BAR_TAG = "androidx.appcompat.widget.AppCompatSeekBar"
        const val TAB_LAYOUT_TAG = "com.google.android.material.tabs.TabLayout"
    }
}
