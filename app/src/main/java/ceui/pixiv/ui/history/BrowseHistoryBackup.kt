package ceui.pixiv.ui.history

import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.IllustHistoryEntity
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.EntityType
import ceui.pixiv.db.GeneralEntity
import ceui.pixiv.db.HistoryCursor
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistoryTarget
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.RecordType
import ceui.pixiv.db.toCursor
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class BackupHistoryMode {
    NONE,
    LEGACY_GLOBAL,
    CURRENT_ACCOUNT,
    ALL_ACCOUNTS_ISOLATED,
    ALL_ACCOUNTS_MERGED,
}

fun interface RestoreUidResolver {
    fun resolveUid(sourceUid: Long, currentUid: Long): Long
}

object BrowseHistoryBackup {
    private const val MODE_SINGLE = "single"
    private const val MODE_ISOLATED = "isolated"
    private const val MODE_MERGED = "merged"
    private const val BATCH_SIZE = 500

    private fun gson(): Gson = Shaft.sGson ?: Gson()

    private data class PortableRecord(
        val viewerUid: Long = 0L,
        val targetType: String,
        val targetId: Long,
        val viewedAt: Long,
        val title: String?,
        val payload: String?,
        val thumbnailUrl: String? = null,
        val name: String? = null,
    ) {
        fun asRecord(targetUid: Long? = null): HistoryRecord? =
            if (targetId > 0 && targetType in BrowseHistory.TYPES && payload != null) {
                HistoryRecord(
                    targetUid ?: viewerUid,
                    targetType,
                    targetId,
                    viewedAt,
                    title,
                    payload,
                    thumbnailUrl,
                    name,
                )
            } else {
                null
            }
    }

    private data class RawBackup(
        val illustHistory: List<IllustHistoryEntity>? = null,
        val illustHistoryEntityList: List<IllustHistoryEntity>? = null,
        val userHistory: List<GeneralEntity>? = null,
        val browseHistory: List<PortableRecord>? = null,
    )

    fun hasAnythingToExport(history: BrowseHistory, uid: Long): Boolean =
        history.page(uid, BrowseHistory.TYPES, null, null, 1).isNotEmpty()

    fun exportToFile(history: BrowseHistory, uid: Long, target: File): Int {
        var count = 0
        JsonWriter(target.bufferedWriter(Charsets.UTF_8)).use { writer ->
            writer.beginObject()
            writer.name("illustHistory").beginArray()
            count += writePages(history, uid, listOf("illust", "manga", "novel")) { row ->
                if (row.payload.isBlank()) return@writePages
                val entry = IllustHistoryEntity().apply {
                    illustID = row.targetId
                    illustJson = row.payload
                    type = if (row.targetType == "novel") 1 else 0
                    time = row.viewedAt
                }
                Shaft.sGson.toJson(entry, IllustHistoryEntity::class.java, writer)
            }
            writer.endArray()
            writer.name("userHistory").beginArray()
            count += writePages(history, uid, listOf("user")) { row ->
                if (row.payload.isBlank()) return@writePages
                val entry = GeneralEntity(
                    row.targetId,
                    row.payload,
                    EntityType.USER,
                    RecordType.VIEW_USER_HISTORY,
                    row.viewedAt,
                )
                Shaft.sGson.toJson(entry, GeneralEntity::class.java, writer)
            }
            writer.endArray()
            // Legacy readers still see the original arrays. Summaries need an explicit type and metadata.
            writer.name("browseHistory").beginArray()
            writePages(history, uid, BrowseHistory.TYPES) { row ->
                if (row.payload.isBlank()) writePortableRecord(row, writer)
            }
            writer.endArray()
            writer.endObject()
        }
        return count
    }

    private inline fun writePages(
        history: BrowseHistory,
        uid: Long,
        types: List<String>,
        write: (HistoryRecord) -> Unit,
    ): Int {
        var count = 0
        var cursor: HistoryCursor? = null
        do {
            val page = history.page(uid, types, null, cursor, 100)
            check(page.none { it.metadataRevision != null }) { "Missing local history snapshot during backup" }
            page.forEach(write)
            count += page.size
            cursor = page.lastOrNull()?.toCursor()
        } while (cursor != null)
        return count
    }

