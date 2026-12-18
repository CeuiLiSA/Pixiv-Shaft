package ceui.lisa.transformer

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.pixiv.witstudio.theme.motionEnabled
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import timber.log.Timber

/**
 * 移植自 React Bits `MorphSlider`（`https://reactbits.dev/components/morph-slider`，默认 `melt` 模式）
 * 的 Android [ViewPager.PageTransformer]，用于插画一级详情页 [ceui.lisa.activities.VActivity] 的左右切页。
 *
 * 视觉与合成策略：
 * - 两页在视口内原位叠加（`translationX = -width * position`），左页 `L` 居底（`translationZ = 0`）、
 *   右页 `R` 居顶（`translationZ = 1`）。
 * - Android 13+（API 33+）：使用 AGSL [RuntimeShader] 对两页实时施加反向 fbm 流体位移、峰值 RGB
 *   色散（chromatic aberration）与微弱暗角，并由顶层页输出预乘 alpha 的有机噪声融解遮罩 `m`；
 *   经 HWUI `SRC_OVER` 合成后严格等价于原版双纹理 GLSL 的 `mix(colC, colN, m)`，零底色漏透。
 * - Android 12（API 31–32）：无 AGSL，降级为原位峰值微模糊（[RenderEffect.createBlurEffect]）+
 *   smoothstep 交叉融解与轻微呼吸缩放。
 * - Android 7–11（API 24–30）及减少动态效果（`!motionEnabled()`）：纯原位 smoothstep 融解，
 *   保持零崩溃、零离屏误拦截触摸。
 * - 静止态与离屏页立即清空 [RenderEffect] 与 Z 偏移，保证静止看图 100% 锐利且零额外 GPU 开销。
 */
