package ceui.pixiv.chat.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font

/**
 * Shared chrome overlay painter for chat photo bubbles (used by both [ChatAttachmentView] and
 * [ChatForwardDetailFragment]): draws the WeChat/QQ-style frosted「长图」pill badge (with zero extra
 * child views) and crisp 1px hairline border so white screenshots never melt into light surfaces.
 */
internal class ChatPhotoOverlayPainter(
    context: Context,
    palette: V3Palette,
    private val cornerRadiusPx: Float,
) {
    private val density = context.resources.displayMetrics.density
    private val borderStrokePx = maxOf(1f, 0.75f * density)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderStrokePx
        color = if (palette.isDark) 0x24FFFFFF else 0x16000000
    }
    private val borderRect = RectF()

    private val longBadgeText = context.getString(R.string.chat_long_image_badge)
    private val longBadgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x9912111A.toInt()
    }
    private val longBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, 0.5f * density)
        color = 0x38FFFFFF
    }
    private val longBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10.5f * context.resources.displayMetrics.scaledDensity
        typeface = context.v3Font(600)
    }
    private val longBadgeRect = RectF()

    fun draw(canvas: Canvas, width: Int, height: Int, isRtl: Boolean, showLongBadge: Boolean) {
        if (width <= 0 || height <= 0) return
        if (showLongBadge) {
            drawLongBadge(canvas, width, height, isRtl)
        }
        val inset = borderStrokePx * 0.5f
        borderRect.set(inset, inset, width - inset, height - inset)
        canvas.drawRoundRect(borderRect, cornerRadiusPx - inset, cornerRadiusPx - inset, borderPaint)
    }

    private fun drawLongBadge(canvas: Canvas, w: Int, h: Int, isRtl: Boolean) {
        val textW = longBadgeTextPaint.measureText(longBadgeText)
        val padH = 6.5f * density
        val pillH = 19f * density
        val pillW = textW + padH * 2f
        val margin = 8f * density
        if (pillW + margin * 2f > w || pillH + margin * 2f > h) return

        val left = if (isRtl) w - margin - pillW else margin
        val top = h - margin - pillH
        longBadgeRect.set(left, top, left + pillW, top + pillH)
        val radius = 6f * density
        canvas.drawRoundRect(longBadgeRect, radius, radius, longBadgeFillPaint)
        canvas.drawRoundRect(longBadgeRect, radius, radius, longBadgeStrokePaint)

        val fm = longBadgeTextPaint.fontMetrics
        val baseline = longBadgeRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(longBadgeText, longBadgeRect.left + padH, baseline, longBadgeTextPaint)
    }
}

/**
 * V3 聊天图片优雅加载占位（对齐 `FeedSkeletonView` 视觉哲学）：
 * - 摒弃刺眼粉底死块，改用低饱和中性画廊表面（仅叠加 3% 主题温度）+ GPU 倾斜流光扫过；
 * - 中央叠极轻的半透明相册轮廓（失败时平滑切换为可点击重试图标）；
 * - 完全不透明（`alpha = 255`），日夜双模明度分明，且在无动画/静态时自动退化为干净静态底。
 */
internal class ChatPhotoShimmerDrawable(
    context: Context,
    palette: V3Palette,
) : Drawable() {

    private val density = context.resources.displayMetrics.density

    val baseColor: Int = if (palette.isDark) {
        ColorUtils.compositeColors(V3Palette.withAlpha(palette.primary, 0.05f), 0xFF23232B.toInt())
    } else {
        ColorUtils.compositeColors(V3Palette.withAlpha(palette.primary, 0.03f), 0xFFECECF0.toInt())
    }

    private val highlightColor: Int = if (palette.isDark) {
        ColorUtils.compositeColors(V3Palette.withAlpha(palette.primary, 0.08f), 0xFF33333F.toInt())
    } else {
        ColorUtils.compositeColors(V3Palette.withAlpha(palette.primary, 0.02f), 0xFFF8F8FB.toInt())
    }

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        style = Paint.Style.FILL
    }
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shimmerMatrix = Matrix()
    private var shimmerShader: LinearGradient? = null
    private var lastShaderWidth = 0
    private var lastShaderHeight = 0

    private val photoIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_setcat_photo)?.mutate()?.apply {
        setTint(ContextCompat.getColor(context, R.color.v3_text_3))
        alpha = if (palette.isDark) 72 else 82
    }
    private val retryIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_v3_restart)?.mutate()?.apply {
        setTint(ContextCompat.getColor(context, R.color.v3_text_2))
        alpha = 190
    }

    var shimmerFraction: Float = -1f
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    var failed: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0) return

        val fraction = shimmerFraction
        if (!failed && fraction >= 0f) {
            ensureShader(w, h)
            val bandW = w * 0.65f
            val travel = w + bandW * 2f
            shimmerMatrix.setTranslate(b.left - bandW + travel * fraction, b.top.toFloat())
            shimmerShader?.setLocalMatrix(shimmerMatrix)
            canvas.drawRect(b, shimmerPaint)
        } else {
            canvas.drawRect(b, basePaint)
        }

        val minSide = minOf(w, h)
        if (minSide >= (44 * density).toInt()) {
            val icon = if (failed) retryIcon else photoIcon
            if (icon != null) {
                val iconDp = if (minSide >= (100 * density).toInt()) 24 else 18
                val size = (iconDp * density + 0.5f).toInt()
                val left = b.left + (w - size) / 2
                val top = b.top + (h - size) / 2
                icon.setBounds(left, top, left + size, top + size)
                icon.draw(canvas)
            }
        }
    }

    private fun ensureShader(w: Int, h: Int) {
        if (shimmerShader != null && lastShaderWidth == w && lastShaderHeight == h) return
        lastShaderWidth = w
        lastShaderHeight = h
        val bandW = (w * 0.65f).coerceAtLeast(1f)
        val slantY = (h * 0.16f).coerceAtMost(bandW * 0.35f)
        shimmerShader = LinearGradient(
            0f,
            0f,
            bandW,
            slantY,
            intArrayOf(baseColor, highlightColor, baseColor),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        shimmerPaint.shader = shimmerShader
    }

    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        shimmerPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        shimmerPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
