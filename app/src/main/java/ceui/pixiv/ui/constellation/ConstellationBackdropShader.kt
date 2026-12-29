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
    private var lastPrimary = 0
    private var lastSecondary = 0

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
        warpIntensity: Float = 0f,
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
                    warpIntensity = warpIntensity,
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
        warpIntensity: Float,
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

        // Render smooth volumetric nebula/aurora at ~0.32x resolution into hardware FBO and bilinearly
        // upscale — ~10x fewer fragment invocations than native 1080p while keeping smooth clouds silkier.
        val scale = 0.32f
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
        val clampedWarp = warpIntensity.coerceIn(0f, 1f)
        val colorChanged = primaryAccent != lastPrimary || secondaryAccent != lastSecondary
        val elapsedSinceRecord = timeSec - lastRecordTimeSec
        // Smooth 60Hz AGSL FBO cadence (strictly synced via VSync caller — never choppy 30fps!)
        val minInterval = 0.0155f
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
            runtimeShader.setFloatUniform("uWarp", clampedWarp)

            val rec = node.beginRecording(targetW, targetH)
            try {
                rec.drawRect(0f, 0f, targetW.toFloat(), targetH.toFloat(), shaderPaint!!)
            } finally {
                node.endRecording()
            }
            hasRecorded = true
            lastRecordTimeSec = timeSec
            lastPrimary = primaryAccent
            lastSecondary = secondaryAccent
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
uniform float uWarp;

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

float fbm2(float2 p) {
    float v = 0.62 * noise(p);
    p = float2(p.x * 1.62 - p.y * 1.18, p.x * 1.18 + p.y * 1.62) + float2(37.0, 17.0);
    v += 0.38 * noise(p);
    return v;
}

float fbm3(float2 p) {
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

    float t = uTime * 0.088;
    // 2-octave warp keeps smooth fluid advection at 33% lower ALU cost
    float2 warp = float2(
        fbm2(worldUv * 1.70 + float2(t, -t * 0.6)),
        fbm2(worldUv * 1.70 + float2(-t * 0.7, t * 0.9) + float2(5.2, 1.3))
    );
    float nebulaA = fbm3(worldUv * 2.10 + warp * 1.18 + float2(t * 0.42, 0.0));
    float nebulaB = fbm2(worldUv * 2.65 - warp * 0.95 + float2(0.0, -t * 0.36));

    // Deep velvet midnight cosmic sky (Genshin Teyvat / WuWa Astral Sea palette)
    float3 baseVoid = float3(0.015, 0.022, 0.056);
    float3 deepIndigo = float3(0.042, 0.068, 0.168);
    float3 auroraCyan = float3(0.18, 0.74, 0.98);
    float3 wishGold = float3(0.99, 0.85, 0.42);
    float3 astralViolet = float3(0.58, 0.32, 0.95);

    float r = length(uv);
    float angle = atan(uv.y, uv.x);

    // Sweeping diagonal Milky Way ribbon & dual chromatic aurora curtains
    float2 rotUv = float2(worldUv.x * 0.86 - worldUv.y * 0.50, worldUv.x * 0.50 + worldUv.y * 0.86);
    float bandDist = abs(rotUv.y + (warp.x - 0.5) * 0.40);
    float milkyWay = exp(-bandDist * bandDist * 7.8) * smoothstep(0.22, 0.86, nebulaA);
    float auroraRibbon = exp(-abs(rotUv.y - 0.17 + (warp.y - 0.5) * 0.32) * 6.5) * smoothstep(0.34, 0.88, nebulaB);
    float roseRibbon = exp(-abs(rotUv.y + 0.21 + (warp.x - 0.5) * 0.28) * 7.5) * smoothstep(0.38, 0.90, nebulaA * nebulaB * 1.6);

    // Dual counter-rotating Genshin volumetric starlight god-rays (algebraic powers avoid pow() ALU stall)
    float rayA = 0.5 + 0.5 * cos(angle * 6.0 + uTime * 0.28 + warp.x * 1.25);
    float rayA2 = rayA * rayA;
    float rayA5 = rayA2 * rayA2 * rayA;
    float rayB = 0.5 + 0.5 * cos(angle * 8.0 - uTime * 0.20 + warp.y * 1.10);
    float rayB2 = rayB * rayB;
    float rayB6 = rayB2 * rayB2 * rayB2;
    float godRaysA = rayA5 * exp(-r * 1.95) * (0.18 + uFusion * 0.28 + uWarp * 0.36);
    float godRaysB = rayB6 * exp(-r * 2.25) * (0.11 + uFusion * 0.18 + uWarp * 0.24);

    // Wuthering Waves concentric harmonic resonance ripples
    float rip = 0.5 + 0.5 * sin(r * 24.0 - uTime * 2.6);
    float rip2 = rip * rip;
    float wuwaRipple = (rip2 * rip2 * rip2) * exp(-r * 2.65) * (0.075 + uFusion * 0.18 + uWarp * 0.18);

    float coreWell = exp(-r * r * (2.35 - uFusion * 0.65 - uWarp * 0.5));
    float rimDust = smoothstep(0.26, 0.84, nebulaA) * exp(-r * 1.0);
    float filament = smoothstep(0.42, 0.88, nebulaB) * (0.48 + 0.52 * coreWell);

    float3 col = mix(baseVoid, deepIndigo, clamp(nebulaA * 0.94 + coreWell * 0.54, 0.0, 1.0));
    col += mix(uPrimary, auroraCyan, 0.45) * (coreWell * 0.30 + rimDust * 0.26 + milkyWay * 0.30);
    col += mix(uSecondary, astralViolet, 0.45) * (filament * (0.24 + uFusion * 0.30) + auroraRibbon * 0.28);
    col += float3(0.96, 0.48, 0.74) * (roseRibbon * 0.22);
    col += mix(auroraCyan, wishGold, 0.50 + uFusion * 0.48) * godRaysA;
    col += mix(astralViolet, float3(0.85, 0.95, 1.0), 0.55) * godRaysB;
    col += mix(auroraCyan, wishGold, uFusion) * wuwaRipple;

    // Optical gravitational caustic ring + 5-star wish fusion gold bloom
    float ringDist = abs(r - (0.31 + 0.02 * sin(uTime * 0.72)));
    float caustic = exp(-ringDist * 20.0) * (0.085 + uFusion * 0.14 + uWarp * 0.16);
    col += mix(uPrimary, float3(0.88, 0.96, 1.0), 0.58) * caustic;
    col += wishGold * (exp(-r * r * 3.8) * (uFusion * 0.38 + uWarp * 0.32));

    // Gentle vignette keeps floating liquid-glass HUD crisp
    float vig = 1.0 - smoothstep(0.60, 1.38, r) * 0.42;
    col *= vig;

    return half4(half3(clamp(col, 0.0, 1.0)), half(1.0));
}
"""
    }
}
