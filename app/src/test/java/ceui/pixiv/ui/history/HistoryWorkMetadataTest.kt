package ceui.pixiv.ui.history

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryWorkMetadataTest {
    @Test
    fun digestMatchesJsonStringifyAndSnapshotDropsViewerState() {
        val raw = """
            {"id":42,"title":"\u732b\u0000\uD800\uD83D\uDE00\\u0000\n\t\"<>\u2028\u2029\u0001",
              "user":{"id":"1234","is_followed":true},"x_restrict":1,"illust_ai_type":2,"page_count":8,
              "is_bookmarked":true,"tags":[{"name":"tag","is_muted":false}]}
        """.trimIndent()
        val snapshot = requireNotNull(HistoryWorkMetadata.snapshot("illust", 42, raw))
        val work = JsonParser.parseString(snapshot).asJsonObject

        assertEquals(HistoryWorkMetaHint(1, "e1c9e4d3"), HistoryWorkMetadata.hint("illust", work))
        assertEquals(HistoryWorkMetadata.hint("illust", work), HistoryWorkMetadata.hint("manga", work))
        assertTrue(work["title"].asString.contains("\\u0000"))
        assertFalse(work.has("is_bookmarked"))
        assertFalse(work["user"].asJsonObject.has("is_followed"))
        assertFalse(work["tags"].asJsonArray[0].asJsonObject.has("is_muted"))
        assertEquals("tag", work["tags"].asJsonArray[0].asJsonObject["name"].asString)
    }

    @Test
    fun novelAndUserUseDefaultAiAndOnlyMatchingWorkIsQueued() {
        val raw = """{"id":42,"title":"novel","user":{"id":9},"illust_ai_type":2,"page_count":0,"x_restrict":-2}"""
        val work = JsonParser.parseString(raw).asJsonObject

        assertEquals(HistoryWorkMetaHint(0, "55e6bb96"), HistoryWorkMetadata.hint("novel", work))
        assertEquals(HistoryWorkMetaHint(0, "55e6bb96"), HistoryWorkMetadata.hint("user", work))
        assertEquals(HistoryWorkMetaHint(0, "2d9e084a"), HistoryWorkMetadata.hint("user", JsonParser.parseString("{}").asJsonObject))
        assertNull(HistoryWorkMetadata.snapshot("illust", 99, raw))
        assertNull(HistoryWorkMetadata.snapshot("unknown", 42, raw))
        assertNull(HistoryWorkMetadata.snapshot("illust", 42, "{}"))
    }
}
