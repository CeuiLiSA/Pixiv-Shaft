package ceui.lisa.view

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.RelativeLayout
import ceui.pixiv.witstudio.haptic.ThresholdHapticState
import ceui.pixiv.witstudio.haptic.WitHaptics
import kotlin.math.abs
import kotlin.math.max

/**
 * 大图查看页根布局:接管「图片已到顶/底」状态下的单指继续外拉,让内容视图跟手位移/缩小,
 * 松手后由宿主决定收掉页面还是回弹 —— 小红书式全屏弹窗手势的手势层。
 *
 * 只做手势跟踪与跟手变换,不做动画:进场/回弹/收场动画统一归宿主(ImageViewerTransition),
 * 避免两处同时驱动同一组 view 属性打架。
 *
 * 与 ZoomImage 的配合:GlideZoomImageView 在 ACTION_DOWN 时 requestDisallowInterceptTouchEvent(true)。
 * 本布局从 dispatchTouchEvent 旁观完整事件流，只在图片已到边界时清掉该禁令并接管，
 * 因此可以在同一手势中从图片平移无缝转为整页收起，又不会抢缩放/长图滚动/翻页手势。
 */
class DragDismissLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RelativeLayout(context, attrs, defStyleAttr) {

    enum class Direction(val sign: Float) {
        UP(-1f),
        DOWN(1f),
    }

    interface Callback {
        /** 此刻是否允许沿 [direction] 开始拖拽关闭。 */
        fun canStartDismissDrag(direction: Direction): Boolean

        /** 拖拽进行中。[fraction] 0=原位、1=拖满,宿主用它驱动黑底/工具条透明度。 */
        fun onDismissDragUpdate(fraction: Float)

        /** 松手。[shouldDismiss] true=越过距离/速度阈值要求收掉页面,false=请求回弹。 */
        fun onDismissDragRelease(shouldDismiss: Boolean, direction: Direction, velocityY: Float)
    }

    var callback: Callback? = null

    /** 跟手位移/缩放施加到的内容视图(= ViewPager)。 */
    var dragTargetView: View? = null

    /** 进场/回弹/收场动画期间置 true,禁止手势插一脚。 */
    var dragSuspended = false

    /**
     * 松手判定收掉的拖拽距离阈值(相对本布局高度)。宿主可按用户设置覆盖。
     * 越小越灵敏,默认 [DEFAULT_DISMISS_DISTANCE_FRACTION]。
     */
    var dismissDistanceFraction = DEFAULT_DISMISS_DISTANCE_FRACTION

    /**
     * 快速外甩判定收掉的速度阈值,单位 dp/s。宿主可按用户设置覆盖。
     * 越小越灵敏,默认 [DEFAULT_FLING_DISMISS_VELOCITY_DP]。
     */
    var flingDismissVelocityDp = DEFAULT_FLING_DISMISS_VELOCITY_DP

    /**
     * 拖满时内容缩小比例(默认 0.3 → 缩到 0.7 倍),即跟手阶段的视觉反馈强度。
     * 宿主可按用户设置覆盖,默认 [DEFAULT_MAX_DRAG_SCALE_SHRINK]。
     */
    var maxDragScaleShrink = DEFAULT_MAX_DRAG_SCALE_SHRINK

    /**
     * 叠在内容之上、需要「盖着时禁止拖动退出」的浮层判定集合。
     *
     * 宿主在装配阶段把判定接进来即可：只要任一判定为 true，本布局就不接管竖向手势，
     * 也不会去清子 view 的 disallow-intercept 禁令。用判定而不是在手势链路里硬编码 view id，
     * 是为了后续新增浮层时只多一条注册，不用再往判定里塞分支。
     */
    private val dismissBlockingChecks = ArrayList<() -> Boolean>()

    /** 便捷重载：把「这个浮层可见」当成一条拦手判定。 */
    fun addDismissBlockingOverlay(overlay: View) {
        addDismissBlockingCheck { overlay.visibility == VISIBLE }
    }

