package ceui.pixiv.ui.account

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityOptions
import android.content.ComponentName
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
import ceui.lisa.activities.MainActivity
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.motionEnabled
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import timber.log.Timber

/**
 * 账号切换两段式跃迁动画的纯函数数学与色板推导，便于在 JVM / Robolectric 单测中无状态精确校验。
 */
internal object AccountSwitchMotionMath {

    const val DEPARTURE_DURATION_MS: Long = 560L
    const val REVEAL_DURATION_MS: Long = 540L
    const val MIN_HOLD_MS: Long = 130L
    const val MAX_HOLD_MS: Long = 450L

    fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction

    fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    fun segmentProgress(p: Float, start: Float, end: Float): Float {
        if (end <= start) return if (p >= end) 1f else 0f
        return ((p.coerceIn(0f, 1f) - start) / (end - start)).coerceIn(0f, 1f)
    }

    /** 离场冲击波节奏：前期爆发迅速扩散，后段柔和收拢至跃迁幕布。 */
    fun departureWaveCurve(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return if (c < 0.35f) {
            val u = c / 0.35f
            0.35f * (u * u * (2.2f - 1.2f * u))
        } else {
            val u = (c - 0.35f) / 0.65f
            val inv = 1f - u
            0.35f + 0.65f * (1f - inv * inv * inv)
        }.coerceIn(0f, 1f)
    }

    /** 入场揭露波节奏：中心光核蓄势绽放，柔和滑过四角至 100% 锐利静止。 */
    fun revealWaveCurve(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val inv = 1f - c
        return (1f - inv.toDouble().pow(2.6).toFloat()).coerceIn(0f, 1f)
    }

    /** 离场段目标头像从被点击行滑飞至屏幕中央的缓动进度。 */
    fun avatarFlightProgress(p: Float): Float {
        val seg = segmentProgress(p, 0.04f, 0.74f)
        val inv = 1f - seg
        return (1f - inv * inv * inv).coerceIn(0f, 1f)
    }

    /** 离场段头像居中后，名字 / @handle / 切换胶囊的渐现进度。 */
    fun departureCaptionAlpha(p: Float): Float =
        smoothstep(segmentProgress(p, 0.34f, 0.78f))

    /** 离场段头像光环点亮进度。 */
    fun departureHaloAlpha(p: Float): Float =
        smoothstep(segmentProgress(p, 0.08f, 0.54f))

    /** 入场绽放段中央头像随冲击波扩散淡出的进度（0 = 完全清晰，1 = 融尽）。 */
    fun revealEmblemDissolve(p: Float): Float =
        smoothstep(segmentProgress(p, 0.04f, 0.44f))

    /** 入场绽放段文字胶囊率先淡出，让位给浮现的新主页内容。 */
    fun revealCaptionDissolve(p: Float): Float =
        smoothstep(segmentProgress(p, 0.0f, 0.30f))

