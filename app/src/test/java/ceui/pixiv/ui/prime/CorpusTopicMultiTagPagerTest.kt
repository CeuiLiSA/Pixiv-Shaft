package ceui.pixiv.ui.prime

import ceui.pixiv.api.model.Illust
import ceui.pixiv.shaftapi.CorpusWorkPage
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CorpusTopicMultiTagPagerTest {

    @Test
    fun `interleaves multiple tags across pages and deduplicates against initial seen ids`() = runTest {
        val requests = mutableListOf<CorpusTopicWorksRequest>()
        val pageMap = mapOf(
            ("tag:A:popular:null") to CorpusWorkPage(
                illusts = listOf(illust(1), illust(2), illust(3)),
                limit = 15,
                next_cursor = "a_p2",
            ),
            ("tag:A:popular:a_p2") to CorpusWorkPage(
                illusts = listOf(illust(4), illust(5)),
                limit = 15,
                next_cursor = null,
            ),
            ("tag:B:popular:null") to CorpusWorkPage(
                illusts = listOf(illust(2), illust(10), illust(11)),
                limit = 15,
                next_cursor = "b_p2",
            ),
            ("tag:B:popular:b_p2") to CorpusWorkPage(
                illusts = listOf(illust(12)),
                limit = 15,
                next_cursor = null,
            ),
        )

        val start = CorpusTopicCursor.initial(listOf("A", "B"), seenIds = setOf(1L))
        val batch1 = CorpusTopicMultiTagPager.loadNextBatch(start, r18 = 2, excludeAi = true) { req ->
            requests += req
            val key = "${if (req.tag != null) "tag:${req.tag}" else "kw:${req.keyword}"}:${req.sort}:${req.cursor}"
            pageMap[key] ?: CorpusWorkPage()
        }

        // id=1 was already in initial seenIds; id=2 appears in both A and B and must only appear once,
        // while pointer-based round-robin keeps A and B strictly interleaved (A:2, B:10, A:3, B:11).
        assertEquals(listOf(2L, 10L, 3L, 11L), batch1.illusts.map { it.id })
        assertTrue(batch1.nextCursor.hasMore)
        assertTrue(requests.all { it.r18 == 2 && it.ai == "exclude" && it.sort == "popular" })

        val batch2 = CorpusTopicMultiTagPager.loadNextBatch(batch1.nextCursor, r18 = 2, excludeAi = true) { req ->
            val key = "${if (req.tag != null) "tag:${req.tag}" else "kw:${req.keyword}"}:${req.sort}:${req.cursor}"
            pageMap[key] ?: CorpusWorkPage()
        }
        assertEquals(listOf(4L, 12L, 5L), batch2.illusts.map { it.id })
        assertTrue(batch2.nextCursor.hasMore) // transitions to KEYWORD_POPULAR because tagWorksSeen < 30
    }

    @Test
    fun `falls back immediately to keyword popular in the same turn when exact tag returns empty`() = runTest {
        val requests = mutableListOf<CorpusTopicWorksRequest>()
        val start = CorpusTopicCursor.initial(listOf("芙宁娜"))
        val batch = CorpusTopicMultiTagPager.loadNextBatch(start, r18 = 0, excludeAi = false) { req ->
            requests += req
            when {
                req.tag == "芙宁娜" -> CorpusWorkPage(emptyList(), limit = req.limit, next_cursor = null)
                req.keyword == "芙宁娜" && req.sort == "popular" ->
                    CorpusWorkPage(listOf(illust(101), illust(102)), limit = req.limit, next_cursor = "kw2")
                else -> CorpusWorkPage()
            }
        }

        assertEquals(2, requests.size)
        assertEquals("芙宁娜", requests[0].tag)
        assertNull(requests[0].keyword)
        assertNull(requests[1].tag)
        assertEquals("芙宁娜", requests[1].keyword)
        assertEquals(listOf(101L, 102L), batch.illusts.map { it.id })
        assertEquals(CorpusLaneStage.KEYWORD_POPULAR, batch.nextCursor.lanes.single().stage)
        assertEquals("kw2", batch.nextCursor.lanes.single().cursor)
    }

    @Test
    fun `exhausts cleanly when both tag and keyword have no matching works`() = runTest {
        val start = CorpusTopicCursor.initial(listOf("nonexistent_tag"))
        val batch = CorpusTopicMultiTagPager.loadNextBatch(start, r18 = 0, excludeAi = false) {
            CorpusWorkPage(emptyList(), limit = it.limit, next_cursor = null)
        }
        assertTrue(batch.illusts.isEmpty())
        assertFalse(batch.nextCursor.hasMore)
        assertEquals(CorpusLaneStage.EXHAUSTED, batch.nextCursor.lanes.single().stage)
    }

    @Test
    fun `rotates across more than three tags without exceeding three concurrent lanes per batch`() = runTest {
        val seenTagsPerBatch = mutableListOf<List<String>>()
        var cursor = CorpusTopicCursor.initial(listOf("T1", "T2", "T3", "T4", "T5"))
        repeat(2) { round ->
            val batchTags = mutableListOf<String>()
            val result = CorpusTopicMultiTagPager.loadNextBatch(cursor, r18 = 0, excludeAi = false) { req ->
                val name = req.tag ?: req.keyword!!
                synchronized(batchTags) { batchTags += name }
                val base = (round * 100 + name.drop(1).toInt() * 10).toLong()
                CorpusWorkPage(listOf(illust(base)), limit = req.limit, next_cursor = "next_$round")
            }
            seenTagsPerBatch += batchTags.sorted()
            cursor = result.nextCursor
        }
        assertEquals(listOf("T1", "T2", "T3"), seenTagsPerBatch[0])
        assertEquals(listOf("T1", "T4", "T5"), seenTagsPerBatch[1])
    }

    @Test
    fun `initial cursor rotates starting lane using startLaneIndex modulo tag count`() = runTest {
        val cursor = CorpusTopicCursor.initial(listOf("T1", "T2", "T3", "T4", "T5"), startLaneIndex = 7)
        assertEquals(2, cursor.nextLaneIndex)
        val picked = mutableListOf<String>()
        CorpusTopicMultiTagPager.loadNextBatch(cursor, r18 = 0, excludeAi = false) { req ->
            val name = req.tag ?: req.keyword!!
            synchronized(picked) { picked += name }
            CorpusWorkPage(listOf(illust(name.drop(1).toLong())), limit = req.limit, next_cursor = "n1")
        }
        assertEquals(listOf("T3", "T4", "T5"), picked.sorted())
    }

    @Test
    fun `preserves failed lane for retry when sibling lanes succeed and throws only when all fail`() = runTest {
        val start = CorpusTopicCursor.initial(listOf("Good", "Flaky"))
        val partial = CorpusTopicMultiTagPager.loadNextBatch(start, r18 = 0, excludeAi = false) { req ->
            if (req.tag == "Flaky") throw IOException("transient")
            CorpusWorkPage(listOf(illust(77)), limit = req.limit, next_cursor = "g2")
        }
        assertEquals(listOf(77L), partial.illusts.map { it.id })
        assertEquals("g2", partial.nextCursor.lanes[0].cursor)
        // Failed lane remains untouched so the next turn retries from its original position.
        assertEquals(CorpusLaneStage.TAG_POPULAR, partial.nextCursor.lanes[1].stage)
        assertNull(partial.nextCursor.lanes[1].cursor)

        var threw = false
        try {
            CorpusTopicMultiTagPager.loadNextBatch(
                CorpusTopicCursor.initial(listOf("Down1", "Down2")),
                r18 = 0,
                excludeAi = false,
            ) { throw IOException("down") }
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `collectFiltered stops once target count is met across multiple rounds`() = runTest {
        var calls = 0
        val start = CorpusTopicCursor.initial(listOf("A"))
        val (items, nextCursor) = CorpusTopicMultiTagPager.collectFiltered(
            startCursor = start,
            r18 = 0,
            excludeAi = false,
            targetCount = 4,
            maxRounds = 3,
            transform = { batch -> batch.filter { it.id % 2L == 0L } },
        ) { req ->
            calls++
            val base = (calls - 1) * 4L
            CorpusWorkPage(
                illusts = (1L..4L).map { illust(base + it) },
                limit = req.limit,
                next_cursor = "p$calls",
            )
        }
        // Round 1 yields ids 2,4 (2 items); Round 2 yields ids 6,8 (total 4 -> stops before round 3).
        assertEquals(2, calls)
        assertEquals(listOf(2L, 4L, 6L, 8L), items.map { it.id })
        assertEquals("p2", nextCursor.lanes.single().cursor)
    }

    @Test
    fun `collectFiltered preserves items already fetched when a subsequent round fails`() = runTest {
        var calls = 0
        val start = CorpusTopicCursor.initial(listOf("A"))
        val (items, nextCursor) = CorpusTopicMultiTagPager.collectFiltered(
            startCursor = start,
            r18 = 0,
            excludeAi = false,
            targetCount = 10,
            maxRounds = 2,
            transform = { it },
        ) { req ->
            calls++
            if (calls == 2) throw IOException("round 2 timeout")
            CorpusWorkPage(
                illusts = listOf(illust(11), illust(12)),
                limit = req.limit,
                next_cursor = "p2",
            )
        }
        assertEquals(2, calls)
        assertEquals(listOf(11L, 12L), items.map { it.id })
        assertEquals("p2", nextCursor.lanes.single().cursor)
    }

    private fun illust(id: Long) = Illust(id = id)
}
