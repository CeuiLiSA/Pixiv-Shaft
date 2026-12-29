package ceui.pixiv.witstudio.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.view.View
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 解析式近临界阻尼弹簧插值器：把固有周期 `0.75s`、阻尼比 `0.98` 的欠阻尼弹簧收敛曲线
 * 压缩映射到 `[0, 1]` 归一化时间域。起步响应干脆，尾段极轻柔停稳，无多余回弹过冲，
 * 适合悬浮底栏与悬浮操作胶囊的收放、让位过渡。
 */
public object WitDockMotionInterpolator : TimeInterpolator {
    private const val PERIOD_SECONDS: Double = 0.75
    private const val DAMPING_RATIO: Double = 0.98

    private val omega: Double = 2.0 * PI / PERIOD_SECONDS
    private val stiffness: Double = omega * omega
    private val damping: Double = DAMPING_RATIO * 2.0 * omega
    private val decay: Double = -damping / 2.0
    private val frequency: Double = sqrt(4.0 * stiffness - damping * damping) / 2.0
    private val sineCoefficient: Double = decay / frequency
    private val endValue: Double = evaluateRaw(1.0)

    override fun getInterpolation(input: Float): Float {
        if (!input.isFinite() || input <= 0f) return 0f
        if (input >= 1f) return 1f
        return (evaluateRaw(input.toDouble()) / endValue).toFloat().coerceIn(0f, 1f)
    }

    private fun evaluateRaw(fraction: Double): Double =
        1.0 + exp(decay * fraction) * (
            -cos(frequency * fraction) + sineCoefficient * sin(frequency * fraction)
            )
}

/**
 * 悬浮底栏 / 悬浮操作胶囊的统一收放动效参数与驱动器：
 * 以底边中点为缩放锚点，在 `scale 1.0 ↔ 0.72` 与 `alpha 1.0 ↔ 0.0` 间按
 * [WitDockMotionInterpolator] 平滑过渡，避免悬浮玻璃胶囊硬生生掉出屏幕底边。
 */
public object WitDockMotion {
    /** 收起 / 让位时长（毫秒）。 */
    public const val HIDE_DURATION_MS: Long = 400L

    /** 恢复浮回时长（毫秒）。 */
    public const val SHOW_DURATION_MS: Long = 260L

    /** 收起终态缩放比例（锚定底边中点）。 */
    public const val EXIT_SCALE: Float = 0.72f

    private const val SHOW_START_ALPHA: Float = 0.004f

    /** 共享近临界阻尼插值器。 */
    @JvmField
    public val interpolator: TimeInterpolator = WitDockMotionInterpolator

    /**
     * 将悬浮栏向底边中点缩小并淡出；终态置为 [View.INVISIBLE]（保留布局高度，不影响安全区计算）。
     */
    @JvmStatic
    @JvmOverloads
    public fun hide(
        view: View,
        immediate: Boolean = false,
        onEnd: (() -> Unit)? = null,
    ) {
        view.animate().setListener(null).cancel()
        (view as? WitLiquidGlassView)?.cancelActiveInteractions()
        if (view.width > 0 && view.height > 0) {
            view.pivotX = view.width * 0.5f
            view.pivotY = view.height.toFloat()
        }
        if (immediate || !motionEnabled()) {
            view.scaleX = EXIT_SCALE
            view.scaleY = EXIT_SCALE
            view.alpha = 0f
            view.translationY = 0f
            if (view.visibility == View.VISIBLE) {
                view.visibility = View.INVISIBLE
            }
            onEnd?.invoke()
            return
        }
        if (view.visibility == View.INVISIBLE) {
            view.visibility = View.VISIBLE
        }
        view.animate()
            .scaleX(EXIT_SCALE)
            .scaleY(EXIT_SCALE)
            .alpha(0f)
            .translationY(0f)
            .setDuration(HIDE_DURATION_MS)
            .setInterpolator(interpolator)
            .setListener(
                object : AnimatorListenerAdapter() {
                    private var canceled = false

                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        view.animate().setListener(null)
                        if (!canceled) {
                            if (view.visibility == View.VISIBLE) {
                                view.visibility = View.INVISIBLE
                            }
                            onEnd?.invoke()
                        }
                    }
                },
            )
            .start()
    }

    /**
     * 将悬浮栏从底边中点放大并淡入恢复；落定后把锚点还回中心，保证液态玻璃按压膨胀居中。
     */
    @JvmStatic
    @JvmOverloads
    public fun show(
        view: View,
        immediate: Boolean = false,
        onEnd: (() -> Unit)? = null,
    ) {
        view.animate().setListener(null).cancel()
        if (view.visibility == View.INVISIBLE) {
            view.visibility = View.VISIBLE
        }
        if (immediate || !motionEnabled()) {
            resetTransform(view)
            onEnd?.invoke()
            return
        }
        if (view.alpha <= 0f) {
            // 让玻璃宿主（alpha > 0 判定）在首帧即恢复实时采样，避免淡入期间退回扁平兜底底色。
            view.alpha = SHOW_START_ALPHA
            (view.parent as? View)?.invalidate()
        }
        if (view.width > 0 && view.height > 0) {
            view.pivotX = view.width * 0.5f
            view.pivotY = view.height.toFloat()
        }
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .translationY(0f)
            .setDuration(SHOW_DURATION_MS)
            .setInterpolator(interpolator)
            .setListener(
                object : AnimatorListenerAdapter() {
                    private var canceled = false

                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        view.animate().setListener(null)
                        if (!canceled) {
                            resetTransform(view)
                            onEnd?.invoke()
                        }
                    }
                },
            )
            .start()
    }

    /** 立即取消正在进行的收放动画并归位全部视觉变换与中心锚点。 */
    @JvmStatic
    public fun reset(view: View) {
        view.animate().setListener(null).cancel()
        (view as? WitLiquidGlassView)?.cancelActiveInteractions()
        resetTransform(view)
        if (view.visibility == View.INVISIBLE) {
            view.visibility = View.VISIBLE
        }
    }

    private fun resetTransform(view: View) {
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 1f
        view.translationY = 0f
        if (view.width > 0 && view.height > 0) {
            view.pivotX = view.width * 0.5f
            view.pivotY = view.height * 0.5f
        }
    }
}
