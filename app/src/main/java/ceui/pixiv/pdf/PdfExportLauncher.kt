package ceui.pixiv.pdf

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.download.IllustDownload
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import timber.log.Timber

/**
 * 详情页「导出为 PDF」的共用入口。
 *
 * 若用户在「设置 · 下载 → PDF 导出目录」配了默认目录，就直接在该目录新建 PDF；
 * 否则（或目录授权失效时）回退到系统文件选择器。
 *
 * [Fragment.registerForActivityResult] 必须在 Fragment 进入 STARTED 之前调用，所以
 * 这个类要在 Fragment 字段初始化时构造，不能等用户点菜单时才 new。
 */
class PdfExportLauncher(private val fragment: Fragment) {

    private var pendingUrls: List<String>? = null
    private var pendingOriginalQuality = false

    private val notificationPermission = fragment.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // 导出本身不依赖通知权限；拒绝后只是看不到进度通知。
    }

    private val picker = fragment.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        val urls = pendingUrls ?: return@registerForActivityResult
        val originalQuality = pendingOriginalQuality
        pendingUrls = null
        pendingOriginalQuality = false
        val context = fragment.context ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        // 导出在后台 Worker 里写文件；把 URI 权限持久化，避免用户切走、Activity 结束后写入失败。
        val persisted = try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            true
        } catch (error: Exception) {
            Timber.tag("PdfExport").w(error, "cannot persist pdf target uri permission")
            false
        }
        PdfExport.enqueue(context.applicationContext, uri, urls, originalQuality, persisted)
        requestNotificationPermission(context)
        Common.showToast(R.string.export_pdf_started)
    }

    private fun requestNotificationPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * 导出当前作品全部页面。
     *
     * @param originalQuality true 用原图 URL，PDF 里保留原始像素；false 用 large 图，
     *   下载更快、文件更小。
     */
    fun start(illust: Illust, originalQuality: Boolean) {
        val n = illust.page_count
        if (n <= 0) {
            Common.showToast(R.string.export_pdf_no_pages)
            return
        }
        // 多图作品必须有完整 meta_pages，否则 getUrl 会回退到封面，导出成重复的封面页。
        if (n > 1 && illust.meta_pages?.size != n) {
            Common.showToast(R.string.export_pdf_no_pages)
            return
        }
        val resolution = if (originalQuality) {
            Params.IMAGE_RESOLUTION_ORIGINAL
        } else {
            Params.IMAGE_RESOLUTION_LARGE
        }
        val urls = (0 until n).mapNotNull {
            IllustDownload.getUrl(illust, it, resolution)
        }
        if (urls.size != n) {
            Common.showToast(R.string.export_pdf_no_pages)
            return
        }
        pendingUrls = urls
        pendingOriginalQuality = originalQuality
        val safeTitle = illust.title.orEmpty().replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        val suffix = if (originalQuality) "_original" else ""
        val displayName = "${safeTitle.ifEmpty { "illust" }}_${illust.id}$suffix"
        // 设置里配了默认目录就直接写进去；没配 / 权限失效才落到系统文件选择器。
        if (enqueueToDefaultFolder(displayName, urls, originalQuality)) return
        picker.launch("$displayName.pdf")
    }

    /**
     * 把 PDF 写进「设置 · 下载 → PDF 导出目录」配置的目录。
     *
     * @return true 表示已入队；false 表示没有可用默认目录，调用方回退到系统选择器。
     */
    private fun enqueueToDefaultFolder(
        displayName: String,
        urls: List<String>,
        originalQuality: Boolean,
    ): Boolean {
        val context = fragment.context ?: return false
        val treeUri = Shaft.sSettings?.pdfExportUri
            ?.takeIf { it.isNotEmpty() }
            ?.let { Uri.parse(it) } ?: return false
        val hasWritePermission = context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }
        if (!hasWritePermission) return false
        val document = try {
            DocumentFile.fromTreeUri(context, treeUri)
                ?.takeIf { it.isDirectory && it.canWrite() }
                // DocumentFile.createFile 会按 MIME 自动补 .pdf，所以这里传不带扩展名的主名。
                ?.createFile("application/pdf", displayName)
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "cannot create pdf in default folder")
            null
        } ?: return false
        // 目录授权本身就是树级持久授权，导出结束后不能释放，否则下次目录失效。
        PdfExport.enqueue(
            context.applicationContext,
            document.uri,
            urls,
            originalQuality,
            releasePermission = false,
        )
        requestNotificationPermission(context)
        Common.showToast(R.string.export_pdf_started)
        return true
    }

    private companion object {
        private const val TAG = "PdfExport"
    }
}
