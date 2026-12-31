package ceui.pixiv.download

import android.content.Context
import android.os.CancellationSignal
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
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@WorkerThread
class DownloadMetadata @Inject constructor(
    private val store: WorkMetadataStore,
    private val dao: DownloadDao,
) {
    @Synchronized
    fun insert(record: DownloadEntity) {
        val json = record.illustGson
        if (!json.isNullOrBlank()) {
            try {
                val key = key(record) ?: error("Missing work ID")
                val summary = summarize(json, key.id)
                store.putCurrent(key, json, summary.completeness, record.downloadTime, CONSUMER)
                record.illustId = key.id
                record.metadataRevision = WorkMetadataStore.CURRENT
                record.metadataSearchText = summary.searchText
                record.illustGson = null
            } catch (error: Exception) {
                Timber.w(error, "Could not separate download metadata; using the record payload")
            } catch (error: LinkageError) {
                Timber.w(error, "Download metadata codec unavailable; using the record payload")
            }
        }
        dao.insertDownload(record)
    }

    fun read(record: DownloadEntity): String? = read(record, null)

    internal fun read(record: DownloadEntity, timing: WorkMetadataStore.ReadTiming?): String? {
        val source = readSource(record)
        return source.reference?.let { readValue(it.key, it.revision, timing) } ?: source.fallback
    }

    fun readPage(records: Collection<DownloadEntity>): Map<String, String?> = readPage(records, null)

    internal fun readPage(
        records: Collection<DownloadEntity>, timing: WorkMetadataStore.ReadTiming?,
    ): Map<String, String?> {
        val sources = records.associate { it.fileName to readSource(it) }
        val references = sources.values.mapNotNullTo(linkedSetOf(), ReadSource::reference)
        val values = store.readAll(references, timing)
        return sources.mapValues { (_, source) -> source.reference?.let(values::get) ?: source.fallback }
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

    @Synchronized
    fun insertImported(records: List<DownloadEntity>) {
        records.forEach { it.metadataRevision = IMPORTED }
        dao.insertIgnoreAll(records)
    }

    @Synchronized
    fun enrichImported(illustId: Long, json: String) {
        val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, illustId)
        val summary = summarize(json, key.id)
        store.putCurrent(key, json, summary.completeness, System.currentTimeMillis(), CONSUMER)
        dao.markDownloadMetadataEnriched(illustId, Params.NOVEL_KEY, summary.searchText)
    }

    /** Only called from the explicit deep-slim operation. Keep old bytes until read-back succeeds. */
    @Synchronized
    fun migrate(record: DownloadEntity): Long? {
        val original = record.illustGson?.takeIf(String::isNotBlank) ?: return null
        val key = key(record) ?: return null
        val payload = read(record) ?: original
        val summary = summarize(payload, key.id)
        val snapshot = store.putSnapshot(key, payload, CONSUMER)
        check(store.read(key, snapshot.revision) == payload)

        val detached = dao.detachDownloadMetadata(
            record.fileName, original, record.downloadTime, record.metadataRevision, key.id,
            DownloadDao.computeCardKey(record.fileName, key.id), snapshot.revision, summary.searchText,
        )
        if (detached != 1) return null
        return original.toByteArray(Charsets.UTF_8).size.toLong() - snapshot.addedBytes -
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
            // Share the same lock as publishing a download reference across the two databases.
            synchronized(this) {
                val ids = downloads.map { it.reference.key.id }.distinct()
                val held = dao.downloadMetadataReferences(ids, Params.NOVEL_KEY).mapTo(hashSetOf()) { row ->
                    val kind = if (row.novel) WorkMetadataKey.Kind.NOVEL else WorkMetadataKey.Kind.ILLUST
                    val revision = if (row.revision == IMPORTED) WorkMetadataStore.CURRENT else row.revision
                    WorkMetadataStore.Reference(WorkMetadataKey(kind, row.illustId), revision)
                }
                store.release(downloads.filterNot { it.reference in held })
            }
        }
    }


    @Synchronized
    fun delete(record: DownloadEntity, groupedIllustId: Long?) {
        if (groupedIllustId == null) {
            dao.delete(record)
        } else {
            dao.deleteDoneIllust(groupedIllustId, Params.NOVEL_KEY)
        }

        val key = key(record) ?: return
        val novel = key.kind == WorkMetadataKey.Kind.NOVEL
        if (!dao.hasDownloadMetadataReference(key.id, Params.NOVEL_KEY, novel)) {
            store.removeConsumer(CONSUMER, key)
        }
    }

    @Synchronized
    fun clearAll() {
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
