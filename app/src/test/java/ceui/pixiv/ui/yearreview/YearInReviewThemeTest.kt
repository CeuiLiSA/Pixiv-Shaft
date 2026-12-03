package ceui.pixiv.ui.yearreview

import android.graphics.Color
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.theme.V3Palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YearInReviewThemeTest {

    @Test
    fun allChapterPalettesMeetContrastAcrossThemesAndDayNight() {
        val primaries = listOf(
            0xFF6A4BC5.toInt(), // violet
            0xFF686BDD.toInt(), // indigo
            0xFFF06292.toInt(), // sakura pink
            0xFF03D0BF.toInt(), // teal
            0xFFFEE65E.toInt(), // bright summer yellow
            0xFF4CAF50.toInt(), // green
            0xFFFFFFFF.toInt(), // snow white
            0xFF000000.toInt(), // pitch black custom
            0xFF700000.toInt(), // dim crimson custom
        )

        for (isDark in listOf(false, true)) {
            for (primary in primaries) {
                val palette = V3Palette(primary, isDark)
                for (tone in ChapterTone.entries) {
                    val c = YearInReviewChapterColors.forChapter(palette, tone)
                    val cardSurface = ColorUtils.compositeColors(c.cardFill, c.bgTop)
                    val warpPaper = warpPaperSurface(c.warpTint, isDark)

                    val inkCardRatio = ColorUtils.calculateContrast(c.inkPrimary, cardSurface)
                    assertTrue(
                        "inkPrimary contrast too low ($inkCardRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        inkCardRatio >= 7.0,
                    )

                    val inkWarpPaperRatio = ColorUtils.calculateContrast(c.inkPrimary, warpPaper)
                    assertTrue(
                        "inkPrimary on warp paper contrast too low ($inkWarpPaperRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        inkWarpPaperRatio >= 7.0,
                    )

                    val secondaryCardRatio = ColorUtils.calculateContrast(
                        ColorUtils.compositeColors(c.inkSecondary, cardSurface),
                        cardSurface,
                    )
                    assertTrue(
                        "inkSecondary contrast too low ($secondaryCardRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        secondaryCardRatio >= 4.5,
                    )

                    val accentCardRatio = ColorUtils.calculateContrast(c.accent, cardSurface)
                    assertTrue(
                        "accent on card contrast too low ($accentCardRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        accentCardRatio >= 4.5,
                    )

                    val accentBgRatio = ColorUtils.calculateContrast(c.accent, c.bgTop)
                    assertTrue(
                        "accent on bg contrast too low ($accentBgRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        accentBgRatio >= 4.5,
                    )

                    val accentWarpRatio = ColorUtils.calculateContrast(c.accent, warpPaper)
                    assertTrue(
                        "accent on warp paper contrast too low ($accentWarpRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        accentWarpRatio >= 4.5,
                    )

                    val onAccentRatio = ColorUtils.calculateContrast(c.onAccentFill, c.accentFill)
                    assertTrue(
                        "onAccentFill contrast too low ($onAccentRatio) for dark=$isDark primary=${primary.toUInt().toString(16)} tone=$tone",
                        onAccentRatio >= 4.5,
                    )
                }
            }
        }
    }

    @Test
    fun warpTintAdaptsDimDarkColorsAndBrightLightColors() {
        val darkRed = YearInReviewChapterColors.deriveWarpTint(0xFF700000.toInt(), isDark = true)
        val darkPeak = maxOf(Color.red(darkRed), Color.green(darkRed), Color.blue(darkRed)) / 255f
        assertTrue("dim dark tint should lift peak channel to >= 0.5, got $darkPeak", darkPeak >= 0.495f)
        assertTrue("lifted dim dark red should keep red dominance", Color.red(darkRed) > Color.green(darkRed))

        val vividBlue = YearInReviewChapterColors.deriveWarpTint(0xFF146AEB.toInt(), isDark = true)
        assertEquals(0xFF146AEB.toInt(), vividBlue)

        val lightYellow = YearInReviewChapterColors.deriveWarpTint(0xFFFEE65E.toInt(), isDark = false)
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(lightYellow, hsl)
        assertTrue("light-mode yellow warpTint should stay within [0.40, 0.58], got ${hsl[2]}", hsl[2] in 0.40f..0.58f)
    }

    @Test
    fun chapterColorLerpPreservesEndpointsAndInterpolatesMidpoint() {
        val palette = V3Palette(0xFF6A4BC5.toInt(), isDark = true)
        val a = YearInReviewChapterColors.forChapter(palette, ChapterTone.COVER)
        val b = YearInReviewChapterColors.forChapter(palette, ChapterTone.MONTHLY)

        assertEquals(a, YearInReviewChapterColors.lerp(a, b, 0f))
        assertEquals(b, YearInReviewChapterColors.lerp(a, b, 1f))

        val mid = YearInReviewChapterColors.lerp(a, b, 0.5f)
        assertEquals(ColorUtils.blendARGB(a.bgTop, b.bgTop, 0.5f), mid.bgTop)
        assertEquals(ColorUtils.blendARGB(a.warpTint, b.warpTint, 0.5f), mid.warpTint)
        assertEquals(ColorUtils.blendARGB(a.accent, b.accent, 0.5f), mid.accent)
    }

    private fun warpPaperSurface(warpTint: Int, isDark: Boolean): Int {
        val r = Color.red(warpTint) / 255f
        val g = Color.green(warpTint) / 255f
        val b = Color.blue(warpTint) / 255f
        fun channel(v: Float): Int {
            val out = if (isDark) v * 0.055f + 0.015f else v * 0.12f + 0.88f
            return (out.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        }
        return Color.rgb(channel(r), channel(g), channel(b))
    }
}
