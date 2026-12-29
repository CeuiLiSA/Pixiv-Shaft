package ceui.pixiv.ui.constellation

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import kotlin.math.max
import kotlin.math.roundToInt
import timber.log.Timber

/**
 * Deep-space volumetric nebula & gravitational lens backdrop powered by Android AGSL [RuntimeShader]
 * on API 33+, rendered through a half-resolution cached [RenderNode] FBO so the foreground 120Hz
 * spring physics stays silky-smooth. Gracefully falls back to multi-stop radial gradients on API < 33.
 */
internal class ConstellationBackdropRenderer {

    private var shader: RuntimeShader? = null
    private var shaderPaint: Paint? = null
    private var renderNode: RenderNode? = null
    private var shaderFailed = false

    private var fbWidth = 0
    private var fbHeight = 0
    private var hasRecorded = false
    private var lastRecordTimeSec = -1f
    private var lastCamX = Float.NaN
    private var lastCamY = Float.NaN
    private var lastZoom = Float.NaN
    private var lastPrimary = 0
    private var lastSecondary = 0
    private var lastFusion = -1f

    // Fallback paints for pre-API 33 devices
    private val fallbackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackSecondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fallbackW = 0
    private var fallbackH = 0
    private var fallbackPrimaryColor = 0
    private var fallbackSecondaryColor = 0

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        timeSec: Float,
        cameraX: Float,
        cameraY: Float,
        zoom: Float,
        @ColorInt primaryAccent: Int,
        @ColorInt secondaryAccent: Int,
        fusionIntensity: Float,
    ) {
        if (width <= 0 || height <= 0) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && canvas.isHardwareAccelerated && !shaderFailed) {
            if (drawAgsl(
                    canvas = canvas,
                    width = width,
                    height = height,
                    timeSec = timeSec,
                    cameraX = cameraX,
                    cameraY = cameraY,
                    zoom = zoom,
                    primaryAccent = primaryAccent,
                    secondaryAccent = secondaryAccent,
                    fusionIntensity = fusionIntensity,
                )
            ) {
                return
            }
        }
        drawFallback(canvas, width, height, primaryAccent, secondaryAccent, fusionIntensity)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawAgsl(
        canvas: Canvas,
        width: Int,
        height: Int,
        timeSec: Float,
        cameraX: Float,
        cameraY: Float,
        zoom: Float,
        @ColorInt primaryAccent: Int,
        @ColorInt secondaryAccent: Int,
        fusionIntensity: Float,
    ): Boolean {
        val runtimeShader = shader ?: try {
            RuntimeShader(AGSL_SOURCE).also {
                shader = it
                shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = it }
                renderNode = RenderNode("ConstellationNebula").apply {
                    setUseCompositingLayer(true, null)
                }
            }
        } catch (t: Throwable) {
            Timber.w(t, "Constellation AGSL shader init failed; using Canvas fallback")
            shaderFailed = true
            return false
        }

        // Render nebula at ~0.38x resolution into hardware FBO and bilinearly upscale — zero visual loss
        // on smooth volumetric nebula clouds while reducing fragment shader work by ~7x at 120Hz.
        val scale = 0.38f
        val targetW = max(64, (width * scale).roundToInt())
        val targetH = max(64, (height * scale).roundToInt())
        val node = renderNode ?: return false
        val sizeChanged = targetW != fbWidth || targetH != fbHeight
        if (sizeChanged) {
            fbWidth = targetW
            fbHeight = targetH
            node.setPosition(0, 0, targetW, targetH)
            hasRecorded = false
        }

        val clampedFusion = fusionIntensity.coerceIn(0f, 1f)
        val cameraMoved = !hasRecorded ||
            kotlin.math.abs(cameraX - lastCamX) > 0.6f ||
            kotlin.math.abs(cameraY - lastCamY) > 0.6f ||
            kotlin.math.abs(zoom - lastZoom) > 0.004f ||
            kotlin.math.abs(clampedFusion - lastFusion) > 0.015f
        val colorChanged = primaryAccent != lastPrimary || secondaryAccent != lastSecondary
        val elapsedSinceRecord = timeSec - lastRecordTimeSec
        val minInterval = if (cameraMoved || clampedFusion > 0.01f) 0.016f else 0.033f
        val shouldRecord = !hasRecorded || sizeChanged || colorChanged ||
            elapsedSinceRecord < 0f || elapsedSinceRecord >= minInterval

        if (shouldRecord) {
            runtimeShader.setFloatUniform("uResolution", targetW.toFloat(), targetH.toFloat())
            runtimeShader.setFloatUniform("uTime", timeSec)
            runtimeShader.setFloatUniform("uCamera", cameraX * 0.00055f, cameraY * 0.00055f)
            runtimeShader.setFloatUniform("uZoom", zoom.coerceIn(0.45f, 2.2f))
            runtimeShader.setFloatUniform(
                "uPrimary",
                Color.red(primaryAccent) / 255f,
                Color.green(primaryAccent) / 255f,
                Color.blue(primaryAccent) / 255f,
            )
            runtimeShader.setFloatUniform(
                "uSecondary",
                Color.red(secondaryAccent) / 255f,
                Color.green(secondaryAccent) / 255f,
                Color.blue(secondaryAccent) / 255f,
            )
            runtimeShader.setFloatUniform("uFusion", clampedFusion)

            val rec = node.beginRecording(targetW, targetH)
            try {
                rec.drawRect(0f, 0f, targetW.toFloat(), targetH.toFloat(), shaderPaint!!)
            } finally {
                node.endRecording()
            }
            hasRecorded = true
            lastRecordTimeSec = timeSec
            lastCamX = cameraX
            lastCamY = cameraY
            lastZoom = zoom
            lastPrimary = primaryAccent
            lastSecondary = secondaryAccent
            lastFusion = clampedFusion
        }

        val save = canvas.save()
        canvas.scale(width.toFloat() / targetW.toFloat(), height.toFloat() / targetH.toFloat())
        canvas.drawRenderNode(node)
        canvas.restoreToCount(save)
        return true
    }

    private fun drawFallback(
        canvas: Canvas,
        width: Int,
        height: Int,
        @ColorInt primaryAccent: Int,
        @ColorInt secondaryAccent: Int,
        fusionIntensity: Float,
    ) {
        if (width != fallbackW || height != fallbackH ||
            primaryAccent != fallbackPrimaryColor || secondaryAccent != fallbackSecondaryColor
        ) {
            fallbackW = width
            fallbackH = height
            fallbackPrimaryColor = primaryAccent
            fallbackSecondaryColor = secondaryAccent
            fallbackBgPaint.color = 0xFF050814.toInt()
            fallbackGlowPaint.shader = RadialGradient(
                width * 0.50f,
                height * 0.44f,
                max(width, height) * 0.62f,
                intArrayOf(
                    withAlpha(primaryAccent, 0.28f),
                    withAlpha(0xFF1D2C5E.toInt(), 0.14f),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
            fallbackSecondaryPaint.shader = RadialGradient(
                width * 0.78f,
                height * 0.22f,
                max(width, height) * 0.48f,
                intArrayOf(
                    withAlpha(secondaryAccent, 0.20f),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackBgPaint)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackGlowPaint)
        fallbackSecondaryPaint.alpha = (180 + (fusionIntensity * 75f).roundToInt()).coerceIn(0, 255)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackSecondaryPaint)
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            renderNode?.discardDisplayList()
            renderNode = null
        }
        hasRecorded = false
        shader = null
        shaderPaint = null
    }

    private fun withAlpha(@ColorInt color: Int, fraction: Float): Int =
        Color.argb(
            (fraction.coerceIn(0f, 1f) * 255f).roundToInt(),
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )

    companion object {
        private const val AGSL_SOURCE: String = """
uniform float2 uResolution;
uniform float uTime;
uniform float2 uCamera;
uniform float uZoom;
uniform float3 uPrimary;
uniform float3 uSecondary;
uniform float uFusion;

float hash21(float2 p) {
    p = fract(p * float2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float noise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + float2(1.0, 0.0));
    float c = hash21(i + float2(0.0, 1.0));
    float d = hash21(i + float2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

float fbm(float2 p) {
    float v = 0.0;
    float amp = 0.52;
    float2 shift = float2(37.0, 17.0);
    for (int i = 0; i < 3; i++) {
        v += amp * noise(p);
        p = float2(p.x * 1.62 - p.y * 1.18, p.x * 1.18 + p.y * 1.62) + shift;
        amp *= 0.5;
    }
    return v;
}

half4 main(float2 fragCoord) {
    float minDim = max(min(uResolution.x, uResolution.y), 1.0);
    float2 uv = (fragCoord - 0.5 * uResolution) / minDim;
    float2 worldUv = uv / mix(0.85, 1.15, clamp((uZoom - 0.45) / 1.75, 0.0, 1.0)) + uCamera;

    float t = uTime * 0.085;
    float2 warp = float2(
        fbm(worldUv * 1.75 + float2(t, -t * 0.6)),
        fbm(worldUv * 1.75 + float2(-t * 0.7, t * 0.9) + float2(5.2, 1.3))
    );
    float nebulaA = fbm(worldUv * 2.15 + warp * 1.15 + float2(t * 0.4, 0.0));
    float nebulaB = fbm(worldUv * 2.65 - warp * 0.95 + float2(0.0, -t * 0.35));

    // Deep obsidian velvet cosmic void
    float3 baseVoid = float3(0.018, 0.024, 0.056);
    float3 deepIndigo = float3(0.038, 0.055, 0.135);

    float r = length(uv);
    float coreWell = exp(-r * r * (2.6 - uFusion * 0.65));
    float rimDust = smoothstep(0.28, 0.85, nebulaA) * exp(-r * 1.15);
    float filament = smoothstep(0.46, 0.88, nebulaB) * (0.45 + 0.55 * coreWell);

    float3 col = mix(baseVoid, deepIndigo, clamp(nebulaA * 0.9 + coreWell * 0.45, 0.0, 1.0));
    col += uPrimary * (coreWell * 0.25 + rimDust * 0.24);
    col += uSecondary * (filament * (0.20 + uFusion * 0.26));

    // Subtle iridescent optical caustic halo around central gravity well
    float ringDist = abs(r - (0.30 + 0.02 * sin(uTime * 0.7)));
    float caustic = exp(-ringDist * 24.0) * (0.055 + uFusion * 0.10);
    col += mix(uPrimary, float3(0.75, 0.90, 1.0), 0.5) * caustic;

    // Gentle vignette to keep floating glass HUD legible
    float vig = 1.0 - smoothstep(0.55, 1.32, r) * 0.48;
    col *= vig;

    return half4(half3(clamp(col, 0.0, 1.0)), half(1.0));
}
"""
    }
}
