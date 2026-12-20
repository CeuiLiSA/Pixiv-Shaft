package ceui.lisa.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CfEdgeDiscoveryTest {
    @Test
    fun `trace selector prefers two successful handshakes and caps image candidates at five`() {
        val reliable = (1..5).map { n ->
            requireNotNull(CfEdgeDiscovery.traceMeasurement("104.18.0.$n", listOf(100L + n, 110L + n)))
        }
        val intermittent = requireNotNull(CfEdgeDiscovery.traceMeasurement("104.18.0.6", listOf(20L)))
        assertNull(CfEdgeDiscovery.traceMeasurement("104.18.0.7", emptyList()))
        assertEquals(reliable, CfEdgeDiscovery.selectForImageProbe(listOf(intermittent) + reliable.reversed()))
    }
}
