package ceui.pixiv.ui.history

import android.os.SystemClock
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HISTORY_INVALID_PAYLOAD_KEY
import ceui.pixiv.db.HistoryCloudChange
import ceui.pixiv.db.HistoryCloudDao
import ceui.pixiv.db.HistoryCloudDetail
import ceui.pixiv.db.HistoryCloudSummary
import ceui.pixiv.db.HistoryCursor
import ceui.pixiv.db.HistoryOperation
import ceui.pixiv.db.HistoryOperationPreparation
import ceui.pixiv.db.HistoryQueueHead
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistorySnapshotReadException
import ceui.pixiv.db.HistoryTarget
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.db.HistoryWorkMetaTask
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.extractHistoryViewerState
import ceui.pixiv.services.SettingsProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dagger.Lazy
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import retrofit2.Response
import timber.log.Timber

enum class HistorySyncOutcome { Idle, Updated, Retry, PermissionRequired }

internal const val HISTORY_ONLINE_SEARCH_QUERY_MAX = 200

internal sealed interface HistoryOnlineSearchResult {
    data class Page(
        val rows: List<HistoryRecord>,
        val nextCursor: String?,
        val generation: String,
        val partial: Boolean,
    ) : HistoryOnlineSearchResult

    data object RestartRequired : HistoryOnlineSearchResult
    data object PermissionRequired : HistoryOnlineSearchResult
    data object Unavailable : HistoryOnlineSearchResult
    data object Inactive : HistoryOnlineSearchResult
}

internal sealed interface HistoryEnablePermission {
    data object Granted : HistoryEnablePermission
    data class NeedsVerification(val capabilities: HistoryDeviceCapabilities) : HistoryEnablePermission
    data object Unavailable : HistoryEnablePermission
}

private const val MISSING_SNAPSHOT = "missing_local_history_snapshot"

internal fun HistoryCloudDao.operationForUpload(op: HistoryOperation, metadata: LocalHistoryMetadata?): HistoryOperation? {
    if (op.metadataRevision == null) return op
    val payload = checkNotNull(metadata).operationPayload(op)
    if (payload != null) return op.copy(payload = payload, metadataRevision = null)
    quarantineOperation(op.viewerUid, op.operationId, op.orderId, "prepare", MISSING_SNAPSHOT)
    return null
}

internal fun HistoryCloudDao.workMetaForUpload(task: HistoryWorkMetaTask, metadata: LocalHistoryMetadata?): String? {
    if (task.metadataRevision == null) return task.payload
    val payload = checkNotNull(metadata).workMetaPayload(task)
    if (payload == null) quarantineWorkMeta(task, "work_meta_prepare", MISSING_SNAPSHOT)
    return payload
}

