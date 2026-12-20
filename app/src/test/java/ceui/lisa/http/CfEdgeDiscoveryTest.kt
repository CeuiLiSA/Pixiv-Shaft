package ceui.lisa.http

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CfEdgeDiscoveryTest {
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
        val candidates = (1..8).map { CfEdgeDiscovery.TraceMeasurement("104.18.0.$it", it.toLong(), 0) }
        val attempted = mutableListOf<String>()
        val results = CfEdgeDiscovery.collectImageSamples(candidates) { candidate ->
            attempted += candidate.ip
            candidate.ip.takeUnless { it.endsWith(".2") || it.endsWith(".4") }
        }
        assertEquals(candidates.take(7).map { it.ip }, attempted)
        assertEquals(listOf(1, 3, 5, 6, 7).map { "104.18.0.$it" }, results)
    }
}
