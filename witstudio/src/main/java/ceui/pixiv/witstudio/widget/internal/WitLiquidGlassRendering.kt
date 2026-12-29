package ceui.pixiv.witstudio.widget.internal

import android.util.Log
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Counts padded pixels before a view enters HWUI's offscreen filter pipeline.
 * The budget is per host and applies to shader and blur surfaces alike.
 */
internal object WitLiquidGlassBudget {
    internal const val HOST_PIXELS = 3_200_000L
    private const val MAX_PATCH_PIXELS = 1_000_000L
    internal const val MAX_PANEL_PATCH_PIXELS = 1_600_000L
    private const val MAX_PATCH_EDGE = 2_048
    private const val MIN_PANEL_SCALE = 0.55f

    internal data class PatchPlan(val pixels: Long, val scale: Float)

    internal val EMPTY_PLAN: PatchPlan = PatchPlan(0L, 1f)
    private const val DEFAULT_INSET_DP = 30f

    internal fun inset(density: Float): Int = ceil(DEFAULT_INSET_DP * density).toInt()

    /**
     * Exact offscreen patch inset (px) required by the ULTRA AGSL refraction lens.
     *
     * For non-panel controls (`!largeSurface && !morphActive`), Gaussian scatter is zero and all
     * meniscus refraction, dome magnification, and Cauchy dispersion vectors point strictly inward.
     * A sample can exit `[0, width] × [0, height]` only if its inward travel exceeds the control's
     * short span and overshoots the opposite edge. Trimming the dead outer padding ring cuts
     * offscreen FBO rasterization and fragment shader pixels by 55-71% with bit-identical output.
     */
    internal fun refractionInset(
        width: Int,
        height: Int,
        density: Float,
        largeSurface: Boolean,
        morphActive: Boolean = false,
        allowStretch: Boolean = false,
        clear: Boolean = true,
    ): Int {
        if (largeSurface || morphActive || width <= 0 || height <= 0 || density <= 0f) {
            return inset(density)
        }
        val d = density.coerceAtLeast(0.5f)
        val wDp = width / d
        val hDp = height / d
        val shortSideDp = minOf(wDp, hDp).coerceAtLeast(1f)
        val longSideDp = maxOf(wDp, hDp).coerceAtLeast(shortSideDp)
        val aspect = longSideDp / shortSideDp
        val t = ((aspect - 1.05f) / (1.85f - 1.05f)).coerceIn(0f, 1f)
        val circleBias = 1f - t * t * (3f - 2f * t)
        val bevelFrac = 0.255f + (0.335f - 0.255f) * circleBias
        val bevelDp = (shortSideDp * bevelFrac).coerceIn(4f, 22f)
        val refractRatio = if (clear) 2.62f else 2.38f
        val refractionDp = bevelDp * refractRatio
        val maxDispStrength = (if (clear) 0.125f else 0.095f) * (1f + 0.48f + 0.28f)
        val maxPressMult = if (allowStretch) 1.28f else 1f
        val domeZoom = 0.048f * circleBias + if (allowStretch) 0.042f else 0f
        val domeBendDp = (shortSideDp * 0.5f) * domeZoom
        val touchPullDp = if (allowStretch) shortSideDp * 0.032f else 0f
        val maxInwardReachDp = (refractionDp * maxPressMult + domeBendDp + touchPullDp) * (1f + maxDispStrength)
        val overshootDp = (maxInwardReachDp - shortSideDp).coerceAtLeast(0f)
        val edgeMarginDp = if (allowStretch) 4.5f else 2f
        val insetDp = (edgeMarginDp + overshootDp).coerceIn(2f, DEFAULT_INSET_DP)
        return ceil(insetDp * d).toInt().coerceAtLeast(2)
    }