class MorphSliderPageTransformer @JvmOverloads constructor(
    @ColorInt private val backdropColor: Int,
    private val isNightMode: Boolean,
    private val intensity: Float = DEFAULT_INTENSITY,
    private val noiseScale: Float = DEFAULT_SCALE,
    private val aberration: Float = DEFAULT_ABERRATION,
    private val motionEnabledProvider: () -> Boolean = ::motionEnabled,
    private val uptimeMillisProvider: () -> Long = SystemClock::uptimeMillis,
) : ViewPager.PageTransformer {

    private val startUptimeMs: Long = uptimeMillisProvider()
    private val viewsWithEffect: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    private var attachedPager: ViewPager? = null
    private var pageChangeListener: ViewPager.OnPageChangeListener? = null
    private var detached: Boolean = false

    private var currentPairIndex: Int = 0
    private var framePhase: Float = 0f
    private var hasScrollPhase: Boolean = false

    private var agslShader: Any? = null
    private var agslUnavailable: Boolean = false
    private var blurUnavailable: Boolean = false

    private val backdropR: Float = Color.red(backdropColor) / 255f
    private val backdropG: Float = Color.green(backdropColor) / 255f
    private val backdropB: Float = Color.blue(backdropColor) / 255f
    private val vignetteStrength: Float =
        if (isNightMode) DARK_VIGNETTE_STRENGTH else LIGHT_VIGNETTE_STRENGTH

    override fun transformPage(page: View, position: Float) {
        if (detached) {
            resetPage(page, isRestingCurrent = true)
            return
        }
        if (!position.isFinite()) {
            resetPage(page, isRestingCurrent = false)
            return
        }

        val width = page.width
        val height = page.height
        if (width < MIN_SHADER_DIM_PX || height < MIN_SHADER_DIM_PX) {
            resetPage(page, isRestingCurrent = false)
            return
        }

        // 用亚像素位移（< 0.25px）判定静止/离屏边界，避免按固定比例阈值在高分屏和平板上
        // 过早清零 translationX 造成起滑与停帧 1–3px 横向跳动。
        val restEpsilon = SUBPIXEL_REST_PX / width.toFloat()
        val absPos = abs(position)
        if (absPos <= restEpsilon) {
            resetPage(page, isRestingCurrent = true)
            return
        }
        if (absPos >= 1f - restEpsilon) {
            resetPage(page, isRestingCurrent = false)
            return
        }

        val isTopRightPage = position > 0f
        // progress = 0 表示左页完全显示，progress = 1 表示右页完全显示；左滑 0→1，右滑 1→0，中途折返完全连续。
        val progress = (if (isTopRightPage) 1f - position else -position).coerceIn(0f, 1f)
        val motion = motionEnabledProvider()

        page.translationX = -width * position
        page.translationY = 0f
        page.translationZ = if (isTopRightPage) TOP_PAGE_TRANSLATION_Z else 0f

        if (!motion) {
            applyReducedMotion(page, isTopRightPage, progress)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !agslUnavailable) {
            if (applyAgslMorph(page, width, height, isTopRightPage, progress)) {
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !blurUnavailable) {
            if (applyBlurMorphFallback(page, width, height, isTopRightPage, progress)) {
                return
            }
        }

        applyCrossfadeScaleFallback(page, width, height, isTopRightPage, progress)
    }

    /** 由绑定的 [ViewPager.OnPageChangeListener.onPageScrolled] 同步当前过渡页对的相位，保证左右两页同帧噪声场逐像素对齐。 */
    @VisibleForTesting
    internal fun updateScrollPhase(leftPageIndex: Int) {
        currentPairIndex = leftPageIndex.coerceAtLeast(0)
        framePhase = computePhase(currentPairIndex)
        hasScrollPhase = true
    }

    /** 滑动彻底静止时清扫全部子页状态，兜底 ViewPager 亚像素停帧未触发精确 `0f` 回调的场景。 */
    @VisibleForTesting
    internal fun onScrollIdle() {
        val pager = attachedPager ?: return
        val expectedLeft = pager.scrollX + pager.paddingLeft
        for (i in 0 until pager.childCount) {
            val child = pager.getChildAt(i) ?: continue
            val lp = child.layoutParams as? ViewPager.LayoutParams
            if (lp?.isDecor == true) continue
            val isRestingCurrent = abs(child.left - expectedLeft) <= 1
            resetPage(child, isRestingCurrent)
        }
    }

    /**
     * 解绑监听器并清空子页残留效果（在 Activity `onDestroy` 调用）。
     * 刻意不调用 `setPageTransformer(false, null)`：ViewPager 内部在 transformer 变更时会触发
     * `populate()`，销毁阶段可能撞上已销毁的 FragmentManager。
     */
    fun detach() {
        if (detached) return
        detached = true
        val pager = attachedPager
        val listener = pageChangeListener
        if (pager != null) {
            if (listener != null) {
                pager.removeOnPageChangeListener(listener)
            }
            for (i in 0 until pager.childCount) {
                val child = pager.getChildAt(i) ?: continue
                clearEffect(child)
                child.translationX = 0f
                child.translationY = 0f
                child.translationZ = 0f
                child.scaleX = 1f
                child.scaleY = 1f
                child.alpha = 1f
            }
        }
        attachedPager = null
        pageChangeListener = null
        agslShader = null
        viewsWithEffect.clear()
    }

    private fun computePhase(pairIndex: Int): Float {
        val elapsedSec = ((uptimeMillisProvider() - startUptimeMs).coerceAtLeast(0L) / 1000f) % PHASE_WRAP_SECONDS
        val pairSeed = (pairIndex * PAIR_SEED_STEP) % PAIR_SEED_MODULO
        return pairSeed + elapsedSec * TIME_DRIFT_SPEED
    }

    private fun currentPhase(): Float =
        if (hasScrollPhase) framePhase else computePhase(currentPairIndex)

    private fun resetPage(page: View, isRestingCurrent: Boolean) {
        clearEffect(page)
        page.translationX = 0f
        page.translationY = 0f
        page.translationZ = 0f
        page.scaleX = 1f
        page.scaleY = 1f
        page.alpha = if (isRestingCurrent) 1f else 0f
    }

    private fun applyReducedMotion(page: View, isTopRightPage: Boolean, progress: Float) {
        clearEffect(page)
        page.scaleX = 1f
        page.scaleY = 1f
        page.alpha = if (isTopRightPage) smoothstep(progress) else 1f
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyAgslMorph(
        page: View,
        width: Int,
        height: Int,
        isTopRightPage: Boolean,
        progress: Float,
    ): Boolean {
        val shader = ensureAgslShader() ?: return false
        return runCatching {
            shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat())
            shader.setFloatUniform("uProgress", progress)
            shader.setFloatUniform("uRole", if (isTopRightPage) 1f else 0f)
            shader.setFloatUniform("uPhase", currentPhase())
            shader.setFloatUniform("uIntensity", intensity)
            shader.setFloatUniform("uScale", noiseScale)
            shader.setFloatUniform("uAberration", aberration)
            shader.setFloatUniform("uVignette", vignetteStrength)
            shader.setFloatUniform("uOverlay", OVERLAY_R, OVERLAY_G, OVERLAY_B)
            shader.setFloatUniform("uBackdrop", backdropR, backdropG, backdropB)

            val effect = RenderEffect.createRuntimeShaderEffect(shader, CONTENT_SHADER_UNIFORM)
            page.scaleX = 1f
            page.scaleY = 1f
            page.alpha = 1f
            page.setRenderEffect(effect)
            viewsWithEffect.add(page)
            true
        }.onFailure { error ->
            agslUnavailable = true
            agslShader = null
            Timber.w(error, "[morphSlider] AGSL RenderEffect failed; falling back")
        }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun ensureAgslShader(): RuntimeShader? {
        (agslShader as? RuntimeShader)?.let { return it }
        if (agslUnavailable) return null
        return runCatching {
            RuntimeShader(AGSL_SOURCE).also { agslShader = it }
        }.onFailure { error ->
            agslUnavailable = true
            Timber.w(error, "[morphSlider] AGSL RuntimeShader unavailable; falling back")
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyBlurMorphFallback(
        page: View,
        width: Int,
        height: Int,
        isTopRightPage: Boolean,
        progress: Float,
    ): Boolean = runCatching {
        val env = sin(progress * PI).toFloat().coerceIn(0f, 1f)
        val density = page.resources.displayMetrics.density.coerceAtLeast(1f)
        val blurPx = env * density * FALLBACK_MAX_BLUR_DP
        if (blurPx >= MIN_BLUR_PX) {
            page.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
            viewsWithEffect.add(page)
        } else {
            clearEffect(page)
        }
        applyFallbackAlphaAndScale(page, width, height, isTopRightPage, progress)
        true
    }.onFailure { error ->
        blurUnavailable = true
        clearEffect(page)
        Timber.w(error, "[morphSlider] Blur RenderEffect fallback failed; using crossfade")
    }.getOrDefault(false)

    private fun applyCrossfadeScaleFallback(
        page: View,
        width: Int,
        height: Int,
        isTopRightPage: Boolean,
        progress: Float,
    ) {
        clearEffect(page)
        applyFallbackAlphaAndScale(page, width, height, isTopRightPage, progress)
    }

    private fun applyFallbackAlphaAndScale(
        page: View,
        width: Int,
        height: Int,
        isTopRightPage: Boolean,
        progress: Float,
    ) {
        val scale = if (isTopRightPage) {
            1f + FALLBACK_SCALE_BOOST * (1f - progress)
        } else {
            1f + FALLBACK_SCALE_BOOST * progress
        }
        page.pivotX = width * 0.5f
        page.pivotY = height * 0.5f
        page.scaleX = scale
        page.scaleY = scale
        page.alpha = if (isTopRightPage) smoothstep(progress) else 1f
    }

    private fun clearEffect(page: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && viewsWithEffect.remove(page)) {
            page.setRenderEffect(null)
        }
    }

    private fun bind(viewPager: ViewPager) {
        attachedPager = viewPager
        val listener = object : ViewPager.OnPageChangeListener {
            override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                if (!detached) {
                    updateScrollPhase(position)
                }
            }

            override fun onPageSelected(position: Int) = Unit

            override fun onPageScrollStateChanged(state: Int) {
                if (!detached && state == ViewPager.SCROLL_STATE_IDLE) {
                    onScrollIdle()
                }
            }
        }
        pageChangeListener = listener
        // API 31+ 下 RenderEffect 自身只为活动中的两页分配离屏 FBO，显式传 LAYER_TYPE_NONE 避免
        // ViewPager 给全部三页额外叠加重复的硬件离屏层；API 24-30 用 HARDWARE 避免 alpha 融解透底。
        val layerType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            View.LAYER_TYPE_NONE
        } else {
            View.LAYER_TYPE_HARDWARE
        }
        viewPager.setPageTransformer(false, this, layerType)
        viewPager.addOnPageChangeListener(listener)
    }

    companion object {
        internal const val SUBPIXEL_REST_PX: Float = 0.25f
        internal const val TOP_PAGE_TRANSLATION_Z: Float = 1f
        internal const val DEFAULT_INTENSITY: Float = 0.55f
        internal const val DEFAULT_SCALE: Float = 2.4f
        internal const val DEFAULT_ABERRATION: Float = 0.35f

        private const val MIN_SHADER_DIM_PX: Int = 2
        private const val MIN_BLUR_PX: Float = 0.5f
        private const val FALLBACK_MAX_BLUR_DP: Float = 9f
        private const val FALLBACK_SCALE_BOOST: Float = 0.03f
        private const val DARK_VIGNETTE_STRENGTH: Float = 0.24f
        private const val LIGHT_VIGNETTE_STRENGTH: Float = 0.10f
        private const val CONTENT_SHADER_UNIFORM: String = "content"

        // #05060A（对齐 React Bits MorphSliderDemo 的 overlayColor 默认值）
        private const val OVERLAY_R: Float = 5f / 255f
        private const val OVERLAY_G: Float = 6f / 255f
        private const val OVERLAY_B: Float = 10f / 255f

        private const val PAIR_SEED_STEP: Float = 3.17f
        private const val PAIR_SEED_MODULO: Float = 97f
        private const val PHASE_WRAP_SECONDS: Float = 3600f
        private const val TIME_DRIFT_SPEED: Float = 0.03f

        @JvmStatic
        fun attachTo(viewPager: ViewPager): MorphSliderPageTransformer {
            val context = viewPager.context
            val backdropColor = ContextCompat.getColor(context, R.color.v3_bg)
            val isNightMode =
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            return MorphSliderPageTransformer(
                backdropColor = backdropColor,
                isNightMode = isNightMode,
            ).also { it.bind(viewPager) }
        }

        internal fun smoothstep(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        internal const val AGSL_SOURCE: String = """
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

## No Warranty

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
 */
// React Bits MorphSlider (melt transition), tuned for 120Hz Android AGSL ViewPager compositing.
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform float uRole;
uniform float uPhase;
uniform float uIntensity;
uniform float uScale;
uniform float uAberration;
uniform float uVignette;
uniform float3 uOverlay;
uniform float3 uBackdrop;

const float PI = 3.14159265359;
const float MELT_EDGE = 0.15;
const float SWEEP_BIAS = 0.15;

float hash21(float2 p) {
  float3 p3 = fract(float3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

float noise(float2 p) {
  float2 i = floor(p);
  float2 f = fract(p);
  float2 u = f * f * (3.0 - 2.0 * f);
  float a = hash21(i);
  float b = hash21(i + float2(1.0, 0.0));
  float c = hash21(i + float2(0.0, 1.0));
  float d = hash21(i + float2(1.0, 1.0));
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(float2 p) {
  float v = 0.0;
  float a = 0.5;
  for (int i = 0; i < 4; i++) {
    v += a * noise(p);
    p *= 2.0;
    a *= 0.5;
  }
  return v * (1.0 / 0.9375);
}

half3 sampleRgb(float2 coord, float2 maxCoord) {
  float2 c = clamp(coord, float2(0.5), maxCoord);
  half4 s = content.eval(c);
  return s.rgb + half3(uBackdrop) * (half(1.0) - s.a);
}

half4 main(float2 fragCoord) {
  float p = clamp(uProgress, 0.0, 1.0);
  float env = sin(p * PI);
  float2 safeRes = max(uResolution, float2(1.0));
  float2 maxCoord = max(safeRes - float2(0.5), float2(0.5));
  float2 uv = fragCoord / safeRes;
  float minDim = min(safeRes.x, safeRes.y);
  float2 isoUv = fragCoord / max(minDim, 1.0);

  float nn = fbm(isoUv * uScale + uPhase);
  float field = mix(nn, 1.0 - uv.x, SWEEP_BIAS);
  float pMapped = mix(-MELT_EDGE, 1.0 + MELT_EDGE, p);
  float m = smoothstep(field - MELT_EDGE, field + MELT_EDGE, pMapped);

  if (uRole > 0.5 && m <= 0.0005) {
    return half4(0.0);
  }

  float warp = fbm(isoUv * (uScale * 1.7) - uPhase * 0.67);
  float2 g = float2(nn, warp) - 0.5;
  float dispFactor = uRole > 0.5 ? -(1.0 - p) : p;
  float2 samplePos = fragCoord + g * (minDim * uIntensity * 0.5 * dispFactor);

  float caPx = uAberration * env * 0.03 * minDim;
  half3 col;
  if (caPx > 0.25) {
    col = half3(
      sampleRgb(samplePos + float2(caPx, 0.0), maxCoord).r,
      sampleRgb(samplePos, maxCoord).g,
      sampleRgb(samplePos - float2(caPx, 0.0), maxCoord).b
    );
  } else {
    col = sampleRgb(samplePos, maxCoord);
  }

  if (uVignette > 0.001 && env > 0.001) {
    float vig = 1.0 - smoothstep(0.25, 1.25, length(uv - 0.5));
    col = mix(col, half3(uOverlay), half((1.0 - vig) * uVignette * env));
  }

  if (uRole > 0.5) {
    half hm = half(m);
    return half4(col * hm, hm);
  }
  return half4(col, half(1.0));
}
"""
    }
}
