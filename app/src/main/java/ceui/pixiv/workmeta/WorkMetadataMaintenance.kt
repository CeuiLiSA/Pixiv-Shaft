package ceui.pixiv.workmeta

import android.content.Context
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Params
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.RecordType
import ceui.pixiv.db.WatchLaterRepository
import ceui.pixiv.download.DownloadMetadata
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

class WorkMetadataMaintenance(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun appDatabase(): AppDatabase
        fun downloadMetadata(): DownloadMetadata
        fun localHistoryMetadata(): LocalHistoryMetadata
        fun watchLater(): WatchLaterRepository
        fun workMetadataStore(): WorkMetadataStore
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dependencies = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java)
        val task = currentCoroutineContext()
        try {
            val downloads = dependencies.downloadMetadata()
            if (inputData.getBoolean(INITIAL_WATCH_LATER, false)) {
                if (!adoptWatchLater(dependencies.watchLater()) { task.ensureActive() }) return@withContext Result.retry()
                sharingProgress(applicationContext).edit().putBoolean(WATCH_LATER_COMPLETE, true).apply()
                return@withContext Result.success()
            }
            if (inputData.getBoolean(INITIAL_SHARING, false)) {
                if (!shareHistory(dependencies, initial = true) { task.ensureActive() }) return@withContext Result.retry()
                downloads.reconcilePins { task.ensureActive() }
                return@withContext Result.success()
            }
            if (downloads.recoverPendingDownloads(applicationContext) { task.ensureActive() } > 0) {
                ManagerReactive.pokeDoneTable()
            }
            val store = dependencies.workMetadataStore()
            val now = System.currentTimeMillis()
            val deadline = SystemClock.elapsedRealtime() + RECLAIM_BUDGET_MS
            while (true) {
                task.ensureActive()
                if (!store.reclaimCooled(now).hasMore) break
                if (SystemClock.elapsedRealtime() >= deadline) return@withContext Result.retry()
            }
            dependencies.localHistoryMetadata().reconcilePins(dependencies.appDatabase()) { task.ensureActive() }
            downloads.reconcilePins { task.ensureActive() }
            val watchLater = dependencies.watchLater()
            watchLater.reconcilePins { task.ensureActive() }
            if (sharingProgress(applicationContext).getBoolean(WATCH_LATER_COMPLETE, false) &&
                !adoptWatchLater(watchLater) { task.ensureActive() }
            ) return@withContext Result.retry()
            if (sharingProgress(applicationContext).getBoolean(SHARING_COMPLETE, false) &&
                !shareHistory(dependencies, initial = false) { task.ensureActive() }
            ) return@withContext Result.retry()
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Work metadata maintenance failed")
            Result.retry()
        }
    }

    private fun shareHistory(dependencies: Dependencies, initial: Boolean, checkActive: () -> Unit): Boolean {
        val progress = sharingProgress(applicationContext)
        if (initial && progress.getBoolean(SHARING_COMPLETE, false)) return true
        val db = dependencies.appDatabase()
        val dao = db.localHistoryDao()
        val deadline = SystemClock.elapsedRealtime() + RECLAIM_BUDGET_MS
        var changed = false
        try {
            for (cloud in listOf(false, true)) {
                val cursorKey = if (cloud) "cloud_row" else "local_row"
                var after = progress.getLong(cursorKey, 0)
                if (after == FINISHED_PAGE) continue
                while (true) {
                    checkActive()
                    val page = if (cloud) dao.cloudSharingPage(after, SHARE_BATCH_SIZE, Params.NOVEL_KEY)
                    else dao.localSharingPage(after, SHARE_BATCH_SIZE, Params.NOVEL_KEY)
                    if (page.isEmpty()) {
                        progress.edit().putLong(cursorKey, FINISHED_PAGE).apply()
                        break
                    }
                    for (row in page) {
                        checkActive()
                        val snapshot = dependencies.localHistoryMetadata().prepareSharingRow(db, row, cloud)
                        if (snapshot != null && dependencies.downloadMetadata().shareSnapshot(snapshot) > 0) changed = true
                    }
                    after = page.last().storageRowId
                    progress.edit().putLong(cursorKey, after).apply()
                    if (SystemClock.elapsedRealtime() >= deadline) return false
                }
            }
            progress.edit().remove("local_row").remove("cloud_row").putBoolean(SHARING_COMPLETE, true).apply()
            return true
        } finally {
            if (changed) ManagerReactive.pokeDoneTable()
        }
    }

    private fun adoptWatchLater(repository: WatchLaterRepository, checkActive: () -> Unit): Boolean {
        val progress = sharingProgress(applicationContext)
        val deadline = SystemClock.elapsedRealtime() + RECLAIM_BUDGET_MS
        val types = listOf(RecordType.WATCH_LATER, RecordType.WATCH_LATER_NOVEL)
        for (type in types) {
            val key = "watch_later_cursor_$type"
            var after = progress.getLong(key, 0)
            while (after != FINISHED_PAGE) {
                checkActive()
                after = repository.adoptPage(type, after, checkActive) ?: FINISHED_PAGE
                progress.edit().putLong(key, after).apply()
                if (SystemClock.elapsedRealtime() >= deadline) return false
            }
        }
        val editor = progress.edit()
        types.forEach { editor.remove("watch_later_cursor_$it") }
        editor.apply()
        return true
    }

    companion object {
        private const val RECLAIM_BUDGET_MS = 10_000L
        private const val SHARE_BATCH_SIZE = 32
        private const val FINISHED_PAGE = -1L
        private const val INITIAL_SHARING = "initial_sharing"
        private const val INITIAL_WATCH_LATER = "initial_watch_later"
        private const val WATCH_LATER_COMPLETE = "watch_later_complete"
        private const val SHARING_COMPLETE = "sharing_complete"

        private fun sharingProgress(context: Context) =
            context.getSharedPreferences("work_metadata_sharing", Context.MODE_PRIVATE)

        @JvmStatic
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresDeviceIdle(true)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<WorkMetadataMaintenance>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            val manager = WorkManager.getInstance(context)
            manager.enqueueUniquePeriodicWork("work_metadata_maintenance", ExistingPeriodicWorkPolicy.KEEP, request)
            val progress = sharingProgress(context)
            if (!progress.getBoolean(WATCH_LATER_COMPLETE, false)) {
                val adoption = OneTimeWorkRequestBuilder<WorkMetadataMaintenance>()
                    .setInputData(workDataOf(INITIAL_WATCH_LATER to true))
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .setInitialDelay(10, TimeUnit.SECONDS)
                    .build()
                manager.enqueueUniqueWork("work_metadata_watch_later", ExistingWorkPolicy.KEEP, adoption)
            }
            if (!progress.getBoolean(SHARING_COMPLETE, false)) {
                val adoption = OneTimeWorkRequestBuilder<WorkMetadataMaintenance>()
                    .setInputData(workDataOf(INITIAL_SHARING to true))
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .setInitialDelay(10, TimeUnit.SECONDS)
                    .build()
                manager.enqueueUniqueWork("work_metadata_share_existing", ExistingWorkPolicy.KEEP, adoption)
            }
        }
    }
}
