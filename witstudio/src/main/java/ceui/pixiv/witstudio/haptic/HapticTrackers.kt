package ceui.pixiv.witstudio.haptic

import kotlin.math.abs
import kotlin.math.ln

/**
 * 带滞回（hysteresis）的阈值跨越状态机：用于下拉刷新、大图下拉退出、侧栏过半、液态玻璃边缘墙压等
 * 「越槛落锁 / 退回解扣」连续手势。
 *
 * 在 `[deactivateThreshold, activateThreshold)` 滞回带内抖动不会触发任何事件，避免手指悬停在临界线
 * 附近时反复连环震动。
 */
public class ThresholdHapticState(
    private val activateThreshold: Float,
    private val deactivateThreshold: Float = activateThreshold * DEFAULT_HYSTERESIS_RATIO,
) {

    public enum class Transition {
        NONE,
        ACTIVATED,
        DEACTIVATED,
    }

    init {
        require(activateThreshold > 0f) { "activateThreshold must be > 0, was $activateThreshold" }
        require(deactivateThreshold >= 0f && deactivateThreshold <= activateThreshold) {
            "deactivateThreshold ($deactivateThreshold) must be in [0, activateThreshold ($activateThreshold)]"
        }
    }

    public var isActivated: Boolean = false
        private set

    /** 喂入当前连续进度值，返回本次是否发生了「越槛」或「退回」跳变。 */
    public fun update(value: Float): Transition {
        if (!isActivated && value >= activateThreshold) {
            isActivated = true
            return Transition.ACTIVATED
        }
        if (isActivated && value <= deactivateThreshold) {
            isActivated = false
            return Transition.DEACTIVATED
        }
        return Transition.NONE
    }

    /** 手势结束或取消时复位状态，不产生退回事件。 */
    public fun reset() {
        isActivated = false
    }

    public companion object {
        public const val DEFAULT_HYSTERESIS_RATIO: Float = 0.84f
    }
}

/**
 * 高频微刻度节流闸门：高速拖动滑块或时间轴时限制相邻两次微触感的最小时间间隔，
 * 避免线性马达在快速扫过几十格时糊成持续蜂鸣；关键锚点（端点 / 0 点）可通过
 * [bypassThrottle] 立即穿透并刷新节流计时。
 */
public class RateLimitedTickGate(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
) {
    private var lastTickUptimeMs: Long = Long.MIN_VALUE

    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be >= 0, was $minIntervalMs" }
    }

    public fun tryAcquire(nowMs: Long, bypassThrottle: Boolean = false): Boolean {
        if (bypassThrottle || lastTickUptimeMs == Long.MIN_VALUE || nowMs - lastTickUptimeMs >= minIntervalMs) {
            lastTickUptimeMs = nowMs
            return true
        }
        return false
    }

    public fun reset() {
        lastTickUptimeMs = Long.MIN_VALUE
    }

    public companion object {
        public const val DEFAULT_MIN_INTERVAL_MS: Long = 30L
    }
}

/**
 * 离散刻度滑块（SeekBar / 色相锚点 / 逐帧时间轴）的统一触感状态机：
 * - 同一格内移动不重复触发；
 * - 首次到达 [minIndex] 或 [maxIndex] 两端时穿透节流发 [StepSignal.BOUNDARY]，停在端点不重复震；
 * - 中间格切换经 [RateLimitedTickGate] 节流后发 [StepSignal.TICK]。
 */
