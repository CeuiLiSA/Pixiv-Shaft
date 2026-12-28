package ceui.pixiv.witstudio.widget.internal

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Cached outer-only Gaussian drop shadow for floating Liquid Glass surfaces.
 *
 * Android's built-in `View.elevation` uses a fixed top-center point light that
 * flattens shadows near the top of the screen (e.g., header back buttons) and
 * stretches them near the bottom. Pre-rendering a wide, soft halo into a padded
 * bitmap with the interior punched clear produces uniform, iOS-26-matched
 * floating glass separation at any screen position without tinting the
 * translucent lens inside.
 */
internal class WitLiquidGlassShadow {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val destRect = RectF()
    private var image: Bitmap? = null
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedRadius = -1f
    private var cachedDensity = -1f
    private var cachedDark = false

    fun update(width: Int, height: Int, radius: Float, density: Float, dark: Boolean) {
        if (image != null &&
            cachedWidth == width &&
            cachedHeight == height &&
            cachedRadius == radius &&
            cachedDensity == density &&
            cachedDark == dark
        ) {
            return
        }
        clear()
        if (width <= 0 || height <= 0 || density <= 0f) return
        if (WitLiquidGlassBudget.patchPixels(width, height, density, MAX_BITMAP_EDGE) == 0L) return

        // A 14dp Gaussian halo is low-frequency; rendering at ~1.5px/dp (0.5x on 3x phones)
        // cuts CPU BlurMaskFilter time ~8x and shadow bitmap RAM 4x while keeping the interior
        // punch-out precision within 0.5dp (strictly under the glass specular rim).
        val scale = (TARGET_SHADOW_DENSITY / density).coerceIn(MIN_SHADOW_SCALE, 1f)
        val scaledDensity = density * scale
        val scaledPad = ceil(PADDING_DP * scaledDensity).toInt().coerceAtLeast(2)
        val scaledW = ceil(width * scale).toInt().coerceAtLeast(1)
        val scaledH = ceil(height * scale).toInt().coerceAtLeast(1)
        val bw = scaledW + scaledPad * 2
        val bh = scaledH + scaledPad * 2
        if (bw > MAX_BITMAP_EDGE || bh > MAX_BITMAP_EDGE || bw.toLong() * bh.toLong() > MAX_BITMAP_PIXELS) {
            return
        }

        val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        bitmap.density = Bitmap.DENSITY_NONE
        val canvas = Canvas(bitmap)
        val scaledRadius = radius * scale
        val bounds = RectF(
            scaledPad.toFloat(),
            scaledPad.toFloat(),
            scaledPad + width * scale,
            scaledPad + height * scale,
        )
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun drawHalo(offsetYDp: Float, sigmaDp: Float, color: Int) {
            shadowPaint.color = color
            shadowPaint.maskFilter = BlurMaskFilter(blurRadiusForSigma(sigmaDp * scaledDensity), BlurMaskFilter.Blur.NORMAL)
            canvas.save()
            canvas.translate(0f, offsetYDp * scaledDensity)
            canvas.drawRoundRect(bounds, scaledRadius, scaledRadius, shadowPaint)
            canvas.restore()
        }

        if (dark) {
            // Soft grounding elevation for dark translucent glass over textured or tinted backdrops.
            drawHalo(offsetYDp = 5.5f, sigmaDp = 13.5f, color = 0x38000000)
        } else {
            // Single wide, pillowy Gaussian halo matching iOS 26 Liquid Glass light-mode shadow
            // (~24dp soft falloff, no tight dark crease right outside the rim).
            drawHalo(offsetYDp = 5.5f, sigmaDp = 14.0f, color = 0x10000000)
        }

        // Punch out the interior so the shadow never darkens translucent or refracted glass.
        val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.TRANSPARENT
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        canvas.drawRoundRect(bounds, scaledRadius, scaledRadius, clearPaint)

        val unscaledPad = scaledPad / scale
        destRect.set(
            -unscaledPad,
            -unscaledPad,
            (scaledW + scaledPad) / scale,
            (scaledH + scaledPad) / scale,
        )
        image = bitmap
        cachedWidth = width
        cachedHeight = height
        cachedRadius = radius
        cachedDensity = density
        cachedDark = dark
    }

    fun draw(canvas: Canvas, alpha: Float = 1f) {
        val bitmap = image ?: return
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        if (a <= 0) return
        paint.alpha = a
        canvas.drawBitmap(bitmap, null, destRect, paint)
        paint.alpha = 255
    }

    fun clear() {
        image?.recycle()
        image = null
        cachedWidth = 0
        cachedHeight = 0
        cachedRadius = -1f
        cachedDensity = -1f
    }

    private companion object {
        const val PADDING_DP = 38f
        const val TARGET_SHADOW_DENSITY = 1.5f
        const val MIN_SHADOW_SCALE = 0.35f
        const val MAX_BITMAP_EDGE = 2_048
        const val MAX_BITMAP_PIXELS = 1_600_000L

        // Skia BlurMaskFilter converts radius to sigma via: sigma = radius * 0.57735 + 0.5.
        fun blurRadiusForSigma(sigmaPx: Float): Float = ((sigmaPx - 0.5f) / 0.57735f).coerceAtLeast(0.5f)
    }
}
