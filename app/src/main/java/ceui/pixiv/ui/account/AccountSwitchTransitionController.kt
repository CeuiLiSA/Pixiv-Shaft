package ceui.pixiv.ui.account

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowInsetsControllerCompat
import ceui.lisa.activities.MainActivity
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import timber.log.Timber

/**
 * 账号切换「琉璃光瞳跃迁」两段式动效的纯函数数学与色板推导。
 *
 * 原则：所有曲线均以**线性归一化时间 `t ∈ [0, 1]`** 为输入，采用单一解析光滑曲线（$C^\infty$），
 * 严禁将已缓动进度再次喂给二级缓动，也严禁使用导数跳变的拼接曲线。
 */
internal object AccountSwitchMotionMath {

    const val DEPARTURE_DURATION_MS: Long = 460L
    const val REVEAL_DURATION_MS: Long = 480L
    const val MIN_HOLD_MS: Long = 220L
    const val MAX_HOLD_MS: Long = 520L

    private const val APERTURE_BAND_FRACTION = 0.082f
    private const val APERTURE_OVERSHOOT_BANDS = 1.35f

    fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction

    fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    fun segmentProgress(p: Float, start: Float, end: Float): Float {
        if (end <= start) return if (p >= end) 1f else 0f
        return ((p.coerceIn(0f, 1f) - start) / (end - start)).coerceIn(0f, 1f)
    }

    /**
     * 精确求值单位三次贝塞尔缓动 `y(x)`（`P0=(0,0), P1=(x1,y1), P2=(x2,y2), P3=(1,1)`），
     * 保证任意区间内 $C^\infty$ 光滑、单调递增、零速度断层。
     */
    private fun cubicBezier(t: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val x = t.coerceIn(0f, 1f)
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        // 牛顿迭代求解 B_x(u) = x（6 次迭代精度远高于 1e-6）
        var u = x
        for (i in 0 until 6) {
            val bx = sampleBezier(u, x1, x2) - x
            val dbx = sampleBezierDerivative(u, x1, x2)
            if (kotlin.math.abs(dbx) < 1e-6f) break
            u = (u - bx / dbx).coerceIn(0f, 1f)
        }
        return sampleBezier(u, y1, y2).coerceIn(0f, 1f)
    }

    private fun sampleBezier(u: Float, c1: Float, c2: Float): Float {
        val inv = 1f - u
        return 3f * inv * inv * u * c1 + 3f * inv * u * u * c2 + u * u * u
    }

    private fun sampleBezierDerivative(u: Float, c1: Float, c2: Float): Float {
        val inv = 1f - u
        return 3f * inv * inv * c1 + 6f * inv * u * (c2 - c1) + 3f * u * u * (1f - c2)
    }

    /** 离场光瞳波阵曲线：干净蓄势起跑，丝滑加速扫过全屏并柔和落幕（单一三次贝塞尔，零速度跳变）。 */
    fun departureWaveCurve(t: Float): Float = cubicBezier(t, 0.30f, 0.0f, 0.16f, 1.0f)

    /** 入场光瞳绽放曲线：从头像星环轻盈点亮爆发，宽舒滑过屏幕四角至 100% 锐利静止。 */
    fun revealWaveCurve(t: Float): Float = cubicBezier(t, 0.16f, 1.0f, 0.30f, 1.0f)

    /** 离场段头像从原列表行滑飞至舞台中央的缓动进度（直接输入线性 `rawT`）。 */
    fun avatarFlightProgress(rawT: Float): Float =
        cubicBezier(segmentProgress(rawT, 0.0f, 0.78f), 0.20f, 0.92f, 0.24f, 1.0f)

    /** 头像抵达中央时的极克制阻尼回弹（1.0 → 1.028 → 1.0），赋予物理质感但不晃眼。 */
    fun avatarSettleScale(rawT: Float): Float {
        val seg = segmentProgress(rawT, 0.56f, 1.0f)
        if (seg <= 0f || seg >= 1f) return 1f
        return 1f + 0.032f * sin(seg * PI).toFloat() * exp(-seg * 2.2f)
    }

    /** 离场段名字 / @handle / 切换胶囊的渐现进度（直接输入线性 `rawT`）。 */
    fun departureCaptionAlpha(rawT: Float): Float =
        smoothstep(segmentProgress(rawT, 0.34f, 0.82f))

    /** 离场段头像星环点亮进度（直接输入线性 `rawT`）。 */
    fun departureHaloAlpha(rawT: Float): Float =
        smoothstep(segmentProgress(rawT, 0.06f, 0.60f))

    /** 离场段工作室氛围底光渐现进度。 */
    fun departureStageAlpha(rawT: Float): Float =
        smoothstep(segmentProgress(rawT, 0.24f, 0.90f))

