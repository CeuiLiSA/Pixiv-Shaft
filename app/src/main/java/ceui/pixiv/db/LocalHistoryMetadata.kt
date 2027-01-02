package ceui.pixiv.db

import android.content.Context
import ceui.lisa.database.AppDatabase
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.withoutViewerState
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal class HistorySnapshotReadException(cause: Throwable) : Exception("Cannot read queued history snapshot", cause)

/** Local history references and the account-specific part of a work snapshot. */
@Singleton
class LocalHistoryMetadata private constructor(
    private val store: WorkMetadataStore,
    private val offerSharing: (DownloadMetadata.HistorySnapshot) -> Unit,
) {
    @Inject constructor(store: WorkMetadataStore, downloads: DownloadMetadata) : this(store, downloads::offerSharing)

    internal constructor(store: WorkMetadataStore) : this(store, {})
    internal fun record(
        db: AppDatabase,
        row: HistoryRecord,
        operation: HistoryOperation?,
        keepExistingOnTie: Boolean = false,
        fetchedAt: Long = 0,
    ): Boolean {
        var accepted: DownloadMetadata.HistorySnapshot? = null
        val written = db.runInTransaction<Boolean> {
            val (staged, queued) = stageRecord(row, operation, fetchedAt)
            val recorded = db.localHistoryDao().record(staged, queued, keepExistingOnTie)
            if (recorded) accepted = sharingSnapshot(staged)
            recorded
        }
        if (!db.inTransaction()) accepted?.let(offerSharing)
        return written
    }

    private fun stageRecord(
        row: HistoryRecord,
        operation: HistoryOperation?,
        fetchedAt: Long,
    ): Pair<HistoryRecord, HistoryOperation?> {
        val split = if (row.metadataRevision == null) split(row.targetType, row.targetId, row.payload) else null
        return if (split == null || (row.title == null && split.title == null)) {
            row to operation
        } else {
            val (key, shared, viewerState, title) = split
            val owners = buildSet {
                add("history:row:${row.viewerUid}:${row.targetType}")
                if (operation != null) add("history:operation:${operation.viewerUid}:${operation.operationId}")
            }
            val revision = storeSnapshot(key, shared, owners, row.viewedAt, fetchedAt)
            if (revision == null) {
                row to operation
            } else {
                row.copy(
                    title = row.title ?: title,
                    payload = "",
                    metadataRevision = revision,
                    metadataViewerState = viewerState
                ) to operation?.copy(payload = viewerState ?: "{}", metadataRevision = revision)
            }
        }
    }

    internal fun applyCloudDetails(
        db: AppDatabase,
        uid: Long,
        generation: String,
        observedThrough: Long,
        details: List<HistoryCloudDetail>,
    ): Int {
        val accepted = mutableListOf<DownloadMetadata.HistorySnapshot>()
        val updated = db.runInTransaction<Int> {
            val staged = details.map { detail ->
                val split = split(detail.targetType, detail.targetId, detail.payload) ?: return@map detail
                val revision = storeSnapshot(
                    split.key,
                    split.shared,
                    setOf("history:cloud:$uid:${detail.targetType}"),
                    detail.viewedAt,
                    trackEngagement = false
                )
                if (revision == null) {
                    detail
                } else {
                    detail.copy(
                        payload = "",
                        metadataRevision = revision,
                        metadataViewerState = split.viewerState,
                    )
                }
            }
            val changed = db.cloudHistoryDao().applyDetails(uid, generation, observedThrough, staged)
            if (changed > 0) {
                val dao = db.localHistoryDao()
                for (detail in staged) {
                    val ref = reference(detail.targetType, detail.targetId, detail.metadataRevision) ?: continue
                    if (dao.cloudMetadataRevision(uid, detail.targetType, detail.targetId) == ref.revision) {
                        accepted.add(DownloadMetadata.HistorySnapshot(ref, detail.viewedAt))
                    }
                }
            }
            changed
        }
        if (!db.inTransaction()) accepted.forEach(offerSharing)
        return updated
    }

    internal fun prepareSharingRow(
        db: AppDatabase,
        candidate: HistorySharingRow,
        cloud: Boolean,
    ): DownloadMetadata.HistorySnapshot? {
        val row = candidate.record
        sharingSnapshot(row)?.let { return it }
        val split = split(row.targetType, row.targetId, row.payload) ?: return null
        // Older rows without a title rely on their inline payload for title and author searches.
        val searchTitle = row.title ?: split.title ?: return null
        if (!store.canStoreSnapshot(split.shared)) return null
        return db.runInTransaction<DownloadMetadata.HistorySnapshot?> {
            val dao = db.localHistoryDao()
            val ownerType = if (cloud) "cloud" else "row"
            val revision = storeSnapshot(
                split.key,
                split.shared,
                setOf("history:$ownerType:${row.viewerUid}:${row.targetType}"),
                row.viewedAt,
                keepInlineOnWriteFailure = false
            ) ?: return@runInTransaction null
            val changed = if (cloud) {
                dao.detachCloudSharingRow(
                    candidate.storageRowId, row.viewerUid, row.targetType, row.targetId,
                    row.viewedAt, row.payload, searchTitle, revision, split.viewerState
                )
            } else {
                dao.detachLocalSharingRow(
                    candidate.storageRowId, row.viewerUid, row.targetType, row.targetId,
                    row.viewedAt, row.payload, searchTitle, revision, split.viewerState
                )
            }
            if (changed == 0) {
                null
            } else {
                DownloadMetadata.HistorySnapshot(WorkMetadataStore.Reference(split.key, revision), row.viewedAt)
            }
        }
    }

    private fun sharingSnapshot(row: HistoryRecord): DownloadMetadata.HistorySnapshot? =
        reference(row.targetType, row.targetId, row.metadataRevision)?.let {
            DownloadMetadata.HistorySnapshot(it, row.viewedAt)
        }

    internal fun storeWorkMeta(operation: HistoryOperation, payload: String): String? {
        val key = key(operation.targetType, operation.targetId) ?: return null
        return storeSnapshot(key, payload, setOf("history:work-meta:${operation.viewerUid}:${operation.operationId}"))
    }

    private fun storeSnapshot(
        key: WorkMetadataKey,
        json: String,
        owners: Set<String>,
        observedAt: Long = 0,
        fetchedAt: Long = 0,
        trackEngagement: Boolean = true,
        keepInlineOnWriteFailure: Boolean = true,
    ): String? =
        try {
            val engagement = if (trackEngagement && observedAt > 0) {
                EngagementObservation.from(JsonParser.parseString(json).asJsonObject, observedAt, fetchedAt)
            } else {
                null
            }
            store.putSnapshot(key, json, owners, observedAt, engagement).revision
        } catch (error: Exception) {
            if (!keepInlineOnWriteFailure) throw error
            Timber.w(error, "Could not store local history snapshot")
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Local history snapshot codec unavailable")
            null
        }

    private val gson = Gson()

    internal fun artworkSnapshot(dao: LocalHistoryDao, uid: Long, id: Long, includeCloud: Boolean): Illust? {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, id)
        val refs = dao.artworkSnapshotRevisions(uid, id, includeCloud)
            .mapTo(linkedSetOf()) { WorkMetadataStore.Reference(key, it) }
        val snapshots = store.readAll(refs)
        return refs.firstNotNullOfOrNull { ref -> snapshots[ref]?.let { decodeArtwork(it, id) } }
            ?: dao.inlineArtworkSnapshots(uid, id, includeCloud).firstNotNullOfOrNull { decodeArtwork(it, id) }
    }

    private fun decodeArtwork(raw: String, id: Long): Illust? = try {
        gson.fromJson(raw, Illust::class.java)?.takeIf { it.id == id }?.let { artwork ->
            artwork.copy(is_bookmarked = null, is_muted = null, user = artwork.user?.withoutViewerState())
        }
    } catch (error: JsonParseException) {
        Timber.w(error, "Invalid artwork history snapshot")
        null
    }

    internal fun restore(rows: List<HistoryRecord>): List<HistoryRecord> {
        val refs = rows.mapNotNullTo(linkedSetOf()) { reference(it.targetType, it.targetId, it.metadataRevision) }
        if (refs.isEmpty()) return rows
        val values = store.readAll(refs)
        return rows.map { row ->
            val ref = reference(row.targetType, row.targetId, row.metadataRevision)
            val shared = ref?.let(values::get)
            if (shared == null) {
                row
            } else {
                row.copy(
                    payload = combine(shared, row.metadataViewerState),
                    metadataRevision = null,
                    metadataViewerState = null,
                )
            }
        }
    }

    internal fun restoreForBackup(rows: List<HistoryRecord>): List<HistoryRecord> =
        restore(rows).also { restored ->
            check(restored.none { it.metadataRevision != null }) { "Missing local history snapshot during backup" }
        }

    internal fun operationPayload(operation: HistoryOperation): String? {
        if (operation.metadataRevision == null) return operation.payload
        val shared = queuedPayload(operation.targetType, operation.targetId, operation.metadataRevision) ?: return null
        return combine(shared, operation.payload)
    }

    internal fun workMetaPayload(task: HistoryWorkMetaTask): String? =
        if (task.metadataRevision == null) {
            task.payload
        } else {
            queuedPayload(task.targetType, task.targetId, task.metadataRevision)
        }

    // Only a successful lookup without a row proves the snapshot is missing. Never use readAll
    // here: its best-effort decoding intentionally omits transient failures from the result.
    private fun queuedPayload(type: String?, id: Long?, revision: String): String? {
        val ref = checkNotNull(reference(type, id, revision))
        return try {
            store.read(ref.key, ref.revision)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw HistorySnapshotReadException(error)
        } catch (error: LinkageError) {
            throw HistorySnapshotReadException(error)
        }
    }

    internal fun reconcilePins(db: AppDatabase, checkActive: () -> Unit = {}) {
        store.forEachPinBatch("history:", checkActive) { pins ->
            // Match the lock order of publishing a history reference so the check observes its Room commit.
            db.runInTransaction {
                val dao = db.localHistoryDao()
                store.release(pins.filterNot { isHeld(dao, it) })
            }
        }
    }

    private fun isHeld(dao: LocalHistoryDao, pin: WorkMetadataStore.Pin): Boolean {
        val parts = pin.consumer.split(':', limit = 4)
        val uid = parts.getOrNull(2)?.toLongOrNull() ?: return true
        val owner = parts.getOrNull(3) ?: return true
        val (key, revision) = pin.reference
        val types = if (key.kind == WorkMetadataKey.Kind.NOVEL) listOf("novel") else listOf("illust", "manga")
        return when (parts[1]) {
            "row" -> dao.metadataRevision(uid, owner, key.id) == revision
            "cloud" -> dao.cloudMetadataRevision(uid, owner, key.id) == revision
            "operation" -> dao.hasOperationMetadata(uid, owner, revision, types, key.id)
            "work-meta" -> dao.hasWorkMetaMetadata(uid, owner, revision, types, key.id)
            else -> true
        }
    }

    private data class Split(val key: WorkMetadataKey, val shared: String, val viewerState: String?, val title: String?)

    private fun split(type: String, id: Long, payload: String): Split? {
        val key = key(type, id) ?: return null
        val raw = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return null
        if (raw["id"]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull() != key.id) return null
        val shared = (cleanHistoryUploadPayload(payload, omitViewerState = true) as? HistoryUploadPayload.Cleaned)
            ?.json ?: return null
        val viewerState = extractHistoryViewerState(raw)?.toString()
        // Leave unusual snapshots inline if splitting would lose a field or change its value.
        if (JsonParser.parseString(combine(shared, viewerState)) != raw) return null
        val title = listOfNotNull(
            raw["title"]?.takeIf { it.isJsonPrimitive }?.asString,
            raw["name"]?.takeIf { it.isJsonPrimitive }?.asString,
            (raw["user"] as? JsonObject)?.get("name")?.takeIf { it.isJsonPrimitive }?.asString,
        ).joinToString(" ").takeIf { it.isNotBlank() }
        return Split(key, shared, viewerState, title)
    }

    private fun combine(shared: String, viewerState: String?): String {
        if (viewerState == null || viewerState == "{}") return shared
        val work = JsonParser.parseString(shared).asJsonObject
        val state = JsonParser.parseString(viewerState).asJsonObject
        for ((name, value) in state.entrySet()) {
            if (name == "user") {
                val user = work["user"] as? JsonObject ?: JsonObject().also { work.add("user", it) }
                for ((field, flag) in value.asJsonObject.entrySet()) user.add(field, flag)
            } else {
                work.add(name, value)
            }
        }
        return work.toString()
    }

    private fun reference(type: String?, id: Long?, revision: String?): WorkMetadataStore.Reference? =
        if (revision == null) null else key(type, id)?.let { WorkMetadataStore.Reference(it, revision) }

    private fun key(type: String?, id: Long?): WorkMetadataKey? {
        if (id == null || id <= 0) return null
        return when (type) {
            "illust", "manga" -> WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, id)
            "novel" -> WorkMetadataKey(WorkMetadataKey.Kind.NOVEL, id)
            else -> null
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface LegacyEntryPoint {
        fun localHistoryMetadata(): LocalHistoryMetadata
    }

    companion object {
        @JvmStatic
        fun from(context: Context): LocalHistoryMetadata =
            EntryPointAccessors.fromApplication(context.applicationContext, LegacyEntryPoint::class.java)
                .localHistoryMetadata()
    }
}
