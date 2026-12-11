package ceui.pixiv.sync.adapters

import android.content.Context
import androidx.annotation.Keep
import ceui.lisa.database.SearchDao
import ceui.lisa.database.SearchEntity
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.db.EntityType
import ceui.pixiv.db.EntityWrapper
import ceui.pixiv.db.GeneralDao
import ceui.pixiv.db.GeneralEntity
import ceui.pixiv.db.RecordType
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class PinnedSyncPayload(
    val kind: String = "",
    val userId: Long? = null,
    val name: String? = null,
    val account: String? = null,
    val avatarUrl: String? = null,
    val keyword: String? = null,
    val searchType: Int? = null,
    val pinnedAt: Long? = null,
)

@Singleton
class PinnedSyncAdapter internal constructor(
    private val generalDaoProvider: () -> GeneralDao,
    private val searchDaoProvider: () -> SearchDao,
    private val onPinnedUsersChanged: () -> Unit,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        generalDao: Lazy<GeneralDao>,
        searchDao: Lazy<SearchDao>,
        entityWrapper: Lazy<EntityWrapper>,
    ) : this(
        generalDaoProvider = { generalDao.get() },
        searchDaoProvider = { searchDao.get() },
        onPinnedUsersChanged = { entityWrapper.get().refreshPinnedUsers(context) },
    )

    override val collection: String = SyncCollections.PINNED

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val out = LinkedHashMap<String, SyncRecord>()

        val pinnedUsers = generalDaoProvider().getByRecordType(RecordType.PINNED_USER, 0, Int.MAX_VALUE)
        for (entity in pinnedUsers) {
            if (entity.id <= 0L) continue
            val user = CloudSyncJson.fromJsonOrNull(entity.json, User::class.java)
            val key = userKey(entity.id)
            val payload = PinnedSyncPayload(
                kind = KIND_USER,
                userId = entity.id,
                name = user?.name?.takeIf { it.isNotBlank() },
                account = user?.account?.takeIf { it.isNotBlank() },
                avatarUrl = user?.profile_image_urls?.findMaxSizeUrl(),
                pinnedAt = entity.updatedTime.takeIf { it > 0L },
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = entity.updatedTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        val pinnedTags = searchDaoProvider().getAllPinned()
        for (entity in pinnedTags) {
            val keyword = entity.keyword?.trim().orEmpty()
            if (keyword.isEmpty()) continue
            val key = tagKey(entity.searchType, keyword)
            val payload = PinnedSyncPayload(
                kind = KIND_TAG,
                keyword = keyword,
                searchType = entity.searchType,
                pinnedAt = entity.searchTime.takeIf { it > 0L },
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = entity.searchTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        return out.values.toList()
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val generalDao = generalDaoProvider()
        val searchDao = searchDaoProvider()
        var pinnedUsersDirty = false

        val existingPinnedTagsByKey = searchDao.getAllPinned()
            .groupBy { tagKey(it.searchType, it.keyword.orEmpty()) }

        for (record in records) {
            val key = record.entityKey
            if (record.deleted) {
                if (key.startsWith(PREFIX_USER)) {
                    val uid = key.removePrefix(PREFIX_USER).toLongOrNull() ?: continue
                    generalDao.deleteByRecordTypeAndId(RecordType.PINNED_USER, uid)
                    pinnedUsersDirty = true
                } else if (key.startsWith(PREFIX_TAG)) {
                    existingPinnedTagsByKey[key]?.forEach { existing ->
                        existing.isPinned = false
                        existing.previewIllustsJson = null
                        searchDao.insert(existing)
                    }
                }
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, PinnedSyncPayload::class.java) ?: continue
            when (payload.kind) {
                KIND_USER -> {
                    val uid = payload.userId ?: key.removePrefix(PREFIX_USER).toLongOrNull() ?: continue
                    if (uid <= 0L) continue
                    val existing = generalDao.getByRecordTypeAndId(RecordType.PINNED_USER, uid)
                    val existingUser = existing?.let { CloudSyncJson.fromJsonOrNull(it.json, User::class.java) }
                    val mergedUser = User(
                        id = uid,
                        user_id = uid,
                        name = payload.name?.takeIf { it.isNotBlank() } ?: existingUser?.name,
                        account = payload.account?.takeIf { it.isNotBlank() } ?: existingUser?.account,
                        profile_image_urls = payload.avatarUrl?.takeIf { it.isNotBlank() }?.let {
                            ImageUrls(medium = it)
                        } ?: existingUser?.profile_image_urls,
                    )
                    generalDao.insert(
                        GeneralEntity(
                            id = uid,
                            json = CloudSyncJson.gson.toJson(mergedUser),
                            entityType = EntityType.USER,
                            recordType = RecordType.PINNED_USER,
                            updatedTime = payload.pinnedAt ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        ),
                    )
                    pinnedUsersDirty = true
                }
                KIND_TAG -> {
                    val keyword = payload.keyword?.trim().orEmpty()
                    if (keyword.isEmpty()) continue
                    val searchType = payload.searchType ?: 0
                    val localId = keyword.hashCode() + searchType
                    val variants = existingPinnedTagsByKey[key].orEmpty()
                    val existing = searchDao.findSearchEntity(localId) ?: variants.firstOrNull()
                    for (variant in variants) {
                        if (variant.id != localId && variant.isPinned) {
                            variant.isPinned = false
                            variant.previewIllustsJson = null
                            searchDao.insert(variant)
                        }
                    }
                    val entity = SearchEntity().apply {
                        id = localId
                        this.keyword = keyword
                        this.searchType = searchType
                        this.isPinned = true
                        this.searchTime = payload.pinnedAt ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                        this.previewIllustsJson = existing?.previewIllustsJson
                    }
                    searchDao.insert(entity)
                }
            }
        }

        if (pinnedUsersDirty) {
            onPinnedUsersChanged()
        }
    }

    override suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    ) {
        val remoteKeys = activeRemote.mapTo(HashSet()) { it.entityKey }
        val deletes = readAllLocal()
            .filter { it.entityKey !in remoteKeys && it.entityKey !in preservedOutboxKeys }
            .map { SyncRecord(collection = collection, entityKey = it.entityKey, deleted = true) }
        val upserts = activeRemote.filter { it.entityKey !in preservedOutboxKeys }
        applyRemote(deletes + upserts)
    }

    companion object {
        private const val KIND_USER = "user"
        private const val KIND_TAG = "tag"
        private const val PREFIX_USER = "user:"
        private const val PREFIX_TAG = "tag:"
        private val MULTI_WHITESPACE = Regex("\\s+")

        fun userKey(userId: Long): String = "$PREFIX_USER$userId"

        fun tagKey(searchType: Int, keyword: String): String {
            val normalized = keyword.trim().replace(MULTI_WHITESPACE, " ").lowercase(Locale.ROOT)
            return "$PREFIX_TAG$searchType:$normalized"
        }
    }
}