    /** 从当前主题色与日夜背景派生跃迁幕布底色与高光强调色（含浅色纯白主题可读性兜底）。 */
    fun derivePortalColors(
        @ColorInt pageBg: Int,
        palette: V3Palette,
    ): PortalColors {
        val veil = ColorUtils.blendARGB(
            pageBg,
            palette.primary,
            if (palette.isDark) 0.07f else 0.05f,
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
 * 以被点击账号的头像为震源播放「量子棱镜涟漪」离场 Shader，
 * 完成后回调调用方写登录态、暂存交接载荷并无动画启动 `MainActivity`。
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
    private var contentShader: Any? = null
    private var contentShaderFailed: Boolean = false
    private var blurFailed: Boolean = false
    private var cancelled: Boolean = false
    private var completed: Boolean = false
    private var currentShaderTimeSec: Float = 0f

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
                applyDepartureFrame(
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
                    // 结束帧把前景幕布设为不透明实底，确保 Activity 切换期间零闪烁
                    portalView?.drawVeilOnCanvas = true
                    portalView?.updateFrame(
                        AccountSwitchPortalView.Phase.HOLDING,
                        1f,
                        currentShaderTimeSec,
                    )
                    clearContentRenderEffect(targetRoot)
                    onCompleted(currentShaderTimeSec)
                }
            })
        }
        animator = anim
        applyDepartureFrame(
            waveProgress = 0f,
            originX = originInTarget.first,
            originY = originInTarget.second,
            portalColors = portalColors,
            shaderTimeSec = 0f,
        )
        anim.start()
    }

    fun cancel() {
        if (cancelled) return
        cancelled = true
        animator?.cancel()
        animator = null
        clearContentRenderEffect(targetRoot)
        portalView?.let { overlay ->
            overlay.releaseResources()
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        portalView = null
        contentShader = null
    }

    private fun applyDepartureFrame(
        waveProgress: Float,
        originX: Float,
        originY: Float,
        portalColors: AccountSwitchMotionMath.PortalColors,
        shaderTimeSec: Float,
    ) {
        val overlay = portalView ?: return
        var usedAgsl = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !contentShaderFailed) {
            usedAgsl = applyAgslContentWarp(
                targetView = targetRoot,
                originX = originX,
                originY = originY,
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
        overlay.updateFrame(AccountSwitchPortalView.Phase.DEPARTING, waveProgress, shaderTimeSec)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyAgslContentWarp(
        targetView: View,
        originX: Float,
        originY: Float,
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
        private const val FALLBACK_MAX_BLUR_DP = 10f
        private const val MIN_BLUR_PX = 0.5f

        /**
         * 从已渲染的头像 View 抓取独立拥有的轻量 `ARGB_8888` 位图副本（尺寸钳制在 256px 以内）。
         *
         * 刻意**不**直接返回 `BitmapDrawable.bitmap`：头像由 Glide 池化管理，`TemplateActivity`
         * 销毁后 Glide 会释放并复用原 `Bitmap`；且 `Bitmap.Config.HARDWARE` 无法画到软件 Canvas。
         * 独立拷贝一份后跨 Activity 交接绝对安全，不存在 recycle 崩溃或纹理串图风险。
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
         * 无系统过渡动画地重启至 `MainActivity`（保留与 `Common.restart()` 完全一致的 task 标志），
         * 由 `MainActivity` 中的 [AccountSwitchRevealController] 承接入场 Shader 绽放。
         */
        fun launchMainActivityForReveal(activity: Activity) {
            val intent = Intent().apply {
                component = ComponentName(activity.applicationContext, MainActivity::class.java.name)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK,
                )
                putExtra(MainActivity.EXTRA_ACCOUNT_SWITCH_REVEAL, true)
            }
            val options = ActivityOptions.makeCustomAnimation(activity, 0, 0).toBundle()
            activity.startActivity(intent, options)
            activity.finish()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                activity.overridePendingTransition(0, 0)
            }
        }
    }
}

/**
 * 入场绽放控制器（运行于重启后的 `MainActivity`）：
 * 首帧即无缝承接 [AccountSwitchHandoff] 留下的跃迁幕布与居中头像，待新账号主页就绪后
 * 从头像圆心绽放「量子棱镜涟漪」Shader，揭露全新主页并彻底释放 GPU 效果。
 */
