package ceui.lisa.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
            DohEndpointConfig.validateCustomUrl("https://1.0.0.1/dns-query", existing),
        )
        assertTrue(
            DohEndpointConfig.validateCustomUrl("https://[2606:4700:4700::1111]/dns-query", existing)
                is DohUrlValidationResult.Valid
        )
        // 编辑自身时应允许保留原 URL（excludeItemId 生效）
        val selfEdit = DohEndpointConfig.validateCustomUrl(
            "https://1.0.0.1/dns-query",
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
            DohEndpointItem(DohEndpointConfig.BUILTIN_CLOUDFLARE_ID, "Cloudflare", DohService.CLOUDFLARE_DOH_POINT, enabled = false, builtIn = true),
            DohEndpointItem(DohEndpointConfig.BUILTIN_DNSSB_ID, "DNS.SB", DohService.DNSSB_DOH_POINT, enabled = true, builtIn = true),
        )
        assertEquals(
            listOf("https://dns.google/dns-query", DohService.DNSSB_DOH_POINT),
            DohEndpointConfig.getActiveUrlsFrom(saved),
        )
    }

    @Test
    fun `normalizeAlpnOrder defaults to http1_1 then http2 then http3`() {
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3),
            DohEndpointConfig.normalizeAlpnOrder(null),
        )
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3),
            DohEndpointConfig.normalizeAlpnOrder(emptyList()),
        )
    }

    @Test
    fun `normalizeAlpnOrder preserves valid order, deduplicates, and fills missing`() {
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_1_1),
            DohEndpointConfig.normalizeAlpnOrder(listOf("http/3", "h2", "http/3", "unknown")),
        )
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_1_1, DohAlpnProtocol.HTTP_3),
            DohEndpointConfig.normalizeAlpnOrder(listOf("http/2")),
        )
    }

    @Test
    fun `normalizeProtocolLabel maps h3 h2 http1_1 consistently`() {
        assertEquals("http/3", DohService.normalizeProtocolLabel("h3"))
        assertEquals("http/3", DohService.normalizeProtocolLabel("h3-29"))
        assertEquals("http/3", DohService.normalizeProtocolLabel("quic/1"))
        assertEquals("http/2", DohService.normalizeProtocolLabel("h2"))
        assertEquals("http/1.1", DohService.normalizeProtocolLabel("http/1.1"))
    }

    @Test
    fun `normalizeH3TimeoutMs clamps to valid range and defaults to 3500`() {
        assertEquals(DohEndpointConfig.DEFAULT_H3_TIMEOUT_MS, DohEndpointConfig.normalizeH3TimeoutMs(null))
        assertEquals(DohEndpointConfig.MIN_H3_TIMEOUT_MS, DohEndpointConfig.normalizeH3TimeoutMs(100))
        assertEquals(DohEndpointConfig.MAX_H3_TIMEOUT_MS, DohEndpointConfig.normalizeH3TimeoutMs(60000))
        assertEquals(2000, DohEndpointConfig.normalizeH3TimeoutMs(2000))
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

        // #1 恢复成功后解除降级并记录成功路径
        selector.recordSuccess(url, "http/2", DohAlpnProtocol.HTTP_2)
        assertEquals(
            listOf(DohAlpnProtocol.HTTP_2, DohAlpnProtocol.HTTP_3, DohAlpnProtocol.HTTP_1_1),
            selector.selectAttemptOrder(url, configured),
        )
    }
}
