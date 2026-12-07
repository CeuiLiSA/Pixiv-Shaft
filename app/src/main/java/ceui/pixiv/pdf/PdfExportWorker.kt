package ceui.pixiv.pdf

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import ceui.lisa.R
import ceui.lisa.activities.MainActivity
import ceui.lisa.utils.GlideUrlChild
import com.bumptech.glide.Glide
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 后台把作品各页图片下载后写进用户选好的 PDF 文件。
 *
 * 下载阶段以前台服务 + 进度通知的形式运行，所以切到别的应用、锁屏或退出任务后
 * 仍会继续，直到 PDF 写完；完成后用一条单独的通知告知结果。
 *
 * 图片统一走 Glide 的 `asFile()` + [GlideUrlChild]：和详情页/下载共用同一份
 * 缓存键、Referer 与图源改写（Pixiv / pixiv.cat / 自定义反代），不会因为导出
 * 另起一套 HTTP 客户端而绕过直连或图片源设置。
 */
class PdfExportWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(
            PROGRESS_NOTIFICATION_ID,
            buildProgressNotification(0, 1),
            foregroundServiceType(),
        )

    override suspend fun doWork(): Result {
        val urlsFile = inputData.getString(KEY_URLS_FILE) ?: return Result.failure()
        val releasePermission = inputData.getBoolean(KEY_RELEASE_PERMISSION, false)
        var target: Uri? = null

        return try {
            target = inputData.getString(KEY_TARGET_URI)?.let(Uri::parse) ?: return Result.failure()
            val originalQuality = inputData.getBoolean(KEY_ORIGINAL_QUALITY, false)
            val urls = withContext(Dispatchers.IO) {
                File(urlsFile).takeIf { it.isFile }
                    ?.readLines()
                    ?.map(String::trim)
                    ?.filter(String::isNotEmpty)
            }
            if (urls.isNullOrEmpty()) return Result.failure()

            val totalPages = urls.size
            val totalSteps = totalPages * 2
            startForeground(totalSteps)

            withContext(Dispatchers.IO) {
                val files = ArrayList<File>(totalPages)
                urls.forEachIndexed { index, url ->
                    val file = download(url) ?: error("page ${index + 1} failed: $url")
                    files += file
                    updateProgress(index + 1, totalSteps)
                }
                // 先写临时 PDF，成功后再复制到用户选的 URI：生成失败时不会留下半个损坏的文件。
                val pdfFile = File(applicationContext.cacheDir, "export_${System.currentTimeMillis()}.pdf")
                try {
                    pdfFile.outputStream().use { output ->
                        PdfStreamWriter.write(files, output, originalQuality) { written ->
                            updateProgress(totalPages + written, totalSteps)
                        }
                    }
                    val output = applicationContext.contentResolver.openOutputStream(target)
                        ?: error("cannot open target: $target")
                    output.use { out -> pdfFile.inputStream().use { it.copyTo(out) } }
                } finally {
                    pdfFile.delete()
                }
            }
            notifyResult(success = true)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OutOfMemoryError) {
            Timber.tag(TAG).w(error, "pdf export out of memory")
            notifyResult(success = false)
            Result.failure()
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "pdf export failed")
            notifyResult(success = false)
            Result.failure()
        } finally {
            File(urlsFile).delete()
            if (releasePermission) {
                target?.let(::releasePersistedPermission)
            }
        }
    }

    /** 前台服务启动失败（例如系统限制后台启动）时不该让整个导出直接失败。 */
    private suspend fun startForeground(totalSteps: Int) {
        try {
            setForeground(
                ForegroundInfo(
                    PROGRESS_NOTIFICATION_ID,
                    buildProgressNotification(0, totalSteps),
                    foregroundServiceType(),
                ),
            )
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "cannot start pdf export foreground service")
        }
    }

    private fun download(url: String): File? = try {
        Glide.with(applicationContext)
            .asFile()
            .load(GlideUrlChild(url))
            .submit()
            .get()
    } catch (error: Exception) {
        Timber.tag(TAG).w(error, "download failed: %s", url)
        null
    }

    @SuppressLint("MissingPermission")
    private fun updateProgress(done: Int, total: Int) {
        try {
            NotificationManagerCompat.from(applicationContext)
                .notify(PROGRESS_NOTIFICATION_ID, buildProgressNotification(done, total))
        } catch (error: SecurityException) {
            Timber.tag(TAG).w(error, "cannot update pdf export notification")
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyResult(success: Boolean) {
        val text = when (success) {
            true -> R.string.export_pdf_complete
            false -> R.string.export_pdf_failed
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_picture_as_pdf_24)
            .setContentTitle(applicationContext.getString(R.string.export_pdf))
            .setContentText(applicationContext.getString(text))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        try {
            NotificationManagerCompat.from(applicationContext)
                .notify(RESULT_NOTIFICATION_ID, notification)
        } catch (error: SecurityException) {
            Timber.tag(TAG).w(error, "cannot post pdf export result notification")
        }
    }

    private fun buildProgressNotification(done: Int, total: Int): Notification {
        ensureChannel()
        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_picture_as_pdf_24)
            .setContentTitle(applicationContext.getString(R.string.export_pdf))
            .setContentText(applicationContext.getString(R.string.export_pdf_progress, done, total))
            .setProgress(total, done, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .build()
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(applicationContext, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        return PendingIntent.getActivity(
            applicationContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                applicationContext.getString(R.string.export_pdf_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun foregroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

    private fun releasePersistedPermission(uri: Uri) {
        try {
            applicationContext.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (error: SecurityException) {
            Timber.tag(TAG).w(error, "cannot release pdf target uri permission")
        }
    }

    companion object {
        const val KEY_URLS_FILE = "urlsFile"
        const val KEY_TARGET_URI = "targetUri"
        const val KEY_ORIGINAL_QUALITY = "originalQuality"
        const val KEY_RELEASE_PERMISSION = "releasePermission"
        private const val TAG = "PdfExport"
        private const val CHANNEL_ID = "pdf_export"
        private const val PROGRESS_NOTIFICATION_ID = 0x50444631
        private const val RESULT_NOTIFICATION_ID = 0x50444632
    }
}
