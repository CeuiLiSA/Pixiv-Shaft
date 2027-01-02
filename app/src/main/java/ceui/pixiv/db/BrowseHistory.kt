@file:JvmName("BrowseHistoryAccess")

package ceui.pixiv.db

import android.content.Context
import android.database.sqlite.SQLiteException
import ceui.lisa.database.AppDatabase
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.session.historyAccountUids
import ceui.pixiv.ui.history.HistorySync
import com.google.gson.Gson
import com.google.gson.JsonParser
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
    internal val metadata: LocalHistoryMetadata? = null,
) {
    @Inject constructor(
        database: Lazy<AppDatabase>,
        sessionManager: SessionManager,
        settings: SettingsProvider,
        historySync: Lazy<HistorySync>,
        metadata: LocalHistoryMetadata,
    ) : this(
        database,
        settings,
        historySync,
        { sessionManager.loggedInUid },
        sessionManager.loggedInAccount.historyAccountUids(),
        metadata,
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
        capture(type, illust.id.toLong(), illust.metadataFetchedAt) { gson.toJson(illust) }
    }

    fun recordNovel(novel: Novel) = capture("novel", novel.id.toLong()) { gson.toJson(novel) }

    fun recordUser(user: User) = capture("user", user.id) { gson.toJson(user) }

    private fun capture(type: String, id: Long, fetchedAt: Long = 0, payload: () -> String) {
        val state = settings.current() ?: return
        if (!state.isSaveViewHistory || id <= 0) return
        val owner = captureViewer()
        val viewedAt = System.currentTimeMillis()
        val wasSyncEnabled = syncRequested()
        scope.launch {
            val snapshot = payload()
            val record = HistoryRecord(owner.uid, type, id, viewedAt, titleFromSnapshot(snapshot), snapshot)
            val operation = if (wasSyncEnabled && syncRequested()) visitOperation(owner, record) else null
            if (recordLocal(record, operation, fetchedAt = fetchedAt)) {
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
                if (!enabled) {
                    dao.removePendingVisits(owner.uid)
                    db.cloudHistoryDao().clearWorkMeta(owner.uid)
                }
                dao.enqueue(newOperation(owner, "sync_pref").copy(enabled = enabled))
            }
            historySync.get().wakeQueue(owner)
        }
    }

    suspend fun importDeviceRecords(records: List<HistoryRecord>): Int = withContext(writer) {
        val count = db.runInTransaction<Int> {
            records.count { row ->
                recordLocal(row.copy(viewerUid = 0, title = row.title ?: titleFromSnapshot(row.payload)), null)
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
    ): List<HistoryRecord> {
        val rows = if (uid == 0L) {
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
                includeCloud = canReadCloudHistory(),
            )
        }
        return metadata?.restore(rows) ?: rows
    }

    internal suspend fun offlineArtwork(owner: HistoryViewer, illustId: Long): Illust? {
        if (!isCurrentViewer(owner)) return null
        val snapshots = metadata ?: return null
        val artwork = withContext(Dispatchers.IO) {
            try {
                snapshots.artworkSnapshot(dao, owner.uid, illustId, owner.uid > 0 && canReadCloudHistory())
            } catch (error: SQLiteException) {
                Timber.w(error, "Could not read artwork history snapshot")
                null
            }
        }
        return artwork?.takeIf { isCurrentViewer(owner) }
    }

    private fun canReadCloudHistory(): Boolean = !syncRequested() || savesHistory()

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
                    db.cloudHistoryDao().eraseWorkMetaKey(uid, row.targetType, row.targetId)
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
                db.cloudHistoryDao().clearWorkMeta(uid)
                if (syncRequested()) dao.enqueue(newOperation(owner, "clear_all"))
            }
        }
        publishLocalChange(uid)
        if (uid > 0L) historySync.get().wakeQueue(owner)
    }

    internal fun mergeImportedHistory(owner: HistoryViewer, source: HistoryRecord, sync: Boolean): Boolean {
        val resolved = metadata?.restore(listOf(source))?.single() ?: source
        check(resolved.metadataRevision == null) { "Missing local history snapshot during import" }
        val record = resolved.copy(viewerUid = owner.uid, title = resolved.title ?: titleFromSnapshot(resolved.payload))
        val operation = if (sync) visitOperation(owner, record) else null
        return recordLocal(record, operation, keepExistingOnTie = true)
    }

    private fun recordLocal(
        row: HistoryRecord,
        operation: HistoryOperation?,
        keepExistingOnTie: Boolean = false,
        fetchedAt: Long = 0,
    ): Boolean = metadata?.record(db, row, operation, keepExistingOnTie, fetchedAt) ?: dao.record(row, operation, keepExistingOnTie)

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
        return newOperation(owner, "upsert").copy(
            targetType = row.targetType,
            targetId = row.targetId,
            viewedAt = row.viewedAt,
            payload = row.payload,
        )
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
