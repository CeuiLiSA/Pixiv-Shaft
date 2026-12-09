package ceui.pixiv.ui.settings

import android.app.Application
import android.content.res.Configuration
import android.graphics.Color
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.witstudio.theme.V3Palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 内置白色主题「初雪白」（AppTheme.Index10，issue #1413）及纯白自定义色的可读性与视觉约束。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class WhiteThemeReadabilityTest {

    private fun themedContext(dark: Boolean, themeRes: Int): ContextThemeWrapper {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(app.createConfigurationContext(config), themeRes)
    }

    @Test
    fun `内置白色主题追加在目录末尾且不改变既有十档下标`() {
        assertEquals(ThemeColorCatalog.INDEX_SNOW_WHITE, 10)
        assertEquals(11, ThemeColorCatalog.entries.size)
        assertEquals(R.string.color_shiYinPurple, ThemeColorCatalog.nameResOf(0))
        assertEquals(R.string.color_girlPink, ThemeColorCatalog.nameResOf(9))
        assertEquals(R.string.color_snowWhite, ThemeColorCatalog.nameResOf(10))
        assertEquals("#FFFFFF", ThemeColorCatalog.hexOf(10))
    }

    @Test
    fun `初雪白日夜双模的顶栏底色与前景保持高对比度`() {
        val dayCtx = themedContext(dark = false, themeRes = R.style.AppTheme_Index10)
        val dayBg = ToolbarThemeColors.background(dayCtx)
        val dayFg = ToolbarThemeColors.foreground(dayCtx)
        val dayMuted = ColorUtils.compositeColors(ToolbarThemeColors.mutedForeground(dayCtx), dayBg)
        assertEquals(Color.WHITE, dayBg)
        assertTrue("日间初雪白顶栏必须是浅色", ToolbarThemeColors.isLightBackground(dayBg))
        assertTrue(
            "日间白顶栏前景对比度不足: ${ColorUtils.calculateContrast(dayFg, dayBg)}",
            ColorUtils.calculateContrast(dayFg, dayBg) >= 10.0,
        )
        assertTrue(
            "日间白顶栏次级 Tab 文字对比度不足: ${ColorUtils.calculateContrast(dayMuted, dayBg)}",
            ColorUtils.calculateContrast(dayMuted, dayBg) >= 4.5,
        )

        val nightCtx = themedContext(dark = true, themeRes = R.style.AppTheme_Index10)
        val nightBg = ToolbarThemeColors.background(nightCtx)
        val nightFg = ToolbarThemeColors.foreground(nightCtx)
        val nightMuted = ColorUtils.compositeColors(ToolbarThemeColors.mutedForeground(nightCtx), nightBg)
        assertFalse("夜间初雪白顶栏应切深色避免刺眼", ToolbarThemeColors.isLightBackground(nightBg))
        assertTrue(
            "夜间顶栏前景对比度不足: ${ColorUtils.calculateContrast(nightFg, nightBg)}",
            ColorUtils.calculateContrast(nightFg, nightBg) >= 10.0,
        )
        assertTrue(
            "夜间顶栏次级 Tab 文字对比度不足: ${ColorUtils.calculateContrast(nightMuted, nightBg)}",
            ColorUtils.calculateContrast(nightMuted, nightBg) >= 4.5,
        )
    }

    @Test
    fun `初雪白在日夜双模下所有强调文字与实底控件均达 WCAG AA`() {
        for (dark in listOf(false, true)) {
            val ctx = themedContext(dark = dark, themeRes = R.style.AppTheme_Index10)
            val palette = V3Palette.from(ctx)
            val chipBg = ColorUtils.compositeColors(palette.alpha20, palette.cardFill)

            assertTrue("dark=$dark textAccent", ColorUtils.calculateContrast(palette.textAccent, palette.cardFill) >= 4.5)
            assertTrue("dark=$dark textTag", ColorUtils.calculateContrast(palette.textTag, chipBg) >= 4.5)
            assertTrue("dark=$dark textTagAux", ColorUtils.calculateContrast(palette.textTagAux, chipBg) >= 4.5)
            assertTrue("dark=$dark onPrimary", ColorUtils.calculateContrast(palette.onPrimary, palette.primary) >= 4.5)
            assertTrue(
                "dark=$dark floatingPillContent",
                ColorUtils.calculateContrast(palette.floatingPillContent, palette.cardFill) >= 4.5,
            )
            // XML 中部分控件会在 ?attr/colorPrimary 实底上叠固定白字/白勾，确认实底对白色也有足够对比度
            assertTrue(
                "dark=$dark primary vs white=${ColorUtils.calculateContrast(Color.WHITE, palette.primary)}",
                ColorUtils.calculateContrast(Color.WHITE, palette.primary) >= 4.5,
            )
            assertNotEquals("dark=$dark chip 背景不能和 cardFill 糊在一起", palette.cardFill, chipBg)
        }
    }

    @Test
    fun `纯白自定义色直传 V3Palette 时浅色底面不隐形且文字可读`() {
        val day = V3Palette(Color.WHITE, isDark = false)
        val dayChipBg = ColorUtils.compositeColors(day.alpha20, day.cardFill)
        assertNotEquals("纯白主题浅色模式下 alpha20 胶囊不能白底叠白隐形", day.cardFill, dayChipBg)
        assertTrue(ColorUtils.calculateContrast(day.textAccent, day.cardFill) >= 4.5)
        assertTrue(ColorUtils.calculateContrast(day.textTag, dayChipBg) >= 4.5)
        assertTrue(ColorUtils.calculateContrast(day.onPrimary, day.primary) >= 4.5)
        assertTrue(ColorUtils.calculateContrast(day.floatingPillContent, day.cardFill) >= 4.5)

        val nightOff = V3Palette(Color.WHITE, isDark = true, tagLegibilityBoost = 0f)
        val nightOn = V3Palette(Color.WHITE, isDark = true, tagLegibilityBoost = 1f)
        val nightChipBg = ColorUtils.compositeColors(nightOff.alpha20, nightOff.cardFill)
        assertTrue(ColorUtils.calculateContrast(nightOff.textTag, nightChipBg) >= 4.5)
        assertNotEquals("纯白深色模式下标签亮暗度滑条应有响应", nightOff.textTag, nightOn.textTag)
    }

    @Test
    fun `既有彩色主题的顶栏语义色维持原样`() {
        val ctx = themedContext(dark = false, themeRes = R.style.AppTheme_Index0)
        assertEquals(0xFF686BDD.toInt(), ToolbarThemeColors.background(ctx))
        assertEquals(Color.WHITE, ToolbarThemeColors.foreground(ctx))
        assertFalse(ToolbarThemeColors.isLightBackground(ToolbarThemeColors.background(ctx)))
    }
}
