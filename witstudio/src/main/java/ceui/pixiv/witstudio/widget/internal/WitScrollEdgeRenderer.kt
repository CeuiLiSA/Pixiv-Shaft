package ceui.pixiv.witstudio.widget.internal

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Hardware-accelerated live progressive blur renderer for
 * [ceui.pixiv.witstudio.widget.WitScrollEdgeBlurView].
 *
 * - **API 31+ (`STANDARD`)**: [WitScrollEdgeStandardRenderer] renders a single downscaled HWUI
 *   Gaussian blur RenderNode feathered through an eased multi-stop `DST_IN` alpha mask and topped
 *   by the matching soft veil gradient.
 * - **API 33+ (`ULTRA`)**: [WitScrollEdgeUltraRenderer] renders a true 4-level geometric hardware
 *   Gaussian pyramid (`2.0 / 4.8 / 10.0 / 18.0 dp`) composited via AGSL [RuntimeShader] with exact
 *   piecewise trilinear pyramid weights (zero sharp-over-blur ghosting), iOS 26 vibrancy
 *   preservation, luminance-adaptive veil, and Interleaved Gradient Noise dithering to eliminate
 *   8-bit OLED banding.
 */
@RequiresApi(31)
internal abstract class WitScrollEdgeRenderer {
    internal abstract val backend: WitLiquidGlassBackend
    internal abstract val hasBackdrop: Boolean

    internal abstract fun updateBackdrop(
        view: View,
        backdrop: WitLiquidGlassBackdrop,
        parentScrollX: Int,
        parentScrollY: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
        isTopEdge: Boolean,
        allowInnerCrop: Boolean = true,
    ): Boolean

    internal abstract fun updateOptics(
        width: Int,
        height: Int,
        anchorHeightPx: Float,
        featherHeightPx: Float,
        density: Float,
        isDark: Boolean,
        isTopEdge: Boolean,
        @ColorInt scrimColor: Int,
        scrimStrength: Float,
        hairlineAlpha: Float = 1f,
    )

    internal abstract fun draw(canvas: Canvas, width: Int, height: Int)

    internal abstract fun clearBackdrop(): Boolean
}

/**
 * Single-pass HWUI blur (`STANDARD` quality and API 31-32 devices):
 * - On API 33+ ([useRuntimeMask] = true), chains a lightweight 1-tap AGSL mask+veil shader
 *   directly onto the downscaled `0.45x` blur RenderNode, eliminating the full-resolution
 *   `canvas.saveLayer` offscreen copy and second draw pass with identical composited output.
 * - On API 31-32 (or when runtime shaders are unavailable), falls back to `DST_IN` alpha mask +
 *   veil gradient.
 */
