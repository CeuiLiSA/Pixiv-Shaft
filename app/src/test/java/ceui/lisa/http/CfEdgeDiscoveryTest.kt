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

    @Test
    fun `seed hosts exclude speed cloudflare dead hosts and duplicates`() {
        val seeds = CfEdgeDiscovery.SEED_HOSTS
        assertFalse("speed.cloudflare.com" in seeds)
        assertFalse("cloudflare.byoip.top" in seeds)
        assertFalse("www.canva.com" in seeds)
        assertEquals(seeds.distinct(), seeds)
        assertTrue(seeds.isNotEmpty())
    }

    @Test
    fun `discovered edges remove only the restricted slot and promote backup image edge`() {
        val initial = CfDiscoveredEdges(
            apiIp = "162.159.140.220",
            apiAtMs = 10_000L,
            imageIp = "162.159.0.1",
            imageAtMs = 20_000L,
            imageAlternates = listOf("104.18.14.19", "104.18.15.19"),
        )
        val afterApiEvict = initial.withoutApiIp("162.159.140.220")
        assertNull(afterApiEvict.apiIp)
        assertEquals(0L, afterApiEvict.apiAtMs)
        assertEquals("162.159.0.1", afterApiEvict.imageIp)

        val afterImageEvict = afterApiEvict.withoutImageIp("162.159.0.1")
        assertEquals("104.18.14.19", afterImageEvict.imageIp)
        assertEquals(20_000L, afterImageEvict.imageAtMs)
        assertEquals(listOf("104.18.15.19"), afterImageEvict.imageAlternates)

        val afterAltEvict = afterImageEvict.withoutImageIp("104.18.15.19")
        assertEquals("104.18.14.19", afterAltEvict.imageIp)
        assertTrue(afterAltEvict.imageAlternates.isEmpty())

        val afterLastEvict = afterAltEvict.withoutImageIp("104.18.14.19")
        assertNull(afterLastEvict.imageIp)
        assertEquals(0L, afterLastEvict.imageAtMs)
    }

    @Test
    fun `api edge admission rejects 403 and error 1034 while accepting 2xx and origin 4xx`() {
        assertTrue(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt("104.18.14.19", 200, "h3", 40, reachedOrigin = true),
            ),
        )
        assertFalse(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt(
                    "162.159.140.220",
                    403,
                    "h3",
                    20,
                    error = "CF Error 1034 (edge IP restricted)",
                    edgeIpRestricted = true,
                ),
            ),
        )
        assertFalse(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt("104.18.14.19", 403, "h3", 25, reachedOrigin = false),
            ),
        )
        assertFalse(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt("104.18.14.19", 403, "h3", 25, reachedOrigin = true),
            ),
        )
        assertTrue(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt("104.18.14.19", 429, "h3", 30, reachedOrigin = true),
            ),
        )
        assertFalse(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt("104.18.14.19", 404, "h3", 30, reachedOrigin = false),
            ),
        )
        assertFalse(
            CfEdgeDiscovery.isApiEdgeAdmitted(
                CronetEdgeRouter.ProbeAttempt("104.18.14.19", null, null, 100, error = "timeout"),
            ),
        )
    }

    @Test
    fun `verified api edge skips restricted fastest candidate and picks next admitted edge`() = runTest {
        val restricted = CfEdgeDiscovery.TraceMeasurement("162.159.140.220", 20, 0)
        val healthy = CfEdgeDiscovery.TraceMeasurement("104.18.14.19", 60, 0)
        val current = CfEdgeDiscovery.TraceMeasurement("104.18.42.239", 90, 0)
        val probed = mutableListOf<String>()

        val picked = CfEdgeDiscovery.selectVerifiedApiEdge(
            ranked = listOf(restricted, healthy, current),
            currentIp = current.ip,
        ) { ip ->
            probed += ip
            ip != restricted.ip
        }

        assertEquals(healthy, picked)
        assertEquals(listOf(restricted.ip, healthy.ip), probed)
    }

    @Test
    fun `verified api edge escapes a broken restricted current baseline even if healthy candidate is slower`() = runTest {
        val brokenCurrent = CfEdgeDiscovery.TraceMeasurement("162.159.140.220", 15, 0)
        val slowerHealthy = CfEdgeDiscovery.TraceMeasurement("104.18.14.19", 120, 0)
        val probed = mutableListOf<String>()

        val picked = CfEdgeDiscovery.selectVerifiedApiEdge(
            ranked = listOf(brokenCurrent, slowerHealthy),
            currentIp = brokenCurrent.ip,
        ) { ip ->
            probed += ip
            ip == slowerHealthy.ip
        }

        assertEquals(slowerHealthy, picked)
        assertEquals(listOf(brokenCurrent.ip, slowerHealthy.ip), probed)
    }

    @Test
    fun `verified api edge returns null when every candidate fails admission`() = runTest {
        val a = CfEdgeDiscovery.TraceMeasurement("162.159.140.220", 20, 0)
        val b = CfEdgeDiscovery.TraceMeasurement("172.66.0.218", 25, 0)
        assertNull(CfEdgeDiscovery.selectVerifiedApiEdge(listOf(a, b), a.ip) { false })
    }

    @Test
    fun `verified api edge reserves a check slot for healthy current baseline when many faster candidates fail`() =
        runTest {
            val badFast = (1..6).map { CfEdgeDiscovery.TraceMeasurement("162.159.140.$it", 20L + it, 0) }
            val healthyCurrent = CfEdgeDiscovery.TraceMeasurement("104.18.42.239", 100L, 0)
            val probed = mutableListOf<String>()

            val picked = CfEdgeDiscovery.selectVerifiedApiEdge(
                ranked = badFast + healthyCurrent,
                currentIp = healthyCurrent.ip,
            ) { ip ->
                probed += ip
                ip == healthyCurrent.ip
            }

            assertEquals(healthyCurrent, picked)
            assertEquals(5, probed.size)
            assertEquals(healthyCurrent.ip, probed.last())
        }
}
