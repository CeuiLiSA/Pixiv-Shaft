package ceui.pixiv.pdf

import ceui.loxia.ImageUrls
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.api.model.MetaSinglePage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfPageUrlsTest {
    @Test
    fun `missing interior page must not repeat the cover`() {
        val illust = Illust(
            id = 1,
            page_count = 2,
            image_urls = ImageUrls(large = "https://img.test/cover.jpg"),
            meta_pages = listOf(MetaPage(ImageUrls(large = "https://img.test/p0.jpg")), MetaPage()),
        )
        assertNull(pdfPageUrls(illust, originalQuality = false))
    }

    @Test
    fun `original export requires an original for each page`() {
        val illust = Illust(
            id = 1,
            page_count = 2,
            meta_pages = listOf(
                MetaPage(ImageUrls(original = "https://img.test/p0.jpg")),
                MetaPage(ImageUrls(large = "https://img.test/p1_large.jpg")),
            ),
        )
        assertNull(pdfPageUrls(illust, originalQuality = true))
        assertEquals(
            listOf("https://img.test/p0.jpg", "https://img.test/p1_large.jpg"),
            pdfPageUrls(illust, originalQuality = false),
        )
    }

    @Test
    fun `single page original can come from meta single page`() {
        val url = "https://img.test/original.jpg"
        val illust = Illust(id = 1, page_count = 1, meta_single_page = MetaSinglePage(url))
        assertEquals(listOf(url), pdfPageUrls(illust, originalQuality = true))
    }
}