    /** 交接 Hold 期间头像的轻柔呼吸缩放。 */
    fun holdBreatheScale(shaderTimeSec: Float): Float =
        1f + 0.014f * sin(shaderTimeSec * 3.2f)

    /** 入场绽放段头像随光瞳爆发柔和消融的进度（线性 `rawT ∈ [0.02, 0.48]`，~220ms 从容不突兀）。 */
    fun revealEmblemDissolve(rawT: Float): Float =
        smoothstep(segmentProgress(rawT, 0.02f, 0.48f))

    /** 入场绽放段文字胶囊率先柔和淡出（线性 `rawT ∈ [0.0, 0.34]`，~163ms）。 */
    fun revealCaptionDissolve(rawT: Float): Float =
        smoothstep(segmentProgress(rawT, 0.0f, 0.34f))

    /** 入场绽放段工作室氛围底光淡出进度。 */
    fun revealStageAlpha(rawT: Float): Float =
        1f - smoothstep(segmentProgress(rawT, 0.0f, 0.56f))

    /** 光瞳前沿高亮环的亮度包络（两端平滑归零，无硬切）。 */
    fun waveRingAlpha(waveProgress: Float): Float {
        val p = waveProgress.coerceIn(0f, 1f)
        return smoothstep(segmentProgress(p, 0.0f, 0.14f)) *
            (1f - smoothstep(segmentProgress(p, 0.80f, 1.0f)))
    }

    /**
     * 底层 `CONTENT_WARP_AGSL` 与前景 `PORTAL_AURA_AGSL` 共享的精确光瞳半径（px）。
     *
     * 离场从原头像半径起跑，入场从居中头像的旋转星环半径起跑，双层绝对同心同速，彻底杜绝双环分离。
     */
    fun waveRadiusPx(
        widthPx: Float,
        heightPx: Float,
        originX: Float,
        originY: Float,
        startRadiusPx: Float,
        waveProgress: Float,
    ): Float {
        val minDim = max(min(widthPx, heightPx), 1f)
        val bandPx = max(minDim * APERTURE_BAND_FRACTION, 24f)
        val maxCornerR = maxCornerDistance(widthPx, heightPx, originX, originY)
        val endRadius = maxCornerR + bandPx * APERTURE_OVERSHOOT_BANDS
        return lerp(startRadiusPx.coerceAtLeast(1f), endRadius, waveProgress.coerceIn(0f, 1f))
    }

    fun maxCornerDistance(w: Float, h: Float, ox: Float, oy: Float): Float {
        val d0 = hypot(ox, oy)
        val d1 = hypot(w - ox, oy)
        val d2 = hypot(ox, h - oy)
        val d3 = hypot(w - ox, h - oy)
        return max(max(d0, d1), max(d2, d3))
    }

    /** 从当前主题色与日夜背景派生跃迁幕布底色与高光强调色（含浅色纯白主题可读性兜底）。 */
    fun derivePortalColors(
        @ColorInt pageBg: Int,
        palette: V3Palette,
    ): PortalColors {
        val veil = ColorUtils.blendARGB(
            pageBg,
            palette.primary,
            if (palette.isDark) 0.06f else 0.035f,
        )
        val accent = if (!palette.isDark && ColorUtils.calculateLuminance(palette.primary) > 0.85) {
            palette.textAccent
        } else {
            palette.primary
        }
        return PortalColors(
            accentColor = accent,
            textAccentColor = palette.textAccent,
            veilColor = veil,
            isDark = palette.isDark,
        )
    }

    data class PortalColors(
        @ColorInt val accentColor: Int,
        @ColorInt val textAccentColor: Int,
        @ColorInt val veilColor: Int,
        val isDark: Boolean,
    )
}

/**
 * 离场段控制器（运行于 [AccountSwitchV3Fragment] 所在 [Activity]）：
 * - 起飞即隐藏原列表行头像消除重影；
 * - 同步过渡状态栏深浅图标色，避免紫底白字在白幕上穿帮；
 * - 离场结束后在当前 Activity 持续维持流光 Hold 动画（绝不冻结），并同栈无动画拉起新 `MainActivity`，
 *   彻底绕开 `CLEAR_TASK` 触发的 `SplashTheme` 亮天蓝闪屏。
 */
