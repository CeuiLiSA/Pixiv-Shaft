package ceui.pixiv.workmeta

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.LocalHistoryMetadata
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
        fun localHistoryMetadata(): LocalHistoryMetadata
        fun workMetadataStore(): WorkMetadataStore
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dependencies = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java)
        val task = currentCoroutineContext()
        try {
            dependencies.localHistoryMetadata().reconcilePins(dependencies.appDatabase()) { task.ensureActive() }
            repeat(8) {
                task.ensureActive()
                if (dependencies.workMetadataStore().reclaimCooled() == 0) return@withContext Result.success()
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Work metadata maintenance failed")
            Result.retry()
        }
    }

    companion object {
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
