package ceui.lisa.http

import java.util.Locale

/**
 * Cloudflare 已公开的 IPv4 CIDR 网段（https://www.cloudflare.com/ips-v4）及主机名校验工具。
 *
 * 全仓唯一事实源：网络诊断与「CF 优选域名 / IP」共用此表，避免多处各自维护漂移。
 */
object CloudflareIpv4Ranges {

    val CIDRS: List<String> = listOf(
        "173.245.48.0/20",
        "103.21.244.0/22",
        "103.22.200.0/22",
        "103.31.4.0/22",
        "141.101.64.0/18",
        "108.162.192.0/18",
        "190.93.240.0/20",
        "188.114.96.0/20",
        "197.234.240.0/22",
        "198.41.128.0/17",
        "162.158.0.0/15",
        "104.16.0.0/13",
        "104.24.0.0/14",
        "172.64.0.0/13",
        "131.0.72.0/22",
    )

    private val parsedCidrs: List<Pair<Int, Int>> = CIDRS.mapNotNull { parseCidr(it) }

    /** 判断给定字符串是否为合法 IPv4 字面量且落在 Cloudflare 已公开 IPv4 段内。 */
    @JvmStatic
    fun isCloudflareIpv4(ip: String?): Boolean {
        val ipInt = ipv4ToInt(ip) ?: return false
        return parsedCidrs.any { (netInt, mask) -> (ipInt and mask) == (netInt and mask) }
    }

    /** 通用 IPv4 CIDR 匹配（供网络诊断与本类共用，避免重复实现）。 */
    @JvmStatic
    fun isIpInCidr(ip: String?, cidr: String): Boolean {
        val ipInt = ipv4ToInt(ip) ?: return false
        val (netInt, mask) = parseCidr(cidr) ?: return false
        return (ipInt and mask) == (netInt and mask)
    }

    /**
     * 直接用 IPv4 字节构造 [java.net.InetAddress]，绝不触发任何 DNS 解析。
     */
    @JvmStatic
    fun toInetAddress(hostname: String, ipv4: String): java.net.InetAddress? {
        val ipInt = ipv4ToInt(ipv4) ?: return null
        val bytes = byteArrayOf(
            ((ipInt ushr 24) and 0xFF).toByte(),
            ((ipInt ushr 16) and 0xFF).toByte(),
            ((ipInt ushr 8) and 0xFF).toByte(),
            (ipInt and 0xFF).toByte(),
        )
        return java.net.InetAddress.getByAddress(hostname, bytes)
    }

    /** 严格校验 IPv4 字面量语法（4 段 0..255，不允许前导零）。 */
    @JvmStatic
    fun isIpv4Literal(raw: String?): Boolean = ipv4ToInt(raw) != null

    /**
     * 规范化用户输入的优选域名或 IPv4：
     * - 空白输入返回 `""`（表示清除优选配置）；
     * - 允许附带 `http://` / `https://` 与末尾斜杠，自动剥离；
     * - 返回合法 IPv4 或合法域名（小写）；语法非法返回 `null`。
     */
    @JvmStatic
    fun normalizeInput(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""

        var host = trimmed
        if (host.startsWith("https://", ignoreCase = true)) {
            host = host.substring(8)
        } else if (host.startsWith("http://", ignoreCase = true)) {
            host = host.substring(7)
        }
        host = host.trimEnd('/').trim()
        if (host.isEmpty() || host.length > 253) return null
        if (host.any { it.isWhitespace() } || '/' in host || '?' in host || '#' in host || '@' in host || ':' in host) {
            return null
        }

        if (isIpv4Literal(host)) {
            return host
        }
        // 全数字点分但不是合法 IPv4（如 999.1.1.1 或 104.16.1），直接拒绝以免被当成域名去解析。
        val labels = host.split('.')
        if (labels.size < 2) return null
        if (labels.all { label -> label.isNotEmpty() && label.all { it in '0'..'9' } }) {
            return null
        }
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.first() == '-' || label.last() == '-') return null
            if (!label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) {
                return null
            }
        }
        return host.lowercase(Locale.US)
    }

    private fun parseCidr(cidr: String): Pair<Int, Int>? {
        val parts = cidr.split('/')
        if (parts.size != 2) return null
        val prefix = parts[1].toIntOrNull() ?: return null
        if (prefix !in 0..32) return null
        val netInt = ipv4ToInt(parts[0]) ?: return null
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        return netInt to mask
    }

    internal fun ipv4ToInt(ip: String?): Int? {
        if (ip.isNullOrEmpty() || ip.length > 15) return null
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var result = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            var value = 0
            for (ch in part) {
                if (ch !in '0'..'9') return null
                value = value * 10 + (ch - '0')
            }
            if (value > 255) return null
            result = (result shl 8) or value
        }
        return result
    }
}