internal class AccountSwitchDepartureController(
    private val activity: Activity,
    private val targetRoot: View,
    private val contentHost: ViewGroup,
    private val motionEnabledProvider: () -> Boolean = ::motionEnabled,
    private val uptimeMillisProvider: () -> Long = SystemClock::uptimeMillis,
) {
    private var portalView: AccountSwitchPortalView? = null
    private var animator: ValueAnimator? = null
    private var holdAnimator: ValueAnimator? = null
    private var contentShader: Any? = null
    private var contentShaderFailed: Boolean = false
    private var blurFailed: Boolean = false
    private var cancelled: Boolean = false
    private var completed: Boolean = false
    private var currentShaderTimeSec: Float = 0f

    private var hiddenOriginView: View? = null
    private var savedOriginAlpha: Float = 1f
    private var statusBarAdjusted: Boolean = false
    private var savedLightStatusBars: Boolean = false

    @ColorInt
    private var savedStatusBarColor: Int = Color.TRANSPARENT

    fun start(
        displayName: String,
        handle: String,
        switchingCaption: String,
        isPremium: Boolean,
        avatarBitmap: Bitmap?,
        portalColors: AccountSwitchMotionMath.PortalColors,
        originView: View?,
        onCompleted: (finalShaderTimeSec: Float) -> Unit,
    ) {
        if (!motionEnabledProvider() || targetRoot.width < 2 || targetRoot.height < 2) {
            completed = true
            onCompleted(0f)
            return
        }

        val originInHost = resolveOriginInContainer(originView, contentHost)
        val originInTarget = resolveOriginInContainer(originView, targetRoot)
        val startDiameter = originView?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { minOf(it.width, it.height).toFloat() }
            ?: (46f * activity.resources.displayMetrics.density)

        // 起飞瞬间隐去原行头像，确保屏幕上只有唯一一颗实体头像滑向中央（零双头像重影）
        if (originView != null && originView !== targetRoot) {
            hiddenOriginView = originView
            savedOriginAlpha = originView.alpha
            originView.alpha = 0f
        }

        val overlay = AccountSwitchPortalView(activity).apply {
            configure(
                displayName = displayName,
                handle = handle,
                switchingCaption = switchingCaption,
                isPremium = isPremium,
                avatarBitmap = avatarBitmap,
                accentColor = portalColors.accentColor,
                textAccentColor = portalColors.textAccentColor,
                veilColor = portalColors.veilColor,
                isDark = portalColors.isDark,
                startOriginX = originInHost.first,
                startOriginY = originInHost.second,
                startAvatarDiameterPx = startDiameter,
            )
            // API 33+ 正常路径下由 targetRoot 的 CONTENT_WARP_AGSL 绘制幕布；低版本由 overlay 自行绘制。
            drawVeilOnCanvas = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        }
        portalView = overlay
        contentHost.addView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        WitHaptics.springLift(targetRoot)

        val startUptime = uptimeMillisProvider()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = AccountSwitchMotionMath.DEPARTURE_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                if (cancelled) return@addUpdateListener
                val rawT = (va.animatedValue as Float).coerceIn(0f, 1f)
                val waveP = AccountSwitchMotionMath.departureWaveCurve(rawT)
                currentShaderTimeSec = (uptimeMillisProvider() - startUptime).coerceAtLeast(0L) / 1000f
                if (rawT >= 0.24f && !statusBarAdjusted) {
                    applyStatusBarForVeil(portalColors.isDark)
                }
                applyDepartureFrame(
                    rawProgress = rawT,
                    waveProgress = waveP,
                    originX = originInTarget.first,
                    originY = originInTarget.second,
                    portalColors = portalColors,
                    shaderTimeSec = currentShaderTimeSec,
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled || completed) return
                    completed = true
                    if (!statusBarAdjusted) {
                        applyStatusBarForVeil(portalColors.isDark)
                    }
                    // 结束帧把前景幕布设为不透明实底并启动 Hold 连续流光，确保新 MainActivity 建页期间零闪烁、零冻结
                    portalView?.drawVeilOnCanvas = true
                    portalView?.updateFrame(
                        phase = AccountSwitchPortalView.Phase.HOLDING,
                        rawProgress = 1f,
                        waveProgress = 1f,
                        waveRadiusPx = 0f,
                        shaderTimeSec = currentShaderTimeSec,
                    )
                    clearContentRenderEffect(targetRoot)
                    startDepartureHoldLoop(startUptime)
                    onCompleted(currentShaderTimeSec)
                }
            })
        }
        animator = anim
        applyDepartureFrame(
            rawProgress = 0f,
            waveProgress = 0f,
            originX = originInTarget.first,
            originY = originInTarget.second,
            portalColors = portalColors,
            shaderTimeSec = 0f,
        )
        anim.start()
    }

    private fun startDepartureHoldLoop(startUptime: Long) {
        holdAnimator?.cancel()
        val loop = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (cancelled) return@addUpdateListener
                currentShaderTimeSec = (uptimeMillisProvider() - startUptime).coerceAtLeast(0L) / 1000f
                portalView?.updateFrame(
                    phase = AccountSwitchPortalView.Phase.HOLDING,
                    rawProgress = 1f,
                    waveProgress = 1f,
                    waveRadiusPx = 0f,
                    shaderTimeSec = currentShaderTimeSec,
                )
            }
        }
        holdAnimator = loop
        loop.start()
    }

    /**
     * 宿主页面进入不可见（`onStop`）后停掉离场 Hold 动画循环，但保留不透明幕布视图，
     * 避免新 `MainActivity` 盖上后、旧页彻底销毁前的窗口期内继续空转抢主线程帧。
     */
    fun pauseHoldLoop() {
        holdAnimator?.cancel()
        holdAnimator = null
    }

    fun cancel() {
        if (cancelled) return
        cancelled = true
        animator?.cancel()
        animator = null
        holdAnimator?.cancel()
        holdAnimator = null
        clearContentRenderEffect(targetRoot)
        restoreOriginView()
        restoreStatusBarIfAdjusted()
        portalView?.let { overlay ->
            overlay.releaseResources()
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        portalView = null
        contentShader = null
    }

    private fun restoreOriginView() {
        hiddenOriginView?.alpha = savedOriginAlpha
        hiddenOriginView = null
    }

    private fun applyStatusBarForVeil(isDarkVeil: Boolean) {
        val window = activity.window ?: return
        val decor = window.decorView
        runCatching {
            val controller = WindowInsetsControllerCompat(window, decor)
            savedLightStatusBars = controller.isAppearanceLightStatusBars
            @Suppress("DEPRECATION")
            savedStatusBarColor = window.statusBarColor
            statusBarAdjusted = true
            controller.isAppearanceLightStatusBars = !isDarkVeil
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                @Suppress("DEPRECATION")
                window.statusBarColor = Color.TRANSPARENT
            }
        }
    }

    private fun restoreStatusBarIfAdjusted() {
        if (!statusBarAdjusted) return
        statusBarAdjusted = false
        val window = activity.window ?: return
        val decor = window.decorView
        runCatching {
            val controller = WindowInsetsControllerCompat(window, decor)
            controller.isAppearanceLightStatusBars = savedLightStatusBars
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                @Suppress("DEPRECATION")
                window.statusBarColor = savedStatusBarColor
            }
        }
    }

    private fun applyDepartureFrame(
        rawProgress: Float,
        waveProgress: Float,
        originX: Float,
        originY: Float,
        portalColors: AccountSwitchMotionMath.PortalColors,
        shaderTimeSec: Float,
    ) {
        val overlay = portalView ?: return
        val waveRadiusPx = AccountSwitchMotionMath.waveRadiusPx(
            widthPx = targetRoot.width.toFloat(),
            heightPx = targetRoot.height.toFloat(),
            originX = originX,
            originY = originY,
            startRadiusPx = overlay.startAvatarRadiusPx() * 0.72f,
            waveProgress = waveProgress,
        )
        var usedAgsl = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !contentShaderFailed) {
            usedAgsl = applyAgslContentWarp(
                targetView = targetRoot,
                originX = originX,
                originY = originY,
                waveRadiusPx = waveRadiusPx,
                progress = waveProgress,
                revealMode = false,
                timeSec = shaderTimeSec,
                portalColors = portalColors,
            )
        }
        if (!usedAgsl) {
            overlay.drawVeilOnCanvas = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !blurFailed) {
                applyBlurFallback(targetRoot, waveProgress)
            }
        }
        overlay.updateFrame(
            phase = AccountSwitchPortalView.Phase.DEPARTING,
            rawProgress = rawProgress,
            waveProgress = waveProgress,
            waveRadiusPx = waveRadiusPx,
            shaderTimeSec = shaderTimeSec,
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyAgslContentWarp(
        targetView: View,
        originX: Float,
        originY: Float,
        waveRadiusPx: Float,
        progress: Float,
        revealMode: Boolean,
        timeSec: Float,
        portalColors: AccountSwitchMotionMath.PortalColors,
    ): Boolean = runCatching {
        val w = targetView.width
        val h = targetView.height
        if (w < 2 || h < 2) return false
        val shader = (contentShader as? RuntimeShader)
            ?: RuntimeShader(AccountSwitchShaders.CONTENT_WARP_AGSL).also { contentShader = it }
        bindContentWarpUniforms(
            shader = shader,
            width = w,
            height = h,
            originX = originX,
            originY = originY,
            waveRadiusPx = waveRadiusPx,
            progress = progress,
            revealMode = revealMode,
            timeSec = timeSec,
            portalColors = portalColors,
        )
        targetView.setRenderEffect(
            RenderEffect.createRuntimeShaderEffect(shader, CONTENT_SHADER_UNIFORM),
        )
        true
    }.onFailure { error ->
        contentShaderFailed = true
        contentShader = null
        clearContentRenderEffect(targetView)
        Timber.w(error, "[accountSwitch] Departure AGSL RenderEffect failed; falling back")
    }.getOrDefault(false)

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyBlurFallback(targetView: View, progress: Float) {
        runCatching {
            val env = sin(progress * PI).toFloat().coerceIn(0f, 1f)
            val blurPx = env * targetView.resources.displayMetrics.density.coerceAtLeast(1f) * FALLBACK_MAX_BLUR_DP
            if (blurPx >= MIN_BLUR_PX) {
                targetView.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
            } else {
                targetView.setRenderEffect(null)
            }
        }.onFailure {
            blurFailed = true
            clearContentRenderEffect(targetView)
        }
    }

    companion object {
        private const val CONTENT_SHADER_UNIFORM = "content"
        private const val FALLBACK_MAX_BLUR_DP = 12f
        private const val MIN_BLUR_PX = 0.5f

        /**
         * 从已渲染的头像 View 抓取独立拥有的轻量 `ARGB_8888` 位图副本（尺寸钳制在 256px 以内）。
         */
        fun captureAvatarBitmap(avatarView: View?, fallbackDrawable: Drawable?): Bitmap? {
            val primary = (avatarView as? android.widget.ImageView)?.drawable
            return copyDrawableToOwnedBitmap(primary) ?: copyDrawableToOwnedBitmap(fallbackDrawable)
        }

        private fun copyDrawableToOwnedBitmap(drawable: Drawable?): Bitmap? {
            if (drawable == null) return null
            if (drawable is BitmapDrawable) {
                val bmp = drawable.bitmap
                if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                    return copyBitmapOwned(bmp)
                }
            }
            val size = maxOf(drawable.intrinsicWidth, drawable.intrinsicHeight, 128).coerceIn(64, 256)
            return runCatching {
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val prevBounds = drawable.copyBounds()
                try {
                    drawable.setBounds(0, 0, size, size)
                    drawable.draw(canvas)
                } finally {
                    drawable.bounds = prevBounds
                }
                bitmap
            }.getOrNull()
        }

        private fun copyBitmapOwned(source: Bitmap): Bitmap? = runCatching {
            val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && source.config == Bitmap.Config.HARDWARE) {
                source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                source
            }
            val maxSide = maxOf(software.width, software.height)
            if (maxSide <= 256) {
                if (software !== source) software else software.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                val scale = 256f / maxSide.toFloat()
                val targetW = (software.width * scale).toInt().coerceAtLeast(1)
                val targetH = (software.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(software, targetW, targetH, true).also { scaled ->
                    if (software !== source && scaled !== software) {
                        software.recycle()
                    }
                }
            }
        }.getOrNull()

        /**
         * 在**同一任务栈**内无过渡动画地拉起全新 `MainActivity`（刻意不加 `FLAG_ACTIVITY_CLEAR_TASK`、
         * 也不提前 `finish()` 当前页）：
         * - 避免触发 `MainActivity` Manifest 上 `@style/SplashTheme` 的系统亮天蓝 `#10B7F5` 启动窗口；
         * - 让当前页的 Hold 流光幕布一直垫在底下直到新 `MainActivity` 画出首帧不透明幕布；
         * - 由新 `MainActivity` 首帧上屏后静默清理旧栈。
         */
        fun launchMainActivityForReveal(activity: Activity) {
            val intent = Intent(activity, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(MainActivity.EXTRA_ACCOUNT_SWITCH_REVEAL, true)
            }
            val options = ActivityOptions.makeCustomAnimation(activity, 0, 0).toBundle()
            activity.startActivity(intent, options)
        }
    }
}

