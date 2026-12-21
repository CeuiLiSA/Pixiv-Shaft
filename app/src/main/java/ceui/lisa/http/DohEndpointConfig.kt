package ceui.lisa.http

import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import com.google.gson.annotations.SerializedName
import java.util.Locale
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 单个安全 DNS（DoH）端点配置。
 * 持久化到 [Settings.dohEndpoints]，通过 Gson 序列化。
 */
data class DohEndpointItem(
    @SerializedName("id")
    val id: String = "",
    @SerializedName("name")
    val name: String = "",
    @SerializedName("url")
    val url: String = "",
    @SerializedName("enabled")
    val enabled: Boolean = true,
    @SerializedName("builtIn")
    val builtIn: Boolean = false,
    @SerializedName("alpnOrder")
    val alpnOrder: List<String>? = null,
    @SerializedName("h3TimeoutMs")
    val h3TimeoutMs: Int? = null,
)

enum class DohUrlValidationError {
    EMPTY,
    NOT_HTTPS,
    INVALID_URL,
    DUPLICATE,
}

sealed class DohUrlValidationResult {
    data class Valid(val normalizedUrl: String, val displayName: String) : DohUrlValidationResult()
    data class Invalid(val error: DohUrlValidationError) : DohUrlValidationResult()
}

/**
 * DoH 请求可用的 ALPN 协议优先级项。
 * 每个端点独立保存已启用的协议及优先级。
 */
enum class DohAlpnProtocol(val id: String, val label: String) {
    HTTP_1_1("http/1.1", "http/1.1"),
    HTTP_2("http/2", "http/2"),
    HTTP_3("http/3", "http/3");

    companion object {
        @JvmStatic
        fun fromId(raw: String?): DohAlpnProtocol? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (normalized) {
                "http/1.1", "http1.1", "http1" -> HTTP_1_1
                "http/2", "h2", "http2" -> HTTP_2
                "http/3", "h3", "http3", "quic" -> HTTP_3
                else -> null
            }
        }
    }
}

/**
 * 安全 DNS（DoH）端点列表的管理、校验、国内 DNS 识别与默认内置列表。
 */
object DohEndpointConfig {

    const val BUILTIN_CLOUDFLARE_ID = "builtin_cloudflare"
    const val BUILTIN_DNSSB_ID = "builtin_dnssb"

    @JvmField
    val ALL_ALPN_PROTOCOLS: List<DohAlpnProtocol> = listOf(
        DohAlpnProtocol.HTTP_1_1,
        DohAlpnProtocol.HTTP_2,
        DohAlpnProtocol.HTTP_3,
    )

    @JvmField
    val DEFAULT_ALPN_ORDER: List<DohAlpnProtocol> = listOf(
        DohAlpnProtocol.HTTP_1_1,
    )

    private val CLOUDFLARE_ALPN_ORDER = listOf(DohAlpnProtocol.HTTP_3)

    const val DEFAULT_H3_TIMEOUT_MS = 3500
    const val MIN_H3_TIMEOUT_MS = 500
    const val MAX_H3_TIMEOUT_MS = 10000
    const val H3_TIMEOUT_STEP_MS = 500

    val DEFAULT_ENDPOINTS: List<DohEndpointItem> = listOf(
        DohEndpointItem(
            id = BUILTIN_CLOUDFLARE_ID,
            name = "Cloudflare",
            url = DohService.CLOUDFLARE_DOH_POINT,
            enabled = true,
            builtIn = true,
            alpnOrder = CLOUDFLARE_ALPN_ORDER.map { it.id },
        ),
        DohEndpointItem(
            id = BUILTIN_DNSSB_ID,
            name = "DNS.SB",
            url = DohService.DNSSB_DOH_POINT,
            enabled = true,
            builtIn = true,
            alpnOrder = DEFAULT_ALPN_ORDER.map { it.id },
        ),
    )

    private val BUILTIN_BY_ID: Map<String, DohEndpointItem> = DEFAULT_ENDPOINTS.associateBy { it.id }

