package ceui.pixiv.cache

import ceui.loxia.Novel
import ceui.pixiv.api.model.NovelSeriesDetail
import ceui.pixiv.api.model.NovelSeriesResp
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NovelSeriesLoaderTest {

    @Test
    fun `observe emits each page and only stores after completion`() = runTest {
        val seriesId = 501L
        val pages = listOf(
            page(seriesId, novels = (1L..3L).map(::novel), next = "next", total = 6, firstId = 1L),
            page(seriesId, novels = (4L..6L).map(::novel), next = null, total = 6, firstId = 1L),
        )
        val fetches = AtomicInteger(0)
        val loader = NovelSeriesLoader(backgroundScope) { id, lastOrder ->
            assertEquals(seriesId, id)
            val index = fetches.getAndIncrement()
            if (index == 0) assertNull(lastOrder) else assertEquals(3, lastOrder)
            pages[index]
        }

        val progress = mutableListOf<SeriesCache.SeriesData<Novel>>()
        loader.observe(seriesId).collect { progress.add(it) }

        assertEquals(listOf(3, 6), progress.map { it.items.size })
        assertFalse(progress[0].fullyLoaded)
        assertTrue(progress.last().fullyLoaded)
        assertEquals(6, progress.last().total)
        assertEquals(1L, progress.last().firstEpisodeId)

        val cached = loader.peek(seriesId)
        assertEquals(6, cached?.items?.size)
        assertTrue(cached?.fullyLoaded == true)
        assertEquals(2, fetches.get())
    }

    @Test
    fun `peek stays empty while pages are still loading`() = runTest {
        val seriesId = 502L
        val gate = CompletableDeferred<Unit>()
        val loader = NovelSeriesLoader(backgroundScope) { _, lastOrder ->
            if (lastOrder == null) {
                page(seriesId, novels = listOf(novel(1), novel(2)), next = "next", total = 4, firstId = 1L)
            } else {
                gate.await()
                page(seriesId, novels = listOf(novel(3), novel(4)), next = null, total = 4, firstId = 1L)
            }
        }

        val partial = loader.observe(seriesId).first()
        assertEquals(2, partial.items.size)
        assertNull(loader.peek(seriesId))

        val full = async { loader.load(seriesId) }
        gate.complete(Unit)
        val loaded = full.await()
        assertEquals(4, loaded.items.size)
        assertTrue(loaded.fullyLoaded)
        assertEquals(4, loader.peek(seriesId)?.items?.size)
    }

    @Test
    fun `loadNovelSeries waits for full result and is not poisoned by partials`() = runTest {
        val seriesId = 503L
        val loader = NovelSeriesLoader(backgroundScope) { _, lastOrder ->
            if (lastOrder == null) {
                page(seriesId, novels = (1L..2L).map(::novel), next = "next", total = 4, firstId = 1L)
            } else {
                page(seriesId, novels = (3L..4L).map(::novel), next = null, total = 4, firstId = 1L)
            }
        }
        val loaded = loader.load(seriesId)
        assertEquals((1L..4L).toList(), loaded.items.map { it.id })
    }

    @Test
    fun `page failure keeps shared cache empty`() = runTest {
        val seriesId = 504L
        val loader = NovelSeriesLoader(backgroundScope) { _, _ ->
            error("boom")
        }
        try {
            loader.load(seriesId)
            fail("expected failure")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        assertNull(loader.peek(seriesId))
    }

    @Test
    fun `max pages marks fullyLoaded false but still stores terminal snapshot`() = runTest {
        val seriesId = 505L
        var calls = 0
        val loader = NovelSeriesLoader(backgroundScope) { _, _ ->
            calls++
            page(
                seriesId,
                novels = listOf(novel(calls.toLong())),
                next = "more",
                total = 99,
                firstId = 1L,
            )
        }
        val loaded = loader.load(seriesId, maxPages = 2)
        assertEquals(2, loaded.items.size)
        assertFalse(loaded.fullyLoaded)
        assertEquals(2, loader.peek(seriesId)?.items?.size)
        assertEquals(2, calls)
    }

    @Test
    fun `cancelling an observer does not cancel the background fetch`() = runTest {
        val seriesId = 506L
        val gate = CompletableDeferred<Unit>()
        val loader = NovelSeriesLoader(backgroundScope) { _, lastOrder ->
            if (lastOrder == null) {
                page(seriesId, novels = listOf(novel(1)), next = "next", total = 2, firstId = 1L)
            } else {
                gate.await()
                page(seriesId, novels = listOf(novel(2)), next = null, total = 2, firstId = 1L)
            }
        }

        assertEquals(1, loader.observe(seriesId).first().items.size)
        gate.complete(Unit)

        assertEquals(2, loader.load(seriesId).items.size)
        assertEquals(2, loader.peek(seriesId)?.items?.size)
    }

    @Test
    fun `concurrent callers share one in-flight session`() = runTest {
        val seriesId = 507L
        val fetches = AtomicInteger(0)
        val loader = NovelSeriesLoader(backgroundScope) { _, _ ->
            fetches.incrementAndGet()
            page(seriesId, novels = listOf(novel(1)), next = null, total = 1, firstId = 1L)
        }

        val a = async { loader.load(seriesId) }
        val b = async { loader.observe(seriesId).first() }
        a.await()
        b.await()

        assertEquals(1, fetches.get())
    }

    @Test
    fun `invalidate detaches in-flight session and prevents stale cache writeback`() = runTest {
        val seriesId = 508L
        val staleGate = CompletableDeferred<Unit>()
        val staleFinished = CompletableDeferred<Unit>()
        val pageOneCalls = AtomicInteger(0)
        val loader = NovelSeriesLoader(backgroundScope) { _, lastOrder ->
            if (lastOrder == null) {
                if (pageOneCalls.getAndIncrement() == 0) {
                    page(seriesId, novels = listOf(novel(1)), next = "next", total = 2, firstId = 1L)
                } else {
                    page(seriesId, novels = listOf(novel(10)), next = null, total = 1, firstId = 10L)
                }
            } else {
                staleGate.await()
                staleFinished.complete(Unit)
                page(seriesId, novels = listOf(novel(2)), next = null, total = 2, firstId = 1L)
            }
        }

        val staleLoad = async { loader.load(seriesId) }
        assertEquals(listOf(1L), loader.observe(seriesId).first().items.map { it.id })

        loader.invalidate(seriesId)

        val fresh = loader.load(seriesId)
        assertEquals(listOf(10L), fresh.items.map { it.id })
        assertEquals(listOf(10L), loader.peek(seriesId)?.items?.map { it.id })

        staleGate.complete(Unit)
        staleFinished.await()
        assertEquals(listOf(1L, 2L), staleLoad.await().items.map { it.id })
        assertEquals(listOf(10L), loader.peek(seriesId)?.items?.map { it.id })
    }

    @Test
    fun `forceRefresh starts a new session while an older fetch is in flight`() = runTest {
        val seriesId = 509L
        val staleGate = CompletableDeferred<Unit>()
        val pageOneCalls = AtomicInteger(0)
        val loader = NovelSeriesLoader(backgroundScope) { _, lastOrder ->
            if (lastOrder == null) {
                if (pageOneCalls.getAndIncrement() == 0) {
                    page(seriesId, novels = listOf(novel(1)), next = "next", total = 2, firstId = 1L)
                } else {
                    page(seriesId, novels = listOf(novel(20)), next = null, total = 1, firstId = 20L)
                }
            } else {
                staleGate.await()
                page(seriesId, novels = listOf(novel(2)), next = null, total = 2, firstId = 1L)
            }
        }

        val staleLoad = async { loader.load(seriesId) }
        assertEquals(listOf(1L), loader.observe(seriesId).first().items.map { it.id })

        val refreshed = loader.load(seriesId, forceRefresh = true)
        assertEquals(listOf(20L), refreshed.items.map { it.id })
        assertEquals(listOf(20L), loader.peek(seriesId)?.items?.map { it.id })

        staleGate.complete(Unit)
        assertEquals(listOf(1L, 2L), staleLoad.await().items.map { it.id })
        assertEquals(listOf(20L), loader.peek(seriesId)?.items?.map { it.id })
    }

    private fun novel(id: Long) = Novel(id = id, title = "n$id")

    private fun page(
        seriesId: Long,
        novels: List<Novel>,
        next: String?,
        total: Int,
        firstId: Long,
    ) = NovelSeriesResp(
        novel_series_detail = NovelSeriesDetail(id = seriesId, content_count = total),
        novel_series_first_novel = Novel(id = firstId, title = "first"),
        novels = novels,
        next_url = next,
    )
}
