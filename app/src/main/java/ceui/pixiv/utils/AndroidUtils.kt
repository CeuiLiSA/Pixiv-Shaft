package ceui.pixiv.utils

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.res.Resources
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import ceui.lisa.activities.Shaft
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile
import timber.log.Timber

/**
 * 系统栏尺寸查询（替代 `utilcodex` 的 `BarUtils`）。
 * 纯无状态工具，直接读取系统资源维度。
 */
object SystemBars {

    @JvmStatic
    fun statusBarHeight(): Int = systemDimen("status_bar_height")

    @JvmStatic
    fun navBarHeight(): Int = systemDimen("navigation_bar_height")

    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun systemDimen(name: String): Int {
        val res = Resources.getSystem()
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id != 0) res.getDimensionPixelSize(id) else 0
    }
}

/**
 * 常用存储路径查询（替代 `utilcodex` 的 `PathUtils`）。
 * 外部存储未挂载或测试环境 `context == null` 时返回空串，避免初始化期 NPE。
 */
object AppPaths {

    @JvmStatic
    @JvmOverloads
    fun internalAppCachePath(context: Context? = Shaft.getContext()): String =
        context?.cacheDir?.absolutePath ?: ""

    @JvmStatic
    @JvmOverloads
    fun externalAppCachePath(context: Context? = Shaft.getContext()): String =
        if (!isExternalStorageMounted()) "" else context?.externalCacheDir?.absolutePath ?: ""

    @JvmStatic
    @Suppress("DEPRECATION")
    fun externalPicturesPath(): String =
        if (!isExternalStorageMounted()) {
            ""
        } else {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)?.absolutePath ?: ""
        }

    @JvmStatic
    @Suppress("DEPRECATION")
    fun externalDownloadsPath(): String =
        if (!isExternalStorageMounted()) {
            ""
        } else {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.absolutePath ?: ""
        }

    private fun isExternalStorageMounted(): Boolean =
        Environment.MEDIA_MOUNTED == Environment.getExternalStorageState()
}

/**
 * 轻量文件 / Zip / Uri IO 工具（替代 `utilcodex` 的 `FileUtils` / `FileIOUtils` / `ZipUtils` / `UriUtils`）。
 */
object AppFileUtils {

    private const val KB = 1024L
    private const val MB = 1024L * 1024L
    private const val GB = 1024L * 1024L * 1024L

    /** 删除目录下全部子项，保留目录自身。目录不存在视作成功。 */
    @JvmStatic
    fun deleteAllInDir(dir: File?): Boolean {
        if (dir == null) return false
        if (!dir.exists()) return true
        if (!dir.isDirectory) return false
        val children = dir.listFiles() ?: return true
        var allDeleted = true
        for (child in children) {
            if (child.isDirectory) {
                if (!deleteRecursively(child)) allDeleted = false
            } else if (!child.delete()) {
                allDeleted = false
            }
        }
        return allDeleted
    }

    private fun deleteRecursively(file: File): Boolean {
        if (file.isDirectory) {
            val children = file.listFiles()
            if (children != null) {
                for (child in children) {
                    if (!deleteRecursively(child)) return false
                }
            }
        }
        return file.delete()
    }

    /** 计算文件或目录的总字节数。 */
    @JvmStatic
    fun byteLength(file: File?): Long {
        if (file == null || !file.exists()) return 0L
        if (!file.isDirectory) return file.length()
        val children = file.listFiles() ?: return 0L
        var total = 0L
        for (child in children) {
            total += if (child.isDirectory) byteLength(child) else child.length()
        }
        return total
    }

    /** 将文件或目录大小格式化为人类可读字符串（对齐原 `FileUtils.getSize` 语义）。 */
    @JvmStatic
    fun formatSize(file: File?): String = formatBytes(byteLength(file))

