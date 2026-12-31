package ceui.pixiv.workmeta

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import android.os.CancellationSignal
import android.util.LruCache
import androidx.annotation.WorkerThread
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDecompressCtx
import com.github.luben.zstd.ZstdDictCompress
import com.github.luben.zstd.ZstdDictDecompress
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.Closeable
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong
import timber.log.Timber

data class WorkMetadataKey(val kind: Kind, val id: Long) {
    enum class Kind(val storageName: String) {
        ILLUST("illust"),
        NOVEL("novel"),
    }

    init {
        require(id > 0)
    }
}

/** Local work values. A pinned revision lets a caller retain the exact JSON of an older record. */
@Singleton
@WorkerThread
class WorkMetadataStore @Inject constructor(@ApplicationContext context: Context) {
    private val database = ValuesDatabase(context)
    private val databaseFile = context.getDatabasePath(DATABASE_NAME)
    private val writer = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "work-metadata-writer").apply { isDaemon = true }
    }

    // Reserve before encoding, so a backlog does not pile up additional UTF-8 buffers.
    private val pendingPayloadBytes = Semaphore(MAX_PENDING_PAYLOAD_BYTES, true)

    @Volatile private var openedDatabase: SQLiteDatabase? = null

    // Cache only committed state. All data mutations and cache invalidations run on writer.
    private val knownVersions = LruCache<Reference, Version>(512)
    private class KnownPin(var observation: EngagementObservation? = null)
    private val knownPins = LruCache<Pin, KnownPin>(1024)
    private val sharedCandidates = LruCache<WorkMetadataKey, List<Reference>>(512)
    private val publishedDownloads = ConcurrentLinkedQueue<String>()
    private val decodedValues = object : LruCache<Reference, String>(READ_CACHE_BYTES) {
        override fun sizeOf(key: Reference, value: String): Int = value.length * 2 + 128
    }
    private class CacheLoad(var readers: Int = 0)
    private val cacheLoads = HashMap<Reference, CacheLoad>()

    private class Dictionary(loadBytes: () -> ByteArray) {
        private val bytes by lazy(loadBytes)
        val compressor by lazy { ZstdDictCompress(bytes, 3) }
        val decompressor by lazy { ZstdDictDecompress(bytes) }
    }

    private val dictionaries = mapOf(
        1 to Dictionary {
            context.assets.open("work_metadata/dictionary-1.zdict").use { it.readBytes() }
        }
    )

    private fun dictionary(id: Int): Dictionary =
        checkNotNull(dictionaries[id]) { "Unknown work metadata dictionary: $id" }

    data class Reference(val key: WorkMetadataKey, val revision: String = CURRENT)

    internal class ReadTiming {
        var queries = 0
        var cacheHits = 0
        var decoded = 0
        var queryNanos = 0L
        var decodeNanos = 0L
        var textNanos = 0L
    }

    fun read(key: WorkMetadataKey, revision: String = CURRENT): String? = read(key, revision, null)

    internal fun read(key: WorkMetadataKey, revision: String, timing: ReadTiming?): String? {
        val reference = Reference(key, revision)
        val load = synchronized(decodedValues) {
            decodedValues.get(reference)?.let { text ->
                if (timing != null) timing.cacheHits++
                return text
            }
            startCacheLoad(reference)
        }
        var text: String? = null
        try {
            text = readUncached(reference, timing)
            return text
        } finally {
            synchronized(decodedValues) { finishCacheLoad(reference, load, text) }
        }
    }

    internal fun readCached(reference: Reference): String? = decodedValues.get(reference)

    internal fun readPersisted(reference: Reference): String? = readUncached(reference, null)

    private fun readUncached(reference: Reference, timing: ReadTiming?): String? =
        measureQuery(timing) {
            readDatabase().query(
                TABLE,
                arrayOf("codec", "dictionary_id", "raw_size", "payload"),
                KEY_WHERE,
                reference.key.args(reference.revision),
                null,
                null,
                null,
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                PayloadDecoder().use { it.decode(cursor.getInt(0), cursor.getInt(1), cursor.getInt(2), cursor.getBlob(3), timing) }
            }
        }

    fun readAll(references: Set<Reference>): Map<Reference, String> = readAll(references, null)

    internal fun readAll(
        references: Set<Reference>,
        timing: ReadTiming?,
        cacheMisses: Boolean = true,
        checkActive: () -> Unit = {},
    ): Map<Reference, String> = buildMap {
        checkActive()
        val misses = linkedMapOf<Reference, CacheLoad?>()
        synchronized(decodedValues) {
            for (reference in references) {
                val text = decodedValues.get(reference)
                if (text == null) {
                    misses[reference] = if (cacheMisses) startCacheLoad(reference) else null
                } else {
                    if (timing != null) timing.cacheHits++
                    put(reference, text)
                }
            }
        }
        if (misses.isEmpty()) return@buildMap
        try {
            // A nearly warm page needs only one or two primary-key lookups. Avoid constructing
            // the VALUES table and preparing a different join for such small miss sets.
            if (misses.size <= 2) {
                for (reference in misses.keys) {
                    checkActive()
                    readSafely(reference) { readUncached(reference, timing) }?.let { put(reference, it) }
                }
                checkActive()
                return@buildMap
            }
            for (batch in misses.keys.chunked(READ_BATCH_SIZE)) {
                checkActive()
                try {
                    readBatch(batch, timing, this, checkActive)
                } catch (error: SQLiteException) {
                    // A batch can fail to fit in a cursor window. Preserve the other values.
                    Timber.w(error, "Could not load work metadata batch")
                    for (reference in batch) {
                        checkActive()
                        if (reference !in this) {
                            readSafely(reference) { readUncached(reference, timing) }?.let { put(reference, it) }
                        }
                    }
                }
            }
        } finally {
            synchronized(decodedValues) {
                misses.forEach { (reference, load) ->
                    if (load != null) finishCacheLoad(reference, load, get(reference))
                }
            }
        }
    }

    // Called with decodedValues held. Invalidating a load prevents old reads from caching after a commit.
    private fun startCacheLoad(reference: Reference): CacheLoad =
        cacheLoads.getOrPut(reference) { CacheLoad() }.also { it.readers++ }

    private fun finishCacheLoad(reference: Reference, load: CacheLoad, text: String?) {
        if (cacheLoads[reference] !== load) return
        if (text != null && text.length <= READ_CACHE_ENTRY_CHARS) decodedValues.put(reference, text)
        if (--load.readers == 0) cacheLoads.remove(reference)
    }

    private fun invalidateDecoded(references: Collection<Reference>) = synchronized(decodedValues) {
        references.forEach { reference ->
            decodedValues.remove(reference)
            cacheLoads.remove(reference)
        }
    }

    private fun readBatch(
        batch: List<Reference>,
        timing: ReadTiming?,
        out: MutableMap<Reference, String>,
        checkActive: () -> Unit,
    ) {
        // A snapshot has its own revision, so each lookup binds the full primary key.
        val rows = batch.indices.joinToString(",") { "($it,?,?,?)" }
        val sql = """
            WITH requested(position, kind, work_id, revision) AS (VALUES $rows)
            SELECT r.position, v.codec, v.dictionary_id, v.raw_size, v.payload
            FROM requested AS r CROSS JOIN $TABLE AS v
            ON v.kind = r.kind AND v.work_id = r.work_id AND v.revision = r.revision
        """.trimIndent()
        val args = buildList(batch.size * 3) {
            batch.forEach { addAll(it.key.args(it.revision)) }
        }.toTypedArray()

        measureQuery(timing) {
            readDatabase().rawQuery(sql, args).use { cursor ->
                PayloadDecoder().use { decoder ->
                    while (cursor.moveToNext()) {
                        checkActive()
                        val reference = batch[cursor.getInt(0)]
                        val codec = cursor.getInt(1)
                        val dictionaryId = cursor.getInt(2)
                        val rawSize = cursor.getInt(3)
                        val payload = cursor.getBlob(4)
                        readSafely(reference) { decoder.decode(codec, dictionaryId, rawSize, payload, timing) }
                            ?.let { out[reference] = it }
                    }
                }
            }
        }
    }

    private inline fun readSafely(reference: Reference, read: () -> String?): String? =
        try {
            read()
        } catch (error: Exception) {
            Timber.w(error, "Could not read work metadata for %s", reference.key)
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Work metadata codec unavailable")
            null
        }

    private inner class PayloadDecoder : Closeable {
        private var context: ZstdDecompressCtx? = null
        private var loadedDictionary: Int? = null

        fun decode(codec: Int, dictionaryId: Int, rawSize: Int, payload: ByteArray, timing: ReadTiming?): String {
            check(codec == ZSTD)
            check(rawSize in 1..MAX_RAW_BYTES)
            val started = if (timing != null) System.nanoTime() else 0L
            val decoder = context ?: ZstdDecompressCtx().also { context = it }
            val bytes = try {
                if (loadedDictionary != dictionaryId) {
                    decoder.loadDict(dictionary(dictionaryId).decompressor)
                    loadedDictionary = dictionaryId
                }
                decoder.decompress(payload, rawSize)
            } catch (error: Exception) {
                close()
                throw error
            }
            if (timing != null) timing.decodeNanos += System.nanoTime() - started
            check(bytes.size == rawSize)
            if (timing == null) return bytes.toString(Charsets.UTF_8)
            val textStarted = System.nanoTime()
            return bytes.toString(Charsets.UTF_8).also {
                timing.textNanos += System.nanoTime() - textStarted
                timing.decoded++
            }
        }

        override fun close() {
            context?.close()
            context = null
            loadedDictionary = null
        }
    }

    private inline fun <T> measureQuery(timing: ReadTiming?, query: () -> T): T {
        if (timing == null) return query()
        val decodeBefore = timing.decodeNanos + timing.textNanos
        val started = System.nanoTime()
        try {
            return query()
        } finally {
            timing.queries++
            timing.queryNanos += System.nanoTime() - started - (timing.decodeNanos + timing.textNanos - decodeBefore)
        }
    }

    /**
     * The current value represents shared work fields. Callers keep account state separately.
     * Larger completeness wins. At equal completeness prefer more recent observations.
     * Identical bytes are only compressed and written once per revision.
     */
    internal fun putCurrent(
        key: WorkMetadataKey,
        json: String,
        completeness: Int,
        observedAt: Long,
        consumer: String,
        engagement: EngagementObservation? = null,
    ) {
        put(key, json, completeness, observedAt, setOf(consumer), snapshot = false, engagement = engagement)
    }

    data class Snapshot(val revision: String, val addedBytes: Int)

    /** Preserve the original bytes when detaching historical rows. */
    fun putSnapshot(key: WorkMetadataKey, json: String, consumer: String): Snapshot =
        putSnapshot(key, json, setOf(consumer))

    internal fun putSnapshot(
        key: WorkMetadataKey,
        json: String,
        consumers: Set<String>,
        observedAt: Long = 0,
        engagement: EngagementObservation? = null,
    ): Snapshot = put(key, json, 0, observedAt, consumers, snapshot = true, engagement = engagement)

    internal fun sharedSnapshots(key: WorkMetadataKey): List<Reference> =
        sharedSnapshotsFor(setOf(key))[key].orEmpty()

    internal fun sharedSnapshotsFor(keys: Set<WorkMetadataKey>): Map<WorkMetadataKey, List<Reference>> {
        if (keys.isEmpty() || !databaseFile.isFile) return emptyMap()
        val db = readDatabase()
        return synchronized(sharedCandidates) {
            val results = mutableMapOf<WorkMetadataKey, List<Reference>>()
            val missing = keys.filter { key ->
                val cached = sharedCandidates.get(key)
                if (cached != null) results[key] = cached
                cached == null
            }
            for (batch in missing.chunked(READ_BATCH_SIZE)) {
                val tuples = batch.joinToString(",") { "(?,?)" }
                val args = batch.flatMap { listOf(it.kind.storageName, it.id.toString()) }.toTypedArray()
                val found = mutableMapOf<WorkMetadataKey, MutableList<Reference>>()
                db.rawQuery(
                    """WITH requested(kind, work_id) AS (VALUES $tuples)
                        SELECT v.kind, v.work_id, v.revision
                        FROM requested r CROSS JOIN $TABLE v USING(kind, work_id)
                        WHERE v.revision <> '' AND EXISTS (SELECT 1 FROM work_metadata_consumer c
                            WHERE c.kind = v.kind AND c.work_id = v.work_id AND c.revision = v.revision
                              AND (c.consumer GLOB 'history:row:*' OR c.consumer GLOB 'history:cloud:*'
                                OR c.consumer GLOB 'watch_later:*' OR c.consumer GLOB 'bookmark_mirror:shared:*'))
                        ORDER BY v.observed_at DESC, v.revision""",
                    args,
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val reference = cursor.reference()
                        val candidates = found.getOrPut(reference.key) { mutableListOf() }
                        if (candidates.size < 8) candidates.add(reference)
                    }
                }
                for (key in batch) {
                    val candidates = found[key].orEmpty()
                    sharedCandidates.put(key, candidates)
                    results[key] = candidates
                }
            }
            results
        }
    }

    internal fun readEngagement(keys: Set<WorkMetadataKey>): Map<WorkMetadataKey, WorkEngagement> = buildMap {
        if (keys.isEmpty() || !databaseFile.isFile) return@buildMap
        val db = readDatabase()
        for (batch in keys.chunked(READ_BATCH_SIZE)) {
            val tuples = batch.joinToString(",") { "(?,?)" }
            val args = batch.flatMap { listOf(it.kind.storageName, it.id.toString()) }.toTypedArray()
            db.rawQuery(
                """WITH requested(kind, work_id) AS (VALUES $tuples)
                    SELECT v.kind, v.work_id, v.views, v.bookmarks
                    FROM requested r CROSS JOIN work_metadata_engagement v USING(kind, work_id)""",
                args,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    put(
                        cursor.workKey(),
                        WorkEngagement(
                            if (cursor.isNull(2)) null else cursor.getInt(2),
                            if (cursor.isNull(3)) null else cursor.getInt(3),
                        )
                    )
                }
            }
        }
    }

    internal fun retainSharedSnapshot(
        reference: Reference,
        consumer: String,
        observations: List<EngagementObservation>,
    ): Boolean = onWriter {
        val db = writeDatabase()
        if (reference !in readVersions(db, setOf(reference))) return@onWriter false
        val pin = Pin(reference, consumer)
        db.writeTransaction {
            writePins(db, listOf(pin))
            if (observations.isNotEmpty()) {
                WorkEngagementWriter(db).use { writer ->
                    observations.forEach { writer.write(reference.key, it, it) }
                }
            }
        }
        knownPins.put(pin, KnownPin())
        invalidateSharedCandidates(listOf(pin))
        true
    }

    data class PayloadUsage(
        val exclusiveBytes: Long = 0,
        val sharedAllocatedBytes: Long = 0,
        val estimated: Boolean = false,
    )

    fun payloadUsage(consumer: String, cancellationSignal: CancellationSignal? = null): PayloadUsage {
        cancellationSignal?.throwIfCanceled()
        if (!databaseFile.isFile) return PayloadUsage()
        return readDatabase().rawQuery(PAYLOAD_USAGE_SQL, arrayOf(consumer), cancellationSignal).use { cursor ->
            if (!cursor.moveToFirst()) return@use PayloadUsage()
            val population = cursor.getLong(0)
            val sampled = cursor.getLong(1)
            if (sampled == 0L) return@use PayloadUsage()
            val scale = population.toDouble() / sampled
            PayloadUsage(
                exclusiveBytes = (cursor.getDouble(2) * scale).roundToLong(),
                sharedAllocatedBytes = (cursor.getDouble(3) * scale).roundToLong(),
                estimated = sampled < population,
            )
        }
    }

    fun payloadBytes(consumer: String): Long {
        if (!databaseFile.isFile) return 0
        return readDatabase().rawQuery(
            "SELECT COALESCE(SUM(LENGTH(v.payload)), 0) FROM $TABLE v " +
                "JOIN work_metadata_consumer c USING(kind, work_id, revision) WHERE c.consumer = ?",
            arrayOf(consumer),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0 }
    }

    fun removeConsumer(consumer: String, key: WorkMetadataKey? = null) = onWriter {
        if (!databaseFile.isFile) return@onWriter
        val db = writeDatabase()
        val keyArgs = key?.let { arrayOf(it.kind.storageName, it.id.toString()) } ?: emptyArray()
        val scope = if (key == null) "" else " AND kind = ? AND work_id = ?"
        db.delete("work_metadata_consumer", "consumer = ?$scope", arrayOf(consumer) + keyArgs)
        knownPins.evictAll()
        if (isSharedCandidateOwner(consumer)) synchronized(sharedCandidates) { sharedCandidates.evictAll() }
    }

    internal data class Pin(val reference: Reference, val consumer: String)

    internal fun forEachPinBatch(prefix: String, checkActive: () -> Unit, action: (List<Pin>) -> Unit) {
        var after: Pin? = null
        while (true) {
            checkActive()
            val page = pins(prefix, after, PIN_BATCH_SIZE)
            if (page.isEmpty()) return
            action(page)
            if (page.size < PIN_BATCH_SIZE) return
            after = page.last()
        }
    }

    internal fun pins(prefix: String, after: Pin?, limit: Int): List<Pin> {
        if (!databaseFile.isFile) return emptyList()
        val end = prefix + "\uFFFF"
        val select = "SELECT kind, work_id, revision, consumer FROM work_metadata_consumer"
        val (sql, args) = if (after == null) {
            "$select WHERE consumer >= ? AND consumer < ?" to arrayOf(prefix, end)
        } else {
            val (key, revision) = after.reference
            val kind = key.kind.storageName
            val id = key.id.toString()
            val consumer = after.consumer
            // Each range seeks in the covering consumer index, even for a single very large owner.
            """
                $select WHERE consumer = ? AND kind = ? AND work_id = ? AND revision > ?
                UNION ALL
                $select WHERE consumer = ? AND kind = ? AND work_id > ?
                UNION ALL
                $select WHERE consumer = ? AND kind > ?
                UNION ALL
                $select WHERE consumer > ? AND consumer < ?
            """.trimIndent() to arrayOf(consumer, kind, id, revision, consumer, kind, id, consumer, kind, consumer, end)
        }
        return readDatabase().rawQuery(
            "$sql ORDER BY consumer, kind, work_id, revision LIMIT ?",
            args + limit.toString(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Pin(cursor.reference(), cursor.getString(3)))
            }
        }
    }

    internal fun release(pins: List<Pin>) {
        if (pins.isEmpty()) return
        onWriter {
            val db = writeDatabase()
            db.writeTransaction {
                db.compileStatement("DELETE FROM work_metadata_consumer WHERE $KEY_WHERE AND consumer = ?").use { delete ->
                    for (pin in pins) {
                        delete.bind(pin)
                        delete.execute()
                    }
                }
            }
            pins.forEach { knownPins.remove(it) }
            invalidateSharedCandidates(pins)
        }
    }

    private fun isSharedCandidateOwner(consumer: String): Boolean =
        consumer.startsWith("history:row:") || consumer.startsWith("history:cloud:") ||
            consumer.startsWith("watch_later:") || consumer.startsWith("bookmark_mirror:shared:")

    private fun invalidateSharedCandidates(pins: Iterable<Pin>) {
        for (pin in pins) {
            if (isSharedCandidateOwner(pin.consumer)) {
                synchronized(sharedCandidates) {
                    sharedCandidates.remove(pin.reference.key)
                }
            }
        }
    }

    // A compact journal for the Room row. The payload and its downloads pin commit with this entry.
    internal data class PendingDownload(
        val key: WorkMetadataKey,
        val token: String,
        val fileName: String,
        val filePath: String,
        val page: Int,
        val downloadTime: Long,
        val searchText: String,
        val taskId: String? = null,
        val revision: String = CURRENT,
        val publication: Publication? = null,
    )

    /** Only needed between staging and finishWrite. The journal stores the resolved revision. */
    internal class Publication(val observation: EngagementObservation?)

    /** Only statistics may overlap Room. The snapshot and recovery receipt are already durable. */
    internal fun recordPublishedObservation(download: PendingDownload, consumer: String): CompletableFuture<Unit>? {
        val sample = download.publication?.observation ?: return null
        return enqueueWrite {
            // Pages from one fetch have the same order, even when their download times differ.
            // Keep this hint with the pin so release and reclamation cannot leave it behind.
            val pin = knownPins.get(Pin(Reference(download.key, download.revision), consumer))
            val recorded = pin?.observation
            if (recorded != null && recorded.order >= sample.order && recorded.counts == sample.counts) return@enqueueWrite
            val db = writeDatabase()
            db.writeTransaction { WorkEngagementWriter(db).use { it.write(download.key, sample, sample) } }
            pin?.observation = sample
        }
    }

    internal fun putDownload(
        download: PendingDownload,
        json: String,
        completeness: Int,
        consumer: String,
        engagement: EngagementObservation? = null,
    ): PendingDownload {
        val stored = put(
            download.key,
            json,
            completeness,
            download.downloadTime,
            setOf(consumer),
            snapshot = false,
            download = download,
            engagement = engagement
        )
        return download.copy(revision = stored.revision)
    }

    internal fun putDownload(
        download: PendingDownload,
        payload: PreparedPayload,
        completeness: Int,
        consumer: String,
        engagement: EngagementObservation? = null,
    ): PendingDownload {
        val stored = put(
            download.key,
            payload.reservedBytes,
            completeness,
            download.downloadTime,
            setOf(consumer),
            snapshot = false,
            download = download,
            engagement = engagement
        ) { payload }
        return download.copy(revision = stored.revision)
    }

    internal fun acknowledgeDownload(download: PendingDownload) {
        // Flush acknowledgements with a subsequent write. After process death replay is idempotent.
        publishedDownloads.add(download.token)
    }

    internal fun pendingDownloads(after: String?, limit: Int): List<PendingDownload> {
        if (!databaseFile.isFile) return emptyList()
        val afterClause = if (after == null) "" else "WHERE d.file_name > ?"
        val args = listOfNotNull(after, limit.toString()).toTypedArray()
        return readDatabase().rawQuery(
            """SELECT d.kind, d.work_id, d.token, d.file_name, d.file_path, d.page, d.download_time, d.search_text, d.task_uuid, d.revision
                FROM $DOWNLOAD_JOURNAL d JOIN $TABLE v ON v.kind = d.kind AND v.work_id = d.work_id AND v.revision = d.revision
                $afterClause ORDER BY d.file_name LIMIT ?""",
            args,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        PendingDownload(
                            cursor.workKey(), cursor.getString(2), cursor.getString(3), cursor.getString(4),
                            cursor.getInt(5), cursor.getLong(6), cursor.getString(7), cursor.getString(8), cursor.getString(9)
                        )
                    )
                }
            }
        }
    }

    internal fun pendingDownloadReferences(ids: List<Long>): Set<Reference> {
        if (ids.isEmpty() || !databaseFile.isFile) return emptySet()
        val placeholders = ids.joinToString(",") { "?" }
        return readDatabase().rawQuery(
            "SELECT DISTINCT kind, work_id, revision FROM $DOWNLOAD_JOURNAL WHERE work_id IN ($placeholders)",
            ids.map(Long::toString).toTypedArray(),
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.reference())
            }
        }
    }

    internal fun forgetDownloads(downloads: List<PendingDownload>) {
        if (downloads.isEmpty()) return
        onWriter {
            deletePublishedDownloads(writeDatabase(), downloads.map(PendingDownload::token))
        }
    }

    internal fun cancelPendingDownloads(fileName: String?, illustId: Long? = null): Unit = onWriter {
        if (!databaseFile.isFile) return@onWriter
        val db = writeDatabase()
        when {
            illustId != null -> db.delete(
                DOWNLOAD_JOURNAL,
                "kind = ? AND work_id = ?",
                arrayOf(WorkMetadataKey.Kind.ILLUST.storageName, illustId.toString())
            )
            fileName != null -> db.delete(DOWNLOAD_JOURNAL, "file_name = ?", arrayOf(fileName))
            else -> db.delete(DOWNLOAD_JOURNAL, null, null)
        }
    }

    internal data class ReclaimBatch(val deleted: Int, val hasMore: Boolean)

    internal fun reclaimCooled(
        now: Long = System.currentTimeMillis(),
        limit: Int = RECLAIM_BATCH_SIZE,
        payloadLimit: Long = RECLAIM_BATCH_BYTES,
    ): ReclaimBatch = reclaimBatch(now - RETENTION_MS, null, limit, payloadLimit)

    internal fun reclaimRetiredFor(consumer: String) {
        val cutoff = System.currentTimeMillis()
        do {
            // Each batch rejoins the writer queue so new pins can take effect between batches.
            val batch = reclaimBatch(cutoff, consumer)
        } while (batch.hasMore)

        onWriter {
            if (databaseFile.isFile) {
                // Apply committed deletions to the main file without waiting for active WAL readers.
                writeDatabase().rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null).use { it.moveToFirst() }
            }
        }
    }

    private fun reclaimBatch(
        cutoff: Long,
        consumer: String?,
        limit: Int = RECLAIM_BATCH_SIZE,
        payloadLimit: Long = RECLAIM_BATCH_BYTES,
    ): ReclaimBatch = onWriter {
        require(limit > 0 && payloadLimit > 0)
        if (!databaseFile.isFile) return@onWriter ReclaimBatch(0, false)
        val db = writeDatabase()
        val consumerFilter = if (consumer == null) "" else "r.retired_consumer = ? AND "
        val rangeArgs = arrayOf(cutoff.toString(), (limit.toLong() + 1).toString())
        val args = if (consumer == null) rangeArgs else arrayOf(consumer) + rangeArgs
        var hasMore = false
        val expired = db.rawQuery(
            """SELECT r.kind, r.work_id, r.revision, COALESCE(LENGTH(v.payload), 0)
                FROM work_metadata_retired r LEFT JOIN $TABLE v USING (kind, work_id, revision)
                WHERE ${consumerFilter}r.retired_at <= ? ORDER BY r.retired_at LIMIT ?""",
            args,
        ).use { cursor ->
            buildList {
                var bytes = 0L
                while (cursor.moveToNext()) {
                    val nextBytes = cursor.getLong(3)
                    if (size == limit || (isNotEmpty() && bytes + nextBytes > payloadLimit)) {
                        hasMore = true
                        break
                    }
                    add(cursor.reference())
                    bytes += nextBytes
                }
            }
        }
        if (expired.isEmpty()) return@onWriter ReclaimBatch(0, false)

        val deleted = db.writeTransaction {
            var deleted = 0
            db.compileStatement(
                "DELETE FROM $TABLE WHERE $KEY_WHERE AND NOT EXISTS (" +
                    "SELECT 1 FROM work_metadata_consumer c WHERE c.kind = $TABLE.kind " +
                    "AND c.work_id = $TABLE.work_id AND c.revision = $TABLE.revision)",
            ).use { deleteValue ->
                db.compileStatement("DELETE FROM work_metadata_retired WHERE $KEY_WHERE").use { deleteRetirement ->
                    for (reference in expired) {
                        deleteValue.bind(reference)
                        deleted += deleteValue.executeUpdateDelete()
                        deleteRetirement.bind(reference)
                        deleteRetirement.execute()
                    }
                }
            }
            db.compileStatement(
                """DELETE FROM work_metadata_engagement WHERE kind = ? AND work_id = ?
                    AND NOT EXISTS (SELECT 1 FROM $TABLE v
                        WHERE v.kind = work_metadata_engagement.kind AND v.work_id = work_metadata_engagement.work_id)""",
            ).use { clean ->
                for (key in expired.mapTo(linkedSetOf(), Reference::key)) {
                    clean.bindString(1, key.kind.storageName)
                    clean.bindLong(2, key.id)
                    clean.execute()
                }
            }
            deleted
        }
        invalidateDecoded(expired)
        expired.forEach { knownVersions.remove(it) }
        ReclaimBatch(deleted, hasMore)
    }

    private fun Cursor.workKey(): WorkMetadataKey {
        val kind = getString(0)
        return WorkMetadataKey(WorkMetadataKey.Kind.entries.first { it.storageName == kind }, getLong(1))
    }

    private fun Cursor.reference(): Reference = Reference(workKey(), getString(2))

    private data class Version(val digest: String, val completeness: Int, val observedAt: Long) {
        fun supersedes(stored: Version): Boolean =
            completeness > stored.completeness ||
                (
                    completeness == stored.completeness &&
                        (observedAt > stored.observedAt || (observedAt == stored.observedAt && digest != stored.digest))
                    )
    }

    /** Immutable input for requests that carry identical UTF-8 bytes. */
    internal class PreparedPayload(
        internal val bytes: ByteArray,
        internal val digest: String,
        internal val reservedBytes: Int,
    )

    internal fun preparePayload(json: String): PreparedPayload {
        require(json.length in 1..MAX_RAW_BYTES)
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_RAW_BYTES)
        return PreparedPayload(bytes, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), json.length * 3)
    }

    private fun put(
        key: WorkMetadataKey,
        json: String,
        completeness: Int,
        observedAt: Long,
        consumers: Set<String>,
        snapshot: Boolean,
        download: PendingDownload? = null,
        engagement: EngagementObservation? = null,
    ): Snapshot {
        require(json.length in 1..MAX_RAW_BYTES)
        // UTF-8 uses at most three bytes per UTF-16 code unit.
        return put(key, json.length * 3, completeness, observedAt, consumers, snapshot, download, engagement) {
            preparePayload(json)
        }
    }

    private inline fun put(
        key: WorkMetadataKey,
        reservedBytes: Int,
        completeness: Int,
        observedAt: Long,
        consumers: Set<String>,
        snapshot: Boolean,
        download: PendingDownload?,
        engagement: EngagementObservation?,
        prepare: () -> PreparedPayload,
    ): Snapshot {
        pendingPayloadBytes.acquireUninterruptibly(reservedBytes)
        try {
            val payload = prepare()
            val reference = Reference(key, if (snapshot) payload.digest else CURRENT)
            val request = PutRequest(
                reference,
                Version(payload.digest, completeness, observedAt),
                payload.bytes,
                consumers,
                download,
                engagement
            )
            writer.execute(request)
            return request.result.awaitCommit()
        } finally {
            pendingPayloadBytes.release(reservedBytes)
        }
    }

    internal data class SnapshotInput(
        val key: WorkMetadataKey,
        val json: String,
        val consumer: String,
        val observedAt: Long,
        val engagement: EngagementObservation? = null,
        val preferred: Reference? = null,
    )

    /** One queue entry per bounded page chunk, through the same writer as download completions. */
    internal fun putSnapshots(inputs: List<SnapshotInput>): List<Snapshot> = buildList {
        var start = 0
        while (start < inputs.size) {
            var end = start
            var reservedBytes = 0
            while (end < inputs.size && end - start < WRITE_BATCH_SIZE) {
                val input = inputs[end]
                require(input.json.length in 1..MAX_RAW_BYTES)
                val bytes = input.json.length * 3
                if (end > start && reservedBytes + bytes > WRITE_BATCH_BYTES) break
                reservedBytes += bytes
                end++
            }
            pendingPayloadBytes.acquireUninterruptibly(reservedBytes)
            try {
                val batch = inputs.subList(start, end).map { input ->
                    val bytes = input.json.toByteArray(Charsets.UTF_8)
                    require(bytes.size <= MAX_RAW_BYTES)
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
                    val reference = Reference(input.key, digest)
                    val preferred = input.preferred?.takeIf { it.key == input.key && it.revision != CURRENT }
                    PutRequest(
                        reference,
                        Version(digest, 0, input.observedAt),
                        bytes,
                        setOf(input.consumer),
                        null,
                        input.engagement,
                        preferred
                    )
                }
                addAll(onWriter { writeBatch(batch) })
            } finally {
                pendingPayloadBytes.release(reservedBytes)
            }
            start = end
        }
    }

    internal fun canStoreSnapshot(json: String): Boolean =
        json.isNotEmpty() && json.toByteArray(Charsets.UTF_8).size <= MAX_RAW_BYTES

    private inner class PutRequest(
        var reference: Reference,
        val version: Version,
        val bytes: ByteArray,
        val consumers: Set<String>,
        val download: PendingDownload?,
        val engagement: EngagementObservation?,
        val preferred: Reference? = download?.let { Reference(it.key, it.revision) },
    ) : Runnable {
        val fixedDownload = download?.publication?.let { Reference(reference.key, version.digest) }
        val result = CompletableFuture<Snapshot>()
        var journalConflict = false

        override fun run() {
            val batch = arrayListOf(this)
            var batchBytes = bytes.size
            // A removal or reclamation is a FIFO barrier between write batches.
            while (batch.size < WRITE_BATCH_SIZE) {
                val next = writer.queue.peek() as? PutRequest ?: break
                if (batchBytes + next.bytes.size > WRITE_BATCH_BYTES) break
                writer.queue.remove()
                batch.add(next)
                batchBytes += next.bytes.size
            }
            try {
                val snapshots = writeBatch(batch)
                batch.forEachIndexed { index, request ->
                    if (request.journalConflict) {
                        request.result.completeExceptionally(PendingDownloadConflict())
                    } else {
                        request.result.complete(snapshots[index])
                    }
                }
            } catch (error: Throwable) {
                batch.forEach { it.result.completeExceptionally(error) }
            }
        }
    }

    private fun writeBatch(batch: List<PutRequest>): List<Snapshot> {
        val db = writeDatabase()
        val candidates = buildSet {
            for (request in batch) {
                val fixed = request.fixedDownload
                when {
                    fixed == null -> add(request.reference)
                    knownVersions.get(request.reference)?.digest == request.version.digest -> add(request.reference)
                    knownVersions.get(fixed) != null -> add(fixed)
                    else -> {
                        add(request.reference)
                        add(fixed)
                    }
                }
                request.preferred?.takeIf { it.revision != CURRENT }?.let(::add)
            }
        }
        val committed = readVersions(db, candidates)
        val writes = linkedMapOf<Reference, PutRequest>()
        val uncachedPins = linkedSetOf<Pin>()
        val references = batch.map { request ->
            // A snapshot may be reclaimed after compatibility was checked by the caller.
            val shared = request.preferred?.takeIf { it.revision != CURRENT && it in committed }
            val fixed = request.fixedDownload
            var previous = writes[request.reference]?.version ?: committed[request.reference]
            if (shared == null && fixed != null && previous?.digest != request.version.digest) {
                // Import placeholders read CURRENT even when it was absent before this attempt.
                // Only reuse an identical CURRENT, never create or replace it before publication.
                request.reference = fixed
                previous = writes[fixed]?.version ?: committed[fixed]
                if (previous == null && fixed !in candidates) {
                    // A preceding write in this batch changed the previously identical CURRENT.
                    previous = readVersions(db, setOf(fixed))[fixed]
                }
            }
            val reference = shared ?: request.reference
            if (shared == null && (
                    previous == null ||
                        (reference.revision == CURRENT && request.version.supersedes(previous))
                    )
            ) {
                writes[reference] = request
            }
            for (consumer in request.consumers) {
                val pin = Pin(reference, consumer)
                if (knownPins.get(pin) == null) uncachedPins.add(pin)
            }
            reference
        }

        // Probe cold pins only if it can save opening a write transaction for the whole batch.
        val pinsToInsert = if (writes.isNotEmpty() || uncachedPins.isEmpty()) {
            uncachedPins
        } else {
            db.compileStatement("SELECT EXISTS(SELECT 1 FROM work_metadata_consumer WHERE $KEY_WHERE AND consumer = ?)").use { select ->
                uncachedPins.filter { pin ->
                    select.bind(pin)
                    select.simpleQueryForLong() == 0L
                }
            }
        }

        // A newer observation of identical bytes still rules out late edits. Keep the warm value.
        val (refreshes, changes) = writes.values.partition { committed[it.reference]?.digest == it.version.digest }
        val payloads = if (changes.isEmpty()) {
            emptyMap()
        } else {
            ZstdCompressCtx().use { encoder ->
                encoder.setChecksum(true).loadDict(dictionary(WRITE_DICTIONARY).compressor)
                changes.associateWith { encoder.compress(it.bytes) }
            }
        }

        val downloads = batch.mapIndexedNotNull { index, request ->
            request.download?.let { request to it.copy(revision = references[index].revision) }
        }
        val observations = batch.filter { it.engagement != null }.groupBy { it.reference.key }
        if (writes.isNotEmpty() || pinsToInsert.isNotEmpty() || downloads.isNotEmpty() || observations.isNotEmpty()) {
            val acknowledgements = buildList {
                repeat(WRITE_BATCH_SIZE * 2) { add(publishedDownloads.poll() ?: return@buildList) }
            }
            db.writeTransaction {
                if (payloads.isNotEmpty()) writePayloads(db, payloads)
                if (refreshes.isNotEmpty()) refreshVersions(db, refreshes)
                if (pinsToInsert.isNotEmpty()) writePins(db, pinsToInsert)
                if (acknowledgements.isNotEmpty()) deletePublishedDownloads(db, acknowledgements)
                if (downloads.isNotEmpty()) writeDownloadJournal(db, downloads)
                if (observations.isNotEmpty()) {
                    WorkEngagementWriter(db).use { writer ->
                        for ((key, requests) in observations) {
                            val samples = requests.mapNotNull(PutRequest::engagement)
                            val views = samples.filter { it.counts.views != null }.maxByOrNull(EngagementObservation::order)
                            val bookmarks = samples.filter { it.counts.bookmarks != null }.maxByOrNull(EngagementObservation::order)
                            if (views == null && bookmarks == null) continue
                            // The view sample was applied first and won ties when it also carried bookmarks.
                            val selectedBookmarks = views?.takeIf {
                                it.counts.bookmarks != null && it.order == bookmarks?.order
                            } ?: bookmarks
                            writer.write(key, views, selectedBookmarks)
                        }
                    }
                }
            }
        }

        if (changes.isNotEmpty()) invalidateDecoded(changes.map { it.reference })
        writes.forEach { (reference, request) -> knownVersions.put(reference, request.version) }
        uncachedPins.forEach { knownPins.put(it, KnownPin()) }
        invalidateSharedCandidates(uncachedPins)
        return batch.mapIndexed { index, request -> Snapshot(references[index].revision, payloads[request]?.size ?: 0) }
    }

    private fun readVersions(db: SQLiteDatabase, references: Set<Reference>): Map<Reference, Version> = buildMap {
        val cold = references.filter { reference ->
            val known = knownVersions.get(reference)
            if (known != null) put(reference, known)
            known == null
        }
        if (cold.isEmpty()) return@buildMap
        val rows = cold.joinToString(",") { "(?,?,?)" }
        val args = cold.flatMap { it.key.args(it.revision).asList() }.toTypedArray()
        db.rawQuery(
            """WITH requested(kind, work_id, revision) AS (VALUES $rows)
                SELECT v.kind, v.work_id, v.revision, v.digest, v.completeness, v.observed_at
                FROM requested r CROSS JOIN $TABLE v
                ON r.kind = v.kind AND r.work_id = v.work_id AND r.revision = v.revision""",
            args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val reference = cursor.reference()
                val version = Version(cursor.getString(3), cursor.getInt(4), cursor.getLong(5))
                put(reference, version)
                knownVersions.put(reference, version)
            }
        }
    }

    private fun deletePublishedDownloads(db: SQLiteDatabase, tokens: List<String>) {
        val placeholders = tokens.joinToString(",") { "?" }
        db.delete(DOWNLOAD_JOURNAL, "token IN ($placeholders)", tokens.toTypedArray())
    }

    internal class PendingDownloadConflict : IllegalStateException("A previous download is awaiting recovery")

    private fun writeDownloadJournal(db: SQLiteDatabase, downloads: List<Pair<PutRequest, PendingDownload>>) {
        // Acknowledged receipts have already been removed in this transaction. Never overwrite
        // an unresolved one. Only the conflicting publication must wait for recovery.
        db.compileStatement(
            """INSERT OR IGNORE INTO $DOWNLOAD_JOURNAL
                (kind, work_id, token, file_name, file_path, page, download_time, search_text, task_uuid, revision)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        ).use { insert ->
            for ((request, download) in downloads) {
                insert.bindString(1, download.key.kind.storageName)
                insert.bindLong(2, download.key.id)
                insert.bindString(3, download.token)
                insert.bindString(4, download.fileName)
                insert.bindString(5, download.filePath)
                insert.bindLong(6, download.page.toLong())
                insert.bindLong(7, download.downloadTime)
                insert.bindString(8, download.searchText)
                val taskId = download.taskId
                if (taskId == null) insert.bindNull(9) else insert.bindString(9, taskId)
                insert.bindString(10, download.revision)
                request.journalConflict = insert.executeUpdateDelete() == 0
            }
        }
    }

    private fun refreshVersions(db: SQLiteDatabase, refreshes: List<PutRequest>) {
        db.compileStatement(
            "UPDATE $TABLE SET completeness = ?4, observed_at = ?5 WHERE kind = ?1 AND work_id = ?2 AND revision = ?3",
        ).use { update ->
            for (request in refreshes) {
                update.bind(request.reference)
                update.bindLong(4, request.version.completeness.toLong())
                update.bindLong(5, request.version.observedAt)
                update.execute()
            }
        }
    }

    private fun writePayloads(db: SQLiteDatabase, payloads: Map<PutRequest, ByteArray>) {
        db.compileStatement(
            """INSERT OR REPLACE INTO $TABLE
                (kind, work_id, revision, codec, dictionary_id, raw_size, payload, digest, completeness, observed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        ).use { insert ->
            for ((request, compressed) in payloads) {
                insert.bind(request.reference)
                insert.bindLong(4, ZSTD.toLong())
                insert.bindLong(5, WRITE_DICTIONARY.toLong())
                insert.bindLong(6, request.bytes.size.toLong())
                insert.bindBlob(7, compressed)
                insert.bindString(8, request.version.digest)
                insert.bindLong(9, request.version.completeness.toLong())
                insert.bindLong(10, request.version.observedAt)
                insert.execute()
            }
        }
    }

    private fun writePins(db: SQLiteDatabase, pins: Collection<Pin>) {
        db.compileStatement(
            "INSERT OR IGNORE INTO work_metadata_consumer (kind, work_id, revision, consumer) VALUES (?, ?, ?, ?)",
        ).use { insert ->
            for (pin in pins) {
                insert.bind(pin)
                insert.execute()
            }
        }
    }

    private fun SQLiteStatement.bind(reference: Reference) {
        bindString(1, reference.key.kind.storageName)
        bindLong(2, reference.key.id)
        bindString(3, reference.revision)
    }

    private fun SQLiteStatement.bind(pin: Pin) {
        bind(pin.reference)
        bindString(4, pin.consumer)
    }

    private fun readDatabase(): SQLiteDatabase = openedDatabase ?: onWriter(::writeDatabase)

    private fun writeDatabase(): SQLiteDatabase =
        openedDatabase ?: database.writableDatabase.also { openedDatabase = it }

    // Synchronous callers may publish their Room references only after the value transaction commits.
    private fun <T> onWriter(action: () -> T): T = enqueueWrite(action).awaitCommit()

    private fun <T> enqueueWrite(action: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        writer.execute {
            try {
                result.complete(action())
            } catch (error: Throwable) {
                result.completeExceptionally(error)
            }
        }
        return result
    }

    private fun <T> CompletableFuture<T>.awaitCommit(): T =
        try {
            join()
        } catch (error: CompletionException) {
            throw error.cause ?: error
        }

    private inline fun <T> SQLiteDatabase.writeTransaction(action: () -> T): T {
        beginTransactionNonExclusive()
        try {
            return action().also { setTransactionSuccessful() }
        } finally {
            endTransaction()
        }
    }

    private fun WorkMetadataKey.args(revision: String) =
        arrayOf(kind.storageName, id.toString(), revision)

    private class ValuesDatabase(context: Context) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, 5, { db ->
            // Keep the database and its WAL available for recovery; do not discard the only payload copy.
            Timber.e("Corruption reported in work metadata database: %s", db.path)
        }) {
        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            db.execSQL("PRAGMA synchronous=FULL")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE $TABLE (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    codec INTEGER NOT NULL, dictionary_id INTEGER NOT NULL, raw_size INTEGER NOT NULL,
                    payload BLOB NOT NULL, digest TEXT NOT NULL,
                    completeness INTEGER NOT NULL, observed_at INTEGER NOT NULL,
                    PRIMARY KEY(kind, work_id, revision)
                ) WITHOUT ROWID""",
            )
            db.execSQL(
                """CREATE TABLE work_metadata_consumer (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    consumer TEXT NOT NULL, PRIMARY KEY(kind, work_id, revision, consumer)
                ) WITHOUT ROWID""",
            )
            db.execSQL("CREATE INDEX work_metadata_by_consumer ON work_metadata_consumer(consumer)")
            addRetirement(db)
            addDownloadJournal(db)
            createWorkEngagementTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion in 1..4 && newVersion == 5)
            when (oldVersion) {
                1 -> addRetirement(db)
                2 -> {
                    // Existing retirement rows did not record the last consumer and retain their cooldown.
                    db.execSQL("ALTER TABLE work_metadata_retired ADD COLUMN retired_consumer TEXT")
                    db.execSQL("DROP TRIGGER work_metadata_unpin")
                    addRetirementConsumer(db)
                }
            }
            if (oldVersion < 4) {
                addDownloadJournal(db)
            } else {
                db.execSQL("ALTER TABLE $DOWNLOAD_JOURNAL ADD COLUMN revision TEXT NOT NULL DEFAULT ''")
            }
            createWorkEngagementTable(db)
        }

        private fun addDownloadJournal(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE $DOWNLOAD_JOURNAL (
                    file_name TEXT PRIMARY KEY NOT NULL, file_path TEXT NOT NULL, kind TEXT NOT NULL,
                    work_id INTEGER NOT NULL, page INTEGER NOT NULL, download_time INTEGER NOT NULL,
                    search_text TEXT NOT NULL, token TEXT NOT NULL UNIQUE, task_uuid TEXT,
                    revision TEXT NOT NULL DEFAULT ''
                ) WITHOUT ROWID""",
            )
            db.execSQL("CREATE INDEX work_metadata_download_by_work ON $DOWNLOAD_JOURNAL(work_id, kind)")
        }

        private fun addRetirement(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE work_metadata_retired (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    retired_at INTEGER NOT NULL, retired_consumer TEXT, PRIMARY KEY(kind, work_id, revision)
                ) WITHOUT ROWID""",
            )
            db.execSQL("CREATE INDEX work_metadata_by_retirement ON work_metadata_retired(retired_at)")
            db.execSQL(
                """CREATE TRIGGER work_metadata_pin AFTER INSERT ON work_metadata_consumer BEGIN
                    DELETE FROM work_metadata_retired
                    WHERE kind = NEW.kind AND work_id = NEW.work_id AND revision = NEW.revision;
                END""",
            )
            addRetirementConsumer(db)
        }

        private fun addRetirementConsumer(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE INDEX work_metadata_by_retired_consumer
                    ON work_metadata_retired(retired_consumer, retired_at)
                    WHERE retired_consumer IS NOT NULL""",
            )
            db.execSQL(
                """CREATE TRIGGER work_metadata_unpin AFTER DELETE ON work_metadata_consumer
                    WHEN NOT EXISTS (SELECT 1 FROM work_metadata_consumer
                        WHERE kind = OLD.kind AND work_id = OLD.work_id AND revision = OLD.revision)
                    BEGIN
                        INSERT OR IGNORE INTO work_metadata_retired (kind, work_id, revision, retired_at, retired_consumer)
                        VALUES (OLD.kind, OLD.work_id, OLD.revision, strftime('%s','now') * 1000, OLD.consumer);
                    END""",
            )
        }
    }

    companion object {
        const val CURRENT = ""
        const val DATABASE_NAME = "work_metadata.db"
        private const val TABLE = "work_metadata"
        private const val DOWNLOAD_JOURNAL = "work_metadata_pending_download"
        private const val KEY_WHERE = "kind = ? AND work_id = ? AND revision = ?"
        private const val ZSTD = 1
        private const val WRITE_DICTIONARY = 1
        private const val READ_BATCH_SIZE = 100
        private const val READ_CACHE_BYTES = 4 * 1024 * 1024
        private const val READ_CACHE_ENTRY_CHARS = 128 * 1024
        private const val PIN_BATCH_SIZE = 64
        private const val RECLAIM_BATCH_SIZE = 128
        private const val RECLAIM_BATCH_BYTES = 4L * 1024 * 1024
        private const val WRITE_BATCH_SIZE = 64
        private const val WRITE_BATCH_BYTES = 4 * 1024 * 1024
        private const val USAGE_BLOCK_COUNT = 4
        private const val USAGE_BLOCK_SIZE = 128
        private const val USAGE_SAMPLE_LIMIT = USAGE_BLOCK_COUNT * USAGE_BLOCK_SIZE

        private val PAYLOAD_USAGE_SQL = run {
            // Large libraries sample the middle of each quarter of the consumer index. Choosing
            // both ends would overrepresent small clusters of old or new records.
            val samples = (0 until USAGE_BLOCK_COUNT).joinToString("\nUNION ALL\n") { block ->
                val smallLimit = if (block == 0) USAGE_SAMPLE_LIMIT else 0
                val midpointNumerator = block * 2 + 1
                val midpointDenominator = USAGE_BLOCK_COUNT * 2
                """
                SELECT * FROM (
                    SELECT kind, work_id, revision
                    FROM work_metadata_consumer INDEXED BY work_metadata_by_consumer
                    WHERE consumer = ?1 ORDER BY kind, work_id, revision
                    LIMIT (SELECT CASE WHEN total <= $USAGE_SAMPLE_LIMIT
                        THEN $smallLimit ELSE $USAGE_BLOCK_SIZE END FROM population)
                    OFFSET (SELECT CASE WHEN total <= $USAGE_SAMPLE_LIMIT THEN 0
                        ELSE total * $midpointNumerator / $midpointDenominator - ${USAGE_BLOCK_SIZE / 2}
                        END FROM population)
                )
                """.trimIndent()
            }
            """
            WITH population AS (
                SELECT COUNT(*) AS total FROM work_metadata_consumer INDEXED BY work_metadata_by_consumer
                WHERE consumer = ?1
            ), sampled AS ($samples), owned AS (
                SELECT s.kind, s.work_id, s.revision, COUNT(*) AS owners
                FROM sampled s CROSS JOIN work_metadata_consumer c USING (kind, work_id, revision)
                GROUP BY s.kind, s.work_id, s.revision
            )
            SELECT (SELECT total FROM population), COUNT(*),
                COALESCE(SUM(CASE WHEN owners = 1 THEN LENGTH(v.payload) ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN owners > 1 THEN 1.0 * LENGTH(v.payload) / owners ELSE 0 END), 0)
            FROM owned CROSS JOIN $TABLE v USING (kind, work_id, revision)
            """.trimIndent()
        }
        internal const val RETENTION_MS = 24 * 60 * 60 * 1000L
        private const val MAX_RAW_BYTES = 8 * 1024 * 1024
        private const val MAX_PENDING_PAYLOAD_BYTES = MAX_RAW_BYTES * 3
    }
}
