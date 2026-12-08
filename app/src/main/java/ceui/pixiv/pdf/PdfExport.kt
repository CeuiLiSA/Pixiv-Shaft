package ceui.pixiv.pdf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import java.io.File
import java.util.UUID
import timber.log.Timber

/** 作品详情页「导出为 PDF」的入队入口。 */
object PdfExport {

    fun newInputFile(context: Context): File =
        inputFile(context, "pdf-urls-${UUID.randomUUID()}.txt")

    fun inputFile(context: Context, name: String): File = File(context.noBackupFilesDir, name)

    suspend fun enqueue(
        context: Context,
        uri: Uri,
        urlsFile: File,
        originalQuality: Boolean,
        releasePermission: Boolean,
    ) {
        val request = OneTimeWorkRequestBuilder<PdfExportWorker>()
            .setInputData(
                workDataOf(
                    PdfExportWorker.KEY_URLS_FILE to urlsFile.name,
                    PdfExportWorker.KEY_TARGET_URI to uri.toString(),
                    PdfExportWorker.KEY_ORIGINAL_QUALITY to originalQuality,
                    PdfExportWorker.KEY_RELEASE_PERMISSION to releasePermission,
                )
            )
            // 用户主动发起，优先调度；Worker 启动后再提升为前台服务。
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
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
