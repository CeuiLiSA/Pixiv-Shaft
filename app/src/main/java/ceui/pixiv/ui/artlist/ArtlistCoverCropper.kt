package ceui.pixiv.ui.artlist

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure geometry for a 1:1 square crop window over an image of size ([imageWidth], [imageHeight]).
 *
 * View coordinates are centered on the square crop box of side [cropSide].
 * [scale] maps source image pixels to view pixels and is always >= [minScale] so the image
 * covers the entire square with no exposed gaps.
 */
internal data class SquareCropTransform(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
)

/** Normalized crop region in EXIF-oriented source image coordinates (`0f..1f`). */
internal data class NormalizedCropRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

internal object SquareCropMath {
    const val MAX_ZOOM_MULTIPLIER = 6f

    fun minScale(imageWidth: Float, imageHeight: Float, cropSide: Float): Float {
        if (imageWidth <= 0f || imageHeight <= 0f || cropSide <= 0f) return 1f
        return max(cropSide / imageWidth, cropSide / imageHeight)
    }

    fun maxScale(imageWidth: Float, imageHeight: Float, cropSide: Float): Float =
        minScale(imageWidth, imageHeight, cropSide) * MAX_ZOOM_MULTIPLIER

    fun clamp(
        imageWidth: Float,
        imageHeight: Float,
        cropSide: Float,
        scale: Float,
        offsetX: Float,
        offsetY: Float,
    ): SquareCropTransform {
        val minS = minScale(imageWidth, imageHeight, cropSide)
        val maxS = minS * MAX_ZOOM_MULTIPLIER
        val clampedScale = scale.coerceIn(minS, maxS)
        val halfOverflowX = ((imageWidth * clampedScale - cropSide) * 0.5f).coerceAtLeast(0f)
        val halfOverflowY = ((imageHeight * clampedScale - cropSide) * 0.5f).coerceAtLeast(0f)
        return SquareCropTransform(
            scale = clampedScale,
            offsetX = offsetX.coerceIn(-halfOverflowX, halfOverflowX),
            offsetY = offsetY.coerceIn(-halfOverflowY, halfOverflowY),
        )
    }

    /**
     * Zooms [current] to [targetScale] while keeping the image point under ([focusXFromCenter],
     * [focusYFromCenter]) stationary relative to the crop box center.
     */
    fun zoomAround(
        imageWidth: Float,
        imageHeight: Float,
        cropSide: Float,
        current: SquareCropTransform,
        targetScale: Float,
        focusXFromCenter: Float,
        focusYFromCenter: Float,
    ): SquareCropTransform {
        val minS = minScale(imageWidth, imageHeight, cropSide)
        val maxS = minS * MAX_ZOOM_MULTIPLIER
        val nextScale = targetScale.coerceIn(minS, maxS)
        val ratio = if (current.scale > 0f) nextScale / current.scale else 1f
        val nextX = focusXFromCenter - (focusXFromCenter - current.offsetX) * ratio
        val nextY = focusYFromCenter - (focusYFromCenter - current.offsetY) * ratio
        return clamp(imageWidth, imageHeight, cropSide, nextScale, nextX, nextY)
    }

    fun toNormalizedRect(
        imageWidth: Float,
        imageHeight: Float,
        cropSide: Float,
        transform: SquareCropTransform,
    ): NormalizedCropRect {
        if (imageWidth <= 0f || imageHeight <= 0f || cropSide <= 0f || transform.scale <= 0f) {
            return NormalizedCropRect(0f, 0f, 1f, 1f)
        }
        val clamped = clamp(imageWidth, imageHeight, cropSide, transform.scale, transform.offsetX, transform.offsetY)
        val halfCropInImage = (cropSide * 0.5f) / clamped.scale
        val centerInImageX = (imageWidth * 0.5f) - (clamped.offsetX / clamped.scale)
        val centerInImageY = (imageHeight * 0.5f) - (clamped.offsetY / clamped.scale)
        val left = ((centerInImageX - halfCropInImage) / imageWidth).coerceIn(0f, 1f)
        val top = ((centerInImageY - halfCropInImage) / imageHeight).coerceIn(0f, 1f)
        val right = ((centerInImageX + halfCropInImage) / imageWidth).coerceIn(left, 1f)
        val bottom = ((centerInImageY + halfCropInImage) / imageHeight).coerceIn(top, 1f)
        return NormalizedCropRect(left, top, right, bottom)
    }

