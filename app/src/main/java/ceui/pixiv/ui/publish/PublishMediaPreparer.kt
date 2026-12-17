package ceui.pixiv.ui.publish

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source

data class PreparedUploadPayload(
    val parts: List<MultipartBody.Part>,
    val totalFileBytes: Long,
    val cleanup: () -> Unit,
)

interface PublishMediaGateway {
    suspend fun inspectUri(uriString: String): PublishMediaItem

    suspend fun prepareUpload(
        draft: PublishDraftData,
        onPreparing: (index: Int, total: Int) -> Unit,
        onUploadProgress: (bytesSent: Long, totalBytes: Long, percent: Int) -> Unit,
    ): PreparedUploadPayload
}

/**
 * 负责读取所选图片元信息（分辨率、体积、真实魔数格式、动图 GIF 检测）与构造
 * `POST /v2/upload/illust` 所需的 multipart 负载。
 *
 * - 原生支持的静态 JPG / PNG / GIF 直接零重编码流式上传，保留完整画质；
 * - Android 常见 WebP / HEIC / BMP 自动在上传阶段转码为无损 PNG（含透明）或 95 质量 JPEG，
 *   上传结束统一清理临时文件。
 */
@Singleton
class PublishMediaPreparer @Inject constructor(
    @ApplicationContext private val context: Context,
) : PublishMediaGateway {

    override suspend fun inspectUri(uriString: String): PublishMediaItem = withContext(Dispatchers.IO) {
        val uri = Uri.parse(uriString)
        val resolver = context.contentResolver
        var displayName = "image.jpg"
        var sizeBytes = -1L

        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameCol >= 0) {
                        cursor.getString(nameCol)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                    if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                        sizeBytes = cursor.getLong(sizeCol)
                    }
                }
            }
        }

        if (sizeBytes <= 0L) {
            sizeBytes = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }

        val header = ByteArray(32)
        val headerRead = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                readUpTo(stream, header)
            } ?: -1
        }.getOrDefault(-1)

        val reportedMime = runCatching { resolver.getType(uri) }.getOrNull()

        if (headerRead <= 0) {
            return@withContext PublishMediaItem(
                id = UUID.randomUUID().toString(),
                uriString = uriString,
                displayName = displayName,
                mimeType = reportedMime.orEmpty(),
                sizeBytes = 0L,
                width = 0,
                height = 0,
                error = PublishMediaError.UNREADABLE,
            )
        }

        if (sizeBytes <= 0L) {
            sizeBytes = measureStreamSizeCapped(uri, PublishLimits.MAX_SINGLE_IMAGE_BYTES + 1L)
        }

        val detected = detectImageKind(header, headerRead, reportedMime, displayName)
        val checkExif = detected == DetectedKind.JPEG || detected == DetectedKind.TRANSCODABLE
        val (width, height) = readImageDimensions(uri, checkExif)

        var error: PublishMediaError? = null
        var willTranscodeTo: String? = null

        when (detected) {
            DetectedKind.JPEG, DetectedKind.PNG -> {
                if (sizeBytes > PublishLimits.MAX_SINGLE_IMAGE_BYTES) {
                    error = PublishMediaError.FILE_TOO_LARGE
                }
            }
            DetectedKind.GIF -> {
                if (isAnimatedGif(uri)) {
                    error = PublishMediaError.ANIMATED_GIF_UNSUPPORTED
                } else if (sizeBytes > PublishLimits.MAX_SINGLE_IMAGE_BYTES) {
                    error = PublishMediaError.FILE_TOO_LARGE
                }
            }
            DetectedKind.TRANSCODABLE -> {
                willTranscodeTo = "JPG"
                if (sizeBytes > PublishLimits.MAX_SINGLE_IMAGE_BYTES * 2L) {
                    error = PublishMediaError.FILE_TOO_LARGE
                }
            }
            DetectedKind.UNSUPPORTED -> {
                error = PublishMediaError.UNSUPPORTED_FORMAT
            }
        }

        if (error == null && (width <= 0 || height <= 0)) {
            error = PublishMediaError.UNREADABLE
        }

        PublishMediaItem(
            id = UUID.randomUUID().toString(),
            uriString = uriString,
            displayName = displayName,
            mimeType = detected.canonicalMime(reportedMime),
            sizeBytes = sizeBytes.coerceAtLeast(0L),
            width = width.coerceAtLeast(0),
            height = height.coerceAtLeast(0),
            willTranscodeTo = willTranscodeTo,
            error = error,
        )
    }

    override suspend fun prepareUpload(
        draft: PublishDraftData,
        onPreparing: (index: Int, total: Int) -> Unit,
        onUploadProgress: (bytesSent: Long, totalBytes: Long, percent: Int) -> Unit,
    ): PreparedUploadPayload = withContext(Dispatchers.IO) {
        pruneStaleTempFiles(File(context.cacheDir, UPLOAD_TMP_DIR), System.currentTimeMillis())
        val tempFiles = mutableListOf<File>()
        val cleanup = {
            tempFiles.forEach { runCatching { it.delete() } }
        }
        try {
            val parts = mutableListOf<MultipartBody.Part>()
            PublishFormFields.buildTextFields(draft).forEach { (key, value) ->
                parts += MultipartBody.Part.createFormData(key, value)
            }

            data class FileSpec(
                val sourceUri: Uri?,
                val tempFile: File?,
                val filename: String,
                val mediaType: MediaType,
                val length: Long,
            )

            val fileSpecs = ArrayList<FileSpec>(draft.media.size)
            draft.media.forEachIndexed { index, item ->
                onPreparing(index + 1, draft.media.size)
                val uri = Uri.parse(item.uriString)
                if (item.willTranscodeTo != null) {
                    val transcoded = transcodeToTempFile(uri, index)
                    tempFiles += transcoded.file
                    if (transcoded.file.length() > PublishLimits.MAX_SINGLE_IMAGE_BYTES) {
                        throw IOException("Image #${index + 1} exceeds 32 MB after conversion")
                    }
                    fileSpecs += FileSpec(
                        sourceUri = null,
                        tempFile = transcoded.file,
                        filename = transcoded.filename,
                        mediaType = transcoded.mediaType,
                        length = transcoded.file.length(),
                    )
                } else {
                    val mime = item.mimeType.ifBlank { "image/jpeg" }
                    val ext = when {
                        mime.contains("png", ignoreCase = true) -> "png"
                        mime.contains("gif", ignoreCase = true) -> "gif"
                        else -> "jpeg"
                    }
                    val filename = "image_$index.$ext"
                    val actualLen = resolveExactByteLength(uri, item.sizeBytes)
                    if (actualLen <= 0L) {
                        throw IOException("Unable to read image #${index + 1}")
                    }
                    if (actualLen > PublishLimits.MAX_SINGLE_IMAGE_BYTES) {
                        throw IOException("Image #${index + 1} exceeds 32 MB limit")
                    }
                    fileSpecs += FileSpec(
                        sourceUri = uri,
                        tempFile = null,
                        filename = filename,
                        mediaType = mime.toMediaType(),
                        length = actualLen,
                    )
                }
            }

            val totalBytes = fileSpecs.sumOf { it.length }.coerceAtLeast(1L)
            if (totalBytes > PublishLimits.MAX_TOTAL_BYTES) {
                throw IOException("Total upload size exceeds 200 MB limit")
            }

            val progressTracker = AggregateUploadTracker(totalBytes, onUploadProgress)
            fileSpecs.forEachIndexed { idx, spec ->
                val body = CountingStreamingRequestBody(
                    mediaType = spec.mediaType,
                    expectedLength = spec.length,
                    slotIndex = idx,
                    tracker = progressTracker,
                    openStream = {
                        if (spec.tempFile != null) {
                            spec.tempFile.inputStream()
                        } else {
                            context.contentResolver.openInputStream(requireNotNull(spec.sourceUri))
                                ?: throw IOException("Cannot open image stream for ${spec.filename}")
                        }
                    },
                )
                parts += MultipartBody.Part.createFormData("files[]", spec.filename, body)
            }

            PreparedUploadPayload(
                parts = parts,
                totalFileBytes = totalBytes,
                cleanup = cleanup,
            )
        } catch (t: Throwable) {
            cleanup()
            throw t
        }
    }

    private data class TranscodedResult(
        val file: File,
        val filename: String,
        val mediaType: MediaType,
    )

    private fun transcodeToTempFile(uri: Uri, index: Int): TranscodedResult {
        val dir = File(context.cacheDir, UPLOAD_TMP_DIR).apply { mkdirs() }
        val bitmap: Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            } ?: throw IOException("Unable to decode image #$index")
        }
        try {
            val hasAlpha = bitmap.hasAlpha()
            val ext = if (hasAlpha) "png" else "jpeg"
            val outFile = File(dir, "upload_${System.currentTimeMillis()}_$index.$ext")
            FileOutputStream(outFile).use { fos ->
                val ok = if (hasAlpha) {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                } else {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                }
                if (!ok) throw IOException("Failed to encode image #$index")
            }
            return TranscodedResult(
                file = outFile,
                filename = "image_$index.$ext",
                mediaType = (if (hasAlpha) "image/png" else "image/jpeg").toMediaType(),
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun readImageDimensions(uri: Uri, checkExif: Boolean): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }
        var w = opts.outWidth
        var h = opts.outHeight
        if (checkExif && w > 0 && h > 0) {
            val orientation = runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            if (
                orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE
            ) {
                val tmp = w
                w = h
                h = tmp
            }
        }
        return w to h
    }

    private fun resolveExactByteLength(uri: Uri, cachedLength: Long): Long {
        // 先以 openInputStream 实测真实流字节长度：Android 10+ 未授 ACCESS_MEDIA_LOCATION 时
        // MediaProvider 可能裁剪 GPS EXIF，导致 afd.length 与实际输出流长度不一致而触发 OkHttp 协议异常。
        val measured = measureStreamSizeCapped(uri, PublishLimits.MAX_SINGLE_IMAGE_BYTES + 1L)
        if (measured > 0L) return measured
        val afdLen = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
        if (afdLen > 0L) return afdLen
        return cachedLength.coerceAtLeast(0L)
    }

    private fun measureStreamSizeCapped(uri: Uri, cap: Long): Long = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (total <= cap) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
            }
            total
        } ?: 0L
    }.getOrDefault(0L)

    /** 扫描前 256 KB 统计 GIF 帧控制扩展块（0x21 0xF9）数量，≥ 2 判定为动画 GIF。 */
    private fun isAnimatedGif(uri: Uri): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val data = ByteArray(256 * 1024)
            val len = readUpTo(stream, data)
            countGifFrames(data, len) > 1
        } ?: false
    }.getOrDefault(false)

    companion object {
        internal fun readUpTo(stream: InputStream, target: ByteArray): Int {
            var offset = 0
            while (offset < target.size) {
                val read = stream.read(target, offset, target.size - offset)
                if (read <= 0) break
                offset += read
            }
            return offset
        }

        internal fun countGifFrames(bytes: ByteArray, length: Int): Int {
            var gceCount = 0
            var i = 0
            while (i + 3 < length) {
                if (
                    bytes[i] == 0x21.toByte() &&
                    bytes[i + 1] == 0xF9.toByte() &&
                    bytes[i + 2] == 0x04.toByte()
                ) {
                    gceCount++
                    if (gceCount > 1) return gceCount
                    i += 8
                } else {
                    i++
                }
            }
            return gceCount
        }

        internal fun detectImageKind(
            header: ByteArray,
            len: Int,
            reportedMime: String?,
            displayName: String,
        ): DetectedKind {
            if (len >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
                return DetectedKind.JPEG
            }
            if (
                len >= 8 &&
                header[0] == 0x89.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte()
            ) {
                return DetectedKind.PNG
            }
            if (
                len >= 6 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte()
            ) {
                return DetectedKind.GIF
            }
            if (
                len >= 12 &&
                header[0] == 'R'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() &&
                header[9] == 'E'.code.toByte() &&
                header[10] == 'B'.code.toByte() &&
                header[11] == 'P'.code.toByte()
            ) {
                return DetectedKind.TRANSCODABLE
            }
            if (
                len >= 12 &&
                header[4] == 'f'.code.toByte() &&
                header[5] == 't'.code.toByte() &&
                header[6] == 'y'.code.toByte() &&
                header[7] == 'p'.code.toByte()
            ) {
                val brand = String(header, 8, 4, Charsets.US_ASCII)
                if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif")) {
                    return DetectedKind.TRANSCODABLE
                }
            }
            if (len >= 2 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
                return DetectedKind.TRANSCODABLE
            }
            val mime = reportedMime.orEmpty().lowercase()
            return when {
                mime == "image/jpeg" || mime == "image/jpg" -> DetectedKind.JPEG
                mime == "image/png" -> DetectedKind.PNG
                mime == "image/gif" -> DetectedKind.GIF
                mime == "image/webp" || mime == "image/heic" || mime == "image/heif" || mime == "image/bmp" ->
                    DetectedKind.TRANSCODABLE
                displayName.endsWith(".jpg", true) || displayName.endsWith(".jpeg", true) -> DetectedKind.JPEG
                displayName.endsWith(".png", true) -> DetectedKind.PNG
                displayName.endsWith(".webp", true) || displayName.endsWith(".heic", true) -> DetectedKind.TRANSCODABLE
                else -> DetectedKind.UNSUPPORTED
            }
        }
    }

    internal enum class DetectedKind {
        JPEG,
        PNG,
        GIF,
        TRANSCODABLE,
        UNSUPPORTED,
        ;

        fun canonicalMime(fallback: String?): String = when (this) {
            JPEG -> "image/jpeg"
            PNG -> "image/png"
            GIF -> "image/gif"
            TRANSCODABLE -> fallback?.takeIf { it.isNotBlank() } ?: "image/webp"
            UNSUPPORTED -> fallback.orEmpty()
        }
    }
}

