package ceui.lisa.http

import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DohEndpointQueryEngineTest {

    private val cfEndpoint = DohService.CLOUDFLARE_DOH_POINT
    private val dnssbEndpoint = DohService.DNSSB_DOH_POINT

    @Test
    fun `cloudflare endpoint with non-CF connected IPv4 is rejected`() {
        assertFalse(
            DohEndpointQueryEngine.isAccepted(
                cfEndpoint,
                DohQueryResult(listOf("104.16.0.1"), "http/1.1", "8.8.8.8"),
            )
        )
        assertFalse(
            DohEndpointQueryEngine.isAccepted(
                cfEndpoint,
                DohQueryResult(listOf("104.16.0.1"), "http/1.1", null),
            )
        )
        assertTrue(
            DohEndpointQueryEngine.isAccepted(
                cfEndpoint,
                DohQueryResult(listOf("104.16.0.1"), "http/1.1", "104.16.248.249"),
            )
        )
    }

    @Test
    fun `only cloudflare-dns domain is subject to CF IPv4 range validation`() {
        assertTrue(
            DohEndpointQueryEngine.isAccepted(
                dnssbEndpoint,
                DohQueryResult(listOf("1.2.3.4"), "http/1.1", "185.222.222.222"),
            )
        )
        assertTrue(
            DohEndpointQueryEngine.isAccepted(
                "https://1.1.1.1/dns-query",
                DohQueryResult(listOf("1.2.3.4"), "http/1.1", "1.1.1.1"),
            )
        )
        assertTrue(
            DohEndpointQueryEngine.isAccepted(
                "https://dns.example.com/dns-query",
                DohQueryResult(listOf("1.2.3.4"), "http/1.1", "93.184.216.34"),
            )
        )
    }

    @Test
    fun `concurrent mode ignores fastest rejected cloudflare response and uses other endpoint`() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val outcome = DohEndpointQueryEngine.queryWith(
                hostname = "i.pximg.net",
                endpoints = listOf(cfEndpoint, dnssbEndpoint),
                concurrent = true,
                queryEndpoint = { endpoint ->
                    if (endpoint == cfEndpoint) {
                        DohQueryResult(listOf("104.16.0.1"), "http/1.1", "8.8.8.8")
                    } else {
                        Thread.sleep(100)
                        DohQueryResult(listOf("1.2.3.4"), "http/1.1", "185.222.222.222")
                    }
                },
                executor = executor,
            )
            assertEquals(dnssbEndpoint, outcome.endpointUrl)
            assertEquals(listOf("1.2.3.4"), outcome.result?.ips)
            assertFalse(outcome.shouldDowngrade())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent mode returns fastest accepted cloudflare response`() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val outcome = DohEndpointQueryEngine.queryWith(
                hostname = "i.pximg.net",
                endpoints = listOf(cfEndpoint, dnssbEndpoint),
                concurrent = true,
                queryEndpoint = { endpoint ->
                    if (endpoint == cfEndpoint) {
                        DohQueryResult(listOf("104.16.0.1"), "http/1.1", "104.16.248.249")
                    } else {
                        Thread.sleep(100)
                        DohQueryResult(listOf("1.2.3.4"), "http/1.1", "185.222.222.222")
                    }
                },
                executor = executor,
            )
            assertEquals(cfEndpoint, outcome.endpointUrl)
            assertEquals(listOf("104.16.0.1"), outcome.result?.ips)
            assertFalse(outcome.shouldDowngrade())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `serial mode skips rejected cloudflare result and uses next endpoint`() {
        val attempted = mutableListOf<String>()
        val outcome = DohEndpointQueryEngine.queryWith(
            hostname = "i.pximg.net",
            endpoints = listOf(cfEndpoint, dnssbEndpoint),
            concurrent = false,
            queryEndpoint = { endpoint ->
                attempted.add(endpoint)
                if (endpoint == cfEndpoint) {
                    DohQueryResult(listOf("104.16.0.1"), "http/1.1", "8.8.8.8")
                } else {
                    DohQueryResult(listOf("1.2.3.4"), "http/1.1", "185.222.222.222")
                }
            },
        )
        assertEquals(listOf(cfEndpoint, dnssbEndpoint), attempted)
        assertEquals(dnssbEndpoint, outcome.endpointUrl)
        assertFalse(outcome.shouldDowngrade())
    }

    @Test
    fun `rejected cloudflare plus timeout triggers global downgrade`() {
        val outcome = DohEndpointQueryEngine.queryWith(
            hostname = "i.pximg.net",
            endpoints = listOf(cfEndpoint, dnssbEndpoint),
            concurrent = true,
            queryEndpoint = { endpoint ->
                if (endpoint == cfEndpoint) {
                    DohQueryResult(listOf("104.16.0.1"), "http/1.1", "8.8.8.8")
                } else {
                    throw SocketTimeoutException("timeout")
                }
            },
        )
        assertNull(outcome.result)
        assertTrue(outcome.shouldDowngrade())
    }

    @Test
    fun `all cloudflare IP rejections trigger global downgrade`() {
        val outcome = DohEndpointQueryEngine.queryWith(
            hostname = "i.pximg.net",
            endpoints = listOf(cfEndpoint),
            concurrent = true,
            queryEndpoint = { throw CloudflareDohIpRejectedException("no CF IPv4") },
        )
        assertNull(outcome.result)
        assertTrue(outcome.shouldDowngrade())
    }

    @Test
    fun `all timeouts trigger global downgrade`() {
        val outcome = DohEndpointQueryEngine.queryWith(
            hostname = "i.pximg.net",
            endpoints = listOf(cfEndpoint, dnssbEndpoint),
            concurrent = false,
            queryEndpoint = { throw DohAllTimedOutException() },
        )
        assertNull(outcome.result)
        assertTrue(outcome.shouldDowngrade())
    }

    @Test
    fun `non-timeout endpoint errors do not trigger global downgrade`() {
        val outcome = DohEndpointQueryEngine.queryWith(
            hostname = "i.pximg.net",
            endpoints = listOf(dnssbEndpoint, cfEndpoint),
            concurrent = true,
            queryEndpoint = { throw IllegalStateException("HTTP 502") },
        )
        assertNull(outcome.result)
        assertFalse(outcome.shouldDowngrade())
    }
}
