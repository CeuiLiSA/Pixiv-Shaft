package ceui.pixiv.workmeta

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.CancellationSignal
import androidx.annotation.WorkerThread
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDecompressCtx
import com.github.luben.zstd.ZstdDictCompress
import com.github.luben.zstd.ZstdDictDecompress
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

data class WorkMetadataKey(val kind: Kind, val id: Long) {
    enum class Kind(val storageName: String) {
        ILLUST("illust"), NOVEL("novel"),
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

    private class Dictionary(loadBytes: () -> ByteArray) {
        private val bytes by lazy(loadBytes)
        val compressor by lazy { ZstdDictCompress(bytes, 3) }
        val decompressor by lazy { ZstdDictDecompress(bytes) }
    }

    private val dictionaries = mapOf(1 to Dictionary {
        context.assets.open("work_metadata/dictionary-1.zdict").use { it.readBytes() }
    })

    private fun dictionary(id: Int): Dictionary =
        checkNotNull(dictionaries[id]) { "Unknown work metadata dictionary: $id" }

    data class Reference(val key: WorkMetadataKey, val revision: String = CURRENT)

    internal class ReadTiming {
        var queries = 0
        var queryNanos = 0L
        var decodeNanos = 0L
        var textNanos = 0L
    }

    fun read(key: WorkMetadataKey, revision: String = CURRENT): String? = read(key, revision, null)

    internal fun read(key: WorkMetadataKey, revision: String, timing: ReadTiming?): String? =
        measureQuery(timing) {
            database.readableDatabase.query(
                TABLE, arrayOf("codec", "dictionary_id", "raw_size", "payload"),
                KEY_WHERE, key.args(revision), null, null, null,
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                decode(cursor.getInt(0), cursor.getInt(1), cursor.getInt(2), cursor.getBlob(3), timing)
            }
        }

    fun readAll(references: Set<Reference>): Map<Reference, String> = readAll(references, null)

    internal fun readAll(references: Set<Reference>, timing: ReadTiming?): Map<Reference, String> = buildMap {
        for (batch in references.chunked(READ_BATCH_SIZE)) {
            try {
                readBatch(batch, timing, this)
            } catch (error: SQLiteException) {
                // If SQLite cannot materialize the cursor window, try the remaining keys individually.
                Timber.w(error, "Could not load work metadata batch")
                for (reference in batch) {
                    if (reference !in this) {
                        readSafely(reference) { read(reference.key, reference.revision, timing) }
                            ?.let { put(reference, it) }
                    }
                }
            }
        }
    }