    /** A settings backup carries new rows without either account identifiers or queued mutations. */
    @JvmStatic
    fun writePortable(db: AppDatabase, uid: Long, writer: JsonWriter, checkActive: Runnable?, metadata: LocalHistoryMetadata) {
        val dao = db.localHistoryDao()
        writer.beginArray()
        val scopes = if (uid == 0L) listOf(0L) else listOf(0L, uid)
        for (scope in scopes) {
            var cursor: HistoryCursor? = null
            do {
                checkActive?.run()
                val page = dao.accountPage(
                    scope,
                    BrowseHistory.TYPES,
                    null,
                    cursor?.time,
                    cursor?.type,
                    cursor?.id,
                    100,
                )
                metadata.restoreForBackup(page).forEach { writePortableRecord(it, writer) }
                cursor = page.lastOrNull()?.toCursor()
            } while (cursor != null)
        }
        writer.endArray()
    }

    private fun writePortableRecord(row: HistoryRecord, writer: JsonWriter, includeUid: Boolean = false) {
        gson().toJson(
            PortableRecord(
                viewerUid = if (includeUid) row.viewerUid else 0L,
                targetType = row.targetType,
                targetId = row.targetId,
                viewedAt = row.viewedAt,
                title = row.title,
                payload = row.payload,
                thumbnailUrl = row.thumbnailUrl,
                name = row.name,
            ),
            PortableRecord::class.java,
            writer,
        )
    }

    @JvmStatic
    fun writeV2(
        db: AppDatabase,
        currentUid: Long,
        mode: BackupHistoryMode,
        writer: JsonWriter,
        checkActive: Runnable?,
        metadata: LocalHistoryMetadata,
    ) {
        val dao = db.localHistoryDao()
        val modeValue = when (mode) {
            BackupHistoryMode.CURRENT_ACCOUNT -> MODE_SINGLE
            BackupHistoryMode.ALL_ACCOUNTS_ISOLATED -> MODE_ISOLATED
            BackupHistoryMode.ALL_ACCOUNTS_MERGED -> MODE_MERGED
            BackupHistoryMode.NONE, BackupHistoryMode.LEGACY_GLOBAL -> return
        }
        writer.beginObject()
        writer.name("mode").value(modeValue)
        writer.name("sourceUid").value(currentUid)
        writer.name("records").beginArray()
        when (mode) {
            BackupHistoryMode.CURRENT_ACCOUNT -> streamLocalUid(dao, currentUid, checkActive, metadata) { row ->
                writePortableRecord(row, writer, includeUid = false)
            }

            BackupHistoryMode.ALL_ACCOUNTS_ISOLATED -> {
                for (uid in dao.allUids()) {
                    streamLocalUid(dao, uid, checkActive, metadata) { row ->
                        writePortableRecord(row, writer, includeUid = true)
                    }
                }
            }

            BackupHistoryMode.ALL_ACCOUNTS_MERGED -> streamMerged(dao, checkActive, metadata) { row ->
                writePortableRecord(row, writer, includeUid = false)
            }

            BackupHistoryMode.NONE, BackupHistoryMode.LEGACY_GLOBAL -> Unit
        }
        writer.endArray()
        writer.endObject()
    }

    @JvmStatic
    fun writeLegacyCompatWorks(
        db: AppDatabase,
        currentUid: Long,
        mode: BackupHistoryMode,
        writer: JsonWriter,
        checkActive: Runnable?,
        metadata: LocalHistoryMetadata,
    ) {
        val dao = db.localHistoryDao()
        val gson = gson()
        val writeWork: (HistoryRecord) -> Unit = { row ->
            val trimmedPayload = row.payload.trim()
            if (row.targetType != "user" &&
                trimmedPayload.isNotEmpty() &&
                trimmedPayload != "null" &&
                trimmedPayload != "{}"
            ) {
                val entity = IllustHistoryEntity().apply {
                    illustID = row.targetId
                    illustJson = row.payload
                    type = if (row.targetType == "novel") 1 else 0
                    time = row.viewedAt
                }
                gson.toJson(entity, IllustHistoryEntity::class.java, writer)
            }
        }
        when (mode) {
            BackupHistoryMode.CURRENT_ACCOUNT,
            BackupHistoryMode.ALL_ACCOUNTS_ISOLATED -> streamLocalUid(dao, currentUid, checkActive, metadata, onRow = writeWork)

            BackupHistoryMode.ALL_ACCOUNTS_MERGED -> streamMerged(dao, checkActive, metadata, writeWork)
            BackupHistoryMode.NONE, BackupHistoryMode.LEGACY_GLOBAL -> Unit
        }
    }

