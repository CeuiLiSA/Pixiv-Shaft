package ceui.pixiv.ui.common

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorPagingTest {

    @Test
    fun `canLoadNextPage enforces next page, inflight, and error-retry semantics`() {
        assertTrue(canLoadNextPage(hasNextPage = true))
        assertFalse(canLoadNextPage(hasNextPage = false))
        assertFalse(canLoadNextPage(hasNextPage = true, loading = true))
        assertFalse(canLoadNextPage(hasNextPage = true, loadingMore = true))
        assertFalse(canLoadNextPage(hasNextPage = true, hasError = true, retry = false))
        assertTrue(canLoadNextPage(hasNextPage = true, hasError = true, retry = true))
        assertFalse(canLoadNextPage(hasNextPage = false, hasError = true, retry = true))
        assertFalse(canLoadNextPage(hasNextPage = true, loading = true, hasError = true, retry = true))
    }

    @Test
    fun `fetchCursorBatch returns first satisfying page directly without extra fetches`() = runBlocking {
        val firstItems = listOf("a", "b")
        var calls = 0
        val batch = fetchCursorBatch(cursor = null, minItems = 1, maxPages = 4) { cursor ->
            calls++
            assertNull(cursor)
            CursorPage(firstItems, "c2")
        }
        assertEquals(1, calls)
        assertSame(firstItems, batch.items)
        assertEquals("c2", batch.nextCursor)
    }

    @Test
    fun `fetchCursorBatch skips empty pages and accumulates across pages until minItems`() = runBlocking {
        val seenCursors = mutableListOf<String?>()
        val pages = mapOf(
            null to CursorPage(emptyList<Int>(), "p2"),
            "p2" to CursorPage(listOf(1), "p3"),
            "p3" to CursorPage(listOf(2, 3), "p4"),
        )
        val batch = fetchCursorBatch(cursor = null, minItems = 3, maxPages = 5) { cursor ->
            seenCursors += cursor
            pages.getValue(cursor)
        }
        assertEquals(listOf(null, "p2", "p3"), seenCursors)
        assertEquals(listOf(1, 2, 3), batch.items)
        assertEquals("p4", batch.nextCursor)
    }

    @Test
    fun `fetchCursorBatch stops on maxPages or null cursor`() = runBlocking {
        var calls = 0
        val capped = fetchCursorBatch(cursor = "c1", minItems = 1, maxPages = 3) { cursor ->
            calls++
            CursorPage(emptyList<String>(), "next-$calls")
        }
        assertEquals(3, calls)
        assertTrue(capped.items.isEmpty())
        assertEquals("next-3", capped.nextCursor)

        var exhaustedCalls = 0
        val exhausted = fetchCursorBatch(cursor = "c1", minItems = 5, maxPages = 5) {
            exhaustedCalls++
            CursorPage(listOf("only"), null)
        }
        assertEquals(1, exhaustedCalls)
        assertEquals(listOf("only"), exhausted.items)
        assertNull(exhausted.nextCursor)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `fetchCursorBatch rejects non-positive minItems`() {
        runBlocking {
            fetchCursorBatch(cursor = null, minItems = 0, maxPages = 1) { CursorPage(emptyList<Int>(), null) }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `fetchCursorBatch rejects non-positive maxPages`() {
        runBlocking {
            fetchCursorBatch(cursor = null, minItems = 1, maxPages = 0) { CursorPage(emptyList<Int>(), null) }
        }
    }
}