    private fun readBatch(batch: List<Reference>, timing: ReadTiming?, out: MutableMap<Reference, String>) {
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
            database.readableDatabase.rawQuery(sql, args).use { cursor ->
                while (cursor.moveToNext()) {
                    val reference = batch[cursor.getInt(0)]
                    readSafely(reference) {
                        decode(cursor.getInt(1), cursor.getInt(2), cursor.getInt(3), cursor.getBlob(4), timing)
                    }?.let { out[reference] = it }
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

    private fun decode(codec: Int, dictionaryId: Int, rawSize: Int, payload: ByteArray, timing: ReadTiming?): String {
        check(codec == ZSTD)
        check(rawSize in 1..MAX_RAW_BYTES)
        val started = if (timing != null) System.nanoTime() else 0L
        val bytes = ZstdDecompressCtx().use { decoder ->
            decoder.loadDict(dictionary(dictionaryId).decompressor).decompress(payload, rawSize)
        }
        if (timing != null) timing.decodeNanos += System.nanoTime() - started
        check(bytes.size == rawSize)
        if (timing == null) return bytes.toString(Charsets.UTF_8)
        val textStarted = System.nanoTime()
        return bytes.toString(Charsets.UTF_8).also {
            timing.textNanos += System.nanoTime() - textStarted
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
    fun putCurrent(key: WorkMetadataKey, json: String, completeness: Int, observedAt: Long, consumer: String) {
        put(key, CURRENT, json, completeness, observedAt, setOf(consumer))
    }

    data class Snapshot(val revision: String, val addedBytes: Int)

    /** Preserve the original bytes when detaching historical rows. */
    fun putSnapshot(key: WorkMetadataKey, json: String, consumer: String): Snapshot =
        putSnapshot(key, json, setOf(consumer))

    internal fun putSnapshot(key: WorkMetadataKey, json: String, consumers: Set<String>): Snapshot {
        val revision = fingerprint(json.toByteArray(Charsets.UTF_8))
        return Snapshot(revision, put(key, revision, json, 0, 0, consumers))
    }

    data class PayloadUsage(
        val exclusiveBytes: Long = 0,
        val sharedAllocatedBytes: Long = 0,
        val estimated: Boolean = false,
    )

    fun payloadUsage(consumer: String, cancellationSignal: CancellationSignal? = null): PayloadUsage {
        cancellationSignal?.throwIfCanceled()
        if (!databaseFile.isFile) return PayloadUsage()
        return database.readableDatabase.rawQuery(PAYLOAD_USAGE_SQL, arrayOf(consumer), cancellationSignal).use { cursor ->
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
        return database.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(LENGTH(v.payload)), 0) FROM $TABLE v " +
                "JOIN work_metadata_consumer c USING(kind, work_id, revision) WHERE c.consumer = ?",
            arrayOf(consumer),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0 }
    }


    fun removeConsumer(consumer: String, key: WorkMetadataKey? = null) {
        if (!databaseFile.isFile) return
        val db = database.writableDatabase
        val keyArgs = key?.let { arrayOf(it.kind.storageName, it.id.toString()) } ?: emptyArray()
        val scope = if (key == null) "" else " AND kind = ? AND work_id = ?"
        db.delete("work_metadata_consumer", "consumer = ?$scope", arrayOf(consumer) + keyArgs)
    }

    internal data class Pin(val reference: Reference, val consumer: String)

    internal fun pins(prefix: String, after: Pin?, limit: Int): List<Pin> {
        if (!databaseFile.isFile) return emptyList()
        val args = mutableListOf(prefix, prefix + "\uFFFF")
        val afterClause = if (after == null) "" else {
            val (key, revision) = after.reference
            args.addAll(listOf(after.consumer, after.consumer, key.kind.storageName,
                key.kind.storageName, key.id.toString(), key.id.toString(), revision))
            """AND (consumer > ? OR (consumer = ? AND (kind > ? OR (kind = ?
                AND (work_id > ? OR (work_id = ? AND revision > ?))))))"""
        }
        args.add(limit.toString())
        return database.readableDatabase.rawQuery(
            """SELECT kind, work_id, revision, consumer FROM work_metadata_consumer
                WHERE consumer >= ? AND consumer < ? $afterClause
                ORDER BY consumer, kind, work_id, revision LIMIT ?""",
            args.toTypedArray(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val key = WorkMetadataKey(WorkMetadataKey.Kind.entries.first { it.storageName == cursor.getString(0) }, cursor.getLong(1))
                    add(Pin(Reference(key, cursor.getString(2)), cursor.getString(3)))
                }
            }
        }
    }

    internal fun release(pins: List<Pin>) {
        if (pins.isEmpty()) return
        val db = database.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for ((reference, consumer) in pins) {
                db.delete("work_metadata_consumer", "$KEY_WHERE AND consumer = ?", reference.key.args(reference.revision) + consumer)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun reclaimCooled(now: Long = System.currentTimeMillis(), limit: Int = 128): Int {
        if (!databaseFile.isFile) return 0
        val db = database.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val expired = db.rawQuery(
                """SELECT kind, work_id, revision FROM work_metadata_retired
                    WHERE retired_at <= ? ORDER BY retired_at LIMIT ?""",
                arrayOf((now - RETENTION_MS).toString(), limit.toString()),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(arrayOf(cursor.getString(0), cursor.getString(1), cursor.getString(2)))
                }
            }
            var reclaimed = 0
            for (args in expired) {
                reclaimed += db.delete(
                    TABLE,
                    "$KEY_WHERE AND NOT EXISTS (SELECT 1 FROM work_metadata_consumer c " +
                        "WHERE c.kind = $TABLE.kind AND c.work_id = $TABLE.work_id AND c.revision = $TABLE.revision)",
                    args,
                )
                db.delete("work_metadata_retired", KEY_WHERE, args)
            }
            db.setTransactionSuccessful()
            return reclaimed
        } finally {
            db.endTransaction()
        }
    }

    private fun put(
        key: WorkMetadataKey, revision: String, json: String, completeness: Int, observedAt: Long, consumers: Set<String>,
    ): Int {
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..MAX_RAW_BYTES)
        val digest = if (revision == CURRENT) fingerprint(bytes) else revision
        val db = database.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val skip = db.query(
                TABLE, arrayOf("digest", "completeness", "observed_at"),
                KEY_WHERE, key.args(revision), null, null, null,
            ).use { cursor ->
                cursor.moveToFirst() && (
                    revision != CURRENT || completeness < cursor.getInt(1) ||
                        (completeness == cursor.getInt(1) &&
                            (digest == cursor.getString(0) || observedAt < cursor.getLong(2)))
                    )
            }
            var addedBytes = 0
            if (!skip) {
                val compressed = ZstdCompressCtx().use { encoder ->
                    encoder.setChecksum(true).loadDict(dictionary(WRITE_DICTIONARY).compressor).compress(bytes)
                }
                val values = ContentValues().apply {
                    put("kind", key.kind.storageName)
                    put("work_id", key.id)
                    put("revision", revision)
                    put("codec", ZSTD)
                    put("dictionary_id", WRITE_DICTIONARY)
                    put("raw_size", bytes.size)
                    put("payload", compressed)
                    put("digest", digest)
                    put("completeness", completeness)
                    put("observed_at", observedAt)
                }
                check(db.replaceOrThrow(TABLE, null, values) != -1L)
                addedBytes = compressed.size
            }

            for (consumer in consumers) {
                val reference = ContentValues().apply {
                    put("kind", key.kind.storageName)
                    put("work_id", key.id)
                    put("revision", revision)
                    put("consumer", consumer)
                }
                db.insertWithOnConflict("work_metadata_consumer", null, reference, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
            return addedBytes
        } finally {
            db.endTransaction()
        }
    }

    private fun WorkMetadataKey.args(revision: String) =
        arrayOf(kind.storageName, id.toString(), revision)

    private fun fingerprint(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class ValuesDatabase(context: Context) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, 2) {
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
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion == 1 && newVersion == 2)
            addRetirement(db)
        }

        private fun addRetirement(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE work_metadata_retired (
                    kind TEXT NOT NULL, work_id INTEGER NOT NULL, revision TEXT NOT NULL,
                    retired_at INTEGER NOT NULL, PRIMARY KEY(kind, work_id, revision)
                ) WITHOUT ROWID""",
            )
            db.execSQL("CREATE INDEX work_metadata_by_retirement ON work_metadata_retired(retired_at)")
            db.execSQL(
                """CREATE TRIGGER work_metadata_pin AFTER INSERT ON work_metadata_consumer BEGIN
                    DELETE FROM work_metadata_retired
                    WHERE kind = NEW.kind AND work_id = NEW.work_id AND revision = NEW.revision;
                END""",
            )
            db.execSQL(
                """CREATE TRIGGER work_metadata_unpin AFTER DELETE ON work_metadata_consumer
                    WHEN NOT EXISTS (SELECT 1 FROM work_metadata_consumer
                        WHERE kind = OLD.kind AND work_id = OLD.work_id AND revision = OLD.revision)
                    BEGIN
                        INSERT OR IGNORE INTO work_metadata_retired
                        VALUES (OLD.kind, OLD.work_id, OLD.revision, strftime('%s','now') * 1000);
                    END""",
            )
        }
    }

    companion object {
        const val CURRENT = ""
        const val DATABASE_NAME = "work_metadata.db"
        private const val TABLE = "work_metadata"
        private const val KEY_WHERE = "kind = ? AND work_id = ? AND revision = ?"
        private const val ZSTD = 1
        private const val WRITE_DICTIONARY = 1
        private const val READ_BATCH_SIZE = 100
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
    }
}