public class DiscreteStepHapticTracker(
    minIntervalMs: Long = RateLimitedTickGate.DEFAULT_MIN_INTERVAL_MS,
) {

    public enum class StepSignal {
        NONE,
        TICK,
        BOUNDARY,
    }

    private val gate = RateLimitedTickGate(minIntervalMs)
    private var lastIndex: Int = UNSET

    public fun reset(initialIndex: Int = UNSET) {
        lastIndex = initialIndex
        gate.reset()
    }

    public fun onStep(
        index: Int,
        minIndex: Int,
        maxIndex: Int,
        nowMs: Long,
    ): StepSignal {
        if (minIndex > maxIndex) return StepSignal.NONE
        val clamped = index.coerceIn(minIndex, maxIndex)
        if (lastIndex == UNSET) {
            lastIndex = clamped
            return StepSignal.NONE
        }
        if (clamped == lastIndex) return StepSignal.NONE
        lastIndex = clamped
        val atBoundary = minIndex != maxIndex && (clamped == minIndex || clamped == maxIndex)
        return if (atBoundary) {
            gate.tryAcquire(nowMs, bypassThrottle = true)
            StepSignal.BOUNDARY
        } else if (gate.tryAcquire(nowMs, bypassThrottle = false)) {
            StepSignal.TICK
        } else {
            StepSignal.NONE
        }
    }

    public companion object {
        public const val UNSET: Int = Int.MIN_VALUE

        /**
         * 将宽范围连续滑块（如 `0..1000` 的小说滚动条）量化为最多 [maxInteriorBuckets] 档均匀刻度，
         * 同时保证首端 [minValue] 严格映射到 `0`、末端 [maxValue] 严格映射到顶档，
         * 既不让宽范围滑块每挪 1px 就抖动，又保证小范围滑块（如 `0..20`）逐格有感。
         */
        @JvmStatic
        public fun quantize(
            value: Int,
            minValue: Int,
            maxValue: Int,
            maxBuckets: Int = 40,
        ): Triple<Int, Int, Int> {
            if (maxValue <= minValue) return Triple(0, 0, 0)
            val span = maxValue - minValue
            val clamped = value.coerceIn(minValue, maxValue)
            if (span <= maxBuckets) {
                return Triple(clamped - minValue, 0, span)
            }
            val normalized = when (clamped) {
                minValue -> 0
                maxValue -> maxBuckets
                else -> {
                    val ratio = (clamped - minValue).toFloat() / span.toFloat()
                    (ratio * maxBuckets).toInt().coerceIn(1, maxBuckets - 1)
                }
            }
            return Triple(normalized, 0, maxBuckets)
        }
    }
}

/**
 * 将滚动/撞边速度非线性映射为轻盈弹性触感强度 `[MIN_INTENSITY, MAX_INTENSITY]`：
 * 慢速轻碰如指尖触纸边（`0.16f`），高速甩动撞停触发清脆微弹且严格封顶在 `0.44f` 绝不死沉。
 */
public object VelocityImpactCurve {

    public const val MIN_INTENSITY: Float = 0.16f
    public const val MAX_INTENSITY: Float = 0.44f

    /** 由单帧滚动位移（dp）计算弹性轻碰强度。 */
    @JvmStatic
    public fun intensityFromStepDp(stepDp: Float): Float {
        val d = abs(stepDp)
        if (d <= 1.5f) return MIN_INTENSITY
        // 对数压缩：2dp 约 0.18，12dp 约 0.30，35dp 约 0.38（进入弹性微回弹），>= 90dp 封顶 0.44
        val normalized = (ln((d / 1.5f).toDouble()) / ln(60.0)).toFloat().coerceIn(0f, 1f)
        return MIN_INTENSITY + (MAX_INTENSITY - MIN_INTENSITY) * normalized
    }

    /** 由瞬时速度（dp/s）计算弹性轻碰强度。 */
    @JvmStatic
    public fun intensityFromDpPerSec(velocityDpPerSec: Float): Float {
        val v = abs(velocityDpPerSec)
        if (v <= 120f) return MIN_INTENSITY
        val normalized = (ln((v / 120f).toDouble()) / ln(24.0)).toFloat().coerceIn(0f, 1f)
        return MIN_INTENSITY + (MAX_INTENSITY - MIN_INTENSITY) * normalized
    }
}
