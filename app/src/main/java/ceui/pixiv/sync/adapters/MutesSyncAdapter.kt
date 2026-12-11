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
                        deleteFallbackByKey(dao, key)?.let { if (it) dbChanged = true }
                    }
                }
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, MuteSyncPayload::class.java) ?: continue
            when (payload.kind) {
                KIND_TAG -> {
                    val name = payload.name?.trim().orEmpty()
                    if (name.isEmpty()) continue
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
                            type = Params.MUTE_TAG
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
        private const val KIND_USER = "user"
        private const val KIND_ILLUST = "illust"
        private const val KIND_NOVEL = "novel"
        private const val KIND_AI_EXEMPT = "ai_exempt"
        private const val KIND_AI_TAG = "ai_tag"

        private const val PREFIX_TAG = "tag:"
        private const val PREFIX_REGEX = "regex:"
        private const val PREFIX_USER = "user:"
        private const val PREFIX_ILLUST = "illust:"
        private const val PREFIX_NOVEL = "novel:"
        private const val PREFIX_AI_EXEMPT = "ai_exempt:"
        private const val PREFIX_AI_TAG = "ai_tag:"

        fun tagKey(name: String, isRegex: Boolean): String =
            if (isRegex) "$PREFIX_REGEX$name" else "$PREFIX_TAG${name.trim().lowercase(Locale.ROOT)}"

        fun userKey(userId: Long): String = "$PREFIX_USER$userId"

        fun illustKey(illustId: Long): String = "$PREFIX_ILLUST$illustId"

        fun novelKey(novelId: Long): String = "$PREFIX_NOVEL$novelId"

        fun aiExemptKey(userId: Long): String = "$PREFIX_AI_EXEMPT$userId"

        fun aiTagKey(tag: String): String = "$PREFIX_AI_TAG${tag.trim().lowercase(Locale.ROOT)}"

        fun encodeMuteEntity(entity: MuteEntity): SyncRecord? {
            return when (entity.type) {
                Params.MUTE_TAG -> {
                    val bean = CloudSyncJson.fromJsonOrNull(entity.tagJson, TagsBean::class.java) ?: return null
                    val name = bean.name?.trim().orEmpty()
                    if (name.isEmpty()) return null
                    val isRegex = bean.filter_mode == 1
                    val key = tagKey(name, isRegex)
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
                        entityKey = key,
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
            Params.MUTE_TAG -> {
                val bean = CloudSyncJson.fromJsonOrNull(entity.tagJson, TagsBean::class.java)
                val name = bean?.name?.trim().orEmpty()
                if (name.isEmpty()) null else tagKey(name, bean?.filter_mode == 1)
            }
            Params.MUTE_USER -> if (entity.id > 0L) userKey(entity.id) else null
            Params.MUTE_ILLUST -> if (entity.id > 0L) illustKey(entity.id) else null
            Params.MUTE_NOVEL -> if (entity.id > 0L) novelKey(entity.id) else null
            else -> null
        }
    }
}
