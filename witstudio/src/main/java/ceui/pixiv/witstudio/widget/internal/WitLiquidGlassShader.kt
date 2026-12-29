package ceui.pixiv.witstudio.widget.internal

import android.graphics.Canvas
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi

@RequiresApi(33)
internal class WitLiquidGlassShader : WitLiquidGlassRenderer() {
    override val backend: WitLiquidGlassBackend = WitLiquidGlassBackend.REFRACTION
    private val shader = RuntimeShader(SOURCE)
    private var blur: RenderEffect? = null
    private var blurRadius = -1f
    private var opticsValid = false
    private var lastCx = 0f
    private var lastCy = 0f
    private var lastHw = 0f
    private var lastHh = 0f
    private var lastInset = -1
    private var lastRadius = 0f
    private var lastScaledDensity = 0f
    private var lastDark = false
    private var lastClear = false
    private var lastLargeSurface = false
    private var lastTint = 0
    private var lastClearDimming = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastPress = 0f
    private var lastStretch = 0f
    private var lastOrbX = 0f
    private var lastOrbY = 0f
    private var lastOrbR = 0f
    private var lastOrbBlend = 0f

    override fun onBackdropCleared() {
        blurRadius = -1f
        blur = null
        opticsValid = false
    }

    override fun updateOptics(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        density: Float,
        dark: Boolean,
        clear: Boolean,
        largeSurface: Boolean,
        tint: Int,
        clearDimming: Float,
        touchX: Float,
        touchY: Float,
        press: Float,
        stretch: Float,
        tail: WitLiquidGlassMorphTail?,
    ) {
        val s = renderScale
        val scaledDensity = density * s
        val scatter = scaledDensity * when {
            !largeSurface -> 0f
            clear -> 0.55f
            else -> 2.4f
        }
        val cx = (left + right) * 0.5f * s
        val cy = (top + bottom) * 0.5f * s
        val hw = ((right - left) * 0.5f).coerceAtLeast(0f) * s
        val hh = ((bottom - top) * 0.5f).coerceAtLeast(0f) * s
        val maxRadius = minOf(hw, hh)
        val clampedRadius = (radius * s).coerceIn(0f, maxRadius)
        val scaledTouchX = touchX * s
        val scaledTouchY = touchY * s
        val tailActive = tail != null && tail.active
        val orbX = if (tailActive) tail!!.orbX * s else 0f
        val orbY = if (tailActive) tail!!.orbY * s else 0f
        val orbR = if (tailActive) tail!!.orbRadius * s else 0f
        val orbBlend = if (tailActive) tail!!.blendPx * s else 0f

        if (opticsValid &&
            lastCx == cx && lastCy == cy && lastHw == hw && lastHh == hh &&
            lastInset == inset && lastRadius == clampedRadius && lastScaledDensity == scaledDensity &&
            lastDark == dark && lastClear == clear && lastLargeSurface == largeSurface &&
            lastTint == tint && lastClearDimming == clearDimming &&
            lastTouchX == scaledTouchX && lastTouchY == scaledTouchY &&
            lastPress == press && lastStretch == stretch &&
            lastOrbX == orbX && lastOrbY == orbY && lastOrbR == orbR && lastOrbBlend == orbBlend
        ) {
            return
        }

        shader.setFloatUniform("bounds", cx, cy, hw, hh)
        shader.setFloatUniform("geometry", inset.toFloat(), clampedRadius, scaledDensity)
        shader.setFloatUniform(
            "material",
            if (clear) 1f else 0f,
            if (dark) 1f else 0f,
            clearDimming,
            if (largeSurface) 1f else 0f,
        )
        shader.setFloatUniform("touch", scaledTouchX, scaledTouchY, press, stretch)
        shader.setFloatUniform("morphOrb", orbX, orbY, orbR, orbBlend)
        shader.setColorUniform("tint", tint)
        // A RuntimeShader effect snapshots its current uniforms. Rebuild only on a material,
        // geometry or touch change. Backdrop updates flow through the same display list.
        val lens = RenderEffect.createRuntimeShaderEffect(shader, "backdrop")
        if (scatter > 0.05f) {
            if (blur == null || scatter != blurRadius) {
                blur = RenderEffect.createBlurEffect(scatter, scatter, Shader.TileMode.CLAMP)
                blurRadius = scatter
            }
            patch.setRenderEffect(RenderEffect.createChainEffect(lens, checkNotNull(blur)))
        } else {
            blur = null
            blurRadius = 0f
            patch.setRenderEffect(lens)
        }
        opticsValid = true
        lastCx = cx
        lastCy = cy
        lastHw = hw
        lastHh = hh
        lastInset = inset
        lastRadius = clampedRadius
        lastScaledDensity = scaledDensity
        lastDark = dark
        lastClear = clear
        lastLargeSurface = largeSurface
        lastTint = tint
        lastClearDimming = clearDimming
        lastTouchX = scaledTouchX
        lastTouchY = scaledTouchY
        lastPress = press
        lastStretch = stretch
        lastOrbX = orbX
        lastOrbY = orbY
        lastOrbR = orbR
        lastOrbBlend = orbBlend
    }