    private inline fun streamLocalUid(
        dao: ceui.pixiv.db.LocalHistoryDao,
        uid: Long,
        checkActive: Runnable?,
        metadata: LocalHistoryMetadata,
        winners: Map<HistoryTarget, Long>? = null,
        onRow: (HistoryRecord) -> Unit,
    ) {
        var cursor: HistoryCursor? = null
        do {
            checkActive?.run()
            val page = dao.localBackupPage(
                uid,
                cursor?.time,
                cursor?.type,
                cursor?.id,
                100,
            )
            // Only records included in the backup need a readable snapshot.
            val selected = if (winners == null) {
                page
            } else {
                page.filter { row ->
                    val maxTime = winners[row.target] ?: return@filter false
                    row.viewedAt >= maxTime
                }
            }
            metadata.restoreForBackup(selected).forEach(onRow)
            cursor = page.lastOrNull()?.toCursor()
        } while (cursor != null)
    }

    private inline fun streamMerged(
        dao: ceui.pixiv.db.LocalHistoryDao,
        checkActive: Runnable?,
        metadata: LocalHistoryMetadata,
        onRow: (HistoryRecord) -> Unit,
    ) {
        val winners = HashMap<HistoryTarget, Long>()
        for (item in dao.mergedKeyTimes()) {
            winners[HistoryTarget(item.targetType, item.targetId)] = item.viewedAt
        }
        if (winners.isEmpty()) return
        for (uid in dao.allUids()) {
            streamLocalUid(dao, uid, checkActive, metadata, winners) { row ->
                winners.remove(row.target)
                onRow(row)
            }
            if (winners.isEmpty()) break
        }
    }

    @JvmStatic
    fun readPortable(db: AppDatabase, reader: JsonReader, checkActive: Runnable?, metadata: LocalHistoryMetadata) {
        val gson = gson()
        val batch = ArrayList<HistoryRecord>(BATCH_SIZE)
        reader.beginArray()
        while (reader.hasNext()) {
            checkActive?.run()
            gson.fromJson<PortableRecord>(reader, PortableRecord::class.java)
                ?.asRecord(0L)?.let { batch.add(it) }
            if (batch.size >= BATCH_SIZE) {
                recordBatch(db, batch, metadata)
                batch.clear()
            }
        }
        reader.endArray()
        if (batch.isNotEmpty()) {
            recordBatch(db, batch, metadata)
        }
    }