@Singleton
class HistorySync @Inject constructor(
    private val database: Lazy<AppDatabase>,
    private val history: BrowseHistory,
    private val settings: SettingsProvider,
    private val transport: HistoryV2Transport,
    private val deviceAccess: Lazy<HistoryDeviceAccess>,
) {
    private val dao get() = database.get().cloudHistoryDao()
    private val serial = Mutex()
    private val sessionProjection = HistorySessionProjection()
    private var queueRetry: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = MutableSharedFlow<HistoryViewer>(replay = 1, extraBufferCapacity = 1)
    private val workMetaWake = MutableSharedFlow<HistoryViewer>(replay = 1, extraBufferCapacity = 1)
    private val _changed = MutableSharedFlow<HistoryViewer>(extraBufferCapacity = 1)

    @Volatile private var firstDeviceOutcome: Pair<HistoryViewer, HistorySyncOutcome>? = null

    @Volatile private var permissionLostFor: HistoryViewer? = null

    @Volatile private var workMetaUnsupportedFor: Pair<HistoryViewer, Long>? = null
    val changed = _changed.asSharedFlow()

    init {
        scope.launch {
            history.viewer.collectLatest { viewer ->
                sessionProjection.clear()
                firstDeviceOutcome = null
                permissionLostFor = null
                workMetaUnsupportedFor = null
                if (viewer.uid <= 0) return@collectLatest
                val firstDevice = FirstDeviceAttempt()
                wake.filter { it == viewer }.onStart { emit(viewer) }.collect {
                    work {
                        serial.withLock {
                            if (!hasCredentials(viewer)) {
                                enrollFirstDevice(viewer, firstDevice)
                                if (!history.syncRequested()) return@withLock
                            }
                            if (hasCredentials(viewer)) {
                                permissionLostFor = null
                                when (network { transport.capability(viewer) }) {
                                    true -> {
                                        workMetaWake.tryEmit(viewer)
                                        try {
                                            drainQueue(viewer)
                                        } catch (error: HistorySnapshotReadException) {
                                            Timber.w(error)
                                            retryQueue(viewer)
                                        }
                                    }
                                    null -> retryQueue(viewer)
                                    false -> Unit
                                }
                                recordPermissionLoss(viewer)
                            }
                        }
                    }
                }
            }
        }
        startWorkMetaQueue()
    }

    private fun startWorkMetaQueue() {
        scope.launch {
            history.viewer.collectLatest { viewer ->
                if (viewer.uid <= 0) return@collectLatest
                workMetaWake.filter { it == viewer }.onStart { emit(viewer) }.collect {
                    work { drainWorkMeta(viewer) }
                }
            }
        }
    }

    fun wakeQueue(viewer: HistoryViewer) {
        if (viewer.uid > 0) wake.tryEmit(viewer)
    }

    suspend fun available(viewer: HistoryViewer): Boolean =
        current(viewer) && network { transport.capability(viewer) } == true

    internal fun canOfferOnlineSearch(viewer: HistoryViewer): Boolean =
        current(viewer) && transport.knownCapability(viewer) != false

    fun hasCredentials(viewer: HistoryViewer): Boolean = current(viewer) && transport.hasCredentials(viewer)

    internal suspend fun checkEnablePermission(viewer: HistoryViewer): HistoryEnablePermission =
        withContext(Dispatchers.IO) {
            work {
                serial.withLock {
                    if (!current(viewer) || !transport.capability(viewer)) {
                        return@withLock HistoryEnablePermission.Unavailable
                    }
                    if (hasCredentials(viewer)) {
                        val response = transport.changes(viewer, after = null)
                        response.errorBody()?.close()
                        if (response.isSuccessful && response.body() != null) {
                            return@withLock HistoryEnablePermission.Granted
                        }
                        if (hasCredentials(viewer)) return@withLock HistoryEnablePermission.Unavailable
                    }

                    val access = deviceAccess.get()
                    fun mayRequest(): Boolean = current(viewer) && !hasCredentials(viewer)
                    if (access.resumeDevice(viewer, ::mayRequest) || access.upgradeLegacyDevice(viewer, ::mayRequest)) {
                        return@withLock HistoryEnablePermission.Granted
                    }
                    if (access.firstDeviceEnrollmentEnabled(viewer, ::mayRequest)) {
                        try {
                            val claim = access.prepareFirstDevice(viewer, ::mayRequest)
                            if (claim != null && access.claimFirstDevice(viewer, claim, ::mayRequest)) {
                                return@withLock HistoryEnablePermission.Granted
                            }
                        } catch (failure: HistoryDeviceException) {
                            if (failure.status != 403 || failure.reason != "history_first_device_ineligible") {
                                throw failure
                            }
                        }
                    }
                    if (hasCredentials(viewer)) return@withLock HistoryEnablePermission.Granted
                    HistoryEnablePermission.NeedsVerification(access.capabilities(viewer))
                }
            } ?: HistoryEnablePermission.Unavailable
        }

    internal suspend fun hasCompleteCloudCoverage(viewer: HistoryViewer, types: List<String>): Boolean =
        withContext(Dispatchers.IO) {
            if (!current(viewer) || !history.syncRequested() || !hasCredentials(viewer)) return@withContext false
            val typeScope = types.distinct().sorted().joinToString(",")
            val now = System.currentTimeMillis()
            if (!canRead(viewer)) {
                return@withContext sessionProjection.hasCompleteCoverage(viewer, typeScope, now, COVERAGE_TTL_MS)
            }
            if (dao.syncState(viewer.uid)?.changesCursor.isNullOrBlank()) return@withContext false
            val coverage = dao.coverage(viewer.uid, typeScope) ?: return@withContext false
            canRead(viewer) && coverage.endOfCloud && !coverage.dirty && now - coverage.checkedAt in 0 until COVERAGE_TTL_MS
        }

    internal suspend fun searchOnline(
        viewer: HistoryViewer,
        types: List<String>,
        query: String,
        before: String? = null,
        expectedGeneration: String? = null,
    ): HistoryOnlineSearchResult = withContext(Dispatchers.IO) {
        fun active(): Boolean = current(viewer) && history.syncRequested()
        val keyword = query.trim()
        val scope = types.distinct().sorted()
        if (!active() || scope.isEmpty() || !scope.all { it in BrowseHistory.TYPES } ||
            keyword.isEmpty() || keyword.length > HISTORY_ONLINE_SEARCH_QUERY_MAX || '\u0000' in keyword
        ) {
            return@withContext HistoryOnlineSearchResult.Inactive
        }
        if (before != null && expectedGeneration.isNullOrBlank()) {
            return@withContext HistoryOnlineSearchResult.RestartRequired
        }

        try {
            val available = transport.capability(viewer)
            if (!active()) return@withContext HistoryOnlineSearchResult.Inactive
            if (!available) return@withContext HistoryOnlineSearchResult.Unavailable
            if (!hasCredentials(viewer)) return@withContext HistoryOnlineSearchResult.PermissionRequired
            val response = transport.search(viewer, scope, keyword, before)
            val error = response.errorBody()?.use { body ->
                runCatching { JsonParser.parseReader(body.charStream()).asJsonObject["error"]?.asString }.getOrNull()
            }
            if (!active()) return@withContext HistoryOnlineSearchResult.Inactive
            if (!hasCredentials(viewer) || error == "history_verification_required") {
                recordPermissionLoss(viewer)
                return@withContext HistoryOnlineSearchResult.PermissionRequired
            }
            if (before != null && (response.code() == 409 || response.code() == 410 || error == "invalid_cursor")) {
                return@withContext HistoryOnlineSearchResult.RestartRequired
            }
            val page = response.body() ?: return@withContext HistoryOnlineSearchResult.Unavailable
            if (expectedGeneration != null && expectedGeneration != page.generation) {
                return@withContext HistoryOnlineSearchResult.RestartRequired
            }
            val result = projectSearchPage(viewer, scope, before, page)
            when {
                !active() -> HistoryOnlineSearchResult.Inactive
                !hasCredentials(viewer) -> HistoryOnlineSearchResult.PermissionRequired
                else -> result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (active()) HistoryOnlineSearchResult.Unavailable else HistoryOnlineSearchResult.Inactive
        }
    }

    private fun projectSearchPage(
        viewer: HistoryViewer,
        scope: List<String>,
        before: String?,
        page: HistoryV2Window,
    ): HistoryOnlineSearchResult {
        val partial = page.status == "partial"
        val observed = page.observedThrough.toLongOrNull()
        if (page.generation.isBlank() || page.before != before || observed == null || observed < 0 ||
            page.items.size > 30 || (!partial && page.status != "complete") ||
            (page.nextCursor != null && (page.nextCursor.isBlank() || page.items.isEmpty()))
        ) {
            return HistoryOnlineSearchResult.Unavailable
        }
        val sameGeneration = dao.syncState(viewer.uid)?.generation == page.generation
        val rows = mutableListOf<HistoryRecord>()
        val seen = hashSetOf<HistoryTarget>()
        for (item in page.items) {
            val id = item.targetId.toLongOrNull()
            val time = item.viewedAt?.toLongOrNull()
            val version = item.rowVersion?.toLongOrNull()
            if (id == null || id <= 0 || time == null || time <= 0 ||
                version == null || version !in 0..observed || item.targetType !in scope ||
                !seen.add(HistoryTarget(item.targetType, id))
            ) {
                return HistoryOnlineSearchResult.Unavailable
            }
            if (!dao.isCloudVisible(viewer.uid, item.targetType, id, version.takeIf { sameGeneration })) continue
            rows += HistoryRecord(
                viewerUid = viewer.uid,
                targetType = item.targetType,
                targetId = id,
                viewedAt = time,
                title = item.title,
                payload = "",
                thumbnailUrl = item.thumbUrl,
                name = item.name,
            )
        }
        return HistoryOnlineSearchResult.Page(rows, page.nextCursor.takeUnless { partial }, page.generation, partial)
    }

    suspend fun clearCloud(viewer: HistoryViewer): Boolean = withContext(Dispatchers.IO) {
        serial.withLock {
            if (!hasCredentials(viewer) || network { transport.capability(viewer) } != true) return@withLock false
            if (!current(viewer)) return@withLock false
            val operation = HistoryOperation(
                operationId = UUID.randomUUID().toString(),
                viewerUid = viewer.uid,
                capturedGeneration = viewer.generation,
                createdAt = System.currentTimeMillis(),
                op = "clear_cloud",
            )
            database.get().localHistoryDao().enqueue(operation)
            wakeQueue(viewer)
            true
        }
    }

    fun project(
        viewer: HistoryViewer,
        types: List<String>,
        search: String?,
        before: HistoryCursor?,
        limit: Int,
    ): List<HistoryRecord> =
        if (!current(viewer) || !history.syncRequested() || canRead(viewer)) {
            emptyList()
        } else {
            sessionProjection.page(viewer, types, search, before, limit) { row, version ->
                dao.isCloudVisible(viewer.uid, row.targetType, row.targetId, version)
            }
        }

    suspend fun reconcile(
        viewer: HistoryViewer,
        types: List<String>,
        boundary: HistoryCursor?,
        visible: List<HistoryTarget>,
        forceHead: Boolean = false,
        poll: Boolean = false,
    ): HistorySyncOutcome = withContext(Dispatchers.IO) {
        var usedScope = false
        val outcome = work {
            serial.withLock {
                if (!current(viewer) || !history.syncRequested()) return@withLock HistorySyncOutcome.Idle
                if (!hasCredentials(viewer)) return@withLock missingPermissionOutcome(viewer)
                usedScope = true
                permissionLostFor = null
                when (network { transport.capability(viewer) }) {
                    false -> return@withLock HistorySyncOutcome.Idle
                    null -> return@withLock HistorySyncOutcome.Retry
                    true -> Unit
                }
                if (!canRead(viewer)) {
                    val outcome = network {
                        sessionProjection.reconcile(viewer, types, boundary, visible, forceHead, poll, transport) {
                            current(viewer) && history.syncRequested() && !canRead(viewer)
                        }
                    } ?: HistorySyncOutcome.Retry
                    if (current(viewer) && outcome != HistorySyncOutcome.Idle) _changed.tryEmit(viewer)
                    return@withLock outcome
                }
                val changes = pullChanges(viewer)
                if (changes == null) return@withLock HistorySyncOutcome.Retry
                val state = dao.syncState(viewer.uid) ?: return@withLock HistorySyncOutcome.Retry
                val typeScope = types.distinct().sorted().joinToString(",")
                val coverage = dao.coverage(viewer.uid, typeScope)
                if (poll && coverage != null && !coverage.dirty) {
                    return@withLock if (changes) HistorySyncOutcome.Updated else HistorySyncOutcome.Idle
                }
                val start = forceHead || coverage == null || coverage.dirty ||
                    System.currentTimeMillis() - coverage.checkedAt >= COVERAGE_TTL_MS
                val advance = !start && coverage != null && !coverage.endOfCloud && boundary != null &&
                    (coverage.boundary?.let { boundary.atOrPast(it) } ?: true)
                var updated = changes
                var keys = visible
                if (start || advance) {
                    val before = if (start) null else coverage?.nextCursor
                    val response = network { transport.windows(viewer, types, before) }
                    val page = response?.usableBody()
                    if (page == null || !canRead(viewer) || page.generation != state.generation) {
                        if (response?.code() == 409 && canRead(viewer)) {
                            pullChanges(viewer, reset = true)
                        }
                        return@withLock HistorySyncOutcome.Retry
                    }
                    val rows = page.items.mapNotNull { item ->
                        val id = item.targetId.toLongOrNull() ?: return@mapNotNull null
                        val time = item.viewedAt?.toLongOrNull() ?: return@mapNotNull null
                        val version = item.rowVersion?.toLongOrNull() ?: return@mapNotNull null
                        HistoryCloudSummary(item.targetType, id, time, item.title, item.name, item.thumbUrl, version)
                    }
                    val observed = page.observedThrough.toLongOrNull() ?: return@withLock HistorySyncOutcome.Retry
                    val complete = page.status == "complete" && rows.size == page.items.size
                    updated = dao.applyWindow(
                        viewer.uid, state.generation, typeScope, types, before,
                        if (start) null else coverage?.boundary, page.nextCursor, observed,
                        complete, rows, System.currentTimeMillis(),
                    ) || updated
                    if (updated && current(viewer)) _changed.tryEmit(viewer)
                    if (!complete) return@withLock HistorySyncOutcome.Retry
                    if (poll || keys.isEmpty()) keys = rows.take(8).map { HistoryTarget(it.targetType, it.targetId) } + keys
                }
                if (!canRead(viewer)) return@withLock HistorySyncOutcome.Idle
                val missing = dao.missingSnapshots(viewer.uid, keys.distinct().take(20))
                if (missing.isNotEmpty()) {
                    val details = network {
                        transport.details(viewer, missing.map { HistoryV2Key(it.type, it.id.toString()) }).usableBody()
                    } ?: return@withLock HistorySyncOutcome.Retry
                    if (canRead(viewer) && details.generation == state.generation) {
                        val rows = details.items.mapNotNull { item ->
                            if (item.status != "found" || item.payload == null) return@mapNotNull null
                            val id = item.targetId.toLongOrNull() ?: return@mapNotNull null
                            val time = item.viewedAt?.toLongOrNull() ?: return@mapNotNull null
                            val version = item.rowVersion?.toLongOrNull() ?: return@mapNotNull null
                            HistoryCloudDetail(item.targetType, id, time, version, item.payload.toString())
                        }
                        val observed = details.observedThrough.toLongOrNull() ?: return@withLock HistorySyncOutcome.Retry
                        val updatedDetails = history.metadata?.applyCloudDetails(database.get(), viewer.uid, state.generation, observed, rows)
                            ?: dao.applyDetails(viewer.uid, state.generation, observed, rows)
                        if (updatedDetails > 0) {
                            updated = true
                            if (current(viewer)) _changed.tryEmit(viewer)
                        }
                        if (details.status == "partial") return@withLock HistorySyncOutcome.Retry
                    }
                }
                if (updated && current(viewer)) HistorySyncOutcome.Updated else HistorySyncOutcome.Idle
            }
        } ?: HistorySyncOutcome.Retry
        if (outcome == HistorySyncOutcome.Retry && usedScope && recordPermissionLoss(viewer)) {
            HistorySyncOutcome.PermissionRequired
        } else {
            outcome
        }
    }

    private fun recordPermissionLoss(viewer: HistoryViewer): Boolean {
        if (!current(viewer) || !history.syncRequested() || hasCredentials(viewer)) return false
        if (permissionLostFor != viewer) {
            permissionLostFor = viewer
            _changed.tryEmit(viewer)
        }
        return true
    }

    private fun missingPermissionOutcome(viewer: HistoryViewer): HistorySyncOutcome =
        if (permissionLostFor == viewer) {
            HistorySyncOutcome.PermissionRequired
        } else {
            firstDeviceOutcome?.takeIf { it.first == viewer }?.second ?: HistorySyncOutcome.Idle
        }

    private fun reportFirstDeviceOutcome(viewer: HistoryViewer, outcome: HistorySyncOutcome) {
        if (!current(viewer) || !history.syncRequested()) return
        val result = viewer to outcome
        if (firstDeviceOutcome != result) {
            firstDeviceOutcome = result
            _changed.tryEmit(viewer)
        }
    }

    private suspend fun pullChanges(viewer: HistoryViewer, reset: Boolean = false): Boolean? {
        var updated = false
        repeat(4) { index ->
            if (!canRead(viewer)) return null
            val state = dao.syncState(viewer.uid)
            val changeCursor = if (reset && index == 0) null else state?.changesCursor?.takeIf { it.isNotEmpty() }
            val changes = network { transport.changes(viewer, changeCursor).usableBody() } ?: return null
            if (!canRead(viewer)) return null
            val through = changes.observedThrough.toLongOrNull() ?: return null
            val events = changes.changes.map { change ->
                val seq = change.seq.toLongOrNull() ?: return null
                HistoryCloudChange(seq, change.op, change.targetType, change.targetId?.toLongOrNull(), change.enabled)
            }
            val applied = dao.applyChanges(
                viewer.uid,
                changes.generation,
                state?.changesCursor,
                changes.through,
                through,
                changes.base,
                changes.resetRequired,
                events,
            )
            if (!applied) return null
            if (changes.resetRequired || events.isNotEmpty()) {
                updated = true
                if (current(viewer)) _changed.tryEmit(viewer)
            }
            if (!changes.hasMore) return updated
        }
        return null
    }

    private class FirstDeviceAttempt {
        var claim: HistoryDeviceClaim? = null
        var nextSilentCheckAt = 0L
        var denied = false
        var nextAttemptAt = 0L
        var retryDelay = FIRST_DEVICE_RETRY_MS
    }

    private suspend fun enrollFirstDevice(viewer: HistoryViewer, attempt: FirstDeviceAttempt) {
        fun mayRequest(): Boolean = current(viewer) && history.syncRequested() && !hasCredentials(viewer)
        if (!mayRequest()) return
        val known = firstDeviceOutcome?.takeIf { it.first == viewer }?.second
        val now = SystemClock.elapsedRealtime()
        if (attempt.denied && now < attempt.nextSilentCheckAt &&
            (known == HistorySyncOutcome.Idle || known == HistorySyncOutcome.PermissionRequired)
        ) {
            return
        }
        val remaining = attempt.nextAttemptAt - now
        if (remaining > 0) {
            retryQueue(viewer, remaining)
            return
        }

        try {
            val access = deviceAccess.get()
            if (now >= attempt.nextSilentCheckAt) {
                if (access.resumeDevice(viewer, ::mayRequest) || access.upgradeLegacyDevice(viewer, ::mayRequest)) {
                    if (current(viewer) && history.syncRequested()) _changed.tryEmit(viewer)
                    return
                }
                attempt.nextSilentCheckAt = SystemClock.elapsedRealtime() + SILENT_UPGRADE_RETRY_MS
            }
            val claim = attempt.claim ?: run {
                if (attempt.denied || !access.firstDeviceEnrollmentEnabled(viewer, ::mayRequest)) {
                    if (!mayRequest()) return
                    val interactive = transport.capability(viewer) && mayRequest() && access.capabilities(viewer).pairing
                    if (!mayRequest()) return
                    val outcome = if (interactive) HistorySyncOutcome.PermissionRequired else HistorySyncOutcome.Idle
                    reportFirstDeviceOutcome(viewer, outcome)
                    attempt.nextAttemptAt = SystemClock.elapsedRealtime() + FIRST_DEVICE_FLAG_TTL_MS
                    return
                }
                access.prepareFirstDevice(viewer, ::mayRequest)?.also { attempt.claim = it } ?: return
            }
            if (access.claimFirstDevice(viewer, claim, ::mayRequest)) {
                attempt.claim = null
                if (current(viewer) && history.syncRequested()) _changed.tryEmit(viewer)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is HistoryDeviceException) {
                if (failure.status == 403 && failure.reason == "history_first_device_ineligible") {
                    attempt.claim = null
                    attempt.denied = true
                    wakeQueue(viewer)
                    return
                }
                if (failure.status == 410 || failure.reason == "history_device_proof_invalid") {
                    attempt.claim = null
                }
            }
            reportFirstDeviceOutcome(viewer, HistorySyncOutcome.Retry)
            val delay = attempt.retryDelay
            attempt.nextAttemptAt = SystemClock.elapsedRealtime() + delay
            attempt.retryDelay = (delay * 2).coerceAtMost(FIRST_DEVICE_MAX_RETRY_MS)
            if (mayRequest()) retryQueue(viewer, delay)
        }
    }

    private suspend fun drainQueue(viewer: HistoryViewer) {
        if (!current(viewer)) return
        val oldest = System.currentTimeMillis() - MAX_REPLAY_MS
        val state = dao.syncState(viewer.uid)
        if (canRead(viewer) && state?.changesCursor.isNullOrEmpty()) {
            if (pullChanges(viewer) == null) return retryQueue(viewer)
        } else if (state == null && !seedMutationBaseline(viewer)) {
            return retryQueue(viewer)
        }
        repeat(12) {
            if (!current(viewer)) return
            when (val head = dao.inspectNextOperation(viewer.uid, oldest, history.syncRequested())) {
                null -> return
                is HistoryQueueHead.Expired -> {
                    dao.discardOperation(viewer.uid, head.operation.operationId, head.operation.orderId)
                }
                HistoryQueueHead.Quarantined -> Unit
                is HistoryQueueHead.NeedsPrecheck -> {
                    if (!history.syncRequested()) return
                    val op = dao.operationForUpload(head.operation, history.metadata) ?: return@repeat
                    val payload = op.payload?.let { raw -> runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() }
                    val targetType = op.targetType
                    val targetIdStr = op.targetId?.toString()
                    val precheck = when {
                        isWorkMetaUnsupported(viewer) -> PrecheckOutcome.Unsupported
                        payload != null && targetType != null && targetIdStr != null ->
                            precheckWorkMeta(viewer, targetType, targetIdStr, payload)
                        else -> PrecheckOutcome.Fallback
                    }
                    if (!current(viewer) || !hasCredentials(viewer) || !history.syncRequested()) return
                    val useViewerState = precheck == PrecheckOutcome.SkipMeta
                    val viewerState = if (useViewerState) extractHistoryViewerState(payload) else null
                    val ready = dao.commitPrecheckedOperation(
                        viewer.uid,
                        op.operationId,
                        op.orderId,
                        viewerState?.toString(),
                        useViewerState,
                    ) ?: return@repeat
                    if (!sendMutation(viewer, ready, precheck)) return
                }
                is HistoryQueueHead.Ready -> {
                    if (!sendMutation(viewer, head.prepared, precheck = null)) return
                }
            }
        }
        retryQueue(viewer, 1_000)
    }

    private enum class PrecheckOutcome { SkipMeta, NeedSubmit, Unsupported, Fallback }

    private suspend fun precheckWorkMeta(
        viewer: HistoryViewer,
        targetType: String,
        targetId: String,
        payload: JsonObject,
    ): PrecheckOutcome {
        val hint = HistoryWorkMetadata.hint(targetType, payload)
        val checked = try {
            network { transport.checkWorkMeta(viewer, HistoryWorkMetaCheck(targetType, targetId, hint)) }
        } catch (_: JsonParseException) {
            null
        } ?: return PrecheckOutcome.Fallback
        if (!checked.isSuccessful) {
            val code = checked.code()
            checked.errorBody()?.close()
            if (code in WORK_META_UNSUPPORTED_CODES) {
                markWorkMetaUnsupported(viewer)
                return PrecheckOutcome.Unsupported
            }
            return PrecheckOutcome.Fallback
        }
        val body = checked.body()
        if (body?.ok != true) return PrecheckOutcome.Fallback
        return when (body.needMeta) {
            false -> PrecheckOutcome.SkipMeta
            true -> PrecheckOutcome.NeedSubmit
            null -> PrecheckOutcome.Fallback
        }
    }

    private suspend fun sendMutation(
        viewer: HistoryViewer,
        next: HistoryOperationPreparation.Ready,
        precheck: PrecheckOutcome?,
    ): Boolean {
        if (!current(viewer)) return false
        if (!history.syncRequested() && next.operation.op !in setOf("sync_pref", "clear_cloud")) return false
        val op = dao.operationForUpload(next.operation, history.metadata) ?: return true
        val payload = op.payload?.let { raw -> runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() }
        val sent = network {
            transport.mutate(
                viewer,
                HistoryV2Mutation(
                    op.operationId,
                    next.base,
                    if (op.op == "clear_cloud") "clear_all" else op.op,
                    op.targetType,
                    op.targetId?.toString(),
                    op.viewedAt?.toString(),
                    payload,
                    op.enabled,
                    next.payloadMode,
                )
            )
        } ?: run {
            retryQueue(viewer)
            return false
        }
        if (!current(viewer)) {
            sent.errorBody()?.close()
            return false
        }
        if (sent.code() == 429 || sent.code() >= 500) {
            sent.errorBody()?.close()
            retryQueue(viewer)
            return false
        }
        if (sent.code() == 400 || sent.code() == 413) {
            val error = sent.historyReceipt()?.error
            if (sent.code() == 400 && (error == "invalid_payload_encoding" || error == HISTORY_INVALID_PAYLOAD_KEY)) {
                dao.quarantineOperation(viewer.uid, op.operationId, op.orderId, "upload", error)
            } else {
                dao.discardOperation(viewer.uid, op.operationId, op.orderId)
            }
            return true
        }
        val receipt = sent.historyReceipt()
        if (receipt?.resetRequired == true || receipt?.status == "reset_required") {
            if (!seedMutationBaseline(viewer)) {
                retryQueue(viewer)
                return false
            }
            dao.discardOperation(viewer.uid, op.operationId, op.orderId)
            return true
        }
        fun retryIfAuthorized(): Boolean {
            if (hasCredentials(viewer)) retryQueue(viewer)
            return false
        }
        val through = receipt?.observedThrough?.toLongOrNull()?.takeIf { it >= 0 }
            ?: return retryIfAuthorized()
        if (receipt.status !in setOf("accepted", "conflict", "operation_id_reused") ||
            receipt.operationId != op.operationId || receipt.generation != next.generation
        ) {
            return retryIfAuthorized()
        }
        val accepted = receipt.status == "accepted"
        val base = receipt.through?.takeIf { it.isNotBlank() }
        if (accepted && base == null) return retryIfAuthorized()
        val enqueueWorkMeta = accepted &&
            next.payloadMode == null &&
            precheck != PrecheckOutcome.Unsupported &&
            op.op == "upsert" &&
            history.syncRequested()
        val workMetaPayload = if (enqueueWorkMeta) {
            HistoryWorkMetadata.snapshot(op.targetType, op.targetId, payload?.toString())
        } else {
            null
        }
        val finished = database.get().runInTransaction<Boolean> {
            val revision = workMetaPayload?.let { history.metadata?.storeWorkMeta(op, it) }
            dao.finishOperation(
                viewer.uid,
                op.operationId,
                op.orderId,
                next.generation,
                through,
                base,
                accepted,
                if (revision == null) workMetaPayload else "",
                workMetaNeedsSubmit = precheck == PrecheckOutcome.NeedSubmit,
                workMetaRevision = revision,
            )
        }
        if (finished && workMetaPayload != null) workMetaWake.tryEmit(viewer)
        if (finished && accepted && op.op in setOf("delete_one", "clear_type", "clear_all", "clear_cloud") &&
            current(viewer)
        ) {
            _changed.tryEmit(viewer)
        }
        return true
    }

    private suspend fun drainWorkMeta(viewer: HistoryViewer) {
        var hadCredentials = false
        while (canUploadWorkMeta(viewer)) {
            hadCredentials = true
            dao.expireWorkMeta(viewer.uid, System.currentTimeMillis() - MAX_REPLAY_MS)
            val task = dao.nextWorkMeta(viewer.uid) ?: return
            when (network { transport.capability(viewer) }) {
                false -> return
                null -> {
                    delay(WORK_META_RETRY_MS)
                    continue
                }
                true -> Unit
            }
            val retryAfter = try {
                uploadWorkMeta(viewer, task)
            } catch (error: HistorySnapshotReadException) {
                Timber.w(error)
                WORK_META_RETRY_MS
            } catch (_: JsonParseException) {
                WORK_META_RETRY_MS
            }
            if (retryAfter != null) delay(retryAfter)
        }
        if (hadCredentials) recordPermissionLoss(viewer)
    }

    private suspend fun uploadWorkMeta(viewer: HistoryViewer, task: HistoryWorkMetaTask): Long? {
        val raw = dao.workMetaForUpload(task, history.metadata) ?: return null
        val payload = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        if (payload == null) {
            dao.quarantineWorkMeta(task, "work_meta_prepare", "invalid_payload")
            return null
        }
        val targetId = task.targetId.toString()
        if (!task.needsSubmit) {
            val request = HistoryWorkMetaCheck(task.targetType, targetId, HistoryWorkMetadata.hint(task.targetType, payload))
            val checked = network { transport.checkWorkMeta(viewer, request) } ?: return WORK_META_RETRY_MS
            if (!canUploadWorkMeta(viewer)) {
                checked.errorBody()?.close()
                return null
            }
            if (!checked.isSuccessful) return handleWorkMetaFailure(viewer, task, checked, "work_meta_check")
            val result = checked.body()
            if (result?.ok != true || result.needMeta == null) return WORK_META_RETRY_MS
            if (!result.needMeta) {
                dao.discardWorkMeta(task.viewerUid, task.orderId)
                return null
            }
        }

        if (!canUploadWorkMeta(viewer) || dao.markWorkMetaNeeded(task.viewerUid, task.orderId) == 0) return null
        val request = HistoryWorkMetaSubmit(task.targetType, targetId, payload)
        val submitted = network { transport.submitWorkMeta(viewer, request) } ?: return WORK_META_RETRY_MS
        if (!canUploadWorkMeta(viewer)) {
            submitted.errorBody()?.close()
            return null
        }
        if (!submitted.isSuccessful) return handleWorkMetaFailure(viewer, task, submitted, "work_meta_submit")
        if (submitted.body()?.ok != true) return WORK_META_RETRY_MS
        dao.discardWorkMeta(task.viewerUid, task.orderId)
        return null
    }

    private fun handleWorkMetaFailure(
        viewer: HistoryViewer,
        task: HistoryWorkMetaTask,
        response: Response<*>,
        stage: String,
    ): Long? {
        if (response.code() == 400 || response.code() == 413) {
            val error = response.errorBody()?.use { body ->
                runCatching { JsonParser.parseReader(body.charStream()).asJsonObject["error"]?.asString }.getOrNull()
            }
            if (error != null && error in setOf("invalid_target", "invalid_payload", HISTORY_INVALID_PAYLOAD_KEY, "payload_too_large")) {
                dao.quarantineWorkMeta(task, stage, error)
            } else {
                dao.discardWorkMeta(task.viewerUid, task.orderId)
            }
            return null
        }

        val code = response.code()
        response.errorBody()?.close()
        if (code in WORK_META_UNSUPPORTED_CODES) {
            // This server has already received the full mutation for every queued snapshot.
            markWorkMetaUnsupported(viewer)
            dao.clearWorkMeta(task.viewerUid)
            return null
        }
        val waitSeconds = response.headers()["Retry-After"]?.toLongOrNull()?.coerceIn(1, 86_400)
        return waitSeconds?.times(1_000) ?: WORK_META_RETRY_MS
    }

    private fun isWorkMetaUnsupported(viewer: HistoryViewer): Boolean =
        workMetaUnsupportedFor?.let { it.first == viewer && it.second > SystemClock.elapsedRealtime() } == true

    private fun markWorkMetaUnsupported(viewer: HistoryViewer) {
        workMetaUnsupportedFor = viewer to (SystemClock.elapsedRealtime() + COVERAGE_TTL_MS)
    }

    private fun canUploadWorkMeta(viewer: HistoryViewer): Boolean =
        history.syncRequested() && hasCredentials(viewer) && transport.knownCapability(viewer) != false

    private suspend fun seedMutationBaseline(viewer: HistoryViewer): Boolean {
        val head = network { transport.changes(viewer, null).usableBody() } ?: return false
        if (!current(viewer) || !head.resetRequired) return false
        val through = head.observedThrough.toLongOrNull() ?: return false
        dao.seedMutationBaseline(viewer.uid, head.generation, head.base, through)
        return true
    }

    private fun retryQueue(viewer: HistoryViewer, waitMs: Long = 30_000) {
        queueRetry?.cancel()
        queueRetry = scope.launch {
            delay(waitMs)
            if (current(viewer)) wakeQueue(viewer)
        }
    }

    private fun HistoryCursor.atOrPast(other: HistoryCursor): Boolean =
        time < other.time || (time == other.time && (type > other.type || (type == other.type && id <= other.id)))

    private fun current(viewer: HistoryViewer): Boolean =
        viewer.uid > 0L && history.isCurrentViewer(viewer)

    private fun canRead(viewer: HistoryViewer): Boolean =
        current(viewer) && history.syncRequested() && settings.current()?.isSaveViewHistory == true

    private suspend fun <T> network(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: IOException) {
        null
    } catch (_: HttpException) {
        null
    }

    private suspend fun <T> work(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Timber.w(error, "History sync temporarily unavailable")
        null
    }

    private companion object {
        const val MAX_REPLAY_MS = 14L * 86_400_000
        const val WORK_META_RETRY_MS = 30_000L
        const val COVERAGE_TTL_MS = 15L * 60_000
        const val FIRST_DEVICE_RETRY_MS = 30_000L
        const val FIRST_DEVICE_MAX_RETRY_MS = 5L * 60_000L
        const val FIRST_DEVICE_FLAG_TTL_MS = 60_000L
        const val SILENT_UPGRADE_RETRY_MS = 30 * 60_000L
        val WORK_META_UNSUPPORTED_CODES = setOf(404, 405, 410, 501)
    }
}
