package ceui.pixiv.ui.artlist

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtlistCoverCropperTest {

    @Test
    fun `minScale and clamp always keep the 1 to 1 crop square completely covered`() {
        val cropSide = 300f
        // Landscape 1200x600 -> minScale is 300/600 = 0.5, scaled width is 600 -> max offsetX is 150, offsetY is 0
        val minS = SquareCropMath.minScale(1200f, 600f, cropSide)
        assertEquals(0.5f, minS, 1e-4f)

        val clamped = SquareCropMath.clamp(1200f, 600f, cropSide, 0.1f, 999f, -999f)
        assertEquals(0.5f, clamped.scale, 1e-4f)
        assertEquals(150f, clamped.offsetX, 1e-4f)
        assertEquals(0f, clamped.offsetY, 1e-4f)

        val leftEdgeRect = SquareCropMath.toNormalizedRect(1200f, 600f, cropSide, clamped)
        assertEquals(0f, leftEdgeRect.left, 1e-4f)
        assertEquals(0.5f, leftEdgeRect.right, 1e-4f)
        assertEquals(0f, leftEdgeRect.top, 1e-4f)
        assertEquals(1f, leftEdgeRect.bottom, 1e-4f)
    }

    @Test
    fun `zoomAround keeps image focal point fixed and normalized round-trip restores state`() {
        val cropSide = 400f
        val start = SquareCropTransform(SquareCropMath.minScale(1000f, 800f, cropSide), 0f, 0f)
        val focusX = 80f
        val focusY = -60f

        val imagePointBeforeX = (focusX - start.offsetX) / start.scale
        val imagePointBeforeY = (focusY - start.offsetY) / start.scale

        val zoomed = SquareCropMath.zoomAround(
            imageWidth = 1000f,
            imageHeight = 800f,
            cropSide = cropSide,
            current = start,
            targetScale = start.scale * 2f,
            focusXFromCenter = focusX,
            focusYFromCenter = focusY,
        )

        val imagePointAfterX = (focusX - zoomed.offsetX) / zoomed.scale
        val imagePointAfterY = (focusY - zoomed.offsetY) / zoomed.scale
        assertEquals(imagePointBeforeX, imagePointAfterX, 1e-3f)
        assertEquals(imagePointBeforeY, imagePointAfterY, 1e-3f)

        val normalized = SquareCropMath.toNormalizedRect(1000f, 800f, cropSide, zoomed)
        val zoomMult = zoomed.scale / start.scale
        val restored = SquareCropMath.fromNormalizedCenter(
            imageWidth = 1000f,
            imageHeight = 800f,
            cropSide = cropSide,
            zoomMultiplier = zoomMult,
            centerXFrac = normalized.centerX,
            centerYFrac = normalized.centerY,
        )
        assertEquals(zoomed.scale, restored.scale, 1e-3f)
        assertEquals(zoomed.offsetX, restored.offsetX, 1e-2f)
        assertEquals(zoomed.offsetY, restored.offsetY, 1e-2f)
    }

    @Test
    fun `toExactSquarePixelRect guarantees exact 1 to 1 dimensions within bitmap bounds`() {
        val cases = listOf(
            Triple(1920, 1080, NormalizedCropRect(0.25f, 0f, 0.8125f, 1f)),
            Triple(1080, 1920, NormalizedCropRect(0f, 0.3f, 1f, 0.8625f)),
            Triple(500, 500, NormalizedCropRect(0f, 0f, 1f, 1f)),
            Triple(777, 333, NormalizedCropRect(0.95f, 0.95f, 1f, 1f)),
        )
        for ((w, h, norm) in cases) {
            val rect = SquareCropMath.toExactSquarePixelRect(w, h, norm)
            assertEquals("width must equal height for ${w}x$h", rect.width(), rect.height())
            assertTrue(rect.width() >= 1)
            assertTrue(rect.left >= 0 && rect.top >= 0)
            assertTrue(rect.right <= w && rect.bottom <= h)
        }
    }

    @Test
    fun `exportSquareCrop writes exact 1 to 1 square JPEG cropped to requested region`() {
        val context = RuntimeEnvironment.getApplication()
        // Create a 400x200 image: left half solid red, right half solid blue
        val source = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(source)
        canvas.drawRect(0f, 0f, 200f, 200f, Paint().apply { color = Color.RED })
        canvas.drawRect(200f, 0f, 400f, 200f, Paint().apply { color = Color.BLUE })

        val inputFile = File(context.cacheDir, "crop_test_source.png")
        FileOutputStream(inputFile).use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        source.recycle()

        try {
            // Crop strictly the right half (blue square: x in 0.5..1.0, y in 0.0..1.0)
            val croppedFile = ArtlistCoverCropIO.exportSquareCrop(
                context = context,
                uri = Uri.fromFile(inputFile),
                normalized = NormalizedCropRect(0.5f, 0f, 1f, 1f),
                maxOutputSide = 1080,
            )
            try {
                assertTrue(croppedFile.isFile && croppedFile.length() > 0L)
                val decoded = BitmapFactory.decodeFile(croppedFile.absolutePath)
                try {
                    assertEquals(200, decoded.width)
                    assertEquals(200, decoded.height)
                    val centerPixel = decoded.getPixel(100, 100)
                    assertTrue("Expected predominantly blue pixel", Color.blue(centerPixel) > 200)
                    assertTrue("Expected low red channel", Color.red(centerPixel) < 40)
                } finally {
                    decoded.recycle()
                }
            } finally {
                ArtlistCoverCropIO.deleteTempCover(croppedFile.absolutePath)
            }
        } finally {
            inputFile.delete()
        }
    }

    @Test
    fun `computeSampleSize bounds large images while preserving target crop side`() {
        assertEquals(
            2,
            SquareCropMath.computeSampleSize(
                rawWidth = 4000,
                rawHeight = 3000,
                orientedWidth = 4000,
                cropWidthFrac = 0.75f,
                maxDecodeSide = 3072,
                maxOutputSide = 1080,
            ),
        )
        assertEquals(
            8,
            SquareCropMath.computeSampleSize(
                rawWidth = 10000,
                rawHeight = 10000,
                orientedWidth = 10000,
                cropWidthFrac = 1f,
                maxDecodeSide = 3072,
                maxOutputSide = 1080,
            ),
        )
    }
}