@RequiresApi(31)
internal class WitScrollEdgeStandardRenderer(
    internal val useRuntimeMask: Boolean = false,
) : WitScrollEdgeRenderer() {
    override val backend: WitLiquidGlassBackend =
        if (useRuntimeMask) WitLiquidGlassBackend.REFRACTION else WitLiquidGlassBackend.BACKDROP

    @RequiresApi(33)
    private class StandardRuntimeMaskShader {
        val shader = RuntimeShader(STANDARD_SHADER_SOURCE)
        var lastTotalH = -1f
        var lastSpanH = -1f
        var lastTopPadPx = -1
        var lastScale = -1f
        var lastIsTop: Boolean? = null
        var lastPeakVeil = -1f
        var lastScrim = 0
        var lastBlur: RenderEffect? = null

        fun applyIfNeeded(
            node: RenderNode,
            blurEffect: RenderEffect,
            totalH: Float,
            spanH: Float,
            topPadPx: Int,
            scale: Float,
            isTopEdge: Boolean,
            peakVeilAlpha: Float,
            @ColorInt opaqueScrim: Int,
        ) {
            if (lastTotalH == totalH &&
                lastSpanH == spanH &&
                lastTopPadPx == topPadPx &&
                lastScale == scale &&
                lastIsTop == isTopEdge &&
                lastPeakVeil == peakVeilAlpha &&
                lastScrim == opaqueScrim &&
                lastBlur === blurEffect
            ) {
                return
            }
            shader.setFloatUniform("metrics", totalH, spanH, topPadPx.toFloat(), if (isTopEdge) 1f else 0f)
            shader.setFloatUniform("params", scale, peakVeilAlpha, 0f, 0f)
            shader.setColorUniform("scrimColor", opaqueScrim)
            val maskEffect = RenderEffect.createRuntimeShaderEffect(shader, "backdrop")
            node.setRenderEffect(RenderEffect.createChainEffect(maskEffect, blurEffect))
            lastTotalH = totalH
            lastSpanH = spanH
            lastTopPadPx = topPadPx
            lastScale = scale
            lastIsTop = isTopEdge
            lastPeakVeil = peakVeilAlpha
            lastScrim = opaqueScrim
            lastBlur = blurEffect
        }

        fun reset() {
            lastTotalH = -1f
            lastSpanH = -1f
            lastTopPadPx = -1
            lastScale = -1f
            lastIsTop = null
            lastPeakVeil = -1f
            lastScrim = 0
            lastBlur = null
        }
    }

    private val node = RenderNode("WitScrollEdgeStd")
    private val runtimeMask: StandardRuntimeMaskShader? =
        if (useRuntimeMask && Build.VERSION.SDK_INT >= 33) StandardRuntimeMaskShader() else null
    private val localToBackdrop = Matrix()
    private val backdropToLocal = Matrix()
    private val previousTransform = Matrix()
    private var previousBackdrop: WitLiquidGlassBackdrop? = null
    private var blurEffect: RenderEffect? = null
    private var renderScale = 1f
    private var topPadPx = 0
    private var blurRadiusPx = -1f
    private var allocatedW = 0
    private var allocatedH = 0

    // Cached plan key avoiding per-frame allocations at 120Hz.
    private var cachedPlanW = -1
    private var cachedPlanH = -1
    private var cachedPlanDensity = -1f
    private var cachedPlanCanvasEdge = -1
    private var cachedPlanMaxBlurDp = -1f
    private var cachedSpec: WitScrollEdgeCurve.PyramidLevelPlan? = null

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val veilPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var maskShader: LinearGradient? = null
    private var veilShader: LinearGradient? = null
    private var activeSpanH = 0f
    private var activeIsTop = true

    override val hasBackdrop: Boolean
        get() = previousBackdrop != null && node.hasDisplayList()

    private fun resolveSpec(
        w: Int,
        h: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
    ): WitScrollEdgeCurve.PyramidLevelPlan? {
        if (cachedPlanW == w &&
            cachedPlanH == h &&
            cachedPlanDensity == density &&
            cachedPlanCanvasEdge == canvasEdge &&
            cachedPlanMaxBlurDp == maxBlurDp
        ) {
            return cachedSpec
        }
        val spec = WitScrollEdgeCurve.planPyramid(w, h, density, canvasEdge, ultra = false, maxBlurDp = maxBlurDp)
            .levels.firstOrNull()
        cachedPlanW = w
        cachedPlanH = h
        cachedPlanDensity = density
        cachedPlanCanvasEdge = canvasEdge
        cachedPlanMaxBlurDp = maxBlurDp
        cachedSpec = spec
        return spec
    }

    override fun updateBackdrop(
        view: View,
        backdrop: WitLiquidGlassBackdrop,
        parentScrollX: Int,
        parentScrollY: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
        isTopEdge: Boolean,
        allowInnerCrop: Boolean,
    ): Boolean {
        val w = view.width
        val h = view.height
        val spec = resolveSpec(w, h, density, canvasEdge, maxBlurDp)
        if (spec == null) {
            clearBackdrop()
            return false
        }

        localToBackdrop.setTranslate((view.left - parentScrollX).toFloat(), (view.top - parentScrollY).toFloat())
        localToBackdrop.preConcat(view.matrix)
        if (!localToBackdrop.invert(backdropToLocal)) {
            clearBackdrop()
            return false
        }

        val hostH = backdrop.node.height
        val viewTopInHost = (view.top - parentScrollY).coerceAtLeast(0)
        val viewBottomInHost = (view.bottom - parentScrollY).coerceAtLeast(0)
        val clampedTopPad = minOf(spec.padPx, viewTopInHost).coerceAtLeast(0)
        val clampedBottomPad = minOf(spec.padPx, (hostH - viewBottomInHost).coerceAtLeast(0)).coerceAtLeast(0)

        val scale = spec.scale
        val sw = ceil(w * scale).toInt().coerceAtLeast(1)
        val sh = ceil((h + clampedTopPad + clampedBottomPad) * scale).toInt().coerceAtLeast(1)
        val resized = allocatedW != sw || allocatedH != sh
        val padChanged = topPadPx != clampedTopPad
        val scaleChanged = renderScale != scale
        val missingList = !node.hasDisplayList()
        val backdropChanged = previousBackdrop !== backdrop

        val targetBlurPx = (spec.sigmaDp * density * scale).coerceAtLeast(0.5f)
        var blurChanged = false
        if (blurEffect == null || blurRadiusPx != targetBlurPx) {
            val effect = RenderEffect.createBlurEffect(targetBlurPx, targetBlurPx, Shader.TileMode.CLAMP)
            blurEffect = effect
            blurRadiusPx = targetBlurPx
            blurChanged = true
            if (runtimeMask == null) {
                node.setRenderEffect(effect)
            }
        }

        if (!resized && !padChanged && !scaleChanged && !missingList && !backdropChanged && !blurChanged &&
            previousTransform == backdropToLocal
        ) {
            return false
        }

        if (resized) {
            allocatedW = sw
            allocatedH = sh
            node.setPosition(0, 0, sw, sh)
        }
        topPadPx = clampedTopPad
        renderScale = scale

        val recording = node.beginRecording()
        try {
            if (clampedTopPad > 0) {
                recording.translate(0f, clampedTopPad * scale)
            }
            if (scale != 1f) {
                recording.scale(scale, scale)
            }
            recording.concat(backdropToLocal)
            recording.drawRenderNode(backdrop.node)
        } finally {
            node.endRecording()
        }

        previousBackdrop = backdrop
        previousTransform.set(backdropToLocal)
        return resized || padChanged || scaleChanged || missingList || backdropChanged || blurChanged
    }

    override fun updateOptics(
        width: Int,
        height: Int,
        anchorHeightPx: Float,
        featherHeightPx: Float,
        density: Float,
        isDark: Boolean,
        isTopEdge: Boolean,
        @ColorInt scrimColor: Int,
        scrimStrength: Float,
        hairlineAlpha: Float,
    ) {
        if (width <= 0 || height <= 0) {
            maskShader = null
            veilShader = null
            activeSpanH = 0f
            return
        }
        val spanH = (anchorHeightPx + featherHeightPx).coerceIn(1f, height.toFloat())
        activeSpanH = spanH
        activeIsTop = isTopEdge
        val opaqueScrim = scrimColor or Color.BLACK

        val shaderMask = runtimeMask
        val blur = blurEffect
        if (shaderMask != null && blur != null && Build.VERSION.SDK_INT >= 33) {
            val peakVeil = (
                if (isDark) WitScrollEdgeCurve.LIVE_VEIL_MAX_ALPHA_DARK else WitScrollEdgeCurve.LIVE_VEIL_MAX_ALPHA_LIGHT
                ) * scrimStrength.coerceIn(0f, 1f)
            shaderMask.applyIfNeeded(
                node = node,
                blurEffect = blur,
                totalH = height.toFloat().coerceAtLeast(1f),
                spanH = spanH,
                topPadPx = topPadPx,
                scale = renderScale,
                isTopEdge = isTopEdge,
                peakVeilAlpha = peakVeil.coerceIn(0f, 0.96f),
                opaqueScrim = opaqueScrim,
            )
            return
        }

        val y0 = if (isTopEdge) 0f else height.toFloat()
        val y1 = if (isTopEdge) spanH else height.toFloat() - spanH

        val (maskPos, maskAlphas) = WitScrollEdgeCurve.buildStandardBlurMaskStops(anchorHeightPx, featherHeightPx)
        val maskColors = IntArray(maskAlphas.size) { i -> Color.argb(maskAlphas[i], 255, 255, 255) }
        maskShader = LinearGradient(0f, y0, 0f, y1, maskColors, maskPos, Shader.TileMode.CLAMP)

        val (veilPos, veilAlphas) = WitScrollEdgeCurve.buildStandardVeilStops(
            anchorH = anchorHeightPx,
            featherH = featherHeightPx,
            isDark = isDark,
            scrimStrength = scrimStrength,
        )
        val veilColors = IntArray(veilAlphas.size) { i ->
            ColorUtils.setAlphaComponent(opaqueScrim, veilAlphas[i])
        }
        veilShader = LinearGradient(0f, y0, 0f, y1, veilColors, veilPos, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !hasBackdrop) return
        val wF = width.toFloat()
        val hF = height.toFloat()
        val spanH = activeSpanH.coerceIn(0f, hF)
        if (spanH <= 0.5f) return
        val drawTop = if (activeIsTop) 0f else hF - spanH
        val drawBottom = if (activeIsTop) spanH else hF

        if (runtimeMask != null) {
            canvas.withClip(0f, drawTop, wF, drawBottom) {
                val inv = 1f / renderScale
                withTranslation(0f, -topPadPx.toFloat()) {
                    withScale(inv, inv) {
                        drawRenderNode(node)
                    }
                }
            }
            return
        }

        val mask = maskShader ?: return
        val layer = canvas.saveLayer(0f, drawTop, wF, drawBottom, null)
        try {
            canvas.withClip(0f, drawTop, wF, drawBottom) {
                val inv = 1f / renderScale
                withTranslation(0f, -topPadPx.toFloat()) {
                    withScale(inv, inv) {
                        drawRenderNode(node)
                    }
                }
            }
            maskPaint.shader = mask
            canvas.drawRect(0f, drawTop, wF, drawBottom, maskPaint)
            maskPaint.shader = null
        } finally {
            canvas.restoreToCount(layer)
        }

        val veil = veilShader
        if (veil != null) {
            veilPaint.shader = veil
            canvas.drawRect(0f, drawTop, wF, drawBottom, veilPaint)
            veilPaint.shader = null
        }
    }

    override fun clearBackdrop(): Boolean {
        val had = previousBackdrop != null
        previousBackdrop = null
        allocatedW = 0
        allocatedH = 0
        blurRadiusPx = -1f
        blurEffect = null
        if (Build.VERSION.SDK_INT >= 33) {
            runtimeMask?.reset()
        }
        node.setRenderEffect(null)
        node.discardDisplayList()
        return had
    }

    private companion object {
        private const val STANDARD_SHADER_SOURCE = """
            uniform shader backdrop;
            uniform float4 metrics; // totalH, spanH, topPadPx, isTopEdge (1=top, 0=bottom)
            uniform float4 params;  // renderScale, peakVeilAlpha, 0, 0
            layout(color) uniform half4 scrimColor;

            float ignNoise(float2 pos) {
                return fract(52.9829189 * fract(dot(pos, float2(0.06711056, 0.00583715))));
            }

            half4 main(float2 coord) {
                float scale = max(params.x, 0.01);
                float y = coord.y / scale - metrics.z;
                float totalH = metrics.x;
                if (y < 0.0 || y >= totalH) {
                    return half4(0.0);
                }

                float distFromEdge = mix(totalH - y, y, metrics.w);
                float spanH = max(metrics.y, 1.0);
                if (distFromEdge >= spanH) {
                    return half4(0.0);
                }

                float u = clamp((spanH - distFromEdge) / spanH, 0.0, 1.0);
                float maskA = u > 0.0 ? pow(u, 1.60) : 0.0;
                float veilA = (u > 0.0 ? pow(u, 1.70) : 0.0) * params.y;
                float outA = clamp(veilA + maskA * (1.0 - veilA), 0.0, 1.0);
                if (outA <= 0.001) {
                    return half4(0.0);
                }

                half4 px = backdrop.eval(coord);
                float3 ground = float3(scrimColor.rgb);
                float3 scene = float3(px.rgb) + ground * (1.0 - float(px.a));
                float3 premul = ground * veilA + scene * (maskA * (1.0 - veilA));

                float dither = (ignNoise(coord) - 0.5) / 255.0;
                premul = clamp(premul + dither * outA, float3(0.0), float3(outA));
                return half4(half3(premul), half(outA));
            }
        """
    }
}

