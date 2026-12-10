package ceui.pixiv.ui.recommend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class RankPickerModelTest {

    @Test
    fun `formatRankCount formats sub-thousand, thousands, and millions cleanly across locales`() {
        val prev = Locale.getDefault()
        try {
            // 切到逗号小数 locale（ru），验证强制 Locale.US 不会输出 "2,35M" / "12,3k"。
            Locale.setDefault(Locale.forLanguageTag("ru-RU"))
            assertEquals("0", formatRankCount(0))
            assertEquals("86", formatRankCount(86))
            assertEquals("999", formatRankCount(999))
            assertEquals("1.0k", formatRankCount(1_000))
            assertEquals("12.3k", formatRankCount(12_345))
            assertEquals("456.8k", formatRankCount(456_789))
            assertEquals("2.35M", formatRankCount(2_349_100))
            assertEquals("12.4M", formatRankCount(12_400_000))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun `computeSpanCount adapts to narrow width, tablet width, and large font scale`() {
        assertEquals(3, RankPickerModel.computeSpanCount(sheetWidthDp = 390, fontScale = 1.0f))
        assertEquals(3, RankPickerModel.computeSpanCount(sheetWidthDp = 360, fontScale = 1.3f))
        assertEquals(2, RankPickerModel.computeSpanCount(sheetWidthDp = 320, fontScale = 1.0f))
        assertEquals(2, RankPickerModel.computeSpanCount(sheetWidthDp = 412, fontScale = 1.6f))
        assertEquals(2, RankPickerModel.computeSpanCount(sheetWidthDp = 480, fontScale = 2.0f))
        assertEquals(4, RankPickerModel.computeSpanCount(sheetWidthDp = 480, fontScale = 1.0f))
        // 480dp 平板配稍大字体（1.4x）收缩回 3 列避免卡片文字拥挤。
        assertEquals(3, RankPickerModel.computeSpanCount(sheetWidthDp = 480, fontScale = 1.4f))
    }

    @Test
    fun `computeVolumeFraction compresses skewed year distribution monotonically`() {
        assertEquals(0f, RankPickerModel.computeVolumeFraction(0, 2_349_100), 1e-4f)
        assertEquals(0f, RankPickerModel.computeVolumeFraction(100, 0), 1e-4f)

        val peak = RankPickerModel.computeVolumeFraction(2_349_100, 2_349_100)
        val mid = RankPickerModel.computeVolumeFraction(587_275, 2_349_100)
        val sparse = RankPickerModel.computeVolumeFraction(86, 2_349_100)

        assertEquals(1.0f, peak, 1e-4f)
        assertEquals(0.5f, mid, 1e-2f)
        // 极小非零年份保底 0.08 以便柱条肉眼可见，不塌成 0。
        assertEquals(0.08f, sparse, 1e-4f)
        assertTrue(peak > mid && mid > sparse)
    }

    @Test
    fun `buildEntries builds year Bento grid with selection and relative bars`() {
        val entries = RankPickerModel.buildEntries(
            style = RankPickerSheet.Style.YEAR_GRID,
            keys = arrayOf("2026", "2025", "2007"),
            labels = arrayOf("2026", "2025", "2007"),
            sublabels = arrayOf("", "", ""),
            counts = intArrayOf(2_349_100, 1_100_000, 86),
            selectedIndex = 1,
            locale = Locale.SIMPLIFIED_CHINESE,
        )

        assertEquals(3, entries.size)
        val tiles = entries.filterIsInstance<RankPickerModel.Entry.GridTile>()
        assertEquals(3, tiles.size)
        assertFalse(tiles[0].selected)
        assertTrue(tiles[1].selected)
        assertEquals("2025", tiles[1].displayLabel)
        assertEquals(1, RankPickerModel.selectedEntryPosition(entries))
        assertEquals(1.0f, tiles[0].volumeFraction, 1e-4f)
        assertTrue(tiles[1].volumeFraction in 0.65f..0.72f)
        assertEquals(0.08f, tiles[2].volumeFraction, 1e-4f)
    }

    @Test
    fun `buildEntries groups YYYY-MM months by year preserving order and totals`() {
        val entries = RankPickerModel.buildEntries(
            style = RankPickerSheet.Style.MONTH_GRID,
            keys = arrayOf("2026-12", "2026-11", "2025-12", "2025-01"),
            labels = arrayOf("2026-12", "2026-11", "2025-12", "2025-01"),
            sublabels = arrayOf("", "", "", ""),
            counts = intArrayOf(12_000, 18_000, 9_000, 6_000),
            selectedIndex = 2,
            locale = Locale.US,
        )

        // 2 个年份分组头 + 4 个月份卡
        assertEquals(6, entries.size)

        val h2026 = entries[0] as RankPickerModel.Entry.SectionHeader
        assertEquals("2026", h2026.title)
        assertEquals(30_000, h2026.totalCount)

        val dec2026 = entries[1] as RankPickerModel.Entry.GridTile
        assertEquals("2026-12", dec2026.key)
        assertEquals("Dec", dec2026.displayLabel)
        assertEquals("2026-12", dec2026.fullLabel)
        assertFalse(dec2026.selected)

        val nov2026 = entries[2] as RankPickerModel.Entry.GridTile
        assertEquals("Nov", nov2026.displayLabel)
        assertEquals(1.0f, nov2026.volumeFraction, 1e-4f)

        val h2025 = entries[3] as RankPickerModel.Entry.SectionHeader
        assertEquals("2025", h2025.title)
        assertEquals(15_000, h2025.totalCount)

        val dec2025 = entries[4] as RankPickerModel.Entry.GridTile
        assertEquals("2025-12", dec2025.key)
        assertTrue(dec2025.selected)
        assertEquals(4, RankPickerModel.selectedEntryPosition(entries))
    }

    @Test
    fun `buildEntries month grid falls back safely to flat tiles when keys are malformed`() {
        val entries = RankPickerModel.buildEntries(
            style = RankPickerSheet.Style.MONTH_GRID,
            keys = arrayOf("2026-12", "latest"),
            labels = arrayOf("2026-12", "Latest"),
            sublabels = arrayOf("", ""),
            counts = intArrayOf(100, 50),
            selectedIndex = 0,
            locale = Locale.US,
        )

        assertEquals(2, entries.size)
        assertTrue(entries.all { it is RankPickerModel.Entry.GridTile })
        assertEquals("Latest", (entries[1] as RankPickerModel.Entry.GridTile).displayLabel)
    }

    @Test
    fun `parseYearMonth validates strict YYYY-MM range`() {
        assertEquals("2026" to 12, RankPickerModel.parseYearMonth("2026-12"))
        assertEquals("2024" to 1, RankPickerModel.parseYearMonth("2024-01"))
        assertNull(RankPickerModel.parseYearMonth("2026-00"))
        assertNull(RankPickerModel.parseYearMonth("2026-13"))
        assertNull(RankPickerModel.parseYearMonth("26-12"))
        assertNull(RankPickerModel.parseYearMonth("2026"))
        assertNull(RankPickerModel.parseYearMonth("abcd-05"))
    }
}
