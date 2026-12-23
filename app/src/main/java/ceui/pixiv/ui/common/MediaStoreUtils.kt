package ceui.pixiv.ui.common

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import ceui.lisa.R
import ceui.lisa.core.JavaAsync
import ceui.lisa.utils.Common
import com.hjq.toast.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.IOException


private fun mimeFromName(name: String): String {
    val ext = name.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return when (ext) {
        "png"          -> "image/png"
        "gif"          -> "image/gif"
        "webp"         -> "image/webp"
        "bmp"          -> "image/bmp"
        "heic", "heif" -> "image/heif"
        "jpg", "jpeg"  -> "image/jpeg"
        else           -> "image/jpeg"
    }
}

fun saveImageToGallery(context: Context, imageFile: File, displayName: String) {
    saveImageToGalleryInternal(context, imageFile, displayName, ceui.pixiv.download.DownloadsRegistry.downloads)
}

internal fun saveImageToGalleryInternal(
    context: Context,
    imageFile: File,
    displayName: String,
    downloads: ceui.pixiv.download.Downloads,
) {
    runCatching {
        val destination = ceui.pixiv.download.config.DownloadItems.illustGalleryDestination(displayName)
        val handle = downloads.openRaw(
            ceui.pixiv.download.model.Bucket.Illust,
            destination,
            // MediaStore.MIME_TYPE rejects wildcards on Q+, so resolve a concrete
            // type from the extension. Falls back to image/jpeg for unknown ones.
            mimeFromName(displayName),
        ) ?: return@runCatching
        handle.stream.use { outputStream ->
            FileInputStream(imageFile).use { inputStream ->
                inputStream.copyTo(outputStream)
            }
        }
        // Tell the backend the bytes are committed: clears IS_PENDING on
        // MediaStore writes and triggers MediaScanner for SAF / legacy paths.
        // Without this, gallery apps may not see the image until next rescan.
        handle.onFinish()
        Toaster.show(context.getString(R.string.string_181))
    }.onFailure { ex ->
        if (ex is CancellationException) throw ex
        when (ex) {
            is IOException -> Timber.e("SaveImage IOException while saving image: ${ex.message}")
            is SecurityException -> Timber.e("SaveImage SecurityException: Permission issue: ${ex.message}")
            else -> Timber.e("SaveImage Unexpected error: ${ex.message}")
        }
        Toaster.show(context.getString(R.string.save_image_failed, ex.message ?: ex.javaClass.simpleName))
    }
}

/**
 * 异步保存图片到相册（脱离页面生命周期，在 IO 线程执行 SAF / MediaStore 写入与文件复制）。
 * 避免在按钮点击回调的主线程上执行 `SafBackend.findDirectory` 等 Binder IPC 触发 ANR，
 * 且用户点完保存立即退页也不会静默取消落盘。
 */
fun saveImageToGalleryAsync(
    context: Context,
    imageFile: File,
    displayName: String,
): Job = saveImageToGalleryAsyncInternal(
    context = context,
    imageFile = imageFile,
    displayName = displayName,
)

internal fun saveImageToGalleryAsyncInternal(
    context: Context,
    imageFile: File,
    displayName: String,
    scope: CoroutineScope = JavaAsync.appScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    downloadsProvider: () -> ceui.pixiv.download.Downloads = { ceui.pixiv.download.DownloadsRegistry.downloads },
): Job {
    val appContext = context.applicationContext
    return scope.launch(dispatcher) {
        if (imageFile.exists()) {
            saveImageToGalleryInternal(appContext, imageFile, displayName, downloadsProvider())
        }
    }
}


fun getImageIdInGallery(context: Context, displayName: String): Long? {
    val contentResolver = context.contentResolver

    // 查询 MediaStore 中匹配的图片
    return runCatching {
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ?"
        val selectionArgs = arrayOf(displayName)

        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idColumnIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                cursor.getLong(idColumnIndex)
            } else {
                null // 未找到匹配的图片
            }
        }
    }.onFailure { ex ->
        // 打印日志以便调试
        Timber.e(ex)
    }.getOrNull() // 如果发生异常，返回 null
}


fun deleteImageById(context: Context, imageId: Long): Boolean {
    // 获取 ContentResolver
    val contentResolver = context.contentResolver

    // 构造图片的 Uri
    val imageUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageId)

    return runCatching {
        // 从 MediaStore 删除图片
        val rowsDeleted = contentResolver.delete(imageUri, null, null)
        if (rowsDeleted > 0) {
            // 删除成功
            true
        } else {
            // 删除失败（可能未找到指定 ID 的图片）
            false
        }
    }.onFailure { ex ->
        // 打印异常日志，便于调试
        Timber.e(ex)
    }.getOrDefault(false) // 如果发生异常，返回 false
}



/**
 * Writes [content] to the Novel bucket at [path] (full directory + filename
 * relative to the bucket root). The path comes from the active naming preset —
 * see [ceui.pixiv.download.config.DownloadItems.novelDestinationFromLoxia] —
 * so callers must not strip the directory portion or the user's chosen folder
 * structure (`byAuthor`, `byDate`, `detailed`, …) is silently lost.
 */
fun saveToDownloadsScopedStorage(
    context: Context,
    path: ceui.pixiv.download.model.RelativePath,
    content: String,
): Boolean {
    return try {
        val handle = ceui.pixiv.download.DownloadsRegistry.downloads.openRaw(
            ceui.pixiv.download.model.Bucket.Novel,
            path,
            "text/plain",
        ) ?: return false
        handle.stream.use { it.write(content.toByteArray()) }
        handle.onFinish()
        true
    } catch (e: Throwable) {
        // Low-level helper — never crashes, just reports failure to caller via
        // `false`. Caller decides whether/how to surface the error (e.g. single
        // download path toasts; batch path collects into a failures dialog).
        Timber.e(e, "saveToDownloadsScopedStorage failed for ${path.joinTo()}")
        false
    }
}

fun getTxtFileIdInDownloads(context: Context, displayName: String): Long? {
    val contentResolver = context.contentResolver

    return runCatching {
        val projection = arrayOf(MediaStore.Downloads._ID) // 查询 ID 列
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.MIME_TYPE} = ?"
        val selectionArgs = arrayOf(displayName, "text/plain") // 文件名和类型条件

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, // 下载目录的 URI
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idColumnIndex = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    cursor.getLong(idColumnIndex) // 返回文件 ID
                } else {
                    null // 未找到匹配的文件
                }
            }
        } else {
            throw Exception("Failed to create file URI too low system version")
        }
    }.onFailure { ex ->
        // 打印异常日志，便于调试
        Timber.e(ex)
    }.getOrNull() // 如果发生异常，返回 null
}