/**
 * True 4-level hardware Gaussian pyramid + AGSL per-pixel continuous variable-radius progressive
 * blur renderer (API 33+ `ULTRA` quality).
 *
 * Calibrated directly against iOS 26 `UIScrollEdgeEffect.Style.soft`:
 * - Zero sharp-over-blur double-vision (each pyramid level reaches alpha=1.0 before the next begins).
 * - Zero seam at bottom feather edge (C² smootherstep zero-derivative landing).
 * - Subtle vibrancy preservation & luminance-adaptive surface veil (protects status bar & floating
 *   header contrast over both pure-white and pure-black illustrations while keeping rich colors glowing).
 * - Interleaved Gradient Noise micro-dithering to eliminate OLED 8-bit gradient banding.
 */
@RequiresApi(33)
internal class WitScrollEdgeUltraRenderer : WitScrollEdgeRenderer() {
    override val backend: WitLiquidGlassBackend = WitLiquidGlassBackend.REFRACTION

    private class PyramidLevel(val index: Int) {
        val node = RenderNode("WitScrollEdgeL$index")
        val shader = RuntimeShader(SHADER_SOURCE)
        var blurEffect: RenderEffect? = null
        var blurRadiusPx = -1f
        var scale = 1f
        var originY = 0
        var allocatedW = 0
        var allocatedH = 0
        var active = false

        // Cached uniforms to skip redundant RenderEffect chain allocation when unchanged.
        var lastTotalH = -1f
        var lastSpanH = -1f
        var lastOriginY = Int.MIN_VALUE
        var lastScale = -1f
        var lastIsTop: Boolean? = null
        var lastIsDark: Boolean? = null
        var lastScrim = 0
        var lastStrength = -1f
        var lastBlur: RenderEffect? = null

        fun clear() {
            active = false
            allocatedW = 0
            allocatedH = 0
            originY = 0
            blurRadiusPx = -1f
            blurEffect = null
            lastTotalH = -1f
            lastSpanH = -1f
            lastOriginY = Int.MIN_VALUE
            lastScale = -1f
            lastIsTop = null
            lastIsDark = null
            lastScrim = 0
            lastStrength = -1f
            lastBlur = null
            node.setRenderEffect(null)
            node.discardDisplayList()
        }
    }

