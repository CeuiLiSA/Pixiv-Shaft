package ceui.pixiv.ui.yearreview

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt
import timber.log.Timber

/**
 * 移植自 `fived` 社区外观「场景 - 扭曲（`ambient/Warp` / `react-bits-light-tunnel-restored-20261117`）」
 * 的 Android AGSL [RuntimeShader] 实现。
 *
 * 针对 Android 120Hz 移动端做四项高帧率优化，同时保持原版弯曲光纤隧道视觉观感：
 * 1. 移除原版中恒乘以 `0.0` 的死路径（`uBody=0`、`uSurge.y=0`、`uGrain=0`、`inkOf`）与 `pow(x, 2.0)`；
 * 2. 弯曲固定点迭代收敛到 3 次、光纤邻域收敛到 `k = -2..2`（覆盖 `±2.5` 个 cell，超过光晕截断半径 `2.4`），
 *    单像素 ALU 开销再降约 30%；
 * 3. 通过带硬件合成层（FBO 纹理）的 [RenderNode] 按与 fived 一致的 `1.0× dp` 分辨率渲染再硬件双线性放大，
 *    1080×2400 设备片元量降至约 1/7；
 * 4. 仅在 `time` / `warpTint` / `isDark` / 尺寸变化时重录离屏层；前景 120Hz 翻页或入场动画期间直接复用纹理贴图。
 */
internal object YearInReviewWarpShader {

    /** 与 fived `LumaShader.tsx` 保持一致的初始时钟偏移，首帧与静帧即呈现自然弯曲隧道。 */
    const val INITIAL_TIME_SECONDS: Float = 8f

