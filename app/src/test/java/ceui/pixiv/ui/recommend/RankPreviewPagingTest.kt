package ceui.pixiv.ui.recommend

import ceui.pixiv.feeds.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RankPreviewPagingTest {

    private data class Item(val id: Int) : FeedItem {
        override val feedKey: Any get() = id
    }

    private val limit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT

    @Test
    fun `real server cursor always wins`() {
        assertEquals("https://v2/next", RankPreviewPaging.nextCursor("https://v2/next", true, limit, limit, resumed = false))
        assertEquals("https://v2/next", RankPreviewPaging.nextCursor("https://v2/next", null, 3, limit, resumed = true))
    }

    @Test
    fun `truncated preview page hands out the resume placeholder once`() {
        assertEquals(
            RankPreviewPaging.RESUME_CURSOR,
            RankPreviewPaging.nextCursor(null, true, limit, limit, resumed = false),
        )
        assertEquals(
            RankPreviewPaging.RESUME_CURSOR,
            RankPreviewPaging.nextCursor("", true, limit, limit, resumed = false),
        )
        // 续拉回来还是预览（仍拿不到票）就收成到底，不能反复空转
        assertNull(RankPreviewPaging.nextCursor(null, true, limit, limit, resumed = true))
    }

    @Test
    fun `sparse or non-preview pages end normally`() {
        // 稀疏榜单（比如某年只有 8 件）：服务端也会标 preview，但没被截断，不该挂升级卡
        assertNull(RankPreviewPaging.nextCursor(null, true, 8, limit, resumed = false))
        assertNull(RankPreviewPaging.nextCursor(null, false, limit, limit, resumed = false))
        assertNull(RankPreviewPaging.nextCursor(null, null, limit, limit, resumed = false))
        assertTrue(RankPreviewPaging.isResume(RankPreviewPaging.RESUME_CURSOR))
        assertFalse(RankPreviewPaging.isResume(null))
        assertFalse(RankPreviewPaging.isResume("https://v2/next"))
    }

    @Test
    fun `free user still gets the upgrade footer for a server preview page`() {
        val items = (1..limit).map(::Item)
        val cursor = RankPreviewPaging.nextCursor(null, true, items.size, limit, resumed = false)
        val slice = DiscoverRankPolicy.sliceForPreview(items, reachedEnd = cursor == null, previewLimit = limit)
        assertTrue(slice.hasMoreBehindGate)
        assertEquals(limit, slice.previewContentCount)

        // 对照：没有占位游标时（旧行为）预览页会被当成到底，升级卡消失
        val legacy = DiscoverRankPolicy.sliceForPreview(items, reachedEnd = true, previewLimit = limit)
        assertFalse(legacy.hasMoreBehindGate)
    }
}