    private val baseCapture = RenderNode("WitScrollEdgeBase")
    private var baseAllocatedW = 0
    private var baseAllocatedH = 0
    private var baseOriginY = 0
    private var baseEndY = 0
    private var baseScale = 1f

    private val levels = Array(WitScrollEdgeCurve.PYRAMID_LEVELS) { PyramidLevel(it) }
    private val scratchRecY0 = IntArray(WitScrollEdgeCurve.PYRAMID_LEVELS)
    private val scratchRecY1 = IntArray(WitScrollEdgeCurve.PYRAMID_LEVELS)
    private val localToBackdrop = Matrix()
    private val backdropToLocal = Matrix()
    private val previousTransform = Matrix()
    private var previousBackdrop: WitLiquidGlassBackdrop? = null
    private var previousMaxBlurDp = -1f
    private var previousIsTopEdge = true
    private var previousAllowInnerCrop = true
    private var activeSpanH = 0f
    private var activeIsTop = true

    // Cached pyramid plan avoiding per-frame allocations at 120Hz.
    private var cachedPlanW = -1
    private var cachedPlanH = -1
    private var cachedPlanDensity = -1f
    private var cachedPlanCanvasEdge = -1
    private var cachedPlanMaxBlurDp = -1f
    private var cachedPlanInnerCrop = true
    private var cachedPlan: WitScrollEdgeCurve.PyramidPlan? = null

    override val hasBackdrop: Boolean
        get() = previousBackdrop != null && levels[0].active && levels[0].node.hasDisplayList()

    private fun resolvePlan(
        w: Int,
        h: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
        allowInnerCrop: Boolean,
    ): WitScrollEdgeCurve.PyramidPlan {
        val existing = cachedPlan
        if (existing != null &&
            cachedPlanW == w &&
            cachedPlanH == h &&
            cachedPlanDensity == density &&
            cachedPlanCanvasEdge == canvasEdge &&
            cachedPlanMaxBlurDp == maxBlurDp &&
            cachedPlanInnerCrop == allowInnerCrop
        ) {
            return existing
        }
        val computed = WitScrollEdgeCurve.planPyramid(
            width = w,
            height = h,
            density = density,
            canvasEdge = canvasEdge,
            ultra = true,
            maxBlurDp = maxBlurDp,
            allowInnerCrop = allowInnerCrop,
        )
        cachedPlanW = w
        cachedPlanH = h
        cachedPlanDensity = density
        cachedPlanCanvasEdge = canvasEdge
        cachedPlanMaxBlurDp = maxBlurDp
        cachedPlanInnerCrop = allowInnerCrop
        cachedPlan = computed
        return computed
    }

    override fun updateBackdrop(
        view: View,
        backdrop: WitLiquidGlassBackdrop,
        parentScrollX: Int,
        parentScrollY: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
        isTopEdge: Boolean,
        allowInnerCrop: Boolean,
    ): Boolean {
        val w = view.width
        val h = view.height
        val plan = resolvePlan(w, h, density, canvasEdge, maxBlurDp, allowInnerCrop)
        if (plan.levels.size != levels.size) {
            clearBackdrop()
            return false
        }

        localToBackdrop.setTranslate((view.left - parentScrollX).toFloat(), (view.top - parentScrollY).toFloat())
        localToBackdrop.preConcat(view.matrix)
        if (!localToBackdrop.invert(backdropToLocal)) {
            clearBackdrop()
            return false
        }

        val hostH = backdrop.node.height
        val viewTopInHost = (view.top - parentScrollY).coerceAtLeast(0)
        val viewBottomInHost = (view.bottom - parentScrollY).coerceAtLeast(0)
        val availableBelow = (hostH - viewBottomInHost).coerceAtLeast(0)
        val backdropChanged = previousBackdrop !== backdrop
        val transformChanged = previousTransform != backdropToLocal
        val blurParamChanged =
            previousMaxBlurDp != maxBlurDp ||
                previousIsTopEdge != isTopEdge ||
                previousAllowInnerCrop != allowInnerCrop
        var anyOpticsInvalidated = backdropChanged || blurParamChanged

        // Compute exact per-level source strip [recY0, recY1] (only visible uncovered band + kernel
        // pad) and trim baseCapture to the tight union [minRecY0, maxRecY1].
        var baseRecY0 = Int.MAX_VALUE
        var baseRecY1 = Int.MIN_VALUE
        for (i in levels.indices) {
            val band = WitScrollEdgeCurve.computeLevelBandRange(
                levelIndex = i,
                viewHeight = h,
                padPx = plan.levels[i].padPx,
                isTopEdge = isTopEdge,
                viewTopInHost = viewTopInHost,
                availableBelow = availableBelow,
                allowInnerCrop = allowInnerCrop,
            )
            scratchRecY0[i] = band.recY0
            scratchRecY1[i] = band.recY1
            if (band.recY0 < baseRecY0) baseRecY0 = band.recY0
            if (band.recY1 > baseRecY1) baseRecY1 = band.recY1
        }

        // Capture the underlying view hierarchy ONCE into a composited base strip so all 5 pyramid
        // levels downsample a single GPU texture instead of re-rasterizing the full view tree 5x.
        val edgeLimit = minOf(2_048, canvasEdge)
        val totalBaseH = (baseRecY1 - baseRecY0).coerceAtLeast(1)
        var captureScale = plan.levels[0].scale
        if (w * captureScale > edgeLimit) {
            captureScale = minOf(captureScale, edgeLimit.toFloat() / w.toFloat())
        }
        if (totalBaseH * captureScale > edgeLimit) {
            captureScale = minOf(captureScale, edgeLimit.toFloat() / totalBaseH.toFloat())
        }
        val bw = ceil(w * captureScale).toInt().coerceAtLeast(1)
        val bh = ceil(totalBaseH * captureScale).toInt().coerceAtLeast(1)
        val baseResized = baseAllocatedW != bw || baseAllocatedH != bh
        val baseGeometryChanged =
            baseResized || baseOriginY != baseRecY0 || baseEndY != baseRecY1 ||
                baseScale != captureScale || !baseCapture.hasDisplayList()

        if (baseGeometryChanged || backdropChanged || transformChanged) {
            if (baseResized) {
                baseAllocatedW = bw
                baseAllocatedH = bh
                baseCapture.setPosition(0, 0, bw, bh)
            }
            baseCapture.setUseCompositingLayer(true, null)
            baseOriginY = baseRecY0
            baseEndY = baseRecY1
            baseScale = captureScale

            val baseRec = baseCapture.beginRecording()
            try {
                if (captureScale != 1f) {
                    baseRec.scale(captureScale, captureScale)
                }
                if (baseRecY0 != 0) {
                    baseRec.translate(0f, -baseRecY0.toFloat())
                }
                baseRec.concat(backdropToLocal)
                baseRec.drawRenderNode(backdrop.node)
            } finally {
                baseCapture.endRecording()
            }
        }

        for (i in levels.indices) {
            val level = levels[i]
            val spec = plan.levels[i]
            val recY0 = scratchRecY0[i]
            val recY1 = scratchRecY1[i]
            val scale = spec.scale
            val sw = ceil(w * scale).toInt().coerceAtLeast(1)
            val sh = ceil((recY1 - recY0) * scale).toInt().coerceAtLeast(1)

            val resized = level.allocatedW != sw || level.allocatedH != sh
            val originChanged = level.originY != recY0
            val scaleChanged = level.scale != scale
            val missingList = !level.node.hasDisplayList()

            val targetBlurPx = (spec.sigmaDp * density * scale).coerceAtLeast(0.5f)
            if (level.blurEffect == null || level.blurRadiusPx != targetBlurPx) {
                level.blurEffect = RenderEffect.createBlurEffect(targetBlurPx, targetBlurPx, Shader.TileMode.CLAMP)
                level.blurRadiusPx = targetBlurPx
                anyOpticsInvalidated = true
            }

            if (resized || originChanged || scaleChanged || missingList || baseGeometryChanged ||
                backdropChanged || transformChanged
            ) {
                if (resized) {
                    level.allocatedW = sw
                    level.allocatedH = sh
                    level.node.setPosition(0, 0, sw, sh)
                }
                level.originY = recY0
                level.scale = scale
                val relScale = scale / captureScale
                val recording = level.node.beginRecording()
                try {
                    val yOffset = (baseRecY0 - recY0) * scale
                    if (yOffset != 0f) {
                        recording.translate(0f, yOffset)
                    }
                    if (relScale != 1f) {
                        recording.scale(relScale, relScale)
                    }
                    recording.drawRenderNode(baseCapture)
                } finally {
                    level.node.endRecording()
                }
                if (resized || originChanged || scaleChanged || missingList) {
                    anyOpticsInvalidated = true
                }
            }
            level.active = true
        }

        previousBackdrop = backdrop
        previousMaxBlurDp = maxBlurDp
        previousIsTopEdge = isTopEdge
        previousAllowInnerCrop = allowInnerCrop
        previousTransform.set(backdropToLocal)
        return anyOpticsInvalidated
    }