    /**
     * 注册一条「此刻是否要拦下拖动退出」的判定：返回 true 就不放行。
     *
     * 适合浮层不是本布局固定子 view 的场景 —— 例如 ViewPager 每一页各自带一份框选层，
     * 由宿主按当前页查询。装配阶段注册一次即可，长期有效。
     */
    fun addDismissBlockingCheck(check: () -> Boolean) {
        dismissBlockingChecks.add(check)
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var velocityTracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragging = false
    private var gestureRejected = false
    private var consumeUntilGestureEnd = false
    private var dragDirection = Direction.DOWN
    private val dismissThreshold = ThresholdHapticState(
        activateThreshold = 1f,
        deactivateThreshold = DISMISS_HYSTERESIS_RATIO,
    )

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // 上一次被多指取消的序列理论上会以 UP/CANCEL 收尾，
            // 这里再兜底复位，避免异常事件流把下一次手势也吞掉。
            consumeUntilGestureEnd = false
        } else if (consumeUntilGestureEnd) {
            // 父布局已经接管后不能在同一序列中把事件还给收过 CANCEL
            // 的 ZoomImage，因此取消拖拽后吞到本次手势结束。
            if (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                consumeUntilGestureEnd = false
            }
            return true
        }

        // ZoomImage 从 ACTION_DOWN 起会禁止祖先拦截，因此所有需要
        // 旁观完整事件流的判定都放在 dispatchTouchEvent。
        if (ev.pointerCount > 1) {
            gestureRejected = true
            if (dragging) {
                // 父布局已接管后再落下第二指：立即回弹，不再用可变的
                // pointer index 0 计算位移/速度，避免主指抬起后图片跳变甚至误关闭。
                consumeUntilGestureEnd = true
                endDrag(shouldDismiss = false, velocityY = 0f)
                return true
            }
        } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
            releaseChildInterceptAtVerticalEdge(ev)
        }
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP ||
            ev.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            // 子 view 禁止拦截时，onInterceptTouchEvent 看不到收尾事件。
            // 在分发出口统一回收，避免非关闭手势把 tracker 留到下次 DOWN。
            velocityTracker?.recycle()
            velocityTracker = null
        }
        return handled
    }

    /**
     * ZoomImage 1.4.0 只在单指拖动首次越过 slop 时检查能否滚动；
     * 如果手势从图片中部开始，它到边界后不会再主动放行父布局。
     * 本布局在分发入口持续旁观：同一手势到顶/底后主动清掉
     * requestDisallowInterceptTouchEvent，让当前 MOVE 立即进入 onInterceptTouchEvent。
     */
    private fun releaseChildInterceptAtVerticalEdge(ev: MotionEvent) {
        if (dragging || gestureRejected || dragSuspended) return
        val dx = ev.x - downX
        val dy = ev.y - downY
        if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
            // 手势一旦明确为横向，整个序列留给 ZoomImage / ViewPager。
            gestureRejected = true
            return
        }
        if (abs(dy) <= touchSlop || abs(dy) <= abs(dx)) return
        val direction = if (dy > 0f) Direction.DOWN else Direction.UP
        if (canStartDismiss(direction)) {
            // 在自身上调用才会同时清除本 ViewGroup 的
            // FLAG_DISALLOW_INTERCEPT，只通知 parent 不足以让 super.dispatchTouchEvent 重新询问拦截。
            requestDisallowInterceptTouchEvent(false)
        }
    }

    /**
     * 此刻能否沿 [direction] 起手拖动退出。有拦手浮层（判定为 true）时一律不放行——
     * 此时手势属于浮层，不该穿透下去把整页拖走；否则再交给宿主的 [Callback.canStartDismissDrag]。
     */
    private fun canStartDismiss(direction: Direction): Boolean =
        !isDismissBlocked() && callback?.canStartDismissDrag(direction) == true

    /** 任一注册的拦手判定为 true 即拦下拖动退出；[dismissBlockingChecks] 为空时恒为 false。 */
    private fun isDismissBlocked(): Boolean = dismissBlockingChecks.any { it() }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragging = false
                gestureRejected = dragSuspended
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) return true
                if (gestureRejected || ev.pointerCount > 1) return false
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                    // 横向优先给 ViewPager 翻页,本次手势不再考虑竖向关闭
                    gestureRejected = true
                    return false
                }
                if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                    val direction = if (dy > 0f) Direction.DOWN else Direction.UP
                    if (!canStartDismiss(direction)) {
                        gestureRejected = true
                        return false
                    }
                    dragging = true
                    dragDirection = direction
                    dismissThreshold.reset()
                    // 从拦截点起算位移,避免起手瞬间跳过一个 slop 的距离
                    dragStartX = ev.x
                    dragStartY = ev.y
                    // 到边界前可能已在 ZoomImage 里平移了很久；关闭速度只应
                    // 从父布局真正接管的时刻起算，不混入前半段手势。
                    velocityTracker?.clear()
                    velocityTracker?.addMovement(ev)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        return dragging
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!dragging) return false
        velocityTracker?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> applyDrag(ev.x - dragStartX, ev.y - dragStartY)
            MotionEvent.ACTION_UP -> {
                val vt = velocityTracker
                vt?.computeCurrentVelocity(1000)
                val velocityY = vt?.yVelocity ?: 0f
                val dy = ev.y - dragStartY
                val directedDistance = dy * dragDirection.sign
                val directedVelocity = velocityY * dragDirection.sign
                val flingThreshold = flingDismissVelocityDp * resources.displayMetrics.density
                val shouldDismiss = directedDistance > 0f &&
                        (directedDistance > height * dismissDistanceFraction ||
                                directedVelocity > flingThreshold)
                if (shouldDismiss && !dismissThreshold.isActivated) {
                    WitHaptics.thresholdActivate(this)
                }
                endDrag(shouldDismiss, velocityY)
            }
            MotionEvent.ACTION_CANCEL -> endDrag(shouldDismiss = false, velocityY = 0f)
        }
        return true
    }

    private fun endDrag(shouldDismiss: Boolean, velocityY: Float) {
        dragging = false
        dismissThreshold.reset()
        velocityTracker?.recycle()
        velocityTracker = null
        callback?.onDismissDragRelease(shouldDismiss, dragDirection, velocityY)
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val target = dragTargetView ?: return
        val directedDistance = dy * dragDirection.sign
        // 拦截后反向拖过原点时只给轻微阻尼，不触发缩小/关闭。
        val ty = if (directedDistance >= 0f) dy else dy * 0.2f
        val fraction = (max(0f, directedDistance) / (height * 0.4f)).coerceIn(0f, 1f)
        val triggerPx = (height * dismissDistanceFraction).coerceAtLeast(1f)
        val dismissRatio = max(0f, directedDistance) / triggerPx
        when (dismissThreshold.update(dismissRatio)) {
            ThresholdHapticState.Transition.ACTIVATED -> WitHaptics.thresholdActivate(this)
            ThresholdHapticState.Transition.DEACTIVATED -> WitHaptics.thresholdDeactivate(this)
            ThresholdHapticState.Transition.NONE -> Unit
        }
        val scale = 1f - maxDragScaleShrink * fraction
        target.translationX = dx
        target.translationY = ty
        target.scaleX = scale
        target.scaleY = scale
        callback?.onDismissDragUpdate(fraction)
    }

    companion object {
        /** 默认松手距离阈值(相对本布局高度):0.18。 */
        const val DEFAULT_DISMISS_DISTANCE_FRACTION = 0.18f

        /** 默认外甩速度阈值,单位 dp/s:1200。 */
        const val DEFAULT_FLING_DISMISS_VELOCITY_DP = 1200f

        /** 默认拖满缩小比例:0.3(缩到 0.7 倍)。 */
        const val DEFAULT_MAX_DRAG_SCALE_SHRINK = 0.3f

        /** 退回滞回比例：拖回阈值 82% 以内时给一次轻解扣触感。 */
        private const val DISMISS_HYSTERESIS_RATIO = 0.82f
    }
}
