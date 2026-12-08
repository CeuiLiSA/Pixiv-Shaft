package ceui.pixiv.db

import android.database.sqlite.SQLiteFullException
import android.os.SystemClock
import ceui.lisa.database.AppDatabase
import dagger.Lazy
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import timber.log.Timber

internal enum class HistoryImportGuide { Hidden, Offer, EntryHint }

internal enum class HistoryImportEnqueueResult { Queued, AlreadyPending, Stale }

@Singleton
class BrowseHistoryImport @Inject constructor(
    private val database: Lazy<AppDatabase>,
    private val history: BrowseHistory,
) {
    private val db get() = database.get()
    private val dao get() = db.historyImportDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    private val unsavedFailures = MutableStateFlow<Map<String, String>>(emptyMap())

    @Synchronized
    fun start() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            history.viewer.collectLatest { owner ->
                if (owner.uid <= 0) return@collectLatest
                progress(owner).map { job ->
                    job?.takeIf { !it.completed && it.failure == null }?.requestId
                }.distinctUntilChanged().retryWhen { error, _ ->
                    if (error !is Exception || error is CancellationException) return@retryWhen false
                    Timber.w(error, "Cannot read browse history import progress")
                    delay(5_000)
                    true
                }.collectLatest { requestId ->
                    if (requestId != null) runImport(owner, requestId)
                }
            }
        }
    }

    internal fun progress(owner: HistoryViewer): Flow<HistoryImportJob?> =
        combine(flow { emitAll(dao.observeJob(owner.uid)) }, unsavedFailures) { job, failures ->
            val failure = job?.requestId?.let(failures::get)
            if (job != null && !job.completed && failure != null) job.copy(failure = failure) else job
        }.distinctUntilChanged()

    internal fun guide(owner: HistoryViewer): Flow<HistoryImportGuide> {
        val hasJob = progress(owner).map { it?.completed == false }.distinctUntilChanged()
        return combine(flow { emitAll(dao.observeGuideChoice()) }, hasJob) { choice, importing ->
            when {
                choice?.hintPending == true -> HistoryImportGuide.EntryHint
                choice != null || importing -> HistoryImportGuide.Hidden
                dao.hasUncoveredWork(owner.uid, false) || dao.hasUncoveredUser(owner.uid, false) ->
                    HistoryImportGuide.Offer
                else -> HistoryImportGuide.Hidden
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    internal suspend fun deferGuide(owner: HistoryViewer): Boolean = withContext(Dispatchers.IO) {
        db.runInTransaction<Boolean> {
            if (!history.isCurrentViewer(owner)) return@runInTransaction false
            if (dao.guideChoice() == null) dao.saveGuideChoice(HistoryImportGuideChoice(hintPending = true))
            true
        }
    }

    internal suspend fun acknowledgeHint(owner: HistoryViewer): Boolean = withContext(Dispatchers.IO) {
        db.runInTransaction<Boolean> {
            if (!history.isCurrentViewer(owner)) return@runInTransaction false
            if (dao.guideChoice()?.hintPending == true) {
                dao.saveGuideChoice(HistoryImportGuideChoice(hintPending = false))
            }
            true
        }
    }

    internal suspend fun enqueue(owner: HistoryViewer, allDevice: Boolean, allowCloud: Boolean): HistoryImportEnqueueResult =
        withContext(Dispatchers.IO) {
            db.runInTransaction<HistoryImportEnqueueResult> {
                if (owner.uid <= 0 || !history.isCurrentViewer(owner)) return@runInTransaction HistoryImportEnqueueResult.Stale
                if (dao.job(owner.uid)?.completed == false) return@runInTransaction HistoryImportEnqueueResult.AlreadyPending
                if (!allDevice) {
                    if (dao.guideChoice() != null) return@runInTransaction HistoryImportEnqueueResult.Stale
                    dao.saveGuideChoice(HistoryImportGuideChoice(hintPending = false))
                }
                dao.clearSkips(owner.uid)
                dao.save(HistoryImportJob(owner.uid, UUID.randomUUID().toString(), allDevice, allowCloud && history.syncRequested()))
                HistoryImportEnqueueResult.Queued
            }
        }

    internal suspend fun retry(owner: HistoryViewer, requestId: String) = withContext(Dispatchers.IO) {
        if (!history.isCurrentViewer(owner)) return@withContext
        if (requestId in unsavedFailures.value) {
            unsavedFailures.update { it - requestId }
        } else {
            dao.setFailure(owner.uid, requestId, null)
        }
    }

    private suspend fun runImport(owner: HistoryViewer, requestId: String) {
        var changed = false
        var queued = false
        var lastUpdate = -UPDATE_INTERVAL_MS
        fun publish() {
            if (changed) history.publishImportedHistory(owner, queued)
            changed = false
            queued = false
            lastUpdate = SystemClock.elapsedRealtime()
        }
        try {
            while (history.isCurrentViewer(owner)) {
                val batch = runBatch(owner, requestId) ?: break
                changed = changed || batch.copied > 0
                queued = queued || batch.queued
                if (changed && SystemClock.elapsedRealtime() - lastUpdate >= UPDATE_INTERVAL_MS) publish()
                yield()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w(error, "Browse history import stopped at its last committed batch")
            val failure = if (error is SQLiteFullException) FAILURE_STORAGE else FAILURE_OTHER
            try {
                dao.setFailure(owner.uid, requestId, failure)
            } catch (writeError: Exception) {
                Timber.w(writeError, "Cannot persist browse history import failure")
                // Retain the committed checkpoint. Disk-full can also prevent storing the error.
                // Allow an explicit retry or a cold start without spinning in this process.
                unsavedFailures.update { it + (requestId to failure) }
            }
        } finally {
            publish()
        }
    }

    internal data class Batch(val copied: Int = 0, val queued: Boolean = false)

    internal fun runBatch(owner: HistoryViewer, requestId: String): Batch? = db.runInTransaction<Batch?> {
        if (!history.isCurrentViewer(owner)) return@runInTransaction null
        val job = dao.job(owner.uid)
            ?.takeIf { it.requestId == requestId && !it.completed && it.failure == null }
            ?: return@runInTransaction null
        val end = FIRST_DEVICE_STAGE + if (job.allDevice) BrowseHistory.TYPES.size else 0
        if (job.stage == end) {
            // A restore can insert an older key behind any of the cursors during the import.
            val remaining = firstUncoveredStage(job)
            dao.save(if (remaining == null) job.copy(completed = true) else job.copy(stage = remaining, lastId = Long.MIN_VALUE))
            if (remaining == null) dao.clearSkips(owner.uid)
            return@runInTransaction Batch()
        }
        val rows = when (job.stage) {
            WORK_STAGE -> dao.works(owner.uid, job.allDevice, job.lastId, BATCH_SIZE)
            USER_STAGE -> dao.users(owner.uid, job.allDevice, job.lastId, BATCH_SIZE)
            else -> dao.device(owner.uid, BrowseHistory.TYPES[job.stage - FIRST_DEVICE_STAGE], job.lastId, BATCH_SIZE)
        }
        if (rows.isEmpty()) {
            dao.save(job.copy(stage = job.stage + 1, lastId = Long.MIN_VALUE))
            return@runInTransaction Batch()
        }
        val sync = job.allowCloud && history.syncRequested() && history.isCurrentViewer(owner)
        val copied = rows.count { history.mergeImportedHistory(owner, it, sync) }
        dao.save(job.copy(lastId = rows.last().targetId, processed = job.processed + rows.size, copied = job.copied + copied))
        Batch(copied, sync && copied > 0)
    }

    private fun firstUncoveredStage(job: HistoryImportJob): Int? {
        if (dao.hasUncoveredWork(job.viewerUid, job.allDevice)) return WORK_STAGE
        if (dao.hasUncoveredUser(job.viewerUid, job.allDevice)) return USER_STAGE
        if (!job.allDevice) return null
        val typeIndex = BrowseHistory.TYPES.indexOfFirst { dao.hasUncoveredDevice(job.viewerUid, it) }
        return if (typeIndex >= 0) FIRST_DEVICE_STAGE + typeIndex else null
    }

    internal companion object {
        const val BATCH_SIZE = 100
        const val FAILURE_STORAGE = "storage"
        const val FAILURE_OTHER = "retry"
        private const val WORK_STAGE = 0
        private const val USER_STAGE = 1
        private const val FIRST_DEVICE_STAGE = 2
        private const val UPDATE_INTERVAL_MS = 500L
    }
}
