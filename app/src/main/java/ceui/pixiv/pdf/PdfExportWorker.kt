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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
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

    private val progressNotificationId = (id.hashCode() and 0x1fffffff) or 0x40000000
    private val resultNotificationId = progressNotificationId or 0x20000000

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(
            progressNotificationId,
            buildProgressNotification(0, 1),
            foregroundServiceType(),
        )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val uri = inputData.getString(KEY_TARGET_URI)?.let(Uri::parse) ?: return@withContext Result.failure()
        val fileName = inputData.getString(KEY_URLS_FILE) ?: return@withContext Result.failure()
        val urlsFile = PdfExport.inputFile(applicationContext, fileName)
        val releasePermission = inputData.getBoolean(KEY_RELEASE_PERMISSION, false)
        val originalQuality = inputData.getBoolean(KEY_ORIGINAL_QUALITY, false)
        val success = try {
            val urls = urlsFile.readLines()
            check(urls.isNotEmpty() && urls.none(String::isBlank)) { "No usable PDF page list" }

            val totalSteps = urls.size * 2
            val foreground = startForeground(totalSteps)
            try {
                if (!foreground) updateProgress(0, totalSteps, ongoing = false)
                exportPdf(uri, urls, originalQuality) { done ->
                    updateProgress(done, totalSteps, ongoing = foreground)
                }
                true
            } finally {
                if (!foreground) cancelProgressNotification()
            }
        } catch (cancelled: CancellationException) {
            // 系统抢占后 WorkManager 会用原输入重跑。
            throw cancelled
        } catch (error: OutOfMemoryError) {
            Timber.tag(TAG).w(error, "pdf export out of memory")
            false
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "pdf export failed")
            false
        }
        currentCoroutineContext().ensureActive()
        if (!success) PdfExport.deleteTarget(applicationContext, uri)
        if (releasePermission) PdfExport.releaseWritePermission(applicationContext, uri)
        urlsFile.delete()
        notifyResult(success)
        if (success) Result.success() else Result.failure()
    }

    private suspend fun exportPdf(
        target: Uri,
        urls: List<String>,
        originalQuality: Boolean,
        onProgress: (Int) -> Unit,
    ) {
        val pdfFile = File.createTempFile("pdf-export-", ".pdf", applicationContext.cacheDir)
        try {
            pdfFile.outputStream().use { output ->
                PdfStreamWriter.write(
                    urls.size,
                    output,
                    originalQuality,
                    pageFile = { index ->
                        download(urls[index]).also { onProgress(index * 2 + 1) }
                    },
                    onPageWritten = { written -> onProgress(written * 2) },
                )
            }
            publish(pdfFile, target)
        } finally {
            pdfFile.delete()
        }
    }

    private suspend fun publish(pdfFile: File, target: Uri) {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        val resolver = applicationContext.contentResolver
        val output = resolver.openOutputStream(target, "wt") ?: error("Cannot open PDF target")
        try {
            output.use { out ->
                pdfFile.inputStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var count = input.read(buffer)
                    while (count != -1) {
                        coroutine.ensureActive()
                        out.write(buffer, 0, count)
                        count = input.read(buffer)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // 保留同一文档 URI 供重试，先清空已写入的部分。
            try {
                resolver.openOutputStream(target, "wt")?.close()
            } catch (error: Exception) {
                Timber.tag(TAG).w(error, "cannot reset interrupted PDF")
            }
            throw cancelled
        }
    }

    /** 前台服务启动失败（或 Lite 渠道禁用前台服务）时不该让整个导出直接失败。 */
    private suspend fun startForeground(totalSteps: Int): Boolean {
        if (!PdfExport.usesForegroundService()) return false
        return try {
            setForeground(
                ForegroundInfo(
                    progressNotificationId,
                    buildProgressNotification(0, totalSteps, ongoing = true),
                    foregroundServiceType(),
                ),
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "cannot start pdf export foreground service")
            false
        }
    }

    private suspend fun download(url: String): File {
        val glide = Glide.with(applicationContext)
        val request = glide
            .asFile()
            .load(GlideUrlChild(url))
            .submit()
        return try {
            runInterruptible { request.get() }
        } finally {
            glide.clear(request)
        }
    }

    @SuppressLint("MissingPermission")
    private fun updateProgress(done: Int, total: Int, ongoing: Boolean = true) {
        try {
            NotificationManagerCompat.from(applicationContext)
                .notify(progressNotificationId, buildProgressNotification(done, total, ongoing))
        } catch (error: SecurityException) {
            Timber.tag(TAG).w(error, "cannot update pdf export notification")
        }
    }

    private fun cancelProgressNotification() {
        NotificationManagerCompat.from(applicationContext).cancel(progressNotificationId)
    }

    @SuppressLint("MissingPermission")
    private fun notifyResult(success: Boolean) {
        ensureChannel()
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
                .notify(resultNotificationId, notification)
        } catch (error: SecurityException) {
            Timber.tag(TAG).w(error, "cannot post pdf export result notification")
        }
    }

    private fun buildProgressNotification(done: Int, total: Int, ongoing: Boolean = true): Notification {
        ensureChannel()
        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_picture_as_pdf_24)
            .setContentTitle(applicationContext.getString(R.string.export_pdf))
            .setContentText(applicationContext.getString(R.string.export_pdf_progress, done, total))
            .setProgress(total, done, false)
            .setOngoing(ongoing)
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
        if (PdfExport.usesForegroundService() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

    companion object {
        const val KEY_URLS_FILE = "urlsFile"
        const val KEY_TARGET_URI = "targetUri"
        const val KEY_ORIGINAL_QUALITY = "originalQuality"
        const val KEY_RELEASE_PERMISSION = "releasePermission"
        private const val TAG = "PdfExport"
        private const val CHANNEL_ID = "pdf_export"
    }
}
