package ceui.pixiv.ui.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NovelDetailMathTest {

    @Test
    fun `封面缩略图去掉 c 段得到母图`() {
        assertEquals(
            "https://i.pximg.net/novel-cover-master/img/2026/10/26/00/18/36/ci29473168_abc_master1200.jpg",
            novelCoverMasterUrl(
                "https://i.pximg.net/c/240x480_80/novel-cover-master/img/2026/10/26/00/18/36/ci29473168_abc_master1200.jpg"
            ),
        )
    }

    @Test
    fun `换了镜像域名也认`() {
        assertEquals(
            "https://i.pixiv.re/novel-cover-master/img/a.jpg",
            novelCoverMasterUrl("https://i.pixiv.re/c/600x600/novel-cover-master/img/a.jpg"),
        )
    }

    @Test
    fun `默认封面和其它形状不算真封面`() {
        assertNull(novelCoverMasterUrl("https://s.pximg.net/common/images/novel_thumb/novel_thumb_1.jpg"))
        assertNull(novelCoverMasterUrl("https://i.pximg.net/novel-cover-master/img/a.jpg"))
        assertNull(novelCoverMasterUrl("https://i.pximg.net/c/240x480_80/img-master/img/a.jpg"))
        assertNull(novelCoverMasterUrl(""))
        assertNull(novelCoverMasterUrl(null))
    }

    @Test
    fun `阅读时长按每分钟 500 字四舍五入且至少 1 分钟`() {
        assertEquals(14, novelReadingMinutes(6940))
        assertEquals(1, novelReadingMinutes(1))
        assertEquals(1, novelReadingMinutes(749))
        assertEquals(2, novelReadingMinutes(750))
        assertNull(novelReadingMinutes(0))
        assertNull(novelReadingMinutes(null))
    }

    @Test
    fun `没读过不显示进度`() {
        assertNull(novelReadingPercent(charIndex = 0, pageIndex = 0, totalPages = 0, textLength = 6940))
        assertNull(novelReadingPercent(charIndex = 0, pageIndex = 0, totalPages = 30, textLength = 6940))
    }

    @Test
    fun `分页模式按页算`() {
        assertEquals(40, novelReadingPercent(charIndex = 2800, pageIndex = 11, totalPages = 30, textLength = 6940))
        assertEquals(100, novelReadingPercent(charIndex = 6900, pageIndex = 29, totalPages = 30, textLength = 6940))
    }

    @Test
    fun `滚动模式按字数算并夹在 1 到 100`() {
        assertEquals(42, novelReadingPercent(charIndex = 2915, pageIndex = 0, totalPages = 0, textLength = 6940))
        assertEquals(1, novelReadingPercent(charIndex = 3, pageIndex = 0, totalPages = 0, textLength = 6940))
        assertEquals(100, novelReadingPercent(charIndex = 9000, pageIndex = 0, totalPages = 0, textLength = 6940))
        assertNull(novelReadingPercent(charIndex = 100, pageIndex = 0, totalPages = 0, textLength = null))
    }

    @Test
    fun `滚动模式优先使用实测滚动百分比并在底边返回 100`() {
        // 滑到底部时视口顶部仍留一屏正文，charIndex < textLength；实测 scrollPercent=100 必须返回 100
        assertEquals(
            100,
            novelReadingPercent(charIndex = 9800, pageIndex = 0, totalPages = 0, textLength = 10000, scrollPercent = 100),
        )
        // 单大段小说首项 charIndex 始终为 0，滑到底部时 scrollPercent=100 仍应返回 100
        assertEquals(
            100,
            novelReadingPercent(charIndex = 0, pageIndex = 0, totalPages = 0, textLength = 3000, scrollPercent = 100),
        )
        // textLength 未知时也能直接展示实测滚动百分比
        assertEquals(
            67,
            novelReadingPercent(charIndex = 1200, pageIndex = 0, totalPages = 0, textLength = null, scrollPercent = 67),
        )
        // 轻微向下滚动（charIndex > 0 但百分比不足 1%）仍夹到 1%；全 0 仍算未读
        assertEquals(
            1,
            novelReadingPercent(charIndex = 120, pageIndex = 0, totalPages = 0, textLength = 50000, scrollPercent = 0),
        )
        assertNull(
            novelReadingPercent(charIndex = 0, pageIndex = 0, totalPages = 0, textLength = 10000, scrollPercent = 0),
        )
        // 翻页模式以页数为准
        assertEquals(
            40,
            novelReadingPercent(charIndex = 2800, pageIndex = 11, totalPages = 30, textLength = 6940, scrollPercent = 99),
        )
    }

    @Test
    fun `顶部渐进模糊保护高度按状态栏与缓冲余量计算，无状态栏时归零`() {
        assertEquals(0, novelTopScrollEdgeAnchorPx(statusBarTopPx = 0, extraAnchorPx = 48))
        assertEquals(0, novelTopScrollEdgeAnchorPx(statusBarTopPx = -10, extraAnchorPx = 48))
        assertEquals(180, novelTopScrollEdgeAnchorPx(statusBarTopPx = 132, extraAnchorPx = 48))
        assertEquals(132, novelTopScrollEdgeAnchorPx(statusBarTopPx = 132, extraAnchorPx = -12))
    }

    @Test
    fun `顶部渐进模糊透明度在滚顶归零并在行程内线性夹到 1`() {
        assertEquals(0f, novelTopScrollEdgeAlpha(scrolledPx = 0, fadeRangePx = 120), 1e-6f)
        assertEquals(0f, novelTopScrollEdgeAlpha(scrolledPx = -20, fadeRangePx = 120), 1e-6f)
        assertEquals(0f, novelTopScrollEdgeAlpha(scrolledPx = 40, fadeRangePx = 0), 1e-6f)
        assertEquals(0.25f, novelTopScrollEdgeAlpha(scrolledPx = 30, fadeRangePx = 120), 1e-6f)
        assertEquals(0.5f, novelTopScrollEdgeAlpha(scrolledPx = 60, fadeRangePx = 120), 1e-6f)
        assertEquals(1f, novelTopScrollEdgeAlpha(scrolledPx = 120, fadeRangePx = 120), 1e-6f)
        assertEquals(1f, novelTopScrollEdgeAlpha(scrolledPx = 360, fadeRangePx = 120), 1e-6f)
    }
}
