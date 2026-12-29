package ceui.pixiv.ui.bulk

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeUgoiraGifEncoderTest {

    @Test
    fun `empty frame list throws before loading native library`() {
        val out = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) {
            encodeFramesToGif(emptyList(), emptyList(), out)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NativeUgoiraGifEncoder.encode(emptyList(), IntArray(0), out)
        }
    }

    @Test
    fun `mismatched files and delays throws IllegalArgumentException`() {
        val out = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) {
            NativeUgoiraGifEncoder.encode(listOf(File("a.jpg"), File("b.jpg")), intArrayOf(5), out)
        }
    }

    @Test
    fun `callback bridge forwards chunks and progress without closing stream`() {
        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
                super.close()
            }
        }
        val progress = mutableListOf<Int>()
        val bridge = NativeUgoiraGifEncoder.CallbackBridge(out) { progress.add(it) }

        bridge.writeChunk(byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x00), 6)
        bridge.reportProgress(50)
        bridge.reportProgress(100)

        assertArrayEquals("GIF89a".toByteArray(), out.toByteArray())
        assertEquals(listOf(50, 100), progress)
        assertEquals(false, closed)
    }

    @Test
    fun `packBitmapRgba encodes little-endian dimensions and straight RGBA bytes`() {
        val bmp = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888)
        try {
            bmp.setPixel(0, 0, Color.argb(255, 10, 20, 30))
            bmp.setPixel(1, 0, Color.argb(0, 40, 50, 60))

            val packed = NativeUgoiraGifEncoder.packBitmapRgba(bmp)
            assertEquals(8 + 2 * 4, packed.size)

            val header = ByteBuffer.wrap(packed, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(2, header.int)
            assertEquals(1, header.int)

            // Pixel 0: opaque (10, 20, 30, 255)
            assertEquals(10, packed[8].toInt() and 0xFF)
            assertEquals(20, packed[9].toInt() and 0xFF)
            assertEquals(30, packed[10].toInt() and 0xFF)
            assertEquals(255, packed[11].toInt() and 0xFF)

            // Pixel 1: transparent alpha=0
            assertEquals(0, packed[15].toInt() and 0xFF)
        } finally {
            bmp.recycle()
        }
    }
}
