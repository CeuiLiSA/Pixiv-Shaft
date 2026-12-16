package ceui.pixiv.ui.prime

import android.content.Context
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.pixiv.session.SessionManager
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 本地自定义兴趣频道模型（按 Pixiv 账号 UID 隔离持久化，不上传频道名，仅打开时提交有序标签列表）。
 */
data class CorpusChannel(
    @SerializedName("id")
    val id: String = "",
    @SerializedName("name")
    val name: String = "",
    @SerializedName("tags")
    val tags: List<String> = emptyList(),
    @SerializedName("excludeAi")
    val excludeAi: Boolean = false,
    @SerializedName("createdAt")
    val createdAt: Long = 0L,
    @SerializedName("updatedAt")
    val updatedAt: Long = 0L,
)

/**
 * 自定义兴趣频道本地存储（Hilt 单例，原子落盘 + `StateFlow` 驱动 UI）。
 *
 * 遵守接入指南的频道边界约定：
 * - 创建、改名、编辑标签、删除与撤销均在客户端本地完成，按账号 UID 隔离；
 * - 完整保留含空格的标签（如 `Blue Archive`），去重并校验数量（1–12 个）与单标签长度（≤128 UTF-16）；
 * - 排除被屏蔽或命中风控策略的标签；打开频道时绝不上传频道名称。
 */
