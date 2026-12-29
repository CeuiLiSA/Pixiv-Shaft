package ceui.lisa.helper

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Rect
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.view.doOnPreDraw
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.lisa.view.DragDismissLayout
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.abs

/**
 * 大图查看页(透明窗口)的自绘转场,配合 [DragDismissLayout] 做出全屏弹窗观感:
 *  - 进场:内容从点击缩略图的屏幕矩形放大展开到全屏,黑底同步淡入;没带矩形的入口退化为居中放大淡入;
 *  - 回弹:竖向拖拽 / 预测式返回未过阈值,通过 [SpringAnimation] 承接松手初速度弹回原状;
 *  - 收场:手势拖出通过 [SpringAnimation] 承接松手速度缩回缩略图矩形或沿手势方向淡出;
 *    返回键等无手势退出走确定时长减速曲线;动画毕由宿主真正 finish。
 *
 * 内容变换统一以 view 中心为 pivot:目标态只需「缩放后中心对上矩形中心」,进/出共用同一组公式。
 * 缩略图矩形是屏幕坐标,用前换算成本窗口(根布局)坐标 —— 平板 Activity Embedding 下两者不重合。
 */
class ImageViewerTransition(
    private val root: DragDismissLayout,
    private val content: View,
    private val chromeViews: List<View>,
    enterScreenBounds: IntArray?,
) {
    private val background = root.background.mutate().also { root.background = it }
    private val enterBounds: Rect? = toScreenRect(enterScreenBounds)
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)
    private var animator: ValueAnimator? = null
    private val activeSprings = mutableListOf<SpringAnimation>()
    private var animationGeneration = 0
    private var exiting = false

    /** 不播进场动画(进程重建恢复)时直接铺满黑底。 */
    fun showImmediately() {
        background.alpha = 255
    }

    fun playEnter() {
        root.dragSuspended = true
        background.alpha = 0
        chromeViews.forEach { it.alpha = 0f }
        root.doOnPreDraw {
            val target = boundsInRoot(enterBounds)
            if (target != null && content.width > 0 && target.width() > 0) {
                val startScale = target.width().toFloat() / content.width
                val startTx = target.exactCenterX() - (content.left + content.width / 2f)
                val startTy = target.exactCenterY() - (content.top + content.height / 2f)
                runAnimation(ENTER_DURATION) { f ->
                    content.scaleX = lerp(startScale, 1f, f)
                    content.scaleY = content.scaleX
                    content.translationX = lerp(startTx, 0f, f)
                    content.translationY = lerp(startTy, 0f, f)
                    applyDim(f)
                }
            } else {
                content.alpha = 0f
                runAnimation(ENTER_DURATION) { f ->
                    content.alpha = f
                    content.scaleX = lerp(0.92f, 1f, f)
                    content.scaleY = content.scaleX
                    applyDim(f)
                }
            }
        }
    }

    /** 拖拽跟手阶段:黑底随位移变透明、工具条更快隐掉。内容变换由 [DragDismissLayout] 直接驱动。 */
    fun onDragProgress(fraction: Float) {
        if (!fraction.isFinite()) return
        val clamped = fraction.coerceIn(0f, 1f)
        background.alpha = (255 * (1f - clamped * 0.85f)).toInt().coerceIn(0, 255)
        val chromeAlpha = (1f - clamped * 3f).coerceIn(0f, 1f)
        chromeViews.forEach { it.alpha = chromeAlpha }
    }

    /**
     * 预测式返回手势开始:还在播的进场/回弹动画直接定格到终点,让手势从稳定态接管;
     * 同时挂起拖拽手势层,两套变换不打架。已在收场(exiting)则忽略。
     */
    fun onBackGestureStarted() {
        if (exiting) return
        val hadActive = animator != null || activeSprings.isNotEmpty()
        cancelActiveAnimations()
        if (hadActive) {
            snapToRest()
        }
        root.dragSuspended = true
    }

    /**
     * 预测式返回跟手阶段:内容随进度缩小并朝手势方向略平移(和系统的跨 Activity 预览一个味),
     * 黑底/工具条同步变淡。取消走 [springBack],提交走 [playExit] —— 两者都从当前态接续。
     */
    fun onBackGestureProgress(progress: Float, fromLeftEdge: Boolean) {
        // Kotlin 的 Float.NaN.coerceIn(0f, 1f) 会原样返回 NaN，直接赋给 View.scaleX 抛 IAE；
        // 部分机型 BackProgressAnimator 偶发 NaN 帧，丢弃坏帧即可保持上一帧视觉连续。
        if (exiting || !progress.isFinite()) return
        // 系统给的 progress 在常见提交点只有 0.3~0.5,线性映射几乎看不出缩小;
        // 走减速曲线让前半段就明显缩下去,手感才像系统的跨 Activity 预览。
        val raw = progress.coerceIn(0f, 1f)
        val f = 1f - (1f - raw) * (1f - raw)
        content.scaleX = lerp(1f, BACK_MIN_SCALE, f)
        content.scaleY = content.scaleX
        content.translationX = content.width * BACK_SHIFT_FRACTION * f * (if (fromLeftEdge) 1f else -1f)
        content.translationY = 0f
        background.alpha = (255 * (1f - f * BACK_DIM_FADE)).toInt().coerceIn(0, 255)
        val chromeAlpha = (1f - f * 3f).coerceIn(0f, 1f)
        chromeViews.forEach { it.alpha = chromeAlpha }
    }

    /**
     * 竖向拖拽 / 预测式返回手势未过阈值,从当前位置承接松手初速度弹回原状。
     *
     * @param velocityY 松手时的竖向速度（px/s，向下为正）；无速度信息（如预测式返回取消）传 0。
     */
    fun springBack(velocityY: Float = 0f) {
        if (exiting) return
        cancelActiveAnimations()
        val safeVelY = sanitizeVelocity(velocityY)
        if (!motionEnabled()) {
            snapToRest()
            root.dragSuspended = false
            return
        }
        root.dragSuspended = true
        val startTx = content.translationX
        val startTy = content.translationY
        val startScale = content.scaleX
        val startDim = background.alpha / 255f
        val startChrome = chromeViews.firstOrNull()?.alpha ?: 1f

        val needsTySpring = abs(startTy) >= 0.5f || abs(safeVelY) >= MIN_VELOCITY_PX
        val needsProgressSpring =
            abs(startTx) >= 0.5f ||
                abs(startScale - 1f) >= 0.001f ||
                abs(startDim - 1f) >= 0.005f ||
                abs(startChrome - 1f) >= 0.005f

        if (!needsTySpring && !needsProgressSpring) {
            snapToRest()
            root.dragSuspended = false
            return
        }

        val springs = ArrayList<SpringAnimation>(2)
        if (needsTySpring) {
            springs.add(
                SpringAnimation(content, DynamicAnimation.TRANSLATION_Y, 0f).apply {
                    spring = SpringForce(0f).apply {
                        stiffness = SPRING_BACK_STIFFNESS
                        dampingRatio = SPRING_BACK_DAMPING
                    }
                    setStartVelocity(safeVelY)
                },
            )
        } else {
            content.translationY = 0f
        }
        if (needsProgressSpring) {
            val progressVelocity = computeReturnProgressVelocity(startTy, safeVelY)
            springs.add(
                createProgressSpring(
                    stiffness = SPRING_BACK_STIFFNESS,
                    dampingRatio = SPRING_BACK_DAMPING,
                    startVelocity = progressVelocity,
                ) { f ->
                    content.translationX = lerp(startTx, 0f, f)
                    val s = lerp(startScale, 1f, f).coerceAtLeast(0.05f)
                    content.scaleX = s
                    content.scaleY = s
                    background.alpha = (255 * lerp(startDim, 1f, f).coerceIn(0f, 1f)).toInt()
                    val chromeAlpha = lerp(startChrome, 1f, f).coerceIn(0f, 1f)
                    chromeViews.forEach { it.alpha = chromeAlpha }
                },
            )
        }
        runSpringGroup(
            springs = springs,
            onComplete = {
                snapToRest()
                root.dragSuspended = false
            },
        )
    }

    /**
     * 收场动画。[backToBounds] 且带过矩形 → 缩回缩略图;否则淡出 —— [direction] 非空时同时沿该方向
     * 滑走（拖出手势用），为空表示没有方向偏好（返回键），纯原地淡出、不凭空往某个方向滑。
     *
     * 手势拖出（[fromSwipe] = true）走 [SpringAnimation] 并承接 [velocityY] 松手惯性；
     * 非手势关闭（返回键 / 弹窗确认）走确定时长减速曲线。从拖拽中断处接着播，不会跳变。重复调用只生效一次。
     */
    fun playExit(
        backToBounds: Boolean,
        direction: DragDismissLayout.Direction? = null,
        /**
         * 退出目标矩形的屏幕坐标（详情页回传的「当前页那一格」）。null = 沿用进场矩形。
         */
        exitScreenBounds: IntArray? = null,
        /** 松手时的竖向速度（px/s，向下为正）；仅 [fromSwipe] = true 时用于驱动弹簧初速。 */
        velocityY: Float = 0f,
        /** 是否来自拖拽手势释放；true 走物理弹簧承接惯性，false 走确定时长减速曲线。 */
        fromSwipe: Boolean = false,
        onEnd: () -> Unit,
    ) {
        if (exiting) return
        exiting = true
        root.dragSuspended = true
        cancelActiveAnimations()
        val startTx = content.translationX
        val startTy = content.translationY
        val startScale = content.scaleX
        val startAlpha = content.alpha
        val startDim = background.alpha / 255f
        val startChrome = chromeViews.firstOrNull()?.alpha ?: 1f
        val target =
            if (backToBounds) boundsInRoot(toScreenRect(exitScreenBounds) ?: enterBounds) else null

        if (!motionEnabled()) {
            applyExitFinalState(target, startTy, direction)
            root.dragSuspended = false
            onEnd()
            return
        }

        if (target != null && content.width > 0 && target.width() > 0) {
            val endScale = target.width().toFloat() / content.width
            val endTx = target.exactCenterX() - (content.left + content.width / 2f)
            val endTy = target.exactCenterY() - (content.top + content.height / 2f)
            if (fromSwipe) {
                val safeVelY = sanitizeVelocity(velocityY)
                val springs = ArrayList<SpringAnimation>(2)
                if (abs(startTy - endTy) >= 0.5f || abs(safeVelY) >= MIN_VELOCITY_PX) {
                    springs.add(
                        SpringAnimation(content, DynamicAnimation.TRANSLATION_Y, endTy).apply {
                            spring = SpringForce(endTy).apply {
                                stiffness = SWIPE_EXIT_STIFFNESS
                                dampingRatio = SWIPE_EXIT_BOUNDS_DAMPING
                            }
                            minimumVisibleChange = EXIT_TY_MIN_VISIBLE_CHANGE
                            setStartVelocity(safeVelY)
                        },
                    )
                } else {
                    content.translationY = endTy
                }
                val speedBoost = computeSwipeProgressBoost(content.height, safeVelY)
                springs.add(
                    createProgressSpring(
                        stiffness = SWIPE_EXIT_STIFFNESS,
                        dampingRatio = SWIPE_EXIT_BOUNDS_DAMPING,
                        startVelocity = speedBoost,
                        minVisibleChange = EXIT_PROGRESS_MIN_VISIBLE_CHANGE,
                    ) { f ->
                        val s = lerp(startScale, endScale, f).coerceAtLeast(0.05f)
                        content.scaleX = s
                        content.scaleY = s
                        content.translationX = lerp(startTx, endTx, f)
                        background.alpha = (255 * lerp(startDim, 0f, f).coerceIn(0f, 1f)).toInt()
                        val chromeAlpha = lerp(startChrome, 0f, f).coerceIn(0f, 1f)
                        chromeViews.forEach { it.alpha = chromeAlpha }
                    },
                )
                runSpringGroup(
                    springs = springs,
                    onComplete = {
                        content.scaleX = endScale
                        content.scaleY = endScale
                        content.translationX = endTx
                        content.translationY = endTy
                        background.alpha = 0
                        chromeViews.forEach { it.alpha = 0f }
                        root.dragSuspended = false
                        onEnd()
                    },
                )
            } else {
                runAnimation(EXIT_DURATION, onEnd) { f ->
                    content.scaleX = lerp(startScale, endScale, f)
                    content.scaleY = content.scaleX
                    content.translationX = lerp(startTx, endTx, f)
                    content.translationY = lerp(startTy, endTy, f)
                    background.alpha = (255 * lerp(startDim, 0f, f)).toInt().coerceIn(0, 255)
                    chromeViews.forEach { it.alpha = lerp(startChrome, 0f, f) }
                }
            }
        } else {
            val endTy = direction?.let { startTy + content.height * 0.22f * it.sign } ?: startTy
            if (fromSwipe && direction != null) {
                val safeVelY = sanitizeVelocity(velocityY)
                val flyDistance = maxOf(content.height * 0.22f, 1f)
                val directedVel = (safeVelY * direction.sign).coerceAtLeast(0f)
                val progressVel = (directedVel / flyDistance * SPRING_SCALE).coerceIn(0f, MAX_PROGRESS_VELOCITY)
                var completed = false
                var progressSpring: SpringAnimation? = null
                fun finishFadeExit() {
                    if (completed) return
                    completed = true
                    content.translationY = endTy
                    content.alpha = 0f
                    background.alpha = 0
                    chromeViews.forEach { it.alpha = 0f }
                    root.dragSuspended = false
                    onEnd()
                }
                progressSpring = createProgressSpring(
                    stiffness = SWIPE_EXIT_STIFFNESS,
                    dampingRatio = SWIPE_EXIT_DAMPING,
                    startVelocity = progressVel,
                    minVisibleChange = EXIT_PROGRESS_MIN_VISIBLE_CHANGE,
                ) { f ->
                    if (completed) return@createProgressSpring
                    if (f >= 1f) {
                        // 画面与黑底均已完全透明，无需继续空等弹簧回摆尾振阻塞底层交互。
                        progressSpring?.let { s ->
                            activeSprings.remove(s)
                            s.cancel()
                        }
                        finishFadeExit()
                        return@createProgressSpring
                    }
                    content.translationY = lerp(startTy, endTy, f)
                    content.alpha = lerp(startAlpha, 0f, f).coerceIn(0f, 1f)
                    background.alpha = (255 * lerp(startDim, 0f, f).coerceIn(0f, 1f)).toInt()
                    val chromeAlpha = lerp(startChrome, 0f, f).coerceIn(0f, 1f)
                    chromeViews.forEach { it.alpha = chromeAlpha }
                }
                runSpringGroup(
                    springs = listOf(progressSpring),
                    onComplete = ::finishFadeExit,
                )
            } else {
                runAnimation(EXIT_DURATION, onEnd) { f ->
                    content.translationY = lerp(startTy, endTy, f)
                    content.alpha = lerp(startAlpha, 0f, f)
                    background.alpha = (255 * lerp(startDim, 0f, f)).toInt().coerceIn(0, 255)
                    chromeViews.forEach { it.alpha = lerp(startChrome, 0f, f) }
                }
            }
        }
    }

    private fun applyExitFinalState(target: Rect?, startTy: Float, direction: DragDismissLayout.Direction?) {
        if (target != null && content.width > 0 && target.width() > 0) {
            val endScale = target.width().toFloat() / content.width
            content.scaleX = endScale
            content.scaleY = endScale
            content.translationX = target.exactCenterX() - (content.left + content.width / 2f)
            content.translationY = target.exactCenterY() - (content.top + content.height / 2f)
        } else {
            content.translationY = direction?.let { startTy + content.height * 0.22f * it.sign } ?: startTy
            content.alpha = 0f
        }
        background.alpha = 0
        chromeViews.forEach { it.alpha = 0f }
    }

    private fun snapToRest() {
        content.scaleX = 1f
        content.scaleY = 1f
        content.translationX = 0f
        content.translationY = 0f
        content.alpha = 1f
        background.alpha = 255
        chromeViews.forEach { it.alpha = 1f }
    }

    private fun applyDim(fraction: Float) {
        background.alpha = (255 * fraction).toInt().coerceIn(0, 255)
        chromeViews.forEach { it.alpha = fraction }
    }

    /** 屏幕坐标矩形 → 根布局(窗口)坐标;content 是根布局直接子 view,变换公式按同一坐标系算。 */
    private fun boundsInRoot(screen: Rect?): Rect? {
        val bounds = screen ?: return null
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        return Rect(bounds).apply { offset(-loc[0], -loc[1]) }
    }

    private fun createProgressSpring(
        stiffness: Float,
        dampingRatio: Float,
        startVelocity: Float,
        minVisibleChange: Float = SPRING_MIN_VISIBLE_CHANGE,
        onUpdate: (Float) -> Unit,
    ): SpringAnimation = SpringAnimation(FloatValueHolder(0f)).apply {
        spring = SpringForce(SPRING_SCALE).apply {
            this.stiffness = stiffness
            this.dampingRatio = dampingRatio
        }
        minimumVisibleChange = minVisibleChange
        setStartVelocity(startVelocity)
        addUpdateListener { _, value, _ ->
            onUpdate(value / SPRING_SCALE)
        }
    }

    private fun runSpringGroup(springs: List<SpringAnimation>, onComplete: () -> Unit) {
        val token = ++animationGeneration
        var remaining = springs.size
        activeSprings.addAll(springs)
        for (s in springs) {
            s.addEndListener { _, canceled, _, _ ->
                activeSprings.remove(s)
                if (canceled || token != animationGeneration) return@addEndListener
                remaining -= 1
                if (remaining == 0) {
                    onComplete()
                }
            }
            s.start()
        }
    }

    private fun cancelActiveAnimations() {
        animationGeneration++
        // 摘掉监听再 cancel:被顶替的动画不允许触发自己的 end 回调(会错误复位 dragSuspended / 提前 finish)
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
        if (activeSprings.isNotEmpty()) {
            val snapshot = activeSprings.toList()
            activeSprings.clear()
            snapshot.forEach { it.cancel() }
        }
    }

    private fun runAnimation(duration: Long, onEnd: (() -> Unit)? = null, onUpdate: (Float) -> Unit) {
        cancelActiveAnimations()
        val token = ++animationGeneration
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = easing
            addUpdateListener { onUpdate(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (token != animationGeneration) return
                    animator = null
                    root.dragSuspended = false
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    private fun lerp(from: Float, to: Float, fraction: Float): Float =
        from + (to - from) * fraction

    companion object {
        private const val ENTER_DURATION = 280L
        private const val EXIT_DURATION = 240L
        internal const val SPRING_SCALE = 1000f
        private const val SPRING_MIN_VISIBLE_CHANGE = 1f
        private const val EXIT_PROGRESS_MIN_VISIBLE_CHANGE = 3f
        private const val EXIT_TY_MIN_VISIBLE_CHANGE = 2f
        internal const val SPRING_BACK_STIFFNESS = 420f
        internal const val SPRING_BACK_DAMPING = 0.85f
        internal const val SWIPE_EXIT_STIFFNESS = 420f
        internal const val SWIPE_EXIT_DAMPING = 0.85f
        internal const val SWIPE_EXIT_BOUNDS_DAMPING = 0.88f
        private const val MAX_RELEASE_VELOCITY_PX = 6000f
        private const val MIN_VELOCITY_PX = 10f
        private const val MAX_PROGRESS_VELOCITY = 10_000f
        private const val MAX_RETURN_PROGRESS_VELOCITY = 4500f
        private const val MIN_RETURN_PROGRESS_VELOCITY = -2500f
        private const val RETURN_PROGRESS_DENOM_MIN_PX = 120f
        private const val MAX_BOUNDS_BOOST_VELOCITY = 4500f

        /** 预测式返回拉满时的内容缩放 / 横向偏移(占内容宽度) / 黑底淡出比例 */
        private const val BACK_MIN_SCALE = 0.72f
        private const val BACK_SHIFT_FRACTION = 0.10f
        private const val BACK_DIM_FADE = 0.7f

        internal fun sanitizeVelocity(velocityPxPerSec: Float): Float =
            if (velocityPxPerSec.isFinite()) {
                velocityPxPerSec.coerceIn(-MAX_RELEASE_VELOCITY_PX, MAX_RELEASE_VELOCITY_PX)
            } else {
                0f
            }

        /** 将松手竖向速度投影到回弹归一化进度速度（单位：SPRING_SCALE / s）。 */
        internal fun computeReturnProgressVelocity(startTy: Float, velocityY: Float): Float {
            if (!startTy.isFinite() || !velocityY.isFinite() || abs(startTy) < 12f) return 0f
            val signedDenom = if (startTy >= 0f) {
                maxOf(startTy, RETURN_PROGRESS_DENOM_MIN_PX)
            } else {
                minOf(startTy, -RETURN_PROGRESS_DENOM_MIN_PX)
            }
            return (-velocityY / signedDenom * SPRING_SCALE)
                .coerceIn(MIN_RETURN_PROGRESS_VELOCITY, MAX_RETURN_PROGRESS_VELOCITY)
        }

        /** 缩回缩略图场景下按甩手速率加速缩放进度，使快甩时缩放与位移同步收口。 */
        internal fun computeSwipeProgressBoost(contentHeight: Int, velocityY: Float): Float {
            if (!velocityY.isFinite() || contentHeight <= 0) return 0f
            val denom = maxOf(contentHeight * 0.45f, 1f)
            return (abs(velocityY) / denom * SPRING_SCALE).coerceIn(0f, MAX_BOUNDS_BOOST_VELOCITY)
        }
    }
}

/** 屏幕坐标数组 → [Rect]；长度或面积不合法时返回 null（进场与退出共用同一套校验）。 */
private fun toScreenRect(raw: IntArray?): Rect? =
    raw?.takeIf { it.size == 4 && it[2] > it[0] && it[3] > it[1] }
        ?.let { Rect(it[0], it[1], it[2], it[3]) }
