package ceui.pixiv.ui.discovery

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import androidx.core.graphics.withSave
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import kotlin.math.min

/**
 * Ambient starry twilight backdrop rendered behind the Hero artwork (and shown directly when
 * no live artwork is available yet or while Glide is loading). Derives its deep stage hues
 * from the active [V3Palette.primary] so every theme preset stays cohesive.
 */
internal class HeroAmbientBackdropView(
    context: Context,
    @param:ColorInt private val primaryColor: Int,
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arcPath = Path()

    private val stageLeft = darkStageTint(primaryColor, satScale = 0.58f, lum = 0.13f, hueDelta = -10f)
    private val stageMid = darkStageTint(primaryColor, satScale = 0.72f, lum = 0.19f, hueDelta = 14f)
    private val stageRight = darkStageTint(primaryColor, satScale = 0.80f, lum = 0.28f, hueDelta = 36f)
    private val glowColor = darkStageTint(primaryColor, satScale = 0.92f, lum = 0.56f, hueDelta = 24f)
    private val warmAccent = darkStageTint(primaryColor, satScale = 0.88f, lum = 0.62f, hueDelta = 155f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bgPaint.shader = LinearGradient(
            0f,
            h * 0.15f,
            w.toFloat(),
            h * 0.95f,
            intArrayOf(stageLeft, stageMid, stageRight),
            floatArrayOf(0f, 0.54f, 1f),
            Shader.TileMode.CLAMP,
        )
        glowPaint.shader = RadialGradient(
            w * 0.82f,
            h * 0.24f,
            maxOf(w, h) * 0.58f,
            intArrayOf(
                V3Palette.withAlpha(glowColor, 0.42f),
                V3Palette.withAlpha(warmAccent, 0.16f),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        // Shooting-star trail arcing toward top-right corner
        arcPath.reset()
        arcPath.moveTo(w * 0.54f, h * 0.56f)
        arcPath.quadTo(w * 0.76f, h * 0.24f, w * 0.96f, h * 0.10f)
        linePaint.strokeWidth = context.dpF(2.2f)
        linePaint.shader = LinearGradient(
            w * 0.54f,
            h * 0.56f,
            w * 0.96f,
            h * 0.10f,
            intArrayOf(Color.TRANSPARENT, Color.argb(110, 210, 240, 255), Color.argb(235, 255, 255, 255)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(arcPath, linePaint)

        // Subtle secondary horizon orbit arc
        arcPath.reset()
        arcPath.moveTo(w * 0.42f, h * 0.92f)
        arcPath.quadTo(w * 0.72f, h * 0.62f, w * 1.02f, h * 0.74f)
        linePaint.shader = null
        linePaint.color = Color.argb(46, 255, 255, 255)
        linePaint.strokeWidth = context.dpF(1.2f)
        canvas.drawPath(arcPath, linePaint)

        // Delicate star sparks
        drawFourPointStar(canvas, w * 0.61f, h * 0.48f, context.dpF(5.5f), 210)
        drawFourPointStar(canvas, w * 0.85f, h * 0.28f, context.dpF(4f), 175)
        starPaint.color = Color.argb(140, 255, 255, 255)
        canvas.drawCircle(w * 0.73f, h * 0.20f, context.dpF(1.4f), starPaint)
        canvas.drawCircle(w * 0.90f, h * 0.52f, context.dpF(1.6f), starPaint)
        canvas.drawCircle(w * 0.52f, h * 0.24f, context.dpF(1.2f), starPaint)
    }

    private fun drawFourPointStar(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
        starPaint.color = Color.argb(alpha, 240, 252, 255)
        val inner = r * 0.26f
        arcPath.reset()
        arcPath.moveTo(cx, cy - r)
        arcPath.lineTo(cx + inner, cy - inner)
        arcPath.lineTo(cx + r, cy)
        arcPath.lineTo(cx + inner, cy + inner)
        arcPath.lineTo(cx, cy + r)
        arcPath.lineTo(cx - inner, cy + inner)
        arcPath.lineTo(cx - r, cy)
        arcPath.lineTo(cx - inner, cy - inner)
        arcPath.close()
        canvas.drawPath(arcPath, starPaint)
    }
}

/**
 * Directional dark stage scrim layered over the Hero artwork so white typography stays >= 7:1
 * legible against bright illustrations while keeping the right side visually open.
 */
internal class HeroScrimView(
    context: Context,
    @param:ColorInt private val primaryColor: Int,
) : View(context) {

    private val horizontalPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val deepColor = darkStageTint(primaryColor, satScale = 0.52f, lum = 0.08f, hueDelta = -6f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val x0 = if (rtl) w.toFloat() else 0f
        val x1 = if (rtl) 0f else w.toFloat()
        horizontalPaint.shader = LinearGradient(
            x0,
            0f,
            x1,
            0f,
            intArrayOf(
                V3Palette.withAlpha(deepColor, 0.88f),
                V3Palette.withAlpha(deepColor, 0.72f),
                V3Palette.withAlpha(deepColor, 0.34f),
                V3Palette.withAlpha(deepColor, 0.08f),
            ),
            floatArrayOf(0f, 0.44f, 0.74f, 1f),
            Shader.TileMode.CLAMP,
        )
        bottomPaint.shader = LinearGradient(
            0f,
            h * 0.58f,
            0f,
            h.toFloat(),
            intArrayOf(Color.TRANSPARENT, V3Palette.withAlpha(deepColor, 0.30f)),
            null,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), horizontalPaint)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bottomPaint)
    }
}

/**
 * 60dp x 60dp miniature gallery badge rendered on the left of each ranking list card.
 *
 * Each [RankArtStyle] combines a curated luminous gradient, a subtle semantic geometric motif,
 * and a centered high-contrast vector glyph so every ranking has immediate visual identity
 * without firing 20 extra network requests.
 */
internal class RankingBadgeArtView(
    context: Context,
    private val style: RankArtStyle,
    @DrawableRes iconRes: Int,
    private val isDark: Boolean,
) : View(context) {

    private val gradientPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val motifPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1f).coerceAtLeast(1f)
        color = Color.argb(if (isDark) 38 else 48, 255, 255, 255)
    }
    private val clipPath = Path()
    private val bounds = RectF()
    private val workRect = RectF()
    private val iconDrawable: Drawable? = ContextCompat.getDrawable(context, iconRes)?.mutate()?.apply {
        setTint(Color.WHITE)
    }

    private val paletteColors = colorsForStyle(style, isDark)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        val radius = context.dpF(14f)
        clipPath.reset()
        clipPath.addRoundRect(bounds, radius, radius, Path.Direction.CW)

        gradientPaint.shader = LinearGradient(
            0f,
            0f,
            w.toFloat(),
            h.toFloat(),
            intArrayOf(paletteColors.start, paletteColors.end),
            null,
            Shader.TileMode.CLAMP,
        )
        glowPaint.shader = RadialGradient(
            w * 0.24f,
            h * 0.22f,
            min(w, h) * 0.85f,
            intArrayOf(V3Palette.withAlpha(paletteColors.glow, 0.56f), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.withSave {
            clipPath(clipPath)
            drawRect(bounds, gradientPaint)
            drawRect(bounds, glowPaint)
            drawMotif(this, w, h)

            // Soft luminous halo behind center icon for crisp readability
            motifPaint.style = Paint.Style.FILL
            motifPaint.color = Color.argb(32, 255, 255, 255)
            drawCircle(w * 0.5f, h * 0.5f, min(w, h) * 0.30f, motifPaint)

            iconDrawable?.let { d ->
                val iconSize = (min(w, h) * 0.44f).toInt()
                val left = ((w - iconSize) / 2f).toInt()
                val top = ((h - iconSize) / 2f).toInt()
                d.setBounds(left, top, left + iconSize, top + iconSize)
                d.draw(this)
            }
        }

        val inset = borderPaint.strokeWidth / 2f
        workRect.set(inset, inset, w - inset, h - inset)
        val radius = (context.dpF(14f) - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(workRect, radius, radius, borderPaint)
    }

    private fun drawMotif(canvas: Canvas, w: Float, h: Float) {
        val unit = min(w, h) / 60f
        motifPaint.style = Paint.Style.STROKE
        motifPaint.strokeWidth = 1.4f * unit
        motifPaint.color = Color.argb(52, 255, 255, 255)

        when (style) {
            RankArtStyle.AVG_STAR -> {
                canvas.drawCircle(w * 0.78f, h * 0.22f, 16f * unit, motifPaint)
                canvas.drawCircle(w * 0.20f, h * 0.84f, 11f * unit, motifPaint)
                drawDot(canvas, w * 0.22f, h * 0.24f, 2f * unit)
                drawDot(canvas, w * 0.80f, h * 0.78f, 1.6f * unit)
            }

            RankArtStyle.EYE_SPARK, RankArtStyle.CORPUS_RADAR -> {
                canvas.drawCircle(w * 0.5f, h * 0.5f, 24f * unit, motifPaint)
                motifPaint.color = Color.argb(30, 255, 255, 255)
                canvas.drawCircle(w * 0.5f, h * 0.5f, 31f * unit, motifPaint)
                drawDot(canvas, w * 0.82f, h * 0.22f, 2.2f * unit)
            }

            RankArtStyle.SINGLE_FRAME, RankArtStyle.WALLPAPER_DUAL -> {
                val pad = 7.5f * unit
                val corner = 9f * unit
                // Viewfinder corners framing the canvas
                canvas.drawLine(pad, pad + corner, pad, pad, motifPaint)
                canvas.drawLine(pad, pad, pad + corner, pad, motifPaint)
                canvas.drawLine(w - pad - corner, pad, w - pad, pad, motifPaint)
                canvas.drawLine(w - pad, pad, w - pad, pad + corner, motifPaint)
                canvas.drawLine(pad, h - pad - corner, pad, h - pad, motifPaint)
                canvas.drawLine(pad, h - pad, pad + corner, h - pad, motifPaint)
                canvas.drawLine(w - pad - corner, h - pad, w - pad, h - pad, motifPaint)
                canvas.drawLine(w - pad, h - pad, w - pad, h - pad - corner, motifPaint)
            }

            RankArtStyle.GALLERY_STACK, RankArtStyle.SERIES_SPINE -> {
                motifPaint.style = Paint.Style.FILL
                motifPaint.color = Color.argb(26, 255, 255, 255)
                canvas.withRotation(-10f, w * 0.5f, h * 0.5f) {
                    workRect.set(10f * unit, 8f * unit, 44f * unit, 44f * unit)
                    drawRoundRect(workRect, 7f * unit, 7f * unit, motifPaint)
                }
                canvas.withRotation(8f, w * 0.5f, h * 0.5f) {
                    workRect.set(16f * unit, 14f * unit, 52f * unit, 52f * unit)
                    drawRoundRect(workRect, 7f * unit, 7f * unit, motifPaint)
                }
            }

            RankArtStyle.CONSISTENT_STEPS, RankArtStyle.TRENDING_FLAME, RankArtStyle.RISING_SURGE -> {
                val barW = 6f * unit
                motifPaint.style = Paint.Style.FILL
                motifPaint.color = Color.argb(28, 255, 255, 255)
                val heights = floatArrayOf(14f, 22f, 28f, 36f)
                heights.forEachIndexed { idx, bh ->
                    val x = (10f + idx * 11f) * unit
                    workRect.set(x, h - bh * unit, x + barW, h + 4f * unit)
                    canvas.drawRoundRect(workRect, 3f * unit, 3f * unit, motifPaint)
                }
            }

            RankArtStyle.UGOIRA_FRAMES -> {
                motifPaint.style = Paint.Style.FILL
                motifPaint.color = Color.argb(46, 255, 255, 255)
                for (i in 0..3) {
                    val y = (9f + i * 13f) * unit
                    workRect.set(5f * unit, y, 9.5f * unit, y + 6f * unit)
                    canvas.drawRoundRect(workRect, 2f * unit, 2f * unit, motifPaint)
                    workRect.set(w - 9.5f * unit, y, w - 5f * unit, y + 6f * unit)
                    canvas.drawRoundRect(workRect, 2f * unit, 2f * unit, motifPaint)
                }
            }

            RankArtStyle.NOVEL_PAGES -> {
                motifPaint.color = Color.argb(38, 255, 255, 255)
                for (i in 0..3) {
                    val y = (13f + i * 11f) * unit
                    val endX = if (i == 3) w * 0.58f else w * 0.84f
                    canvas.drawLine(w * 0.16f, y, endX, y, motifPaint)
                }
            }

            RankArtStyle.NEW_BLOOM -> {
                canvas.drawArc(
                    -10f * unit,
                    18f * unit,
                    48f * unit,
                    76f * unit,
                    -70f,
                    140f,
                    false,
                    motifPaint,
                )
                drawDot(canvas, w * 0.78f, h * 0.24f, 2.2f * unit)
            }

            RankArtStyle.AI_PRISM -> {
                motifPaint.color = Color.argb(44, 255, 255, 255)
                canvas.withRotation(45f, w * 0.5f, h * 0.5f) {
                    workRect.set(14f * unit, 14f * unit, 46f * unit, 46f * unit)
                    drawRoundRect(workRect, 6f * unit, 6f * unit, motifPaint)
                }
                drawDot(canvas, w * 0.22f, h * 0.22f, 1.8f * unit)
                drawDot(canvas, w * 0.78f, h * 0.78f, 1.8f * unit)
            }

            RankArtStyle.ARTIST_CROWN, RankArtStyle.ARTIST_HUB_STAGE, RankArtStyle.TAG_LAYERS -> {
                motifPaint.color = Color.argb(40, 255, 255, 255)
                canvas.withRotation(-24f, w * 0.5f, h * 0.5f) {
                    workRect.set(4f * unit, 18f * unit, 56f * unit, 42f * unit)
                    drawOval(workRect, motifPaint)
                }
                drawDot(canvas, w * 0.80f, h * 0.22f, 2f * unit)
            }

            RankArtStyle.TAG_CONSTELLATION -> {
                motifPaint.color = Color.argb(82, 186, 230, 253)
                canvas.drawLine(w * 0.22f, h * 0.72f, w * 0.48f, h * 0.46f, motifPaint)
                canvas.drawLine(w * 0.48f, h * 0.46f, w * 0.78f, h * 0.26f, motifPaint)
                canvas.drawLine(w * 0.48f, h * 0.46f, w * 0.76f, h * 0.70f, motifPaint)
                canvas.drawCircle(w * 0.48f, h * 0.46f, 15f * unit, motifPaint)
                drawDot(canvas, w * 0.22f, h * 0.72f, 2.2f * unit)
                drawDot(canvas, w * 0.48f, h * 0.46f, 3.2f * unit)
                drawDot(canvas, w * 0.78f, h * 0.26f, 2.6f * unit)
                drawDot(canvas, w * 0.76f, h * 0.70f, 2.0f * unit)
            }

            RankArtStyle.YEAR_ARCHIVE -> {
                canvas.drawLine(6f * unit, h * 0.78f, w - 6f * unit, h * 0.78f, motifPaint)
                drawDot(canvas, w * 0.24f, h * 0.78f, 2.4f * unit)
                drawDot(canvas, w * 0.50f, h * 0.78f, 2.4f * unit)
                drawDot(canvas, w * 0.76f, h * 0.78f, 2.4f * unit)
                canvas.drawCircle(w * 0.82f, h * 0.20f, 12f * unit, motifPaint)
            }
        }
    }

    private fun drawDot(canvas: Canvas, x: Float, y: Float, r: Float) {
        val prevStyle = motifPaint.style
        motifPaint.style = Paint.Style.FILL
        motifPaint.color = Color.argb(120, 255, 255, 255)
        canvas.drawCircle(x, y, r, motifPaint)
        motifPaint.style = prevStyle
    }

    private data class BadgeGradient(
        @get:ColorInt val start: Int,
        @get:ColorInt val end: Int,
        @get:ColorInt val glow: Int,
    )

    private fun colorsForStyle(style: RankArtStyle, isDark: Boolean): BadgeGradient {
        val raw = when (style) {
            RankArtStyle.EYE_SPARK -> Triple(0xFF1E56D9.toInt(), 0xFF00B4D8.toInt(), 0xFF90E0EF.toInt())
            RankArtStyle.RISING_SURGE -> Triple(0xFFE11D48.toInt(), 0xFFF97316.toInt(), 0xFFFDE68A.toInt())
            RankArtStyle.SINGLE_FRAME -> Triple(0xFFD94862.toInt(), 0xFFF59E42.toInt(), 0xFFFFD8A8.toInt())
            RankArtStyle.GALLERY_STACK -> Triple(0xFF6C4CE0.toInt(), 0xFFA855F7.toInt(), 0xFFE9D5FF.toInt())
            RankArtStyle.CONSISTENT_STEPS -> Triple(0xFF0F766E.toInt(), 0xFF10B981.toInt(), 0xFFA7F3D0.toInt())
            RankArtStyle.WALLPAPER_DUAL -> Triple(0xFF1D4ED8.toInt(), 0xFF0EA5E9.toInt(), 0xFFBAE6FD.toInt())
            RankArtStyle.UGOIRA_FRAMES -> Triple(0xFF9333EA.toInt(), 0xFFEC4899.toInt(), 0xFFFBCFE8.toInt())
            RankArtStyle.SERIES_SPINE -> Triple(0xFFD97706.toInt(), 0xFFEA580C.toInt(), 0xFFFDE68A.toInt())
            RankArtStyle.NOVEL_PAGES -> Triple(0xFF3730A3.toInt(), 0xFF4F46E5.toInt(), 0xFFC7D2FE.toInt())
            RankArtStyle.AI_PRISM -> Triple(0xFF4338CA.toInt(), 0xFF06B6D4.toInt(), 0xFFA5F3FC.toInt())
            RankArtStyle.ARTIST_CROWN -> Triple(0xFF6D28D9.toInt(), 0xFF8B5CF6.toInt(), 0xFFDDD6FE.toInt())
            RankArtStyle.ARTIST_HUB_STAGE -> Triple(0xFF9D174D.toInt(), 0xFF7C3AED.toInt(), 0xFFFBCFE8.toInt())
            RankArtStyle.TRENDING_FLAME -> Triple(0xFFDC2626.toInt(), 0xFFF97316.toInt(), 0xFFFED7AA.toInt())
            RankArtStyle.AVG_STAR -> Triple(0xFFB45309.toInt(), 0xFFEAB308.toInt(), 0xFFFEF08A.toInt())
            RankArtStyle.TAG_LAYERS -> Triple(0xFF0E7490.toInt(), 0xFF14B8A6.toInt(), 0xFF99F6E4.toInt())
            RankArtStyle.TAG_CONSTELLATION -> Triple(0xFF1E1B4B.toInt(), 0xFF4F46E5.toInt(), 0xFF7DD3FC.toInt())
            RankArtStyle.CORPUS_RADAR -> Triple(0xFFBE185D.toInt(), 0xFFF43F5E.toInt(), 0xFFFECDD3.toInt())
            RankArtStyle.NEW_BLOOM -> Triple(0xFF047857.toInt(), 0xFF34D399.toInt(), 0xFFA7F3D0.toInt())
            RankArtStyle.YEAR_ARCHIVE -> Triple(0xFF78350F.toInt(), 0xFFD97706.toInt(), 0xFFFDE68A.toInt())
        }
        return if (isDark) {
            BadgeGradient(
                start = tuneDarkBadge(raw.first),
                end = tuneDarkBadge(raw.second),
                glow = raw.third,
            )
        } else {
            BadgeGradient(start = raw.first, end = raw.second, glow = raw.third)
        }
    }

    private fun tuneDarkBadge(@ColorInt color: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        hsl[1] = (hsl[1] * 0.90f).coerceIn(0.35f, 0.82f)
        hsl[2] = (hsl[2] * 0.86f).coerceIn(0.24f, 0.50f)
        return ColorUtils.HSLToColor(hsl)
    }
}

@ColorInt
internal fun darkStageTint(
    @ColorInt seed: Int,
    satScale: Float,
    lum: Float,
    hueDelta: Float = 0f,
): Int {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(seed, hsl)
    // Near-achromatic themes (e.g. pure white / gray custom themes) fall back to calm indigo-night sky
    val isNeutral = hsl[1] < 0.08f
    val baseHue = if (isNeutral) 224f else hsl[0]
    val baseSat = if (isNeutral) 0.56f else hsl[1]
    hsl[0] = ((baseHue + hueDelta) % 360f + 360f) % 360f
    hsl[1] = (baseSat * satScale).coerceIn(0.22f, 0.85f)
    hsl[2] = lum.coerceIn(0.06f, 0.72f)
    return ColorUtils.HSLToColor(hsl)
}
