package ceui.lisa.http

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CfEdgeDiscoveryTest {
    @Test
    fun `three image edges distribute traffic and any other edge can take over a stalled original`() {
        val ips = (1..5).map { "104.18.0.$it" }
        val record = CfDiscoveredEdges(null, 0, ips.first(), 1, ips.drop(1))
        assertEquals(ips.take(3), record.activeImageIps)
        assertEquals(ips, record.imageIps)
        val distributed = (1..200).map { "https://i.pximg.net/$it.jpg" }
            .map { CronetEdgeRouter.imageEdgeForUrl(it, record.activeImageIps) }
            .toSet()
        assertEquals(ips.take(3).toSet(), distributed)
        assertEquals(ips.drop(1), record.recoveryImageIps(ips.first()))
        assertEquals(ips.take(1) + ips.drop(2), record.recoveryImageIps(ips[1]))
        assertEquals(ips.take(2) + ips.drop(3), record.recoveryImageIps(ips[2]))
    }

    @Test
    fun `automatic discovery stops waiting when foreground traffic clears`() = runTest {
        assertTrue(CfEdgeDiscovery.awaitIdleWindow { currentTime < 400 })
        assertEquals(400L, currentTime)
    }

    @Test
    fun `continuous foreground traffic does not block automatic discovery indefinitely`() = runTest {
        assertFalse(CfEdgeDiscovery.awaitIdleWindow { true })
        assertEquals(10_000L, currentTime)
    }

    @Test
    fun `trace ranking prefers two successful handshakes and keeps backup candidates`() {
        val reliable = (1..5).map { n ->
            requireNotNull(CfEdgeDiscovery.traceMeasurement("104.18.0.$n", listOf(100L + n, 110L + n)))
        }
        val intermittent = requireNotNull(CfEdgeDiscovery.traceMeasurement("104.18.0.6", listOf(20L)))
        assertNull(CfEdgeDiscovery.traceMeasurement("104.18.0.7", emptyList()))
        assertEquals(reliable + intermittent, CfEdgeDiscovery.rankTraceCandidates(listOf(intermittent) + reliable.reversed()))
    }

    @Test
    fun `image sampling backfills failed candidates until five succeed`() = runTest {
        val candidates = (1..8).map { "104.18.0.$it" }
        val attempted = mutableListOf<String>()
        val results = CfEdgeDiscovery.collectImageSamples(candidates) { candidate ->
            attempted += candidate
            candidate.takeUnless { it.endsWith(".2") || it.endsWith(".4") }
        }
        assertEquals(candidates.take(7), attempted)
        assertEquals(listOf(1, 3, 5, 6, 7).map { "104.18.0.$it" }, results)
    }

    @Test
    fun `api can switch within latency budget but retains a more reliable baseline`() {
        val current = CfEdgeDiscovery.TraceMeasurement("104.18.0.1", 100, 0)
        val intermittent = CfEdgeDiscovery.TraceMeasurement("104.18.0.2", 20, 1)
        val nearby = CfEdgeDiscovery.TraceMeasurement("104.18.0.3", 140, 0)
        val slow = CfEdgeDiscovery.TraceMeasurement("104.18.0.4", 151, 0)
        assertEquals(nearby, CfEdgeDiscovery.selectApiEdge(listOf(current, nearby, intermittent), current.ip))
        assertEquals(current, CfEdgeDiscovery.selectApiEdge(listOf(current, slow, intermittent), current.ip))
    }

    @Test
    fun `whole image time wins over a faster first byte or faster body`() {
        val current = CfEdgeDiscovery.ImageMeasurement("104.18.0.1", 150, 32_000, 100_000, "h3", 600)
        val quick = current.copy(ip = "104.18.0.2", imageTtfbMs = 330, imageTotalMs = 500)
        val slow = current.copy(ip = "104.18.0.3", imageTtfbMs = 100, bytesPerSecond = 900_000, imageTotalMs = 650)
        assertEquals(quick, CfEdgeDiscovery.selectImageEdge(listOf(quick, slow), current))
        assertEquals(current, CfEdgeDiscovery.selectImageEdge(listOf(slow), current))
    }

    @Test
    fun `nearby but unequal totals can be decided by first byte and throughput`() {
        val current = CfEdgeDiscovery.ImageMeasurement("104.18.0.1", 150, 32_000, 100_000, "h3", 600)
        val quickStart = current.copy(ip = "104.18.0.2", imageTtfbMs = 110, imageTotalMs = 625)
        val fastBody = quickStart.copy(ip = "104.18.0.3", bytesPerSecond = 900_000, imageTotalMs = 630)
        val outside = fastBody.copy(imageTtfbMs = 90, imageTotalMs = 631)
        assertEquals(fastBody, CfEdgeDiscovery.selectImageEdge(listOf(quickStart, fastBody, outside), current))
    }

    @Test
    fun `route freshness expires after three hours and only requires images in cdn mode`() {
        val savedAt = 1_000L
        val expiresAt = savedAt + 3 * 60 * 60 * 1000L
        val record = CfDiscoveredEdges("104.18.0.1", savedAt, null, 0)
        assertFalse(record.needsRefresh(includeImages = false, nowMs = expiresAt - 1))
        assertTrue(record.needsRefresh(includeImages = false, nowMs = expiresAt))
        assertTrue(record.needsRefresh(includeImages = true, nowMs = expiresAt - 1))
        assertFalse(record.copy(imageIp = "104.18.0.2", imageAtMs = savedAt).needsRefresh(true, expiresAt - 1))
    }
}