    @JvmStatic
    fun readV2(
        db: AppDatabase,
        currentUid: Long,
        resolver: RestoreUidResolver?,
        reader: JsonReader,
        checkActive: Runnable?,
        onBeforeWrite: Runnable?,
        tempDir: File?,
        metadata: LocalHistoryMetadata,
    ) {
        var mode: String? = null
        var sourceUid: Long? = null
        var deferredRecordsFile: File? = null
        try {
            reader.beginObject()
            while (reader.hasNext()) {
                checkActive?.run()
                val name = reader.nextName()
                if (reader.peek() == JsonToken.NULL) {
                    reader.skipValue()
                    continue
                }
                when (name) {
                    "mode" -> mode = reader.nextString()
                    "sourceUid" -> sourceUid = reader.nextLong()
                    "records" -> {
                        val knownMode = mode
                        val knownSourceUid = sourceUid
                        if (knownMode != null &&
                            (knownMode == MODE_ISOLATED || knownMode == MODE_MERGED || knownSourceUid != null)
                        ) {
                            readV2RecordsArray(
                                db,
                                currentUid,
                                knownMode,
                                knownSourceUid ?: 0L,
                                resolver,
                                reader,
                                checkActive,
                                onBeforeWrite,
                                metadata,
                            )
                        } else {
                            deferredRecordsFile?.delete()
                            deferredRecordsFile = spoolArrayToTempFile(reader, checkActive, tempDir)
                        }
                    }

                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            deferredRecordsFile?.let { file ->
                JsonReader(file.bufferedReader(Charsets.UTF_8)).use { deferredReader ->
                    deferredReader.isLenient = true
                    readV2RecordsArray(
                        db,
                        currentUid,
                        mode ?: MODE_SINGLE,
                        sourceUid ?: 0L,
                        resolver,
                        deferredReader,
                        checkActive,
                        onBeforeWrite,
                        metadata,
                    )
                }
            }
        } finally {
            deferredRecordsFile?.delete()
        }
    }

    private fun spoolArrayToTempFile(
        reader: JsonReader,
        checkActive: Runnable?,
        tempDir: File? = null,
    ): File {
        if (tempDir != null && !tempDir.exists()) {
            tempDir.mkdirs()
        }
        val temp = if (tempDir != null) {
            File.createTempFile("browse-v2-records", ".json", tempDir)
        } else {
            File.createTempFile("browse-v2-records", ".json")
        }
        val gson = gson()
        try {
            JsonWriter(temp.bufferedWriter(Charsets.UTF_8)).use { writer ->
                writer.beginArray()
                reader.beginArray()
                while (reader.hasNext()) {
                    checkActive?.run()
                    val record = gson.fromJson<PortableRecord>(reader, PortableRecord::class.java)
                    if (record != null) {
                        gson.toJson(record, PortableRecord::class.java, writer)
                    }
                }
                reader.endArray()
                writer.endArray()
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
        return temp
    }

    private fun recordBatch(db: AppDatabase, batch: List<HistoryRecord>, metadata: LocalHistoryMetadata) {
        db.runInTransaction {
            batch.forEach { metadata.record(db, it, null) }
        }
    }

    private fun readV2RecordsArray(
        db: AppDatabase,
        currentUid: Long,
        mode: String,
        sourceUid: Long,
        resolver: RestoreUidResolver?,
        reader: JsonReader,
        checkActive: Runnable?,
        onBeforeWrite: Runnable?,
        metadata: LocalHistoryMetadata,
    ) {
        reader.beginArray()
        if (!reader.hasNext()) {
            reader.endArray()
            return
        }
        val gson = gson()
        val fixedTargetUid: Long? = when (mode) {
            MODE_ISOLATED -> null
            MODE_MERGED -> currentUid
            else -> if (sourceUid > 0L && sourceUid != currentUid && resolver != null) {
                resolver.resolveUid(sourceUid, currentUid)
            } else {
                currentUid
            }
        }
        onBeforeWrite?.run()
        val batch = ArrayList<HistoryRecord>(BATCH_SIZE)
        while (reader.hasNext()) {
            checkActive?.run()
            gson.fromJson<PortableRecord>(reader, PortableRecord::class.java)
                ?.asRecord(fixedTargetUid)?.let { batch.add(it) }
            if (batch.size >= BATCH_SIZE) {
                recordBatch(db, batch, metadata)
                batch.clear()
            }
        }
        reader.endArray()
        if (batch.isNotEmpty()) {
            recordBatch(db, batch, metadata)
        }
    }

    /** Restored records always belong to the device until the user associates them with an account. */
    suspend fun importFromJson(history: BrowseHistory, json: String): Int = withContext(Dispatchers.IO) {
        val raw = gson().fromJson(json, RawBackup::class.java) ?: return@withContext 0
        val records = (raw.illustHistory ?: raw.illustHistoryEntityList).orEmpty().mapNotNull { entry ->
            val payload = entry.illustJson?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (entry.illustID <= 0L) return@mapNotNull null
            val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return@mapNotNull null
            val type = when {
                entry.type == 1 -> "novel"
                obj["type"]?.takeIf { it.isJsonPrimitive }?.asString == "manga" -> "manga"
                else -> "illust"
            }
            HistoryRecord(0, type, entry.illustID, entry.time, null, payload)
        } + raw.userHistory.orEmpty().mapNotNull { entry ->
            if (entry.id <= 0 || entry.json.isBlank()) return@mapNotNull null
            HistoryRecord(0, "user", entry.id, entry.updatedTime, null, entry.json)
        }
        history.importDeviceRecords(records + raw.browseHistory.orEmpty().mapNotNull { it.asRecord(0L) })
    }
}
