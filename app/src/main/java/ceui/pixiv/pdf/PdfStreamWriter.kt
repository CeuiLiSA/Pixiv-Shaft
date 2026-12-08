package ceui.pixiv.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 一页一张图，按比例居中在 A4 上，逐页写入，内存中只保留当前页的位图。 */
internal object PdfStreamWriter {
    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val STANDARD_EDGE = 1600
    private const val OBJECTS_PER_PAGE = 4

    suspend fun write(
        pageCount: Int,
        output: OutputStream,
        originalQuality: Boolean,
        pageFile: suspend (Int) -> File,
        onPageWritten: (Int) -> Unit = {},
    ) {
        require(pageCount > 0)
        val pdf = PdfOutput(output.buffered(), 2 + pageCount * OBJECTS_PER_PAGE)
        pdf.write("%PDF-1.4\n%âãÏÓ\n".toByteArray(Charsets.ISO_8859_1))
        pdf.obj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        val pages = (0 until pageCount).joinToString(" ") { "${pageId(it)} 0 R" }
        pdf.obj(2, "<< /Type /Pages /Count $pageCount /Kids [$pages] >>")

        val coroutine = currentCoroutineContext()
        repeat(pageCount) { index ->
            coroutine.ensureActive()
            val bitmap = decode(pageFile(index), originalQuality)
                ?: error("Cannot decode PDF page ${index + 1}")
            try {
                writePage(pdf, pageId(index), bitmap) { coroutine.ensureActive() }
            } finally {
                bitmap.recycle()
            }
            onPageWritten(index + 1)
        }
        pdf.finish()
    }

    private fun pageId(index: Int): Int = 3 + index * OBJECTS_PER_PAGE

    private fun writePage(pdf: PdfOutput, pageId: Int, bitmap: Bitmap, checkActive: () -> Unit) {
        val contentsId = pageId + 1
        val imageId = pageId + 2
        val lengthId = pageId + 3
        pdf.obj(
            pageId,
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $PAGE_WIDTH $PAGE_HEIGHT] " +
                "/Resources << /XObject << /Im0 $imageId 0 R >> >> /Contents $contentsId 0 R >>",
        )

        val scale = minOf(PAGE_WIDTH.toDouble() / bitmap.width, PAGE_HEIGHT.toDouble() / bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val contents = String.format(
            Locale.ROOT,
            "q 1 g 0 0 $PAGE_WIDTH $PAGE_HEIGHT re f %.4f 0 0 %.4f %.4f %.4f cm /Im0 Do Q\n",
            width,
            height,
            (PAGE_WIDTH - width) / 2,
            (PAGE_HEIGHT - height) / 2,
        )
        pdf.obj(contentsId, "<< /Length ${contents.length} >>\nstream\n${contents}endstream")

        pdf.beginObject(imageId)
        pdf.text(
            "<< /Type /XObject /Subtype /Image /Width ${bitmap.width} /Height ${bitmap.height} " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode /Length $lengthId 0 R >>\nstream\n",
        )
        val imageStart = pdf.position
        writePixels(pdf, bitmap, checkActive)
        val imageLength = pdf.position - imageStart
        pdf.text("\nendstream\nendobj\n")
        pdf.obj(lengthId, imageLength.toString())
    }

    private fun writePixels(output: OutputStream, bitmap: Bitmap, checkActive: () -> Unit) {
        val pixels = IntArray(bitmap.width)
        val row = ByteArray(bitmap.width * 3)
        val deflater = Deflater()
        try {
            val stream = DeflaterOutputStream(output, deflater, 8192)
            repeat(bitmap.height) { y ->
                checkActive()
                bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
                var offset = 0
                for (pixel in pixels) {
                    val alpha = pixel ushr 24
                    row[offset++] = onWhite(pixel ushr 16 and 0xff, alpha)
                    row[offset++] = onWhite(pixel ushr 8 and 0xff, alpha)
                    row[offset++] = onWhite(pixel and 0xff, alpha)
                }
                stream.write(row)
            }
            stream.finish()
        } finally {
            deflater.end()
        }
    }

    private fun onWhite(value: Int, alpha: Int): Byte =
        (255 - ((255 - value) * alpha + 127) / 255).toByte()

    private fun decode(file: File, originalQuality: Boolean): Bitmap? {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        if (!originalQuality) {
            options.inJustDecodeBounds = true
            BitmapFactory.decodeFile(file.absolutePath, options)
            val longestEdge = maxOf(options.outWidth, options.outHeight)
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            var sample = 1
            while (longestEdge / (sample * 2) >= STANDARD_EDGE) {
                sample *= 2
            }
            options.inSampleSize = sample
            options.inJustDecodeBounds = false
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private class PdfOutput(private val output: OutputStream, objectCount: Int) : OutputStream() {
        private val offsets = LongArray(objectCount + 1)
        var position = 0L
            private set

        override fun write(value: Int) {
            output.write(value)
            position++
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            output.write(bytes, offset, length)
            position += length
        }

        fun text(value: String) = write(value.toByteArray(Charsets.US_ASCII))

        fun beginObject(id: Int) {
            offsets[id] = position
            text("$id 0 obj\n")
        }

        fun obj(id: Int, value: String) {
            beginObject(id)
            text("$value\nendobj\n")
        }

        fun finish() {
            val xref = position
            text("xref\n0 ${offsets.size}\n0000000000 65535 f \n")
            for (id in 1 until offsets.size) {
                val offset = offsets[id].toString()
                check(offset.length <= 10) { "PDF exceeds cross-reference table limit" }
                text("${offset.padStart(10, '0')} 00000 n \n")
            }
            text("trailer\n<< /Size ${offsets.size} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
            output.flush()
        }
    }
}
