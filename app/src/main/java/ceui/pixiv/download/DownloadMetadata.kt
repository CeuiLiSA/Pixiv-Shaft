package ceui.pixiv.download

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.LruCache
import androidx.annotation.WorkerThread
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.DownloadDao
import ceui.lisa.database.DownloadEntity
import ceui.lisa.database.DownloadIdExtractor
import ceui.lisa.utils.Params
import ceui.pixiv.download.importer.DownloadImporter
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkEngagement
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import timber.log.Timber

@Singleton
@WorkerThread
class DownloadMetadata @Inject constructor(
    private val store: WorkMetadataStore,
    private val dao: DownloadDao,
) {
    private val publications = ReentrantReadWriteLock(true)
    private val fileLocks = Array(64) { ReentrantLock() }
    private val cardMetadata = DownloadCardMetadataCache()
    private val snapshotModel = DownloadWorkSnapshot()
    private val preparationLocks = Array(32) { ReentrantLock() }
    private val preparedWorks = object : LruCache<PreparationInput, PreparedWork>(2 * 1024 * 1024) {
        override fun sizeOf(key: PreparationInput, value: PreparedWork): Int =
            key.json.length * (if (value.fields == null) 5 else 9) + value.summary.searchText.length * 2 + 256
    }
    private val sharing = Channel<HistorySnapshot>(64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val sharingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal data class HistorySnapshot(val reference: WorkMetadataStore.Reference, val observedAt: Long)

    init {
        sharingScope.launch {
            for (snapshot in sharing) {
                try {
                    if (shareSnapshot(snapshot) > 0) ManagerReactive.pokeDoneTable()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w(error, "Could not share work metadata with downloads")
                }
            }
        }
    }

    internal fun offerSharing(snapshot: HistorySnapshot) {
        sharing.trySend(snapshot)
    }

    class RecordWriteException(error: Exception) : IllegalStateException("Could not persist the completed download", error)

    fun insert(record: DownloadEntity): Boolean = persist(record, null, null)

    /** Run the file publication after the journal commit, then project the completed row. */
    @JvmOverloads
    fun publish(record: DownloadEntity, taskId: String? = null, finishWrite: Runnable): Boolean =
        persist(record, finishWrite, taskId)

    private fun persist(record: DownloadEntity, finishWrite: Runnable?, taskId: String?): Boolean = publications.read {
        val fileLock = fileLocks[(record.fileName.hashCode() and Int.MAX_VALUE) % fileLocks.size]
        fileLock.withLock {
            // A failed publication must not replace the CURRENT value used by already saved pages.
            val pending = prepareDownload(record, taskId, awaitingPublication = finishWrite != null)
            try {
                finishWrite?.run()
            } catch (error: Throwable) {
                if (pending != null) {
                    runCatching { store.forgetDownloads(listOf(pending)) }
                        .onFailure { Timber.w(it, "Could not cancel unpublished download metadata") }
                }
                throw error
            }
            if (pending != null) applyMetadataReference(record, pending)
            val observation = pending?.let { store.recordPublishedObservation(it, CONSUMER) }
            try {
                if (taskId == null) dao.insertDownload(record) else dao.finishDownloadRecord(record, taskId)
            } catch (error: Exception) {
                if (pending == null) throw RecordWriteException(error)
                Timber.w(error, "Download record remains in the metadata journal for replay")
                return@withLock false
            } finally {
                // Do not hold a Room transaction while waiting for the independent metadata writer.
                if (observation != null) {
                    runCatching { observation.join() }
                        .onFailure { Timber.w(it, "Could not update published download engagement") }
                }
            }
            if (pending != null) store.acknowledgeDownload(pending)
            true
        }
    }

    private fun prepareDownload(
        record: DownloadEntity,
        taskId: String?,
        awaitingPublication: Boolean,
    ): WorkMetadataStore.PendingDownload? {
        val json = record.illustGson?.takeIf(String::isNotBlank) ?: return null
        return try {
            val key = key(record) ?: error("Missing work ID")
            val candidates = runCatching { store.sharedSnapshots(key) }.getOrElse {
                Timber.w(it, "Could not look up a shared download snapshot")
                emptyList()
            }
            val prepared = prepareWork(key, json, candidates.isNotEmpty())
            val shared = if (candidates.isEmpty()) {
                null
            } else {
                val fields = prepared.fields ?: snapshotModel.fields(key, json)
                fields?.let { candidates.firstOrNull { ref -> readSnapshotFields(ref) == fields } }
            }
            val observation = prepared.counts?.let { EngagementObservation(it, record.downloadTime, record.metadataFetchedAt) }
            val pending = WorkMetadataStore.PendingDownload(
                key, UUID.randomUUID().toString(), record.fileName,
                record.filePath ?: error("Missing destination"), record.page, record.downloadTime, prepared.summary.searchText,
                taskId = taskId, revision = shared?.revision ?: WorkMetadataStore.CURRENT,
                publication = if (awaitingPublication) WorkMetadataStore.Publication(observation) else null,
            )
            val immediate = observation.takeUnless { awaitingPublication }
            if (prepared.payload == null) {
                store.putDownload(pending, json, prepared.summary.completeness, CONSUMER, immediate)
            } else {
                store.putDownload(pending, prepared.payload, prepared.summary.completeness, CONSUMER, immediate)
            }
        } catch (conflict: WorkMetadataStore.PendingDownloadConflict) {
            // A staged file must wait for recovery. An already published file (insert) still
            // needs a row. Replay skips a receipt older than the replacement recorded in Room.
            if (awaitingPublication) throw conflict
            null
        } catch (error: Exception) {
            Timber.w(error, "Could not separate download metadata; using the record payload")
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Download metadata codec unavailable; using the record payload")
            null
        }
    }

    private data class PreparationInput(val key: WorkMetadataKey, val json: String)

    private data class PreparedWork(
        val summary: Summary,
        val counts: WorkEngagement?,
        val fields: DownloadWorkSnapshot.Fields?,
        val payload: WorkMetadataStore.PreparedPayload?,
    )

    private fun prepareWork(key: WorkMetadataKey, json: String, compareWithShared: Boolean): PreparedWork {
        if (json.length > MAX_CACHED_JSON_CHARS) return buildPreparation(key, json, compareWithShared)
        val input = PreparationInput(key, json)
        preparedWorks.get(input)?.let { return it }

        // Pages of one work can finish together. Only a cold preparation needs the per-work lock.
        val lock = preparationLocks[(key.hashCode() and Int.MAX_VALUE) % preparationLocks.size]
        return lock.withLock {
            preparedWorks.get(input) ?: buildPreparation(key, json, compareWithShared).also {
                preparedWorks.put(input, it)
            }
        }
    }

    private fun buildPreparation(key: WorkMetadataKey, json: String, compareWithShared: Boolean): PreparedWork {
        val work = JsonParser.parseString(json).asJsonObject
        val summary = summarize(work, key.id)
        val counts = EngagementObservation.countsFrom(work)
        val fields = if (compareWithShared) snapshotModel.fields(key, json, work) else null
        // Larger payloads use the writer's existing byte admission limit before encoding.
        val payload = if (json.length <= MAX_CACHED_JSON_CHARS) store.preparePayload(json) else null
        return PreparedWork(summary, counts, fields, payload)
    }

    private fun applyMetadataReference(record: DownloadEntity, pending: WorkMetadataStore.PendingDownload) {
        record.illustId = pending.key.id
        record.metadataRevision = pending.revision
        record.metadataSearchText = pending.searchText
        record.illustGson = null
    }

    fun recoverPendingDownloads(context: Context): Int = recoverPendingDownloads(context) {}

    internal fun recoverPendingDownloads(context: Context, checkActive: () -> Unit): Int {
        var after: String? = null
        var restored = 0
        while (true) {
            checkActive()
            val batch = publications.write {
                val pending = store.pendingDownloads(after, 64)
                val records = mutableListOf<DownloadEntity>()
                val taskIds = mutableMapOf<String, String>()
                val settled = mutableListOf<WorkMetadataStore.PendingDownload>()
                for (download in pending) {
                    val published = isPublished(context, download.filePath) ?: continue
                    if (published) {
                        download.taskId?.let { taskIds[download.fileName] = it }
                        records.add(
                            DownloadEntity().apply {
                                fileName = download.fileName
                                filePath = download.filePath
                                page = download.page
                                downloadTime = download.downloadTime
                                applyMetadataReference(this, download)
                            }
                        )
                    }
                    settled.add(download)
                }
                if (records.isNotEmpty()) restored += dao.restoreDownloadRecords(records, taskIds)
                store.forgetDownloads(settled)
                pending
            }
            if (batch.size < 64) return restored
            after = batch.last().fileName
        }
    }

    // A file can have all its bytes in a MediaStore row and still be pending publication.
    private fun isPublished(context: Context, filePath: String): Boolean? {
        val uri = Uri.parse(filePath)
        val resolver = context.contentResolver
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == MediaStore.AUTHORITY) {
                val pending = resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)
                    ?.use { cursor ->
                        if (!cursor.moveToFirst()) return false
                        cursor.getInt(0) != 0
                    } ?: return null
                if (pending) return false
            }
            resolver.openInputStream(uri)?.use { it.read() != -1 }
        } catch (_: FileNotFoundException) {
            false
        } catch (error: Exception) {
            Timber.w(error, "Could not verify a journaled download destination")
            null
        }
    }

    fun read(record: DownloadEntity): String? = read(record, null)

    internal fun read(record: DownloadEntity, timing: WorkMetadataStore.ReadTiming?): String? {
        val source = readSource(record)
        return source.reference?.let { readValue(it.key, it.revision, timing) } ?: source.fallback
    }

    /** Only resolve inline values and cache hits. A caller can batch the first miss with later rows. */
    internal fun readCached(record: DownloadEntity): String? {
        val source = readSource(record)
        return if (source.reference == null) source.fallback else store.readCached(source.reference)
    }

    fun readPage(records: Collection<DownloadEntity>): Map<String, String?> = readPage(records, null)

    internal fun readPage(
        records: Collection<DownloadEntity>,
        timing: WorkMetadataStore.ReadTiming?,
        checkActive: () -> Unit = {},
    ): Map<String, String?> {
        val sources = records.associate {
            checkActive()
            it.fileName to readSource(it)
        }
        val references = sources.values.mapNotNullTo(linkedSetOf(), ReadSource::reference)
        val values = store.readAll(references, timing, checkActive = checkActive)
        return sources.mapValues { (_, source) -> source.reference?.let(values::get) ?: source.fallback }
    }

    internal fun readCardPage(
        records: Collection<DownloadEntity>,
        checkActive: () -> Unit = {},
    ): Map<String, DownloadCardMetadata?> = readPage(records, null, checkActive).mapValues { (_, json) ->
        checkActive()
        json?.let(cardMetadata::read)
    }

    private data class ReadSource(val reference: WorkMetadataStore.Reference?, val fallback: String?)

    private fun readSource(record: DownloadEntity): ReadSource {
        val legacy = record.illustGson?.takeIf(String::isNotBlank)
        if (legacy != null && !isImportStub(legacy)) return ReadSource(null, legacy)

        val revision = record.metadataRevision ?: return ReadSource(null, legacy)
        val key = key(record) ?: return ReadSource(null, legacy)
        if (revision == IMPORTED) {
            return ReadSource(
                WorkMetadataStore.Reference(key),
                legacy ?: DownloadImporter.minimalIllustGson(key.id),
            )
        }
        return ReadSource(WorkMetadataStore.Reference(key, revision), legacy)
    }

    fun insertImported(records: List<DownloadEntity>) = publications.write {
        records.forEach { it.metadataRevision = IMPORTED }
        dao.insertIgnoreAll(records)
    }

    fun enrichImported(illustId: Long, json: String, fetchedAt: Long = 0) = publications.write {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, illustId)
        val work = JsonParser.parseString(json).asJsonObject
        val summary = summarize(work, key.id)
        val now = System.currentTimeMillis()
        store.putCurrent(key, json, summary.completeness, now, CONSUMER, EngagementObservation.from(work, now, fetchedAt))
        dao.markDownloadMetadataEnriched(illustId, Params.NOVEL_KEY, summary.searchText)
    }

    /** Only called from the explicit deep-slim operation. Keep old bytes until read-back succeeds. */
    fun migrate(record: DownloadEntity): Long? = migrateBatch(listOf(record)) { throw it }.single()

    private data class MigrationSource(val id: Long, val novel: Boolean, val revision: String?, val original: String?)

    /** Reuse verification only for identical inputs in this batch. Results follow the original row order. */
    internal fun migrateBatch(records: List<DownloadEntity>, onFailure: (Exception) -> Unit): List<Long?> {
        val results = MutableList<Long?>(records.size) { null }
        val groups = records.indices.groupBy { index ->
            val row = records[index]
            MigrationSource(row.illustId, Params.NOVEL_KEY in row.fileName, row.metadataRevision, row.illustGson)
        }
        for (indices in groups.values) {
            publications.write {
                // Retain the pin through all matching updates, then let other publications proceed.
                val first = records[indices.first()]
                val original = first.illustGson?.takeIf(String::isNotBlank) ?: return@write
                val key = key(first) ?: return@write
                val searchText: String
                val snapshot: WorkMetadataStore.Snapshot
                try {
                    val payload = read(first) ?: original
                    // Unresolved imports must stay eligible for enrichment.
                    if (isImportStub(payload)) return@write
                    searchText = summarize(payload, key.id).searchText
                    snapshot = store.putSnapshot(key, payload, CONSUMER)
                    check(store.readPersisted(WorkMetadataStore.Reference(key, snapshot.revision)) == payload)
                } catch (error: Exception) {
                    onFailure(error)
                    return@write
                }

                val bytesPerRow = original.toByteArray(Charsets.UTF_8).size.toLong() -
                    snapshot.revision.length - searchText.toByteArray(Charsets.UTF_8).size
                var addedBytes = snapshot.addedBytes
                for (index in indices) {
                    val record = records[index]
                    try {
                        val detached = dao.detachDownloadMetadata(
                            record.fileName,
                            original,
                            record.downloadTime,
                            record.metadataRevision,
                            key.id,
                            DownloadDao.computeCardKey(record.fileName, key.id),
                            snapshot.revision,
                            searchText,
                        )
                        if (detached == 1) {
                            results[index] = bytesPerRow - addedBytes
                            addedBytes = 0
                        }
                    } catch (error: Exception) {
                        onFailure(error)
                    }
                }
            }
        }
        return results
    }

    fun storageUsage(cancellationSignal: CancellationSignal? = null): WorkMetadataStore.PayloadUsage =
        store.payloadUsage(CONSUMER, cancellationSignal)

    fun storedBytes(): Long = store.payloadBytes(CONSUMER)

    data class StoredReference(val illustId: Long, val novel: Boolean, val revision: String)

    data class ShareSource(val revision: String?, val inlineJson: String?, val recordedAt: Long)

    internal fun workHasDownloads(key: WorkMetadataKey): Boolean =
        dao.hasDownloadWork(key.id, Params.NOVEL_KEY, key.kind == WorkMetadataKey.Kind.NOVEL)

    internal fun engagementFor(illustIds: Set<Long>): Map<Long, WorkEngagement> =
        store.readEngagement(
            illustIds.filter { it > 0 }.mapTo(linkedSetOf()) {
                WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, it)
            }
        ).mapKeys { it.key.id }

    private fun readSnapshotFields(reference: WorkMetadataStore.Reference): DownloadWorkSnapshot.Fields? =
        readValue(reference.key, reference.revision, null)?.let { snapshotModel.fields(reference.key, it) }

    internal fun shareSnapshot(snapshot: HistorySnapshot): Int {
        val (target, observedAt) = snapshot
        val key = target.key
        if (!workHasDownloads(key)) return 0
        val payload = readValue(key, target.revision, null) ?: return 0
        val targetFields = readSnapshotFields(target) ?: return 0
        val novel = key.kind == WorkMetadataKey.Kind.NOVEL
        val sources = dao.metadataShareSources(key.id, Params.NOVEL_KEY, novel)
        val fixedSnapshots = store.sharedSnapshots(key).mapTo(hashSetOf(), WorkMetadataStore.Reference::revision)
        val compatible = sources.mapNotNull { source ->
            val raw = source.inlineJson?.takeIf { it.isNotBlank() && !isImportStub(it) }
                ?: source.revision?.let { readValue(key, resolvedRevision(it), null) }
                ?: return@mapNotNull null
            if (snapshotModel.fields(key, raw) == targetFields) source to raw else null
        }
        val targetJson = JsonParser.parseString(payload).asJsonObject
        if (compatible.isEmpty()) return 0
        return publications.write {
            // A concurrent completion can replace CURRENT after the comparison. Fixed revisions are immutable.
            val stable = compatible.filter { (source, raw) ->
                source.revision?.let(::resolvedRevision) != WorkMetadataStore.CURRENT ||
                    source.inlineJson == raw || readValue(key, WorkMetadataStore.CURRENT, null) == raw
            }
            if (stable.isEmpty()) return@write 0
            val toRepoint = stable.filterNot { (source, _) ->
                source.revision == target.revision || source.revision in fixedSnapshots
            }
            val shared = if (toRepoint.isEmpty()) {
                // The download already uses a compatible fixed revision. Keep its pin and hydrate the counts.
                WorkMetadataStore.Reference(key, requireNotNull(stable.first().first.revision))
            } else {
                target
            }
            val searchBySource = mutableMapOf<ShareSource, String>()
            val observations = buildList {
                for ((source, raw) in toRepoint) {
                    val original = JsonParser.parseString(raw).asJsonObject
                    // Shared snapshots may omit or change an older download's account or series.
                    searchBySource[source] = summarize(original, key.id).searchText
                    EngagementObservation.from(original, source.recordedAt)?.let(::add)
                }
                EngagementObservation.from(targetJson, observedAt)?.let(::add)
            }
            if (!store.retainSharedSnapshot(shared, CONSUMER, observations)) return@write 0
            val changed = dao.repointDownloadMetadata(key.id, Params.NOVEL_KEY, novel, target.revision, searchBySource)
            val candidates = toRepoint.mapNotNullTo(linkedSetOf()) { (source, _) ->
                source.revision?.let { WorkMetadataStore.Pin(WorkMetadataStore.Reference(key, resolvedRevision(it)), CONSUMER) }
            }
            candidates.add(WorkMetadataStore.Pin(shared, CONSUMER))
            releaseUnused(candidates.toList())
            changed
        }
    }

    private fun resolvedRevision(revision: String): String =
        if (revision == IMPORTED) WorkMetadataStore.CURRENT else revision

    internal fun reconcilePins(checkActive: () -> Unit = {}) {
        store.forEachPinBatch(CONSUMER, checkActive) { pins ->
            val downloads = pins.filter { it.consumer == CONSUMER }
            if (downloads.isEmpty()) return@forEachPinBatch
            publications.write { releaseUnused(downloads) }
        }
    }

    private fun releaseUnused(pins: List<WorkMetadataStore.Pin>) {
        val ids = pins.map { it.reference.key.id }.distinct()
        val held = dao.downloadMetadataReferences(ids, Params.NOVEL_KEY).mapTo(hashSetOf()) { row ->
            val kind = if (row.novel) WorkMetadataKey.Kind.NOVEL else WorkMetadataKey.Kind.ILLUST
            WorkMetadataStore.Reference(WorkMetadataKey(kind, row.illustId), resolvedRevision(row.revision))
        }
        val pending = store.pendingDownloadReferences(ids)
        store.release(pins.filterNot { it.reference in held || it.reference in pending })
    }

    fun delete(record: DownloadEntity, groupedIllustId: Long?): Unit = publications.write {
        store.cancelPendingDownloads(record.fileName, groupedIllustId)
        if (groupedIllustId == null) {
            dao.delete(record)
        } else {
            dao.deleteDoneIllust(groupedIllustId, Params.NOVEL_KEY)
        }

        val key = key(record) ?: return@write
        val novel = key.kind == WorkMetadataKey.Kind.NOVEL
        if (!dao.hasDownloadMetadataReference(key.id, Params.NOVEL_KEY, novel) &&
            store.pendingDownloadReferences(listOf(key.id)).none { it.key == key }
        ) {
            store.removeConsumer(CONSUMER, key)
        }
    }

    fun clearAll() = publications.write {
        store.cancelPendingDownloads(null)
        dao.deleteAllDownload()
        store.removeConsumer(CONSUMER)
    }

    internal fun reclaimRetiredDownloads() {
        store.reclaimRetiredFor(CONSUMER)
    }

    private fun readValue(key: WorkMetadataKey, revision: String, timing: WorkMetadataStore.ReadTiming?): String? =
        try {
            store.read(key, revision, timing)
        } catch (error: Exception) {
            Timber.w(error, "Could not read download metadata for %s", key)
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Download metadata codec unavailable")
            null
        }

    private fun key(record: DownloadEntity): WorkMetadataKey? {
        val id = record.illustId.takeIf { it > 0 }
            ?: DownloadIdExtractor.extractIllustId(record.illustGson)
        if (id <= 0) return null
        val kind = if (record.fileName.contains(Params.NOVEL_KEY)) {
            WorkMetadataKey.Kind.NOVEL
        } else {
            WorkMetadataKey.Kind.ILLUST
        }
        return WorkMetadataKey(kind, id)
    }

    private data class Summary(val searchText: String, val completeness: Int)

    private fun summarize(json: String, workId: Long): Summary =
        summarize(JsonParser.parseString(json).asJsonObject, workId)

    private fun summarize(work: JsonObject, workId: Long): Summary {
        require(work.get("id")?.asLong == workId) { "Download record and metadata use different work IDs" }
        val text = searchText(work)
        val pages = work.get("meta_pages")?.takeIf { it.isJsonArray }?.asJsonArray
        val hasOriginal = (work.get("meta_single_page") as? JsonObject)?.string("original_image_url") != null
        val completeness = when {
            work.string("title").isNullOrBlank() -> 0
            (pages != null && pages.size() > 0) || hasOriginal -> 3
            work.get("image_urls") is JsonObject -> 2
            else -> 1
        }
        return Summary(text, completeness)
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun isImportStub(json: String): Boolean =
        "\"shaft_imported\"" in json && runCatching {
            JsonParser.parseString(json).asJsonObject.get("shaft_imported")?.asBoolean == true
        }.getOrDefault(false)

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface LegacyEntryPoint {
        fun downloadMetadata(): DownloadMetadata
    }

    companion object {
        private const val IMPORTED = "imported"
        private const val CONSUMER = "downloads"
        private const val MAX_CACHED_JSON_CHARS = 64 * 1024

        @JvmStatic
        fun legacySearchText(json: String, illustId: Long): String = try {
            val element = JsonParser.parseString(json)
            if (element.isJsonObject) searchText(element.asJsonObject, includeWorkId = illustId == 0L) else ""
        } catch (_: com.google.gson.JsonParseException) {
            // 损坏的旧记录仍可按文件名和已知作品 ID 查找。
            ""
        }

        // 新旧记录共用同一份字段清单。只索引值，不复制图片链接、JSON 字段名或正文。
        private fun searchText(work: JsonObject, includeWorkId: Boolean = false): String = buildList<String> {
            fun fields(source: JsonObject?, vararg names: String) {
                if (source == null) return
                for (name in names) source[name]?.takeIf { it.isJsonPrimitive }?.asString?.let(::add)
            }
            if (includeWorkId) fields(work, "id")
            fields(
                work, "title", "type", "create_date", "width", "height", "page_count", "text_length",
                "total_view", "total_bookmarks", "total_comments"
            )
            fields(work["user"] as? JsonObject, "name", "account", "id", "user_id", "pixiv_id")
            fields(work["series"] as? JsonObject, "title", "id")
            work["tools"]?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { tool ->
                if (tool.isJsonPrimitive) add(tool.asString)
            }
            work["tags"]?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { tag ->
                fields(tag as? JsonObject, "name", "translated_name")
            }
        }.joinToString("\n")

        /** Bridge for legacy download entry points that are still static. */
        @JvmStatic
        fun from(context: Context): DownloadMetadata =
            EntryPointAccessors.fromApplication(context.applicationContext, LegacyEntryPoint::class.java)
                .downloadMetadata()
    }
}
