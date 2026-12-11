package ceui.pixiv.sync.adapters

import android.content.Context
import androidx.annotation.Keep
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.EntityType
import ceui.pixiv.db.EntityWrapper
import ceui.pixiv.db.GeneralDao
import ceui.pixiv.db.GeneralEntity
import ceui.pixiv.db.RecordType
import ceui.pixiv.events.AppEventBus
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class WatchLaterSyncPayload(
    val kind: String = "",
    val workId: Long = 0L,
    val title: String? = null,
    val caption: String? = null,
    val authorId: Long? = null,
    val authorName: String? = null,
    val authorAvatarUrl: String? = null,
    val thumbUrl: String? = null,
    val pageCount: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val textLength: Int? = null,
    val xRestrict: Int? = null,
    val aiType: Int? = null,
    val addedAt: Long? = null,
)

@Singleton
class WatchLaterSyncAdapter internal constructor(
    private val generalDaoProvider: () -> GeneralDao,
    private val onWatchLaterChanged: (illustChanged: Boolean, novelChanged: Boolean) -> Unit,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        generalDao: Lazy<GeneralDao>,
        entityWrapper: Lazy<EntityWrapper>,
        appEventBus: Lazy<AppEventBus>,
    ) : this(
        generalDaoProvider = { generalDao.get() },
        onWatchLaterChanged = { illustChanged, novelChanged ->
            entityWrapper.get().refreshWatchLater(context)
            if (illustChanged) appEventBus.get().publishWatchLaterChanged(EntityType.ILLUST)
            if (novelChanged) appEventBus.get().publishWatchLaterChanged(EntityType.NOVEL)
        },
    )

    override val collection: String = SyncCollections.WATCH_LATER

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val dao = generalDaoProvider()
        val out = LinkedHashMap<String, SyncRecord>()

        for (entity in dao.getByRecordType(RecordType.WATCH_LATER, 0, Int.MAX_VALUE)) {
            if (entity.id <= 0L) continue
            val illust = CloudSyncJson.fromJsonOrNull(entity.json, Illust::class.java)
            val key = illustKey(entity.id)
            val payload = WatchLaterSyncPayload(
                kind = KIND_ILLUST,
                workId = entity.id,
                title = illust?.title?.takeIf { it.isNotBlank() },
                authorId = illust?.user?.id?.takeIf { it > 0L },
                authorName = illust?.user?.name?.takeIf { it.isNotBlank() },
                authorAvatarUrl = illust?.user?.profile_image_urls?.findMaxSizeUrl(),
                thumbUrl = illust?.image_urls?.medium ?: illust?.image_urls?.square_medium ?: illust?.image_urls?.large,
                pageCount = illust?.page_count?.takeIf { it > 0 },
                width = illust?.width?.takeIf { it > 0 },
                height = illust?.height?.takeIf { it > 0 },
                xRestrict = illust?.x_restrict,
                aiType = illust?.illust_ai_type?.takeIf { it > 0 },
                addedAt = entity.updatedTime.takeIf { it > 0L },
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = entity.updatedTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        for (entity in dao.getByRecordType(RecordType.WATCH_LATER_NOVEL, 0, Int.MAX_VALUE)) {
            if (entity.id <= 0L) continue
            val novel = CloudSyncJson.fromJsonOrNull(entity.json, Novel::class.java)
            val key = novelKey(entity.id)
            val payload = WatchLaterSyncPayload(
                kind = KIND_NOVEL,
                workId = entity.id,
                title = novel?.title?.takeIf { it.isNotBlank() },
                caption = novel?.caption?.take(240)?.takeIf { it.isNotBlank() },
                authorId = novel?.user?.id?.takeIf { it > 0L },
                authorName = novel?.user?.name?.takeIf { it.isNotBlank() },
                authorAvatarUrl = novel?.user?.profile_image_urls?.findMaxSizeUrl(),
                thumbUrl = novel?.image_urls?.medium ?: novel?.image_urls?.square_medium ?: novel?.image_urls?.large,
                textLength = novel?.text_length?.takeIf { it > 0 },
                xRestrict = novel?.x_restrict,
                aiType = novel?.novel_ai_type?.takeIf { it > 0 },
                addedAt = entity.updatedTime.takeIf { it > 0L },
            )
            out[key] = SyncRecord(
                collection = collection,
                entityKey = key,
                deleted = false,
                updatedAt = entity.updatedTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }

        return out.values.toList()
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val dao = generalDaoProvider()
        var illustDirty = false
        var novelDirty = false

        for (record in records) {
            val key = record.entityKey
            if (record.deleted) {
                if (key.startsWith(PREFIX_ILLUST)) {
                    val id = key.removePrefix(PREFIX_ILLUST).toLongOrNull() ?: continue
                    dao.deleteByRecordTypeAndId(RecordType.WATCH_LATER, id)
                    illustDirty = true
                } else if (key.startsWith(PREFIX_NOVEL)) {
                    val id = key.removePrefix(PREFIX_NOVEL).toLongOrNull() ?: continue
                    dao.deleteByRecordTypeAndId(RecordType.WATCH_LATER_NOVEL, id)
                    novelDirty = true
                }
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, WatchLaterSyncPayload::class.java) ?: continue
            val addedAt = payload.addedAt ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
            when (payload.kind) {
                KIND_ILLUST -> {
                    val id = payload.workId.takeIf { it > 0L }
                        ?: key.removePrefix(PREFIX_ILLUST).toLongOrNull()
                        ?: continue
                    val existing = dao.getByRecordTypeAndId(RecordType.WATCH_LATER, id)
                    val json = if (existing != null && existing.json.length > 64) {
                        existing.json
                    } else {
                        val illust = Illust(
                            id = id,
                            title = payload.title.orEmpty(),
                            width = payload.width ?: 600,
                            height = payload.height ?: 800,
                            page_count = payload.pageCount ?: 1,
                            x_restrict = payload.xRestrict ?: 0,
                            illust_ai_type = payload.aiType ?: 0,
                            visible = true,
                            image_urls = payload.thumbUrl?.takeIf { it.isNotBlank() }?.let {
                                ImageUrls(medium = it, square_medium = it, large = it)
                            },
                            user = payload.authorId?.takeIf { it > 0L }?.let { authorId ->
                                User(
                                    id = authorId,
                                    user_id = authorId,
                                    name = payload.authorName,
                                    profile_image_urls = payload.authorAvatarUrl?.takeIf { it.isNotBlank() }?.let {
                                        ImageUrls(medium = it)
                                    },
                                )
                            },
                        )
                        CloudSyncJson.gson.toJson(illust)
                    }
                    dao.insert(
                        GeneralEntity(
                            id = id,
                            json = json,
                            entityType = EntityType.ILLUST,
                            recordType = RecordType.WATCH_LATER,
                            updatedTime = addedAt,
                        ),
                    )
                    illustDirty = true
                }
                KIND_NOVEL -> {
                    val id = payload.workId.takeIf { it > 0L }
                        ?: key.removePrefix(PREFIX_NOVEL).toLongOrNull()
                        ?: continue
                    val existing = dao.getByRecordTypeAndId(RecordType.WATCH_LATER_NOVEL, id)
                    val json = if (existing != null && existing.json.length > 64) {
                        existing.json
                    } else {
                        val novel = Novel(
                            id = id,
                            title = payload.title.orEmpty(),
                            caption = payload.caption,
                            text_length = payload.textLength,
                            x_restrict = payload.xRestrict ?: 0,
                            novel_ai_type = payload.aiType ?: 0,
                            visible = true,
                            image_urls = payload.thumbUrl?.takeIf { it.isNotBlank() }?.let {
                                ImageUrls(medium = it, square_medium = it, large = it)
                            },
                            user = payload.authorId?.takeIf { it > 0L }?.let { authorId ->
                                User(
                                    id = authorId,
                                    user_id = authorId,
                                    name = payload.authorName,
                                    profile_image_urls = payload.authorAvatarUrl?.takeIf { it.isNotBlank() }?.let {
                                        ImageUrls(medium = it)
                                    },
                                )
                            },
                        )
                        CloudSyncJson.gson.toJson(novel)
                    }
                    dao.insert(
                        GeneralEntity(
                            id = id,
                            json = json,
                            entityType = EntityType.NOVEL,
                            recordType = RecordType.WATCH_LATER_NOVEL,
                            updatedTime = addedAt,
                        ),
                    )
                    novelDirty = true
                }
            }
        }

        if (illustDirty || novelDirty) {
            onWatchLaterChanged(illustDirty, novelDirty)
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
        private const val KIND_ILLUST = "illust"
        private const val KIND_NOVEL = "novel"
        private const val PREFIX_ILLUST = "illust:"
        private const val PREFIX_NOVEL = "novel:"

        fun illustKey(illustId: Long): String = "$PREFIX_ILLUST$illustId"

        fun novelKey(novelId: Long): String = "$PREFIX_NOVEL$novelId"
    }
}
