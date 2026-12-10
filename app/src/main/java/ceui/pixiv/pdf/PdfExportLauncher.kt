package ceui.pixiv.pdf

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.download.IllustDownload
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.snapshot.snapshotOriginalPageUrl
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
class PdfExportLauncher(
    private val fragment: Fragment,
    private val defaultExportUriProvider: () -> String? = { null },
) {

    private data class PendingExport(val fileName: String, val originalQuality: Boolean)

    private var pendingExport: PendingExport? = null
    private var prepareJob: Job? = null

    init {
        fragment.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                val registry = fragment.savedStateRegistry
                val restored = registry.consumeRestoredStateForKey(PICKER_STATE)
                val fileName = restored?.getString(INPUT_FILE)
                if (fileName != null) {
                    pendingExport = PendingExport(fileName, restored.getBoolean(ORIGINAL_QUALITY))
                }
                registry.registerSavedStateProvider(PICKER_STATE) {
                    bundleOf(
                        INPUT_FILE to pendingExport?.fileName,
                        ORIGINAL_QUALITY to pendingExport?.originalQuality,
                    )
                }
            }
        })
    }

    private val notificationPermission = fragment.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // 导出本身不依赖通知权限；拒绝后只是看不到进度通知。
    }

    private val picker = fragment.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        val pending = pendingExport ?: return@registerForActivityResult
        pendingExport = null
        val context = fragment.requireContext().applicationContext
        fragment.lifecycleScope.launch {
            withContext(NonCancellable) {
                val file = PdfExport.inputFile(context, pending.fileName)
                if (uri == null) {
                    withContext(Dispatchers.IO) { file.delete() }
                } else {
                    enqueueAndReport(context, uri, file, pending.originalQuality, persistPermission = true)
                }
            }
        }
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
        if (prepareJob?.isActive == true || pendingExport != null) return
        val context = fragment.context?.applicationContext ?: return
        val urls = pdfPageUrls(illust, originalQuality)
        if (urls == null) {
            Common.showToast(R.string.export_pdf_no_pages)
            return
        }
        val safeTitle = illust.title.orEmpty().replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        val suffix = if (originalQuality) "_original" else ""
        val displayName = "${safeTitle.ifEmpty { "illust" }}_${illust.id}$suffix"
        val treeUri = defaultExportUriProvider()?.takeIf(String::isNotEmpty)?.let(Uri::parse)
        prepareJob = fragment.lifecycleScope.launch {
            val file = PdfExport.newInputFile(context)
            var handedOff = false
            try {
                withContext(Dispatchers.IO) { file.writeText(urls.joinToString("\n")) }
                withContext(NonCancellable) {
                    val uri = treeUri?.let {
                        withContext(Dispatchers.IO) { createInDefaultFolder(context, it, displayName) }
                    }
                    if (uri != null) {
                        handedOff = true
                        enqueueAndReport(context, uri, file, originalQuality, persistPermission = false)
                    } else if (fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                        pendingExport = PendingExport(file.name, originalQuality)
                        picker.launch("$displayName.pdf")
                        handedOff = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                pendingExport = null
                Timber.w(error, "Cannot prepare PDF export")
                Common.showToast(R.string.export_pdf_failed)
            } finally {
                if (!handedOff) {
                    withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                }
            }
        }
    }

    private suspend fun enqueueAndReport(
        context: Context,
        uri: Uri,
        file: File,
        originalQuality: Boolean,
        persistPermission: Boolean,
    ) {
        var persisted = false
        try {
            withContext(Dispatchers.IO) {
                if (persistPermission) {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    persisted = true
                }
                PdfExport.enqueue(context, uri, file, originalQuality, releasePermission = persisted)
            }
        } catch (error: Exception) {
            Timber.w(error, "Cannot enqueue PDF export")
            withContext(Dispatchers.IO) {
                PdfExport.deleteTarget(context, uri)
                if (persisted) PdfExport.releaseWritePermission(context, uri)
                file.delete()
            }
            Common.showToast(R.string.export_pdf_failed)
            return
        }
        Common.showToast(R.string.export_pdf_started)
        if (fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            requestNotificationPermission(context)
        }
    }

    private fun createInDefaultFolder(
        context: Context,
        treeUri: Uri,
        displayName: String,
    ): Uri? {
        return try {
            val hasWritePermission = context.contentResolver.persistedUriPermissions.any {
                it.uri == treeUri && it.isWritePermission
            }
            if (!hasWritePermission) return null
            DocumentFile.fromTreeUri(context, treeUri)
                ?.takeIf { it.isDirectory && it.canWrite() }
                // DocumentFile.createFile 会按 MIME 自动补 .pdf，所以这里传不带扩展名的主名。
                ?.createFile("application/pdf", displayName)
                ?.uri
        } catch (error: Exception) {
            Timber.w(error, "Cannot create PDF in default folder")
            null
        }
    }

    private companion object {
        private const val PICKER_STATE = "pdf_export_picker"
        private const val INPUT_FILE = "input_file"
        private const val ORIGINAL_QUALITY = "original_quality"
    }
}

internal fun pdfPageUrls(illust: Illust, originalQuality: Boolean): List<String>? {
    val count = illust.page_count
    if (count <= 0) return null
    if (count > 1) {
        val pages: List<MetaPage?>? = illust.meta_pages
        if (pages?.size != count || pages.any { it?.image_urls == null }) return null
    }
    val urls = (0 until count).mapNotNull { index ->
        if (originalQuality) {
            illust.snapshotOriginalPageUrl(index)
        } else {
            IllustDownload.getUrl(illust, index, Params.IMAGE_RESOLUTION_LARGE)
        }
    }
    return urls.takeIf { it.size == count }
}