class AccountSwitchRevealController internal constructor(
    private val activity: Activity,
    private val targetRoot: View,
    private val contentHost: ViewGroup,
    initialHandoff: AccountSwitchHandoff,
    private val motionEnabledProvider: () -> Boolean = ::motionEnabled,
    private val uptimeMillisProvider: () -> Long = SystemClock::uptimeMillis,
    private val onDestroyed: (() -> Unit)? = null,
) {
    private val portalColors = AccountSwitchMotionMath.PortalColors(
        accentColor = initialHandoff.accentColor,
        textAccentColor = initialHandoff.textAccentColor,
        veilColor = initialHandoff.veilColor,
        isDark = initialHandoff.isDark,
    )
    private val initialShaderTimeSeconds: Float = initialHandoff.shaderTimeSeconds
    private var handoff: AccountSwitchHandoff? = initialHandoff

    private var portalView: AccountSwitchPortalView? = null
    private var holdAnimator: ValueAnimator? = null
    private var revealAnimator: ValueAnimator? = null
    private var contentShader: Any? = null
    private var contentShaderFailed: Boolean = false
    private var blurFailed: Boolean = false
    private var pendingLayoutListener: View.OnLayoutChangeListener? = null

    private val attachedAtUptimeMs: Long = uptimeMillisProvider()
    private var revealStarted: Boolean = false
    private var destroyed: Boolean = false

    private val triggerRevealRunnable = Runnable { startRevealIfNeeded() }

    init {
        mountHoldingPortal()
    }

    /** 由 `MainActivity.markSplashResolved()` 回调，表示新账号首屏内容已就绪，可择机展开入场 Shader。 */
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
        targetRoot.removeCallbacks(triggerRevealRunnable)
        clearPendingLayoutListener()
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

    private fun clearPendingLayoutListener() {
        pendingLayoutListener?.let { targetRoot.removeOnLayoutChangeListener(it) }
        pendingLayoutListener = null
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
            updateFrame(AccountSwitchPortalView.Phase.HOLDING, 0f, initialShaderTimeSeconds)
        }
        portalView = overlay
        contentHost.addView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        // Hold 期间维持光环连续旋转，与离场段最后一帧相位无缝衔接
        val holdAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (destroyed || revealStarted) return@addUpdateListener
                portalView?.updateFrame(
                    AccountSwitchPortalView.Phase.HOLDING,
                    0f,
                    currentShaderTimeSec(),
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
        // 确保底层主页已完成首次布局再挂 RenderEffect；未布局时注册一次性 OnLayoutChangeListener
        // 等待真实布局，杜绝后台/熄屏期间反复 post 造成主线程忙等死循环。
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
                applyRevealFrame(waveP, originX, originY, currentShaderTimeSec())
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    destroy()
                }
            })
        }
        revealAnimator = anim
        // 在开播第 0 帧即把首帧 RenderEffect 挂上，再关闭前景实底幕布，切换零闪动
        applyRevealFrame(0f, originX, originY, currentShaderTimeSec())
        anim.start()
    }

    private fun applyRevealFrame(
        waveProgress: Float,
        originX: Float,
        originY: Float,
        shaderTimeSec: Float,
    ) {
        val overlay = portalView ?: return
        var usedAgsl = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !contentShaderFailed) {
            usedAgsl = applyAgslReveal(originX, originY, waveProgress, shaderTimeSec)
        }
        if (usedAgsl) {
            overlay.drawVeilOnCanvas = false
        } else {
            overlay.drawVeilOnCanvas = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !blurFailed) {
                applyBlurFallback(waveProgress)
            }
        }
        overlay.updateFrame(AccountSwitchPortalView.Phase.REVEALING, waveProgress, shaderTimeSec)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyAgslReveal(
        originX: Float,
        originY: Float,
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

    private fun currentShaderTimeSec(): Float {
        val elapsedSec = (uptimeMillisProvider() - attachedAtUptimeMs).coerceAtLeast(0L) / 1000f
        return initialShaderTimeSeconds + elapsedSec
    }

    companion object {
        private const val CONTENT_SHADER_UNIFORM = "content"
        private const val FALLBACK_MAX_BLUR_DP = 10f
        private const val MIN_BLUR_PX = 0.5f

        @JvmStatic
        @JvmOverloads
        fun attachIfPending(
            activity: Activity,
            targetRoot: View?,
            bridge: AccountSwitchTransitionBridge?,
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
    progress: Float,
    revealMode: Boolean,
    timeSec: Float,
    portalColors: AccountSwitchMotionMath.PortalColors,
) {
    shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat())
    shader.setFloatUniform("uOrigin", originX, originY)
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
    // 若原行已滚出视口外，退回屏幕中央，避免震源偏出屏幕
    if (cx < -originView.width || cx > container.width + originView.width ||
        cy < -originView.height || cy > container.height + originView.height
    ) {
        return fallbackX to fallbackY
    }
    return cx to cy
}
