package ceui.pixiv.db

import android.content.Context
import androidx.annotation.WorkerThread
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import ceui.pixiv.workmeta.coversWorkSnapshot
import ceui.pixiv.workmeta.isShareableWorkSnapshot
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import timber.log.Timber

@Singleton
@WorkerThread
class WatchLaterRepository @Inject constructor(
    private val db: AppDatabase,
    private val store: WorkMetadataStore,
    private val downloads: DownloadMetadata,
) {
    private val dao get() = db.generalDao()

    fun save(row: GeneralEntity, fetchedAt: Long = 0) {
        val previous = db.runInTransaction<GeneralEntity?> {
            val old = dao.getByRecordTypeAndId(row.recordType, row.id)
            dao.insert(stage(row.copy(metadataRevision = null), fetchedAt = fetchedAt))
            old
        }
        afterWrite(row.recordType, row.id, previous)
    }

    internal fun applyRemote(row: GeneralEntity, suppliedFields: JsonObject) {
        val previous = db.runInTransaction<GeneralEntity?> {
            val old = dao.getByRecordTypeAndId(row.recordType, row.id)
            val stored = if (old != null && (old.metadataRevision != null || old.json.length > 64)) {
                old.copy(updatedTime = row.updatedTime)
            } else {
                stage(row, suppliedFields = suppliedFields)
            }
            dao.insert(stored)
            old
        }
        afterWrite(row.recordType, row.id, previous)
    }

    internal fun importRecord(row: GeneralEntity) {
        var updated = false
        val previous = db.runInTransaction<GeneralEntity?> {
            val old = dao.getByRecordTypeAndId(row.recordType, row.id)
            if (old == null || old.updatedTime < row.updatedTime) {
                dao.insert(stage(row.copy(metadataRevision = null)))
                updated = true
            }
            old
        }
        if (updated) afterWrite(row.recordType, row.id, previous)
    }

    fun remove(recordType: Int, id: Long) {
        val removed = db.runInTransaction<GeneralEntity?> {
            val old = dao.getByRecordTypeAndId(recordType, id)
            dao.deleteByRecordTypeAndId(recordType, id)
            old
        }
        finishPublication {
            removed?.let(::pin)?.let { releaseUnused(listOf(it)) }
        }
    }

    fun clear(recordType: Int) {
        dao.deleteAllByRecordType(recordType)
        finishPublication {
            store.forEachPinBatch(consumer(recordType), {}, ::releaseUnused)
        }
    }

    internal fun <T> readMembership(read: () -> T): T = db.runInTransaction<T> { read() }

    private fun page(recordType: Int, offset: Int, limit: Int): List<GeneralEntity> =
        dao.getByRecordType(recordType, offset, limit)

    internal fun materialize(rows: List<GeneralEntity>, requireSnapshot: Boolean = false): List<GeneralEntity> {
        val refs = rows.mapNotNullTo(linkedSetOf()) { pin(it)?.reference }
        val values = try {
            store.readAll(refs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Could not read watch later metadata")
            emptyMap()
        }
        return rows.map { row ->
            val ref = pin(row)?.reference
            val body = ref?.let(values::get)
            if (requireSnapshot && ref != null && body == null) {
                throw IOException("Missing watch later snapshot for type ${row.recordType}, ID ${row.id}")
            }
            row.copy(json = body ?: row.json, metadataRevision = null)
        }
    }

    internal fun list(recordType: Int): List<GeneralEntity> = buildList {
        var offset = 0
        while (true) {
            val rows = page(recordType, offset, PAGE_SIZE)
            addAll(materialize(rows))
            if (rows.size < PAGE_SIZE) break
            offset += rows.size
        }
    }

    /** Returns the next cursor and leaves concurrently changed or removed entries alone. */
    internal fun adoptPage(recordType: Int, after: Long, checkActive: () -> Unit): Long? {
        val rows = dao.getWatchLaterAfter(recordType, after, PAGE_SIZE)
        for (row in rows) {
            checkActive()
            val updated = db.runInTransaction<Boolean> {
                if (dao.getByRecordTypeAndId(recordType, row.id) != row) return@runInTransaction false
                val staged = stage(row)
                if (staged == row) return@runInTransaction false
                dao.insert(staged)
                true
            }
            if (updated || row.metadataRevision != null) afterWrite(recordType, row.id, row, maintenance = true)
        }
        return rows.lastOrNull()?.id
    }

    internal fun reconcilePins(checkActive: () -> Unit) {
        store.forEachPinBatch(CONSUMER_PREFIX, checkActive, ::releaseUnused)
    }

    private fun afterWrite(recordType: Int, id: Long, previous: GeneralEntity?, maintenance: Boolean = false) {
        // The portable import can have an enclosing Room transaction. Maintenance reconciles its pins.
        if (db.inTransaction()) return
        finishPublication {
            previous?.let(::pin)?.let { releaseUnused(listOf(it)) }
            val row = dao.getByRecordTypeAndId(recordType, id) ?: return
            val ref = pin(row)?.reference ?: return
            val snapshot = DownloadMetadata.HistorySnapshot(ref, row.updatedTime)
            if (maintenance) {
                if (downloads.shareSnapshot(snapshot) > 0) ManagerReactive.pokeDoneTable()
            } else {
                downloads.offerSharing(snapshot)
            }
        }
    }

    private inline fun finishPublication(work: () -> Unit) {
        try {
            work()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Watch later metadata reconciliation deferred")
        }
    }

    private fun releaseUnused(pins: List<WorkMetadataStore.Pin>) {
        db.runInTransaction {
            store.release(
                pins.filterNot { pin ->
                    val key = pin.reference.key
                    dao.getWatchLaterRevision(recordType(key.kind), key.id) == pin.reference.revision
                }
            )
        }
    }

    private fun stage(row: GeneralEntity, fetchedAt: Long = 0, suppliedFields: JsonObject? = null): GeneralEntity =
        try {
            stageSnapshot(row, fetchedAt, suppliedFields)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Could not store watch later metadata")
            row
        } catch (error: LinkageError) {
            Timber.w(error, "Watch later metadata codec unavailable")
            row
        }

    private fun stageSnapshot(row: GeneralEntity, fetchedAt: Long, suppliedFields: JsonObject?): GeneralEntity {
        val key = WorkMetadataKey(kind(row.recordType), row.id)
        val existing = pin(row)?.reference
        val candidates = store.sharedSnapshots(key)
        val refs = candidates.toMutableSet()
        if (existing != null) refs.add(existing)
        val bodies = store.readAll(refs)
        // A compact display fallback cannot prove that another snapshot preserves the original fields.
        val raw = if (existing == null) row.json else bodies[existing] ?: return row
        val body = JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject ?: return row
        if (body["id"]?.asLong != row.id) return row
        stripViewerState(body)
        val expected = suppliedFields ?: body
        val compatible = if (!body.isShareableWorkSnapshot()) {
            null
        } else {
            candidates.firstOrNull { reference ->
                if (reference == existing) return@firstOrNull false
                val value = bodies[reference] ?: return@firstOrNull false
                val candidate = JsonParser.parseString(value).asJsonObject
                candidate.isShareableWorkSnapshot() && candidate.coversWorkSnapshot(expected, localFields) &&
                    (existing == null || !expected.coversWorkSnapshot(candidate, localFields))
            }
        }
        // Remote summaries are reconstructed with display defaults. Only the supplied fields can
        // establish compatibility, and the original summary remains the source for cloud sync.
        val observation = if (existing == null && suppliedFields == null) {
            EngagementObservation.from(body, row.updatedTime, fetchedAt)
        } else {
            null
        }
        val owner = consumer(row.recordType)
        val revision = when {
            compatible != null && store.retainSharedSnapshot(compatible, owner, listOfNotNull(observation)) ->
                compatible.revision
            existing != null -> return row
            suppliedFields != null -> return row
            else -> store.putSnapshot(key, body.toString(), setOf(owner), row.updatedTime, observation).revision
        }
        val summary = if (existing != null || suppliedFields != null) row.json else compact(body, key.kind)
        return row.copy(json = summary, metadataRevision = revision)
    }

    private fun pin(row: GeneralEntity): WorkMetadataStore.Pin? = row.metadataRevision?.let { revision ->
        WorkMetadataStore.Pin(
            WorkMetadataStore.Reference(WorkMetadataKey(kind(row.recordType), row.id), revision),
            consumer(row.recordType)
        )
    }

    companion object {
        private const val PAGE_SIZE = 32
        private const val CONSUMER_PREFIX = "watch_later:"
        private val viewerFields = setOf("is_bookmarked", "is_followed", "is_muted")
        private val localFields = viewerFields + setOf("total_view", "total_bookmarks")
        private val summaryFields = setOf(
            "id", "title", "type", "image_urls", "visible", "x_restrict",
            "restrict", "sanity_level", "width", "height", "page_count", "illust_ai_type", "novel_ai_type", "text_length"
        )

        internal fun handles(recordType: Int): Boolean =
            recordType == RecordType.WATCH_LATER || recordType == RecordType.WATCH_LATER_NOVEL

        private fun kind(recordType: Int): WorkMetadataKey.Kind = when (recordType) {
            RecordType.WATCH_LATER -> WorkMetadataKey.Kind.ILLUST
            RecordType.WATCH_LATER_NOVEL -> WorkMetadataKey.Kind.NOVEL
            else -> error("Not a watch later record type: $recordType")
        }

        private fun recordType(kind: WorkMetadataKey.Kind): Int = when (kind) {
            WorkMetadataKey.Kind.ILLUST -> RecordType.WATCH_LATER
            WorkMetadataKey.Kind.NOVEL -> RecordType.WATCH_LATER_NOVEL
        }

        private fun consumer(recordType: Int) = CONSUMER_PREFIX + kind(recordType).storageName

        private fun stripViewerState(body: JsonObject) {
            viewerFields.forEach(body::remove)
            (body["user"] as? JsonObject)?.let { user -> viewerFields.forEach(user::remove) }
        }

        private fun compact(body: JsonObject, kind: WorkMetadataKey.Kind): String = JsonObject().apply {
            for (field in summaryFields) body[field]?.let { add(field, it) }
            (body["user"] as? JsonObject)?.let { original ->
                val author = JsonObject()
                for (field in listOf("id", "user_id", "name", "profile_image_urls")) {
                    original[field]?.let { author.add(field, it) }
                }
                add("user", author)
            }
            if (kind == WorkMetadataKey.Kind.NOVEL) {
                body["caption"]?.takeIf { it.isJsonPrimitive }?.let { addProperty("caption", it.asString.take(240)) }
            }
        }.toString()

        internal fun from(context: Context): WatchLaterRepository =
            EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java).watchLater()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun watchLater(): WatchLaterRepository
    }
}
