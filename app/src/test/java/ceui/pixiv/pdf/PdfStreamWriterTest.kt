package ceui.pixiv.pdf

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.InflaterInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfStreamWriterTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `writes every page in order with valid cross references and lossless pixels`() {
        val red = image(1, 1, Color.RED)
        val blue = image(1, 1, Color.BLUE)
        val output = write(listOf(red, blue), original = true)
        val text = output.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("/Count 2 /Kids [3 0 R 7 0 R]"))
        val xref = text.substringAfterLast("startxref\n").lineSequence().first().toInt()
        val references = text.substring(xref).lineSequence().take(13).toList()
        assertEquals("xref", references[0])
        assertEquals("0 11", references[1])
        references.drop(3).forEachIndexed { index, reference ->
            val offset = reference.substringBefore(' ').toInt()
            assertTrue(text.startsWith("${index + 1} 0 obj\n", offset))
        }

        val streams = Regex("/Filter /FlateDecode /Length (\\d+) 0 R >>\nstream\n")
            .findAll(text)
            .map { match ->
                val start = match.range.last + 1
                val length = text.substringAfter("\n${match.groupValues[1]} 0 obj\n").substringBefore('\n').toInt()
                InflaterInputStream(output.inputStream(start, length)).use { it.readBytes() }
            }
            .toList()
        assertEquals(2, streams.size)
        assertArrayEquals(byteArrayOf(-1, 0, 0), streams[0])
        assertArrayEquals(byteArrayOf(0, 0, -1), streams[1])
    }

    @Test
    fun `fails the whole document if a later page is unreadable`() {
        val good = image(2, 2, Color.RED)
        val bad = temporary.newFile().apply { writeText("not an image") }
        val error = assertThrows(IllegalStateException::class.java) {
            write(listOf(good, bad), original = false)
        }
        assertEquals("Cannot decode PDF page 2", error.message)
    }

    @Test
    fun `original keeps wide page resolution while standard samples by long edge`() {
        val wide = image(9000, 16, Color.WHITE)
        val tall = image(16, 6400, Color.WHITE)
        val original = write(listOf(wide), original = true).toString(Charsets.ISO_8859_1)
        val standard = write(listOf(tall), original = false).toString(Charsets.ISO_8859_1)
        assertTrue(original.contains("/Width 9000 /Height 16"))
        assertTrue(standard.contains("/Width 4 /Height 1600"))
    }

    private fun image(width: Int, height: Int, color: Int): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            temporary.newFile().apply {
                outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun write(files: List<File>, original: Boolean): ByteArray = runBlocking {
        val output = ByteArrayOutputStream()
        PdfStreamWriter.write(files.size, output, original, pageFile = { files[it] })
        output.toByteArray()
    }
}
