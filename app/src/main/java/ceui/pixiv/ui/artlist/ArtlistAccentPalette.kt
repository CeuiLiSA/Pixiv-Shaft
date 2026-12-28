package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.PaintDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.os.Build
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import ceui.lisa.R
import ceui.pixiv.utils.DateParse
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

internal data class ArtlistTagChipColors(
    @get:ColorInt val fill: Int,
    @get:ColorInt val stroke: Int,
    @get:ColorInt val hashColor: Int,
    @get:ColorInt val textColor: Int,
)

/**
 * Extracts a vivid, balanced accent hue from a cover bitmap by sampling up to 24x24 pixels
 * into 12 hue sectors. Falls back to [fallback] for monochrome or near-gray artwork.
 */
@ColorInt
internal fun extractCoverAccentColor(bitmap: Bitmap?, @ColorInt fallback: Int): Int {
    if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
        return fallback
    }
    val stepX = max(1, bitmap.width / 24)
    val stepY = max(1, bitmap.height / 24)
    val weights = FloatArray(12)
    val hueSums = FloatArray(12)
    val satSums = FloatArray(12)
    val lumSums = FloatArray(12)
    val hsl = FloatArray(3)
    var totalWeight = 0f

    var y = stepY / 2
    while (y < bitmap.height) {
        var x = stepX / 2
        while (x < bitmap.width) {
            val pixel = bitmap.getPixel(x, y)
            if (Color.alpha(pixel) >= 200) {
                ColorUtils.colorToHSL(pixel, hsl)
                val sat = hsl[1]
                val lum = hsl[2]
                if (sat >= 0.16f && lum in 0.14f..0.86f) {
                    val sector = ((hsl[0] / 30f).toInt().coerceIn(0, 11))
                    val w = sat * sat * (1f - kotlin.math.abs(lum - 0.5f) * 1.1f).coerceAtLeast(0.2f)
                    weights[sector] += w
                    hueSums[sector] += hsl[0] * w
                    satSums[sector] += sat * w
                    lumSums[sector] += lum * w
                    totalWeight += w
                }
            }
            x += stepX
        }
        y += stepY
    }
    if (totalWeight <= 0.05f) return fallback

    var bestSector = 0
    for (i in 1 until 12) {
        if (weights[i] > weights[bestSector]) bestSector = i
    }
    val bw = weights[bestSector]
    if (bw <= 0f) return fallback

    val avgHue = (hueSums[bestSector] / bw) % 360f
    val avgSat = (satSums[bestSector] / bw).coerceIn(0.38f, 0.78f)
    val avgLum = (lumSums[bestSector] / bw).coerceIn(0.32f, 0.54f)
    return ColorUtils.HSLToColor(floatArrayOf(avgHue, avgSat, avgLum))
}

private val artlistAccentExecutor by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    Executors.newSingleThreadExecutor { r ->
        Thread(r, "artlist-accent").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
}

/**
 * 离主线程提取封面主题色：在主线程只做极轻量的 24x24 独立缩略副本拷贝（与 Glide BitmapPool 彻底解耦，
 * 避免后台线程读到已回收位图），将 576 像素 HSL 直方图计算挪到后台单线程并在 [targetView] 上回主线程应用。
 */
internal fun extractCoverAccentColorAsync(
    bitmap: Bitmap?,
    @ColorInt fallback: Int,
    targetView: View,
    isStillValid: () -> Boolean = { true },
    onResult: (Int) -> Unit,
) {
    if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE)
    ) {
        onResult(fallback)
        return
    }
    val sampleW = min(24, bitmap.width).coerceAtLeast(1)
    val sampleH = min(24, bitmap.height).coerceAtLeast(1)
    val copy = try {
        val scaled = Bitmap.createScaledBitmap(bitmap, sampleW, sampleH, true)
        if (scaled === bitmap) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            scaled
        }
    } catch (_: Throwable) {
        null
    }
    if (copy == null) {
        onResult(fallback)
        return
    }
    artlistAccentExecutor.execute {
        val extracted = try {
            if (!isStillValid()) return@execute
            extractCoverAccentColor(copy, fallback)
        } finally {
            copy.recycle()
        }
        if (isStillValid()) {
            targetView.post {
                if (isStillValid()) onResult(extracted)
            }
        }
    }
}