    override fun updateOptics(
        width: Int,
        height: Int,
        anchorHeightPx: Float,
        featherHeightPx: Float,
        density: Float,
        isDark: Boolean,
        isTopEdge: Boolean,
        @ColorInt scrimColor: Int,
        scrimStrength: Float,
        hairlineAlpha: Float,
    ) {
        if (width <= 0 || height <= 0 || !hasBackdrop) return
        val totalH = height.toFloat().coerceAtLeast(1f)
        val safeFeather = featherHeightPx.coerceIn(1f, totalH)
        val safeAnchor = anchorHeightPx.coerceIn(0f, (totalH - safeFeather).coerceAtLeast(0f))
        val spanH = (safeAnchor + safeFeather).coerceIn(1f, totalH)
        activeSpanH = spanH
        activeIsTop = isTopEdge
        val opaqueScrim = scrimColor or Color.BLACK
        val darkFlag = if (isDark) 1f else 0f
        val topFlag = if (isTopEdge) 1f else 0f
        val clampedStrength = scrimStrength.coerceIn(0f, 1f)

        for (i in levels.indices) {
            val level = levels[i]
            val blur = level.blurEffect ?: continue
            if (level.lastTotalH == totalH &&
                level.lastSpanH == spanH &&
                level.lastOriginY == level.originY &&
                level.lastScale == level.scale &&
                level.lastIsTop == isTopEdge &&
                level.lastIsDark == isDark &&
                level.lastScrim == opaqueScrim &&
                level.lastStrength == clampedStrength &&
                level.lastBlur === blur
            ) {
                continue
            }
            val rLo = if (i == 0) 0f else WitScrollEdgeCurve.PYRAMID_RADIUS_RATIOS[i - 1]
            val rHi = WitScrollEdgeCurve.PYRAMID_RADIUS_RATIOS[i]
            level.shader.setFloatUniform(
                "metrics",
                totalH,
                spanH,
                -level.originY.toFloat(),
                topFlag,
            )
            level.shader.setFloatUniform(
                "layer",
                level.scale,
                rLo,
                rHi,
                WitScrollEdgeCurve.BLUR_CURVE_EXPONENT,
            )
            level.shader.setFloatUniform(
                "tone",
                darkFlag,
                clampedStrength,
                if (isDark) WitScrollEdgeCurve.LIVE_VEIL_MAX_ALPHA_DARK else WitScrollEdgeCurve.LIVE_VEIL_MAX_ALPHA_LIGHT,
                if (isDark) WitScrollEdgeCurve.VIBRANCY_SATURATION_DARK else WitScrollEdgeCurve.VIBRANCY_SATURATION_LIGHT,
            )
            level.shader.setColorUniform("scrimColor", opaqueScrim)
            val maskEffect = RenderEffect.createRuntimeShaderEffect(level.shader, "backdrop")
            level.node.setRenderEffect(RenderEffect.createChainEffect(maskEffect, blur))
            level.lastTotalH = totalH
            level.lastSpanH = spanH
            level.lastOriginY = level.originY
            level.lastScale = level.scale
            level.lastIsTop = isTopEdge
            level.lastIsDark = isDark
            level.lastScrim = opaqueScrim
            level.lastStrength = clampedStrength
            level.lastBlur = blur
        }
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !hasBackdrop) return
        val wF = width.toFloat()
        val hF = height.toFloat()
        val spanH = activeSpanH.coerceIn(0f, hF)
        if (spanH <= 0.5f) return
        val drawTop = if (activeIsTop) 0f else hF - spanH
        val drawBottom = if (activeIsTop) spanH else hF
        val overlap = WitScrollEdgeCurve.BAND_OVERLAP_PX.toFloat()
        canvas.withClip(0f, drawTop, wF, drawBottom) {
            for (i in levels.indices) {
                val level = levels[i]
                if (!level.active || !level.node.hasDisplayList()) continue
                val innerDist = (spanH * WitScrollEdgeCurve.PYRAMID_OCCLUDED_INNER_FRACS[i] - overlap)
                    .coerceIn(0f, spanH)
                val outerDist = (spanH * WitScrollEdgeCurve.PYRAMID_ACTIVE_OUTER_FRACS[i] + overlap)
                    .coerceIn(innerDist, spanH)
                val levelTop = if (activeIsTop) innerDist else (hF - outerDist).coerceIn(drawTop, hF)
                val levelBottom = if (activeIsTop) outerDist else (hF - innerDist).coerceIn(levelTop, hF)
                val inv = 1f / level.scale
                withClip(0f, levelTop, wF, levelBottom) {
                    withTranslation(0f, level.originY.toFloat()) {
                        withScale(inv, inv) {
                            drawRenderNode(level.node)
                        }
                    }
                }
            }
        }
    }

    override fun clearBackdrop(): Boolean {
        val had = previousBackdrop != null
        previousBackdrop = null
        previousMaxBlurDp = -1f
        activeSpanH = 0f
        baseAllocatedW = 0
        baseAllocatedH = 0
        baseOriginY = 0
        baseEndY = 0
        baseCapture.setUseCompositingLayer(false, null)
        baseCapture.discardDisplayList()
        for (level in levels) {
            level.clear()
        }
        return had
    }

    private companion object {
        private const val SHADER_SOURCE = """
            uniform shader backdrop;
            uniform float4 metrics; // totalH, spanH (anchorH+featherH), topPadPx, isTopEdge (1=top, 0=bottom)
            uniform float4 layer;   // renderScale, rLo (0..1), rHi (0..1), blurExponent
            uniform float4 tone;    // isDark, scrimStrength, maxVeilAlpha, vibrancySat
            layout(color) uniform half4 scrimColor;

            const float3 LUMA = float3(0.2126, 0.7152, 0.0722);

            // Interleaved Gradient Noise (Jimenez 2014) for +/-0.5 LSB OLED anti-banding dithering.
            float ignNoise(float2 pos) {
                return fract(52.9829189 * fract(dot(pos, float2(0.06711056, 0.00583715))));
            }

            half4 main(float2 coord) {
                float scale = max(layer.x, 0.01);
                float y = coord.y / scale - metrics.z;
                float totalH = metrics.x;
                if (y < 0.0 || y >= totalH) {
                    return half4(0.0);
                }

                float distFromEdge = mix(totalH - y, y, metrics.w);
                float spanH = max(metrics.y, 1.0);
                if (distFromEdge >= spanH) {
                    return half4(0.0);
                }

                // 1) Inflection-free continuous power curve across the entire spanH (zero shelf, zero cliff).
                float u = clamp((spanH - distFromEdge) / spanH, 0.0, 1.0);
                float blurNorm = u > 0.0 ? pow(u, layer.w) : 0.0;

                // Exact physical-radius trilinear pyramid weight (zero sharp-over-blur ghosting).
                float rSpan = max(layer.z - layer.y, 0.0001);
                float alpha = clamp((blurNorm - layer.y) / rSpan, 0.0, 1.0);
                if (alpha <= 0.001) {
                    return half4(0.0);
                }

                // 2) Sample blurred scene and composite over ground if backdrop has transparency.
                half4 px = backdrop.eval(coord);
                float3 ground = float3(scrimColor.rgb);
                float3 scene = float3(px.rgb) + ground * (1.0 - float(px.a));

                // 3) Subtle Apple-style vibrancy preservation ramping smoothly with u.
                float luma = dot(scene, LUMA);
                float sat = mix(1.0, tone.w, u);
                float3 vibrant = clamp(mix(float3(luma), scene, sat), 0.0, 1.0);

                // 4) Smooth inflection-free atmospheric surface veil + luminance-adaptive protection.
                float scrimNorm = u > 0.0 ? pow(u, 1.70) : 0.0;
                float isDark = tone.x;
                float contrastRisk = mix(1.0 - smoothstep(0.06, 0.42, luma), smoothstep(0.45, 0.90, luma), isDark);
                float maxVeil = clamp(tone.z + 0.14 * contrastRisk, 0.0, 0.94);
                float veilAlpha = clamp(scrimNorm * maxVeil * tone.y, 0.0, 0.96);

                float3 color = mix(vibrant, ground, veilAlpha);

                // Subtle +/-0.5 LSB dither eliminates 8-bit horizontal banding on OLED displays.
                float dither = (ignNoise(coord) - 0.5) / 255.0;
                color = clamp(color + dither * alpha, 0.0, 1.0);

                return half4(half3(color * alpha), half(alpha));
            }
        """
    }
}

