@file:JvmName("BrowseHistoryAccess")

package ceui.pixiv.db

import android.content.Context
import ceui.lisa.database.AppDatabase
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.session.historyAccountUids
import ceui.pixiv.ui.history.HistorySync
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

data class HistoryViewer(val uid: Long, val generation: String = UUID.randomUUID().toString())

data class HistoryCursor(val time: Long, val type: String, val id: Long)
internal data class LocalHistoryChange(
    val seq: Long,
    val uid: Long,
    val visit: HistoryCursor? = null,
    val previousTypeSeq: Long = 0L,
    val previousUidSeq: Long = 0L,
)

@Singleton
class BrowseHistory internal constructor(
    private val database: Lazy<AppDatabase>,
    private val settings: SettingsProvider,
    private val historySync: Lazy<HistorySync>,
    private val currentUid: () -> Long,
    accountUids: Flow<Long>,
) {
    @Inject constructor(
        database: Lazy<AppDatabase>,
        sessionManager: SessionManager,
        settings: SettingsProvider,
        historySync: Lazy<HistorySync>,
    ) : this(
        database,
        settings,
        historySync,
        { sessionManager.loggedInUid },
        sessionManager.loggedInAccount.historyAccountUids(),
    )

    private val db get() = database.get()
    private val dao get() = db.localHistoryDao()
    private val gson = Gson()
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val errors = CoroutineExceptionHandler { _, error -> Timber.e(error, "Local history write failed") }
    private val scope = CoroutineScope(SupervisorJob() + writer + errors)
    private val _viewer = MutableStateFlow(HistoryViewer(currentUid()))
    val viewer = _viewer.asStateFlow()
    private val changeLock = Any()
    private var changeSeq = 0L
    private val latestChangeSeqByUid = HashMap<Long, Long>()
    private val latestChangeSeqByType = HashMap<Pair<Long, String>, Long>()
    private val localChangeEvents = MutableSharedFlow<LocalHistoryChange>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    internal val localChanges = localChangeEvents.asSharedFlow()

    internal fun latestChangeSeq(uid: Long, types: List<String>): Long = synchronized(changeLock) {
        var latest = latestChangeSeqByUid[uid] ?: 0L
        for (type in types) {
            val typed = latestChangeSeqByType[uid to type] ?: 0L
            if (typed > latest) latest = typed
        }
        latest
    }

    private fun publishLocalChange(uid: Long, visit: HistoryCursor? = null) {
        val event = synchronized(changeLock) {
            val previousUidSeq = latestChangeSeqByUid[uid] ?: 0L
            val previousTypeSeq = if (visit == null) 0L else latestChangeSeqByType[uid to visit.type] ?: 0L
            val next = ++changeSeq
            if (visit == null) {
                latestChangeSeqByUid[uid] = next
            } else {
                latestChangeSeqByType[uid to visit.type] = next
            }
            LocalHistoryChange(next, uid, visit, previousTypeSeq, previousUidSeq)
        }
        localChangeEvents.tryEmit(event)
    }

    fun isCurrentViewer(value: HistoryViewer): Boolean =
        viewer.value == value && currentUid() == value.uid

    fun savesHistory(): Boolean = settings.current()?.isSaveViewHistory == true

    suspend fun clearCloud(owner: HistoryViewer): Boolean =
        isCurrentViewer(owner) && historySync.get().clearCloud(owner)

    init {
        scope.launch(Dispatchers.Main.immediate) {
            accountUids.collect { uid ->
                _viewer.update { if (it.uid == uid) it else HistoryViewer(uid) }
            }
        }
    }

    fun recordIllust(illust: Illust) {
        val type = if (illust.type == "manga") "manga" else "illust"
        capture(type, illust.id.toLong()) { gson.toJson(illust) }
    }

    fun recordNovel(novel: Novel) = capture("novel", novel.id.toLong()) { gson.toJson(novel) }

    fun recordUser(user: User) = capture("user", user.id) { gson.toJson(user) }

    private fun capture(type: String, id: Long, payload: () -> String) {
        val state = settings.current() ?: return
        if (!state.isSaveViewHistory || id <= 0) return
        val owner = captureViewer()
        val viewedAt = System.currentTimeMillis()
        val wasSyncEnabled = syncRequested()
        scope.launch {
            val snapshot = payload()
            val record = HistoryRecord(owner.uid, type, id, viewedAt, titleFromSnapshot(snapshot), snapshot)
            val operation = if (wasSyncEnabled && syncRequested()) visitOperation(owner, record) else null
            if (dao.record(record, operation)) {
                publishLocalChange(owner.uid, record.toCursor())
                if (operation != null) historySync.get().wakeQueue(owner)
            }
        }
    }

    private fun captureViewer(): HistoryViewer {
        val uid = currentUid()
        return _viewer.value.takeIf { it.uid == uid } ?: HistoryViewer(uid)
    }

    fun syncRequested(): Boolean =
        settings.current()?.let { it.isCloudHistorySync && it.isCloudHistoryConsentShown } == true

    internal suspend fun checkSyncPermission(viewer: HistoryViewer) =
        historySync.get().checkEnablePermission(viewer)

    fun updateSyncPreference(enabled: Boolean) {
        val owner = captureViewer()
        if (owner.uid <= 0) return
        scope.launch {
            db.runInTransaction {
                if (!enabled) dao.removePendingVisits(owner.uid)
                dao.enqueue(newOperation(owner, "sync_pref").copy(enabled = enabled))
            }
            historySync.get().wakeQueue(owner)
        }
    }

    suspend fun importDeviceRecords(records: List<HistoryRecord>): Int = withContext(writer) {
        val count = db.runInTransaction<Int> {
            records.count { row ->
                dao.record(row.copy(viewerUid = 0, title = row.title ?: titleFromSnapshot(row.payload)), null)
            }
        }
        if (count > 0) publishLocalChange(0L)
        count
    }

    fun page(
        uid: Long,
        types: List<String>,
        search: String?,
        before: HistoryCursor?,
        limit: Int,
    ): List<HistoryRecord> = if (uid == 0L) {
        dao.devicePage(uid, types, search, before?.time, before?.type, before?.id, limit)
    } else {
        dao.accountPage(
            uid,
            types,
            search,
            before?.time,
            before?.type,
            before?.id,
            limit,
            includeCloud = !syncRequested() || settings.current()?.isSaveViewHistory == true,
        )
    }

    suspend fun delete(rows: List<HistoryRecord>) = withContext(writer) {
        if (rows.isEmpty()) return@withContext
        val uid = rows.first().viewerUid
        val owner = viewer.value
        if (uid != 0L && owner.uid != uid) return@withContext
        require(rows.all { it.viewerUid == uid })
        db.runInTransaction {
            val imports = db.historyImportDao()
            val importing = uid != 0L && imports.job(uid)?.completed == false
            for (row in rows) {
                dao.delete(uid, row.targetType, row.targetId)
                if (uid == 0L) {
                    if (row.targetType == "user") {
                        db.generalDao().deleteByRecordTypeAndId(RecordType.VIEW_USER_HISTORY, row.targetId)
                    } else {
                        dao.deleteLegacyWork(row.targetId, row.targetType)
                    }
                } else {
                    if (importing) imports.skip(HistoryImportSkip(uid, row.targetType, row.targetId))
                    db.cloudHistoryDao().eraseCloudKey(uid, row.targetType, row.targetId)
                    if (syncRequested()) {
                        dao.enqueue(
                            newOperation(owner, "delete_one").copy(
                                targetType = row.targetType,
                                targetId = row.targetId,
                            )
                        )
                    }
                }
            }
        }
        publishLocalChange(uid)
        if (uid > 0L) historySync.get().wakeQueue(owner)
    }

    suspend fun clear(uid: Long) = withContext(writer) {
        val owner = viewer.value
        if (uid != 0L && owner.uid != uid) return@withContext
        db.runInTransaction {
            dao.clear(uid)
            if (uid == 0L) {
                db.downloadDao().deleteAllHistory()
                db.generalDao().deleteAllByRecordType(RecordType.VIEW_USER_HISTORY)
            } else {
                db.historyImportDao().apply {
                    deleteJob(uid)
                    clearSkips(uid)
                }
                db.cloudHistoryDao().eraseCloudAccount(uid)
                if (syncRequested()) dao.enqueue(newOperation(owner, "clear_all"))
            }
        }
        publishLocalChange(uid)
        if (uid > 0L) historySync.get().wakeQueue(owner)
    }

    internal fun mergeImportedHistory(owner: HistoryViewer, source: HistoryRecord, sync: Boolean): Boolean {
        val record = source.copy(viewerUid = owner.uid, title = source.title ?: titleFromSnapshot(source.payload))
        val operation = if (sync) visitOperation(owner, record) else null
        return dao.record(record, operation, keepExistingOnTie = true)
    }

    internal fun publishImportedHistory(owner: HistoryViewer, wakeCloud: Boolean) {
        publishLocalChange(owner.uid)
        if (wakeCloud) historySync.get().wakeQueue(owner)
    }

    private fun newOperation(owner: HistoryViewer, op: String) = HistoryOperation(
        operationId = UUID.randomUUID().toString(),
        viewerUid = owner.uid,
        capturedGeneration = owner.generation,
        createdAt = System.currentTimeMillis(),
        op = op,
    )

    private fun visitOperation(owner: HistoryViewer, row: HistoryRecord): HistoryOperation? {
        if (owner.uid <= 0) return null
        val snapshot = runCatching { JsonParser.parseString(row.payload).asJsonObject }.getOrNull()
        if (snapshot != null && !sanitizeUploadSnapshot(snapshot)) return null

        val payload = try {
            snapshot?.toString()
        } catch (_: StackOverflowError) {
            Timber.w("History snapshot is too deeply nested to upload")
            return null
        }
        return newOperation(owner, "upsert").copy(
            targetType = row.targetType,
            targetId = row.targetId,
            viewedAt = row.viewedAt,
            payload = payload,
        )
    }

    private fun sanitizeUploadSnapshot(snapshot: JsonObject): Boolean {
        val pending = ArrayDeque<JsonElement>()
        pending.addLast(snapshot)

        fun sanitizeValue(value: JsonElement): JsonElement = when (value) {
            is JsonObject, is JsonArray -> value.also { pending.addLast(it) }
            is JsonPrimitive -> if (value.isString) JsonPrimitive(sanitizeHistoryText(value.asString)) else value
            else -> value
        }

        while (pending.isNotEmpty()) {
            when (val node = pending.removeLast()) {
                is JsonObject -> {
                    val clean = LinkedHashMap<String, JsonElement>(node.size())
                    for ((key, value) in node.entrySet()) {
                        val cleanKey = sanitizeHistoryText(key)
                        if (cleanKey in clean) return false
                        clean[cleanKey] = sanitizeValue(value)
                    }
                    node.asMap().apply {
                        clear()
                        putAll(clean)
                    }
                }
                is JsonArray -> for (index in 0 until node.size()) {
                    node.set(index, sanitizeValue(node[index]))
                }
            }
        }
        return true
    }

    private fun sanitizeHistoryText(text: String): String {
        val withoutNul = text.replace("\u0000", "")
        if (withoutNul.none { it.isSurrogate() }) return withoutNul

        return buildString(withoutNul.length) {
            for ((index, char) in withoutNul.withIndex()) {
                val unpaired = when {
                    char.isHighSurrogate() -> withoutNul.getOrNull(index + 1)?.isLowSurrogate() != true
                    char.isLowSurrogate() -> withoutNul.getOrNull(index - 1)?.isHighSurrogate() != true
                    else -> false
                }
                append(if (unpaired) '\uFFFD' else char)
            }
        }
    }

    private fun titleFromSnapshot(payload: String): String? = runCatching {
        val obj = JsonParser.parseString(payload).asJsonObject
        val fields = listOfNotNull(
            obj["title"]?.takeIf { it.isJsonPrimitive }?.asString,
            obj["name"]?.takeIf { it.isJsonPrimitive }?.asString,
            obj["user"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("name")
                ?.takeIf { it.isJsonPrimitive }?.asString,
        )
        fields.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }.getOrNull()

    companion object {
        val TYPES = listOf("illust", "manga", "novel", "user")
    }
}

fun HistoryRecord.toCursor() = HistoryCursor(viewedAt, targetType, targetId)

@EntryPoint
@InstallIn(SingletonComponent::class)
interface BrowseHistoryEntryPoint {
    fun browseHistory(): BrowseHistory
}

fun browseHistory(context: Context): BrowseHistory =
    EntryPointAccessors.fromApplication(context, BrowseHistoryEntryPoint::class.java).browseHistory()
