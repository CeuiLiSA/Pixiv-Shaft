package ceui.lisa.http

import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class CloudflareDohIpRejectedException(message: String) : UnknownHostException(message)

internal object DohCloudflareConnection {

    const val CLOUDFLARE_DOH_HOST = "cloudflare-dns.com"

    @JvmStatic
    fun isCloudflareDohHost(hostname: String?): Boolean =
        hostname != null && hostname.trim().lowercase(Locale.ROOT) == CLOUDFLARE_DOH_HOST

    @JvmStatic
    fun isCloudflareDohEndpoint(endpointUrl: String?): Boolean =
        endpointUrl?.trim()?.toHttpUrlOrNull()?.host?.let(::isCloudflareDohHost) == true

    /**
     * 解析 cloudflare-dns.com 自身连接地址：
     * - 存在有效 CF 优选 IPv4 时直接使用该 IP，跳过系统 DNS；
     * - 否则走系统 DNS，且仅接受落在 Cloudflare 公布 IPv4 段内的 IPv4；
     * - 系统 DNS 无有效地址或解析失败时，回退到内置 Cloudflare IPv4 候选；
     * - 内置候选也全部无效时抛出 [CloudflareDohIpRejectedException]。
     */
    @JvmStatic
    @JvmOverloads
    fun resolveIpv4s(
        hostname: String = CLOUDFLARE_DOH_HOST,
        preferredIpv4: String? = CfPreferredEdgeStore.activeIpv4OrNull(),
        systemLookup: (String) -> List<InetAddress> = { Dns.SYSTEM.lookup(it) },
    ): List<InetAddress> {
        val preferred = preferredIpv4?.takeIf { CloudflareIpv4Ranges.isCloudflareIpv4(it) }
        if (preferred != null) {
            val pinned = CloudflareIpv4Ranges.toInetAddress(hostname, preferred)
            if (pinned != null) return listOf(pinned)
        }
        val resolved = try {
            systemLookup(hostname)
        } catch (_: UnknownHostException) {
            emptyList()
        }
        val valid = resolved
            .filterIsInstance<Inet4Address>()
            .filter { CloudflareIpv4Ranges.isCloudflareIpv4(it.hostAddress) }
            .distinctBy { it.hostAddress }
        if (valid.isNotEmpty()) {
            return valid
        }
        val fallback = CronetEdgeRouter.DEFAULT_EDGE_IPS
            .filter { CloudflareIpv4Ranges.isCloudflareIpv4(it) }
            .distinct()
            .mapNotNull { CloudflareIpv4Ranges.toInetAddress(hostname, it) }
        if (fallback.isNotEmpty()) {
            return fallback
        }
        throw CloudflareDohIpRejectedException(
            "No Cloudflare IPv4 address resolved for $hostname"
        )
    }

    @JvmField
    val okHttpDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            if (isCloudflareDohHost(hostname)) {
                resolveIpv4s(hostname)
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
    }

    internal fun isCloudflareDohIpRejection(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is CloudflareDohIpRejectedException) return true
            cur = cur.cause
            depth++
        }
        return false
    }
}