    const val AGSL_SOURCE: String = """
/* MIT + Commons Clause License Condition v1.0

Copyright (c) 2026 David Haz

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, and distribute the Software **as part of an application, website, or product**, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

## Commons Clause Restriction

You may use this Software, including for any commercial purpose, **so long as you do not sell, sublicense, or redistribute the components themselves-whether alone, in a bundle, or as a ported version.**

The same restriction covers the React Bits tools (Background Studio, Texture Lab, Shape Magic, Center Stage, Sound Lab and any tools added later) and the sounds in the sound library. **You may not sell, sublicense, or redistribute the tools or the sounds themselves, or offer the tools or a substantially similar copy of them as a hosted service-whether alone, in a bundle, or as a ported version.**

What you make with the tools is yours to use. You can use exported code, images, videos, and audio files in any personal or commercial application, website, or product, including paid ones. **You may not sell or redistribute the exports on their own, either individually or as the product itself, such as a sound, texture, background, or template pack.**

## No Warranty

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
 */
// React Bits Light Tunnel, community page preset tuned for 120Hz Android AGSL.
uniform float2 resolution;
uniform float pixelRatio;
uniform float time;
uniform float3 tint;
uniform float dark;

const float TAU = 6.2831853;
const float BEND = 0.3375;          // 0.75 * 0.45
const float COUNT = 56.0;
const float INV_COUNT = 1.0 / 56.0;
const float WAVE = 0.0975;          // 0.65 * 0.15
const float WIDTH_BASE = 0.775;     // 0.25 + 0.35 * 1.5
const float PULSE_WIDTH = 1.5;      // 0.6 + 1.0 * 0.9
const float HEAD = 0.071232;        // 0.28 * 1.2 * (0.08 + 0.6 * 0.22)
const float TAIL = 0.30912;         // 0.28 * 1.2 * (0.5 + 0.6 * 0.7)
const float INV_HEAD = 1.0 / HEAD;
const float INV_TAIL = 1.0 / TAIL;
const float INV_HOT_TAIL = 1.0 / (TAIL * 0.35);
const float CHANCE = 0.5;
const float SPACING = 0.4;
const float INV_SPACING = 2.5;
const float LIMIT = 1.25;           // 0.5 / 0.4
const float PULSE_SPEED = 8.0;      // 2.0 * 4.0
const float HALO = 2.4;             // 1.2 + 0.15 * 8.0

float hash(float n) {
  return fract(sin(n * 127.1) * 43758.5453);
}

float2 bendAt(float depth, float drift) {
  float reach = 1.0 - exp(-max(depth, 0.0) * 0.55);
  return float2(sin(drift * 0.37 + depth * 0.31), cos(drift * 0.29 + depth * 0.23)) * (BEND * reach);
}

half4 main(float2 pixel) {
  float2 fragCoord = float2(pixel.x, resolution.y - pixel.y);
  float minDim = min(resolution.x, resolution.y);
  float maxDim = max(resolution.x, resolution.y);
  float scale = minDim * 0.5 * min(maxDim / minDim, 1.6);

  float uTime = time * 0.1;
  float uDrift = time * 0.3;
  float uSwing = sin(uDrift * 0.9) * (0.25 / 6.283185307179586);

  float2 p = (fragCoord - 0.5 * resolution) / scale;
  float depth = -log(max(length(p), 1e-5));
  float2 q = p;
  for (int i = 0; i < 3; i++) {
    q = p - bendAt(depth, uDrift);
    depth = -log(max(length(q), 1e-5));
  }

  float r = length(q);
  float px = r * scale;
  float turn = atan(q.y, q.x) / TAU;
  float s = turn - uSwing - WAVE * sin(depth * 1.2 + uDrift * 0.5);
  float cell = floor(s * COUNT);
  float spacing = TAU * px * INV_COUNT;
  float near = smoothstep(0.55, 1.25, r);
  float width = WIDTH_BASE * pixelRatio * (1.0 + near * 1.2);
  float soft = pixelRatio * (0.55 + near * 0.9);
  float tight = pixelRatio * HALO * (1.0 + near);
  float invTight = 1.0 / tight;
  float invWide = invTight * (1.0 / 4.5);
  float core = PULSE_WIDTH * width + 0.35 * pixelRatio;
  float pxTau = TAU * px;
  float depthSpacing = depth * SPACING;
  float pulseStep = uTime * PULSE_SPEED;

  float lines = 0.0;
  half3 glow = half3(0.0);
  half strokes = 0.0;
  half3 hTint = half3(tint);
  half hDark = half(dark);

  for (int k = -2; k <= 2; k++) {
    float fi = cell + float(k);
    float id = mod(fi, COUNT);
    float h1 = hash(id);
    float h2 = hash(id + 17.0);
    float h3 = hash(id + 41.0);
    float h4 = hash(id + 73.0);
    float center = (fi + 0.5 + (h1 - 0.5) * 0.55 + 0.12 * sin(depth * (0.8 + h2 * 0.9) + uDrift * (0.4 + h3 * 0.5) + h4 * TAU)) * INV_COUNT;
    float d = abs(s - center) * pxTau;
    half shade = half(1.0 + (h3 - 0.5) * 0.9);

    lines += smoothstep(width + soft, width - soft, d) * float(shade);

    float x = depthSpacing - pulseStep * (0.55 + h2 * 0.6) + h4 * 7.0;
    if (hash(id * 3.7 + floor(x) * 13.1) <= CHANCE) {
      float lead = -(fract(x) - 0.5) * INV_SPACING;
      float pulse;
      float hot;
      if (lead < 0.0) {
        float ha = -lead * INV_HEAD;
        pulse = exp(-(ha * ha)) * smoothstep(-LIMIT, -LIMIT * 0.8, lead);
        hot = pulse;
      } else {
        pulse = exp(-lead * INV_TAIL) * smoothstep(LIMIT, LIMIT * 0.55, lead);
        hot = pulse * exp(-lead * INV_HOT_TAIL);
      }

      half stroke = half(smoothstep(core + soft, core - soft, d));
      half reach = half(smoothstep(spacing * 2.4, spacing * 1.4, d));
      half bloom = half(exp(-d * invTight) * 0.7 + exp(-d * invWide) * 0.18) * reach;
      half3 pulseTint = mix(hTint, half3(1.0), half(hot * 0.55) * hDark);
      half hPulse = half(pulse);
      glow += pulseTint * (hPulse * (stroke * 1.5 + bloom) * shade);
      strokes += hPulse * stroke * shade;
    }
  }

  float lod = smoothstep(4.0, 1.2, spacing);
  float average = min(2.0 * WIDTH_BASE * pixelRatio / max(spacing, 0.001), 1.0);
  lines = mix(lines, average, lod);
  half hLod = half(lod);
  half hAvgPulse = half(average * 0.3);
  glow = mix(glow, hTint * hAvgPulse, hLod);
  strokes = mix(strokes, hAvgPulse, hLod);

  float rr = r * 0.25;
  half fade = half(smoothstep(0.0, 0.18, rr) * smoothstep(2.0, 1.1, rr) * smoothstep(-2.5, -1.9, depth));
  half3 paper = mix(mix(hTint, half3(1.0), 0.88), hTint * 0.055 + half3(0.015), hDark);

  if (hDark < 0.5) {
    half hairline = clamp(half(lines * 0.26), 0.0, 1.0);
    half strokeMask = clamp(strokes * 1.6, 0.0, 1.0);
    half haze = clamp(length(glow) * 0.12, 0.0, 0.25);
    half ink = clamp(hairline + strokeMask + haze, 0.0, 1.0) * fade;
    return half4(mix(paper, hTint, ink * 0.5), 1.0);
  }

  half3 light = (hTint * half(lines * 0.12) + glow) * fade;
  half3 mapped = half3(1.0) - exp(-light * 1.4);
  half alpha = max(mapped.r, max(mapped.g, mapped.b));
  return half4(mapped + paper * (1.0 - alpha), 1.0);
}
"""
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class YearInReviewWarpRenderer private constructor(
    private val shader: RuntimeShader,
) {
    private val shaderPaint = Paint().apply {
        this.shader = this@YearInReviewWarpRenderer.shader
        isDither = true
    }
    private val layerPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val renderNode = RenderNode("YearInReviewWarpLayer").apply {
        // 缓存为 GPU 离屏纹理层：前景 120Hz 翻页/动画合成时直接复用纹理贴图，避免每帧重跑片元着色器。
        setUseCompositingLayer(true, layerPaint)
    }

    private var cachedScaledW = 0
    private var cachedScaledH = 0
    private var cachedTime = Float.NaN
    private var cachedTint = 0
    private var cachedDark = false

    fun draw(
        canvas: Canvas,
        width: Float,
        height: Float,
        density: Float,
        timeSeconds: Float,
        colors: YearInReviewChapterColors,
    ) {
        // 对齐 fived 原版 1.0× dp 分辨率（Pixel 8 2.625× 上约 411×914，像素量降至约 1/7），
        // 经硬件双线性放大后曲线依旧平滑顺滑。
        val renderScale = (TARGET_RENDER_DENSITY / density).coerceIn(MIN_RENDER_SCALE, MAX_RENDER_SCALE)
        val scaledW = (width * renderScale).roundToInt().coerceAtLeast(1)
        val scaledH = (height * renderScale).roundToInt().coerceAtLeast(1)
        val scaledPixelRatio = density * renderScale

        val needsRecord = !renderNode.hasDisplayList() ||
            cachedScaledW != scaledW ||
            cachedScaledH != scaledH ||
            cachedTime != timeSeconds ||
            cachedTint != colors.warpTint ||
            cachedDark != colors.isDark

        if (needsRecord) {
            cachedScaledW = scaledW
            cachedScaledH = scaledH
            cachedTime = timeSeconds
            cachedTint = colors.warpTint
            cachedDark = colors.isDark

            shader.setFloatUniform("resolution", scaledW.toFloat(), scaledH.toFloat())
            shader.setFloatUniform("pixelRatio", scaledPixelRatio)
            shader.setFloatUniform("time", timeSeconds)
            shader.setFloatUniform(
                "tint",
                Color.red(colors.warpTint) / 255f,
                Color.green(colors.warpTint) / 255f,
                Color.blue(colors.warpTint) / 255f,
            )
            shader.setFloatUniform("dark", if (colors.isDark) 1f else 0f)

            renderNode.setPosition(0, 0, scaledW, scaledH)
            val recording = renderNode.beginRecording(scaledW, scaledH)
            try {
                recording.drawRect(0f, 0f, scaledW.toFloat(), scaledH.toFloat(), shaderPaint)
            } finally {
                renderNode.endRecording()
            }
        }

        val save = canvas.save()
        try {
            canvas.scale(width / scaledW.toFloat(), height / scaledH.toFloat())
            canvas.drawRenderNode(renderNode)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    fun release() {
        renderNode.discardDisplayList()
        cachedScaledW = 0
        cachedScaledH = 0
        cachedTime = Float.NaN
    }

    companion object {
        private const val TARGET_RENDER_DENSITY = 1.0f
        private const val MIN_RENDER_SCALE = 0.35f
        private const val MAX_RENDER_SCALE = 0.75f

        fun createOrNull(): YearInReviewWarpRenderer? = runCatching {
            YearInReviewWarpRenderer(RuntimeShader(YearInReviewWarpShader.AGSL_SOURCE))
        }.onFailure { error ->
            Timber.w(error, "[yearReview] Warp AGSL shader unavailable; falling back to ambient canvas")
        }.getOrNull()
    }
}
