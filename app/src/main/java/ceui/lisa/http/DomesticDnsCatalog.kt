package ceui.lisa.http

import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 全局唯一的国内 DNS 特征清单与判定真源。
 * 供 DoH 端点保存前警告检测等场景统一复用，避免多处维护各自列表。
 */
object DomesticDnsCatalog {

    val IPS: Set<String> = setOf(
        "223.5.5.5",
        "223.6.6.6",
        "1.12.12.12",
        "120.53.53.53",
        "114.114.114.114",
        "114.114.115.115",
        "119.29.29.29",
        "180.76.76.76",
        "101.226.4.6",
        "218.30.118.6",
        "123.125.81.6",
        "140.207.198.6",
    )

    val DOMAIN_SUFFIXES: Set<String> = setOf(
        "alidns.com",
        "doh.pub",
        "dns.pub",
        "dot.pub",
        "dnspod.cn",
        "114dns.com",
        "360.cn",
        "baidudns.com",
        "rubyfish.cn",
        "tuna.tsinghua.edu.cn",
        "aliyun.com",
    )

    @JvmStatic
    fun isDomesticHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
        if (normalized in IPS) return true
        if (normalized.endsWith(".cn")) return true
        return DOMAIN_SUFFIXES.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    @JvmStatic
    fun isDomesticUrl(url: String?): Boolean {
        val host = url?.trim()?.toHttpUrlOrNull()?.host ?: return false
        return isDomesticHost(host)
    }
}
