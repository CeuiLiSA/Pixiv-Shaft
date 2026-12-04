package ceui.lisa.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

class CfPreferredEdgeTest {

    private class InMemoryBackend(
        var lite: Boolean = false,
        var configured: String = "",
        var resolvedHost: String? = null,
        var resolvedIp: String? = null,
        var invalid: Boolean = false,
    ) : CfPreferredEdgeStore.Backend {
        override fun isLiteBuild(): Boolean = lite
        override fun loadConfigured(): String = configured
        override fun saveConfigured(value: String) {
            configured = value
        }
        override fun loadResolvedHost(): String? = resolvedHost
        override fun loadResolvedIp(): String? = resolvedIp
        override fun isMarkedInvalid(): Boolean = invalid
        override fun saveResolution(host: String, resolvedIp: String?, invalid: Boolean) {
            this.resolvedHost = host
            this.resolvedIp = resolvedIp
            this.invalid = invalid
        }
        override fun clearResolution() {
            this.resolvedHost = null
            this.resolvedIp = null
            this.invalid = false
        }
    }

    private fun ipv4(ip: String): InetAddress = InetAddress.getByName(ip)

    @Test
    fun `CloudflareIpv4Ranges 正确识别 CF 已公开段与非 CF 段`() {
        assertTrue(CloudflareIpv4Ranges.isCloudflareIpv4("104.16.100.1"))
        assertTrue(CloudflareIpv4Ranges.isCloudflareIpv4("172.64.145.17"))
        assertTrue(CloudflareIpv4Ranges.isCloudflareIpv4("188.114.96.1"))
        assertTrue(CloudflareIpv4Ranges.isCloudflareIpv4("162.159.0.1"))

        assertFalse(CloudflareIpv4Ranges.isCloudflareIpv4("1.1.1.1"))
        assertFalse(CloudflareIpv4Ranges.isCloudflareIpv4("8.8.8.8"))
        assertFalse(CloudflareIpv4Ranges.isCloudflareIpv4("192.168.1.1"))
        assertFalse(CloudflareIpv4Ranges.isCloudflareIpv4("210.140.92.1"))
        assertFalse(CloudflareIpv4Ranges.isCloudflareIpv4("999.0.0.1"))
        assertFalse(CloudflareIpv4Ranges.isCloudflareIpv4(""))

        val addr = CloudflareIpv4Ranges.toInetAddress("app-api.pixiv.net", "104.16.100.1")
        assertEquals("104.16.100.1", addr?.hostAddress)
        assertEquals("app-api.pixiv.net", addr?.hostName)

        assertTrue(CfPreferredDns.isCfHost("pixshaft.com"))
        assertTrue(CfPreferredDns.isCfHost("api.pixshaft.com"))
        assertTrue(CfPreferredDns.isCfHost("media.pixshaft.com"))
        assertTrue(CfPreferredDns.isCfHost("app-api.pixiv.net"))
        assertFalse(CfPreferredDns.isCfHost("i.pximg.net"))
    }

    @Test
    fun `normalizeInput 规范化域名与 IP 并拒绝非法格式`() {
        assertEquals("", CloudflareIpv4Ranges.normalizeInput("   "))
        assertEquals("104.16.100.1", CloudflareIpv4Ranges.normalizeInput(" 104.16.100.1 "))
        assertEquals("cf.example.com", CloudflareIpv4Ranges.normalizeInput("https://CF.Example.COM/"))
        assertEquals("cf.example.com", CloudflareIpv4Ranges.normalizeInput("http://cf.example.com"))

        assertNull(CloudflareIpv4Ranges.normalizeInput("localhost"))
        assertNull(CloudflareIpv4Ranges.normalizeInput("cf.example.com:443"))
        assertNull(CloudflareIpv4Ranges.normalizeInput("cf.example.com/path"))
        assertNull(CloudflareIpv4Ranges.normalizeInput("999.1.1.1"))
        assertNull(CloudflareIpv4Ranges.normalizeInput("[2606:4700::1]"))
    }