/**
 * 按槽位追踪多图流式写入总字节数：单个文件若因重试再次 `writeTo`，仅覆写本槽位计数，
 * 确保总进度单调准确、绝不突破 100%。
 */
internal class AggregateUploadTracker(
    private val totalBytes: Long,
    private val onProgress: (bytesSent: Long, totalBytes: Long, percent: Int) -> Unit,
) {
    private val slotBytes = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val lastEmittedPercent = AtomicLong(-1L)

    fun updateSlot(slotIndex: Int, writtenInSlot: Long) {
        if (slotIndex == 0 && writtenInSlot == 0L) {
            // MultipartBody 按顺序从槽位 0 重写意味着整包重放（如 OAuth Token 刷新重试），
            // 必须清空上一轮槽位 1..N 的残留字节，防止新一轮从非 0% 起跳后倒退。
            slotBytes.clear()
            lastEmittedPercent.set(-1L)
        }
        slotBytes[slotIndex] = writtenInSlot
        val sum = slotBytes.values.sum().coerceIn(0L, totalBytes)
        val percent = ((sum * 100L) / totalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
        val prev = lastEmittedPercent.get()
        if (percent != prev.toInt() || sum >= totalBytes) {
            lastEmittedPercent.set(percent.toLong())
            onProgress(sum, totalBytes, percent)
        }
    }
}

private const val UPLOAD_TMP_DIR = "publish_upload_tmp"
private const val STALE_TEMP_FILE_MAX_AGE_MS = 60L * 60L * 1000L

internal fun pruneStaleTempFiles(
    dir: File,
    nowMs: Long,
    maxAgeMs: Long = STALE_TEMP_FILE_MAX_AGE_MS,
) {
    if (!dir.isDirectory) return
    val cutoff = nowMs - maxAgeMs
    dir.listFiles()?.forEach { file ->
        if (file.isFile && file.name.startsWith("upload_") && file.lastModified() in 1L..cutoff) {
            runCatching { file.delete() }
        }
    }
}

private class CountingStreamingRequestBody(
    private val mediaType: MediaType,
    private val expectedLength: Long,
    private val slotIndex: Int,
    private val tracker: AggregateUploadTracker,
    private val openStream: () -> InputStream,
) : RequestBody() {

    override fun contentType(): MediaType = mediaType

    override fun contentLength(): Long = expectedLength

    override fun writeTo(sink: BufferedSink) {
        tracker.updateSlot(slotIndex, 0L)
        openStream().use { input ->
            val source = input.source()
            var written = 0L
            while (true) {
                val read = source.read(sink.buffer, 16L * 1024L)
                if (read == -1L) break
                written += read
                sink.emitCompleteSegments()
                tracker.updateSlot(slotIndex, written)
            }
            sink.flush()
        }
    }
}