/**
 * Uniform frosted chrome bar renderer (`Style.HARD`, aligned with iOS 26
 * `UIScrollEdgeEffect.Style.hard` / classic frosted navigation bars).
 *
 * Keeps full high-radius Gaussian blur and luminance-adaptive surface veil uniformly across the
 * entire `[0, anchorHeightPx]` chrome span (including a second-row `TabLayout`) so foreground tabs
 * maintain crisp contrast over dense, high-saturation artwork, and closes the edge cleanly with a
 * razor-thin adaptive hairline.
 */
@RequiresApi(31)
internal class WitScrollEdgeHardRenderer(
    internal val useUltraShader: Boolean,
) : WitScrollEdgeRenderer() {

    override val backend: WitLiquidGlassBackend =
        if (useUltraShader) WitLiquidGlassBackend.REFRACTION else WitLiquidGlassBackend.BACKDROP

    @RequiresApi(33)
    private class HardUltraShader {
        val shader = RuntimeShader(HARD_SHADER_SOURCE)
        var lastDark: Boolean? = null
        var lastScrim: Int = 0
        var lastStrength: Float = -1f
        var lastBlur: RenderEffect? = null

        fun applyIfNeeded(
            node: RenderNode,
            blurEffect: RenderEffect,
            isDark: Boolean,
            @ColorInt opaqueScrim: Int,
            clampedStrength: Float,
        ) {
            if (lastDark == isDark &&
                lastScrim == opaqueScrim &&
                lastStrength == clampedStrength &&
                lastBlur === blurEffect
            ) {
                return
            }
            val darkFlag = if (isDark) 1f else 0f
            val baseVeil = if (isDark) {
                WitScrollEdgeCurve.HARD_VEIL_BASE_ALPHA_DARK
            } else {
                WitScrollEdgeCurve.HARD_VEIL_BASE_ALPHA_LIGHT
            }
            val maxVeil = if (isDark) {
                WitScrollEdgeCurve.HARD_VEIL_MAX_ALPHA_DARK
            } else {
                WitScrollEdgeCurve.HARD_VEIL_MAX_ALPHA_LIGHT
            }
            val sat = if (isDark) {
                WitScrollEdgeCurve.HARD_VIBRANCY_SATURATION_DARK
            } else {
                WitScrollEdgeCurve.HARD_VIBRANCY_SATURATION_LIGHT
            }
            shader.setFloatUniform("tone", darkFlag, clampedStrength, baseVeil, maxVeil)
            shader.setFloatUniform("vibrancy", sat, 0f, 0f, 0f)
            shader.setColorUniform("scrimColor", opaqueScrim)
            val colorEffect = RenderEffect.createRuntimeShaderEffect(shader, "backdrop")
            node.setRenderEffect(RenderEffect.createChainEffect(colorEffect, blurEffect))
            lastDark = isDark
            lastScrim = opaqueScrim
            lastStrength = clampedStrength
            lastBlur = blurEffect
        }

        fun reset() {
            lastDark = null
            lastScrim = 0
            lastStrength = -1f
            lastBlur = null
        }
    }

    private val node = RenderNode("WitScrollEdgeHard")
    private val ultraShader: HardUltraShader? =
        if (useUltraShader && Build.VERSION.SDK_INT >= 33) HardUltraShader() else null
    private val localToBackdrop = Matrix()
    private val backdropToLocal = Matrix()
    private val previousTransform = Matrix()
    private var previousBackdrop: WitLiquidGlassBackdrop? = null
    private var blurEffect: RenderEffect? = null
    private var blurRadiusPx = -1f
    private var renderScale = 1f
    private var topPadPx = 0
    private var allocatedW = 0
    private var allocatedH = 0

    // Cached hard-pass plan avoiding per-frame allocations at 120Hz.
    private var cachedPlanW = -1
    private var cachedPlanH = -1
    private var cachedPlanDensity = -1f
    private var cachedPlanCanvasEdge = -1
    private var cachedPlanMaxBlurDp = -1f
    private var cachedSpec: WitScrollEdgeCurve.PyramidLevelPlan? = null

    private val veilPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hairlinePaint = Paint()
    private var activeSpanH = 0f
    private var activeIsTop = true
    private var hairlinePx = 1f
    private var drawHairline = false

    override val hasBackdrop: Boolean
        get() = previousBackdrop != null && node.hasDisplayList()

    private fun resolveSpec(
        w: Int,
        h: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
    ): WitScrollEdgeCurve.PyramidLevelPlan? {
        if (cachedPlanW == w &&
            cachedPlanH == h &&
            cachedPlanDensity == density &&
            cachedPlanCanvasEdge == canvasEdge &&
            cachedPlanMaxBlurDp == maxBlurDp
        ) {
            return cachedSpec
        }
        val spec = WitScrollEdgeCurve.planHardPass(w, h, density, canvasEdge, maxBlurDp)
        cachedPlanW = w
        cachedPlanH = h
        cachedPlanDensity = density
        cachedPlanCanvasEdge = canvasEdge
        cachedPlanMaxBlurDp = maxBlurDp
        cachedSpec = spec
        return spec
    }

    override fun updateBackdrop(
        view: View,
        backdrop: WitLiquidGlassBackdrop,
        parentScrollX: Int,
        parentScrollY: Int,
        density: Float,
        canvasEdge: Int,
        maxBlurDp: Float,
        isTopEdge: Boolean,
        allowInnerCrop: Boolean,
    ): Boolean {
        val w = view.width
        val h = view.height
        val spec = resolveSpec(w, h, density, canvasEdge, maxBlurDp)
        if (spec == null) {
            clearBackdrop()
            return false
        }

        localToBackdrop.setTranslate((view.left - parentScrollX).toFloat(), (view.top - parentScrollY).toFloat())
        localToBackdrop.preConcat(view.matrix)
        if (!localToBackdrop.invert(backdropToLocal)) {
            clearBackdrop()
            return false
        }

        val hostH = backdrop.node.height
        val viewTopInHost = (view.top - parentScrollY).coerceAtLeast(0)
        val viewBottomInHost = (view.bottom - parentScrollY).coerceAtLeast(0)
        val clampedTopPad = minOf(spec.padPx, viewTopInHost).coerceAtLeast(0)
        val clampedBottomPad = minOf(spec.padPx, (hostH - viewBottomInHost).coerceAtLeast(0)).coerceAtLeast(0)

        val scale = spec.scale
        val sw = ceil(w * scale).toInt().coerceAtLeast(1)
        val sh = ceil((h + clampedTopPad + clampedBottomPad) * scale).toInt().coerceAtLeast(1)
        val resized = allocatedW != sw || allocatedH != sh
        val padChanged = topPadPx != clampedTopPad
        val scaleChanged = renderScale != scale
        val missingList = !node.hasDisplayList()
        val backdropChanged = previousBackdrop !== backdrop

        val targetBlurPx = (spec.sigmaDp * density * scale).coerceAtLeast(0.5f)
        var blurChanged = false
        if (blurEffect == null || blurRadiusPx != targetBlurPx) {
            val effect = RenderEffect.createBlurEffect(targetBlurPx, targetBlurPx, Shader.TileMode.CLAMP)
            blurEffect = effect
            blurRadiusPx = targetBlurPx
            blurChanged = true
            if (ultraShader == null) {
                node.setRenderEffect(effect)
            }
        }

        if (!resized && !padChanged && !scaleChanged && !missingList && !backdropChanged && !blurChanged &&
            previousTransform == backdropToLocal
        ) {
            return false
        }

        if (resized) {
            allocatedW = sw
            allocatedH = sh
            node.setPosition(0, 0, sw, sh)
        }
        topPadPx = clampedTopPad
        renderScale = scale

        val recording = node.beginRecording()
        try {
            if (clampedTopPad > 0) {
                recording.translate(0f, clampedTopPad * scale)
            }
            if (scale != 1f) {
                recording.scale(scale, scale)
            }
            recording.concat(backdropToLocal)
            recording.drawRenderNode(backdrop.node)
        } finally {
            node.endRecording()
        }

        previousBackdrop = backdrop
        previousTransform.set(backdropToLocal)
        return resized || padChanged || scaleChanged || missingList || backdropChanged || blurChanged
    }

    override fun updateOptics(
        width: Int,
        height: Int,
        anchorHeightPx: Float,
        featherHeightPx: Float,
        density: Float,
        isDark: Boolean,
        isTopEdge: Boolean,
        @ColorInt scrimColor: Int,
        scrimStrength: Float,
        hairlineAlpha: Float,
    ) {
        if (width <= 0 || height <= 0 || !hasBackdrop) {
            activeSpanH = 0f
            drawHairline = false
            return
        }
        activeSpanH = anchorHeightPx.coerceIn(0f, height.toFloat())
        activeIsTop = isTopEdge
        val opaqueScrim = scrimColor or Color.BLACK
        val clampedStrength = scrimStrength.coerceIn(0f, 1f)

        val ultra = ultraShader
        val blur = blurEffect
        if (ultra != null && blur != null && Build.VERSION.SDK_INT >= 33) {
            ultra.applyIfNeeded(node, blur, isDark, opaqueScrim, clampedStrength)
        } else {
            val stdAlpha = if (isDark) {
                WitScrollEdgeCurve.HARD_STANDARD_VEIL_ALPHA_DARK
            } else {
                WitScrollEdgeCurve.HARD_STANDARD_VEIL_ALPHA_LIGHT
            }
            veilPaint.color = ColorUtils.setAlphaComponent(
                opaqueScrim,
                (stdAlpha * clampedStrength * 255f).roundToInt().coerceIn(0, 255),
            )
        }

        hairlinePx = ceil(0.5f * density).coerceAtLeast(1f)
        val baseHairlineAlpha = if (isDark) {
            WitScrollEdgeCurve.HARD_HAIRLINE_ALPHA_DARK
        } else {
            WitScrollEdgeCurve.HARD_HAIRLINE_ALPHA_LIGHT
        }
        val resolvedHairlineAlpha = (baseHairlineAlpha * hairlineAlpha.coerceIn(0f, 1f))
            .roundToInt()
            .coerceIn(0, 255)
        drawHairline = resolvedHairlineAlpha > 0
        if (drawHairline) {
            hairlinePaint.color = if (isDark) {
                Color.argb(resolvedHairlineAlpha, 255, 255, 255)
            } else {
                Color.argb(resolvedHairlineAlpha, 0, 0, 0)
            }
        }
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !hasBackdrop) return
        val wF = width.toFloat()
        val hF = height.toFloat()
        val spanH = activeSpanH.coerceIn(0f, hF)
        if (spanH <= 0.5f) return

        val drawTop = if (activeIsTop) 0f else hF - spanH
        val drawBottom = if (activeIsTop) spanH else hF

        canvas.withClip(0f, drawTop, wF, drawBottom) {
            val inv = 1f / renderScale
            withTranslation(0f, -topPadPx.toFloat()) {
                withScale(inv, inv) {
                    drawRenderNode(node)
                }
            }
            if (ultraShader == null) {
                drawRect(0f, drawTop, wF, drawBottom, veilPaint)
            }
            if (drawHairline) {
                if (activeIsTop) {
                    drawRect(0f, (drawBottom - hairlinePx).coerceAtLeast(drawTop), wF, drawBottom, hairlinePaint)
                } else {
                    drawRect(0f, drawTop, wF, (drawTop + hairlinePx).coerceAtMost(drawBottom), hairlinePaint)
                }
            }
        }
    }

    override fun clearBackdrop(): Boolean {
        val had = previousBackdrop != null
        previousBackdrop = null
        allocatedW = 0
        allocatedH = 0
        blurRadiusPx = -1f
        blurEffect = null
        activeSpanH = 0f
        drawHairline = false
        if (Build.VERSION.SDK_INT >= 33) {
            ultraShader?.reset()
        }
        node.setRenderEffect(null)
        node.discardDisplayList()
        return had
    }

    private companion object {
        private const val HARD_SHADER_SOURCE = """
            uniform shader backdrop;
            uniform float4 tone;     // isDark, scrimStrength, baseVeil, maxVeil
            uniform float4 vibrancy; // saturation, 0, 0, 0
            layout(color) uniform half4 scrimColor;

            const float3 LUMA = float3(0.2126, 0.7152, 0.0722);

            float ignNoise(float2 pos) {
                return fract(52.9829189 * fract(dot(pos, float2(0.06711056, 0.00583715))));
            }

            half4 main(float2 coord) {
                half4 px = backdrop.eval(coord);
                float3 ground = float3(scrimColor.rgb);
                float3 scene = float3(px.rgb) + ground * (1.0 - float(px.a));

                float luma = dot(scene, LUMA);
                float3 vibrant = clamp(mix(float3(luma), scene, vibrancy.x), 0.0, 1.0);

                float isDark = tone.x;
                float contrastRisk = mix(
                    1.0 - smoothstep(0.06, 0.42, luma),
                    smoothstep(0.45, 0.90, luma),
                    isDark
                );
                float veilAlpha = clamp(mix(tone.z, tone.w, contrastRisk) * tone.y, 0.0, 0.98);
                float3 color = mix(vibrant, ground, veilAlpha);

                float dither = (ignNoise(coord) - 0.5) / 255.0;
                color = clamp(color + dither, 0.0, 1.0);
                return half4(half3(color), 1.0);
            }
        """
    }
}
