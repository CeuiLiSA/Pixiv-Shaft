package ceui.pixiv.workmeta

import android.content.Context
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.LocalHistoryMetadata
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
        fun workMetadataStore(): WorkMetadataStore
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dependencies = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java)
        val task = currentCoroutineContext()
        try {
            val downloads = dependencies.downloadMetadata()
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
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Work metadata maintenance failed")
            Result.retry()
        }
    }

    companion object {
        private const val RECLAIM_BUDGET_MS = 10_000L

        @JvmStatic
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresDeviceIdle(true)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<WorkMetadataMaintenance>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "work_metadata_maintenance", ExistingPeriodicWorkPolicy.KEEP, request,
            )
        }
    }
}