    /**
     * 规范化端点列表：
     * - 保留用户已保存的顺序与启用状态；
     * - 确保所有内置项始终存在且不可删除（[DohEndpointItem.builtIn] = true）；
     * - 过滤无效空 URL 的自定义项。
     */
    @JvmStatic
    @JvmOverloads
    fun normalize(saved: List<DohEndpointItem>?, legacyH3TimeoutMs: Int? = null): List<DohEndpointItem> {
        val defaultH3Timeout = normalizeH3TimeoutMs(legacyH3TimeoutMs)
        if (saved.isNullOrEmpty()) {
            return DEFAULT_ENDPOINTS.map { it.copy(h3TimeoutMs = defaultH3Timeout) }
        }
        val result = mutableListOf<DohEndpointItem>()
        val seenIds = HashSet<String>()
        val seenUrls = HashSet<String>()
        val builtinUrls = DEFAULT_ENDPOINTS.mapTo(HashSet()) { it.url.lowercase(Locale.ROOT) }

        for (raw in saved) {
            val builtin = BUILTIN_BY_ID[raw.id]
            if (builtin != null) {
                if (seenIds.add(builtin.id)) {
                    seenUrls.add(builtin.url.lowercase(Locale.ROOT))
                    result.add(
                        builtin.copy(
                            enabled = raw.enabled,
                            alpnOrder = getAlpnOrder(raw).map { it.id },
                            h3TimeoutMs = normalizeH3TimeoutMs(raw.h3TimeoutMs ?: defaultH3Timeout),
                        )
                    )
                }
                continue
            }
            val trimmedUrl = raw.url.trim()
            if (trimmedUrl.isEmpty() || trimmedUrl.toHttpUrlOrNull()?.isHttps != true) {
                continue
            }
            val urlKey = trimmedUrl.lowercase(Locale.ROOT)
            if (urlKey in builtinUrls || !seenUrls.add(urlKey)) continue
            val itemId = raw.id.ifBlank { UUID.randomUUID().toString() }
            if (!seenIds.add(itemId)) continue
            val displayName = raw.name.trim().ifEmpty { deriveDisplayName(trimmedUrl) }
            result.add(
                DohEndpointItem(
                    id = itemId,
                    name = displayName,
                    url = trimmedUrl,
                    enabled = raw.enabled,
                    builtIn = false,
                    alpnOrder = getAlpnOrder(raw).map { it.id },
                    h3TimeoutMs = normalizeH3TimeoutMs(raw.h3TimeoutMs ?: defaultH3Timeout),
                )
            )
        }

        // 兜底补齐缺失的内置项（如老版本升级或手动篡改配置）
        for (builtin in DEFAULT_ENDPOINTS) {
            if (seenIds.add(builtin.id)) {
                result.add(builtin.copy(h3TimeoutMs = defaultH3Timeout))
            }
        }
        return result
    }

    @JvmStatic
    @JvmOverloads
    fun getEffectiveList(settings: Settings? = Shaft.sSettings): List<DohEndpointItem> = normalize(settings?.dohEndpoints)

    @JvmStatic
    @JvmOverloads
    fun getActiveEndpoints(settings: Settings? = Shaft.sSettings): List<DohEndpointItem> =
        activeEndpointsFrom(settings?.dohEndpoints)

    @JvmStatic
    @JvmOverloads
    fun getActiveUrls(settings: Settings? = Shaft.sSettings): List<String> = getActiveUrlsFrom(settings?.dohEndpoints)

    @JvmStatic
    fun getActiveUrlsFrom(saved: List<DohEndpointItem>?): List<String> =
        activeEndpointsFrom(saved).map { it.url }

    private fun activeEndpointsFrom(saved: List<DohEndpointItem>?): List<DohEndpointItem> =
        normalize(saved).filter { it.enabled && it.url.isNotBlank() }

    /**
     * 规范化已启用的 ALPN 协议优先级列表：
     * - 保留有效且不重复的顺序，不再自动补齐未启用的协议；
     * - 为空或无有效协议时使用端点默认顺序。
     */
    @JvmStatic
    fun normalizeAlpnOrder(
        saved: List<String>?,
        defaultOrder: List<DohAlpnProtocol> = DEFAULT_ALPN_ORDER,
    ): List<DohAlpnProtocol> {
        if (saved.isNullOrEmpty()) {
            return defaultOrder
        }
        val ordered = LinkedHashSet<DohAlpnProtocol>()
        for (raw in saved) {
            val proto = DohAlpnProtocol.fromId(raw)
            if (proto != null) {
                ordered.add(proto)
            }
        }
        return if (ordered.isEmpty()) defaultOrder else ordered.toList()
    }