    @JvmStatic
    fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "0.000B"
        bytes < KB -> String.format(Locale.US, "%.3fB", bytes.toDouble())
        bytes < MB -> String.format(Locale.US, "%.3fKB", bytes.toDouble() / KB)
        bytes < GB -> String.format(Locale.US, "%.3fMB", bytes.toDouble() / MB)
        else -> String.format(Locale.US, "%.3fGB", bytes.toDouble() / GB)
    }

    /** 将输入流完整写入目标文件（自动建父目录）；调用方负责或依赖底层流生命周期。 */
    @JvmStatic
    fun writeStreamToFile(file: File, input: InputStream): Boolean {
        return try {
            file.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false
            }
            FileOutputStream(file).use { output ->
                input.copyTo(output)
            }
            true
        } catch (e: IOException) {
            Timber.w(e, "writeStreamToFile failed: %s", file.absolutePath)
            false
        }
    }

    /**
     * 解压 Zip 到 [destDir]，校验每条 entry 规范路径防止 Zip Slip 目录穿越。
     */
    @JvmStatic
    @Throws(IOException::class)
    fun unzipFile(zipFile: File, destDir: File): List<File> {
        if (!destDir.exists() && !destDir.mkdirs() && !destDir.isDirectory) {
            throw IOException("Failed to create destination directory: ${destDir.absolutePath}")
        }
        val canonicalDest = destDir.canonicalFile
        val canonicalPrefix = canonicalDest.path + File.separator
        val extracted = ArrayList<File>()
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val outFile = File(canonicalDest, entry.name)
                val canonicalOut = outFile.canonicalFile
                if (canonicalOut != canonicalDest && !canonicalOut.path.startsWith(canonicalPrefix)) {
                    throw IOException("Zip entry escapes destination directory: ${entry.name}")
                }
                if (entry.isDirectory) {
                    if (!canonicalOut.exists() && !canonicalOut.mkdirs() && !canonicalOut.isDirectory) {
                        throw IOException("Failed to create directory: ${canonicalOut.absolutePath}")
                    }
                } else {
                    val parent = canonicalOut.parentFile
                    if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                        throw IOException("Failed to create parent directory: ${parent.absolutePath}")
                    }
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(canonicalOut).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                extracted.add(canonicalOut)
            }
        }
        return extracted
    }

    /**
     * 将 `file://` 或 `content://`（含 Android 13+ Photo Picker）Uri 解析为可读本地 [File]。
     * `content://` 通过 [android.content.ContentResolver] 复制到应用缓存目录，无需外部存储权限。
     */
    @JvmStatic
    fun uriToCacheFile(context: Context, uri: Uri): File? {
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            return uri.path?.let(::File)?.takeIf { it.isFile }
        }
        val resolver = context.contentResolver
        val ext = resolveExtension(context, uri)
        val cacheDir = File(context.cacheDir, "uri_cache").apply { mkdirs() }
        val target = File(cacheDir, "pick_${System.currentTimeMillis()}.$ext")
        return try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                }
                target
            }
        } catch (e: Exception) {
            Timber.w(e, "uriToCacheFile failed for %s", uri)
            target.delete()
            null
        }
    }

    private fun resolveExtension(context: Context, uri: Uri): String {
        val resolver = context.contentResolver
        val fromMime = resolver.getType(uri)?.let { mime ->
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        }?.takeIf { it.isNotBlank() }
        if (fromMime != null) return sanitizeExt(fromMime)

        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull()
        val fromName = displayName?.substringAfterLast('.', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() }
        return sanitizeExt(fromName ?: "jpg")
    }

    private fun sanitizeExt(raw: String): String =
        raw.lowercase(Locale.US).filter { it in 'a'..'z' || it in '0'..'9' }.ifEmpty { "jpg" }
}

/**
 * Wi-Fi 连接态查询（替代 `utilcodex` 的 `NetworkUtils.isWifiConnected`）。
 * 使用 API 24+ 标准 `NetworkCapabilities.TRANSPORT_WIFI`。
 */
object AppNetworkUtils {

    @JvmStatic
    @JvmOverloads
    fun isWifiConnected(context: Context? = Shaft.getContext()): Boolean {
        val cm = context?.applicationContext
            ?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}

/**
 * 进程前后台与栈顶 Activity 查询（替代 `utilcodex` 的 `ActivityUtils.getTopActivity` / `AppUtils.isAppForeground`）。
 * 无可变状态：直接复用 [Shaft.getCurrentActivity] 与系统 [ActivityManager.getMyMemoryState]。
 */
object AppProcessUtils {

    @JvmStatic
    fun topActivity(): Activity? =
        Shaft.getCurrentActivity()?.takeUnless { it.isFinishing || it.isDestroyed }

    @JvmStatic
    fun isAppForeground(): Boolean {
        val top = topActivity()
        if (top != null) {
            return if (top is LifecycleOwner) {
                top.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            } else {
                true
            }
        }
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
}
