package ceui.pixiv.sync

import com.tencent.mmkv.MMKV
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 跨端云同步开关与集合范围持久化（设备本地 MMKV，不进同步载荷）。
 * 免费全量开放，所有集合默认随总开关一同开启，用户可按需单项开关。
 */
@Singleton
class CloudSyncPrefs @Inject constructor(
    private val mmkv: MMKV,
) {
    var enabled: Boolean
        get() = mmkv.decodeBool(KEY_ENABLED, false)
        set(value) {
            mmkv.encode(KEY_ENABLED, value)
        }

    fun isCollectionEnabled(collection: String): Boolean =
        mmkv.decodeBool("$KEY_COLLECTION_PREFIX$collection", true)

    fun setCollectionEnabled(collection: String, enabled: Boolean) {
        mmkv.encode("$KEY_COLLECTION_PREFIX$collection", enabled)
    }

    fun enabledCollections(): Set<String> =
        SyncCollections.ALL.filterTo(LinkedHashSet()) { isCollectionEnabled(it) }

    fun hasMigratedFromMoon(uid: Long): Boolean =
        uid > 0L && mmkv.decodeBool("$KEY_MOON_MIGRATED_PREFIX$uid", false)

    fun markMigratedFromMoon(uid: Long) {
        if (uid > 0L) mmkv.encode("$KEY_MOON_MIGRATED_PREFIX$uid", true)
    }

    private companion object {
        const val KEY_ENABLED = "cloud_sync_v2.enabled"
        const val KEY_COLLECTION_PREFIX = "cloud_sync_v2.collection."
        const val KEY_MOON_MIGRATED_PREFIX = "cloud_sync_v2.moon_migrated."
    }
}
