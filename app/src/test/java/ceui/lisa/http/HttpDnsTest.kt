package ceui.lisa.http

import android.app.Application
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HttpDnsTest {

    @Test
    fun `Cloudflare images use edge addresses without querying or consuming image DNS`() {
        val hostname = "i.pximg.net"
        val calls = AtomicInteger()
        val origin = listOf(InetAddress.getByName("210.140.139.134"))
        val dns = HttpDns(
            {
                calls.incrementAndGet()
                origin
            },
            { 1_000_000L },
            false,
        )
        val previousSettings = Shaft.sSettings
        val previousMode = ImageHostManager.getMode()
        Shaft.sSettings = Settings().apply {
            setDirectConnect(true)
            setUseSecureDns(true)
        }
        try {
            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
            assertEquals(origin, dns.lookup(hostname))

            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
            val edge = CfPreferredDns.cloudflareImageEdgeDns().lookup(hostname)
            assertTrue(edge.isNotEmpty())
            assertEquals(edge, dns.lookup(hostname))
            assertEquals(edge, dns.lookup("I.PXIMG.NET"))
            assertEquals(edge, IPv4OnlyDns.lookup(hostname))
            assertEquals(edge, CfPreferredDns.lookup(hostname))
            assertNull(dns.resolveForCurrentCache(hostname))
            assertEquals(1, calls.get())

            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
            assertEquals(origin, dns.lookup(hostname))
            assertEquals(1, calls.get())
        } finally {
            Shaft.sSettings = previousSettings
            ImageHostManager.setMode(previousMode)
        }
    }

    @Test
    fun `non-direct Cloudflare client pins image DNS without changing the general resolver`() {
        val previousSettings = Shaft.sSettings
        val previousMode = ImageHostManager.getMode()
        Shaft.sSettings = Settings().apply {
            setDirectConnect(false)
            setUseSecureDns(true)
        }
        try {
            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
            assertFalse(CfPreferredDns.bypassImageDns("i.pximg.net"))
            assertFalse(CfPreferredDns.isCfHost("i.pximg.net"))
            val origin = listOf(InetAddress.getByName("210.140.139.134"))
            val fallbackQueries = mutableListOf<String>()
            val imageDns = CfPreferredDns.cloudflareImageEdgeDns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        fallbackQueries += hostname
                        return origin
                    }
                },
            )
            val edges = imageDns.lookup("i.pximg.net")
            assertTrue(edges.isNotEmpty())
            assertTrue(edges.all { CloudflareIpv4Ranges.isCloudflareIpv4(it.hostAddress) })
            assertEquals(origin, imageDns.lookup("proxy.example"))
            assertEquals(listOf("proxy.example"), fallbackQueries)
        } finally {
            Shaft.sSettings = previousSettings
            ImageHostManager.setMode(previousMode)
        }
    }

    @Test
    fun `lookup logs live DoH query and subsequent cache hit separately`() {
        val host = "i.pximg.net"
        val expected = listOf(InetAddress.getByName("210.140.139.134"))
        val calls = AtomicInteger()
        val dns = HttpDns(
            {
                calls.incrementAndGet()
                expected
            },
            { 1_000_000L },
            false,
        )
        val messages = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                messages.add(message)
            }
        }
        val previousSettings = Shaft.sSettings
        Shaft.sSettings = Settings().apply {
            setDirectConnect(true)
            setUseSecureDns(true)
        }
        Timber.plant(tree)
        try {
            assertEquals(expected, dns.lookup(host))
            assertEquals(expected, dns.lookup(host))
            assertEquals(1, calls.get())
            val lookups = messages.filter { it.startsWith("HttpDns lookup $host → ") }
            assertEquals(2, lookups.size)
            assertTrue(lookups[0].contains("→ DoH live-query "))
            assertTrue(lookups[1].contains("→ DoH cache-hit "))
        } finally {
            Timber.uproot(tree)
            Shaft.sSettings = previousSettings
        }
    }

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

    @Test
    fun `stale all-timed-out lookup from previous cache generation does not downgrade reset cache`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val expected = listOf(InetAddress.getByAddress("app-api.pixiv.net", byteArrayOf(104, 18, 42, 239.toByte())))

        val dns = HttpDns(
            { host ->
                val attempt = calls.incrementAndGet()
                if (attempt == 1) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw HttpDns.AllEndpointsTimedOutException(host)
                }
                expected
            },
            { 10_000_000_000L },
            false,
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val staleFuture = executor.submit(Callable { dns.resolveForCurrentCache("i.pximg.net") })
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // 模拟旧请求超时前用户修改 DoH 配置触发 invalidate / reset
            dns.resetCacheForTest()
            assertFalse(dns.isDowngradedForTest())

            release.countDown()
            assertNull(staleFuture.get(5, TimeUnit.SECONDS))

            // 旧代际超时不得把新代际打入全域降级
            assertFalse(dns.isDowngradedForTest())
            assertEquals(expected, dns.resolveForCurrentCache("app-api.pixiv.net"))
            assertEquals(2, calls.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `interrupted lookup does not poison 5 minute negative cache`() {
        val calls = AtomicInteger(0)
        val expected = listOf(InetAddress.getByAddress("i.pximg.net", byteArrayOf(210.toByte(), 140.toByte(), 139.toByte(), 134.toByte())))

        val dns = HttpDns(
            { host ->
                if (calls.incrementAndGet() == 1) {
                    Thread.currentThread().interrupt()
                    throw UnknownHostException("interrupted for $host")
                }
                expected
            },
            { 10_000_000_000L },
            false,
        )

        try {
            assertNull(dns.resolveForCurrentCache("i.pximg.net"))
            assertTrue(Thread.interrupted())
        } finally {
            Thread.interrupted()
        }

        // 中断不写入负缓存，后续正常请求应立即重试并成功
        assertEquals(expected, dns.resolveForCurrentCache("i.pximg.net"))
        assertEquals(2, calls.get())
    }
}
