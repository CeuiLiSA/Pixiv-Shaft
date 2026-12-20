package ceui.lisa.http

import com.tencent.mmkv.MMKV

internal data class CfDiscoveredEdges(
    val apiIp: String?,
    val apiAtMs: Long,
    val imageIp: String?,
    val imageAtMs: Long,
    val imageAlternates: List<String> = emptyList(),
) {
    fun needsRefresh(includeImages: Boolean, nowMs: Long): Boolean =
        !isFresh(apiIp, apiAtMs, nowMs) || (includeImages && !isFresh(imageIp, imageAtMs, nowMs))

    private fun isFresh(ip: String?, atMs: Long, nowMs: Long): Boolean =
        ip != null && atMs > 0 && nowMs - atMs in 0 until REFRESH_MS

    companion object {
        private const val KEY = "cf_edge_discovery_routes_v1"
        private const val REFRESH_MS = 3 * 60 * 60 * 1000L

        fun load(): CfDiscoveredEdges {
            val fields = runCatching { MMKV.defaultMMKV()?.decodeString(KEY) }.getOrNull()
                ?.split('|').orEmpty()
            return CfDiscoveredEdges(
                fields.getOrNull(0)?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4),
                fields.getOrNull(1)?.toLongOrNull() ?: 0,
                fields.getOrNull(2)?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4),
                fields.getOrNull(3)?.toLongOrNull() ?: 0,
                fields.getOrNull(4)?.split(',').orEmpty()
                    .filter(CloudflareIpv4Ranges::isCloudflareIpv4).distinct().take(2),
            )
        }

        fun save(record: CfDiscoveredEdges): Boolean = MMKV.defaultMMKV()?.encode(
            KEY,
            "${record.apiIp.orEmpty()}|${record.apiAtMs}|${record.imageIp.orEmpty()}|${record.imageAtMs}|" +
                record.imageAlternates.joinToString(","),
        ) == true

        fun clear() {
            MMKV.defaultMMKV()?.removeValueForKey(KEY)
        }
    }
}