/**
 * Multi-stop atmospheric scrim over the blurred hero artwork.
 * Always produces a rich cinematic dark stage so white hero typography and frosted glass
 * controls maintain >= 7:1 readability across any bright or colorful cover art.
 */
internal fun artlistHeroScrimDrawable(@ColorInt accent: Int): Drawable {
    val deepTop = tintDarkStage(accent, satScale = 0.55f, lum = 0.10f)
    val midGlow = tintDarkStage(accent, satScale = 0.78f, lum = 0.16f)
    val deepMid = tintDarkStage(accent, satScale = 0.65f, lum = 0.12f)
    val deepBottom = tintDarkStage(accent, satScale = 0.45f, lum = 0.08f)
    val colors = intArrayOf(
        V3Palette.withAlpha(deepTop, 0.72f),
        V3Palette.withAlpha(midGlow, 0.58f),
        V3Palette.withAlpha(deepMid, 0.76f),
        V3Palette.withAlpha(deepBottom, 0.94f),
    )
    val stops = floatArrayOf(0f, 0.36f, 0.74f, 1f)
    return PaintDrawable().apply {
        shape = RectShape()
        shaderFactory = object : ShapeDrawable.ShaderFactory() {
            override fun resize(width: Int, height: Int): Shader =
                LinearGradient(0f, 0f, 0f, height.toFloat(), colors, stops, Shader.TileMode.CLAMP)
        }
    }
}

/**
 * Luminous diagonal-to-vertical atmospheric scrim tuned for Artlist list cards.
 * Lets the blurred cover palette glow cleanly behind the 1:1 cover deck while keeping
 * white editorial typography and glass badges above >= 7:1 contrast on any artwork.
 */
internal fun artlistCardScrimDrawable(@ColorInt accent: Int): Drawable {
    val topGlow = tintDarkStage(accent, satScale = 0.86f, lum = 0.18f)
    val midStage = tintDarkStage(accent, satScale = 0.72f, lum = 0.12f)
    val bottomAnchor = tintDarkStage(accent, satScale = 0.54f, lum = 0.08f)
    val colors = intArrayOf(
        V3Palette.withAlpha(topGlow, 0.48f),
        V3Palette.withAlpha(midStage, 0.64f),
        V3Palette.withAlpha(bottomAnchor, 0.80f),
    )
    val stops = floatArrayOf(0f, 0.50f, 1f)
    return PaintDrawable().apply {
        shape = RectShape()
        shaderFactory = object : ShapeDrawable.ShaderFactory() {
            override fun resize(width: Int, height: Int): Shader =
                LinearGradient(
                    0f,
                    0f,
                    width.toFloat() * 0.35f,
                    height.toFloat(),
                    colors,
                    stops,
                    Shader.TileMode.CLAMP,
                )
        }
    }
}

/** Atmospheric fallback gradient when an artlist has no cover or its cover is muted/AI-blurred. */
internal fun artlistHeroFallbackDrawable(@ColorInt primary: Int): GradientDrawable {
    val base = tintDarkStage(primary, satScale = 0.85f, lum = 0.24f)
    val shiftedA = shiftHue(tintDarkStage(primary, satScale = 0.78f, lum = 0.17f), 38f)
    val shiftedB = shiftHue(tintDarkStage(primary, satScale = 0.65f, lum = 0.12f), -28f)
    return GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(base, shiftedA, shiftedB),
    )
}

