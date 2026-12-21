package ceui.lisa.http

import android.app.Application
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandlerFactory
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Executor
import org.chromium.net.CronetEngine
import org.chromium.net.UploadDataProvider
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DohEndpointConfigTest {

    @Test
    fun `normalize null or empty returns built-in defaults`() {
        val list = DohEndpointConfig.normalize(null)
        assertEquals(2, list.size)
        assertTrue(list.all { it.builtIn && it.enabled })
        assertEquals(DohService.CLOUDFLARE_DOH_POINT, list[0].url)
        assertEquals(DohService.DNSSB_DOH_POINT, list[1].url)
    }

    @Test
    fun `normalize preserves order, enabled state, and restores missing built-in`() {
        val custom = DohEndpointItem(
            id = "custom_1",
            name = "dns.google",
            url = "https://dns.google/dns-query",
            enabled = true,
            builtIn = false,
        )
        val dnssbDisabled = DohEndpointItem(
            id = DohEndpointConfig.BUILTIN_DNSSB_ID,
            name = "DNS.SB",
            url = DohService.DNSSB_DOH_POINT,
            enabled = false,
            builtIn = false, // 即使反序列化被篡改也必须强制恢复为 builtIn = true
        )
        val normalized = DohEndpointConfig.normalize(listOf(dnssbDisabled, custom))
        assertEquals(3, normalized.size)
        assertEquals(DohEndpointConfig.BUILTIN_DNSSB_ID, normalized[0].id)
        assertTrue(normalized[0].builtIn)
        assertFalse(normalized[0].enabled)
        assertEquals("custom_1", normalized[1].id)
        assertFalse(normalized[1].builtIn)
        // 缺失的内置 Cloudflare 应自动补齐
        assertEquals(DohEndpointConfig.BUILTIN_CLOUDFLARE_ID, normalized[2].id)
        assertTrue(normalized[2].builtIn)
    }

    @Test
    fun `validateCustomUrl enforces https scheme and rejects duplicates`() {
        val existing = DohEndpointConfig.DEFAULT_ENDPOINTS
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.EMPTY),
            DohEndpointConfig.validateCustomUrl("   ", existing),
        )
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.NOT_HTTPS),
            DohEndpointConfig.validateCustomUrl("http://1.1.1.1/dns-query", existing),
        )
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.NOT_HTTPS),
            DohEndpointConfig.validateCustomUrl("dns.google/dns-query", existing),
        )
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.INVALID_URL),
            DohEndpointConfig.validateCustomUrl("https://localhost/dns-query", existing),
        )
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.INVALID_URL),
            DohEndpointConfig.validateCustomUrl("https://123/dns-query", existing),
        )
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.INVALID_URL),
            DohEndpointConfig.validateCustomUrl("https://foo.123/dns-query", existing),
        )
        assertEquals(
            DohUrlValidationResult.Invalid(DohUrlValidationError.DUPLICATE),
            DohEndpointConfig.validateCustomUrl(DohService.CLOUDFLARE_DOH_POINT, existing),
        )
        assertTrue(
            DohEndpointConfig.validateCustomUrl("https://[2606:4700:4700::1111]/dns-query", existing)
                is DohUrlValidationResult.Valid
        )
        // 编辑自身时应允许保留原 URL（excludeItemId 生效）
        val selfEdit = DohEndpointConfig.validateCustomUrl(
            DohService.CLOUDFLARE_DOH_POINT,
            existing,
            excludeItemId = DohEndpointConfig.BUILTIN_CLOUDFLARE_ID,
        )
        assertTrue(selfEdit is DohUrlValidationResult.Valid)

        val valid = DohEndpointConfig.validateCustomUrl("  https://dns.google/dns-query  ", existing)
        assertTrue(valid is DohUrlValidationResult.Valid)
        val validResult = valid as DohUrlValidationResult.Valid
        assertEquals("https://dns.google/dns-query", validResult.normalizedUrl)
        assertEquals("dns.google", validResult.displayName)
    }

    @Test
    fun `domestic dns detection matches common Chinese providers and skips disabled`() {
        assertTrue(DohEndpointConfig.isDomesticDnsUrl("https://223.5.5.5/dns-query"))
        assertTrue(DohEndpointConfig.isDomesticDnsUrl("https://dns.alidns.com/dns-query"))
        assertTrue(DohEndpointConfig.isDomesticDnsUrl("https://doh.pub/dns-query"))
        assertTrue(DohEndpointConfig.isDomesticDnsUrl("https://doh.360.cn/dns-query"))
        assertFalse(DohEndpointConfig.isDomesticDnsUrl("https://1.0.0.1/dns-query"))
        assertFalse(DohEndpointConfig.isDomesticDnsUrl("https://dns.google/dns-query"))

        val items = listOf(
            DohEndpointItem("a", "AliDNS", "https://223.5.5.5/dns-query", enabled = false, builtIn = false),
            DohEndpointItem("b", "DNSPod", "https://doh.pub/dns-query", enabled = true, builtIn = false),
            DohEndpointItem("c", "Cloudflare", "https://1.0.0.1/dns-query", enabled = true, builtIn = true),
        )
        val domesticEnabled = DohEndpointConfig.findDomesticEnabledItems(items)
        assertEquals(1, domesticEnabled.size)
        assertEquals("b", domesticEnabled[0].id)
    }

    @Test
    fun `getActiveUrlsFrom respects enabled flag and order`() {
        val saved = listOf(
            DohEndpointItem("custom", "Google", "https://dns.google/dns-query", enabled = true, builtIn = false),
            DohEndpointItem(
                DohEndpointConfig.BUILTIN_CLOUDFLARE_ID,
                "Cloudflare",
                DohService.CLOUDFLARE_DOH_POINT,
                enabled = false,
                builtIn = true
            ),
            DohEndpointItem(DohEndpointConfig.BUILTIN_DNSSB_ID, "DNS.SB", DohService.DNSSB_DOH_POINT, enabled = true, builtIn = true),
        )
        assertEquals(
            listOf("https://dns.google/dns-query", DohService.DNSSB_DOH_POINT),
            DohEndpointConfig.getActiveUrlsFrom(saved),
        )
    }

    @Test
    fun `normalizeAlpnOrder defaults to http1_1 only`() {
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_1_1),
            DohEndpointConfig.normalizeAlpnOrder(null),
        )
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_1_1),
            DohEndpointConfig.normalizeAlpnOrder(emptyList()),
        )
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_1_1),
            DohEndpointConfig.normalizeAlpnOrder(listOf("unknown", "")),
        )
    }

    @Test
    fun `normalizeAlpnOrder preserves valid order, deduplicates, and does not re-enable omitted protocols`() {
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_2),
            DohEndpointConfig.normalizeAlpnOrder(listOf("http/3", "h2", "http/3", "unknown")),
        )
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_2),
            DohEndpointConfig.normalizeAlpnOrder(listOf("http/2")),
        )
    }

    @Test
    fun `legacy global ALPN is discarded and each endpoint starts with its own default`() {
        val gson = com.google.gson.Gson()
        val legacy = gson.fromJson(
            """
            {
                "dohAlpnOrder": ["http/2", "http/3"],
                "dohAlpnDefaultHttp1Migrated": true,
                "dohEndpoints": [
                    {"id": "custom", "url": "https://dns.google/dns-query", "enabled": true},
                    {"id": "builtin_cloudflare", "url": "https://1.0.0.1/dns-query", "enabled": false},
                    {"id": "builtin_dnssb", "url": "https://doh.dns.sb/dns-query", "enabled": true}
                ]
            }
            """.trimIndent(),
            ceui.lisa.utils.Settings::class.java,
        )
        val endpoints = DohEndpointConfig.getEffectiveList(legacy)
        assertEquals(listOf("custom", "builtin_cloudflare", "builtin_dnssb"), endpoints.map { it.id })
        assertEquals(listOf("http/1.1"), endpoints[0].alpnOrder)
        assertEquals(listOf("http/3"), endpoints[1].alpnOrder)
        assertFalse(endpoints[1].enabled)
        assertEquals(listOf("http/1.1"), endpoints[2].alpnOrder)
        assertFalse(gson.toJson(legacy).contains("dohAlpnOrder"))
    }

    @Test
    fun `per-endpoint ALPN edits round trip independently for built-in and custom endpoints`() {
        val gson = com.google.gson.Gson()
        val (cloudflare, dnssb) = DohEndpointConfig.DEFAULT_ENDPOINTS
        val custom = DohEndpointConfig.createCustomItem("https://dns.google/dns-query")
        assertEquals(listOf(DohAlpnProtocol.HTTP_1_1), DohEndpointConfig.getAlpnOrder(custom))
        val settings = ceui.lisa.utils.Settings().apply {
            dohEndpoints = listOf(
                cloudflare.copy(alpnOrder = listOf("h2", "http/1.1", "h2")),
                dnssb,
                custom.copy(alpnOrder = listOf("h3", "h2")),
            )
        }
        val restored = gson.fromJson(gson.toJson(settings), ceui.lisa.utils.Settings::class.java)
        assertEquals(
            listOf(listOf("http/2", "http/1.1"), listOf("http/1.1"), listOf("http/3", "http/2")),
            DohEndpointConfig.getActiveEndpoints(restored).map { it.alpnOrder },
        )
    }

    @Test
    fun `normalizeProtocolLabel maps h3 h2 http1_1 consistently`() {
        assertEquals("http/3", DohService.normalizeProtocolLabel("h3"))
        assertEquals("http/3", DohService.normalizeProtocolLabel("h3-29"))
        assertEquals("http/3", DohService.normalizeProtocolLabel("quic/1"))
        assertEquals("http/2", DohService.normalizeProtocolLabel("h2"))
        assertEquals("http/1.1", DohService.normalizeProtocolLabel("http/1.1"))
        assertNull(DohService.normalizeProtocolLabel("unknown"))
        assertNull(DohService.normalizeProtocolLabel("  "))
        assertNull(DohService.normalizeProtocolLabel(null))
    }

    @Test
    fun `legacy H3 timeout seeds existing endpoints and preserves explicit values`() {
        val gson = com.google.gson.Gson()
        val settings = gson.fromJson(
            """
            {
                "dohH3TimeoutMs": 6000,
                "dohEndpoints": [
                    {"id": "custom", "url": "https://dns.google/dns-query"},
                    {"id": "builtin_cloudflare", "h3TimeoutMs": 2500}
                ]
            }
            """.trimIndent(),
            ceui.lisa.utils.Settings::class.java,
        )
        ceui.lisa.utils.Settings.migrateLegacyDohH3Timeout(settings)
        val byId = DohEndpointConfig.getEffectiveList(settings).associateBy { it.id }
        assertEquals(6000, byId.getValue("custom").h3TimeoutMs)
        assertEquals(2500, byId.getValue(DohEndpointConfig.BUILTIN_CLOUDFLARE_ID).h3TimeoutMs)
        assertEquals(6000, byId.getValue(DohEndpointConfig.BUILTIN_DNSSB_ID).h3TimeoutMs)
        val saved = gson.toJson(settings)
        assertFalse(saved.contains("dohH3TimeoutMs"))
        val restored = gson.fromJson(saved, ceui.lisa.utils.Settings::class.java)
        ceui.lisa.utils.Settings.migrateLegacyDohH3Timeout(restored)
        assertEquals(byId, DohEndpointConfig.getEffectiveList(restored).associateBy { it.id })
        assertEquals(3500, DohEndpointConfig.createCustomItem("https://dns.quad9.net/dns-query").h3TimeoutMs)
    }

    @Test
    fun `each endpoint retains its H3 timeout when H3 is disabled`() {
        val (cloudflare, dnssb) = DohEndpointConfig.DEFAULT_ENDPOINTS
        val endpoints = DohEndpointConfig.normalize(
            listOf(
                cloudflare.copy(alpnOrder = listOf("http/1.1"), h3TimeoutMs = 4500),
                dnssb.copy(alpnOrder = listOf("http/3"), h3TimeoutMs = 1500),
            )
        )
        assertEquals(listOf(4500, 1500), endpoints.map { it.h3TimeoutMs })
        assertEquals(listOf(DohAlpnProtocol.HTTP_1_1), DohEndpointConfig.getAlpnOrder(endpoints[0]))
    }

    @Test
    fun `normalizeH3TimeoutMs clamps to valid range and defaults to 3500`() {
        assertEquals(DohEndpointConfig.DEFAULT_H3_TIMEOUT_MS, DohEndpointConfig.normalizeH3TimeoutMs(null))
        assertEquals(DohEndpointConfig.MIN_H3_TIMEOUT_MS, DohEndpointConfig.normalizeH3TimeoutMs(100))
        assertEquals(DohEndpointConfig.MAX_H3_TIMEOUT_MS, DohEndpointConfig.normalizeH3TimeoutMs(60000))
        assertEquals(2000, DohEndpointConfig.normalizeH3TimeoutMs(2000))
    }

    @Test
    fun `normalize migrates legacy Cloudflare builtin url to cloudflare-dns host`() {
        val legacy = listOf(
            DohEndpointItem(
                id = DohEndpointConfig.BUILTIN_CLOUDFLARE_ID,
                name = "Cloudflare",
                url = "https://1.0.0.1/dns-query",
                enabled = true,
                builtIn = true,
            )
        )
        val normalized = DohEndpointConfig.normalize(legacy)
        val cloudflare = normalized.first { it.id == DohEndpointConfig.BUILTIN_CLOUDFLARE_ID }
        assertEquals("https://cloudflare-dns.com/dns-query", cloudflare.url)
    }

    @Test
    fun `concurrent DoH defaults to enabled and respects saved setting`() {
        val defaults = com.google.gson.Gson().fromJson("{}", ceui.lisa.utils.Settings::class.java)
        assertTrue(defaults.isDohConcurrentEnabled)
        assertTrue(DohEndpointConfig.getEffectiveConcurrentEnabled(null))
        assertTrue(DohEndpointConfig.getEffectiveConcurrentEnabled(defaults))

        defaults.isDohConcurrentEnabled = false
        assertFalse(DohEndpointConfig.getEffectiveConcurrentEnabled(defaults))
    }

    @Test
    fun `Cronet DoH experimental options pin cloudflare-dns host when provided`() {
        val pinned = DohService.buildDohCronetExperimentalOptions(
            pinnedHost = "cloudflare-dns.com",
            pinnedIpv4 = "104.16.248.249",
        )
        assertTrue(
            pinned.contains(
                "\"HostResolverRules\":{\"host_resolver_rules\":\"MAP cloudflare-dns.com 104.16.248.249\"}"
            )
        )
        val plain = DohService.buildDohCronetExperimentalOptions(null, null)
        assertFalse(plain.contains("HostResolverRules"))
    }

    @Test
    fun `pathSelector remembers winning protocol for 5 minutes and expires afterward`() {
        var nowMs = 1_000L
        val selector = DohPathSelector { nowMs }
        val configured = listOf(DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3)
        val url = "https://1.0.0.1/dns-query"

        // 冷启动按配置顺序
        assertEquals(configured, selector.selectAttemptOrder(url, configured))

        // 成功走了 http/3，5 分钟内优先走 http/3
        selector.recordSuccess(url, "http/3", DohAlpnProtocol.HTTP_3)
        nowMs += 4 * 60 * 1000L
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_2),
            selector.selectAttemptOrder(url, configured),
        )

        // 超过 5 分钟过期，恢复按配置顺序
        nowMs += 2 * 60 * 1000L
        assertEquals(configured, selector.selectAttemptOrder(url, configured))
    }

    @Test
    fun `pathSelector degrades to top-1 only after consecutive cold-start failures and recovers on success`() {
        var nowMs = 1_000L
        val selector = DohPathSelector { nowMs }
        val configured = listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1)
        val url = "https://1.0.0.1/dns-query"

        repeat(DohService.CONSECUTIVE_ALL_FAILED_THRESHOLD - 1) {
            assertEquals(configured, selector.selectAttemptOrder(url, configured))
            selector.recordAllFailed(url)
        }
        // 第 3 次全路径失败后，后续仅走顶层 #1 路径
        selector.recordAllFailed(url)
        assertEquals(listOf(DohAlpnProtocol.HTTP_2), selector.selectAttemptOrder(url, configured))

        // 5 分钟冷却内即使每分钟都有首选协议失败，也不应推迟 5 分钟后的全路径探测
        repeat(4) {
            nowMs += 60 * 1000L
            assertEquals(listOf(DohAlpnProtocol.HTTP_2), selector.selectAttemptOrder(url, configured))
            selector.recordAllFailed(url)
        }

        // 超过 5 分钟冷却后放行一次全路径探测
        nowMs += 60 * 1000L
        assertEquals(configured, selector.selectAttemptOrder(url, configured))
        // 若探测期间并发再次请求，仍在冷却窗口内不重复全路径
        assertEquals(listOf(DohAlpnProtocol.HTTP_2), selector.selectAttemptOrder(url, configured))

        // 备用协议恢复成功后解除降级并记录新成功路径
        selector.recordSuccess(url, "http/3", DohAlpnProtocol.HTTP_3)
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_1_1),
            selector.selectAttemptOrder(url, configured),
        )
    }

    @Test
    fun `pathSelector ignores stale write-backs from requests started before reset`() {
        val nowMs = 1_000L
        val selector = DohPathSelector { nowMs }
        val newOrder = listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_1_1)
        val url = "https://1.0.0.1/dns-query"

        val beforeResetGen = selector.currentGeneration()
        selector.reset()

        // 旧代际的成功或失败写回都不应污染重置后的路径状态
        selector.recordSuccess(url, "http/1.1", DohAlpnProtocol.HTTP_1_1, expectedGeneration = beforeResetGen)
        assertEquals(newOrder, selector.selectAttemptOrder(url, newOrder))

        repeat(DohService.CONSECUTIVE_ALL_FAILED_THRESHOLD) {
            selector.recordAllFailed(url, expectedGeneration = beforeResetGen)
        }
        assertEquals(newOrder, selector.selectAttemptOrder(url, newOrder))
    }

    @Test
    fun `pathSelector does not inject cached protocol missing from configuredOrder`() {
        val selector = DohPathSelector { 1_000L }
        val url = "https://1.0.0.1/dns-query"

        selector.recordSuccess(url, "http/3", DohAlpnProtocol.HTTP_3)
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_1_1),
            selector.selectAttemptOrder(url, listOf(DohAlpnProtocol.HTTP_1_1)),
        )
    }

    @Test
    fun `executeCronetGetBlocking rejects oversized response instead of returning truncated 200`() {
        val oversized = ByteArray(DohService.MAX_DOH_RESPONSE_BYTES + 1024) { 'a'.code.toByte() }
        val engine = FakeDohCronetEngine(body = oversized, statusCode = 200, protocol = "h3")

        try {
            DohService.executeCronetGetBlocking(
                engine = engine,
                url = "https://1.0.0.1/dns-query?name=app-api.pixiv.net&type=A",
                acceptHeader = "application/dns-json",
                timeoutMs = 2_000L,
            )
            fail("Expected IOException when DoH Cronet response exceeds size cap")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("exceeds"))
        }
    }

    @Test
    fun `executeCronetGetBlocking rejects redirect and unexpected cancel after response started`() {
        val redirectEngine = FakeDohCronetEngine(
            body = ByteArray(0),
            statusCode = 302,
            protocol = "h3",
            triggerRedirect = true,
        )
        try {
            DohService.executeCronetGetBlocking(
                engine = redirectEngine,
                url = "https://1.0.0.1/dns-query?name=app-api.pixiv.net&type=A",
                acceptHeader = "application/dns-json",
                timeoutMs = 2_000L,
            )
            fail("Expected IOException on DoH redirect")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("302"))
        }

        val canceledEngine = FakeDohCronetEngine(
            body = """{"Answer":[]}""".toByteArray(),
            statusCode = 200,
            protocol = "h3",
            cancelMidBody = true,
        )
        try {
            DohService.executeCronetGetBlocking(
                engine = canceledEngine,
                url = "https://1.0.0.1/dns-query?name=app-api.pixiv.net&type=A",
                acceptHeader = "application/dns-json",
                timeoutMs = 2_000L,
            )
            fail("Expected IOException when Cronet cancels mid-body")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cancelled"))
        }
    }

    @Test
    fun `executeCronetGetBlocking returns full body on success`() {
        val payload = """{"Status":0}""".toByteArray()
        val engine = FakeDohCronetEngine(body = payload, statusCode = 200, protocol = "h3")

        val resp = DohService.executeCronetGetBlocking(
            engine = engine,
            url = "https://1.0.0.1/dns-query?name=app-api.pixiv.net&type=A",
            acceptHeader = "application/dns-json",
            timeoutMs = 2_000L,
        )
        assertEquals(200, resp.httpCode)
        assertEquals("h3", resp.negotiatedProtocol)
        assertArrayEquals(payload, resp.body)
    }

    @Test
    fun `queryARecordsWithProtocolBlocking aborts immediately when thread is interrupted`() {
        Thread.currentThread().interrupt()
        try {
            DohService.queryARecordsWithProtocolBlocking(
                endpointUrl = "https://1.0.0.1/dns-query",
                hostname = "app-api.pixiv.net",
                alpnOrder = listOf(DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3),
                h3TimeoutMs = DohEndpointConfig.DEFAULT_H3_TIMEOUT_MS,
                usePathSelection = false,
            )
            fail("Expected InterruptedIOException when calling thread is already interrupted")
        } catch (_: InterruptedIOException) {
            // expected
        } finally {
            Thread.interrupted()
        }
    }

    private class FakeDohCronetEngine(
        private val body: ByteArray,
        private val statusCode: Int,
        private val protocol: String,
        private val triggerRedirect: Boolean = false,
        private val cancelMidBody: Boolean = false,
    ) : CronetEngine() {
        var shutdownCount: Int = 0
            private set

        override fun getVersionString(): String = "fake-doh-cronet"
        override fun shutdown() {
            shutdownCount++
        }
        override fun startNetLogToFile(fileName: String?, logAll: Boolean) {}
        override fun stopNetLog() {}

        @Deprecated("Deprecated in CronetEngine")
        override fun getGlobalMetricsDeltas(): ByteArray = ByteArray(0)
        override fun openConnection(url: URL?): URLConnection = throw UnsupportedOperationException()
        override fun createURLStreamHandlerFactory(): URLStreamHandlerFactory = throw UnsupportedOperationException()

        override fun newUrlRequestBuilder(
            url: String,
            callback: UrlRequest.Callback,
            executor: Executor,
        ): UrlRequest.Builder = object : UrlRequest.Builder() {
            override fun setHttpMethod(method: String?): UrlRequest.Builder = this
            override fun addHeader(header: String?, value: String?): UrlRequest.Builder = this
            override fun disableCache(): UrlRequest.Builder = this
            override fun setPriority(priority: Int): UrlRequest.Builder = this
            override fun setUploadDataProvider(
                uploadDataProvider: UploadDataProvider?,
                executor: Executor?,
            ): UrlRequest.Builder = this

            override fun allowDirectExecutor(): UrlRequest.Builder = this

            override fun build(): UrlRequest = object : UrlRequest() {
                private var offset = 0
                private var canceled = false
                private val info = object : UrlResponseInfo() {
                    override fun getUrl(): String = url
                    override fun getUrlChain(): MutableList<String> = mutableListOf(url)
                    override fun getHttpStatusCode(): Int = statusCode
                    override fun getHttpStatusText(): String = if (statusCode == 200) "OK" else "ERR"
                    override fun getAllHeadersAsList(): MutableList<MutableMap.MutableEntry<String, String>> =
                        mutableListOf()

                    override fun getAllHeaders(): MutableMap<String, MutableList<String>> =
                        Collections.emptyMap()

                    override fun wasCached(): Boolean = false
                    override fun getNegotiatedProtocol(): String = protocol
                    override fun getProxyServer(): String = ""
                    override fun getReceivedByteCount(): Long = body.size.toLong()
                }

                override fun start() {
                    executor.execute {
                        if (triggerRedirect) {
                            callback.onRedirectReceived(this, info, "https://example.com/dns-query")
                        } else {
                            callback.onResponseStarted(this, info)
                        }
                    }
                }

                override fun followRedirect() {}

                override fun read(buffer: ByteBuffer) {
                    executor.execute {
                        if (canceled) return@execute
                        if (cancelMidBody) {
                            canceled = true
                            callback.onCanceled(this, info)
                            return@execute
                        }
                        if (offset < body.size) {
                            val n = minOf(buffer.remaining(), body.size - offset)
                            buffer.put(body, offset, n)
                            offset += n
                            callback.onReadCompleted(this, info, buffer)
                        } else {
                            callback.onSucceeded(this, info)
                        }
                    }
                }

                override fun cancel() {
                    if (canceled) return
                    canceled = true
                    executor.execute {
                        callback.onCanceled(this, info)
                    }
                }

                override fun isDone(): Boolean = canceled || offset >= body.size
                override fun getStatus(listener: StatusListener?) {}
            }
        }
    }

    @Test
    fun `H3 only rejects responses negotiated over another or unknown protocol`() {
        val order = listOf(DohAlpnProtocol.HTTP_3)
        for (protocol in listOf("http/2", "http/1.1", null)) {
            try {
                DohService.executeAttemptOrder(order) {
                    DohQueryResult(listOf("1.2.3.4"), protocol)
                }
                fail("Expected rejection for protocol $protocol")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains(protocol ?: "unknown"))
            }
        }
        val result = DohService.executeAttemptOrder(order) {
            DohQueryResult(listOf("1.2.3.4"), "http/3")
        }
        assertEquals("http/3", result.negotiatedProtocol)
    }

    @Test
    fun `executeAttemptOrder continues to H3 when H2 downgrades to H1_1`() {
        val order = listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1)
        val attempted = mutableListOf<DohAlpnProtocol>()
        val result = DohService.executeAttemptOrder(order) { alpn ->
            attempted.add(alpn)
            when (alpn) {
                DohAlpnProtocol.HTTP_2 -> DohQueryResult(listOf("1.2.3.4"), "http/1.1")
                DohAlpnProtocol.HTTP_3 -> DohQueryResult(listOf("1.2.3.4"), "http/3")
                DohAlpnProtocol.HTTP_1_1 -> DohQueryResult(listOf("1.2.3.4"), "http/1.1")
            }
        }
        assertEquals(listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3), attempted)
        assertEquals("http/3", result.negotiatedProtocol)
    }

    @Test
    fun `executeAttemptOrder reuses downgraded H1_1 result if H3 fails`() {
        val order = listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1)
        val attempted = mutableListOf<DohAlpnProtocol>()
        val result = DohService.executeAttemptOrder(order) { alpn ->
            attempted.add(alpn)
            when (alpn) {
                DohAlpnProtocol.HTTP_2 -> DohQueryResult(listOf("1.2.3.4"), "http/1.1")
                DohAlpnProtocol.HTTP_3 -> throw java.net.SocketTimeoutException("h3 timeout")
                DohAlpnProtocol.HTTP_1_1 -> error("should not re-dial http/1.1")
            }
        }
        assertEquals(listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3), attempted)
        assertEquals("http/1.1", result.negotiatedProtocol)
    }

    @Test
    fun `executeAttemptOrder continues to H1_1 when Cronet H3 downgrades to H2`() {
        val order = listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_2)
        val attempted = mutableListOf<DohAlpnProtocol>()
        val result = DohService.executeAttemptOrder(order) { alpn ->
            attempted.add(alpn)
            when (alpn) {
                DohAlpnProtocol.HTTP_3 -> DohQueryResult(listOf("1.2.3.4"), "http/2")
                DohAlpnProtocol.HTTP_1_1 -> DohQueryResult(listOf("1.2.3.4"), "http/1.1")
                DohAlpnProtocol.HTTP_2 -> error("should not reach http/2")
            }
        }
        assertEquals(listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1), attempted)
        assertEquals("http/1.1", result.negotiatedProtocol)
    }

    @Test
    fun `executeAttemptOrder throws DohAllTimedOutException only when every attempt timed out`() {
        val order = listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_1_1)
        try {
            DohService.executeAttemptOrder(order) { alpn ->
                throw java.net.SocketTimeoutException("timeout on ${alpn.id}")
            }
            fail("Expected DohAllTimedOutException when all attempts timed out")
        } catch (_: DohAllTimedOutException) {
            // expected
        }

        try {
            DohService.executeAttemptOrder(order) { alpn ->
                when (alpn) {
                    DohAlpnProtocol.HTTP_2 -> throw IllegalStateException("HTTP 502")
                    DohAlpnProtocol.HTTP_1_1 -> throw java.net.SocketTimeoutException("timeout on http/1.1")
                    DohAlpnProtocol.HTTP_3 -> error("unexpected")
                }
            }
            fail("Expected raw SocketTimeoutException when an earlier attempt had a non-timeout error")
        } catch (e: java.net.SocketTimeoutException) {
            assertFalse(e is DohAllTimedOutException)
        }
    }

    @Test
    fun `executeAttemptOrder keeps Cloudflare IP rejection over later timeout`() {
        val order = listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_1_1)
        try {
            DohService.executeAttemptOrder(order) { alpn ->
                if (alpn == DohAlpnProtocol.HTTP_2) {
                    throw CloudflareDohIpRejectedException("non-CF connected IP")
                }
                throw java.net.SocketTimeoutException("timeout on http/1.1")
            }
            fail("Expected Cloudflare IP rejection to be preserved")
        } catch (e: Throwable) {
            assertTrue(DohCloudflareConnection.isCloudflareDohIpRejection(e))
        }
    }

    @Test
    fun `normalize drops custom cloudflare-dns url ordered before builtin without duplicating`() {
        val customBeforeBuiltin = listOf(
            DohEndpointItem(
                id = "custom_cf",
                name = "cloudflare-dns.com",
                url = DohService.CLOUDFLARE_DOH_POINT,
                enabled = true,
                builtIn = false,
                alpnOrder = listOf("http/1.1"),
            ),
            DohEndpointItem(
                id = DohEndpointConfig.BUILTIN_CLOUDFLARE_ID,
                name = "Cloudflare",
                url = "https://1.0.0.1/dns-query",
                enabled = true,
                builtIn = true,
            ),
            DohEndpointItem(
                id = DohEndpointConfig.BUILTIN_DNSSB_ID,
                name = "DNS.SB",
                url = DohService.DNSSB_DOH_POINT,
                enabled = true,
                builtIn = true,
            ),
        )
        val normalized = DohEndpointConfig.normalize(customBeforeBuiltin)
        assertEquals(2, normalized.size)
        assertEquals(DohEndpointConfig.BUILTIN_CLOUDFLARE_ID, normalized[0].id)
        assertTrue(normalized[0].builtIn)
        assertEquals(DohService.CLOUDFLARE_DOH_POINT, normalized[0].url)
        assertEquals(listOf("http/3"), normalized[0].alpnOrder)

        val missingBuiltin = listOf(
            DohEndpointItem(
                id = "custom_cf_only",
                name = "cloudflare-dns.com",
                url = "HTTPS://CLOUDFLARE-DNS.COM/dns-query",
                enabled = true,
                builtIn = false,
            )
        )
        val restored = DohEndpointConfig.normalize(missingBuiltin)
        assertEquals(2, restored.size)
        assertEquals(1, restored.count { it.url.equals(DohService.CLOUDFLARE_DOH_POINT, ignoreCase = true) })
        assertTrue(restored.first { it.id == DohEndpointConfig.BUILTIN_CLOUDFLARE_ID }.builtIn)
    }

    @Test
    fun `executeAttemptOrder preserves connectedIpv4 on empty A records and falls back on CF IP rejection`() {
        val emptyResult = DohService.executeAttemptOrder(listOf(DohAlpnProtocol.HTTP_3)) {
            DohQueryResult(emptyList(), "http/3", "104.16.248.249")
        }
        assertTrue(emptyResult.ips.isEmpty())
        assertEquals("104.16.248.249", emptyResult.connectedIpv4)

        val selector = DohPathSelector { 1_000L }
        val order = listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3)
        val attempted = mutableListOf<DohAlpnProtocol>()
        val result = DohService.executeAttemptOrder(
            attemptOrder = order,
            onSuccess = { res, proto ->
                selector.recordSuccess(DohService.CLOUDFLARE_DOH_POINT, res.negotiatedProtocol, proto)
            },
        ) { alpn ->
            attempted.add(alpn)
            when (alpn) {
                DohAlpnProtocol.HTTP_2 -> {
                    DohService.verifyCloudflareConnectedIp(DohService.CLOUDFLARE_DOH_POINT, "127.0.0.1")
                    DohQueryResult(listOf("1.2.3.4"), "http/2", "127.0.0.1")
                }

                DohAlpnProtocol.HTTP_3 -> DohQueryResult(listOf("1.2.3.4"), "http/3", "104.16.248.249")
                DohAlpnProtocol.HTTP_1_1 -> error("unexpected")
            }
        }
        assertEquals(listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3), attempted)
        assertEquals("http/3", result.negotiatedProtocol)
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_2),
            selector.selectAttemptOrder(DohService.CLOUDFLARE_DOH_POINT, order),
        )

        // 非 Cloudflare 端点不受 CF IPv4 段校验限制
        DohService.verifyCloudflareConnectedIp(DohService.DNSSB_DOH_POINT, "185.222.222.222")
        try {
            DohService.verifyCloudflareConnectedIp(DohService.CLOUDFLARE_DOH_POINT, null)
            fail("Expected CloudflareDohIpRejectedException for unresolved connected IP")
        } catch (_: CloudflareDohIpRejectedException) {
            // expected
        }
    }

    @Test
    fun `dohCronetEnginePool bounds pinned engines, defers shutdown until released, and cleans slot dirs`() {
        val tempRoot = Files.createTempDirectory("doh-cronet-pool-test").toFile()
        try {
            val staleDir = File(tempRoot, "cronet_doh_pin_legacy_dead").apply { mkdirs() }
            val createdEngines = mutableListOf<FakeDohCronetEngine>()
            val allocatedDirs = mutableListOf<File?>()
            val allocator = DohCronetStorageAllocator(tempRoot)
            val pool = DohCronetEnginePool(
                maxPinnedEngines = 2,
                engineFactory = { _, _, dir ->
                    allocatedDirs.add(dir)
                    FakeDohCronetEngine(ByteArray(0), 200, "h3").also { createdEngines.add(it) }
                },
                storageAllocator = allocator,
                shutdownExecutor = { task -> task.run() },
            )

            // 首次分配固定 IP 引擎应清理遗留目录
            val m1 = pool.acquire("cloudflare-dns.com", "104.16.248.249")!!
            assertFalse(staleDir.exists())
            assertTrue(allocatedDirs[0]!!.isDirectory)

            // 2 个 IP 交替访问命中 LRU 缓存，不重建、不淘汰
            val m2 = pool.acquire("cloudflare-dns.com", "104.16.249.249")!!
            val m1Again = pool.acquire("cloudflare-dns.com", "104.16.248.249")!!
            assertEquals(2, createdEngines.size)
            assertTrue(m1.engine === m1Again.engine)
            m1Again.release()
            m1.release()

            // m2 仍在途（inFlight == 1），新来 IP3 触发 LRU 淘汰 m2（最近使用的是 m1）
            val m3 = pool.acquire("cloudflare-dns.com", "104.18.42.239")!!
            assertEquals(3, createdEngines.size)
            // m2 仍被持有，绝不能提前 shutdown 或删目录
            assertEquals(0, createdEngines[1].shutdownCount)
            assertTrue(allocatedDirs[1]!!.exists())

            // m2 子请求额外持有计数，直到全部释放才 shutdown 并清理目录
            m2.retainHeld()
            m2.release()
            assertEquals(0, createdEngines[1].shutdownCount)
            m2.release()
            assertEquals(1, createdEngines[1].shutdownCount)
            assertFalse(allocatedDirs[1]!!.exists())

            m3.release()
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
