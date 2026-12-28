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
import ceui.lisa.activities.Shaft
import ceui.pixiv.witstudio.theme.motionEnabled
import java.util.Collections
import java.util.EnumMap
import java.util.EnumSet
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import timber.log.Timber

/**
 * 插画一级详情页（[ceui.lisa.activities.VActivity]）的多风格 GPU Shader 左右翻页转场引擎。
 *
 * 视觉与合成策略：
 * - 非 [IllustDetailTransitionStyle.NONE] 模式下，两页在视口内原位叠加（`translationX = -width * position`），
 *   按风格设定的层序（默认右页居顶，[IllustDetailTransitionStyle.PAGE_CURL] 左页居顶）分配 `translationZ`。
 * - Android 13+（API 33+）：按所选风格懒编译并缓存对应 AGSL [RuntimeShader]，单帧内先后为底层页与顶层页
 *   快照 uniform 并挂到 `RenderEffect`，经 HWUI `SRC_OVER` 完成零底色漏透的双页合成。
 * - Android 12（API 31–32）：无 AGSL，自动降级为原位峰值微模糊（[RenderEffect.createBlurEffect]）+
 *   smoothstep 交叉融解与轻微呼吸缩放。
 * - Android 7–11（API 24–30）及系统减少动态效果（`!motionEnabled()`）：纯原位 smoothstep 融解，
 *   零崩溃、零离屏误拦截触摸。
 * - 静止态与离屏页立即清空 [RenderEffect] 与 Z 偏移，保证静止看图 100% 锐利且零额外 GPU 开销。
 */
