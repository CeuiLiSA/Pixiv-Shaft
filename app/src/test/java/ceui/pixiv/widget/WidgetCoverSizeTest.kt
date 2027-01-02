package ceui.pixiv.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1504 回归测试：高 DPI 竖屏桌面上封面位图不得再被压成正方形，
 * 竖屏尺寸不得再误读横屏宽度。
 */
class WidgetCoverSizeTest {

    @Test
    fun `strip slot keeps tall aspect ratio instead of clamping to square`() {
        // MIUI 14 五列桌面 4×2 三连条：单槽约 97×196dp，density 3.5。
        // 旧实现宽高独立 coerceIn(120, 360) 产出 340×360 近正方形，
        // 再被 fitXY 拉满 1:2 竖格，纵向拉伸近 2 倍。
        val (widthPx, heightPx) = WidgetCoverSize.fitWithinLongerSide(
            widthPx = 97f * 3.5f,
            heightPx = 196f * 3.5f,
            minLongerSidePx = 120,
            maxLongerSidePx = 360,
        )
        assertEquals(360, heightPx)
        assertTrue("width=$widthPx should keep ~1:2 ratio", widthPx in 175..182)
    }

    @Test
    fun `card caps longer side proportionally`() {
        // 2×2 卡片约 150×202dp，density 3.5 → 525×707px，长边封顶 600。
        val (widthPx, heightPx) = WidgetCoverSize.fitWithinLongerSide(
            widthPx = 150f * 3.5f,
            heightPx = 202f * 3.5f,
            minLongerSidePx = 200,
            maxLongerSidePx = 600,
        )
        assertEquals(600, heightPx)
        assertTrue("width=$widthPx should keep 150:202 ratio", widthPx in 443..448)
    }

    @Test
    fun `small slot scales up to minimum longer side keeping ratio`() {
        val (widthPx, heightPx) = WidgetCoverSize.fitWithinLongerSide(
            widthPx = 50f,
            heightPx = 100f,
            minLongerSidePx = 200,
            maxLongerSidePx = 600,
        )
        assertEquals(100, widthPx)
        assertEquals(200, heightPx)
    }

    @Test
    fun `slot already within bounds is unchanged`() {
        val (widthPx, heightPx) = WidgetCoverSize.fitWithinLongerSide(
            widthPx = 300f,
            heightPx = 400f,
            minLongerSidePx = 200,
            maxLongerSidePx = 600,
        )
        assertEquals(300, widthPx)
        assertEquals(400, heightPx)
    }

    @Test
    fun `portrait size picks sizes entry matching min width`() {
        // OPTION_APPWIDGET_SIZES 同时含竖屏与横屏尺寸；
        // 竖屏宽度即 OPTION_APPWIDGET_MIN_WIDTH。
        val (widthDp, heightDp) = WidgetCoverSize.selectPortraitSizeDp(
            sizesDp = listOf(320f to 130f, 560f to 180f),
            minWidthDp = 320,
            maxHeightDp = 130,
            defaultWidthDp = 320,
            defaultHeightDp = 130,
        )
        assertEquals(320f, widthDp, 0f)
        assertEquals(130f, heightDp, 0f)
    }

    @Test
    fun `portrait size without min width picks narrowest sizes entry`() {
        val (widthDp, heightDp) = WidgetCoverSize.selectPortraitSizeDp(
            sizesDp = listOf(560f to 180f, 320f to 130f),
            minWidthDp = 0,
            maxHeightDp = 0,
            defaultWidthDp = 320,
            defaultHeightDp = 130,
        )
        assertEquals(320f, widthDp, 0f)
        assertEquals(130f, heightDp, 0f)
    }

    @Test
    fun `portrait size falls back to min width and max height`() {
        // 无 SIZES（API < 31 或启动器未报）时用竖屏组合
        // MIN_WIDTH × MAX_HEIGHT，而不是横屏宽 MAX_WIDTH。
        val (widthDp, heightDp) = WidgetCoverSize.selectPortraitSizeDp(
            sizesDp = emptyList(),
            minWidthDp = 150,
            maxHeightDp = 202,
            defaultWidthDp = 150,
            defaultHeightDp = 150,
        )
        assertEquals(150f, widthDp, 0f)
        assertEquals(202f, heightDp, 0f)
    }

    @Test
    fun `portrait size falls back to defaults when launcher reports nothing`() {
        val (widthDp, heightDp) = WidgetCoverSize.selectPortraitSizeDp(
            sizesDp = listOf(0f to 0f),
            minWidthDp = 0,
            maxHeightDp = 0,
            defaultWidthDp = 280,
            defaultHeightDp = 120,
        )
        assertEquals(280f, widthDp, 0f)
        assertEquals(120f, heightDp, 0f)
    }
}