/** Harmonized multi-hue tag chip palette inspired by ProjZ while enforcing >= 4.5:1 WCAG contrast. */
internal fun artlistTagChipColors(
    palette: V3Palette,
    @ColorInt pageBg: Int,
    index: Int,
    selected: Boolean,
): ArtlistTagChipColors {
    val hueOffsets = floatArrayOf(0f, 44f, 152f, 206f, 308f, 92f)
    val seed = hueSeed(palette.primary, hueOffsets[index.mod(hueOffsets.size)])
    if (selected) {
        var solidBg = if (palette.isDark) {
            setHsl(seed, minSat = 0.58f, maxSat = 0.82f, lum = 0.54f)
        } else {
            setHsl(seed, minSat = 0.56f, maxSat = 0.82f, lum = 0.42f)
        }
        val whiteContrast = ColorUtils.calculateContrast(Color.WHITE, solidBg)
        val darkSeed = setHsl(seed, 0.25f, 0.55f, 0.10f)
        val darkContrast = ColorUtils.calculateContrast(darkSeed, solidBg)
        val fg: Int
        if (whiteContrast >= darkContrast) {
            // Slightly darken mid-luminance backgrounds so crisp white text guarantees >= 5.0:1 contrast.
            solidBg = ensureContrast(solidBg, Color.WHITE, goLighter = false, minRatio = 5.0)
            fg = Color.WHITE
        } else {
            solidBg = ensureContrast(solidBg, darkSeed, goLighter = true, minRatio = 5.0)
            fg = ensureContrast(darkSeed, solidBg, goLighter = false, minRatio = 5.0)
        }
        val softHash = V3Palette.withAlpha(fg, 0.88f)
        val hashColor = if (ColorUtils.calculateContrast(softHash, solidBg) >= 4.5) softHash else fg
        return ArtlistTagChipColors(
            fill = solidBg,
            stroke = solidBg,
            hashColor = hashColor,
            textColor = fg,
        )
    }

    val fill = V3Palette.withAlpha(seed, if (palette.isDark) 0.16f else 0.11f)
    val stroke = V3Palette.withAlpha(seed, if (palette.isDark) 0.36f else 0.28f)
    val compositedBg = ColorUtils.compositeColors(fill, pageBg or (0xFF shl 24))
    val baseFg = if (palette.isDark) {
        setHsl(seed, minSat = 0.62f, maxSat = 0.90f, lum = 0.76f)
    } else {
        setHsl(seed, minSat = 0.58f, maxSat = 0.88f, lum = 0.34f)
    }
    val hashColor = ensureContrast(baseFg, compositedBg, goLighter = palette.isDark, minRatio = 4.6)
    val textColor = if (palette.isDark) {
        ensureContrast(setHsl(seed, 0.24f, 0.42f, 0.90f), compositedBg, goLighter = true, minRatio = 5.5)
    } else {
        ensureContrast(setHsl(seed, 0.32f, 0.55f, 0.24f), compositedBg, goLighter = false, minRatio = 5.5)
    }
    return ArtlistTagChipColors(
        fill = fill,
        stroke = stroke,
        hashColor = hashColor,
        textColor = textColor,
    )
}

/** Distinct harmonized colors for the Illust / Manga / Ugoira composition bar. */
internal fun artlistCompositionColors(palette: V3Palette): Triple<Int, Int, Int> {
    val lum = if (palette.isDark) 0.62f else 0.48f
    val illust = setHsl(hueSeed(palette.primary, 0f), 0.64f, 0.86f, lum)
    val manga = setHsl(hueSeed(palette.primary, 52f), 0.64f, 0.86f, lum)
    val ugoira = setHsl(hueSeed(palette.primary, 162f), 0.64f, 0.86f, lum)
    return Triple(illust, manga, ugoira)
}

internal fun artlistThemeAccentColor(palette: V3Palette, surfaceBg: Int): Int {
    val opaqueBg = surfaceBg or (0xFF shl 24)
    val opaquePrimary = palette.primary or (0xFF shl 24)
    return if (ColorUtils.calculateContrast(opaquePrimary, opaqueBg) >= 2.6) {
        opaquePrimary
    } else {
        palette.textAccent
    }
}

internal fun artlistThemeAccentGradientColors(palette: V3Palette, surfaceBg: Int): IntArray {
    val opaqueBg = surfaceBg or (0xFF shl 24)
    val opaquePrimary = palette.primary or (0xFF shl 24)
    return if (ColorUtils.calculateContrast(opaquePrimary, opaqueBg) >= 2.6) {
        intArrayOf(opaquePrimary, palette.scrollProgressMid)
    } else {
        intArrayOf(palette.textAccent, V3Palette.withAlpha(palette.textAccent, 0.72f))
    }
}

internal fun artlistAccentBarDrawable(
    palette: V3Palette,
    cornerRadiusPx: Float,
    surfaceBg: Int = palette.cardFill,
): GradientDrawable =
    GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        artlistThemeAccentGradientColors(palette, surfaceBg),
    ).apply {
        cornerRadius = cornerRadiusPx
    }

/**
 * ProjZ-inspired section header: glowing vertical accent bar + bold title + optional count pill
 * + optional trailing action with chevron.
 */
