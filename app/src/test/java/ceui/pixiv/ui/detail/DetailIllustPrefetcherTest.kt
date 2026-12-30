package ceui.pixiv.ui.detail

import androidx.viewpager.widget.ViewPager
import ceui.pixiv.api.model.Illust
import com.bumptech.glide.load.HttpException as GlideHttpException
import com.bumptech.glide.load.engine.GlideException
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DetailIllustPrefetcherTest {

    private fun illust(id: Long): Illust = Illust(
        id = id,
        title = "Illust $id",
        visible = true,
    )

    @Test
    fun `cooldown starts inactive even when monotonic clock is positive`() {
        var now = 5_000_000L
        val cooldown = DetailPrefetchCooldown(clockMs = { now })
        assertFalse(cooldown.isCoolingDown())
        assertEquals(0L, cooldown.remainingMs())

        assertEquals(60_000L, cooldown.recordRateLimit())
        assertTrue(cooldown.isCoolingDown())
        assertEquals(60_000L, cooldown.remainingMs())

        now += 60_000L
        assertFalse(cooldown.isCoolingDown())
        assertEquals(0L, cooldown.remainingMs())
    }

    @Test
    fun `current artwork 429 trips cooldown and skips all neighbor prefetches`() = runTest {
        val items = (1L..5L).map(::illust)
        val fetched = mutableListOf<String>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 3, backwardCount = 1, concurrency = 1, loadOriginal = true) },
            currentImageWaiter = { _, _ -> throw IOException("HTTP 429 Too Many Requests") },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ -> fetched += url },
            settleDelayMs = 450L,
            minRequestIntervalMs = 350L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(1)
        advanceUntilIdle()

        assertTrue(cooldown.isCoolingDown())
        assertTrue("neighbors must not launch after current image hit 429", fetched.isEmpty())
    }

    @Test
    fun `buildPrefetchOrder prioritizes closer artworks and forward before backward`() {
        assertEquals(
            listOf(6, 4, 7, 3, 8, 2, 9, 10),
            DetailIllustPrefetcher.buildPrefetchOrder(
                currentPosition = 5,
                listSize = 20,
                forwardCount = 5,
                backwardCount = 3,
            ),
        )
        assertEquals(
            listOf(1, 2),
            DetailIllustPrefetcher.buildPrefetchOrder(
                currentPosition = 0,
                listSize = 5,
                forwardCount = 2,
                backwardCount = 3,
            ),
        )
        assertEquals(
            emptyList<Int>(),
            DetailIllustPrefetcher.buildPrefetchOrder(
                currentPosition = 2,
                listSize = 5,
                forwardCount = 0,
                backwardCount = 0,
            ),
        )
    }

    @Test
    fun `rapid swiping within settle debounce fires zero network fetches`() = runTest {
        val items = (1L..10L).map(::illust)
        val fetched = mutableListOf<String>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 3, backwardCount = 1, concurrency = 2, loadOriginal = true) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ -> fetched += url },
            settleDelayMs = 450L,
            minRequestIntervalMs = 350L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(0)
        advanceTimeBy(200)
        prefetcher.onPageSelected(1)
        advanceTimeBy(200)
        prefetcher.onPageSelected(2)
        advanceTimeBy(200)
        prefetcher.onHostStopped()
        advanceUntilIdle()

        assertTrue("rapid swiping must not launch prefetches", fetched.isEmpty())
    }

    @Test
    fun `dragging cancels pending prefetch and idle resumes for new position`() = runTest {
        val items = (1L..6L).map(::illust)
        val fetched = mutableListOf<String>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 2, backwardCount = 0, concurrency = 1, loadOriginal = false) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ -> fetched += url },
            settleDelayMs = 400L,
            minRequestIntervalMs = 0L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(0)
        advanceTimeBy(200)
        prefetcher.onScrollStateChanged(ViewPager.SCROLL_STATE_DRAGGING, 0)
        advanceTimeBy(1_000)
        assertTrue(fetched.isEmpty())

        prefetcher.onScrollStateChanged(ViewPager.SCROLL_STATE_IDLE, 2)
        advanceUntilIdle()
        assertEquals(listOf("url://4", "url://5"), fetched)
    }

    @Test
    fun `waits for current artwork before starting neighbor prefetches`() = runTest {
        val items = (1L..5L).map(::illust)
        val currentGate = CompletableDeferred<Unit>()
        val fetched = mutableListOf<String>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 2, backwardCount = 1, concurrency = 1, loadOriginal = true) },
            currentImageWaiter = { _, _ -> currentGate.await() },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ -> fetched += url },
            settleDelayMs = 450L,
            minRequestIntervalMs = 0L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(1)
        advanceTimeBy(1_000)
        assertTrue("neighbors must wait while current artwork loads", fetched.isEmpty())

        currentGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("url://3", "url://1", "url://4"), fetched)
    }

    @Test
    fun `enforces concurrency cap and minimum pacing interval between new network launches`() = runTest {
        val items = (1L..8L).map(::illust)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val startTimes = mutableListOf<Long>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 5, backwardCount = 0, concurrency = 2, loadOriginal = true) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { _, _ ->
                startTimes += currentTime
                val nowActive = active.incrementAndGet()
                maxActive.updateAndGet { prev -> maxOf(prev, nowActive) }
                try {
                    delay(1_000L)
                } finally {
                    active.decrementAndGet()
                }
            },
            settleDelayMs = 450L,
            minRequestIntervalMs = 350L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(0)
        advanceUntilIdle()

        assertEquals(5, startTimes.size)
        assertEquals(2, maxActive.get())
        assertEquals(450L, startTimes[0])
        assertEquals(800L, startTimes[1])
        for (i in 1 until startTimes.size) {
            assertTrue(
                "launch gap must be >= 350ms, was ${startTimes[i] - startTimes[i - 1]}ms",
                startTimes[i] - startTimes[i - 1] >= 350L,
            )
        }
    }

    @Test
    fun `http 429 aborts remaining prefetches and activates exponential cooldown until recovery`() = runTest {
        val items = (1L..8L).map(::illust)
        val attempted = mutableListOf<String>()
        var failWith429 = true
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 4, backwardCount = 0, concurrency = 1, loadOriginal = true) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ ->
                attempted += url
                if (failWith429) {
                    throw IOException("HTTP 429 Too Many Requests")
                }
            },
            settleDelayMs = 450L,
            minRequestIntervalMs = 350L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(0)
        advanceUntilIdle()
        assertEquals(listOf("url://2"), attempted)
        assertTrue(cooldown.isCoolingDown())
        assertEquals(60_000L, cooldown.remainingMs())

        // Still inside 60s cooldown: moving to another page must not send any prefetch requests.
        advanceTimeBy(30_000L)
        prefetcher.onPageSelected(1)
        advanceUntilIdle()
        assertEquals(listOf("url://2"), attempted)

        // After 60s cooldown expires, hitting 429 again escalates backoff to 120s.
        advanceTimeBy(30_001L)
        assertFalse(cooldown.isCoolingDown())
        prefetcher.onPageSelected(2)
        advanceUntilIdle()
        assertEquals(listOf("url://2", "url://4"), attempted)
        assertEquals(120_000L, cooldown.remainingMs())

        // After 120s cooldown expires and network succeeds, strikes reset cleanly.
        failWith429 = false
        advanceTimeBy(120_001L)
        prefetcher.onPageSelected(3)
        advanceUntilIdle()
        assertEquals(listOf("url://2", "url://4", "url://5", "url://6", "url://7", "url://8"), attempted)
        assertFalse(cooldown.isCoolingDown())
        assertEquals(60_000L, cooldown.recordRateLimit())
    }

    @Test
    fun `detects 429 across OkHttp IOException and GlideException rootCauses`() {
        assertTrue(isHttpRateLimited(IOException("HTTP 429 Too Many Requests")))
        assertTrue(isHttpRateLimited(IOException("HTTP 429 for image range 0-100")))
        assertTrue(
            isHttpRateLimited(
                ExecutionException(
                    GlideException("load failed", listOf(GlideHttpException("Too Many Requests", 429))),
                ),
            ),
        )
        assertFalse(isHttpRateLimited(IOException("HTTP 404 Not Found")))
        assertFalse(isHttpRateLimited(GlideException("load failed", listOf(GlideHttpException("Not Found", 404)))))
    }

    @Test
    fun `list update schedules newly appended artworks and host stop cancels active worker`() = runTest {
        val items = mutableListOf(illust(1L), illust(2L))
        val inFlight = CompletableDeferred<Unit>()
        var cancelled = false
        val fetched = mutableListOf<String>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items.toList() },
            configProvider = { DetailPrefetchConfig(forwardCount = 2, backwardCount = 0, concurrency = 1, loadOriginal = true) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ ->
                fetched += url
                if (url == "url://3") {
                    inFlight.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                }
            },
            settleDelayMs = 100L,
            minRequestIntervalMs = 0L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(1)
        advanceUntilIdle()
        assertTrue(fetched.isEmpty())

        items.add(illust(3L))
        prefetcher.onListUpdated(1)
        advanceTimeBy(100L)
        runCurrent()
        assertTrue(inFlight.isCompleted)

        prefetcher.onHostStopped()
        runCurrent()
        assertTrue(cancelled)
    }

    @Test
    fun `concurrent 429 hits in same cooldown window do not escalate backoff multiple times`() {
        var now = 10_000L
        val cooldown = DetailPrefetchCooldown(clockMs = { now })

        assertEquals(60_000L, cooldown.recordRateLimit())
        now += 10L
        assertEquals(59_990L, cooldown.recordRateLimit())
        now += 10L
        assertEquals(59_980L, cooldown.recordRateLimit())
        assertEquals(59_980L, cooldown.remainingMs())

        // Escalates only after the active 60s window expires and a fresh 429 occurs.
        now += 59_980L
        assertFalse(cooldown.isCoolingDown())
        assertEquals(120_000L, cooldown.recordRateLimit())
    }

    @Test
    fun `host restart clears stale non-idle scroll state and resumes prefetch`() = runTest {
        val items = (1L..5L).map(::illust)
        val fetched = mutableListOf<String>()
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items },
            configProvider = { DetailPrefetchConfig(forwardCount = 2, backwardCount = 0, concurrency = 1, loadOriginal = true) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ -> fetched += url },
            settleDelayMs = 100L,
            minRequestIntervalMs = 0L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(0)
        prefetcher.onScrollStateChanged(ViewPager.SCROLL_STATE_DRAGGING, 0)
        prefetcher.onHostStopped()
        advanceTimeBy(500L)
        assertTrue(fetched.isEmpty())

        prefetcher.onHostStarted(0)
        advanceUntilIdle()
        assertEquals(listOf("url://2", "url://3"), fetched)
    }

    @Test
    fun `list append outside prefetch window does not interrupt active download`() = runTest {
        val items = mutableListOf(illust(1L), illust(2L), illust(3L), illust(4L))
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var cancelledCount = 0
        var fetchCalls = 0
        val cooldown = DetailPrefetchCooldown(clockMs = { currentTime })
        val prefetcher = DetailIllustPrefetcher(
            scope = this,
            cooldown = cooldown,
            itemsProvider = { items.toList() },
            configProvider = { DetailPrefetchConfig(forwardCount = 2, backwardCount = 0, concurrency = 1, loadOriginal = true) },
            currentImageWaiter = { _, _ -> },
            targetResolver = { item, orig -> PrefetchTarget.Fetch("url://${item.id}", orig) },
            networkFetcher = { url, _ ->
                fetchCalls++
                if (url == "url://2") {
                    started.complete(Unit)
                    try {
                        finish.await()
                    } catch (ce: CancellationException) {
                        cancelledCount++
                        throw ce
                    }
                }
            },
            settleDelayMs = 100L,
            minRequestIntervalMs = 0L,
            clockMs = { currentTime },
        )

        prefetcher.onHostStarted(0)
        advanceTimeBy(100L)
        runCurrent()
        assertTrue(started.isCompleted)

        // Appending items beyond index 2 (forwardCount = 2) leaves window [2, 3] unchanged.
        items.add(illust(5L))
        items.add(illust(6L))
        prefetcher.onListUpdated(0)
        runCurrent()
        assertEquals(0, cancelledCount)

        finish.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, fetchCalls)
    }
}