    override fun draw(
        canvas: Canvas,
        material: WitLiquidGlassPaint,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cornerRadius: Float,
        touchX: Float,
        touchY: Float,
        press: Float,
        stretch: Float,
        tail: WitLiquidGlassMorphTail?,
    ) {
        drawPatch(canvas)
    }

    private companion object {
        // The inverse-power bevel, channel split and paired specular lobes are adapted from
        // QWEA0/Liquid-Glass-Android, GlassLensRenderer.kt (ea79089).
        // License: META-INF/wit-liquid-glass-MIT.txt
        private const val SOURCE = """
            uniform shader backdrop;
            uniform float4 bounds;    // centerX, centerY, halfW, halfH in patch-local scaled px
            uniform float3 geometry;  // patch inset, corner radius, scaled display density
            uniform float4 material;  // clear, dark, clear dimming, largeSurface
            uniform float4 touch;     // local position, illumination, spring displacement
            uniform float4 morphOrb;  // metaball orbX, orbY, orbRadius, smin blendK (<=0 disables)
            layout(color) uniform half4 tint;

            const float3 LUMA = float3(0.2126, 0.7152, 0.0722);

            float3 sampleScene(float2 p) {
                half4 pixel = backdrop.eval(p);
                float ground = mix(0.94, 0.03, material.y);
                return float3(pixel.rgb) + ground * (1.0 - pixel.a);
            }

            float sdRoundRect(float2 p, float2 halfSize, float radius) {
                float2 q = abs(p) - halfSize + radius;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
            }

            float smin(float a, float b, float k) {
                float h = clamp(0.5 + 0.5 * (b - a) / max(k, 0.001), 0.0, 1.0);
                return mix(b, a, h) - k * h * (1.0 - h);
            }

            float evalMorphSdf(float2 p, float2 bodyCenter, float2 halfSize, float radius) {
                float dOrb = length(p - morphOrb.xy) - morphOrb.z;
                if (halfSize.x <= 0.5 || halfSize.y <= 0.5) return dOrb;
                float dBody = sdRoundRect(p - bodyCenter, halfSize, radius);
                return smin(dOrb, dBody, morphOrb.w);
            }

            half4 main(float2 coord) {
                float2 p = coord - geometry.x;
                float dp = max(geometry.z, 0.5);
                float2 halfSize = bounds.zw;
                float2 centered = p - bounds.xy;
                bool hasOrb = morphOrb.w > 0.001 && morphOrb.z > 0.5;
                if (!hasOrb && (halfSize.x <= 0.25 || halfSize.y <= 0.25 ||
                    abs(centered.x) > halfSize.x + dp * 17.0 ||
                    abs(centered.y) > halfSize.y + dp * 17.0)) return half4(0.0);

                float bodyShortPx = min(halfSize.x, halfSize.y) * 2.0;
                float shortSidePx = hasOrb ? max(bodyShortPx, morphOrb.z * 2.0) : bodyShortPx;
                float shortSide = shortSidePx / dp;
                float2 fromTouch = p - touch.xy;
                float pressRadius = max(1.0, shortSidePx * 0.82);
                float contact = 0.0;
                float radius = geometry.y;
                if (!hasOrb && (touch.z > 0.001 || abs(touch.w) > 0.001)) {
                    contact = exp(-dot(fromTouch, fromTouch) / (pressRadius * pressRadius));
                    float2 grip = clamp((touch.xy - bounds.xy) / max(halfSize, 1.0), -1.0, 1.0);
                    float elastic = touch.w * dp * min(1.0, shortSide / 48.0);
                    // Whole-view spring scaling handles primary swell; keep a restrained directional
                    // grip lean & micro bevel swell so glass + foreground stay optically unified.
                    centered -= grip * float2(1.1, 0.85) * elastic;
                    halfSize += (0.55 + abs(grip) * 0.35) * elastic;
                    radius = clamp(radius + elastic * 0.55, 0.0, min(halfSize.x, halfSize.y));
                }

                // Deform the surface before calculating normals, so the lens and its highlights
                // move with the shape. The foreground View and the hit box do not move.
                float distance;
                float2 q = float2(0.0);
                float2 corner = float2(0.0);
                float cornerLen = 0.0;
                if (hasOrb) {
                    distance = evalMorphSdf(p, bounds.xy, halfSize, radius);
                } else {
                    q = abs(centered) - halfSize + radius;
                    corner = max(q, 0.0);
                    cornerLen = length(corner);
                    distance = cornerLen + min(max(q.x, q.y), 0.0) - radius;
                }
                float coverage = clamp(0.5 - distance / 1.35, 0.0, 1.0);
                if (coverage <= 0.0) return half4(0.0);

                // Physical quarter-circle glass meniscus lens refraction:
                // - Flat distortion-free core inside depth >= bevel for crisp readability.
                // - Steep circular-arc bevel (1 - sqrt(1 - u^2)) creates smooth magnification stretch
                //   followed by authentic grazing-angle edge wrap & fold right along the crystal rim.
                float depth = max(-distance / dp, 0.0);
                float isLarge = material.w;
                float aspect = max(halfSize.x, halfSize.y) / max(min(halfSize.x, halfSize.y), 1.0);
                float circleBias = hasOrb ? 0.35 : (1.0 - smoothstep(1.05, 1.85, aspect));
                float bevelFrac = mix(0.255, 0.335, circleBias);
                float bevel = isLarge > 0.5
                    ? clamp(shortSide * 0.18, 4.0, 16.0)
                    : clamp(shortSide * bevelFrac, 4.0, 22.0);
                float rimCutoff = material.y > 0.5 ? 6.8 : 0.90;
                bool inBevel = depth < bevel;
                bool inRim = depth < rimCutoff;

                // Skip surface normal evaluation inside the flat distortion-free core where both
                // bevel refraction and specular rim sheen are mathematically zero.
                float2 normal = float2(0.0);
                if (inBevel || inRim) {
                    if (hasOrb) {
                        float eps = max(0.75, dp * 0.35);
                        float gx = evalMorphSdf(p + float2(eps, 0.0), bounds.xy, halfSize, radius) -
                                   evalMorphSdf(p - float2(eps, 0.0), bounds.xy, halfSize, radius);
                        float gy = evalMorphSdf(p + float2(0.0, eps), bounds.xy, halfSize, radius) -
                                   evalMorphSdf(p - float2(0.0, eps), bounds.xy, halfSize, radius);
                        normal = float2(gx, gy);
                        normal /= max(length(normal), 0.001);
                    } else {
                        // C1-smooth interior axis transition avoids 45-degree bevel creases on small corner radii.
                        float axisBlend = max(dp * 3.0, min(halfSize.x, halfSize.y) * 0.12);
                        float wx = smoothstep(-axisBlend, axisBlend, q.x - q.y);
                        float2 axis = normalize(float2(wx, 1.0 - wx));
                        normal = (cornerLen > 0.001 ? corner / cornerLen : axis) * sign(centered);
                        normal /= max(length(normal), 0.001);
                    }
                }

                float pressAmt = clamp(touch.z, 0.0, 1.0);
                float response = contact * pressAmt;
                float3 scene;
                if (inBevel) {
                    float u = 1.0 - clamp(depth / max(bevel, 0.5), 0.0, 1.0);
                    float circleFrac = 1.0 - sqrt(max(0.0, 1.0 - u * u));
                    float refractRatio = isLarge > 0.5 ? 1.85 : mix(2.38, 2.62, material.x);
                    float refraction = bevel * refractRatio;
                    float2 bend = -normal * dp * refraction * circleFrac
                        * (1.0 + touch.w * (0.16 + 0.08 * contact));
                    if (!hasOrb) {
                        // Subtle convex dome magnification on circular buttons and active press,
                        // keeping wide horizontal pills straight across their central reading zone.
                        float domeZoom = (0.048 * circleBias + 0.036 * max(touch.w, 0.0)) * (1.0 - isLarge);
                        bend -= centered * domeZoom * (1.0 - circleFrac * 0.45);
                        bend -= fromTouch * contact * touch.w * 0.028;
                    }

                    // Continuous Cauchy spectral dispersion along steep curved meniscus edges:
                    // 1-tap in the flat center, 3-tap in mild bevel, 5-tap prism spectrum in steep rim.
                    float dispStrength = mix(0.095, 0.125, material.x)
                        * (1.0 - 0.25 * isLarge)
                        * (1.0 + pressAmt * 0.48 + response * 0.28);
                    float spread = circleFrac * dispStrength;
                    float2 baseSample = coord + bend;
                    float2 dispVec = bend * spread;
                    float dispLen = length(dispVec);
                    if (dispLen > 1.35 * dp) {
                        float3 cR = sampleScene(baseSample - dispVec);
                        float3 cY = sampleScene(baseSample - dispVec * 0.5);
                        float3 cG = sampleScene(baseSample);
                        float3 cC = sampleScene(baseSample + dispVec * 0.5);
                        float3 cB = sampleScene(baseSample + dispVec);
                        scene = float3(
                            0.5 * (cR.r + cY.r),
                            0.25 * cY.g + 0.5 * cG.g + 0.25 * cC.g,
                            0.5 * (cC.b + cB.b)
                        );
                    } else if (dispLen > 0.25) {
                        scene = sampleScene(baseSample);
                        scene.r = sampleScene(baseSample - dispVec).r;
                        scene.b = sampleScene(baseSample + dispVec).b;
                    } else {
                        scene = sampleScene(baseSample);
                    }
                } else {
                    float2 bend = float2(0.0);
                    if (!hasOrb) {
                        float domeZoom = (0.048 * circleBias + 0.036 * max(touch.w, 0.0)) * (1.0 - isLarge);
                        bend = -centered * domeZoom - fromTouch * contact * touch.w * 0.028;
                    }
                    scene = sampleScene(coord + bend);
                }

                float luma = dot(scene, LUMA);
                float saturation = mix(mix(1.24, 1.18, material.y), 1.26, material.x) + pressAmt * 0.10;
                float3 vibrant = mix(float3(luma), scene, saturation);
                vibrant = mix(vibrant, float3(tint.rgb), tint.a);
                float3 color;
                if (material.x > 0.5) {
                    float vy = clamp((centered.y / max(halfSize.y, 1.0)) * 0.5 + 0.5, 0.0, 1.0);
                    if (material.y > 0.5) {
                        float dome = mix(0.008, 0.0, vy) + 0.003 * smoothstep(0.84, 1.0, vy);
                        color = (vibrant * 0.96 + 0.012 + dome) * (1.0 - material.z);
                    } else {
                        // Clean, uniform luminous body matching iOS 26 (~252 on near-white bg) with
                        // headroom for the razor-thin specular edge.
                        float dome = mix(0.002, -0.002, smoothstep(0.45, 0.92, vy));
                        color = (vibrant * 0.986 + 0.008 + dome) * (1.0 - material.z);
                    }
                } else if (isLarge > 0.5) {
                    if (material.y > 0.5) {
                        float transmission = mix(0.84, 0.58, smoothstep(0.18, 0.82, luma));
                        float lift = mix(0.068, 0.012, smoothstep(0.08, 0.55, luma));
                        color = vibrant * transmission + lift;
                    } else {
                        float frost = mix(0.26, 0.10, smoothstep(0.18, 0.85, luma));
                        float lift = mix(0.040, 0.008, smoothstep(0.68, 0.94, luma));
                        color = mix(vibrant, float3(1.0), frost) + lift;
                    }
                } else if (material.y > 0.5) {
                    float transmission = mix(0.92, 0.66, smoothstep(0.18, 0.84, luma));
                    float lift = mix(0.058, 0.012, smoothstep(0.10, 0.60, luma));
                    color = vibrant * transmission + lift;
                } else {
                    // Crystal-clear light glass: nearly transparent over bright surfaces so refracted
                    // detail stays razor sharp, with a subtle adaptive luminous veil over dark imagery.
                    float frost = mix(0.11, 0.02, smoothstep(0.12, 0.82, luma));
                    float lift = mix(0.024, 0.010, smoothstep(0.50, 0.92, luma));
                    color = mix(vibrant, float3(1.0), frost) + lift;
                }

                // Crisp dual-lobe specular rim sits on the outer crystal surface so clearDimming
                // dims transmitted light without dulling reflections. On light glass, keep a
                // razor-thin (~0.55dp) specular rim and suppress broad inner sheen both at rest
                // and during press so buttons never develop a thick white border ring.
                if (inRim) {
                    float2 rawLight = mix(float2(-0.74, -0.67), -fromTouch / pressRadius, response * 0.45);
                    float2 light = rawLight / max(length(rawLight), 0.001);
                    float facing = dot(normal, light);
                    float key = facing > 0.0 ? pow(facing, 2.8) : 0.0;
                    float bounce = facing < 0.0 ? pow(-facing, 2.8) : 0.0;
                    float lineCenter = mix(0.28, 0.42, material.y);
                    float lineWidth = mix(0.55, 0.85, material.y);
                    float rimLine = 1.0 - smoothstep(0.0, lineWidth, abs(depth - lineCenter));
                    float innerSheen = material.y > 0.5
                        ? exp(-depth * 1.10) * smoothstep(0.25, 1.4, depth)
                        : 0.0;
                    float pressRimBoost = 1.0 + pressAmt * (material.y < 0.5 ? 0.15 : 0.45);
                    float vertEdge = abs(normal.y);
                    float baseRim = mix(0.22, 0.14, material.y);
                    float lobeRim = mix(0.46, 0.44, material.y) * (key + bounce);
                    float gleam = (rimLine * (baseRim + 0.14 * vertEdge + 0.14 * pressAmt + lobeRim)
                        + innerSheen * (0.055 + 0.055 * vertEdge + 0.08 * pressAmt + key * 0.20 + bounce * 0.12))
                        * pressRimBoost;
                    float cornerMask = clamp(abs(normal.x * normal.y) * 2.2, 0.0, 1.0);
                    float3 prismTint = mix(
                        float3(1.0),
                        mix(float3(1.08, 1.01, 0.92), float3(0.90, 1.03, 1.12), step(0.0, normal.y)),
                        cornerMask * (0.10 + pressAmt * 0.35)
                    );
                    float gleamScale = material.y > 0.5 ? mix(0.52, 0.28, material.x) : 1.0;
                    color += prismTint * (gleam * gleamScale);
                }
                if (response > 0.0001) {
                    color += response * mix(0.045, 0.062, material.y);
                }

                return half4(half3(clamp(color, 0.0, 1.0) * coverage), half(coverage));
            }
        """
    }
}
