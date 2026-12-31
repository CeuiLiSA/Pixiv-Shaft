package ceui.pixiv.ui.bulk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeUgoiraGifEncoderInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun encodesJpegAndWebpFallbackFramesAndPropagatesCancellation() {
        // Release 测试与 App 分开混淆，不能依赖目标 APK 中可能已被 R8 裁掉的 Kotlin 扩展。
        val temp = TemporaryFolder(context.cacheDir).apply { create() }
        try {
            val dir = temp.root
            val files = mutableListOf<File>()
            val webpIndex = 3
            val paint = Paint()
            for (i in 0 until 6) {
                val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.rgb(40, 80, 160))
                paint.color = Color.rgb(240, 60 + i * 25, 40)
                canvas.drawRect(10f + i * 16f, 20f, 50f + i * 16f, 90f, paint)
                val isWebp = i == webpIndex
                val file = File(dir, "%06d.%s".format(i, if (isWebp) "webp" else "jpg"))
                val fos = FileOutputStream(file)
                try {
                    val format = if (isWebp) {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    } else {
                        Bitmap.CompressFormat.JPEG
                    }
                    assertTrue(bmp.compress(format, 92, fos))
                } finally {
                    fos.close()
                    bmp.recycle()
                }
                files.add(file)
            }

            // 1) Normal full encode (covers native zune-jpeg + BitmapFactory WebP fallback + delta)
            val gifOut = ByteArrayOutputStream()
            val progressMarks = mutableListOf<Int>()
            encodeFramesToGif(files, List(files.size) { 25 }, gifOut) { pct ->
                progressMarks.add(pct)
            }
            val bytes = gifOut.toByteArray()
            assertTrue("GIF header missing", bytes.size > 32 && String(bytes, 0, 6) == "GIF89a")
            assertEquals("GIF trailer missing", 0x3B.toByte(), bytes[bytes.size - 1])
            assertEquals(6, progressMarks.size)
            assertEquals(100, progressMarks[progressMarks.size - 1])

            // Verify Android's own ImageDecoder accepts the produced GIF89a cleanly.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
                assertTrue("Expected AnimatedImageDrawable, got $drawable", drawable is AnimatedImageDrawable)
                assertEquals(160, drawable.intrinsicWidth)
                assertEquals(120, drawable.intrinsicHeight)
            }

            // 跳过坏帧也会上报进度，单独编码 WebP 才能确认回退解码确实产出了帧。
            val webpOut = ByteArrayOutputStream()
            encodeFramesToGif(files.subList(webpIndex, webpIndex + 1), List(1) { 25 }, webpOut) {}
            assertTrue("WebP fallback produced no GIF", webpOut.size() > 32)

            // 2) CancellationException thrown from onProgress must propagate untouched
            val cancelOut = ByteArrayOutputStream()
            var seen = 0
            try {
                encodeFramesToGif(files, List(files.size) { 40 }, cancelOut) {
                    seen++
                    if (seen >= 2) throw CancellationException("user aborted")
                }
                fail("Expected CancellationException")
            } catch (e: CancellationException) {
                assertEquals("user aborted", e.message)
                assertEquals(2, seen)
            }
        } finally {
            temp.delete()
        }
    }

    @Test
    fun benchmark600x600Jpeg60FramesOnDevice() {
        val dir = File(context.cacheDir, "rust_gif_bench_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val w = 600
            val h = 600
            val files = mutableListOf<File>()
            val base = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val basePixels = IntArray(w * h)
            for (y in 0 until h) {
                val g = y * 255 / h
                val row = y * w
                for (x in 0 until w) {
                    basePixels[row + x] = Color.rgb(x * 255 / w, g, 160)
                }
            }
            base.setPixels(basePixels, 0, w, 0, 0, w, h)
            val paint = Paint().apply { color = Color.rgb(240, 80, 110) }

            for (i in 0 until 60) {
                val frame = base.copy(Bitmap.Config.ARGB_8888, true)
                val canvas = Canvas(frame)
                val bx = ((i * 7) % (w - 80)).toFloat()
                val by = ((i * 5) % (h - 80)).toFloat()
                canvas.drawRect(bx, by, bx + 80f, by + 80f, paint)
                val f = File(dir, "%06d.jpg".format(i))
                FileOutputStream(f).use { frame.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                frame.recycle()
                files.add(f)
            }
            base.recycle()

            val out = ByteArrayOutputStream()
            val t0 = SystemClock.elapsedRealtime()
            encodeFramesToGif(files, List(files.size) { 20 }, out)
            val elapsedMs = SystemClock.elapsedRealtime() - t0
            val sizeKb = out.size() / 1024
            Log.i(
                "UgoiraGifBench",
                "Pixel8 600x600 x 60 JPEG frames: ${elapsedMs}ms (${"%.1f".format(elapsedMs / 60.0)}ms/frame), size=${sizeKb}KB",
            )
            assertTrue("Expected valid GIF output", out.size() > 1024)
        } finally {
            dir.deleteRecursively()
        }
    }
}
