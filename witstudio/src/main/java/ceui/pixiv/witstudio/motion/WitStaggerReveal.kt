package ceui.pixiv.witstudio.motion

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.isVisible
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.min

/** Cancellable handle returned by WitStudio motion primitives. */
public interface WitMotionHandle {
    /** True while awaiting pre-draw or actively animating. */
    public val isActive: Boolean

    /** Cancels any pending pre-draw or running spring and resets animated views to resting state. */
    public fun cancel(resetViews: Boolean = true)
}

/**
 * Spring-driven staggered wave reveal for visible children of any [ViewGroup] (including
 * `RecyclerView` lists, 2/3-column grids, and staggered waterfalls).
 *
 * Key guarantees:
 * - Captures children in natural reading order (top-row bucket, then start-to-end honoring RTL) so
 *   multi-column waterfalls cascade in a cohesive diagonal wave.
 * - Applies frame `0` inside `OnPreDrawListener` before the first painted frame so cards never
 *   flash un-animated for 1 frame before sliding in.
 * - Uses pure RenderNode properties (`alpha`, `translationY`, `scaleX/Y`) with zero `requestLayout`
 *   and zero `clipBounds`, staying locked at 120Hz.
 * - Tracks every touched child explicitly and resets every view cleanly on settle, cancel, or detach.
 */
public object WitStaggerReveal {

    public data class Config(
        val maxItems: Int = 8,
        val baseTravelDp: Float = 18f,
        val stepTravelDp: Float = 4f,
        val horizontalTravelDp: Float = 0f,
        val scaleFrom: Float = 0.972f,
        val alphaStep: Float = 0.055f,
        val alphaWindow: Float = 0.56f,
        val offsetStep: Float = 0.042f,
        val stiffness: Float = WitMotionCurves.REVEAL_STIFFNESS,
        val dampingRatio: Float = WitMotionCurves.REVEAL_DAMPING,
    )

    public val DEFAULT_CONFIG: Config = Config()
    public val SUBTLE_CONFIG: Config = Config(
        maxItems = 8,
        baseTravelDp = 14f,
        stepTravelDp = 3f,
        scaleFrom = 0.980f,
        alphaStep = 0.048f,
        alphaWindow = 0.52f,
        offsetStep = 0.036f,
        stiffness = 460f,
        dampingRatio = 0.93f,
    )
    public val HORIZONTAL_RAIL_CONFIG: Config = Config(
        maxItems = 5,
        baseTravelDp = 4f,
        stepTravelDp = 0f,
        horizontalTravelDp = 16f,
        scaleFrom = 0.976f,
        alphaStep = 0.06f,
        alphaWindow = 0.56f,
        offsetStep = 0.045f,
        stiffness = 440f,
        dampingRatio = 0.92f,
    )

    /**
     * Schedules a single-shot staggered reveal on [container]'s next pre-draw pass (after pending
     * layout places new children). Returns a [WitMotionHandle] that cancels cleanly on user scroll,
     * replacement submission, or detach.
     */
    public fun playOnNextPreDraw(
        container: ViewGroup,
        config: Config = DEFAULT_CONFIG,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
        onFinished: (() -> Unit)? = null,
    ): WitMotionHandle {
        if (!motionEnabledProvider()) {
            onFinished?.invoke()
            return NoOpHandle
        }
        return ActiveRevealHandle(container, config, onFinished).also { it.start() }
    }

    /**
     * Sorts candidate views in visual reading order (grouped into coarse vertical row bands so
     * staggered-grid cards in neighboring columns cascade cleanly left-to-right / RTL).
     */
    internal fun sortInReadingOrder(views: MutableList<View>, rowBucketPx: Int, isRtl: Boolean) {
        val bucket = rowBucketPx.coerceAtLeast(1)
        views.sortWith(
            compareBy<View> { it.top / bucket }
                .thenBy { if (isRtl) -it.right else it.left }
                .thenBy { it.top },
        )
    }

    private object NoOpHandle : WitMotionHandle {
        override val isActive: Boolean = false
        override fun cancel(resetViews: Boolean) = Unit
    }

    private class ActiveRevealHandle(
        private val container: ViewGroup,
        private val config: Config,
        private var onFinished: (() -> Unit)?,
    ) : WitMotionHandle {

        private val animatedViews = ArrayList<View>(config.maxItems)
        private val holder = FloatValueHolder(0f)
        private var spring: SpringAnimation? = null
        private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        private var attachListener: View.OnAttachStateChangeListener? = null
        private var finished = false

        override val isActive: Boolean
            get() = !finished

        fun start() {
            val detach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    cancel(resetViews = true)
                }
            }
            attachListener = detach
            container.addOnAttachStateChangeListener(detach)

