package ceui.lisa.http

import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DohCloudflareConnectionTest {

    private fun ipv4(ip: String): InetAddress = InetAddress.getByName(ip)

    private fun ipv6(ip: String): InetAddress = InetAddress.getByName(ip)

    @Test
    fun `preferred CF IPv4 is used directly without system DNS`() {
        val result = DohCloudflareConnection.resolveIpv4s(
            hostname = DohCloudflareConnection.CLOUDFLARE_DOH_HOST,
            preferredIpv4 = "104.16.248.249",
            systemLookup = { error("system DNS must not be called") },
        )
        assertEquals(1, result.size)
        assertEquals("104.16.248.249", result[0].hostAddress)
        assertEquals(DohCloudflareConnection.CLOUDFLARE_DOH_HOST, result[0].hostName)
        assertTrue(result[0] is Inet4Address)
    }

    @Test
    fun `non-CF preferred IPv4 is ignored and system DNS result is filtered to CF IPv4 only`() {
        val lookedUp = mutableListOf<String>()
        val result = DohCloudflareConnection.resolveIpv4s(
            hostname = DohCloudflareConnection.CLOUDFLARE_DOH_HOST,
            preferredIpv4 = "8.8.8.8",
            systemLookup = { host ->
                lookedUp.add(host)
                listOf(
                    ipv6("2606:4700::1111"),
                    ipv4("8.8.8.8"),
                    ipv4("104.16.248.249"),
                    ipv4("104.16.249.249"),
                    ipv4("104.16.248.249"),
                    ipv4("185.222.222.222"),
                )
            },
        )
        assertEquals(listOf(DohCloudflareConnection.CLOUDFLARE_DOH_HOST), lookedUp)
        assertEquals(listOf("104.16.248.249", "104.16.249.249"), result.map { it.hostAddress })
        assertTrue(result.all { it is Inet4Address })
    }

    @Test
    fun `system DNS without CF IPv4 falls back to built-in Cloudflare IPv4`() {
        val result = DohCloudflareConnection.resolveIpv4s(
            hostname = DohCloudflareConnection.CLOUDFLARE_DOH_HOST,
            preferredIpv4 = null,
            systemLookup = { listOf(ipv4("8.8.8.8"), ipv6("2606:4700::1111")) },
        )
        assertEquals(CronetEdgeRouter.DEFAULT_EDGE_IPS, result.map { it.hostAddress })
        assertTrue(result.all { it is Inet4Address })
        assertTrue(result.all { CloudflareIpv4Ranges.isCloudflareIpv4(it.hostAddress) })
        assertTrue(result.all { it.hostName == DohCloudflareConnection.CLOUDFLARE_DOH_HOST })
    }

    @Test
    fun `system DNS failure falls back to built-in Cloudflare IPv4`() {
        val result = DohCloudflareConnection.resolveIpv4s(
            hostname = DohCloudflareConnection.CLOUDFLARE_DOH_HOST,
            preferredIpv4 = null,
            systemLookup = { throw UnknownHostException("system DNS unavailable") },
        )
        assertEquals(CronetEdgeRouter.DEFAULT_EDGE_IPS, result.map { it.hostAddress })
        assertTrue(result.all { it is Inet4Address })
    }
}
