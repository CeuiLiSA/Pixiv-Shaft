package ceui.pixiv.ui.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.witstudio.R as WitR
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import timber.log.Timber

/**
 * 账号切换「琉璃光瞳跃迁（Luminous Aperture）」前景覆盖视图，挂载于 `android.R.id.content` 顶层。
 *
 * 承担三项职责：
 * 1. 绘制 [AccountSwitchShaders.PORTAL_AURA_AGSL] 驱动的工作室氛围底光、液态彩虹旋转星环与
 *    与底层 [AccountSwitchShaders.CONTENT_WARP_AGSL] 共享同一精确像素半径的焦散光瞳环
 *    （API 24–32 自动降级为 Canvas 径向 + 扫掠光环，保持一致的视觉结构）；
 * 2. 呈现目标账号圆形头像（原行头像隐去后由本层以 `alpha = 1` 原地无重影起飞，沿优雅弧线滑至屏幕中央并带
 *    极克制的物理回弹；交接期呼吸流光；入场段从当前呼吸尺度无缝过渡并随光瞳绽放消融）、
 *    精致描边、悬浮微影、可选金色 Premium 星标、账号昵称、`@handle` 与带流光扫掠的提示胶囊；
 * 3. 在 Hold 交接帧或 API 24–32 降级路径提供与幕布同色零缝隙的 [veilColor] 实底与径向揭露。
 */
