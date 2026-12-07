package ceui.pixiv.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import java.io.File
import java.io.OutputStream
import timber.log.Timber

/**
 * 把一组已下载到本地的图片写进一个多页 PDF，一页一张图。
 *
 * 页面固定 A4（72 dpi，595×842 pt），图片按比例居中缩放并留白。PDF 里的图片
 * 以位图自身的像素数嵌入，所以 [originalQuality] 为 true 时放大查看仍保留原图细节；
 * 标准质量则按 [MAX_DECODE_WIDTH_STANDARD] 采样以控制内存和文件体积。
 *
 * [PdfDocument] 在 [write] 结束前会把所有页面留在内存里，因此调用方应尽量
 * 复用 Glide 已缓存的文件，并在 [write] 返回后立即关闭输出流。
 */
object PdfStreamWriter {

    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842

    /** 标准质量：超过这个宽度先降采样。 */
    private const val MAX_DECODE_WIDTH_STANDARD = 1600

    /** 原图质量：4096 已覆盖 Pixiv 绝大多数原图，同时给超大图留一条 OOM 退路。 */
    private const val MAX_DECODE_WIDTH_ORIGINAL = 4096

    private const val TAG = "PdfExport"

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val backgroundPaint = Paint().apply { color = Color.WHITE }

    fun write(
        files: List<File>,
        output: OutputStream,
        originalQuality: Boolean = false,
        onPageWritten: ((Int) -> Unit)? = null,
    ) {
        require(files.isNotEmpty()) { "no pages to write" }
        val maxDecodeWidth = if (originalQuality) MAX_DECODE_WIDTH_ORIGINAL else MAX_DECODE_WIDTH_STANDARD
        val document = PdfDocument()
        var written = 0
        try {
            files.forEachIndexed { index, file ->
                val bitmap = decodeSampled(file, maxDecodeWidth)
                if (bitmap == null) {
                    Timber.tag(TAG).w("skip undecodable page %d: %s", index + 1, file.name)
                    return@forEachIndexed
                }
                try {
                    val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, index + 1).create()
                    val page = document.startPage(pageInfo)
                    drawFit(page.canvas, bitmap)
                    document.finishPage(page)
                    written++
                    onPageWritten?.invoke(written)
                } finally {
                    bitmap.recycle()
                }
            }
            check(written > 0) { "no page could be decoded" }
            document.writeTo(output)
        } finally {
            document.close()
        }
    }

    private fun drawFit(canvas: Canvas, bitmap: Bitmap) {
        canvas.drawRect(0f, 0f, PAGE_WIDTH.toFloat(), PAGE_HEIGHT.toFloat(), backgroundPaint)
        if (bitmap.width <= 0 || bitmap.height <= 0) return
        val scale = minOf(
            PAGE_WIDTH.toFloat() / bitmap.width,
            PAGE_HEIGHT.toFloat() / bitmap.height,
        )
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val left = (PAGE_WIDTH - width) / 2f
        val top = (PAGE_HEIGHT - height) / 2f
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), bitmapPaint)
    }

    private fun decodeSampled(file: File, maxWidth: Int): Bitmap? {
        if (!file.isFile || file.length() == 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= maxWidth) {
            sampleSize *= 2
        }
        // 原图可能在解码阶段就顶到堆上限，逐级加大采样重试比直接失败更友好。
        while (true) {
            try {
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                return BitmapFactory.decodeFile(file.absolutePath, options)
            } catch (error: OutOfMemoryError) {
                if (sampleSize >= 32) {
                    Timber.tag(TAG).w(error, "decode OOM after sampleSize=%d: %s", sampleSize, file.name)
                    return null
                }
                Timber.tag(TAG).w(error, "decode OOM, retry sampleSize=%d: %s", sampleSize * 2, file.name)
                sampleSize *= 2
            }
        }
    }
}
