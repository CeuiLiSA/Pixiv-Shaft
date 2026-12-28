package ceui.pixiv.ui.comic.reader

import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.translate.LocalMangaViewer
import ceui.pixiv.ui.translate.MangaBatchFloatInstaller
import ceui.pixiv.ui.translate.MangaBatchTranslateCenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ComicReaderTranslationSupportTest {

    @Test
    fun `manual selection mapper matches single full-screen paged candidate`() {
        val candidates = listOf(
            ComicManualSelectionMapper.PageCandidate(
                pageIndex = 2,
                boundsInOverlay = ComicManualSelectionMapper.RectBounds(0f, 0f, 1080f, 2400f),
            ),
        )
        val matched = ComicManualSelectionMapper.resolveTargetPage(
            selection = ComicManualSelectionMapper.RectBounds(120f, 400f, 520f, 900f),
            candidates = candidates,
            minSizePx = 32f,
        )

        assertNotNull(matched)
        assertEquals(2, matched!!.pageIndex)
        assertEquals(120f, matched.localRect.left, 0.01f)
        assertEquals(400f, matched.localRect.top, 0.01f)
        assertEquals(520f, matched.localRect.right, 0.01f)
        assertEquals(900f, matched.localRect.bottom, 0.01f)
    }

    @Test
    fun `manual selection mapper picks page with largest overlap in webtoon mode and clips to its bounds`() {
        val candidates = listOf(
            ComicManualSelectionMapper.PageCandidate(
                pageIndex = 0,
                boundsInOverlay = ComicManualSelectionMapper.RectBounds(0f, -300f, 1080f, 800f),
            ),
            ComicManualSelectionMapper.PageCandidate(
                pageIndex = 1,
                boundsInOverlay = ComicManualSelectionMapper.RectBounds(0f, 800f, 1080f, 2200f),
            ),
        )
        // 选框跨过两页交界，绝大部分落在第 1 页（y=780..1120 -> 第0页占20px，第1页占320px）
        val matched = ComicManualSelectionMapper.resolveTargetPage(
            selection = ComicManualSelectionMapper.RectBounds(200f, 780f, 560f, 1120f),
            candidates = candidates,
            minSizePx = 32f,
        )

        assertNotNull(matched)
        assertEquals(1, matched!!.pageIndex)
        assertEquals(200f, matched.localRect.left, 0.01f)
        assertEquals(0f, matched.localRect.top, 0.01f)
        assertEquals(560f, matched.localRect.right, 0.01f)
        assertEquals(320f, matched.localRect.bottom, 0.01f)
    }

    @Test
    fun `manual selection mapper rejects boxes smaller than threshold or outside all pages`() {
        val candidates = listOf(
            ComicManualSelectionMapper.PageCandidate(
                pageIndex = 0,
                boundsInOverlay = ComicManualSelectionMapper.RectBounds(0f, 100f, 1080f, 1200f),
            ),
        )
        assertNull(
            ComicManualSelectionMapper.resolveTargetPage(
                selection = ComicManualSelectionMapper.RectBounds(100f, 200f, 110f, 400f),
                candidates = candidates,
                minSizePx = 32f,
            ),
        )
        assertNull(
            ComicManualSelectionMapper.resolveTargetPage(
                selection = ComicManualSelectionMapper.RectBounds(100f, 1300f, 400f, 1600f),
                candidates = candidates,
                minSizePx = 32f,
            ),
        )
    }

    @Test
    fun `normalizeContentRect clamps into unit range and rejects letterbox-only boxes`() {
        val clamped = ComicManualSelectionMapper.normalizeContentRect(
            x1 = -40f,
            y1 = 250f,
            x2 = 500f,
            y2 = 1200f,
            contentWidth = 1000,
            contentHeight = 1000,
        )
        assertNotNull(clamped)
        assertEquals(0f, clamped!!.left, 0.0001f)
        assertEquals(0.25f, clamped.top, 0.0001f)
        assertEquals(0.5f, clamped.right, 0.0001f)
        assertEquals(1f, clamped.bottom, 0.0001f)

        // 完全落在图片上方留白区域（y 均为负数）归一化后折叠为空矩形，应返回 null
        assertNull(
            ComicManualSelectionMapper.normalizeContentRect(
                x1 = 100f,
                y1 = -200f,
                x2 = 400f,
                y2 = -50f,
                contentWidth = 1000,
                contentHeight = 1000,
            ),
        )
    }

    @Test
    fun `computeChangedTranslatedPages identifies added, replaced, and cleared pages only`() {
        val oldMap = mapOf(0 to "/cache/p0_v1.png", 1 to "/cache/p1_v1.png", 2 to "/cache/p2_v1.png")
        val newMap = mapOf(0 to "/cache/p0_v1.png", 1 to "/cache/p1_v2.png", 3 to "/cache/p3_v1.png")

        val changed = ComicPagerAdapter.computeChangedTranslatedPages(oldMap, newMap)
        assertEquals(setOf(1, 2, 3), changed)

        val cleared = ComicPagerAdapter.computeChangedTranslatedPages(newMap, emptyMap())
        assertEquals(setOf(0, 1, 3), cleared)
    }

    @Test
    fun `float card tap resolves to comic reader when started there and no-ops if already open`() {
        val illust = Illust(id = 12345L, title = "manga", type = "manga", page_count = 4)

        assertEquals(
            MangaBatchFloatInstaller.FloatTapAction.NONE,
            MangaBatchFloatInstaller.resolveTapAction(
                illust = illust,
                currentImageDetailIllustId = null,
                currentComicReaderIllustId = 12345L,
                viewerTarget = MangaBatchTranslateCenter.ViewerTarget.COMIC_READER,
            ),
        )
        assertEquals(
            MangaBatchFloatInstaller.FloatTapAction.NONE,
            MangaBatchFloatInstaller.resolveTapAction(
                illust = illust,
                currentImageDetailIllustId = 12345L,
                currentComicReaderIllustId = null,
                viewerTarget = MangaBatchTranslateCenter.ViewerTarget.IMAGE_DETAIL,
            ),
        )
        assertEquals(
            MangaBatchFloatInstaller.FloatTapAction.OPEN_COMIC_READER,
            MangaBatchFloatInstaller.resolveTapAction(
                illust = illust,
                currentImageDetailIllustId = null,
                currentComicReaderIllustId = 99999L,
                viewerTarget = MangaBatchTranslateCenter.ViewerTarget.COMIC_READER,
            ),
        )
        assertEquals(
            MangaBatchFloatInstaller.FloatTapAction.OPEN_IMAGE_DETAIL,
            MangaBatchFloatInstaller.resolveTapAction(
                illust = illust,
                currentImageDetailIllustId = null,
                currentComicReaderIllustId = null,
                viewerTarget = MangaBatchTranslateCenter.ViewerTarget.IMAGE_DETAIL,
            ),
        )

        val localIllust = LocalMangaViewer.buildIllust(listOf("content://test/0.png"), "local")
        assertEquals(
            MangaBatchFloatInstaller.FloatTapAction.OPEN_LOCAL_MANGA,
            MangaBatchFloatInstaller.resolveTapAction(
                illust = localIllust,
                currentImageDetailIllustId = null,
                currentComicReaderIllustId = null,
                viewerTarget = MangaBatchTranslateCenter.ViewerTarget.COMIC_READER,
            ),
        )
    }
}