    fun getAlpnOrder(endpoint: DohEndpointItem): List<DohAlpnProtocol> = normalizeAlpnOrder(
        endpoint.alpnOrder,
        if (endpoint.id == BUILTIN_CLOUDFLARE_ID) CLOUDFLARE_ALPN_ORDER else DEFAULT_ALPN_ORDER,
    )

    @JvmStatic
    fun normalizeH3TimeoutMs(rawMs: Int?): Int =
        (rawMs ?: DEFAULT_H3_TIMEOUT_MS).coerceIn(MIN_H3_TIMEOUT_MS, MAX_H3_TIMEOUT_MS)

    @JvmStatic
    @JvmOverloads
    fun getEffectiveConcurrentEnabled(settings: Settings? = Shaft.sSettings): Boolean =
        settings?.isDohConcurrentEnabled ?: true

    @JvmStatic
    fun deriveDisplayName(url: String): String = url.toHttpUrlOrNull()?.host ?: url

    @JvmStatic
    @JvmOverloads
    fun validateCustomUrl(
        rawInput: String,
        existingItems: List<DohEndpointItem>,
        excludeItemId: String? = null,
    ): DohUrlValidationResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return DohUrlValidationResult.Invalid(DohUrlValidationError.EMPTY)
        }
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return DohUrlValidationResult.Invalid(DohUrlValidationError.NOT_HTTPS)
        }
        val rawHost = extractRawHost(trimmed)
        val parsed = trimmed.toHttpUrlOrNull()
        if (rawHost == null || parsed == null || !parsed.isHttps || !isValidDomainOrIp(rawHost, parsed.host)) {
            return DohUrlValidationResult.Invalid(DohUrlValidationError.INVALID_URL)
        }
        val normalized = "https://" + trimmed.substring("https://".length)
        val duplicate = existingItems.any {
            it.id != excludeItemId && it.url.equals(normalized, ignoreCase = true)
        }
        if (duplicate) {
            return DohUrlValidationResult.Invalid(DohUrlValidationError.DUPLICATE)
        }
        return DohUrlValidationResult.Valid(
            normalizedUrl = normalized,
            displayName = parsed.host,
        )
    }

    @JvmStatic
    fun createCustomItem(normalizedUrl: String, displayName: String = deriveDisplayName(normalizedUrl)): DohEndpointItem = DohEndpointItem(
        id = UUID.randomUUID().toString(),
        name = displayName,
        url = normalizedUrl,
        enabled = true,
        builtIn = false,
        h3TimeoutMs = DEFAULT_H3_TIMEOUT_MS,
    )

    @JvmStatic
    fun isDomesticDnsUrl(url: String): Boolean = DomesticDnsCatalog.isDomesticUrl(url)

    @JvmStatic
    fun findDomesticEnabledItems(items: List<DohEndpointItem>): List<DohEndpointItem> =
        items.filter { it.enabled && isDomesticDnsUrl(it.url) }

    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val DOMAIN_LABEL_REGEX = Regex("""^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$""", RegexOption.IGNORE_CASE)
    private val TLD_REGEX = Regex("""^([a-z]{2,63}|xn--[a-z0-9]{1,59})$""", RegexOption.IGNORE_CASE)

    private fun extractRawHost(httpsUrl: String): String? {
        val afterScheme = httpsUrl.substring("https://".length)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return null
        if (authority.startsWith("[")) {
            val closeIdx = authority.indexOf(']')
            if (closeIdx <= 1) return null
            val rest = authority.substring(closeIdx + 1)
            if (rest.isNotEmpty() && !rest.startsWith(":")) return null
            return authority.substring(0, closeIdx + 1)
        }
        return authority.substringBefore(':')
    }

    private fun isValidDomainOrIp(rawHost: String, parsedHost: String): Boolean {
        val ipv4Match = IPV4_REGEX.matchEntire(rawHost)
        if (ipv4Match != null) {
            return ipv4Match.groupValues.drop(1).all { octet ->
                octet.toIntOrNull()?.let { it in 0..255 } == true
            }
        }
        if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            return ':' in parsedHost
        }
        if (parsedHost.isBlank() || parsedHost.length > 253) return false
        val labels = parsedHost.split('.')
        if (labels.size < 2) return false
        if (!labels.all { DOMAIN_LABEL_REGEX.matches(it) }) return false
        return TLD_REGEX.matches(labels.last())
    }
}
