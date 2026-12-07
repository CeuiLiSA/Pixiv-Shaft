package ceui.pixiv.pdf

import android.content.Context
import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File

/** 作品详情页「导出为 PDF」的入队入口。 */
object PdfExport {

    fun enqueue(
        ctx: Context,
        uri: Uri,
        urls: List<String>,
        originalQuality: Boolean,
        releasePermission: Boolean,
    ) {
        val urlsFile = File(ctx.cacheDir, "pdf_urls_${System.currentTimeMillis()}.txt")
            .apply { writeText(urls.joinToString("\n")) }
        val req = OneTimeWorkRequestBuilder<PdfExportWorker>()
            .setInputData(
                workDataOf(
                    PdfExportWorker.KEY_URLS_FILE to urlsFile.path,
                    PdfExportWorker.KEY_TARGET_URI to uri.toString(),
                    PdfExportWorker.KEY_ORIGINAL_QUALITY to originalQuality,
                    PdfExportWorker.KEY_RELEASE_PERMISSION to releasePermission,
                )
            )
            // 用户在详情页点导出时应用仍在前台，立刻以前台服务启动，切后台也不会被系统打断。
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        // 同一目标文件只保留一个导出任务，避免重复点击时并发写同一个 URI。
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "pdf_${uri.hashCode()}",
            ExistingWorkPolicy.KEEP,
            req,
        )
    }
}
