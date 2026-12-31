package ceui.pixiv.db

import android.content.Context
import ceui.lisa.database.AppDatabase
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

/** Local history references and the account-specific part of a work snapshot. */
@Singleton
class LocalHistoryMetadata @Inject constructor(private val store: WorkMetadataStore) {
    internal fun record(
        db: AppDatabase,
        row: HistoryRecord,
        operation: HistoryOperation?,
        keepExistingOnTie: Boolean = false,
    ): Boolean = db.runInTransaction<Boolean> {
        val dao = db.localHistoryDao()
        val split = if (row.metadataRevision == null) split(row.targetType, row.targetId, row.payload) else null
        if (split == null || (row.title == null && split.title == null)) {
            dao.record(row, operation, keepExistingOnTie)
        } else {
            val (key, shared, viewerState, title) = split
            val owners = buildSet {
                add("history:row:${row.viewerUid}:${row.targetType}")
                if (operation != null) add("history:operation:${operation.viewerUid}:${operation.operationId}")
            }
            val revision = storeSnapshot(key, shared, owners)
            if (revision == null) {
                dao.record(row, operation, keepExistingOnTie)
            } else {
                dao.record(
                    row.copy(title = row.title ?: title, payload = "", metadataRevision = revision, metadataViewerState = viewerState),
                    operation?.copy(payload = viewerState ?: "{}", metadataRevision = revision),
                    keepExistingOnTie,
                )
            }
        }
    }

    internal fun applyCloudDetails(
        db: AppDatabase,
        uid: Long,
        generation: String,
        observedThrough: Long,
        details: List<HistoryCloudDetail>,
    ): Int = db.runInTransaction<Int> {
        val staged = details.map { detail ->
            val split = split(detail.targetType, detail.targetId, detail.payload) ?: return@map detail
            val revision = storeSnapshot(split.key, split.shared, setOf("history:cloud:$uid:${detail.targetType}"))
            if (revision == null) detail else detail.copy(
                payload = "", metadataRevision = revision, metadataViewerState = split.viewerState,
            )
        }
        db.cloudHistoryDao().applyDetails(uid, generation, observedThrough, staged)
    }

    internal fun storeWorkMeta(operation: HistoryOperation, payload: String): String? {
        val key = key(operation.targetType, operation.targetId) ?: return null
        return storeSnapshot(key, payload, setOf("history:work-meta:${operation.viewerUid}:${operation.operationId}"))
    }

    private fun storeSnapshot(key: WorkMetadataKey, json: String, owners: Set<String>): String? =
        try {
            store.putSnapshot(key, json, owners).revision
        } catch (error: Exception) {
            Timber.w(error, "Could not store local history snapshot")
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Local history snapshot codec unavailable")
            null
        }

    internal fun restore(rows: List<HistoryRecord>): List<HistoryRecord> {
        val refs = rows.mapNotNullTo(linkedSetOf()) { reference(it.targetType, it.targetId, it.metadataRevision) }
        if (refs.isEmpty()) return rows
        val values = store.readAll(refs)
        return rows.map { row ->
            val ref = reference(row.targetType, row.targetId, row.metadataRevision)
            val shared = ref?.let(values::get)
            if (shared == null) row else row.copy(
                payload = combine(shared, row.metadataViewerState), metadataRevision = null, metadataViewerState = null,
            )
        }
    }

    internal fun restoreForBackup(rows: List<HistoryRecord>): List<HistoryRecord> =
        restore(rows).also { restored ->
            check(restored.none { it.metadataRevision != null }) { "Missing local history snapshot during backup" }
        }

    internal fun operationPayload(operation: HistoryOperation): String? {
        if (operation.metadataRevision == null) return operation.payload
        return combine(requirePayload(operation.targetType, operation.targetId, operation.metadataRevision), operation.payload)
    }

    internal fun workMetaPayload(task: HistoryWorkMetaTask): String =
        task.metadataRevision?.let { requirePayload(task.targetType, task.targetId, it) } ?: task.payload

    private fun requirePayload(type: String?, id: Long?, revision: String): String {
        val ref = checkNotNull(reference(type, id, revision))
        return checkNotNull(store.read(ref.key, ref.revision)) { "Missing local history snapshot" }
    }

    internal fun reconcilePins(db: AppDatabase, checkActive: () -> Unit = {}) {
        var after: WorkMetadataStore.Pin? = null
        while (true) {
            checkActive()
            val pins = store.pins("history:", after, 64)
            if (pins.isEmpty()) return
            // Match the lock order of publishing a new history reference. A Room rollback can
            // leave a spare pin, but maintenance must not observe a pin before its row commits.
            db.runInTransaction {
                val dao = db.localHistoryDao()
                store.release(pins.filterNot { isHeld(dao, it) })
            }
            after = pins.last()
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
