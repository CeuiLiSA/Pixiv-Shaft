package ceui.pixiv.witstudio.motion

import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Shared spring-physics presets and deterministic motion curves for V3 / MD3-Expressive native
 * transitions across the app.
 *
 * All sub-curves intentionally use `smoothstep` or linear `segmentProgress` over spring progress
 * rather than stacking `easeOutCubic` onto an already-decelerating `SpringAnimation`, preventing
 * harsh front-loaded slams followed by stagnant tails.
 */
public object WitMotionCurves {
    public const val SPRING_SCALE: Float = 1000f
    public const val SPRING_MIN_VISIBLE_CHANGE: Float = 3.5f

    /** Crisp enter spring (~280ms settle, minimal cushion). */
    public const val ENTER_STIFFNESS: Float = 440f
    public const val ENTER_DAMPING: Float = 0.90f

    /** Velvety exit / return spring (~320ms settle, zero snap). */
    public const val EXIT_STIFFNESS: Float = 380f
    public const val EXIT_DAMPING: Float = 0.92f

    /** First-screen feed / scope-switch staggered reveal (~270ms settle, snappy yet smooth). */
    public const val REVEAL_STIFFNESS: Float = 430f
    public const val REVEAL_DAMPING: Float = 0.92f

    /** Bottom sheet content settle & drag handle cushion. */
    public const val SHEET_STIFFNESS: Float = 400f
    public const val SHEET_DAMPING: Float = 0.92f

    /** Modal dialog card spring entrance (~240ms settle, lively yet disciplined). */
    public const val DIALOG_STIFFNESS: Float = 480f
    public const val DIALOG_DAMPING: Float = 0.86f

    /** Segmented / filter pill gliding indicator spring. */
    public const val PILL_STIFFNESS: Float = 520f
    public const val PILL_DAMPING: Float = 0.88f

    public fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    public fun segmentProgress(p: Float, start: Float, end: Float): Float {
        if (end <= start) return if (p >= end) 1f else 0f
        return ((p.coerceIn(0f, 1f) - start) / (end - start)).coerceIn(0f, 1f)
    }

    public fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    public fun easeOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val inv = 1f - c
        return 1f - inv * inv * inv
    }

    public fun easeInOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return if (c < 0.5f) {
            4f * c * c * c
        } else {
            val f = -2f * c + 2f
            1f - (f * f * f) * 0.5f
        }
    }

    /**
     * Rubber-banded predictive back mapping (`backProgress: 0..1` -> live progress `1.0..minProgress`).
     */
    public fun predictiveBackScrubProgress(
        backProgress: Float,
        minProgress: Float = 0.44f,
    ): Float {
        val span = (1f - minProgress).coerceIn(0f, 1f)
        val eased = easeOutCubic(backProgress.coerceIn(0f, 1f))
        return (1f - eased * span).coerceIn(minProgress, 1f)
    }

    /**
     * Staggered opacity (`0 -> 1`) for item [slot] as normalized reveal progress [u] advances
     * `0 -> 1`.
     */
    public fun staggerAlpha(
        u: Float,
        slot: Int,
        maxSlots: Int = 7,
        baseStart: Float = 0.0f,
        step: Float = 0.055f,
        window: Float = 0.56f,
    ): Float {
        val s = slot.coerceIn(0, maxSlots.coerceAtLeast(0))
        val start = (baseStart + s * step).coerceAtMost(0.82f)
        val end = (start + window).coerceAtMost(0.98f)
        return smoothstep(segmentProgress(u, start, end))
    }

    /**
     * Staggered displacement multiplier (`1f` = fully offset at `u = 0`, `0f` = settled at `u = 1`).
     * Uses linear mapping over the spring's own physical deceleration so cards land without a hitch.
     */
    public fun staggerOffsetFactor(
        u: Float,
        slot: Int,
        maxSlots: Int = 7,
        baseStart: Float = 0.0f,
        step: Float = 0.042f,
    ): Float {
        val s = slot.coerceIn(0, maxSlots.coerceAtLeast(0))
        val start = (baseStart + s * step).coerceAtMost(0.65f)
        val end = (0.94f + s * 0.008f).coerceAtMost(1f)
        return 1f - segmentProgress(u, start, end)
    }

    public fun magnifierPulseScale(p: Float, baseScale: Float): Float {
        val c = p.coerceIn(0f, 1f)
        val linear = lerp(baseScale, 1f, easeOutCubic(c))
        val pulse = sin(PI * c.toDouble()).toFloat() * 0.085f
        return linear + pulse
    }

    public fun sheenProgress(p: Float, entering: Boolean): Float {
        if (!entering) return -1f
        val c = p.coerceIn(0f, 1f)
        if (c <= 0.14f || c >= 0.95f) return -1f
        return ((c - 0.14f) / (0.95f - 0.14f)).coerceIn(0f, 1f)
    }

    public fun sheenEnvelopeAlpha(sheenT: Float, isDark: Boolean): Float {
        if (sheenT <= 0f || sheenT >= 1f) return 0f
        val maxAlpha = if (isDark) 0.16f else 0.22f
        return sin(PI * sheenT.toDouble()).toFloat() * maxAlpha
    }

    public fun focusAuraAlpha(p: Float, entering: Boolean, isDark: Boolean): Float {
        if (!entering) return 0f
        val seg = segmentProgress(p, 0.18f, 1.0f)
        if (seg <= 0f || seg >= 1f) return 0f
        val peak = if (isDark) 0.24f else 0.16f
        return sin(PI * seg.toDouble()).toFloat() * peak
    }

    public fun strokeBreathFactor(p: Float): Float {
        val c = p.coerceIn(0f, 1f)
        return 1f + 0.55f * sin(PI * c.toDouble()).toFloat()
    }

    /**
     * Interpolates stadium capsule bounds while keeping width >= height so semicircular end-caps
     * never deform even under spring overshoot or narrow circle-to-pill morphs.
     */
    public fun interpolatePillRect(browse: RectF, search: RectF, progress: Float, out: RectF) {
        val top = lerp(browse.top, search.top, progress)
        val bottom = lerp(browse.bottom, search.bottom, progress)
        val minH = max(1f, bottom - top)
        var left = lerp(browse.left, search.left, progress)
        var right = lerp(browse.right, search.right, progress)
        if (right - left < minH) {
            val mid = (left + right) * 0.5f
            left = mid - minH * 0.5f
            right = mid + minH * 0.5f
        }
        out.set(left, top, right, bottom)
    }
}
