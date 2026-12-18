package ceui.pixiv.ui.developer

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 将当前 Shaft 主题主色（`V3Palette.primary`）派生为 3D 工牌编织挂绳配色：
 * - 覆盖全部 11 档内置主题及自定义色，保留主题色相并校准编织织物明度；
 * - 按 WCAG 对比度自动在纯白与深色主题墨之间切换挂绳上的 Shaft Logo、字标与走线前景色。
 *
 * 纯 Kotlin 实现（不依赖 Android Framework），便于 JVM 单测校验全部主题档的对比度与色相。
 */
internal data class LanyardThemeColors(
    val strapBase: Int,
    val strapEdge: Int,
    val strapStripe: Int,
    val strapInk: Int,
    val strapInkMuted: Int,
    val strapStitch: Int,
    val strapWeftLight: Int,
    val strapWeftDark: Int,
    val strapSheen: Int,
) {
    companion object {
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val ALPHA_MASK = 0xFF000000.toInt()

        fun from(primaryColor: Int): LanyardThemeColors {
            val opaque = primaryColor or ALPHA_MASK
            val hsl = rgbToHsl(opaque)
            val h = hsl[0]
            val s = hsl[1]
            val l = hsl[2]
            val isNeutral = s < 0.12f

            val strapBase: Int
            val strapEdge: Int
            val strapStripe: Int

            if (isNeutral) {
                // 初雪白 / 自定义白 / 黑灰系：保留纯净中性织带质感
                val baseL = l.coerceIn(0.18f, 0.84f)
                strapBase = hslToRgb(h, s, baseL)
                strapEdge = hslToRgb(h, s, (baseL - 0.08f).coerceAtLeast(0.10f))
                val stripeL = if (baseL > 0.55f) baseL - 0.14f else baseL + 0.16f
                strapStripe = hslToRgb(h, (s + 0.05f).coerceAtMost(0.22f), stripeL)
            } else if (h in 40f..78f && l > 0.50f) {
                // 盛夏黄等高亮暖黄：保持明亮暖金，避免压暗后发灰发绿
                val baseS = s.coerceIn(0.68f, 0.96f)
                val baseL = l.coerceIn(0.56f, 0.66f)
                strapBase = hslToRgb(h, baseS, baseL)
                strapEdge = hslToRgb((h - 8f + 360f) % 360f, baseS, (baseL - 0.11f).coerceAtLeast(0.42f))
                strapStripe = hslToRgb((h + 6f) % 360f, baseS, (baseL + 0.14f).coerceAtMost(0.84f))
            } else {
                // 其余彩色主题（靛紫 / 天蓝 / Pixiv 蓝 / 青绿 / 樱粉 / 绯红 / 深紫 / 翠绿 / 莓红等）
                val baseS = s.coerceIn(0.32f, 0.90f)
                val compressedL = if (l > 0.50f) 0.44f + (l - 0.50f) * 0.28f else l
                val baseL = compressedL.coerceIn(0.26f, 0.53f)
                strapBase = hslToRgb(h, baseS, baseL)
                strapEdge = hslToRgb(h, (baseS * 0.95f).coerceIn(0.25f, 0.92f), (baseL - 0.11f).coerceAtLeast(0.14f))
                strapStripe = hslToRgb(
                    (h + 18f) % 360f,
                    (baseS * 0.95f).coerceAtMost(0.95f),
                    (baseL + 0.18f).coerceAtMost(0.84f),
                )
            }

            // 按真实 WCAG 对比度在纯白与深色主题墨之间选择挂绳印刷前景色
            val darkInk = hslToRgb(h, s.coerceAtMost(0.32f), 0.13f)
            val whiteContrast = contrastRatio(WHITE, strapBase)
            val darkContrast = contrastRatio(darkInk, strapBase)
            val useWhiteInk = whiteContrast >= 3.4 || whiteContrast >= darkContrast

            val strapInk = if (useWhiteInk) WHITE else darkInk
            val strapInkMuted = withAlpha(strapInk, if (useWhiteInk) 0.92f else 0.88f)
            val strapStitch = withAlpha(strapInk, if (useWhiteInk) 0.44f else 0.34f)
            val strapWeftLight = withAlpha(WHITE, if (useWhiteInk) 0.08f else 0.16f)
            val strapWeftDark = withAlpha(0xFF000000.toInt(), if (useWhiteInk) 0.14f else 0.07f)

            val strapSheen = if (isNeutral) {
                hslToRgb(215f, 0.16f, 0.72f)
            } else {
                hslToRgb(h, (s * 0.65f).coerceIn(0.25f, 0.75f), 0.70f)
            }

            return LanyardThemeColors(
                strapBase = strapBase,
                strapEdge = strapEdge,
                strapStripe = strapStripe,
                strapInk = strapInk,
                strapInkMuted = strapInkMuted,
                strapStitch = strapStitch,
                strapWeftLight = strapWeftLight,
                strapWeftDark = strapWeftDark,
                strapSheen = strapSheen,
            )
        }

        internal fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
            val l1 = relativeLuminance(fgArgb)
            val l2 = relativeLuminance(bgArgb)
            val bright = max(l1, l2)
            val dark = min(l1, l2)
            return (bright + 0.05) / (dark + 0.05)
        }

        internal fun relativeLuminance(argb: Int): Double {
            fun linearize(channel: Int): Double {
                val c = channel / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)
        }

        internal fun rgbToHsl(argb: Int): FloatArray {
            val r = ((argb ushr 16) and 0xFF) / 255f
            val g = ((argb ushr 8) and 0xFF) / 255f
            val b = (argb and 0xFF) / 255f

            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val delta = maxC - minC
            val l = (maxC + minC) * 0.5f

            val s = if (delta < 1e-5f) {
                0f
            } else {
                delta / (1f - abs(2f * l - 1f))
            }

            val rawH = when {
                delta < 1e-5f -> 0f
                maxC == r -> 60f * (((g - b) / delta) % 6f)
                maxC == g -> 60f * (((b - r) / delta) + 2f)
                else -> 60f * (((r - g) / delta) + 4f)
            }
            val h = ((rawH % 360f) + 360f) % 360f
            return floatArrayOf(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
        }

        internal fun hslToRgb(h: Float, s: Float, l: Float): Int {
            val hue = ((h % 360f) + 360f) % 360f
            val sat = s.coerceIn(0f, 1f)
            val lig = l.coerceIn(0f, 1f)
            val c = (1f - abs(2f * lig - 1f)) * sat
            val x = c * (1f - abs((hue / 60f) % 2f - 1f))
            val m = lig - c * 0.5f

            val (r1, g1, b1) = when {
                hue < 60f -> Triple(c, x, 0f)
                hue < 120f -> Triple(x, c, 0f)
                hue < 180f -> Triple(0f, c, x)
                hue < 240f -> Triple(0f, x, c)
                hue < 300f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
            val r = ((r1 + m).coerceIn(0f, 1f) * 255f).roundToInt()
            val g = ((g1 + m).coerceIn(0f, 1f) * 255f).roundToInt()
            val b = ((b1 + m).coerceIn(0f, 1f) * 255f).roundToInt()
            return ALPHA_MASK or (r shl 16) or (g shl 8) or b
        }

        private fun withAlpha(argb: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt() and 0xFF
            return (a shl 24) or (argb and 0x00FFFFFF)
        }
    }
}
