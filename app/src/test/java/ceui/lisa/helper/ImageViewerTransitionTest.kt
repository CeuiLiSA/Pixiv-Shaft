package ceui.lisa.helper

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import ceui.lisa.view.DragDismissLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ImageViewerTransitionTest {

    @Test
    fun `non-finite back and drag progress values are ignored without crashing`() {
        val context = RuntimeEnvironment.getApplication()
        val root = DragDismissLayout(context).apply {
            background = ColorDrawable(Color.BLACK)
        }
        val content = View(context).apply {
            layout(0, 0, 1000, 1600)
        }
        val chrome = View(context)
        val transition = ImageViewerTransition(
            root = root,
            content = content,
            chromeViews = listOf(chrome),
            enterScreenBounds = null,
        )

        transition.onBackGestureProgress(0.5f, fromLeftEdge = true)
        val expectedScale = content.scaleX
        val expectedTx = content.translationX
        val expectedAlpha = chrome.alpha
        assertTrue(expectedScale < 1f && expectedScale.isFinite())

        transition.onBackGestureProgress(Float.NaN, fromLeftEdge = true)
        transition.onBackGestureProgress(Float.POSITIVE_INFINITY, fromLeftEdge = false)
        transition.onBackGestureProgress(Float.NEGATIVE_INFINITY, fromLeftEdge = true)

        assertEquals(expectedScale, content.scaleX, 0f)
        assertEquals(expectedScale, content.scaleY, 0f)
        assertEquals(expectedTx, content.translationX, 0f)
        assertEquals(expectedAlpha, chrome.alpha, 0f)

        transition.onDragProgress(Float.NaN)
        transition.onDragProgress(Float.POSITIVE_INFINITY)
        assertEquals(expectedAlpha, chrome.alpha, 0f)

        transition.onBackGestureProgress(0f, fromLeftEdge = true)
        assertEquals(1f, content.scaleX, 0.0001f)
        assertEquals(0f, content.translationX, 0.0001f)
    }
}