    internal fun patchPixels(
        width: Int,
        height: Int,
        density: Float,
        canvasEdge: Int,
        insetPx: Int = inset(density),
    ): Long {
        if (width <= 0 || height <= 0 || canvasEdge <= 0) return 0
        val padding = 2L * insetPx.coerceAtLeast(0)
        val paddedWidth = width.toLong() + padding
        val paddedHeight = height.toLong() + padding
        val edge = minOf(MAX_PATCH_EDGE, canvasEdge)
        if (paddedWidth > edge || paddedHeight > edge) return 0
        return (paddedWidth * paddedHeight).takeIf { it <= MAX_PATCH_PIXELS } ?: 0
    }

    /**
     * Plans the offscreen patch for either a standard control or a transient floating panel (such as
     * a Liquid Glass menu). Panels have a wider pixel allowance and gracefully downscale on high-DPI
     * displays so live refraction stays active without exceeding [MAX_PANEL_PATCH_PIXELS] or [MAX_PATCH_EDGE].
     */
    internal fun planPatch(
        width: Int,
        height: Int,
        density: Float,
        canvasEdge: Int,
        largeSurface: Boolean,
        insetPx: Int = inset(density),
    ): PatchPlan {
        if (width <= 0 || height <= 0 || canvasEdge <= 0) return EMPTY_PLAN
        val maxBudget = if (largeSurface) MAX_PANEL_PATCH_PIXELS else MAX_PATCH_PIXELS
        if (!largeSurface) {
            val nativePixels = patchPixels(width, height, density, canvasEdge, insetPx)
            if (nativePixels > 0) return PatchPlan(nativePixels, 1f)
        }

        val edge = minOf(MAX_PATCH_EDGE, canvasEdge)
        val rawPadding = 2L * insetPx.coerceAtLeast(0)
        val rawW = width.toLong() + rawPadding
        val rawH = height.toLong() + rawPadding
        // Guard against unreasonably huge inputs (e.g., Int.MAX_VALUE) before multiplying.
        val maxRawEdge = (edge / MIN_PANEL_SCALE).toLong()
        if (rawW > maxRawEdge || rawH > maxRawEdge) return EMPTY_PLAN

        var scale = 1f
        if (rawW > edge) scale = minOf(scale, edge.toFloat() / rawW.toFloat())
        if (rawH > edge) scale = minOf(scale, edge.toFloat() / rawH.toFloat())
        val rawPixels = rawW * rawH
        if (rawPixels > maxBudget) {
            scale = minOf(scale, sqrt(maxBudget.toDouble() / rawPixels.toDouble()).toFloat())
        }
        if (scale < MIN_PANEL_SCALE) return EMPTY_PLAN

        repeat(3) {
            val scaledPadding = 2L * if (largeSurface) {
                inset(density * scale)
            } else {
                ceil(insetPx * scale).toInt().coerceAtLeast(2)
            }
            val sw = ceil(width * scale).toLong().coerceAtLeast(1L) + scaledPadding
            val sh = ceil(height * scale).toLong().coerceAtLeast(1L) + scaledPadding
            val pixels = sw * sh
            if (sw <= edge && sh <= edge && pixels <= maxBudget) {
                return PatchPlan(pixels, scale)
            }
            scale *= 0.96f
            if (scale < MIN_PANEL_SCALE) return EMPTY_PLAN
        }
        return EMPTY_PLAN
    }
}

/** A failing graphics backend is skipped for the rest of the process. Used on the UI thread. */
internal enum class WitLiquidGlassBackend {
    BACKDROP,
    REFRACTION;

    internal var available: Boolean = true
        private set

    internal inline fun <T> attempt(block: () -> T): T? {
        if (!available || !BACKDROP.available) return null
        try {
            return block()
        } catch (failure: RuntimeException) {
            disable(failure)
        } catch (failure: LinkageError) {
            disable(failure)
        } catch (failure: OutOfMemoryError) {
            disable(failure)
        }
        return null
    }

    private fun disable(failure: Throwable) {
        // Blur uses another offscreen layer too. After allocation failure, use the direct canvas.
        if (failure is OutOfMemoryError) {
            BACKDROP.available = false
            Log.w("WitLiquidGlass", "Backdrop disabled after an allocation failure")
        } else {
            available = false
            Log.w("WitLiquidGlass", "${name} disabled after a rendering failure", failure)
        }
    }
}