    @Test
    fun `输入 IPv4 校验是否为 CF 段，非 CF IP 拒绝且不覆盖旧配置`() {
        val backend = InMemoryBackend(
            configured = "104.16.100.1",
            resolvedHost = "104.16.100.1",
            resolvedIp = "104.16.100.1",
        )
        val validator = CfPreferredEdgeValidator(backend = backend)

        val rejected = validator.applyInputBlocking("1.1.1.1")
        assertTrue(rejected is CfPreferredEdgeValidator.ApplyResult.Rejected)
        assertEquals(
            CfPreferredEdgeValidator.RejectReason.NON_CF_IP,
            (rejected as CfPreferredEdgeValidator.ApplyResult.Rejected).reason,
        )
        assertEquals("104.16.100.1", CfPreferredEdgeStore.activeIpv4OrNull(backend))

        val applied = validator.applyInputBlocking("172.64.145.17")
        assertTrue(applied is CfPreferredEdgeValidator.ApplyResult.Applied)
        assertEquals("172.64.145.17", CfPreferredEdgeStore.activeIpv4OrNull(backend))
    }

    @Test
    fun `输入域名确认后实时解析并校验 CF 段`() {
        val backend = InMemoryBackend()
        val validator = CfPreferredEdgeValidator(
            backend = backend,
            dnsLookup = { host ->
                when (host) {
                    "good.cf.example" -> listOf(ipv4("104.18.42.239"))
                    "bad.example.com" -> listOf(ipv4("8.8.8.8"))
                    else -> throw UnknownHostException(host)
                }
            },
        )

        val rejected = validator.applyInputBlocking("bad.example.com")
        assertTrue(rejected is CfPreferredEdgeValidator.ApplyResult.Rejected)
        assertEquals(
            CfPreferredEdgeValidator.RejectReason.DNS_NON_CF_IP,
            (rejected as CfPreferredEdgeValidator.ApplyResult.Rejected).reason,
        )
        val dnsFailed = validator.applyInputBlocking("missing.example.com")
        assertTrue(dnsFailed is CfPreferredEdgeValidator.ApplyResult.Rejected)
        assertEquals(
            CfPreferredEdgeValidator.RejectReason.DNS_FAILED,
            (dnsFailed as CfPreferredEdgeValidator.ApplyResult.Rejected).reason,
        )
        assertNull(CfPreferredEdgeStore.activeIpv4OrNull(backend))

        val applied = validator.applyInputBlocking("https://good.cf.example/")
        assertTrue(applied is CfPreferredEdgeValidator.ApplyResult.Applied)
        val state = (applied as CfPreferredEdgeValidator.ApplyResult.Applied).state
        assertEquals("good.cf.example", state.configured)
        assertEquals("104.18.42.239", state.resolvedIp)
        assertEquals(CfPreferredEdgeStatus.VALID, state.status)
        assertEquals("104.18.42.239", CfPreferredEdgeStore.activeIpv4OrNull(backend))
    }

    @Test
    fun `冷启动校验域名：解析到非 CF 段或在线 NXDOMAIN 时禁用并标记无效`() {
        val backend = InMemoryBackend(
            configured = "stale.example.com",
            resolvedHost = "stale.example.com",
            resolvedIp = "104.16.100.1",
            invalid = false,
        )
        val validator = CfPreferredEdgeValidator(
            backend = backend,
            dnsLookup = { listOf(ipv4("93.184.216.34")) },
            isOnline = { true },
        )

        val outcome = validator.verifyOnStartupOrRecoveryBlocking()
        assertTrue(outcome is CfPreferredEdgeValidator.VerifyOutcome.Invalidated)
        assertTrue(backend.invalid)
        assertNull(CfPreferredEdgeStore.activeIpv4OrNull(backend))
    }

