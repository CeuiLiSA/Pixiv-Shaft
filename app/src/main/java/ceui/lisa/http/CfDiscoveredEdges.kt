package ceui.lisa.http

import com.tencent.mmkv.MMKV

internal data class CfDiscoveredEdges(
    val apiIp: String?,
    val apiAtMs: Long,
    val imageIp: String?,
    val imageAtMs: Long,
    val imageAlternates: List<String> = emptyList(),
) {
    val activeImageIps: List<String> get() = listOfNotNull(imageIp) + imageAlternates.take(ACTIVE_IMAGE_COUNT - 1)
    val imageIps: List<String> get() = listOfNotNull(imageIp) + imageAlternates

    /** 原图掉速跳转的候选：所有已记录图片边缘中排除当前节点。 */
    fun recoveryImageIps(currentIp: String): List<String> = imageIps.filter { it != currentIp }

    fun needsRefresh(includeImages: Boolean, nowMs: Long): Boolean =
        !isFresh(apiIp, apiAtMs, nowMs) || (includeImages && !isFresh(imageIp, imageAtMs, nowMs))

    fun withoutApiIp(ip: String): CfDiscoveredEdges =
        if (apiIp == ip) copy(apiIp = null, apiAtMs = 0L) else this

    fun withoutImageIp(ip: String): CfDiscoveredEdges {
        if (imageIp != ip && ip !in imageAlternates) return this
        val remainingAlternates = imageAlternates.filterNot { it == ip }
        return if (imageIp == ip) {
            val promoted = remainingAlternates.firstOrNull()
            copy(
                imageIp = promoted,
                imageAtMs = if (promoted != null) imageAtMs else 0L,
                imageAlternates = if (promoted != null) remainingAlternates.drop(1) else emptyList(),
            )
        } else {
            copy(imageAlternates = remainingAlternates)
        }
    }

    private fun isEmpty(): Boolean = apiIp == null && imageIp == null && imageAlternates.isEmpty()

    private fun isFresh(ip: String?, atMs: Long, nowMs: Long): Boolean =
        ip != null && atMs > 0 && nowMs - atMs in 0 until REFRESH_MS

    companion object {
        private const val KEY = "cf_edge_discovery_routes_v1"
        private const val ACTIVE_IMAGE_COUNT = 3
        const val MAX_IMAGE_ALTERNATES = 4
        private const val REFRESH_MS = 3 * 60 * 60 * 1000L
        private val ioLock = Any()

        fun load(): CfDiscoveredEdges = synchronized(ioLock) { loadLocked() }

        fun save(record: CfDiscoveredEdges): Boolean = synchronized(ioLock) { saveLocked(record) }

        fun clear() {
            synchronized(ioLock) {
                MMKV.defaultMMKV()?.removeValueForKey(KEY)
            }
        }

        fun removeApiIp(ip: String): Boolean = synchronized(ioLock) {
            val current = loadLocked()
            val updated = current.withoutApiIp(ip)
            if (updated == current) return@synchronized false
            if (updated.isEmpty()) {
                MMKV.defaultMMKV()?.removeValueForKey(KEY)
                true
            } else {
                saveLocked(updated)
            }
        }

        fun removeImageIp(ip: String): Boolean = synchronized(ioLock) {
            val current = loadLocked()
            val updated = current.withoutImageIp(ip)
            if (updated == current) return@synchronized false
            if (updated.isEmpty()) {
                MMKV.defaultMMKV()?.removeValueForKey(KEY)
                true
            } else {
                saveLocked(updated)
            }
        }

        private fun loadLocked(): CfDiscoveredEdges {
            val fields = runCatching { MMKV.defaultMMKV()?.decodeString(KEY) }.getOrNull()
                ?.split('|').orEmpty()
            return CfDiscoveredEdges(
                fields.getOrNull(0)?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4),
                fields.getOrNull(1)?.toLongOrNull() ?: 0,
                fields.getOrNull(2)?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4),
                fields.getOrNull(3)?.toLongOrNull() ?: 0,
                fields.getOrNull(4)?.split(',').orEmpty()
                    .filter(CloudflareIpv4Ranges::isCloudflareIpv4).distinct().take(MAX_IMAGE_ALTERNATES),
            )
        }

        private fun saveLocked(record: CfDiscoveredEdges): Boolean = MMKV.defaultMMKV()?.encode(
            KEY,
            "${record.apiIp.orEmpty()}|${record.apiAtMs}|${record.imageIp.orEmpty()}|${record.imageAtMs}|" +
                record.imageAlternates.joinToString(","),
        ) == true
    }
}
