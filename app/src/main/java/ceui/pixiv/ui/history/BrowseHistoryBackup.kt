package ceui.pixiv.ui.history

import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.IllustHistoryEntity
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.EntityType
import ceui.pixiv.db.GeneralEntity
import ceui.pixiv.db.HistoryCursor
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.RecordType
import ceui.pixiv.db.toCursor
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object BrowseHistoryBackup {
    private data class PortableRecord(
        val targetType: String,
        val targetId: Long,
        val viewedAt: Long,
        val title: String?,
        val payload: String?,
        val thumbnailUrl: String? = null,
        val name: String? = null,
    ) {
        fun asDeviceRecord(): HistoryRecord? =
            if (targetId > 0 && targetType in BrowseHistory.TYPES && payload != null) {
                HistoryRecord(0, targetType, targetId, viewedAt, title, payload, thumbnailUrl, name)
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
            page.forEach(write)
            count += page.size
            cursor = page.lastOrNull()?.toCursor()
        } while (cursor != null)
        return count
    }

    /** A settings backup carries new rows without either account identifiers or queued mutations. */
    @JvmStatic
    fun writePortable(db: AppDatabase, uid: Long, writer: JsonWriter, checkActive: Runnable?) {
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
                page.forEach { writePortableRecord(it, writer) }
                cursor = page.lastOrNull()?.toCursor()
            } while (cursor != null)
        }
        writer.endArray()
    }

    private fun writePortableRecord(row: HistoryRecord, writer: JsonWriter) {
        Shaft.sGson.toJson(
            PortableRecord(row.targetType, row.targetId, row.viewedAt, row.title, row.payload, row.thumbnailUrl, row.name),
            PortableRecord::class.java,
            writer,
        )
    }

    @JvmStatic
    fun readPortable(db: AppDatabase, reader: JsonReader, checkActive: Runnable?) {
        val dao = db.localHistoryDao()
        reader.beginArray()
        while (reader.hasNext()) {
            checkActive?.run()
            Shaft.sGson.fromJson<PortableRecord>(reader, PortableRecord::class.java)
                ?.asDeviceRecord()?.let { dao.record(it, null) }
        }
        reader.endArray()
    }

    /** Restored records always belong to the device until the user associates them with an account. */
    suspend fun importFromJson(history: BrowseHistory, json: String): Int = withContext(Dispatchers.IO) {
        val raw = Shaft.sGson.fromJson(json, RawBackup::class.java) ?: return@withContext 0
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
        history.importDeviceRecords(records + raw.browseHistory.orEmpty().mapNotNull { it.asDeviceRecord() })
    }
}
