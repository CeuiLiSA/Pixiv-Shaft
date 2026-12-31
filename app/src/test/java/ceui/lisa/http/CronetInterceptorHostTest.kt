package ceui.lisa.http

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import org.chromium.net.NetworkException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CronetInterceptorHostTest {

    @Test
    fun `direct connect is restricted to explicit Pixiv services`() {
        assertTrue(CronetInterceptor.shouldInterceptHost("app-api.pixiv.net"))
        assertTrue(CronetInterceptor.shouldInterceptHost("OAUTH.SECURE.PIXIV.NET"))
        assertTrue(CronetInterceptor.shouldInterceptHost("www.pixiv.net"))
        assertTrue(CronetInterceptor.shouldInterceptHost("accounts.pixiv.net"))
        assertTrue(CronetInterceptor.shouldInterceptHost("comic.pixiv.net"))
        assertTrue(CronetInterceptor.shouldInterceptHost("api.fanbox.cc"))
        assertTrue(CronetInterceptor.shouldInterceptHost("www.pixivision.net"))
        assertTrue(CronetInterceptor.shouldInterceptHost("embed.pixiv.net"))
    }

    @Test
    fun `pixshaft proxies and lookalike domains stay on OkHttp`() {
        assertFalse(CronetInterceptor.shouldInterceptHost("pixshaft.com"))
        assertFalse(CronetInterceptor.shouldInterceptHost("proxy.example.com"))
        assertFalse(CronetInterceptor.shouldInterceptHost("app-api.pixiv.net.example.com"))
        assertFalse(CronetInterceptor.shouldInterceptHost(null))
    }

    @Test
    fun `direct connect keeps its established total deadline`() {
        assertEquals(30_000L, CronetInterceptor.requestTimeoutMillis())
    }

    @Test
    fun `host resolver rules stay in sync with every allowlisted host`() {
        val edgeIp = CronetInterceptor.CF_IP_SECONDARY
        val rules = CronetInterceptor.buildHostResolverRules(edgeIp)
        val entries = rules.split(",").map { it.trim() }.toSet()

        assertEquals(CronetEdgeRouter.DIRECT_CONNECT_HOSTS.size, entries.size)
        for (host in CronetEdgeRouter.DIRECT_CONNECT_HOSTS) {
            assertTrue("Missing MAP rule for $host in: $rules", entries.contains("MAP $host $edgeIp"))
        }

        val experimental = CronetEdgeRouter.buildExperimentalOptions(edgeIp)
        assertTrue(experimental.contains("HostResolverRules"))
        assertTrue(experimental.contains("MAP comic.pixiv.net $edgeIp"))
        assertTrue(experimental.contains("MAP api.fanbox.cc $edgeIp"))
        assertTrue(experimental.contains("MAP accounts.pixiv.net $edgeIp"))
        assertTrue(experimental.contains("\"retry_without_alt_svc_on_quic_errors\":false"))
        assertTrue(experimental.contains("\"initial_delay_for_broken_alternative_service_seconds\":1"))
        assertTrue(experimental.contains("\"store_server_configs_in_properties\":true"))
    }

    @Test
    fun `quic protocol matching covers h3 and quic variants`() {
        assertTrue(CronetEdgeRouter.isQuicProtocol("h3"))
        assertTrue(CronetEdgeRouter.isQuicProtocol("h3-29"))
        assertTrue(CronetEdgeRouter.isQuicProtocol("H3-Q050"))
        assertTrue(CronetEdgeRouter.isQuicProtocol("quic"))
        assertTrue(CronetEdgeRouter.isQuicProtocol("quic/1+spdy/3"))

        assertFalse(CronetEdgeRouter.isQuicProtocol("h2"))
        assertFalse(CronetEdgeRouter.isQuicProtocol("http/1.1"))
        assertFalse(CronetEdgeRouter.isQuicProtocol(""))
        assertFalse(CronetEdgeRouter.isQuicProtocol(null))
    }

    @Test
    fun `failover trigger ignores offline network change and non-transport IO errors`() {
        assertTrue(CronetEdgeRouter.isFailoverTrigger(SocketTimeoutException("timed out")))
        assertTrue(
            CronetEdgeRouter.isFailoverTrigger(
                IOException("wrapped", fakeNetworkException(NetworkException.ERROR_QUIC_PROTOCOL_FAILED)),
            ),
        )
        assertTrue(
            CronetEdgeRouter.isFailoverTrigger(
                IOException("wrapped", fakeNetworkException(NetworkException.ERROR_CONNECTION_RESET)),
            ),
        )

        assertFalse(
            CronetEdgeRouter.isFailoverTrigger(
                IOException("wrapped", fakeNetworkException(NetworkException.ERROR_INTERNET_DISCONNECTED)),
            ),
        )
        assertFalse(
            CronetEdgeRouter.isFailoverTrigger(
                IOException("wrapped", fakeNetworkException(NetworkException.ERROR_NETWORK_CHANGED)),
            ),
        )
        assertFalse(CronetEdgeRouter.isFailoverTrigger(InterruptedIOException("interrupted")))
        assertFalse(CronetEdgeRouter.isFailoverTrigger(IOException("Response exceeds 10MB")))
    }

    private fun fakeNetworkException(code: Int): NetworkException =
        object : NetworkException("net error $code", null) {
            override fun getErrorCode(): Int = code
            override fun getCronetInternalErrorCode(): Int = -1
            override fun immediatelyRetryable(): Boolean = false
        }
}
