package ceui.pixiv.sync.adapters

import androidx.annotation.Keep
import ceui.lisa.database.MuteEntity
import ceui.lisa.database.SearchDao
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.Local
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import ceui.pixiv.ui.common.MutedWorkStores
import dagger.Lazy
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class MuteSyncPayload(
    val kind: String = "",
    val name: String? = null,
    val translatedName: String? = null,
    val regex: Boolean? = null,
    val effective: Boolean? = null,
    /**
     * true = 白名单（type = 5），false = 黑名单（type = 0）。
     *
     * 只写 true，不写 false：黑名单行的 JSON 因此一个字节不变，老客户端对同一条规则算出的
     * payload 哈希与本机一致，不会因为凭空多了个 "allow":false 就判定内容变过、白白重推一轮。
     */
    val allow: Boolean? = null,
    val userId: Long? = null,
    val account: String? = null,
    val avatarUrl: String? = null,
    val workId: Long? = null,
    val title: String? = null,
    val authorId: Long? = null,
    val authorName: String? = null,
    val thumbUrl: String? = null,
    val tag: String? = null,
    val custom: Boolean? = null,
    val enabled: Boolean? = null,
    val createdAt: Long? = null,
)

@Singleton
class MutesSyncAdapter internal constructor(
    private val searchDaoProvider: () -> SearchDao,
    private val settingsProvider: SettingsProvider,
    private val persistSettings: (Settings) -> Unit,
    private val onLocalMutesChanged: () -> Unit,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        searchDao: Lazy<SearchDao>,
        settingsProvider: SettingsProvider,
    ) : this(
        searchDaoProvider = { searchDao.get() },
        settingsProvider = settingsProvider,
        persistSettings = { Local.setSettings(it) },
        onLocalMutesChanged = { MutedWorkStores.invalidateAll() },
    )

    override val collection: String = SyncCollections.MUTES

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val dao = searchDaoProvider()
        val out = LinkedHashMap<String, SyncRecord>()

        for (entity in dao.allMuteEntities) {
            val record = encodeMuteEntity(entity) ?: continue
            out[record.entityKey] = record
        }

        val settings = settingsProvider.current()
        if (settings != null) {
            val exemptAuthors = ArrayList(settings.aiBlockExemptAuthorIds)
            val disabledExempt = HashSet(settings.aiBlockExemptDisabledIds)
            for (uid in exemptAuthors) {
                if (uid <= 0L) continue
                val key = aiExemptKey(uid)
                val payload = MuteSyncPayload(
                    kind = KIND_AI_EXEMPT,
                    userId = uid,
                    enabled = uid !in disabledExempt,
                )
                out[key] = SyncRecord(
                    collection = collection,
                    entityKey = key,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(payload),
                )
            }

            val userAiTags = LinkedHashSet(settings.aiTagUserTags)
            val disabledAiTags = LinkedHashSet(settings.aiTagDisabledTags)
            val allAiTags = LinkedHashSet<String>().apply {
                addAll(userAiTags)
                addAll(disabledAiTags)
            }
            for (rawTag in allAiTags) {
                val trimmed = rawTag.trim()
                if (trimmed.isEmpty()) continue
                val key = aiTagKey(trimmed)
                val payload = MuteSyncPayload(
                    kind = KIND_AI_TAG,
                    tag = trimmed,
                    custom = rawTag in userAiTags,
                    enabled = rawTag !in disabledAiTags,
                )
                out[key] = SyncRecord(
                    collection = collection,
                    entityKey = key,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(payload),
                )
            }
        }

        return out.values.toList()
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val dao = searchDaoProvider()
        val settings = settingsProvider.current()
        var dbChanged = false
        var settingsChanged = false

        val existingByKey = dao.allMuteEntities
            .mapNotNull { entity -> keyOfEntity(entity)?.let { it to entity } }
            .groupBy({ it.first }, { it.second })

        // Copy-on-write working sets so we never mutate live Settings LinkedHashSets on Dispatchers.IO
        // while filter / Gson readers iterate them on Main/Default threads.
        var nextExemptAuthors: LinkedHashSet<Long>? = null
        var nextExemptDisabled: LinkedHashSet<Long>? = null
        var nextAiUserTags: LinkedHashSet<String>? = null
        var nextAiDisabledTags: LinkedHashSet<String>? = null
        fun exemptAuthors(s: Settings): LinkedHashSet<Long> =
            nextExemptAuthors ?: LinkedHashSet(s.aiBlockExemptAuthorIds).also { nextExemptAuthors = it }
        fun exemptDisabled(s: Settings): LinkedHashSet<Long> =
            nextExemptDisabled ?: LinkedHashSet(s.aiBlockExemptDisabledIds).also { nextExemptDisabled = it }
        fun aiUserTags(s: Settings): LinkedHashSet<String> =
            nextAiUserTags ?: LinkedHashSet(s.aiTagUserTags).also { nextAiUserTags = it }
        fun aiDisabledTags(s: Settings): LinkedHashSet<String> =
            nextAiDisabledTags ?: LinkedHashSet(s.aiTagDisabledTags).also { nextAiDisabledTags = it }

        for (record in records) {
            val key = record.entityKey
            if (record.deleted) {
                if (key.startsWith(PREFIX_AI_EXEMPT)) {
                    val uid = key.removePrefix(PREFIX_AI_EXEMPT).toLongOrNull() ?: continue
                    if (settings != null) {
                        val removedA = exemptAuthors(settings).remove(uid)
                        val removedB = exemptDisabled(settings).remove(uid)
                        if (removedA || removedB) settingsChanged = true
                    }
                } else if (key.startsWith(PREFIX_AI_TAG)) {
                    val norm = key.removePrefix(PREFIX_AI_TAG)
                    if (settings != null) {
                        val removedA = aiUserTags(settings).removeIf { it.trim().lowercase(Locale.ROOT) == norm }
                        val removedB = aiDisabledTags(settings).removeIf { it.trim().lowercase(Locale.ROOT) == norm }
                        if (removedA || removedB) settingsChanged = true
                    }
                } else {
                    val existingList = existingByKey[key]
                    if (!existingList.isNullOrEmpty()) {
                        for (existing in existingList) {
                            dao.deleteMuteEntity(existing)
                        }
                        dbChanged = true
                    } else {
                        // 墓碑的 key 查不到对应行时，先按作品/用户前缀走老路，再按标签 key 反查——
                        // 白名单的 allow: / allow_regex: 只有第二步认得出来，否则它的删除记录会被吞掉。
                        // 老客户端收到 allow: 开头的 key 时两步都是 null，不写库、不报错：白名单在旧
                        // 设备上默默不生效，但绝不会炸。
                        val fallback = deleteFallbackByKey(dao, key)
                        if (fallback == null) {
                            if (deleteTagRuleByKey(dao, key)) dbChanged = true
                        } else if (fallback) {
                            dbChanged = true
                        }
                    }
                }
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, MuteSyncPayload::class.java) ?: continue
            when (payload.kind) {
                KIND_TAG, KIND_TAG_ALLOW -> {
                    val name = payload.name?.trim().orEmpty()
                    if (name.isEmpty()) continue
                    val allow = payload.kind == KIND_TAG_ALLOW
                    val entityType = if (allow) Params.MUTE_TAG_ALLOW else Params.MUTE_TAG
                    val newId = name.hashCode().toLong()
                    existingByKey[key]?.forEach { existing ->
                        if (existing.id != newId) {
                            dao.deleteMuteEntity(existing)
                        }
                    }
                    val bean = TagsBean().apply {
                        this.name = name
                        this.translated_name = payload.translatedName.orEmpty()
                        this.filter_mode = if (payload.regex == true) 1 else 0
                        this.isEffective = payload.effective ?: true
                    }
                    dao.insertMuteTag(
                        MuteEntity().apply {
                            type = entityType
                            id = newId
                            tagJson = CloudSyncJson.gson.toJson(bean)
                            searchTime = payload.createdAt ?: record.updatedAt
                        },
                    )
                    dbChanged = true
                }
                KIND_USER -> {
                    val uid = payload.userId ?: key.removePrefix(PREFIX_USER).toLongOrNull() ?: continue
                    if (uid <= 0L) continue
                    val existing = existingByKey[key]?.firstOrNull()
                    val existingUser = existing?.let {
                        CloudSyncJson.fromJsonOrNull(it.tagJson, User::class.java)
                    }
                    val user = User(
                        id = uid,
                        user_id = uid,
                        name = payload.name?.takeIf { it.isNotBlank() } ?: existingUser?.name,
                        account = payload.account?.takeIf { it.isNotBlank() } ?: existingUser?.account,
                        profile_image_urls = payload.avatarUrl?.takeIf { it.isNotBlank() }?.let {
                            ImageUrls(medium = it)
                        } ?: existingUser?.profile_image_urls,
                    )
                    dao.insertMuteTag(
                        MuteEntity().apply {
                            type = Params.MUTE_USER
                            id = uid
                            tagJson = CloudSyncJson.gson.toJson(user)
                            searchTime = payload.createdAt ?: record.updatedAt
                        },
                    )
                    dbChanged = true
                }
                KIND_ILLUST -> {
                    val workId = payload.workId ?: key.removePrefix(PREFIX_ILLUST).toLongOrNull() ?: continue
                    if (workId <= 0L) continue
                    val existing = existingByKey[key]?.firstOrNull()
                    // Preserve richer local Illust JSON when already present locally.
                    val tagJson = if (existing != null && existing.tagJson.length > 32) {
                        existing.tagJson
                    } else {
                        val illust = Illust(
                            id = workId,
                            title = payload.title,
                            image_urls = payload.thumbUrl?.takeIf { it.isNotBlank() }?.let {
                                ImageUrls(medium = it, square_medium = it)
                            },
                            user = payload.authorId?.takeIf { it > 0L }?.let { authorId ->
                                User(id = authorId, user_id = authorId, name = payload.authorName)
                            },
                        )
                        CloudSyncJson.gson.toJson(illust)
                    }
                    dao.insertMuteTag(
                        MuteEntity().apply {
                            type = Params.MUTE_ILLUST
                            id = workId
                            this.tagJson = tagJson
                            searchTime = payload.createdAt ?: record.updatedAt
                        },
                    )
                    dbChanged = true
                }
                KIND_NOVEL -> {
                    val workId = payload.workId ?: key.removePrefix(PREFIX_NOVEL).toLongOrNull() ?: continue
                    if (workId <= 0L) continue
                    val existing = existingByKey[key]?.firstOrNull()
                    val tagJson = if (existing != null && existing.tagJson.length > 32) {
                        existing.tagJson
                    } else {
                        val novel = Novel(
                            id = workId,
                            title = payload.title,
                            image_urls = payload.thumbUrl?.takeIf { it.isNotBlank() }?.let {
                                ImageUrls(medium = it, square_medium = it)
                            },
                            user = payload.authorId?.takeIf { it > 0L }?.let { authorId ->
                                User(id = authorId, user_id = authorId, name = payload.authorName)
                            },
                        )
                        CloudSyncJson.gson.toJson(novel)
                    }
                    dao.insertMuteTag(
                        MuteEntity().apply {
                            type = Params.MUTE_NOVEL
                            id = workId
                            this.tagJson = tagJson
                            searchTime = payload.createdAt ?: record.updatedAt
                        },
                    )
                    dbChanged = true
                }
                KIND_AI_EXEMPT -> {
                    val uid = payload.userId ?: key.removePrefix(PREFIX_AI_EXEMPT).toLongOrNull() ?: continue
                    if (uid <= 0L || settings == null) continue
                    exemptAuthors(settings).add(uid)
                    if (payload.enabled == false) {
                        exemptDisabled(settings).add(uid)
                    } else {
                        exemptDisabled(settings).remove(uid)
                    }
                    settingsChanged = true
                }
                KIND_AI_TAG -> {
                    val tag = payload.tag?.trim().orEmpty()
                    if (tag.isEmpty() || settings == null) continue
                    val norm = tag.lowercase(Locale.ROOT)
                    aiUserTags(settings).removeIf { it.trim().lowercase(Locale.ROOT) == norm }
                    aiDisabledTags(settings).removeIf { it.trim().lowercase(Locale.ROOT) == norm }
                    if (payload.custom == true) {
                        aiUserTags(settings).add(tag)
                    }
                    if (payload.enabled == false) {
                        aiDisabledTags(settings).add(tag)
                    }
                    settingsChanged = true
                }
            }
        }

        if (settingsChanged && settings != null) {
            nextExemptAuthors?.let { settings.aiBlockExemptAuthorIds = it }
            nextExemptDisabled?.let { settings.aiBlockExemptDisabledIds = it }
            nextAiUserTags?.let { settings.aiTagUserTags = it }
            nextAiDisabledTags?.let { settings.aiTagDisabledTags = it }
            persistSettings(settings)
        }
        if (dbChanged || settingsChanged) {
            onLocalMutesChanged()
        }
    }

    override suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    ) {
        val remoteKeys = activeRemote.mapTo(HashSet()) { it.entityKey }
        val localRecords = readAllLocal()
        val deletes = localRecords
            .filter { it.entityKey !in remoteKeys && it.entityKey !in preservedOutboxKeys }
            .map { SyncRecord(collection = collection, entityKey = it.entityKey, deleted = true) }
        val upserts = activeRemote.filter { it.entityKey !in preservedOutboxKeys }
        applyRemote(deletes + upserts)
    }

    /**
     * 按同步 key 删掉一条标签规则。
     *
     * 不能靠 SQL 直接删：库里存的 id 是**原文**标签名的 hashCode，而 key 里的普通模式名字被小写
     * 折叠过，哈希对不上。所以按 key 重算一遍再比——只读标签行（[SearchDao.allMutedTags] /
     * [SearchDao.allAllowTags]），不碰作品 JSON。
     *
     * 只在 [existingByKey] 没命中时调用，属罕见路径，不值得为它加索引或缓存。
     *
     * 删**所有**同 key 的行而不是找到一条就收工：本地真有大小写不同的同名标签时它们是两行，
     * 而这个 key 在远端已经没了，留下任何一行都会让下一轮同步把它当成本地新增再推回去。
     * 遍历本来就跑完了整张标签表，多删几行不额外花钱。
     */
    private fun deleteTagRuleByKey(dao: SearchDao, key: String): Boolean {
        var removed = false
        for (entity in dao.allMutedTags + dao.allAllowTags) {
            if (keyOfEntity(entity) != key) continue
            dao.deleteMuteEntity(entity)
            removed = true
        }
        return removed
    }

    private fun deleteFallbackByKey(dao: SearchDao, key: String): Boolean? = when {
        key.startsWith(PREFIX_USER) -> key.removePrefix(PREFIX_USER).toLongOrNull()?.let { uid ->
            dao.deleteMuteEntity(
                MuteEntity().apply {
                    id = uid
                    type = Params.MUTE_USER
                }
            )
            true
        }
        key.startsWith(PREFIX_ILLUST) -> key.removePrefix(PREFIX_ILLUST).toLongOrNull()?.let { id ->
            dao.deleteMuteEntity(
                MuteEntity().apply {
                    this.id = id
                    type = Params.MUTE_ILLUST
                }
            )
            true
        }
        key.startsWith(PREFIX_NOVEL) -> key.removePrefix(PREFIX_NOVEL).toLongOrNull()?.let { id ->
            dao.deleteMuteEntity(
                MuteEntity().apply {
                    this.id = id
                    type = Params.MUTE_NOVEL
                }
            )
            true
        }
        else -> null
    }

    companion object {
        private const val KIND_TAG = "tag"

        // 白名单用独立的 kind，理由见 encodeMuteEntity 里 MUTE_TAG_ALLOW 分支的注释。
        private const val KIND_TAG_ALLOW = "tag_allow"

        private const val KIND_USER = "user"
        private const val KIND_ILLUST = "illust"
        private const val KIND_NOVEL = "novel"
        private const val KIND_AI_EXEMPT = "ai_exempt"
        private const val KIND_AI_TAG = "ai_tag"

        private const val PREFIX_TAG = "tag:"
        private const val PREFIX_REGEX = "regex:"

        // 白名单（type = 5）的 key 前缀。黑名单的 tag:/regex: 一字不动——那是老客户端的识别依据，
        // 改了等于把老版本已同步的黑名单全部当成"看不见的陌生 key"。
        private const val PREFIX_ALLOW_TAG = "allow:"
        private const val PREFIX_ALLOW_REGEX = "allow_regex:"
        private const val PREFIX_USER = "user:"
        private const val PREFIX_ILLUST = "illust:"
        private const val PREFIX_NOVEL = "novel:"
        private const val PREFIX_AI_EXEMPT = "ai_exempt:"
        private const val PREFIX_AI_TAG = "ai_tag:"

        /**
         * 标签规则的同步 key。
         *
         * [allow] 决定黑白名单：黑名单沿用 tag: / regex:（老版本认这两个前缀），白名单走 allow: /
         * allow_regex:。白名单必须独立前缀而不是加个后缀标记——key 是同步的主身份，同一个标签名
         * 在黑名单和白名单里是两条不同的规则，得有两个 key 才存得下。
         *
         * 白名单的普通模式也小写（与黑名单同口径），否则同一串名字在不同设备敲出不同大小写，
         * 就成了两个 key。
         */
        fun tagKey(name: String, isRegex: Boolean, allow: Boolean): String = when {
            allow && isRegex -> "$PREFIX_ALLOW_REGEX$name"
            allow -> "$PREFIX_ALLOW_TAG${name.trim().lowercase(Locale.ROOT)}"
            isRegex -> "$PREFIX_REGEX$name"
            else -> "$PREFIX_TAG${name.trim().lowercase(Locale.ROOT)}"
        }

        fun userKey(userId: Long): String = "$PREFIX_USER$userId"

        fun illustKey(illustId: Long): String = "$PREFIX_ILLUST$illustId"

        fun novelKey(novelId: Long): String = "$PREFIX_NOVEL$novelId"

        fun aiExemptKey(userId: Long): String = "$PREFIX_AI_EXEMPT$userId"

        fun aiTagKey(tag: String): String = "$PREFIX_AI_TAG${tag.trim().lowercase(Locale.ROOT)}"

        fun encodeMuteEntity(entity: MuteEntity): SyncRecord? {
            return when (entity.type) {
                Params.MUTE_TAG_ALLOW -> {
                    // 白名单走独立的 kind，不复用 KIND_TAG。
                    //
                    // 复用 kind 的话，老客户端认得 KIND_TAG，会拿 name 把这条白名单落成一条
                    // 黑名单——用户在网络设备上把某标签放行，同步到旧手机后它变成了屏蔽。
                    // 换成 kind 之后，老客户端的 `when (payload.kind)` 没有 else 分支，整条记录
                    // 原样跳过：白名单在旧设备上不生效（那本来就是计划书 §5.4 的预期），
                    // 但绝不会把用户的意图反转成屏蔽。
                    val bean = CloudSyncJson.fromJsonOrNull(entity.tagJson, TagsBean::class.java) ?: return null
                    val name = bean.name?.trim().orEmpty()
                    if (name.isEmpty()) return null
                    val isRegex = bean.filter_mode == 1
                    val payload = MuteSyncPayload(
                        kind = KIND_TAG_ALLOW,
                        name = name,
                        translatedName = bean.translated_name?.takeIf { it.isNotBlank() },
                        regex = isRegex,
                        allow = true,
                        effective = bean.isEffective,
                        createdAt = entity.searchTime.takeIf { it > 0L },
                    )
                    SyncRecord(
                        collection = SyncCollections.MUTES,
                        entityKey = tagKey(name, isRegex, true),
                        deleted = false,
                        updatedAt = entity.searchTime,
                        payloadJson = CloudSyncJson.toCanonicalJson(payload),
                    )
                }
                Params.MUTE_TAG -> {
                    val bean = CloudSyncJson.fromJsonOrNull(entity.tagJson, TagsBean::class.java) ?: return null
                    val name = bean.name?.trim().orEmpty()
                    if (name.isEmpty()) return null
                    val isRegex = bean.filter_mode == 1
                    val payload = MuteSyncPayload(
                        kind = KIND_TAG,
                        name = name,
                        translatedName = bean.translated_name?.takeIf { it.isNotBlank() },
                        regex = isRegex,
                        effective = bean.isEffective,
                        createdAt = entity.searchTime.takeIf { it > 0L },
                    )
                    SyncRecord(
                        collection = SyncCollections.MUTES,
                        entityKey = tagKey(name, isRegex, false),
                        deleted = false,
                        updatedAt = entity.searchTime,
                        payloadJson = CloudSyncJson.toCanonicalJson(payload),
                    )
                }
                Params.MUTE_USER -> {
                    if (entity.id <= 0L) return null
                    val user = CloudSyncJson.fromJsonOrNull(entity.tagJson, User::class.java)
                    val payload = MuteSyncPayload(
                        kind = KIND_USER,
                        userId = entity.id,
                        name = user?.name?.takeIf { it.isNotBlank() },
                        account = user?.account?.takeIf { it.isNotBlank() },
                        avatarUrl = user?.profile_image_urls?.findMaxSizeUrl(),
                        createdAt = entity.searchTime.takeIf { it > 0L },
                    )
                    SyncRecord(
                        collection = SyncCollections.MUTES,
                        entityKey = userKey(entity.id),
                        deleted = false,
                        updatedAt = entity.searchTime,
                        payloadJson = CloudSyncJson.toCanonicalJson(payload),
                    )
                }
                Params.MUTE_ILLUST -> {
                    if (entity.id <= 0L) return null
                    val illust = CloudSyncJson.fromJsonOrNull(entity.tagJson, Illust::class.java)
                    val payload = MuteSyncPayload(
                        kind = KIND_ILLUST,
                        workId = entity.id,
                        title = illust?.title?.takeIf { it.isNotBlank() },
                        authorId = illust?.user?.id?.takeIf { it > 0L },
                        authorName = illust?.user?.name?.takeIf { it.isNotBlank() },
                        thumbUrl = illust?.image_urls?.square_medium ?: illust?.image_urls?.medium,
                        createdAt = entity.searchTime.takeIf { it > 0L },
                    )
                    SyncRecord(
                        collection = SyncCollections.MUTES,
                        entityKey = illustKey(entity.id),
                        deleted = false,
                        updatedAt = entity.searchTime,
                        payloadJson = CloudSyncJson.toCanonicalJson(payload),
                    )
                }
                Params.MUTE_NOVEL -> {
                    if (entity.id <= 0L) return null
                    val novel = CloudSyncJson.fromJsonOrNull(entity.tagJson, Novel::class.java)
                    val payload = MuteSyncPayload(
                        kind = KIND_NOVEL,
                        workId = entity.id,
                        title = novel?.title?.takeIf { it.isNotBlank() },
                        authorId = novel?.user?.id?.takeIf { it > 0L },
                        authorName = novel?.user?.name?.takeIf { it.isNotBlank() },
                        thumbUrl = novel?.image_urls?.square_medium ?: novel?.image_urls?.medium,
                        createdAt = entity.searchTime.takeIf { it > 0L },
                    )
                    SyncRecord(
                        collection = SyncCollections.MUTES,
                        entityKey = novelKey(entity.id),
                        deleted = false,
                        updatedAt = entity.searchTime,
                        payloadJson = CloudSyncJson.toCanonicalJson(payload),
                    )
                }
                else -> null
            }
        }

        private fun keyOfEntity(entity: MuteEntity): String? = when (entity.type) {
            Params.MUTE_TAG, Params.MUTE_TAG_ALLOW -> {
                val bean = CloudSyncJson.fromJsonOrNull(entity.tagJson, TagsBean::class.java)
                val name = bean?.name?.trim().orEmpty()
                if (name.isEmpty()) {
                    null
                } else {
                    tagKey(name, bean?.filter_mode == 1, entity.type == Params.MUTE_TAG_ALLOW)
                }
            }
            Params.MUTE_USER -> if (entity.id > 0L) userKey(entity.id) else null
            Params.MUTE_ILLUST -> if (entity.id > 0L) illustKey(entity.id) else null
            Params.MUTE_NOVEL -> if (entity.id > 0L) novelKey(entity.id) else null
            else -> null
        }
    }
}
