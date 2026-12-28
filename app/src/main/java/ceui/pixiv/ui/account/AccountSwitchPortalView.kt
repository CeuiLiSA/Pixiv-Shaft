package ceui.pixiv.ui.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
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
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import timber.log.Timber

/**
 * 账号切换跃迁前景覆盖视图，挂载于 `android.R.id.content` 顶层。
 *
 * 承担三项职责：
 * 1. 绘制 [AccountSwitchShaders.PORTAL_AURA_AGSL] 驱动的棱镜旋转光环、宽银幕柔光束与同步焦散冲击波环
 *    （API 24–32 自动降级为 Canvas 径向 + 扫掠光环，保证低版本视觉结构一致）；
 * 2. 呈现目标账号圆形头像（离场段从点击行原位起飞并放大至屏幕中央，交接期居中呼吸，入场段随光波淡出）、
 *    主题色圆环描边、可选金色 Premium 星标、账号昵称、`@handle` 与切换提示胶囊；
 * 3. 在 API 24–32 或 Hold 交接帧提供严丝合缝的 [veilColor] 幕布绘制与径向裁切揭露，确保跨 Activity 零闪烁。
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
    private var progress: Float = 0f
    private var shaderTimeSec: Float = 0f

    private var startOriginX: Float = Float.NaN
    private var startOriginY: Float = Float.NaN
    private var startAvatarDiameterPx: Float = 46f * density
    private val endAvatarDiameterPx: Float = 84f * density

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
     * 当 `false` 时，由底层真实视图树的 `CONTENT_WARP_AGSL` RenderEffect 负责绘制幕布与扭曲画面。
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
        textSize = 21f * scaledDensity
        typeface = loadFontOrFallback(WitR.font.montserrat_semi_bold, Typeface.DEFAULT_BOLD)
    }
    private val handlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 13f * scaledDensity
        typeface = loadFontOrFallback(WitR.font.montserrat_medium, Typeface.DEFAULT)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pillTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 12f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }

    private val revealClipPath = Path()
    private val pillRect = RectF()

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
        avatarBgPaint.color = ColorUtils.blendARGB(veilColor, accentColor, if (isDark) 0.18f else 0.14f)
        avatarStrokePaint.color = if (isDark) {
            ColorUtils.blendARGB(accentColor, Color.WHITE, 0.25f)
        } else {
            accentColor
        }
        premiumBgPaint.color = ContextCompat.getColor(context, R.color.v3_gold)
        namePaint.color = ContextCompat.getColor(context, R.color.v3_text_1)
        handlePaint.color = ContextCompat.getColor(context, R.color.v3_text_2)
        pillBgPaint.color = ColorUtils.setAlphaComponent(accentColor, if (isDark) 46 else 32)
        pillStrokePaint.color = ColorUtils.setAlphaComponent(accentColor, if (isDark) 84 else 58)
        pillStrokePaint.strokeWidth = max(1f, density)
        pillTextPaint.color = textAccentColor

        rebuildFallbackShaders()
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
        fallbackHaloPaint.shader = null
        fallbackRingPaint.shader = null
    }

    fun updateFrame(phase: Phase, progress: Float, shaderTimeSec: Float) {
        this.phase = phase
        this.progress = progress.coerceIn(0f, 1f)
        this.shaderTimeSec = shaderTimeSec
        invalidate()
    }

    /** 目标头像停驻在屏幕中央时的垂直中心坐标（略高于几何中点，给下方名字与胶囊留出黄金比例呼吸感）。 */
    fun portalCenterY(heightPx: Float): Float = heightPx * 0.5f - 28f * density

    override fun onTouchEvent(event: MotionEvent): Boolean = true

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 2f || h < 2f) return

        val centerX = w * 0.5f
        val centerY = portalCenterY(h)
        val originX = if (startOriginX.isFinite()) startOriginX else centerX
        val originY = if (startOriginY.isFinite()) startOriginY else centerY

        val maxCornerR = maxCornerDistance(w, h, originX, originY)
        val centerMaxCornerR = maxCornerDistance(w, h, centerX, centerY)

        // 1. 可选底层幕布（Hold 帧全铺，或 API < 33 降级时用平滑径向覆盖 / 径向揭露）
        if (drawVeilOnCanvas) {
            drawFallbackVeil(canvas, w, h, originX, originY, maxCornerR, centerX, centerY, centerMaxCornerR)
        }

        // 2. 计算当前帧头像位置、半径、光环与冲击波参数
        val avatarX: Float
        val avatarY: Float
        val avatarRadius: Float
        val avatarAlpha: Float
        val captionAlpha: Float
        val captionOffsetY: Float
        val haloAlpha: Float
        val shockOriginX: Float
        val shockOriginY: Float
        val shockRadius: Float
        val shockAlpha: Float

        when (phase) {
            Phase.DEPARTING -> {
                val flightT = AccountSwitchMotionMath.avatarFlightProgress(progress)
                avatarX = AccountSwitchMotionMath.lerp(originX, centerX, flightT)
                avatarY = AccountSwitchMotionMath.lerp(originY, centerY, flightT)
                avatarRadius = AccountSwitchMotionMath.lerp(
                    startAvatarDiameterPx * 0.5f,
                    endAvatarDiameterPx * 0.5f,
                    flightT,
                )
                avatarAlpha = AccountSwitchMotionMath.smoothstep(
                    AccountSwitchMotionMath.segmentProgress(progress, 0f, 0.14f),
                )
                captionAlpha = AccountSwitchMotionMath.departureCaptionAlpha(progress)
                captionOffsetY = (1f - captionAlpha) * 16f * density
                haloAlpha = AccountSwitchMotionMath.departureHaloAlpha(progress)
                shockOriginX = originX
                shockOriginY = originY
                shockRadius = AccountSwitchMotionMath.lerp(startAvatarDiameterPx * 0.35f, maxCornerR * 1.12f, progress)
                shockAlpha = sin(progress * PI).toFloat().coerceIn(0f, 1f)
            }
            Phase.HOLDING -> {
                avatarX = centerX
                avatarY = centerY
                val breathe = 1f + 0.015f * sin(shaderTimeSec * 4.0f)
                avatarRadius = endAvatarDiameterPx * 0.5f * breathe
                avatarAlpha = 1f
                captionAlpha = 1f
                captionOffsetY = 0f
                haloAlpha = 1f
                shockOriginX = centerX
                shockOriginY = centerY
                shockRadius = 0f
                shockAlpha = 0f
            }
            Phase.REVEALING -> {
                val dissolve = AccountSwitchMotionMath.revealEmblemDissolve(progress)
                avatarX = centerX
                avatarY = centerY
                avatarRadius = endAvatarDiameterPx * 0.5f * (1f + 0.14f * dissolve)
                avatarAlpha = 1f - dissolve
                captionAlpha = 1f - AccountSwitchMotionMath.revealCaptionDissolve(progress)
                captionOffsetY = -12f * density * AccountSwitchMotionMath.revealCaptionDissolve(progress)
                haloAlpha = (1f - dissolve) * 0.95f
                shockOriginX = centerX
                shockOriginY = centerY
                shockRadius = AccountSwitchMotionMath.lerp(endAvatarDiameterPx * 0.38f, centerMaxCornerR * 1.14f, progress)
                shockAlpha = sin(progress * PI).toFloat().coerceIn(0f, 1f)
            }
        }

        // 3. 棱镜光环 + 焦散冲击波环（API 33+ 走 PORTAL_AURA_AGSL，低版本走 Canvas 渐变光环）
        if (haloAlpha > 0.002f || shockAlpha > 0.002f) {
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
            )
        }

        // 4. 悬浮目标头像与 Premium 星标
        if (avatarAlpha > 0.002f) {
            drawAvatarEmblem(canvas, avatarX, avatarY, avatarRadius, avatarAlpha)
        }

        // 5. 账号名称 + @handle + 切换提示胶囊
        if (captionAlpha > 0.002f) {
            drawIdentityCaption(canvas, w, centerX, centerY + endAvatarDiameterPx * 0.5f + 24f * density + captionOffsetY, captionAlpha)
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
                val r = AccountSwitchMotionMath.lerp(0f, maxCornerR * 1.15f, progress)
                val bgFade = AccountSwitchMotionMath.smoothstep(
                    AccountSwitchMotionMath.segmentProgress(progress, 0.55f, 0.96f),
                )
                if (bgFade > 0.004f) {
                    veilPaint.alpha = (bgFade * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(0f, 0f, w, h, veilPaint)
                }
                if (r > 1f) {
                    veilPaint.alpha = 255
                    canvas.drawCircle(originX, originY, r, veilPaint)
                }
            }
            Phase.REVEALING -> {
                val holeR = AccountSwitchMotionMath.lerp(0f, centerMaxCornerR * 1.15f, progress)
                val veilAlpha = 1f - AccountSwitchMotionMath.smoothstep(
                    AccountSwitchMotionMath.segmentProgress(progress, 0.62f, 1.0f),
                )
                if (veilAlpha <= 0.004f) return
                veilPaint.alpha = (veilAlpha * 255f).roundToInt().coerceIn(0, 255)
                if (holeR <= 1f) {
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

    private fun rebuildFallbackShaders() {
        cachedFallbackHaloShader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, if (isDark) 110 else 72),
                ColorUtils.setAlphaComponent(accentColor, if (isDark) 36 else 22),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0.25f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        )
        cachedFallbackRingShader = SweepGradient(
            0f,
            0f,
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, 210),
                ColorUtils.setAlphaComponent(Color.WHITE, if (isDark) 180 else 120),
                ColorUtils.setAlphaComponent(accentColor, 90),
                ColorUtils.setAlphaComponent(accentColor, 210),
            ),
            floatArrayOf(0f, 0.35f, 0.70f, 1f),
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
            val auraR = max(avatarRadius * 2.7f, 1f)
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
                fallbackRingMatrix.setRotate(shaderTimeSec * 90f)
                fallbackRingMatrix.postTranslate(centerX, centerY)
                ringShader.setLocalMatrix(fallbackRingMatrix)
                fallbackRingPaint.shader = ringShader
                fallbackRingPaint.alpha = haloAlphaInt
                fallbackRingPaint.strokeWidth = 3f * density
                canvas.drawCircle(centerX, centerY, avatarRadius * 1.16f, fallbackRingPaint)
                fallbackRingPaint.shader = null
            }
        }

        if (shockAlpha > 0.004f && shockRadius > 2f) {
            fallbackRingPaint.shader = null
            fallbackRingPaint.color = ColorUtils.setAlphaComponent(
                accentColor,
                (shockAlpha * if (isDark) 170f else 130f).roundToInt().coerceIn(0, 255),
            )
            fallbackRingPaint.strokeWidth = 3.5f * density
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

        avatarStrokePaint.strokeWidth = 2.5f * density
        avatarStrokePaint.alpha = alphaInt
        canvas.drawCircle(cx, cy, radius, avatarStrokePaint)

        if (isPremium) {
            val badgeR = radius * 0.28f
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
            val pillMaxTextW = (maxTextW - 28f * density).coerceAtLeast(80f * density)
            cachedEllipsizedCaption = TextUtils.ellipsize(
                switchingCaption,
                pillTextPaint,
                pillMaxTextW,
                TextUtils.TruncateAt.END,
            ).toString()
            cachedCaptionPillW = pillTextPaint.measureText(cachedEllipsizedCaption) + 28f * density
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
            handlePaint.alpha = (alphaInt * 0.85f).roundToInt().coerceIn(0, 255)
            val fm = handlePaint.fontMetrics
            cursorY += 6f * density - fm.ascent
            canvas.drawText(cachedEllipsizedHandle, centerX, cursorY, handlePaint)
            cursorY += fm.descent
        }

        if (cachedEllipsizedCaption.isNotEmpty()) {
            val fm = pillTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val padV = 6f * density
            val pillW = cachedCaptionPillW
            val pillH = textH + padV * 2f
            val pillTop = cursorY + 14f * density
            pillRect.set(centerX - pillW * 0.5f, pillTop, centerX + pillW * 0.5f, pillTop + pillH)
            val cornerR = pillH * 0.5f

            val baseBgAlpha = if (isDark) 46 else 32
            val baseStrokeAlpha = if (isDark) 84 else 58
            pillBgPaint.alpha = (baseBgAlpha * alpha).roundToInt().coerceIn(0, 255)
            pillStrokePaint.alpha = (baseStrokeAlpha * alpha).roundToInt().coerceIn(0, 255)
            pillTextPaint.alpha = alphaInt

            canvas.drawRoundRect(pillRect, cornerR, cornerR, pillBgPaint)
            canvas.drawRoundRect(pillRect, cornerR, cornerR, pillStrokePaint)
            val textBaseline = pillRect.centerY() - (fm.descent + fm.ascent) * 0.5f
            canvas.drawText(cachedEllipsizedCaption, centerX, textBaseline, pillTextPaint)
        }
    }

    private fun loadFontOrFallback(fontRes: Int, fallback: Typeface): Typeface =
        runCatching { ResourcesCompat.getFont(context, fontRes) }.getOrNull() ?: fallback

    private fun maxCornerDistance(w: Float, h: Float, ox: Float, oy: Float): Float {
        val d0 = hypot(ox, oy)
        val d1 = hypot(w - ox, oy)
        val d2 = hypot(ox, h - oy)
        val d3 = hypot(w - ox, h - oy)
        return max(max(d0, d1), max(d2, d3))
    }
}
