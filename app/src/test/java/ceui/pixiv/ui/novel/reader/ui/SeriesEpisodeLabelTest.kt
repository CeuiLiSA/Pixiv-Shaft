package ceui.pixiv.ui.novel.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SeriesEpisodeLabelTest {

    @Test
    fun `ascending uses position plus one`() {
        assertEquals("1", seriesEpisodeLabel(0, descending = false, total = 10))
        assertEquals("3", seriesEpisodeLabel(2, descending = false, total = 10))
    }

    @Test
    fun `descending uses total minus position and stays stable when total known`() {
        assertEquals("10", seriesEpisodeLabel(0, descending = true, total = 10))
        assertEquals("8", seriesEpisodeLabel(2, descending = true, total = 10))
        // 追加后续页不应改前面序号：total 仍是 content_count。
        assertEquals("10", seriesEpisodeLabel(0, descending = true, total = 10))
    }
}