internal fun Context.artlistSectionHeader(
    title: CharSequence,
    countText: CharSequence? = null,
    trailingText: CharSequence? = null,
    onTrailingClick: (() -> Unit)? = null,
): LinearLayout {
    val palette = V3Palette.from(this)
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val accentBar = View(this).apply {
        background = artlistAccentBarDrawable(palette, dpF(99f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    row.addView(accentBar, LinearLayout.LayoutParams(dp(4), dp(17)).apply { marginEnd = dp(9) })

    val titleView = label(title, 15.5f, 700, color(R.color.v3_text_1)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this, true)
    }
    row.addView(titleView, LinearLayout.LayoutParams(-2, -2))

    if (!countText.isNullOrBlank()) {
        val countPill = label(countText, 11.5f, 600, palette.textAccent).apply {
            fontFeatureSettings = "tnum"
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = shape(dpF(99f), palette.alpha10)
            maxLines = 1
        }
        row.addView(countPill, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
    }

    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

    if (!trailingText.isNullOrBlank() && onTrailingClick != null) {
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(10), 0, dp(2), 0)
            background = ripple(null, shape(dpF(12f), Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale(0.96f)
            setOnClickListener { onTrailingClick() }
        }
        actionRow.addView(
            label(trailingText, 12.5f, 600, palette.textAccent).apply { maxLines = 1 },
            LinearLayout.LayoutParams(-2, -2),
        )
        actionRow.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_v3_chevron_24)
                imageTintList = ColorStateList.valueOf(palette.textAccent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(2) },
        )
        row.addView(actionRow, LinearLayout.LayoutParams(-2, -2))
    }
    return row
}

internal fun formatArtlistDate(context: Context, epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return DateUtils.formatDateTime(
        context,
        epochMs,
        DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
    )
}

internal fun formatArtlistRelativeTime(context: Context, epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return DateParse.getTimeAgo(context, epochMs)
}

internal fun curatorInitial(name: String): String {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return "?"
    val cp = trimmed.codePointAt(0)
    return String(Character.toChars(cp)).uppercase()
}

@ColorInt
private fun tintDarkStage(@ColorInt color: Int, satScale: Float, lum: Float): Int {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color or (0xFF shl 24), hsl)
    hsl[1] = (hsl[1] * satScale).coerceIn(0.18f, 0.72f)
    hsl[2] = lum
    return ColorUtils.HSLToColor(hsl)
}

@ColorInt
private fun shiftHue(@ColorInt color: Int, degrees: Float): Int {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color, hsl)
    hsl[0] = (hsl[0] + degrees + 360f) % 360f
    return ColorUtils.setAlphaComponent(ColorUtils.HSLToColor(hsl), Color.alpha(color))
}

@ColorInt
private fun hueSeed(@ColorInt primary: Int, offsetDeg: Float): Int {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(primary or (0xFF shl 24), hsl)
    // Near-neutral themes (like monochrome/white/black) still get vibrant jewel tag hues.
    val baseHue = if (hsl[1] < 0.12f) 210f else hsl[0]
    hsl[0] = (baseHue + offsetDeg + 360f) % 360f
    hsl[1] = max(hsl[1], 0.62f).coerceAtMost(0.84f)
    hsl[2] = 0.50f
    return ColorUtils.HSLToColor(hsl)
}

@ColorInt
private fun setHsl(@ColorInt color: Int, minSat: Float, maxSat: Float, lum: Float): Int {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color or (0xFF shl 24), hsl)
    hsl[1] = min(max(hsl[1], minSat), maxSat)
    hsl[2] = lum.coerceIn(0f, 1f)
    return ColorUtils.HSLToColor(hsl)
}

@ColorInt
private fun ensureContrast(
    @ColorInt fg: Int,
    @ColorInt bg: Int,
    goLighter: Boolean,
    minRatio: Double = 4.5,
): Int {
    val opaqueBg = bg or (0xFF shl 24)
    val opaqueFg = fg or (0xFF shl 24)
    if (ColorUtils.calculateContrast(opaqueFg, opaqueBg) >= minRatio) return opaqueFg
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(opaqueFg, hsl)
    var candidate = opaqueFg
    repeat(44) {
        hsl[2] = (hsl[2] + if (goLighter) 0.02f else -0.02f).coerceIn(0f, 1f)
        candidate = ColorUtils.HSLToColor(hsl)
        if (ColorUtils.calculateContrast(candidate, opaqueBg) >= minRatio) return candidate
        if (hsl[2] <= 0f || hsl[2] >= 1f) return candidate
    }
    return candidate
}
