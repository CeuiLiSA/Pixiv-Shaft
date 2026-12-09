package ceui.pixiv.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DbCallAttributionAndStoreTest {

    @Test
    fun `main thread call is attributed to current page`() {
        val result = DbCallAttribution.isFromCurrentPage(
            explicitPageKey = null,
            currentPageKey = "UserActivityV3:100",
            beginMainThread = true,
            explicitBackground = false,
        )
        assertTrue(result)
    }

    @Test
    fun `explicit pageKey on IO coroutine is attributed to current page`() {
        val result = DbCallAttribution.isFromCurrentPage(
            explicitPageKey = "TemplateActivity:200:收藏",
            currentPageKey = "TemplateActivity:200:收藏",
            beginMainThread = false,
            explicitBackground = false,
        )
        assertTrue(result)
    }

    @Test
    fun `explicit pageKey mismatch after navigation is not attributed to current page`() {
        val result = DbCallAttribution.isFromCurrentPage(
            explicitPageKey = "TemplateActivity:200:收藏",
            currentPageKey = "TemplateActivity:201:设置",
            beginMainThread = false,
            explicitBackground = false,
        )
        assertFalse(result)
    }

    @Test
    fun `explicit background scope is never attributed to current page`() {
        val result = DbCallAttribution.isFromCurrentPage(
            explicitPageKey = "MainActivity:100",
            currentPageKey = "MainActivity:100",
            beginMainThread = false,
            explicitBackground = true,
        )
        assertFalse(result)
    }

    @Test
    fun `extractCallerSummary keeps obfuscated frame for Retrace`() {
        val stack = arrayOf(
            StackTraceElement("ceui.pixiv.db.TimingDatabase", "query", "DbTiming.kt", 300),
            StackTraceElement("java.lang.Thread", "run", "Thread.java", 1012),
            StackTraceElement("b.a", "invokeSuspend", "SourceFile", 42),
            StackTraceElement("kotlin.coroutines.jvm.internal.BaseContinuationImpl", "resumeWith", "ContinuationImpl.kt", 33),
        )
        val summary = DbCallAttribution.extractCallerSummary(
            stack = stack,
            ignoredExactClasses = setOf("ceui.pixiv.db.TimingDatabase"),
        )
        assertEquals("at b.a.invokeSuspend(SourceFile:42)", summary)
    }

    @Test
    fun `deduplicate normalizes whitespace and aggregates counts and durations`() {
        val records = listOf(
            DbStallRecord(
                id = "1",
                timestampMs = 1000L,
                durationMs = 2400L,
                sql = "SELECT *   FROM download_table\nWHERE id = 1",
                thread = "io-1",
                fromCurrentPage = false,
                hostPageName = "MainActivity",
            ),
            DbStallRecord(
                id = "2",
                timestampMs = 3000L,
                durationMs = 5200L,
                sql = "SELECT * FROM download_table WHERE id = 1",
                thread = "io-2",
                fromCurrentPage = true,
                hostPageName = "DownloadActivity",
            ),
            DbStallRecord(
                id = "3",
                timestampMs = 2000L,
                durationMs = 2100L,
                sql = "DELETE FROM cache_table",
                thread = "io-3",
                fromCurrentPage = false,
            ),
        )

        val groups = DbStallRecordStore.deduplicate(records)
        assertEquals(2, groups.size)
        assertEquals("SELECT * FROM download_table WHERE id = 1", groups[0].normalizedSql)
        assertEquals(2, groups[0].count)
        assertEquals(5200L, groups[0].maxDurationMs)
        assertEquals(5200L, groups[0].latestDurationMs)
        assertTrue(groups[0].anyFromCurrentPage)

        assertEquals("DELETE FROM cache_table", groups[1].normalizedSql)
        assertEquals(1, groups[1].count)
    }

    @Test
    fun `formatForCopy outputs both raw and deduplicated summaries`() {
        val records = listOf(
            DbStallRecord(
                id = "10",
                timestampMs = 1_700_000_000_000L,
                durationMs = 3200L,
                firstRowMs = 180L,
                sql = "SELECT COUNT(*) FROM illust_table",
                thread = "arch_disk_io_1",
                fromCurrentPage = false,
                hostPageName = "MainActivity",
                callerSummary = "at HistoryFeed.load(HistoryFeed.kt:42)",
                inFlightCount = 2,
            ),
        )
        val rawText = DbStallRecordStore.formatForCopy(records, deduplicated = false)
        assertTrue(rawText.contains("显示模式: 全部 (共 1 条)"))
        assertTrue(rawText.contains("耗时 3200 ms (首行 180 ms)"))
        assertTrue(rawText.contains("\n    at HistoryFeed.load(HistoryFeed.kt:42)\n"))
        assertTrue(rawText.contains("SELECT COUNT(*) FROM illust_table"))

        val dedupText = DbStallRecordStore.formatForCopy(records, deduplicated = true)
        assertTrue(dedupText.contains("显示模式: 去重 (共 1 类 / 原始 1 条)"))
        assertTrue(dedupText.contains("[1 次] 最大 3200 ms"))
    }

    @Test
    fun `recording and copying retain SQL beyond the old length cap`() = runBlocking {
        val sql = "WITH legacy AS (\n" +
            "    SELECT ? AS viewed_at UNION ALL\n".repeat(60) +
            "    SELECT ? AS viewed_at\n)\nSELECT * FROM legacy ORDER BY viewed_at DESC LIMIT ?"
        val store = DbStallRecordStore()
        store.recordOrUpdate(
            DbStallRecord(
                id = "long-sql",
                timestampMs = 1_700_000_000_000L,
                durationMs = 2141L,
                sql = sql,
                thread = "io-1",
                fromCurrentPage = false,
            ),
        )

        val records = withTimeout(3_000L) { store.records.first { it.isNotEmpty() } }
        assertEquals(sql, records.single().sql)
        assertTrue(DbStallRecordStore.formatForCopy(records, deduplicated = false).endsWith(sql))
        assertTrue(
            DbStallRecordStore.formatForCopy(records, deduplicated = true)
                .endsWith(DbStallRecordStore.normalizeSql(sql)),
        )
    }

    @Test
    fun `clearAll ignores late updates from calls started before clear`() {
        val store = DbStallRecordStore()
        val genBeforeClear = store.currentClearGeneration()
        val staleRecord = DbStallRecord(
            id = "call-1",
            timestampMs = 1_700_000_000_000L,
            durationMs = 2_500L,
            sql = "SELECT * FROM download_table",
            thread = "io-1",
            fromCurrentPage = false,
            clearGeneration = genBeforeClear,
        )
        store.recordBatch(listOf(staleRecord))
        store.clearAll()

        // 模拟在 clearAll 之前发起的慢调用在 clearAll 之后才 end() 提交最终耗时
        store.recordOrUpdate(staleRecord.copy(durationMs = 4_800L))

        val freshRecord = DbStallRecord(
            id = "call-2",
            timestampMs = 1_700_000_005_000L,
            durationMs = 2_200L,
            sql = "SELECT * FROM illust_table",
            thread = "io-2",
            fromCurrentPage = false,
            clearGeneration = store.currentClearGeneration(),
        )
        store.recordOrUpdate(freshRecord)

        // 等待串行后台队列排空
        val deadline = System.currentTimeMillis() + 3_000L
        while (store.records.value.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }

        val current = store.records.value
        assertEquals(1, current.size)
        assertEquals("call-2", current[0].id)
    }
}