class IllustDetailPageTransformer @JvmOverloads constructor(
    @ColorInt private val backdropColor: Int,
    private val isNightMode: Boolean,
    initialStyle: IllustDetailTransitionStyle = IllustDetailTransitionStyle.DEFAULT,
    private val intensity: Float = DEFAULT_INTENSITY,
    private val noiseScale: Float = DEFAULT_SCALE,
    private val aberration: Float = DEFAULT_ABERRATION,
    private val motionEnabledProvider: () -> Boolean = ::motionEnabled,
    private val uptimeMillisProvider: () -> Long = SystemClock::uptimeMillis,
) : ViewPager.PageTransformer {

    var style: IllustDetailTransitionStyle = initialStyle
        private set

    private val startUptimeMs: Long = uptimeMillisProvider()
    private val viewsWithEffect: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    private var attachedPager: ViewPager? = null
    private var pageChangeListener: ViewPager.OnPageChangeListener? = null
    private var detached: Boolean = false

    private var currentPairIndex: Int = 0
    private var framePhase: Float = 0f
    private var hasScrollPhase: Boolean = false

    private val shaderCache: EnumMap<IllustDetailTransitionStyle, Any> =
        EnumMap(IllustDetailTransitionStyle::class.java)
    private val unavailableStyles: EnumSet<IllustDetailTransitionStyle> =
        EnumSet.noneOf(IllustDetailTransitionStyle::class.java)
    private var blurUnavailable: Boolean = false

    private val backdropR: Float = Color.red(backdropColor) / 255f
    private val backdropG: Float = Color.green(backdropColor) / 255f
    private val backdropB: Float = Color.blue(backdropColor) / 255f
    private val vignetteStrength: Float =
        if (isNightMode) DARK_VIGNETTE_STRENGTH else LIGHT_VIGNETTE_STRENGTH
    private val darkFloat: Float = if (isNightMode) 1f else 0f

    /**
     * 切换当前生效的翻页风格（可在 `VActivity.onResume()` 无缝热切，无需再次调用 `setPageTransformer`）。
     * 切换后会立即清理所有子页的残留变换，避免跨风格残留 `alpha` / `RenderEffect`。
     */
    fun setStyle(newStyle: IllustDetailTransitionStyle) {
        if (detached || style == newStyle) return
        style = newStyle
        clearAllChildrenForStyleChange()
    }

    override fun transformPage(page: View, position: Float) {
        if (detached) {
            resetPage(page, isRestingCurrent = true)
            return
        }
        val activeStyle = style
        if (!activeStyle.usesShader) {
            resetPageForNativeSlide(page)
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

        val isRightPage = position > 0f
        // progress = 0 表示左页完全显示，progress = 1 表示右页完全显示；左滑 0→1，右滑 1→0，中途折返完全连续。
        val progress = (if (isRightPage) 1f - position else -position).coerceIn(0f, 1f)
        val isTopPage = if (activeStyle.leftOnTop) !isRightPage else isRightPage
        val motion = motionEnabledProvider()

        page.translationX = -width * position
        page.translationY = 0f
        page.translationZ = if (isTopPage) TOP_PAGE_TRANSLATION_Z else 0f

        if (!motion) {
            applyReducedMotion(page, activeStyle, isTopPage, progress)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && activeStyle !in unavailableStyles) {
            if (applyAgslTransition(page, activeStyle, width, height, isTopPage, progress)) {
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !blurUnavailable) {
            if (applyBlurFallback(page, activeStyle, width, height, isTopPage, progress)) {
                return
            }
        }

        applyCrossfadeScaleFallback(page, activeStyle, width, height, isTopPage, progress)
    }

    /** 由绑定的 [ViewPager.OnPageChangeListener.onPageScrolled] 同步当前过渡页对的相位，保证左右两页同帧场逐像素对齐。 */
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
        val nativeSlide = !style.usesShader
        val expectedLeft = pager.scrollX + pager.paddingLeft
        for (i in 0 until pager.childCount) {
            val child = pager.getChildAt(i) ?: continue
            val lp = child.layoutParams as? ViewPager.LayoutParams
            if (lp?.isDecor == true) continue
            if (nativeSlide) {
                resetPageForNativeSlide(child)
            } else {
                val isRestingCurrent = abs(child.left - expectedLeft) <= 1
                resetPage(child, isRestingCurrent)
            }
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
                resetPageForNativeSlide(child)
            }
        }
        attachedPager = null
        pageChangeListener = null
        shaderCache.clear()
        unavailableStyles.clear()
        viewsWithEffect.clear()
    }

    private fun clearAllChildrenForStyleChange() {
        val pager = attachedPager ?: return
        val nativeSlide = !style.usesShader
        val expectedLeft = pager.scrollX + pager.paddingLeft
        val clientWidth = pager.width - pager.paddingLeft - pager.paddingRight
        for (i in 0 until pager.childCount) {
            val child = pager.getChildAt(i) ?: continue
            val lp = child.layoutParams as? ViewPager.LayoutParams
            if (lp?.isDecor == true) continue
            if (nativeSlide) {
                resetPageForNativeSlide(child)
            } else if (clientWidth > 0 && child.width >= MIN_SHADER_DIM_PX && child.height >= MIN_SHADER_DIM_PX) {
                // 静止态下 position 精确为 0 / ±1 会自动走 resetPage；滑动或回弹中热切风格时
                // 立即按当前偏移以新风格重绘，避免把正在显示的两页同时置 alpha = 0 闪黑屏。
                clearEffect(child)
                val position = (child.left - expectedLeft).toFloat() / clientWidth.toFloat()
                transformPage(child, position)
            } else {
                val isRestingCurrent = abs(child.left - expectedLeft) <= 1
                resetPage(child, isRestingCurrent)
            }
        }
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

    private fun resetPageForNativeSlide(page: View) {
        clearEffect(page)
        page.translationX = 0f
        page.translationY = 0f
        page.translationZ = 0f
        page.scaleX = 1f
        page.scaleY = 1f
        page.alpha = 1f
    }

    private fun applyReducedMotion(
        page: View,
        activeStyle: IllustDetailTransitionStyle,
        isTopPage: Boolean,
        progress: Float,
    ) {
        clearEffect(page)
        page.scaleX = 1f
        page.scaleY = 1f
        page.alpha = if (isTopPage) computeTopCrossfadeAlpha(activeStyle, progress) else 1f
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyAgslTransition(
        page: View,
        activeStyle: IllustDetailTransitionStyle,
        width: Int,
        height: Int,
        isTopPage: Boolean,
        progress: Float,
    ): Boolean {
        val shader = ensureAgslShader(activeStyle) ?: return false
        return runCatching {
            bindUniforms(shader, activeStyle, width, height, isTopPage, progress)
            val effect = RenderEffect.createRuntimeShaderEffect(shader, CONTENT_SHADER_UNIFORM)
            page.scaleX = 1f
            page.scaleY = 1f
            page.alpha = 1f
            page.setRenderEffect(effect)
            viewsWithEffect.add(page)
            true
        }.onFailure { error ->
            unavailableStyles.add(activeStyle)
            shaderCache.remove(activeStyle)
            Timber.w(error, "[detailTransition] AGSL RenderEffect failed for %s; falling back", activeStyle)
        }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun bindUniforms(
        shader: RuntimeShader,
        activeStyle: IllustDetailTransitionStyle,
        width: Int,
        height: Int,
        isTopPage: Boolean,
        progress: Float,
    ) {
        shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uProgress", progress)
        shader.setFloatUniform("uRole", if (isTopPage) 1f else 0f)
        shader.setFloatUniform("uPhase", currentPhase())
        shader.setFloatUniform("uBackdrop", backdropR, backdropG, backdropB)

        if (activeStyle == IllustDetailTransitionStyle.MELT) {
            shader.setFloatUniform("uIntensity", intensity)
            shader.setFloatUniform("uScale", noiseScale)
            shader.setFloatUniform("uAberration", aberration)
            shader.setFloatUniform("uVignette", vignetteStrength)
            shader.setFloatUniform("uOverlay", OVERLAY_R, OVERLAY_G, OVERLAY_B)
        } else {
            shader.setFloatUniform("uDark", darkFloat)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun ensureAgslShader(activeStyle: IllustDetailTransitionStyle): RuntimeShader? {
        (shaderCache[activeStyle] as? RuntimeShader)?.let { return it }
        if (activeStyle in unavailableStyles) return null
        val source = IllustDetailShaders.sourceFor(activeStyle) ?: return null
        return runCatching {
            RuntimeShader(source).also { shaderCache[activeStyle] = it }
        }.onFailure { error ->
            unavailableStyles.add(activeStyle)
            Timber.w(error, "[detailTransition] AGSL RuntimeShader unavailable for %s; falling back", activeStyle)
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyBlurFallback(
        page: View,
        activeStyle: IllustDetailTransitionStyle,
        width: Int,
        height: Int,
        isTopPage: Boolean,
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
        applyFallbackAlphaAndScale(page, activeStyle, width, height, isTopPage, progress)
        true
    }.onFailure { error ->
        blurUnavailable = true
        clearEffect(page)
        Timber.w(error, "[detailTransition] Blur RenderEffect fallback failed; using crossfade")
    }.getOrDefault(false)

    private fun applyCrossfadeScaleFallback(
        page: View,
        activeStyle: IllustDetailTransitionStyle,
        width: Int,
        height: Int,
        isTopPage: Boolean,
        progress: Float,
    ) {
        clearEffect(page)
        applyFallbackAlphaAndScale(page, activeStyle, width, height, isTopPage, progress)
    }

    private fun applyFallbackAlphaAndScale(
        page: View,
        activeStyle: IllustDetailTransitionStyle,
        width: Int,
        height: Int,
        isTopPage: Boolean,
        progress: Float,
    ) {
        val isRightPage = if (activeStyle.leftOnTop) !isTopPage else isTopPage
        val scale = if (isRightPage) {
            1f + FALLBACK_SCALE_BOOST * (1f - progress)
        } else {
            1f + FALLBACK_SCALE_BOOST * progress
        }
        page.pivotX = width * 0.5f
        page.pivotY = height * 0.5f
        page.scaleX = scale
        page.scaleY = scale
        page.alpha = if (isTopPage) computeTopCrossfadeAlpha(activeStyle, progress) else 1f
    }

    private fun computeTopCrossfadeAlpha(
        activeStyle: IllustDetailTransitionStyle,
        progress: Float,
    ): Float {
        val s = smoothstep(progress)
        return if (activeStyle.leftOnTop) 1f - s else s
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
        @JvmOverloads
        fun attachTo(
            viewPager: ViewPager,
            style: IllustDetailTransitionStyle = currentConfiguredStyle(),
        ): IllustDetailPageTransformer {
            val context = viewPager.context
            val backdropColor = ContextCompat.getColor(context, R.color.v3_bg)
            val isNightMode =
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            return IllustDetailPageTransformer(
                backdropColor = backdropColor,
                isNightMode = isNightMode,
                initialStyle = style,
            ).also { it.bind(viewPager) }
        }

        @JvmStatic
        fun currentConfiguredStyle(): IllustDetailTransitionStyle {
            val settings = Shaft.sSettings ?: return IllustDetailTransitionStyle.DEFAULT
            return IllustDetailTransitionStyle.fromId(settings.detailPageTransformerType)
        }

        internal fun smoothstep(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }
    }
}