@Singleton
class CorpusChannelStore internal constructor(
    private val storageDir: File,
    private val uidProvider: () -> Long,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        storageDir = File(context.filesDir, DIR_NAME),
        uidProvider = { SessionManager.loggedInUid },
    )

    private val gson = Gson()
    private val mutex = Mutex()

    private var loadedUid: Long = Long.MIN_VALUE
    private val _channels = MutableStateFlow<List<CorpusChannel>>(emptyList())
    val channels: StateFlow<List<CorpusChannel>> = _channels.asStateFlow()

    companion object {
        private const val DIR_NAME = "corpus_channels"
        const val MAX_CHANNEL_NAME_CHARS = 32
        const val MAX_CHANNELS_PER_ACCOUNT = 30
        const val MAX_TAGS_PER_CHANNEL = CorpusTopicNavigation.MAX_TAGS

        internal fun createForTest(storageDir: File, uidProvider: () -> Long): CorpusChannelStore =
            CorpusChannelStore(storageDir, uidProvider)

        /** 清洗并去重标签列表：完整保留含空格标签，排除非法控制字符、超长、风控词与屏蔽标签。 */
        fun sanitizeTags(
            rawTags: List<String>,
            mutedTags: List<TagsBean> = emptyList(),
            checkRisk: Boolean = true,
        ): List<String> {
            val seen = LinkedHashSet<String>()
            for (raw in rawTags) {
                val cleaned = FirstPartyApiSupport.normalizeCorpusSelectorText(raw, checkRisk = checkRisk)
                    ?: continue
                if (mutedTags.isNotEmpty() && IllustNovelFilter.isTagNameMuted(cleaned, mutedTags)) {
                    continue
                }
                if (seen.add(cleaned) && seen.size >= MAX_TAGS_PER_CHANNEL) break
            }
            return seen.toList()
        }

        fun sanitizeName(rawName: String?): String {
            val trimmed = rawName?.trim().orEmpty()
                .filterNot { it.code < 0x20 || it.code == 0x7F }
            return if (trimmed.length > MAX_CHANNEL_NAME_CHARS) {
                trimmed.substring(0, MAX_CHANNEL_NAME_CHARS)
            } else {
                trimmed
            }
        }
    }

    /** 加载当前账号（或指定 UID）的频道列表；切号后自动替换状态流。 */
    suspend fun ensureLoaded(uid: Long = uidProvider()): List<CorpusChannel> = mutex.withLock {
        if (loadedUid == uid) return@withLock _channels.value
        val list = withContext(Dispatchers.IO) { readFromDisk(uid) }
        loadedUid = uid
        _channels.value = list
        list
    }

    suspend fun createChannel(
        rawName: String,
        rawTags: List<String>,
        excludeAi: Boolean = false,
        uid: Long = uidProvider(),
        mutedTags: List<TagsBean>? = null,
        checkRisk: Boolean = true,
    ): CorpusChannel? = mutex.withLock {
        val current = loadLocked(uid)
        if (current.size >= MAX_CHANNELS_PER_ACCOUNT) return@withLock null
        val cleanTags = sanitizeTagsLocked(rawTags, mutedTags, checkRisk)
        if (cleanTags.isEmpty()) return@withLock null
        val name = sanitizeName(rawName).ifEmpty { cleanTags.first() }
        val now = System.currentTimeMillis()
        val created = CorpusChannel(
            id = UUID.randomUUID().toString(),
            name = name,
            tags = cleanTags,
            excludeAi = excludeAi,
            createdAt = now,
            updatedAt = now,
        )
        val updated = listOf(created) + current
        saveLocked(uid, updated)
        created
    }

    suspend fun updateChannel(
        channelId: String,
        rawName: String,
        rawTags: List<String>,
        excludeAi: Boolean = false,
        uid: Long = uidProvider(),
        mutedTags: List<TagsBean>? = null,
        checkRisk: Boolean = true,
    ): CorpusChannel? = mutex.withLock {
        val current = loadLocked(uid)
        val idx = current.indexOfFirst { it.id == channelId }
        if (idx < 0) return@withLock null
        val cleanTags = sanitizeTagsLocked(rawTags, mutedTags, checkRisk)
        if (cleanTags.isEmpty()) return@withLock null
        val existing = current[idx]
        val name = sanitizeName(rawName).ifEmpty { cleanTags.first() }
        val edited = existing.copy(
            name = name,
            tags = cleanTags,
            excludeAi = excludeAi,
            updatedAt = System.currentTimeMillis(),
        )
        val updated = current.toMutableList().apply { set(idx, edited) }
        saveLocked(uid, updated)
        edited
    }

    suspend fun renameChannel(
        channelId: String,
        rawName: String,
        uid: Long = uidProvider(),
    ): CorpusChannel? = mutex.withLock {
        val current = loadLocked(uid)
        val idx = current.indexOfFirst { it.id == channelId }
        if (idx < 0) return@withLock null
        val name = sanitizeName(rawName)
        if (name.isEmpty()) return@withLock null
        val edited = current[idx].copy(name = name, updatedAt = System.currentTimeMillis())
        val updated = current.toMutableList().apply { set(idx, edited) }
        saveLocked(uid, updated)
        edited
    }

    suspend fun addTagToChannel(
        channelId: String,
        rawTag: String,
        uid: Long = uidProvider(),
        mutedTags: List<TagsBean>? = null,
        checkRisk: Boolean = true,
    ): CorpusChannel? = mutex.withLock {
        val current = loadLocked(uid)
        val idx = current.indexOfFirst { it.id == channelId }
        if (idx < 0) return@withLock null
        val existing = current[idx]
        val merged = sanitizeTagsLocked(existing.tags + rawTag, mutedTags, checkRisk)
        if (merged.isEmpty()) return@withLock null
        val edited = existing.copy(tags = merged, updatedAt = System.currentTimeMillis())
        val updated = current.toMutableList().apply { set(idx, edited) }
        saveLocked(uid, updated)
        edited
    }

    suspend fun deleteChannel(
        channelId: String,
        uid: Long = uidProvider(),
    ): Pair<Int, CorpusChannel>? = mutex.withLock {
        val current = loadLocked(uid)
        val idx = current.indexOfFirst { it.id == channelId }
        if (idx < 0) return@withLock null
        val removed = current[idx]
        val updated = current.toMutableList().apply { removeAt(idx) }
        saveLocked(uid, updated)
        idx to removed
    }

    suspend fun restoreChannel(
        channel: CorpusChannel,
        index: Int = 0,
        uid: Long = uidProvider(),
    ): Boolean = mutex.withLock {
        val current = loadLocked(uid)
        if (current.any { it.id == channel.id }) return@withLock false
        val insertAt = index.coerceIn(0, current.size)
        val updated = current.toMutableList().apply { add(insertAt, channel) }
        saveLocked(uid, updated)
        true
    }

    private suspend fun sanitizeTagsLocked(
        rawTags: List<String>,
        providedMuted: List<TagsBean>?,
        checkRisk: Boolean,
    ): List<String> = withContext(Dispatchers.IO) {
        val muted = providedMuted ?: runCatching { IllustNovelFilter.getMutedTags() }.getOrElse { emptyList() }
        sanitizeTags(rawTags, muted, checkRisk)
    }

    private suspend fun loadLocked(uid: Long): List<CorpusChannel> {
        if (loadedUid == uid) return _channels.value
        val list = withContext(Dispatchers.IO) { readFromDisk(uid) }
        loadedUid = uid
        _channels.value = list
        return list
    }

    private suspend fun saveLocked(uid: Long, list: List<CorpusChannel>) {
        withContext(Dispatchers.IO) { writeToDisk(uid, list) }
        loadedUid = uid
        _channels.value = list
    }

    private fun fileFor(uid: Long): File = File(storageDir, "uid_${uid.coerceAtLeast(0L)}.json")

    private fun readFromDisk(uid: Long): List<CorpusChannel> {
        val file = fileFor(uid)
        if (!file.exists()) return emptyList()
        return runCatching {
            val type = TypeToken.getParameterized(List::class.java, CorpusChannel::class.java).type
            val parsed: List<CorpusChannel>? = gson.fromJson(file.readText(Charsets.UTF_8), type)
            parsed.orEmpty().mapNotNull { ch ->
                val cleanTags = sanitizeTags(ch.tags, emptyList(), checkRisk = false)
                val cleanId = ch.id.trim()
                val cleanName = sanitizeName(ch.name)
                if (cleanId.isEmpty() || cleanName.isEmpty() || cleanTags.isEmpty()) {
                    null
                } else {
                    ch.copy(id = cleanId, name = cleanName, tags = cleanTags)
                }
            }
        }.onFailure {
            Timber.w(it, "CorpusChannelStore read failed for uid=%d", uid)
        }.getOrElse { emptyList() }
    }

    private fun writeToDisk(uid: Long, list: List<CorpusChannel>) {
        runCatching {
            if (!storageDir.exists()) storageDir.mkdirs()
            val target = fileFor(uid)
            val tmp = File(storageDir, "${target.name}.tmp")
            tmp.writeText(gson.toJson(list), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            Timber.w(it, "CorpusChannelStore write failed for uid=%d", uid)
        }
    }
}
