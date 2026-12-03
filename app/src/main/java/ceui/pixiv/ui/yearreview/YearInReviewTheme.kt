package ceui.pixiv.ui.yearreview

import android.graphics.Color
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.theme.V3Palette

/**
 * 为年度总结的每个章节从宿主 [V3Palette] 派生专属的高级氛围色板。
 *
 * - 深色模式：深邃丝绒画廊基底 + 多层主题光晕，高对比亮字；
 * - 浅色模式：柔彩画册纸张基底 + 通透水彩光晕 + 高纯度卡片，高对比深墨字；
 * - 所有强调文字与按钮文字均经过 WCAG 对比度校正（≥ 4.5:1），覆盖亮黄、纯白、深紫、粉、青绿等全部主题。
 */
internal data class YearInReviewChapterColors(
    val isDark: Boolean,
    @param:ColorInt val bgTop: Int,
    @param:ColorInt val bgBottom: Int,
    @param:ColorInt val warpTint: Int,
    @param:ColorInt val orbPrimary: Int,
    @param:ColorInt val orbSecondary: Int,
    @param:ColorInt val orbTertiary: Int,
    @param:ColorInt val orbitStroke: Int,
    @param:ColorInt val sparkle: Int,
    @param:ColorInt val cardFill: Int,
    @param:ColorInt val cardElevatedFill: Int,
    @param:ColorInt val cardStroke: Int,
    @param:ColorInt val accent: Int,
    @param:ColorInt val accentFill: Int,
    @param:ColorInt val onAccentFill: Int,
    @param:ColorInt val chipFill: Int,
    @param:ColorInt val chipStroke: Int,
    @param:ColorInt val inkPrimary: Int,
    @param:ColorInt val inkSecondary: Int,
    @param:ColorInt val inkWatermark: Int,
    @param:ColorInt val chromeFill: Int,
    @param:ColorInt val chromeStroke: Int,
    @param:ColorInt val chromeIcon: Int,
    @param:ColorInt val chartSecondary: Int,
    @param:ColorInt val chartTrack: Int,
) {
    companion object {
        private const val BRAND_GOLD = 0xFFFFC233.toInt()
        private const val LIGHT_INK = 0xFF1A1A2E.toInt()
        private const val DARK_INK = 0xFFF5F4FA.toInt()

        fun forChapter(palette: V3Palette, tone: ChapterTone): YearInReviewChapterColors {
            val isDark = palette.isDark
            val baseSeed = normalizeSeedColor(palette.primary, isDark)
            val hueOffset = when (tone) {
                ChapterTone.COVER -> 0f
                ChapterTone.BROWSING -> -24f
                ChapterTone.RHYTHM -> -12f
                ChapterTone.REVISITED -> 22f
                ChapterTone.ACTIONS -> 38f
                ChapterTone.OVERLAP -> -38f
                ChapterTone.TASTE -> 14f
                ChapterTone.SPECTRUM -> 48f
                ChapterTone.MONTHLY -> -48f
                ChapterTone.COMMUNITY -> 28f
                ChapterTone.PLATFORM -> -30f
                ChapterTone.LIBRARY -> 18f
                ChapterTone.READING -> -56f
                ChapterTone.FINALE -> 6f
            }
            val companionOffset = when (tone) {
                ChapterTone.COVER -> 34f
                ChapterTone.BROWSING -> 18f
                ChapterTone.RHYTHM -> 30f
                ChapterTone.REVISITED -> -26f
                ChapterTone.ACTIONS -> -18f
                ChapterTone.OVERLAP -> 34f
                ChapterTone.TASTE -> -32f
                ChapterTone.SPECTRUM -> -22f
                ChapterTone.MONTHLY -> 28f
                ChapterTone.COMMUNITY -> -36f
                ChapterTone.PLATFORM -> 22f
                ChapterTone.LIBRARY -> -42f
                ChapterTone.READING -> 18f
                ChapterTone.FINALE -> 42f
            }

            val chapterPrimary = shiftHue(baseSeed, hueOffset)
            val chapterSecondary = shiftHue(baseSeed, companionOffset)
            val tertiaryRaw = if (tone == ChapterTone.FINALE || tone == ChapterTone.COVER || tone == ChapterTone.COMMUNITY) {
                ColorUtils.blendARGB(chapterSecondary, BRAND_GOLD, if (isDark) 0.42f else 0.28f)
            } else {
                shiftHue(baseSeed, hueOffset + 58f)
            }

            val bgTop = if (isDark) {
                hslColor(hueOf(chapterPrimary), (satOf(chapterPrimary) * 0.42f).coerceIn(0.08f, 0.30f), 0.105f)
            } else {
                hslColor(hueOf(chapterPrimary), (satOf(chapterPrimary) * 0.48f).coerceIn(0.10f, 0.36f), 0.942f)
            }
            val bgBottom = if (isDark) {
                hslColor(hueOf(chapterSecondary), (satOf(chapterSecondary) * 0.34f).coerceIn(0.06f, 0.24f), 0.052f)
            } else {
                hslColor(hueOf(chapterSecondary), (satOf(chapterSecondary) * 0.36f).coerceIn(0.08f, 0.28f), 0.978f)
            }

            // 扭曲（Warp / Light Tunnel）着色器主题着色：
            // 常规彩色主题原汁原味跟随章节主色，极暗自定义色按 fived 规则抬升亮度，浅色模式收束高亮度色（如盛夏黄）保可读。
            val warpTint = deriveWarpTint(chapterPrimary, isDark)

            val orbPrimary = if (isDark) {
                ColorUtils.setAlphaComponent(adjustLightness(chapterPrimary, 0.56f), 96)
            } else {
                ColorUtils.setAlphaComponent(adjustLightness(chapterPrimary, 0.72f), 84)
            }
            val orbSecondary = if (isDark) {
                ColorUtils.setAlphaComponent(adjustLightness(chapterSecondary, 0.52f), 78)
            } else {
                ColorUtils.setAlphaComponent(adjustLightness(chapterSecondary, 0.76f), 74)
            }
            val orbTertiary = if (isDark) {
                ColorUtils.setAlphaComponent(adjustLightness(tertiaryRaw, 0.58f), 58)
            } else {
                ColorUtils.setAlphaComponent(adjustLightness(tertiaryRaw, 0.78f), 62)
            }

            val cardFill = if (isDark) {
                ColorUtils.setAlphaComponent(
                    hslColor(hueOf(chapterPrimary), (satOf(chapterPrimary) * 0.26f).coerceAtMost(0.22f), 0.155f),
                    214,
                )
            } else {
                ColorUtils.setAlphaComponent(Color.WHITE, 232)
            }
            val cardElevatedFill = if (isDark) {
                ColorUtils.setAlphaComponent(
                    hslColor(hueOf(chapterPrimary), (satOf(chapterPrimary) * 0.30f).coerceAtMost(0.26f), 0.205f),
                    224,
                )
            } else {
                ColorUtils.setAlphaComponent(
                    hslColor(hueOf(chapterPrimary), (satOf(chapterPrimary) * 0.42f).coerceAtMost(0.32f), 0.965f),
                    242,
                )
            }
            val cardStroke = if (isDark) {
                ColorUtils.setAlphaComponent(adjustLightness(chapterPrimary, 0.78f), 46)
            } else {
                ColorUtils.setAlphaComponent(adjustLightness(chapterPrimary, 0.42f), 34)
            }

            val compositeCardBg = ColorUtils.compositeColors(cardFill, bgTop)
            val compositeBg = bgTop

            val inkPrimary = if (isDark) DARK_INK else LIGHT_INK
            val inkSecondary = ensureContrast(
                if (isDark) {
                    ColorUtils.blendARGB(DARK_INK, adjustLightness(chapterPrimary, 0.80f), 0.24f)
                } else {
                    ColorUtils.blendARGB(LIGHT_INK, adjustLightness(chapterPrimary, 0.32f), 0.28f)
                }.let { ColorUtils.setAlphaComponent(it, if (isDark) 216 else 196) },
                compositeCardBg,
                goLighter = isDark,
                minRatio = 4.6,
            )

            val rawAccent = if (isDark) {
                adjustLightness(chapterPrimary, 0.72f)
            } else {
                adjustLightness(chapterPrimary, 0.38f)
            }
            val warpPaperBg = warpPaperSurface(warpTint, isDark)
            val accentOnCard = ensureContrast(rawAccent, compositeCardBg, goLighter = isDark, minRatio = 4.6)
            val accentOnBg = ensureContrast(accentOnCard, compositeBg, goLighter = isDark, minRatio = 4.5)
            val accent = ensureContrast(accentOnBg, warpPaperBg, goLighter = isDark, minRatio = 4.6)

            val accentFill = if (isDark) {
                hslColor(hueOf(chapterPrimary), satOf(chapterPrimary).coerceIn(0.45f, 0.82f), 0.68f)
            } else {
                hslColor(hueOf(chapterPrimary), satOf(chapterPrimary).coerceIn(0.48f, 0.82f), 0.44f)
            }
            val whiteRatio = ColorUtils.calculateContrast(Color.WHITE, accentFill)
            val blackRatio = ColorUtils.calculateContrast(Color.BLACK, accentFill)
            val onAccentFill = if (whiteRatio >= blackRatio) {
                Color.WHITE
            } else {
                ensureContrast(adjustLightness(accentFill, 0.14f), accentFill, goLighter = false, minRatio = 4.6)
            }

            val chipFill = ColorUtils.setAlphaComponent(accentFill, if (isDark) 52 else 30)
            val chipStroke = ColorUtils.setAlphaComponent(accent, if (isDark) 84 else 56)

            val chromeFill = if (isDark) {
                ColorUtils.setAlphaComponent(Color.WHITE, 26)
            } else {
                ColorUtils.setAlphaComponent(Color.WHITE, 210)
            }
            val chromeStroke = if (isDark) {
                ColorUtils.setAlphaComponent(Color.WHITE, 40)
            } else {
                ColorUtils.setAlphaComponent(LIGHT_INK, 24)
            }
            val chromeIcon = if (isDark) DARK_INK else LIGHT_INK

            val chartSecondary = ensureContrast(
                if (isDark) adjustLightness(chapterSecondary, 0.70f) else adjustLightness(chapterSecondary, 0.42f),
                compositeCardBg,
                goLighter = isDark,
                minRatio = 3.5,
            )
            val chartTrack = if (isDark) {
                ColorUtils.setAlphaComponent(Color.WHITE, 24)
            } else {
                ColorUtils.setAlphaComponent(LIGHT_INK, 20)
            }

            val orbitStroke = ColorUtils.setAlphaComponent(accent, if (isDark) 52 else 40)
            val sparkle = ColorUtils.setAlphaComponent(
                if (tone == ChapterTone.FINALE || tone == ChapterTone.COVER || tone == ChapterTone.COMMUNITY) {
                    if (isDark) BRAND_GOLD else adjustLightness(tertiaryRaw, 0.46f)
                } else {
                    accent
                },
                if (isDark) 170 else 135,
            )
            val inkWatermark = ColorUtils.setAlphaComponent(accent, if (isDark) 34 else 24)

            return YearInReviewChapterColors(
                isDark = isDark,
                bgTop = bgTop,
                bgBottom = bgBottom,
                warpTint = warpTint,
                orbPrimary = orbPrimary,
                orbSecondary = orbSecondary,
                orbTertiary = orbTertiary,
                orbitStroke = orbitStroke,
                sparkle = sparkle,
                cardFill = cardFill,
                cardElevatedFill = cardElevatedFill,
                cardStroke = cardStroke,
                accent = accent,
                accentFill = accentFill,
                onAccentFill = onAccentFill,
                chipFill = chipFill,
                chipStroke = chipStroke,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                inkWatermark = inkWatermark,
                chromeFill = chromeFill,
                chromeStroke = chromeStroke,
                chromeIcon = chromeIcon,
                chartSecondary = chartSecondary,
                chartTrack = chartTrack,
            )
        }

        fun lerp(
            start: YearInReviewChapterColors,
            end: YearInReviewChapterColors,
            fraction: Float,
        ): YearInReviewChapterColors {
            val t = fraction.coerceIn(0f, 1f)
            if (t <= 0f) return start
            if (t >= 1f) return end
            return YearInReviewChapterColors(
                isDark = if (t < 0.5f) start.isDark else end.isDark,
                bgTop = ColorUtils.blendARGB(start.bgTop, end.bgTop, t),
                bgBottom = ColorUtils.blendARGB(start.bgBottom, end.bgBottom, t),
                warpTint = ColorUtils.blendARGB(start.warpTint, end.warpTint, t),
                orbPrimary = ColorUtils.blendARGB(start.orbPrimary, end.orbPrimary, t),
                orbSecondary = ColorUtils.blendARGB(start.orbSecondary, end.orbSecondary, t),
                orbTertiary = ColorUtils.blendARGB(start.orbTertiary, end.orbTertiary, t),
                orbitStroke = ColorUtils.blendARGB(start.orbitStroke, end.orbitStroke, t),
                sparkle = ColorUtils.blendARGB(start.sparkle, end.sparkle, t),
                cardFill = ColorUtils.blendARGB(start.cardFill, end.cardFill, t),
                cardElevatedFill = ColorUtils.blendARGB(start.cardElevatedFill, end.cardElevatedFill, t),
                cardStroke = ColorUtils.blendARGB(start.cardStroke, end.cardStroke, t),
                accent = ColorUtils.blendARGB(start.accent, end.accent, t),
                accentFill = ColorUtils.blendARGB(start.accentFill, end.accentFill, t),
                onAccentFill = ColorUtils.blendARGB(start.onAccentFill, end.onAccentFill, t),
                chipFill = ColorUtils.blendARGB(start.chipFill, end.chipFill, t),
                chipStroke = ColorUtils.blendARGB(start.chipStroke, end.chipStroke, t),
                inkPrimary = ColorUtils.blendARGB(start.inkPrimary, end.inkPrimary, t),
                inkSecondary = ColorUtils.blendARGB(start.inkSecondary, end.inkSecondary, t),
                inkWatermark = ColorUtils.blendARGB(start.inkWatermark, end.inkWatermark, t),
                chromeFill = ColorUtils.blendARGB(start.chromeFill, end.chromeFill, t),
                chromeStroke = ColorUtils.blendARGB(start.chromeStroke, end.chromeStroke, t),
                chromeIcon = ColorUtils.blendARGB(start.chromeIcon, end.chromeIcon, t),
                chartSecondary = ColorUtils.blendARGB(start.chartSecondary, end.chartSecondary, t),
                chartTrack = ColorUtils.blendARGB(start.chartTrack, end.chartTrack, t),
            )
        }

        /**
         * 规整近白/近黑/极低饱和度的主题色（如「初雪白」预设或黑白自定义色），
         * 让年度总结依然能衍生出克制优雅的雾蓝紫调，而常规彩色主题原汁原味跟随用户主色。
         */
        @ColorInt
        private fun normalizeSeedColor(@ColorInt primary: Int, isDark: Boolean): Int {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(primary or (0xFF shl 24), hsl)
            if (hsl[1] < 0.14f || hsl[2] > 0.88f || hsl[2] < 0.10f) {
                val hue = if (hsl[1] < 0.08f) 244f else hsl[0]
                return hslColor(hue, 0.42f, if (isDark) 0.62f else 0.48f)
            }
            return primary or (0xFF shl 24)
        }

        /**
         * 为 Warp 光纤隧道派生主题着色色值：
         * - 深色模式：保持常规彩色主题原色，仅在最大 RGB 通道低于 0.5 时按 fived `validate-community-light-tunnel`
         *   规则等量抬升，确保暗红/暗蓝等自定义深色在暗底上仍有清晰光纤；
         * - 浅色模式：收束 HSL 亮度到 `[0.42, 0.56]`，避免盛夏黄/浅樱粉在浅底上过淡，或深色主题压暗正文区域。
         */
        @ColorInt
        internal fun deriveWarpTint(@ColorInt chapterPrimary: Int, isDark: Boolean): Int {
            val opaque = chapterPrimary or (0xFF shl 24)
            if (isDark) {
                val r = Color.red(opaque) / 255f
                val g = Color.green(opaque) / 255f
                val b = Color.blue(opaque) / 255f
                val peak = maxOf(r, g, b)
                if (peak >= 0.5f) return opaque
                val lift = 0.5f - peak
                return Color.rgb(
                    ((r + lift).coerceIn(0f, 1f) * 255f + 0.5f).toInt(),
                    ((g + lift).coerceIn(0f, 1f) * 255f + 0.5f).toInt(),
                    ((b + lift).coerceIn(0f, 1f) * 255f + 0.5f).toInt(),
                )
            }
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(opaque, hsl)
            hsl[1] = hsl[1].coerceAtLeast(0.38f)
            hsl[2] = hsl[2].coerceIn(0.42f, 0.56f)
            return ColorUtils.HSLToColor(hsl)
        }

        @ColorInt
        private fun warpPaperSurface(@ColorInt warpTint: Int, isDark: Boolean): Int {
            val r = Color.red(warpTint) / 255f
            val g = Color.green(warpTint) / 255f
            val b = Color.blue(warpTint) / 255f
            fun ch(v: Float): Int {
                val out = if (isDark) v * 0.055f + 0.015f else v * 0.12f + 0.88f
                return (out.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            }
            return Color.rgb(ch(r), ch(g), ch(b))
        }

        @ColorInt
        internal fun ensureContrast(
            @ColorInt foreground: Int,
            @ColorInt background: Int,
            goLighter: Boolean,
            minRatio: Double = 4.5,
        ): Int {
            val opaqueBg = background or (0xFF shl 24)
            val compositedFg = ColorUtils.compositeColors(foreground, opaqueBg)
            if (ColorUtils.calculateContrast(compositedFg, opaqueBg) >= minRatio) {
                return foreground
            }
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(compositedFg, hsl)
            var candidate = compositedFg
            repeat(50) {
                hsl[2] = (hsl[2] + if (goLighter) 0.02f else -0.02f).coerceIn(0f, 1f)
                candidate = ColorUtils.HSLToColor(hsl)
                if (ColorUtils.calculateContrast(candidate, opaqueBg) >= minRatio) {
                    return candidate
                }
                if (hsl[2] <= 0f || hsl[2] >= 1f) {
                    return candidate
                }
            }
            return candidate
        }

        private fun hueOf(@ColorInt color: Int): Float {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(color, hsl)
            return hsl[0]
        }

        private fun satOf(@ColorInt color: Int): Float {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(color, hsl)
            return hsl[1]
        }

        @ColorInt
        private fun shiftHue(@ColorInt color: Int, degrees: Float): Int {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(color, hsl)
            hsl[0] = ((hsl[0] + degrees) % 360f + 360f) % 360f
            return ColorUtils.HSLToColor(hsl)
        }

        @ColorInt
        private fun adjustLightness(@ColorInt color: Int, lightness: Float): Int {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(color, hsl)
            hsl[2] = lightness.coerceIn(0f, 1f)
            return ColorUtils.HSLToColor(hsl)
        }

        @ColorInt
        private fun hslColor(hue: Float, sat: Float, light: Float): Int =
            ColorUtils.HSLToColor(floatArrayOf(((hue % 360f) + 360f) % 360f, sat.coerceIn(0f, 1f), light.coerceIn(0f, 1f)))
    }
}
