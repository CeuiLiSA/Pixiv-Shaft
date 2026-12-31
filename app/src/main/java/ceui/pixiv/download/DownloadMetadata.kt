package ceui.pixiv.download

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import androidx.annotation.WorkerThread
import ceui.lisa.database.DownloadDao
import ceui.lisa.database.DownloadEntity
import ceui.lisa.database.DownloadIdExtractor
import ceui.lisa.utils.Params
import ceui.pixiv.download.importer.DownloadImporter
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
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@WorkerThread
class DownloadMetadata @Inject constructor(
    private val store: WorkMetadataStore,
    private val dao: DownloadDao,
) {
    private val publications = ReentrantReadWriteLock(true)
    private val fileLocks = Array(64) { ReentrantLock() }
    private val cardMetadata = DownloadCardMetadataCache()

    class RecordWriteException(error: Exception) : IllegalStateException("Could not persist the completed download", error)

    fun insert(record: DownloadEntity): Boolean = persist(record, null, null)

    /** Run the file publication after the journal commit, then project the completed row. */
    @JvmOverloads
    fun publish(record: DownloadEntity, taskId: String? = null, finishWrite: Runnable): Boolean =
        persist(record, finishWrite, taskId)

    private fun persist(record: DownloadEntity, finishWrite: Runnable?, taskId: String?): Boolean = publications.read {
        val fileLock = fileLocks[(record.fileName.hashCode() and Int.MAX_VALUE) % fileLocks.size]
        fileLock.withLock {
            val pending = prepareDownload(record, taskId)
            try {
                finishWrite?.run()
            } catch (error: Throwable) {
                if (pending != null) runCatching { store.forgetDownloads(listOf(pending)) }
                    .onFailure { Timber.w(it, "Could not cancel unpublished download metadata") }
                throw error
            }
            if (pending != null) applyMetadataReference(record, pending)
            try {
                if (taskId == null) dao.insertDownload(record) else dao.finishDownloadRecord(record, taskId)
            } catch (error: Exception) {
                if (pending == null) throw RecordWriteException(error)
                Timber.w(error, "Download record remains in the metadata journal for replay")
                return@withLock false
            }
            if (pending != null) store.acknowledgeDownload(pending)
            true
        }
    }

    private fun prepareDownload(record: DownloadEntity, taskId: String?): WorkMetadataStore.PendingDownload? {
        val json = record.illustGson?.takeIf(String::isNotBlank) ?: return null
        return try {
            val key = key(record) ?: error("Missing work ID")
            val summary = summarize(json, key.id)
            val pending = WorkMetadataStore.PendingDownload(key, UUID.randomUUID().toString(), record.fileName,
                record.filePath ?: error("Missing destination"), record.page, record.downloadTime, summary.searchText, taskId)
            store.putDownload(pending, json, summary.completeness, CONSUMER)
            pending
        } catch (error: Exception) {
            Timber.w(error, "Could not separate download metadata; using the record payload")
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Download metadata codec unavailable; using the record payload")
            null
        }
    }

    private fun applyMetadataReference(record: DownloadEntity, pending: WorkMetadataStore.PendingDownload) {
        record.illustId = pending.key.id
        record.metadataRevision = WorkMetadataStore.CURRENT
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
                        records.add(DownloadEntity().apply {
                            fileName = download.fileName
                            filePath = download.filePath
                            page = download.page
                            downloadTime = download.downloadTime
                            applyMetadataReference(this, download)
                        })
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

    fun readPage(records: Collection<DownloadEntity>): Map<String, String?> = readPage(records, null)

    internal fun readPage(
        records: Collection<DownloadEntity>, timing: WorkMetadataStore.ReadTiming?, checkActive: () -> Unit = {},
    ): Map<String, String?> {
        val sources = records.associate {
            checkActive()
            it.fileName to readSource(it)
        }
        val references = sources.values.mapNotNullTo(linkedSetOf(), ReadSource::reference)
        val values = store.readAll(references, timing, checkActive)
        return sources.mapValues { (_, source) -> source.reference?.let(values::get) ?: source.fallback }
    }

    internal fun readCardPage(
        records: Collection<DownloadEntity>, checkActive: () -> Unit = {},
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
                WorkMetadataStore.Reference(key), legacy ?: DownloadImporter.minimalIllustGson(key.id),
            )
        }
        return ReadSource(WorkMetadataStore.Reference(key, revision), legacy)
    }

    fun insertImported(records: List<DownloadEntity>) = publications.write {
        records.forEach { it.metadataRevision = IMPORTED }
        dao.insertIgnoreAll(records)
    }

    fun enrichImported(illustId: Long, json: String) = publications.write {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, illustId)
        val summary = summarize(json, key.id)
        store.putCurrent(key, json, summary.completeness, System.currentTimeMillis(), CONSUMER)
        dao.markDownloadMetadataEnriched(illustId, Params.NOVEL_KEY, summary.searchText)
    }

    /** Only called from the explicit deep-slim operation. Keep old bytes until read-back succeeds. */
    fun migrate(record: DownloadEntity): Long? = publications.write {
        val original = record.illustGson?.takeIf(String::isNotBlank) ?: return@write null
        val key = key(record) ?: return@write null
        val payload = read(record) ?: original
        val summary = summarize(payload, key.id)
        val snapshot = store.putSnapshot(key, payload, CONSUMER)
        check(store.readPersisted(WorkMetadataStore.Reference(key, snapshot.revision)) == payload)

        val detached = dao.detachDownloadMetadata(
            record.fileName, original, record.downloadTime, record.metadataRevision, key.id,
            DownloadDao.computeCardKey(record.fileName, key.id), snapshot.revision, summary.searchText,
        )
        if (detached != 1) return@write null
        original.toByteArray(Charsets.UTF_8).size.toLong() - snapshot.addedBytes -
            snapshot.revision.length - summary.searchText.toByteArray(Charsets.UTF_8).size
    }

    fun storageUsage(cancellationSignal: CancellationSignal? = null): WorkMetadataStore.PayloadUsage =
        store.payloadUsage(CONSUMER, cancellationSignal)

    fun storedBytes(): Long = store.payloadBytes(CONSUMER)

    data class StoredReference(val illustId: Long, val novel: Boolean, val revision: String)

    internal fun reconcilePins(checkActive: () -> Unit = {}) {
        store.forEachPinBatch(CONSUMER, checkActive) { pins ->
            val downloads = pins.filter { it.consumer == CONSUMER }
            if (downloads.isEmpty()) return@forEachPinBatch
            publications.write {
                val ids = downloads.map { it.reference.key.id }.distinct()
                val held = dao.downloadMetadataReferences(ids, Params.NOVEL_KEY).mapTo(hashSetOf()) { row ->
                    val kind = if (row.novel) WorkMetadataKey.Kind.NOVEL else WorkMetadataKey.Kind.ILLUST
                    val revision = if (row.revision == IMPORTED) WorkMetadataStore.CURRENT else row.revision
                    WorkMetadataStore.Reference(WorkMetadataKey(kind, row.illustId), revision)
                }
                val pending = store.pendingDownloadKeys(ids)
                store.release(downloads.filterNot { (reference) ->
                    reference in held || (reference.revision == WorkMetadataStore.CURRENT && reference.key in pending)
                })
            }
        }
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
        if (!dao.hasDownloadMetadataReference(key.id, Params.NOVEL_KEY, novel)) {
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


    private fun summarize(json: String, workId: Long): Summary {
        val work = JsonParser.parseString(json).asJsonObject
        require(work.get("id")?.asLong == workId) { "Download record and metadata use different work IDs" }
        val user = work.get("user") as? JsonObject
        val series = work.get("series") as? JsonObject
        val tags = work.get("tags")?.takeIf { it.isJsonArray }?.asJsonArray
        val text = buildList {
            work.string("title")?.let(::add)
            user?.string("name")?.let(::add)
            series?.string("title")?.let(::add)
            tags?.forEach { item ->
                (item as? JsonObject)?.let { tag ->
                    tag.string("name")?.let(::add)
                    tag.string("translated_name")?.let(::add)
                }
            }
        }.joinToString("\n")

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

        /** Bridge for legacy download entry points that are still static. */
        @JvmStatic
        fun from(context: Context): DownloadMetadata =
            EntryPointAccessors.fromApplication(context.applicationContext, LegacyEntryPoint::class.java)
                .downloadMetadata()
    }
}
