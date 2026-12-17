package ceui.lisa.http

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpDnsTest {

    @Test
    fun `concurrent lookups for same host share single in-flight DoH request`() {
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val expected = listOf(InetAddress.getByAddress("i.pximg.net", byteArrayOf(210.toByte(), 140.toByte(), 139.toByte(), 134.toByte())))

        val dns = HttpDns(
            { host ->
                calls.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw UnknownHostException("timeout for $host")
            },
            { 1_000_000L },
            false,
        )

        val pool = Executors.newFixedThreadPool(6)
        try {
            val futures = (1..6).map {
                pool.submit(Callable { dns.resolveForCurrentCache("i.pximg.net") })
            }
            entered.await(5, TimeUnit.SECONDS)
            release.countDown()
            for (f in futures) {
                assertNull(f.get(5, TimeUnit.SECONDS))
            }
            assertEquals(1, calls.get())
            assertEquals(1, expected.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `failed DoH lookup is negatively cached for 5 minutes then retried`() {
        var nowNs = 10_000_000_000L
        val calls = AtomicInteger(0)
        var shouldSucceed = false
        val expected = listOf(InetAddress.getByAddress("i.pximg.net", byteArrayOf(210.toByte(), 140.toByte(), 139.toByte(), 134.toByte())))

        val dns = HttpDns(
            { host ->
                calls.incrementAndGet()
                if (!shouldSucceed) {
                    throw UnknownHostException("timeout for $host")
                }
                expected
            },
            { nowNs },
            false,
        )

        // 首次失败
        assertNull(dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(1, calls.get())

        // 5 分钟内重复图片请求直接命中负缓存，不再触发 DoH
        nowNs += TimeUnit.MINUTES.toNanos(4)
        repeat(10) {
            assertNull(dns.resolveForCurrentCache("i.pximg.net"))
        }
        assertEquals(1, calls.get())

        // 超过 5 分钟冷却后重试并成功缓存
        nowNs += TimeUnit.MINUTES.toNanos(2)
        shouldSucceed = true
        assertEquals(expected, dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(2, calls.get())

        // 后续命中正缓存
        assertEquals(expected, dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(2, calls.get())
    }

    @Test
    fun `cache reset clears negative cache immediately`() {
        val nowNs = 10_000_000_000L
        val calls = AtomicInteger(0)
        val dns = HttpDns(
            { host ->
                calls.incrementAndGet()
                throw UnknownHostException("timeout for $host")
            },
            { nowNs },
            false,
        )

        assertNull(dns.resolveForCurrentCache("i.pximg.net"))
        assertNull(dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(1, calls.get())

        dns.resetCacheForTest()
        assertNull(dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(2, calls.get())
    }

    @Test
    fun `all endpoints timed out triggers global downgrade across all hostnames`() {
        val calls = AtomicInteger(0)
        val dns = HttpDns(
            { host ->
                calls.incrementAndGet()
                throw HttpDns.AllEndpointsTimedOutException(host)
            },
            { 10_000_000_000L },
            false,
        )

        // i.pximg.net 全顺序超时 -> 触发全域降级
        assertNull(dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(1, calls.get())

        // 其它域名（如 app-api.pixiv.net）也直接走全域降级，不再发起 DoH 请求
        assertNull(dns.resolveForCurrentCache("app-api.pixiv.net"))
        assertNull(dns.resolveForCurrentCache("oauth.secure.pixiv.net"))
        assertEquals(1, calls.get())
    }
}