    fun fromNormalizedCenter(
        imageWidth: Float,
        imageHeight: Float,
        cropSide: Float,
        zoomMultiplier: Float,
        centerXFrac: Float,
        centerYFrac: Float,
    ): SquareCropTransform {
        val minS = minScale(imageWidth, imageHeight, cropSide)
        val scale = (minS * zoomMultiplier).coerceIn(minS, minS * MAX_ZOOM_MULTIPLIER)
        val offsetX = (0.5f - centerXFrac) * imageWidth * scale
        val offsetY = (0.5f - centerYFrac) * imageHeight * scale
        return clamp(imageWidth, imageHeight, cropSide, scale, offsetX, offsetY)
    }

    /**
     * Converts a [NormalizedCropRect] into an exact integer square [Rect] inside a bitmap of size
     * ([bitmapWidth], [bitmapHeight]). Guaranteed `rect.width() == rect.height() >= 1`.
     */
    fun toExactSquarePixelRect(
        bitmapWidth: Int,
        bitmapHeight: Int,
        normalized: NormalizedCropRect,
    ): Rect {
        require(bitmapWidth > 0 && bitmapHeight > 0) { "Bitmap dimensions must be positive" }
        val maxSquare = min(bitmapWidth, bitmapHeight)
        val desiredW = normalized.width * bitmapWidth
        val desiredH = normalized.height * bitmapHeight
        val side = min(desiredW, desiredH).roundToInt().coerceIn(1, maxSquare)
        val centerX = normalized.centerX * bitmapWidth
        val centerY = normalized.centerY * bitmapHeight
        val left = (centerX - side * 0.5f).roundToInt().coerceIn(0, bitmapWidth - side)
        val top = (centerY - side * 0.5f).roundToInt().coerceIn(0, bitmapHeight - side)
        return Rect(left, top, left + side, top + side)
    }

    fun computeSampleSize(
        rawWidth: Int,
        rawHeight: Int,
        orientedWidth: Int,
        cropWidthFrac: Float,
        maxDecodeSide: Int,
        maxOutputSide: Int,
    ): Int {
        var sample = 1
        val rawMax = max(rawWidth, rawHeight)
        while (rawMax / sample > maxDecodeSide) {
            sample *= 2
        }
        val estimatedCropSide = (cropWidthFrac * orientedWidth).coerceAtLeast(1f)
        while (estimatedCropSide / (sample * 2) >= maxOutputSide) {
            sample *= 2
        }
        return sample
    }
}

internal object ArtlistCoverCropIO {
    private const val COVER_CACHE_DIR = "artlist_covers"
    private const val PREVIEW_MAX_SIDE = 1600
    private const val EXPORT_MAX_DECODE_SIDE = 3072
    const val EXPORT_MAX_OUTPUT_SIDE = 1080
    private const val JPEG_QUALITY = 90
    private const val STALE_FILE_AGE_MS = 24L * 60 * 60 * 1000

    fun decodePreview(resolver: ContentResolver, uri: Uri): Bitmap {
        val orientation = readExifOrientation(resolver, uri)
        val (rawW, rawH) = readRawBounds(resolver, uri)
        var sample = 1
        val rawMax = max(rawW, rawH)
        while (rawMax / sample > PREVIEW_MAX_SIDE) {
            sample *= 2
        }
        val raw = decodeSampled(resolver, uri, sample)
        return applyExifOrientation(raw, orientation)
    }

