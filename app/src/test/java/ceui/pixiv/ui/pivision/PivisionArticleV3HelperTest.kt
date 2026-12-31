package ceui.pixiv.ui.pivision

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ContextThemeWrapper
import android.view.View
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PivisionArticleV3HelperTest {

    @Test
    fun `format helpers normalize index, date, and host hint`() {
        assertEquals("01", PivisionArticleV3Helper.formatArtworkIndex(0))
        assertEquals("01", PivisionArticleV3Helper.formatArtworkIndex(1))
        assertEquals("12", PivisionArticleV3Helper.formatArtworkIndex(12))

        assertEquals("2026.12.31", PivisionArticleV3Helper.formatDisplayDate("2026-12-31T10:00:00+09:00"))
        assertEquals("2026.12.31", PivisionArticleV3Helper.formatDisplayDate("2026.12.31"))
        assertEquals("", PivisionArticleV3Helper.formatDisplayDate("   "))

        assertEquals("pixiv.net/artworks/123", PivisionArticleV3Helper.extractHostHint("https://www.pixiv.net/artworks/123"))
    }

    @Test
    fun `formatDisplayTitle converts paired dash subtitles to middle dot cleanly`() {
        assertEquals(
            "放松一下♡ · 咖啡厅插画特辑",
            PivisionArticleV3Helper.formatDisplayTitle("放松一下♡ -咖啡厅插画特辑 -"),
        )
        assertEquals(
            "通往神圣领域的大门 · 鸟居插画特辑",
            PivisionArticleV3Helper.formatDisplayTitle("通往神圣领域的大门 -鸟居插画特辑 -"),
        )
        assertEquals(
            "深受街坊邻居喜爱♡ · 《赛马娘 Pretty Derby》优秀素质同人作品特辑",
            PivisionArticleV3Helper.formatDisplayTitle(
                "深受街坊邻居喜爱♡ - 《赛马娘 Pretty Derby》优秀素质同人作品特辑 -",
            ),
        )
        assertEquals(
            "心系星河。 · 星空插画特辑",
            PivisionArticleV3Helper.formatDisplayTitle("心系星河。-星空插画特辑-"),
        )
        assertEquals(
            "SP-01 角色设计 · T-Shirt 插画特辑",
            PivisionArticleV3Helper.formatDisplayTitle("SP-01 角色设计 - T-Shirt 插画特辑 -"),
        )
        assertEquals(
            "「Re:Zero -从零开始-」同人特辑 · 插画特辑",
            PivisionArticleV3Helper.formatDisplayTitle("「Re:Zero -从零开始-」同人特辑 -插画特辑-"),
        )
        assertEquals(
            "Relaxing Time · Cafe Illustrations",
            PivisionArticleV3Helper.formatDisplayTitle("Relaxing Time - Cafe Illustrations -"),
        )
        assertEquals(
            "咖啡厅插画特辑",
            PivisionArticleV3Helper.formatDisplayTitle("- 咖啡厅插画特辑 -"),
        )
        assertEquals(
            "【特集】かわいい猫のイラスト",
            PivisionArticleV3Helper.formatDisplayTitle("【特集】かわいい猫のイラスト"),
        )
        assertEquals(
            "血型 A-",
            PivisionArticleV3Helper.formatDisplayTitle("血型 A-"),
        )
        assertEquals("", PivisionArticleV3Helper.formatDisplayTitle("   "))
    }

    @Test
    fun `buildBentoMetrics adapts cleanly between curated artwork and editorial articles`() {
        val artworkDetail = PivisionArticleDetail(
            articleId = "12212",
            canonicalUrl = "https://www.pixivision.net/zh/a/12212",
            title = "Test",
            categoryLabel = "插画",
            categorySlug = "illustration",
            publishDate = "2026-12-31",
            eyecatchImageUrl = null,
            descriptionHtml = null,
            descriptionPlain = "导语",
            blocks = listOf(
                PivisionBlock.Artwork(1, 100L, "A", 1L, "Artist1", null, "https://i.pximg.net/a.jpg", "https://www.pixiv.net/artworks/100"),
                PivisionBlock.Artwork(2, 101L, "B", 2L, "Artist2", null, "https://i.pximg.net/b.jpg", "https://www.pixiv.net/artworks/101"),
                PivisionBlock.Artwork(3, 102L, "C", 1L, "Artist1", null, "https://i.pximg.net/c.jpg", "https://www.pixiv.net/artworks/102"),
            ),
            tags = listOf(PivisionTag("礼服")),
            relatedSections = emptyList(),
            estimatedReadMinutes = 2,
        )
        assertEquals(
            listOf(
                PivisionBentoMetric(PivisionBentoMetricKind.WORKS, 3),
                PivisionBentoMetric(PivisionBentoMetricKind.ARTISTS, 2),
                PivisionBentoMetric(PivisionBentoMetricKind.READ_MINUTES, 2),
            ),
            PivisionArticleV3Helper.buildBentoMetrics(artworkDetail),
        )

        val editorialDetail = artworkDetail.copy(
            blocks = listOf(
                PivisionBlock.Paragraph("<p>Text</p>", "Text"),
                PivisionBlock.EditorialImage("https://i.pximg.net/e1.jpg"),
                PivisionBlock.EditorialImage("https://i.pximg.net/e2.jpg"),
                PivisionBlock.EmbeddedArticle("11563", "Related", "https://www.pixivision.net/zh/a/11563", null, null),
            ),
            estimatedReadMinutes = 4,
        )
        assertEquals(
            listOf(
                PivisionBentoMetric(PivisionBentoMetricKind.IMAGES, 2),
                PivisionBentoMetric(PivisionBentoMetricKind.RELATED, 1),
                PivisionBentoMetric(PivisionBentoMetricKind.READ_MINUTES, 4),
            ),
            PivisionArticleV3Helper.buildBentoMetrics(editorialDetail),
        )
    }

    @Test
    fun `category pill palettes satisfy WCAG AA 4_5 contrast in both light and dark modes`() {
        val bgLight = 0xFFFAFAFA.toInt()
        val bgDark = 0xFF08080C.toInt()
        val slugs = listOf("illustration", "illust", "manga", "inspiration", "interview", "news", null, "unknown")

        for (isDark in listOf(false, true)) {
            val baseBg = if (isDark) bgDark else bgLight
            for (slug in slugs) {
                val p = PivisionArticleV3Helper.categoryPillPalette(slug, isDark)
                val compositedBg = ColorUtils.compositeColors(p.fill, baseBg)
                val ratio = ColorUtils.calculateContrast(p.text, compositedBg)
                assertTrue(
                    "Contrast too low for slug=$slug (isDark=$isDark): $ratio",
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun `PivisionArticleSkeletonView and PivisionBodySkeletonView draw cleanly across widths`() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index0)
        val fullSkeleton = PivisionArticleSkeletonView(themed)
        val bodySkeleton = PivisionBodySkeletonView(themed)

        for (widthPx in listOf(1080, 720, 320)) {
            fullSkeleton.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2200, View.MeasureSpec.EXACTLY),
            )
            fullSkeleton.layout(0, 0, widthPx, 2200)
            val bmp1 = Bitmap.createBitmap(widthPx, 2200, Bitmap.Config.ARGB_8888)
            fullSkeleton.draw(Canvas(bmp1))
            bmp1.recycle()

            bodySkeleton.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.AT_MOST),
            )
            bodySkeleton.layout(0, 0, widthPx, bodySkeleton.measuredHeight)
            val bmp2 = Bitmap.createBitmap(widthPx, bodySkeleton.measuredHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            bodySkeleton.draw(Canvas(bmp2))
            bmp2.recycle()
        }
        assertEquals(320, fullSkeleton.width)
    }
}