/**
 * 入场绽放控制器（运行于新启动的 `MainActivity`）：
 * 首帧即无缝承接 [AccountSwitchHandoff] 的幕布、头像与旋转相位（补偿跨页耗时，零相位倒跳），
 * 首帧上屏后通知宿主静默清旧栈；待新主页就绪后以头像星环为圆心绽放「琉璃光瞳」揭露全新主页。
 */
class AccountSwitchRevealController internal constructor(
    private val activity: Activity,
    private val targetRoot: View,
    private val contentHost: ViewGroup,
    initialHandoff: AccountSwitchHandoff,
    private val motionEnabledProvider: () -> Boolean = ::motionEnabled,
    private val uptimeMillisProvider: () -> Long = SystemClock::uptimeMillis,
    private val onFirstFrameDrawn: (() -> Unit)? = null,
    private val onDestroyed: (() -> Unit)? = null,
) {
    @ColorInt
    val veilColor: Int = initialHandoff.veilColor

    private val portalColors = AccountSwitchMotionMath.PortalColors(
        accentColor = initialHandoff.accentColor,
        textAccentColor = initialHandoff.textAccentColor,
        veilColor = initialHandoff.veilColor,
        isDark = initialHandoff.isDark,
    )
    private val initialShaderTimeSeconds: Float = initialHandoff.shaderTimeSeconds
    private val handoffCreatedAtUptimeMs: Long = initialHandoff.createdAtUptimeMs
    private var handoff: AccountSwitchHandoff? = initialHandoff

    private var portalView: AccountSwitchPortalView? = null
    private var holdAnimator: ValueAnimator? = null
    private var revealAnimator: ValueAnimator? = null
    private var contentShader: Any? = null
    private var contentShaderFailed: Boolean = false
    private var blurFailed: Boolean = false
    private var pendingLayoutListener: View.OnLayoutChangeListener? = null
    private var firstFrameDrawListener: android.view.ViewTreeObserver.OnDrawListener? = null

    private val attachedAtUptimeMs: Long = uptimeMillisProvider()
    private var firstFrameNotified: Boolean = false
    private var revealStarted: Boolean = false
    private var destroyed: Boolean = false

    private val triggerRevealRunnable = Runnable { startRevealIfNeeded() }

    init {
        mountHoldingPortal()
    }

    /** 由 `MainActivity.markSplashResolved()` 回调，表示新账号首屏内容已就绪，可择机展开入场光瞳。 */
    fun notifyHostContentReady() {
        if (destroyed || revealStarted) return
        val elapsed = (uptimeMillisProvider() - attachedAtUptimeMs).coerceAtLeast(0L)
        val remainingMinHold = (AccountSwitchMotionMath.MIN_HOLD_MS - elapsed).coerceAtLeast(0L)
        targetRoot.removeCallbacks(triggerRevealRunnable)
        if (remainingMinHold <= 0L) {
            startRevealIfNeeded()
        } else {
            targetRoot.postDelayed(triggerRevealRunnable, remainingMinHold)
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        notifyFirstFrameIfNeeded()
        targetRoot.removeCallbacks(triggerRevealRunnable)
        clearPendingLayoutListener()
        clearFirstFrameDrawListener()
        holdAnimator?.cancel()
        holdAnimator = null
        revealAnimator?.cancel()
        revealAnimator = null
        clearContentRenderEffect(targetRoot)
        portalView?.let { overlay ->
            overlay.releaseResources()
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        portalView = null
        contentShader = null
        handoff = null
        onDestroyed?.invoke()
    }

    private fun notifyFirstFrameIfNeeded() {
        if (firstFrameNotified) return
        firstFrameNotified = true
        onFirstFrameDrawn?.invoke()
    }

    private fun clearPendingLayoutListener() {
        pendingLayoutListener?.let { targetRoot.removeOnLayoutChangeListener(it) }
        pendingLayoutListener = null
    }

    private fun clearFirstFrameDrawListener() {
        val listener = firstFrameDrawListener ?: return
        firstFrameDrawListener = null
        val overlay = portalView ?: return
        if (overlay.viewTreeObserver.isAlive) {
            overlay.viewTreeObserver.removeOnDrawListener(listener)
        }
    }

    private fun mountHoldingPortal() {
        val payload = handoff ?: run {
            destroy()
            return
        }
        if (!motionEnabledProvider()) {
            destroy()
            return
        }

        val overlay = AccountSwitchPortalView(activity).apply {
            configure(
                displayName = payload.displayName,
                handle = payload.handle,
                switchingCaption = payload.switchingCaption,
                isPremium = payload.isPremium,
                avatarBitmap = payload.avatarBitmap,
                accentColor = payload.accentColor,
                textAccentColor = payload.textAccentColor,
                veilColor = payload.veilColor,
                isDark = payload.isDark,
            )
            // 承接帧由前景铺满实色幕布，保证 Activity 切换第 0 帧零闪烁
            drawVeilOnCanvas = true
            updateFrame(
                phase = AccountSwitchPortalView.Phase.HOLDING,
                rawProgress = 0f,
                waveProgress = 0f,
                waveRadiusPx = 0f,
                shaderTimeSec = currentShaderTimeSec(),
            )
        }
        portalView = overlay
        contentHost.addView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        // 新 MainActivity 首帧实底幕布真正绘制并提交后，再通知宿主静默清掉底层旧 Activity 栈，
        // 杜绝早于首帧提交一帧 finish 旧页产生空窗闪断。
        val drawListener = object : android.view.ViewTreeObserver.OnDrawListener {
            private var scheduled = false

            override fun onDraw() {
                if (scheduled) return
                scheduled = true
                overlay.post {
                    clearFirstFrameDrawListener()
                    if (!destroyed) {
                        notifyFirstFrameIfNeeded()
                    }
                }
            }
        }
        firstFrameDrawListener = drawListener
        overlay.viewTreeObserver.addOnDrawListener(drawListener)

        // Hold 期间维持光环连续旋转，相位按墙钟单调延续，零倒跳
        val holdAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (destroyed || revealStarted) return@addUpdateListener
                portalView?.updateFrame(
                    phase = AccountSwitchPortalView.Phase.HOLDING,
                    rawProgress = 0f,
                    waveProgress = 0f,
                    waveRadiusPx = 0f,
                    shaderTimeSec = currentShaderTimeSec(),
                )
            }
        }
        holdAnimator = holdAnim
        holdAnim.start()

        // 安全兜底超时：即使主页不是默认推荐页或缓存较慢，也绝不卡在跃迁幕布上
        targetRoot.postDelayed(triggerRevealRunnable, AccountSwitchMotionMath.MAX_HOLD_MS)
    }

    private fun startRevealIfNeeded() {
        if (destroyed || revealStarted) return
        if (targetRoot.width < 2 || targetRoot.height < 2) {
            if (pendingLayoutListener == null) {
                val listener = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                    if (right - left >= 2 && bottom - top >= 2) {
                        clearPendingLayoutListener()
                        startRevealIfNeeded()
                    }
                }
                pendingLayoutListener = listener
                targetRoot.addOnLayoutChangeListener(listener)
            }
            return
        }
        clearPendingLayoutListener()
        notifyFirstFrameIfNeeded()
        revealStarted = true
        targetRoot.removeCallbacks(triggerRevealRunnable)
        holdAnimator?.cancel()
        holdAnimator = null

        WitHaptics.confirm(targetRoot)

        val overlay = portalView
        val originX = targetRoot.width * 0.5f
        val originY = overlay?.portalCenterY(targetRoot.height.toFloat()) ?: (targetRoot.height * 0.5f)

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = AccountSwitchMotionMath.REVEAL_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                if (destroyed) return@addUpdateListener
                val rawT = (va.animatedValue as Float).coerceIn(0f, 1f)
                val waveP = AccountSwitchMotionMath.revealWaveCurve(rawT)
                applyRevealFrame(rawT, waveP, originX, originY, currentShaderTimeSec())
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    destroy()
                }
            })
        }
        revealAnimator = anim
        // 在开播第 0 帧即把首帧 RenderEffect 挂上，再关闭前景实底幕布，切换零闪动
        applyRevealFrame(0f, 0f, originX, originY, currentShaderTimeSec())
        anim.start()
    }

    private fun applyRevealFrame(
        rawProgress: Float,
        waveProgress: Float,
        originX: Float,
        originY: Float,
        shaderTimeSec: Float,
    ) {
        val overlay = portalView ?: return
        val waveRadiusPx = AccountSwitchMotionMath.waveRadiusPx(
            widthPx = targetRoot.width.toFloat(),
            heightPx = targetRoot.height.toFloat(),
            originX = originX,
            originY = originY,
            startRadiusPx = overlay.endAvatarRadiusPx() * 0.92f,
            waveProgress = waveProgress,
        )
        var usedAgsl = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !contentShaderFailed) {
            usedAgsl = applyAgslReveal(originX, originY, waveRadiusPx, waveProgress, shaderTimeSec)
        }
        if (usedAgsl) {
            overlay.drawVeilOnCanvas = false
        } else {
            overlay.drawVeilOnCanvas = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !blurFailed) {
                applyBlurFallback(waveProgress)
            }
        }
        overlay.updateFrame(
            phase = AccountSwitchPortalView.Phase.REVEALING,
            rawProgress = rawProgress,
            waveProgress = waveProgress,
            waveRadiusPx = waveRadiusPx,
            shaderTimeSec = shaderTimeSec,
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyAgslReveal(
        originX: Float,
        originY: Float,
        waveRadiusPx: Float,
        progress: Float,
        timeSec: Float,
    ): Boolean = runCatching {
        val w = targetRoot.width
        val h = targetRoot.height
        if (w < 2 || h < 2) return false
        val shader = (contentShader as? RuntimeShader)
            ?: RuntimeShader(AccountSwitchShaders.CONTENT_WARP_AGSL).also { contentShader = it }
        bindContentWarpUniforms(
            shader = shader,
            width = w,
            height = h,
            originX = originX,
            originY = originY,
            waveRadiusPx = waveRadiusPx,
            progress = progress,
            revealMode = true,
            timeSec = timeSec,
            portalColors = portalColors,
        )
        targetRoot.setRenderEffect(
            RenderEffect.createRuntimeShaderEffect(shader, CONTENT_SHADER_UNIFORM),
        )
        true
    }.onFailure { error ->
        contentShaderFailed = true
        contentShader = null
        clearContentRenderEffect(targetRoot)
        Timber.w(error, "[accountSwitch] Reveal AGSL RenderEffect failed; falling back")
    }.getOrDefault(false)

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyBlurFallback(progress: Float) {
        runCatching {
            val env = sin(progress * PI).toFloat().coerceIn(0f, 1f)
            val blurPx = env * targetRoot.resources.displayMetrics.density.coerceAtLeast(1f) * FALLBACK_MAX_BLUR_DP
            if (blurPx >= MIN_BLUR_PX) {
                targetRoot.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
            } else {
                targetRoot.setRenderEffect(null)
            }
        }.onFailure {
            blurFailed = true
            clearContentRenderEffect(targetRoot)
        }
    }

    /** 补偿跨 Activity 启动耗时，确保旋转星环相位与离场段无缝连续。 */
    internal fun currentShaderTimeSec(): Float {
        val totalElapsedMs = (uptimeMillisProvider() - handoffCreatedAtUptimeMs).coerceAtLeast(0L)
        return initialShaderTimeSeconds + totalElapsedMs / 1000f
    }

    companion object {
        private const val CONTENT_SHADER_UNIFORM = "content"
        private const val FALLBACK_MAX_BLUR_DP = 12f
        private const val MIN_BLUR_PX = 0.5f

        @JvmStatic
        @JvmOverloads
        fun attachIfPending(
            activity: Activity,
            targetRoot: View?,
            bridge: AccountSwitchTransitionBridge?,
            onFirstFrameDrawn: Runnable? = null,
            onFinished: Runnable? = null,
        ): AccountSwitchRevealController? {
            if (targetRoot == null || bridge == null) return null
            val handoff = bridge.consume() ?: return null
            if (!motionEnabled()) return null
            val contentHost = activity.findViewById<ViewGroup>(android.R.id.content) ?: return null
            return AccountSwitchRevealController(
                activity = activity,
                targetRoot = targetRoot,
                contentHost = contentHost,
                initialHandoff = handoff,
                onFirstFrameDrawn = onFirstFrameDrawn?.let { { it.run() } },
                onDestroyed = onFinished?.let { { it.run() } },
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun bindContentWarpUniforms(
    shader: RuntimeShader,
    width: Int,
    height: Int,
    originX: Float,
    originY: Float,
    waveRadiusPx: Float,
    progress: Float,
    revealMode: Boolean,
    timeSec: Float,
    portalColors: AccountSwitchMotionMath.PortalColors,
) {
    shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat())
    shader.setFloatUniform("uOrigin", originX, originY)
    shader.setFloatUniform("uWaveRadius", waveRadiusPx)
    shader.setFloatUniform("uProgress", progress.coerceIn(0f, 1f))
    shader.setFloatUniform("uMode", if (revealMode) 1f else 0f)
    shader.setFloatUniform("uTime", timeSec)
    shader.setFloatUniform("uDark", if (portalColors.isDark) 1f else 0f)
    shader.setFloatUniform(
        "uAccent",
        Color.red(portalColors.accentColor) / 255f,
        Color.green(portalColors.accentColor) / 255f,
        Color.blue(portalColors.accentColor) / 255f,
    )
    shader.setFloatUniform(
        "uVeil",
        Color.red(portalColors.veilColor) / 255f,
        Color.green(portalColors.veilColor) / 255f,
        Color.blue(portalColors.veilColor) / 255f,
    )
}

private fun clearContentRenderEffect(view: View) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        view.setRenderEffect(null)
    }
}

private fun resolveOriginInContainer(originView: View?, container: View): Pair<Float, Float> {
    val fallbackX = container.width * 0.5f
    val fallbackY = container.height * 0.5f
    if (originView == null || !originView.isAttachedToWindow || originView.width <= 0 || originView.height <= 0) {
        return fallbackX to fallbackY
    }
    val hostLoc = IntArray(2)
    val viewLoc = IntArray(2)
    container.getLocationInWindow(hostLoc)
    originView.getLocationInWindow(viewLoc)
    val cx = (viewLoc[0] - hostLoc[0]) + originView.width * 0.5f
    val cy = (viewLoc[1] - hostLoc[1]) + originView.height * 0.5f
    if (!cx.isFinite() || !cy.isFinite()) return fallbackX to fallbackY
    if (cx < -originView.width || cx > container.width + originView.width ||
        cy < -originView.height || cy > container.height + originView.height
    ) {
        return fallbackX to fallbackY
    }
    return cx to cy
}