    /**
     * Decodes [uri], crops the exact 1:1 square described by [normalized], scales down to at most
     * [maxOutputSide]×[maxOutputSide], and writes a JPEG into app cache.
     */
    fun exportSquareCrop(
        context: Context,
        uri: Uri,
        normalized: NormalizedCropRect,
        maxOutputSide: Int = EXPORT_MAX_OUTPUT_SIDE,
    ): File {
        val resolver = context.contentResolver
        val orientation = readExifOrientation(resolver, uri)
        val (rawW, rawH) = readRawBounds(resolver, uri)
        val swapsAxes = swapsDimensions(orientation)
        val orientedW = if (swapsAxes) rawH else rawW
        val sample = SquareCropMath.computeSampleSize(
            rawWidth = rawW,
            rawHeight = rawH,
            orientedWidth = orientedW,
            cropWidthFrac = normalized.width,
            maxDecodeSide = EXPORT_MAX_DECODE_SIDE,
            maxOutputSide = maxOutputSide,
        )
        val decoded = decodeSampled(resolver, uri, sample)
        val oriented = try {
            applyExifOrientation(decoded, orientation)
        } catch (e: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            throw e
        }
        val cropped = try {
            renderSquareBitmap(oriented, normalized, maxOutputSide)
        } finally {
            if (!oriented.isRecycled) oriented.recycle()
        }
        return try {
            writeCacheJpeg(context.cacheDir, cropped)
        } finally {
            if (!cropped.isRecycled) cropped.recycle()
        }
    }

    internal fun renderSquareBitmap(
        source: Bitmap,
        normalized: NormalizedCropRect,
        maxOutputSide: Int = EXPORT_MAX_OUTPUT_SIDE,
    ): Bitmap {
        val srcRect = SquareCropMath.toExactSquarePixelRect(source.width, source.height, normalized)
        val outputSide = srcRect.width().coerceIn(1, maxOutputSide)
        val output = Bitmap.createBitmap(outputSide, outputSide, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        // Opaque canvas avoids black halos when cropping transparent PNG/WebP sources to JPEG.
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, srcRect, RectF(0f, 0f, outputSide.toFloat(), outputSide.toFloat()), paint)
        return output
    }

    private fun writeCacheJpeg(cacheDir: File, bitmap: Bitmap): File {
        val dir = File(cacheDir, COVER_CACHE_DIR).apply { mkdirs() }
        pruneStaleCacheFiles(dir)
        val target = File(dir, "cover_${UUID.randomUUID()}.jpg")
        val tmp = File(dir, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    throw IOException("Failed to compress cropped cover")
                }
                out.flush()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return target
        } catch (e: Throwable) {
            tmp.delete()
            target.delete()
            throw e
        }
    }

    fun copyToTempSource(context: Context, sourceFile: File): File {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            throw IOException("Cached image file is missing")
        }
        val dir = File(context.cacheDir, COVER_CACHE_DIR).apply { mkdirs() }
        pruneStaleCacheFiles(dir)
        val target = File(dir, "src_${UUID.randomUUID()}.img")
        val tmp = File(dir, "${target.name}.tmp")
        try {
            sourceFile.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return target
        } catch (e: Throwable) {
            tmp.delete()
            target.delete()
            throw e
        }
    }

    fun deleteTempCover(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val file = File(path)
            if (file.parentFile?.name == COVER_CACHE_DIR && file.isFile) {
                file.delete()
            }
        }
    }

    private fun pruneStaleCacheFiles(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_FILE_AGE_MS
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    private fun readRawBounds(resolver: ContentResolver, uri: Uri): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inScaled = false
        }
        val stream = resolver.openInputStream(uri) ?: throw IOException("Unable to open image stream")
        stream.use { input ->
            BitmapFactory.decodeStream(input, null, opts)
        }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            throw IOException("Unable to decode image bounds")
        }
        return opts.outWidth to opts.outHeight
    }

    private fun decodeSampled(resolver: ContentResolver, uri: Uri, sampleSize: Int): Bitmap {
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize.coerceAtLeast(1)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return resolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, opts)
        } ?: throw IOException("Unable to decode image")
    }

    private fun readExifOrientation(resolver: ContentResolver, uri: Uri): Int =
        runCatching {
            resolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    private fun swapsDimensions(orientation: Int): Boolean =
        orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap) {
            bitmap.recycle()
        }
        return transformed
    }
}
