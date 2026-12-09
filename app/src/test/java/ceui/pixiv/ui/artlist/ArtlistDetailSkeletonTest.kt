package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.pixiv.ui.common.IllustListLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtlistDetailSkeletonTest {
    @Test
    fun gridStartsBelowWorksHeaderAndTracksToolbarAndFontSize() {
        val normal = firstArtworkRow(toolbarHeight = 92, fontScale = 1f, dark = false)
        assertTrue("Artwork tiles must leave room for the works header", normal >= 700)
        assertEquals(normal + 24, firstArtworkRow(toolbarHeight = 116, fontScale = 1f, dark = false))
        assertTrue(firstArtworkRow(toolbarHeight = 92, fontScale = 1.6f, dark = true) > normal)
    }

    private fun firstArtworkRow(toolbarHeight: Int, fontScale: Float, dark: Boolean): Int {
        val application = RuntimeEnvironment.getApplication()
        val configuration = Configuration(application.resources.configuration).apply {
            this.fontScale = fontScale
            uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        val context = application.createConfigurationContext(configuration)
        val view = ArtlistDetailSkeletonView(context, ArtlistDetailTab.WORKS, IllustListLayout.GRID, 2)
        view.layout(0, 0, 320, 1100)
        view.applyTopToolbarHeight(toolbarHeight)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            val block = ContextCompat.getColor(context, ceui.pixiv.feeds.R.color.feed_skeleton_block)
            val background = ContextCompat.getColor(context, R.color.v3_bg)
            val tileTop = (0 until view.height - 120).first { y ->
                (y until y + 120).all { row ->
                    bitmap.getPixel(80, row) == block &&
                        bitmap.getPixel(240, row) == block &&
                        bitmap.getPixel(160, row) == background
                }
            }
            assertEquals(background, bitmap.getPixel(0, tileTop + 20))
            assertEquals(background, bitmap.getPixel(view.width - 1, tileTop + 20))
            return tileTop
        } finally {
            bitmap.recycle()
        }
    }
}