    @Test
    fun `冷启动校验域名：离线时保留上次已校验 IP 并延迟到联网复核`() {
        val backend = InMemoryBackend(
            configured = "cf.example.com",
            resolvedHost = "cf.example.com",
            resolvedIp = "104.16.100.1",
            invalid = false,
        )
        var online = false
        var dnsResponse: List<InetAddress>? = null
        val validator = CfPreferredEdgeValidator(
            backend = backend,
            dnsLookup = { dnsResponse ?: throw UnknownHostException("offline") },
            isOnline = { online },
        )

        val deferred = validator.verifyOnStartupOrRecoveryBlocking()
        assertTrue(deferred is CfPreferredEdgeValidator.VerifyOutcome.DeferredOffline)
        assertTrue((deferred as CfPreferredEdgeValidator.VerifyOutcome.DeferredOffline).state.pendingRecheck)
        assertEquals("104.16.100.1", CfPreferredEdgeStore.activeIpv4OrNull(backend))

        // 联网后重检，发现域名指向新 CF IP
        online = true
        dnsResponse = listOf(ipv4("172.64.145.17"))
        val recovered = validator.verifyOnStartupOrRecoveryBlocking()
        assertTrue(recovered is CfPreferredEdgeValidator.VerifyOutcome.Valid)
        assertTrue((recovered as CfPreferredEdgeValidator.VerifyOutcome.Valid).ipChanged)
        assertEquals("172.64.145.17", CfPreferredEdgeStore.activeIpv4OrNull(backend))
    }

    @Test
    fun `google 渠道 IS_LITE 下优选 IP 始终不生效`() {
        val backend = InMemoryBackend(
            lite = true,
            configured = "104.16.100.1",
            resolvedHost = "104.16.100.1",
            resolvedIp = "104.16.100.1",
        )
        assertNull(CfPreferredEdgeStore.activeIpv4OrNull(backend))
    }

    @Test
    fun `CronetEdgeRouter 在用户锁定优选 IP 时禁用自动容灾切换，清除后恢复`() {
        var lockedIp: String? = "104.16.100.1"
        val probeCalls = AtomicInteger(0)
        val router = CronetEdgeRouter(
            engineFactory = object : CronetEdgeRouter.EngineFactory {
                override fun create(edgeIp: String, storageDir: File?): org.chromium.net.CronetEngine {
                    throw UnsatisfiedLinkError("unit-test-no-native")
                }
            },
            edgeProbe = object : CronetEdgeRouter.EdgeProbe {
                override fun probe(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                ): CronetEdgeRouter.ProbeAttempt {
                    probeCalls.incrementAndGet()
                    return CronetEdgeRouter.ProbeAttempt(edgeIp, 200, "h3", 20)
                }
            },
            dohIpProvider = object : CronetEdgeRouter.DohIpProvider {
                override fun fetchCandidateIps(timeoutMs: Long, cancelCheck: () -> Boolean): List<String> = emptyList()
            },
            preferredIpStore = object : CronetEdgeRouter.PreferredIpStore {
                override fun load(): String? = "172.64.145.17"
                override fun save(ip: String) = Unit
            },
            storageAllocator = object : CronetEdgeRouter.StorageAllocator {
                override fun allocate(): File? = null
                override fun release(dir: File?) = Unit
            },
            userPreferredIpProvider = { lockedIp },
        )

        assertEquals("104.16.100.1", router.getActiveEdgeIp())
        // 连续失败也不触发探活或切换
        repeat(5) {
            val outcome = router.onTransportFailure("104.16.100.1")
            assertFalse(outcome.shouldRetryIdempotent)
            assertEquals("104.16.100.1", outcome.activeIp)
        }
        assertEquals(0, probeCalls.get())

        // 清除/失效后同步回落到默认/持久化 IP
        lockedIp = null
        router.syncUserPreferredEdge()
        assertEquals("172.64.145.17", router.getActiveEdgeIp())
    }
}
