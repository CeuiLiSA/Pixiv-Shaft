package ceui.pixiv.pdf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import ceui.lisa.BuildConfig
import java.io.File
import java.util.UUID
import timber.log.Timber

/** 作品详情页「导出为 PDF」的入队入口。 */
object PdfExport {

    /** Google Play (Lite) 不声明前台服务权限，导出任务走普通 WorkManager 请求。 */
    fun usesForegroundService(isLite: Boolean = BuildConfig.IS_LITE): Boolean = !isLite

    fun newInputFile(context: Context): File =
        inputFile(context, "pdf-urls-${UUID.randomUUID()}.txt")

    fun inputFile(context: Context, name: String): File = File(context.noBackupFilesDir, name)

    internal fun buildWorkRequest(
        uri: Uri,
        urlsFile: File,
        originalQuality: Boolean,
        releasePermission: Boolean,
        useForegroundService: Boolean = usesForegroundService(),
    ): OneTimeWorkRequest {
        val builder = OneTimeWorkRequestBuilder<PdfExportWorker>()
            .setInputData(
                workDataOf(
                    PdfExportWorker.KEY_URLS_FILE to urlsFile.name,
                    PdfExportWorker.KEY_TARGET_URI to uri.toString(),
                    PdfExportWorker.KEY_ORIGINAL_QUALITY to originalQuality,
                    PdfExportWorker.KEY_RELEASE_PERMISSION to releasePermission,
                ),
            )
        if (useForegroundService) {
            // 用户主动发起，优先调度；Worker 启动后再提升为前台服务。
            // API < 31 上 setExpedited 会尝试拉起 SystemForegroundService，Lite 渠道必须跳过。
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        return builder.build()
    }

    suspend fun enqueue(
        context: Context,
        uri: Uri,
        urlsFile: File,
        originalQuality: Boolean,
        releasePermission: Boolean,
    ) {
        val request = buildWorkRequest(
            uri = uri,
            urlsFile = urlsFile,
            originalQuality = originalQuality,
            releasePermission = releasePermission,
        )
        WorkManager.getInstance(context).enqueue(request).await()
    }

    fun deleteTarget(context: Context, uri: Uri) {
        try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (error: Exception) {
            Timber.w(error, "Cannot delete incomplete PDF")
        }
    }

    fun releaseWritePermission(context: Context, uri: Uri) {
        try {
            context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (error: SecurityException) {
            Timber.w(error, "Cannot release PDF document permission")
        }
    }
}