            val listener = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    removePreDraw(this)
                    if (finished) return true
                    launchFromLaidOutChildren()
                    return true
                }
            }
            preDrawListener = listener
            container.viewTreeObserver.addOnPreDrawListener(listener)
            container.invalidate()
        }

        private fun launchFromLaidOutChildren() {
            val count = container.childCount
            if (count <= 0) {
                complete(invokeCallback = true)
                return
            }
            val candidates = ArrayList<View>(count)
            val parentBottom = container.height.takeIf { it > 0 } ?: Int.MAX_VALUE
            for (i in 0 until count) {
                val child = container.getChildAt(i) ?: continue
                if (!child.isVisible || child.height <= 0 || child.width <= 0) continue
                if (child.bottom <= 0 || child.top >= parentBottom) continue
                candidates.add(child)
            }
            if (candidates.isEmpty()) {
                complete(invokeCallback = true)
                return
            }
            val isRtl = container.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val rowBucketPx = container.context.dpF(48f).toInt().coerceAtLeast(1)
            sortInReadingOrder(candidates, rowBucketPx = rowBucketPx, isRtl = isRtl)
            val limit = min(candidates.size, config.maxItems.coerceAtLeast(1))
            for (i in 0 until limit) {
                animatedViews.add(candidates[i])
            }

            // Apply initial frame (u = 0) synchronously pre-draw so cards never flash before animating.
            applyRevealProgress(0f)

            holder.value = 0f
            val anim = SpringAnimation(holder).apply {
                spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                    stiffness = config.stiffness
                    dampingRatio = config.dampingRatio
                }
                minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
                addUpdateListener { _, value, _ ->
                    if (finished) return@addUpdateListener
                    val u = (value / WitMotionCurves.SPRING_SCALE).coerceIn(0f, 1f)
                    applyRevealProgress(u)
                }
                addEndListener { _, canceled, _, _ ->
                    if (!canceled && !finished) {
                        complete(invokeCallback = true)
                    }
                }
            }
            spring = anim
            anim.start()
        }

        private fun applyRevealProgress(u: Float) {
            val ctx = container.context
            val baseTravelPx = ctx.dpF(config.baseTravelDp)
            val stepTravelPx = ctx.dpF(config.stepTravelDp)
            val horizontalTravelPx = ctx.dpF(config.horizontalTravelDp)
            val horizontalDir = if (container.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
            val maxSlot = (config.maxItems - 1).coerceAtLeast(0)
            for (i in animatedViews.indices) {
                val view = animatedViews[i]
                val alpha = WitMotionCurves.staggerAlpha(
                    u = u,
                    slot = i,
                    maxSlots = maxSlot,
                    step = config.alphaStep,
                    window = config.alphaWindow,
                )
                val offsetFactor = WitMotionCurves.staggerOffsetFactor(
                    u = u,
                    slot = i,
                    maxSlots = maxSlot,
                    step = config.offsetStep,
                )
                if (view.width > 0) {
                    view.pivotX = view.width * 0.5f
                    view.pivotY = 0f
                }
                val wasZero = view.alpha <= 0.001f
                view.alpha = alpha
                if (wasZero && alpha > 0.001f) {
                    view.invalidate()
                }
                view.translationY = (baseTravelPx + i * stepTravelPx) * offsetFactor
                if (horizontalTravelPx != 0f) {
                    view.translationX = horizontalDir * horizontalTravelPx * offsetFactor
                }
                val scale = config.scaleFrom + (1f - config.scaleFrom) * (1f - offsetFactor)
                view.scaleX = scale
                view.scaleY = scale
            }
        }

        override fun cancel(resetViews: Boolean) {
            if (finished) return
            finished = true
            removePreDraw(preDrawListener)
            removeAttachListener()
            val running = spring
            spring = null
            running?.cancel()
            if (resetViews) {
                resetViewsToRest()
            }
            animatedViews.clear()
            onFinished = null
        }

        private fun complete(invokeCallback: Boolean) {
            if (finished) return
            finished = true
            removePreDraw(preDrawListener)
            removeAttachListener()
            spring = null
            resetViewsToRest()
            animatedViews.clear()
            val cb = onFinished
            onFinished = null
            if (invokeCallback) cb?.invoke()
        }

        private fun resetViewsToRest() {
            for (i in animatedViews.indices) {
                val v = animatedViews[i]
                v.alpha = 1f
                v.translationX = 0f
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    v.resetPivot()
                } else if (v.width > 0 && v.height > 0) {
                    v.pivotX = v.width * 0.5f
                    v.pivotY = v.height * 0.5f
                }
            }
        }

        private fun removePreDraw(listener: ViewTreeObserver.OnPreDrawListener?) {
            if (listener == null) return
            val vto = container.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(listener)
            if (preDrawListener === listener) preDrawListener = null
        }

        private fun removeAttachListener() {
            val l = attachListener ?: return
            container.removeOnAttachStateChangeListener(l)
            attachListener = null
        }
    }
}