internal class AccountSwitchPortalView(
    context: Context,
) : View(context) {

    enum class Phase {
        DEPARTING,
        HOLDING,
        REVEALING,
    }

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private var phase: Phase = Phase.HOLDING

    /** 线性归一化时间 [0, 1]（绝不二次叠加缓动，各子元素按各自独立单段曲线驱动）。 */
    private var rawProgress: Float = 0f

    /** 已缓动的光瞳波阵进度 [0, 1]（与底层 CONTENT_WARP_AGSL 共享）。 */
    private var waveProgress: Float = 0f

    /** 与底层 CONTENT_WARP_AGSL 逐像素锁定的光瞳半径（px）。 */
    private var syncedWaveRadiusPx: Float = 0f

    private var shaderTimeSec: Float = 0f

    /** 进入 REVEALING 当刻锁存的呼吸缩放，确保 HOLDING -> REVEALING 第 0 帧零半径跳变。 */
    private var revealStartBreatheScale: Float = 1f

    private var startOriginX: Float = Float.NaN
    private var startOriginY: Float = Float.NaN
    private var startAvatarDiameterPx: Float = 46f * density
    private val endAvatarDiameterPx: Float = 88f * density

    private var displayName: String = ""
    private var handle: String = ""
    private var switchingCaption: String = ""
    private var isPremium: Boolean = false
    private var avatarBitmap: Bitmap? = null
    private var avatarBitmapShader: BitmapShader? = null
    private val avatarShaderMatrix = Matrix()

    @ColorInt
    private var accentColor: Int = Color.WHITE

    @ColorInt
    private var textAccentColor: Int = Color.WHITE

    @ColorInt
    private var veilColor: Int = Color.BLACK
    private var isDark: Boolean = true

    /**
     * 当 `true` 时，由本 View 在底层自行绘制 [veilColor] 幕布（Hold 交接帧、或 API < 33 / AGSL 不可用降级）。
     * 当 `false` 时，由底层真实视图树的 `CONTENT_WARP_AGSL` RenderEffect 负责绘制幕布与光学弯月折射。
     */
    var drawVeilOnCanvas: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var auraShader: Any? = null
    private var auraShaderFailed: Boolean = false
    private val auraShaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val veilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fallbackHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fallbackHaloMatrix = Matrix()
    private val fallbackRingMatrix = Matrix()
    private var cachedFallbackHaloShader: RadialGradient? = null
    private var cachedFallbackRingShader: SweepGradient? = null

    private val avatarShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val avatarShadowMatrix = Matrix()
    private var cachedAvatarShadowShader: RadialGradient? = null

    private var cachedCaptionWidthPx: Float = -1f
    private var cachedEllipsizedName: String = ""
    private var cachedEllipsizedHandle: String = ""
    private var cachedEllipsizedCaption: String = ""
    private var cachedCaptionPillW: Float = 0f

    private val avatarFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val avatarBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val avatarStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val premiumBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val premiumStarPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1A1A2E.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 22f * scaledDensity
        letterSpacing = -0.015f
        typeface = loadFontOrFallback(WitR.font.montserrat_semi_bold, Typeface.DEFAULT_BOLD)
    }
    private val handlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 13f * scaledDensity
        typeface = loadFontOrFallback(WitR.font.montserrat_medium, Typeface.DEFAULT)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pillSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillSheenMatrix = Matrix()
    private var cachedPillSheenShader: LinearGradient? = null
    private val pillTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 12f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }

    private val revealClipPath = Path()
    private val pillRect = RectF()
    private val pillClipPath = Path()

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun configure(
        displayName: String,
        handle: String,
        switchingCaption: String,
        isPremium: Boolean,
        avatarBitmap: Bitmap?,
        @ColorInt accentColor: Int,
        @ColorInt textAccentColor: Int,
        @ColorInt veilColor: Int,
        isDark: Boolean,
        startOriginX: Float = Float.NaN,
        startOriginY: Float = Float.NaN,
        startAvatarDiameterPx: Float = 46f * density,
    ) {
        this.displayName = displayName
        this.handle = handle
        this.switchingCaption = switchingCaption
        this.isPremium = isPremium
        this.avatarBitmap = avatarBitmap
        this.avatarBitmapShader = avatarBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let {
            BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        this.accentColor = accentColor
        this.textAccentColor = textAccentColor
        this.veilColor = veilColor
        this.isDark = isDark
        this.startOriginX = startOriginX
        this.startOriginY = startOriginY
        this.startAvatarDiameterPx = startAvatarDiameterPx.coerceAtLeast(24f * density)

        veilPaint.color = veilColor
        avatarBgPaint.color = ColorUtils.blendARGB(veilColor, accentColor, if (isDark) 0.16f else 0.12f)
        avatarStrokePaint.color = if (isDark) {
            ColorUtils.blendARGB(accentColor, Color.WHITE, 0.35f)
        } else {
            ColorUtils.blendARGB(accentColor, Color.WHITE, 0.18f)
        }
        premiumBgPaint.color = ContextCompat.getColor(context, R.color.v3_gold)
        namePaint.color = ContextCompat.getColor(context, R.color.v3_text_1)
        handlePaint.color = ContextCompat.getColor(context, R.color.v3_text_2)
        pillBgPaint.color = ColorUtils.setAlphaComponent(accentColor, if (isDark) 40 else 24)
        pillStrokePaint.color = ColorUtils.setAlphaComponent(accentColor, if (isDark) 92 else 62)
        pillStrokePaint.strokeWidth = max(1f, density)
        pillTextPaint.color = textAccentColor

        rebuildCachedShaders()
        cachedCaptionWidthPx = -1f
        invalidate()
    }

    /** 释放前景持有的位图与着色器引用，避免宿主长期存活时滞留内存。 */
    fun releaseResources() {
        avatarBitmap = null
        avatarBitmapShader = null
        avatarFillPaint.shader = null
        auraShader = null
        auraShaderPaint.shader = null
        cachedFallbackHaloShader = null
        cachedFallbackRingShader = null
        cachedAvatarShadowShader = null
        cachedPillSheenShader = null
        fallbackHaloPaint.shader = null
        fallbackRingPaint.shader = null
        avatarShadowPaint.shader = null
        pillSheenPaint.shader = null
    }

    fun updateFrame(
        phase: Phase,
        rawProgress: Float,
        waveProgress: Float,
        waveRadiusPx: Float,
        shaderTimeSec: Float,
    ) {
        if (this.phase == Phase.HOLDING && phase == Phase.REVEALING) {
            revealStartBreatheScale = AccountSwitchMotionMath.holdBreatheScale(shaderTimeSec)
        } else if (phase != Phase.REVEALING) {
            revealStartBreatheScale = 1f
        }
        this.phase = phase
        this.rawProgress = rawProgress.coerceIn(0f, 1f)
        this.waveProgress = waveProgress.coerceIn(0f, 1f)
        this.syncedWaveRadiusPx = waveRadiusPx.coerceAtLeast(0f)
        this.shaderTimeSec = shaderTimeSec
        invalidate()
    }

    /** 目标头像停驻在屏幕中央时的垂直中心坐标（略高于几何中点，给下方名字与胶囊留出黄金比例呼吸感）。 */
    fun portalCenterY(heightPx: Float): Float = heightPx * 0.5f - 30f * density

    fun endAvatarRadiusPx(): Float = endAvatarDiameterPx * 0.5f

    fun startAvatarRadiusPx(): Float = startAvatarDiameterPx * 0.5f

    override fun onTouchEvent(event: MotionEvent): Boolean = true

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 2f || h < 2f) return

        val centerX = w * 0.5f
        val centerY = portalCenterY(h)
        val originX = if (startOriginX.isFinite()) startOriginX else centerX
        val originY = if (startOriginY.isFinite()) startOriginY else centerY
        val endRadius = endAvatarDiameterPx * 0.5f
        val startRadius = startAvatarDiameterPx * 0.5f

        val maxCornerR = AccountSwitchMotionMath.maxCornerDistance(w, h, originX, originY)
        val centerMaxCornerR = AccountSwitchMotionMath.maxCornerDistance(w, h, centerX, centerY)

        // 1. 可选底层幕布（Hold 帧全铺，或 API < 33 降级时用与光瞳同半径的平滑径向覆盖 / 径向揭露）
        if (drawVeilOnCanvas) {
            drawFallbackVeil(canvas, w, h, originX, originY, maxCornerR, centerX, centerY, centerMaxCornerR)
        }

        // 2. 基于线性 rawProgress 计算头像弧线轨迹、尺寸、标题与同半径光学环参数（彻底消除二次缓动卡顿）
        val avatarX: Float
        val avatarY: Float
        val avatarRadius: Float
        val avatarAlpha: Float
        val captionAlpha: Float
        val captionOffsetY: Float
        val haloAlpha: Float
        val stageAlpha: Float
        val shockOriginX: Float
        val shockOriginY: Float
        val shockRadius: Float
        val shockAlpha: Float

        when (phase) {
            Phase.DEPARTING -> {
                val flightT = AccountSwitchMotionMath.avatarFlightProgress(rawProgress)
                val dx = centerX - originX
                // 极轻盈的弧线上扬偏移，让头像从左侧列表行滑向居中舞台时富有物理灵动感
                val arcLift = sin(flightT * PI).toFloat() * min(22f * density, abs(dx) * 0.16f) * 0.55f
                avatarX = AccountSwitchMotionMath.lerp(originX, centerX, flightT)
                avatarY = AccountSwitchMotionMath.lerp(originY, centerY, flightT) - arcLift
                val baseRadius = AccountSwitchMotionMath.lerp(startRadius, endRadius, flightT)
                val settleOvershoot = AccountSwitchMotionMath.avatarSettleScale(rawProgress)
                avatarRadius = baseRadius * settleOvershoot
                // 原列表行头像已在起飞第 0 帧隐藏，这里直接 alpha = 1 零重影承接
                avatarAlpha = 1f
                captionAlpha = AccountSwitchMotionMath.departureCaptionAlpha(rawProgress)
                captionOffsetY = (1f - captionAlpha) * 14f * density
                haloAlpha = AccountSwitchMotionMath.departureHaloAlpha(rawProgress)
                stageAlpha = AccountSwitchMotionMath.departureStageAlpha(rawProgress)
                shockOriginX = originX
                shockOriginY = originY
                shockRadius = syncedWaveRadiusPx
                shockAlpha = AccountSwitchMotionMath.waveRingAlpha(waveProgress)
            }
            Phase.HOLDING -> {
                avatarX = centerX
                avatarY = centerY
                avatarRadius = endRadius * AccountSwitchMotionMath.holdBreatheScale(shaderTimeSec)
                avatarAlpha = 1f
                captionAlpha = 1f
                captionOffsetY = 0f
                haloAlpha = 1f
                stageAlpha = 1f
                shockOriginX = centerX
                shockOriginY = centerY
                shockRadius = 0f
                shockAlpha = 0f
            }
            Phase.REVEALING -> {
                val dissolve = AccountSwitchMotionMath.revealEmblemDissolve(rawProgress)
                val captionDissolve = AccountSwitchMotionMath.revealCaptionDissolve(rawProgress)
                avatarX = centerX
                avatarY = centerY
                // 从 HOLDING 结束当刻的真实呼吸尺度平滑过渡至脉冲微放，第 0 帧零尺寸硬跳
                val scale = AccountSwitchMotionMath.lerp(revealStartBreatheScale, 1.12f, dissolve)
                avatarRadius = endRadius * scale
                avatarAlpha = 1f - dissolve
                captionAlpha = 1f - captionDissolve
                captionOffsetY = -10f * density * captionDissolve
                // haloAlpha 严格从 1.0 起步平滑消融，无 1.0 -> 0.95 闪降
                haloAlpha = 1f - dissolve
                stageAlpha = AccountSwitchMotionMath.revealStageAlpha(rawProgress)
                shockOriginX = centerX
                shockOriginY = centerY
                shockRadius = syncedWaveRadiusPx
                shockAlpha = AccountSwitchMotionMath.waveRingAlpha(waveProgress)
            }
        }

        // 3. 工作室流光氛围 + 液态彩虹星环 + 逐像素同半径琉璃光瞳环
        if (haloAlpha > 0.002f || shockAlpha > 0.002f || stageAlpha > 0.002f) {
            drawAuraAndShockwave(
                canvas = canvas,
                width = w,
                height = h,
                centerX = avatarX,
                centerY = avatarY,
                shockOriginX = shockOriginX,
                shockOriginY = shockOriginY,
                avatarRadius = avatarRadius,
                shockRadius = shockRadius,
                haloAlpha = haloAlpha,
                shockAlpha = shockAlpha,
                stageAlpha = stageAlpha,
            )
        }

        // 4. 悬浮目标头像与 Premium 星标
        if (avatarAlpha > 0.002f) {
            drawAvatarEmblem(canvas, avatarX, avatarY, avatarRadius, avatarAlpha)
        }

        // 5. 账号名称 + @handle + 流光切换提示胶囊
        if (captionAlpha > 0.002f) {
            drawIdentityCaption(
                canvas = canvas,
                widthPx = w,
                centerX = centerX,
                topY = centerY + endRadius + 24f * density + captionOffsetY,
                alpha = captionAlpha,
                showSheen = phase == Phase.HOLDING || (phase == Phase.DEPARTING && captionAlpha > 0.5f),
            )
        }
    }

    private fun drawFallbackVeil(
        canvas: Canvas,
        w: Float,
        h: Float,
        originX: Float,
        originY: Float,
        maxCornerR: Float,
        centerX: Float,
        centerY: Float,
        centerMaxCornerR: Float,
    ) {
        when (phase) {
            Phase.HOLDING -> {
                veilPaint.alpha = 255
                canvas.drawRect(0f, 0f, w, h, veilPaint)
            }
            Phase.DEPARTING -> {
                val r = if (syncedWaveRadiusPx > 0f) {
                    syncedWaveRadiusPx
                } else {
                    AccountSwitchMotionMath.lerp(startAvatarDiameterPx * 0.35f, maxCornerR * 1.15f, waveProgress)
                }
                val bgFade = AccountSwitchMotionMath.smoothstep(
                    AccountSwitchMotionMath.segmentProgress(waveProgress, 0.58f, 0.96f),
                )
                if (bgFade > 0.004f) {
                    veilPaint.alpha = (bgFade * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(0f, 0f, w, h, veilPaint)
                }
                if (r > 1f) {
                    val circleGate = AccountSwitchMotionMath.smoothstep(
                        AccountSwitchMotionMath.segmentProgress(waveProgress, 0f, 0.10f),
                    )
                    veilPaint.alpha = (circleGate * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawCircle(originX, originY, r, veilPaint)
                }
            }
            Phase.REVEALING -> {
                val holeR = if (syncedWaveRadiusPx > 0f) {
                    syncedWaveRadiusPx
                } else {
                    AccountSwitchMotionMath.lerp(endAvatarDiameterPx * 0.44f, centerMaxCornerR * 1.15f, waveProgress)
                }
                val veilAlpha = 1f - AccountSwitchMotionMath.smoothstep(
                    AccountSwitchMotionMath.segmentProgress(waveProgress, 0.68f, 1.0f),
                )
                if (veilAlpha <= 0.004f) return
                veilPaint.alpha = (veilAlpha * 255f).roundToInt().coerceIn(0, 255)
                if (waveProgress <= 0.02f || holeR <= 1f) {
                    canvas.drawRect(0f, 0f, w, h, veilPaint)
                } else {
                    revealClipPath.rewind()
                    revealClipPath.addRect(0f, 0f, w, h, Path.Direction.CW)
                    revealClipPath.addCircle(centerX, centerY, holeR, Path.Direction.CCW)
                    revealClipPath.fillType = Path.FillType.EVEN_ODD
                    canvas.drawPath(revealClipPath, veilPaint)
                }
            }
        }
    }

    private fun drawAuraAndShockwave(
        canvas: Canvas,
        width: Float,
        height: Float,
        centerX: Float,
        centerY: Float,
        shockOriginX: Float,
        shockOriginY: Float,
        avatarRadius: Float,
        shockRadius: Float,
        haloAlpha: Float,
        shockAlpha: Float,
        stageAlpha: Float,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !auraShaderFailed) {
            if (drawAgslAura(
                    canvas = canvas,
                    width = width,
                    height = height,
                    centerX = centerX,
                    centerY = centerY,
                    shockOriginX = shockOriginX,
                    shockOriginY = shockOriginY,
                    avatarRadius = avatarRadius,
                    shockRadius = shockRadius,
                    haloAlpha = haloAlpha,
                    shockAlpha = shockAlpha,
                    stageAlpha = stageAlpha,
                )
            ) {
                return
            }
        }
        drawCanvasFallbackAura(
            canvas = canvas,
            centerX = centerX,
            centerY = centerY,
            shockOriginX = shockOriginX,
            shockOriginY = shockOriginY,
            avatarRadius = avatarRadius,
            shockRadius = shockRadius,
            haloAlpha = haloAlpha,
            shockAlpha = shockAlpha,
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawAgslAura(
        canvas: Canvas,
        width: Float,
        height: Float,
        centerX: Float,
        centerY: Float,
        shockOriginX: Float,
        shockOriginY: Float,
        avatarRadius: Float,
        shockRadius: Float,
        haloAlpha: Float,
        shockAlpha: Float,
        stageAlpha: Float,
    ): Boolean = runCatching {
        val shader = (auraShader as? RuntimeShader)
            ?: RuntimeShader(AccountSwitchShaders.PORTAL_AURA_AGSL).also {
                auraShader = it
                auraShaderPaint.shader = it
            }
        shader.setFloatUniform("uResolution", width, height)
        shader.setFloatUniform("uCenter", centerX, centerY)
        shader.setFloatUniform("uShockOrigin", shockOriginX, shockOriginY)
        shader.setFloatUniform("uAvatarRadius", avatarRadius)
        shader.setFloatUniform("uShockRadius", shockRadius)
        shader.setFloatUniform("uHaloAlpha", haloAlpha)
        shader.setFloatUniform("uShockAlpha", shockAlpha)
        shader.setFloatUniform("uStageAlpha", stageAlpha)
        shader.setFloatUniform("uTime", shaderTimeSec)
        shader.setFloatUniform("uDark", if (isDark) 1f else 0f)
        shader.setFloatUniform(
            "uAccent",
            Color.red(accentColor) / 255f,
            Color.green(accentColor) / 255f,
            Color.blue(accentColor) / 255f,
        )
        canvas.drawRect(0f, 0f, width, height, auraShaderPaint)
        true
    }.onFailure { error ->
        auraShaderFailed = true
        auraShader = null
        auraShaderPaint.shader = null
        Timber.w(error, "[accountSwitch] Portal aura AGSL shader unavailable; using canvas fallback")
    }.getOrDefault(false)

    private fun rebuildCachedShaders() {
        cachedFallbackHaloShader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, if (isDark) 104 else 64),
                ColorUtils.setAlphaComponent(accentColor, if (isDark) 32 else 18),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0.28f, 0.64f, 1f),
            Shader.TileMode.CLAMP,
        )
        cachedFallbackRingShader = SweepGradient(
            0f,
            0f,
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, 220),
                ColorUtils.setAlphaComponent(Color.WHITE, if (isDark) 210 else 155),
                ColorUtils.setAlphaComponent(accentColor, 95),
                ColorUtils.setAlphaComponent(accentColor, 220),
            ),
            floatArrayOf(0f, 0.34f, 0.68f, 1f),
        )
        cachedAvatarShadowShader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                ColorUtils.setAlphaComponent(if (isDark) Color.BLACK else accentColor, if (isDark) 120 else 44),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        cachedPillSheenShader = LinearGradient(
            -1f,
            0f,
            1f,
            0f,
            intArrayOf(
                Color.TRANSPARENT,
                ColorUtils.setAlphaComponent(if (isDark) Color.WHITE else accentColor, if (isDark) 58 else 46),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun drawCanvasFallbackAura(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        shockOriginX: Float,
        shockOriginY: Float,
        avatarRadius: Float,
        shockRadius: Float,
        haloAlpha: Float,
        shockAlpha: Float,
    ) {
        if (haloAlpha > 0.004f) {
            val haloAlphaInt = (haloAlpha * 255f).roundToInt().coerceIn(0, 255)
            val auraR = max(avatarRadius * 2.5f, 1f)
            val haloShader = cachedFallbackHaloShader
            if (haloShader != null) {
                fallbackHaloMatrix.setScale(auraR, auraR)
                fallbackHaloMatrix.postTranslate(centerX, centerY)
                haloShader.setLocalMatrix(fallbackHaloMatrix)
                fallbackHaloPaint.shader = haloShader
                fallbackHaloPaint.alpha = haloAlphaInt
                canvas.drawCircle(centerX, centerY, auraR, fallbackHaloPaint)
            }

            val ringShader = cachedFallbackRingShader
            if (ringShader != null) {
                fallbackRingMatrix.setRotate(shaderTimeSec * 105f)
                fallbackRingMatrix.postTranslate(centerX, centerY)
                ringShader.setLocalMatrix(fallbackRingMatrix)
                fallbackRingPaint.shader = ringShader
                fallbackRingPaint.alpha = haloAlphaInt
                fallbackRingPaint.strokeWidth = 2.8f * density
                canvas.drawCircle(centerX, centerY, avatarRadius * 1.12f, fallbackRingPaint)
                fallbackRingPaint.shader = null
            }
        }

        if (shockAlpha > 0.004f && shockRadius > 2f) {
            fallbackRingPaint.shader = null
            fallbackRingPaint.color = ColorUtils.setAlphaComponent(
                accentColor,
                (shockAlpha * if (isDark) 180f else 135f).roundToInt().coerceIn(0, 255),
            )
            fallbackRingPaint.strokeWidth = 3f * density
            canvas.drawCircle(shockOriginX, shockOriginY, shockRadius, fallbackRingPaint)
        }
    }

    private fun drawAvatarEmblem(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        alpha: Float,
    ) {
        val alphaInt = (alpha * 255f).roundToInt().coerceIn(0, 255)

        // 轻柔悬浮影，让头像（尤其是占位图）在舞台中央自带立体层次
        val shadowShader = cachedAvatarShadowShader
        if (shadowShader != null) {
            val shadowR = radius * 1.42f
            avatarShadowMatrix.setScale(shadowR, shadowR)
            avatarShadowMatrix.postTranslate(cx, cy + 5f * density)
            shadowShader.setLocalMatrix(avatarShadowMatrix)
            avatarShadowPaint.shader = shadowShader
            avatarShadowPaint.alpha = alphaInt
            canvas.drawCircle(cx, cy + 5f * density, shadowR, avatarShadowPaint)
        }

        avatarBgPaint.alpha = alphaInt
        canvas.drawCircle(cx, cy, radius, avatarBgPaint)

        val bmp = avatarBitmap
        val shader = avatarBitmapShader
        if (bmp != null && shader != null && !bmp.isRecycled) {
            val scale = max((radius * 2f) / bmp.width, (radius * 2f) / bmp.height)
            val dx = cx - bmp.width * scale * 0.5f
            val dy = cy - bmp.height * scale * 0.5f
            avatarShaderMatrix.setScale(scale, scale)
            avatarShaderMatrix.postTranslate(dx, dy)
            shader.setLocalMatrix(avatarShaderMatrix)
            avatarFillPaint.shader = shader
            avatarFillPaint.alpha = alphaInt
            canvas.drawCircle(cx, cy, radius - 1.5f * density, avatarFillPaint)
        }

        avatarStrokePaint.strokeWidth = 2.25f * density
        avatarStrokePaint.alpha = alphaInt
        canvas.drawCircle(cx, cy, radius, avatarStrokePaint)

        if (isPremium) {
            val badgeR = radius * 0.27f
            val bx = cx + radius * 0.70f
            val by = cy + radius * 0.70f
            premiumBgPaint.alpha = alphaInt
            canvas.drawCircle(bx, by, badgeR, premiumBgPaint)
            premiumStarPaint.textSize = badgeR * 1.15f
            premiumStarPaint.alpha = alphaInt
            val baseline = by - (premiumStarPaint.descent() + premiumStarPaint.ascent()) * 0.5f
            canvas.drawText("★", bx, baseline, premiumStarPaint)
        }
    }

    private fun ensureCaptionCache(widthPx: Float) {
        if (cachedCaptionWidthPx == widthPx) return
        cachedCaptionWidthPx = widthPx
        val maxTextW = (widthPx - 64f * density).coerceAtLeast(120f * density)
        cachedEllipsizedName = if (displayName.isNotBlank()) {
            TextUtils.ellipsize(displayName, namePaint, maxTextW, TextUtils.TruncateAt.END).toString()
        } else {
            ""
        }
        cachedEllipsizedHandle = if (handle.isNotBlank()) {
            val handleText = if (handle.startsWith("@")) handle else "@$handle"
            TextUtils.ellipsize(handleText, handlePaint, maxTextW, TextUtils.TruncateAt.END).toString()
        } else {
            ""
        }
        if (switchingCaption.isNotBlank()) {
            val pillMaxTextW = (maxTextW - 30f * density).coerceAtLeast(80f * density)
            cachedEllipsizedCaption = TextUtils.ellipsize(
                switchingCaption,
                pillTextPaint,
                pillMaxTextW,
                TextUtils.TruncateAt.END,
            ).toString()
            cachedCaptionPillW = pillTextPaint.measureText(cachedEllipsizedCaption) + 30f * density
        } else {
            cachedEllipsizedCaption = ""
            cachedCaptionPillW = 0f
        }
    }

    private fun drawIdentityCaption(
        canvas: Canvas,
        widthPx: Float,
        centerX: Float,
        topY: Float,
        alpha: Float,
        showSheen: Boolean,
    ) {
        ensureCaptionCache(widthPx)
        val alphaInt = (alpha * 255f).roundToInt().coerceIn(0, 255)

        var cursorY = topY
        if (cachedEllipsizedName.isNotEmpty()) {
            namePaint.alpha = alphaInt
            val fm = namePaint.fontMetrics
            cursorY -= fm.ascent
            canvas.drawText(cachedEllipsizedName, centerX, cursorY, namePaint)
            cursorY += fm.descent
        }

        if (cachedEllipsizedHandle.isNotEmpty()) {
            handlePaint.alpha = (alphaInt * 0.82f).roundToInt().coerceIn(0, 255)
            val fm = handlePaint.fontMetrics
            cursorY += 5f * density - fm.ascent
            canvas.drawText(cachedEllipsizedHandle, centerX, cursorY, handlePaint)
            cursorY += fm.descent
        }

        if (cachedEllipsizedCaption.isNotEmpty()) {
            val fm = pillTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val padV = 6.5f * density
            val pillW = cachedCaptionPillW
            val pillH = textH + padV * 2f
            val pillTop = cursorY + 15f * density
            pillRect.set(centerX - pillW * 0.5f, pillTop, centerX + pillW * 0.5f, pillTop + pillH)
            val cornerR = pillH * 0.5f

            val baseBgAlpha = if (isDark) 40 else 24
            val baseStrokeAlpha = if (isDark) 92 else 62
            pillBgPaint.alpha = (baseBgAlpha * alpha).roundToInt().coerceIn(0, 255)
            pillStrokePaint.alpha = (baseStrokeAlpha * alpha).roundToInt().coerceIn(0, 255)
            pillTextPaint.alpha = alphaInt

            canvas.drawRoundRect(pillRect, cornerR, cornerR, pillBgPaint)

            // 驻停期扫过胶囊的一束细腻流光
            val sheenShader = cachedPillSheenShader
            if (showSheen && sheenShader != null) {
                val sweep = ((shaderTimeSec * 0.85f) % 1.6f) - 0.3f
                val bandHalfW = max(pillW * 0.32f, 28f * density)
                val sheenCx = pillRect.left + sweep * pillW
                pillSheenMatrix.setScale(bandHalfW, 1f)
                pillSheenMatrix.postTranslate(sheenCx, pillRect.centerY())
                sheenShader.setLocalMatrix(pillSheenMatrix)
                pillSheenPaint.shader = sheenShader
                pillSheenPaint.alpha = alphaInt
                val save = canvas.save()
                pillClipPath.rewind()
                pillClipPath.addRoundRect(pillRect, cornerR, cornerR, Path.Direction.CW)
                canvas.clipPath(pillClipPath)
                canvas.drawRect(pillRect, pillSheenPaint)
                canvas.restoreToCount(save)
            }

            canvas.drawRoundRect(pillRect, cornerR, cornerR, pillStrokePaint)
            val textBaseline = pillRect.centerY() - (fm.descent + fm.ascent) * 0.5f
            canvas.drawText(cachedEllipsizedCaption, centerX, textBaseline, pillTextPaint)
        }
    }

    private fun loadFontOrFallback(fontRes: Int, fallback: Typeface): Typeface =
        runCatching { ResourcesCompat.getFont(context, fontRes) }.getOrNull() ?: fallback
}
