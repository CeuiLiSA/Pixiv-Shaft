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

    @Test
    fun `spring velocity helpers sanitize non-finite inputs and preserve direction`() {
        assertEquals(0f, ImageViewerTransition.sanitizeVelocity(Float.NaN), 0f)
        assertEquals(0f, ImageViewerTransition.sanitizeVelocity(Float.POSITIVE_INFINITY), 0f)
        assertEquals(6000f, ImageViewerTransition.sanitizeVelocity(20_000f), 0f)
        assertEquals(-6000f, ImageViewerTransition.sanitizeVelocity(-20_000f), 0f)

        // 向下拖出 200px 后向上回甩(-1000px/s) → 正向加速回弹
        val accelReturn = ImageViewerTransition.computeReturnProgressVelocity(200f, -1000f)
        assertTrue("Upward flick toward rest should produce positive progress velocity, got $accelReturn", accelReturn > 0f)
        // 小位移顺向甩手受分母下限与下界钳制保护，不会放大到极端负速度
        val smallDispSameDir = ImageViewerTransition.computeReturnProgressVelocity(15f, 1200f)
        assertTrue("Small displacement velocity must stay bounded, got $smallDispSameDir", smallDispSameDir in -2500f..0f)
        // 近原点保护：位移极小时不除零放大
        assertEquals(0f, ImageViewerTransition.computeReturnProgressVelocity(4f, -1000f), 0f)
        assertEquals(0f, ImageViewerTransition.computeReturnProgressVelocity(200f, Float.NaN), 0f)

        val boost = ImageViewerTransition.computeSwipeProgressBoost(1600, 2400f)
        assertTrue("Swipe flick should boost shrink progress velocity, got $boost", boost > 0f)
        assertEquals(0f, ImageViewerTransition.computeSwipeProgressBoost(0, 2400f), 0f)
    }

    @Test
    fun `springBack and swipe playExit handle velocities safely without crashing`() {
        val context = RuntimeEnvironment.getApplication()
        val root = DragDismissLayout(context).apply {
            background = ColorDrawable(Color.BLACK)
        }
        val content = View(context).apply {
            layout(0, 0, 1000, 1600)
            translationX = 40f
            translationY = 220f
            scaleX = 0.85f
            scaleY = 0.85f
        }
        val chrome = View(context).apply { alpha = 0.3f }
        val transition = ImageViewerTransition(
            root = root,
            content = content,
            chromeViews = listOf(chrome),
            enterScreenBounds = intArrayOf(100, 200, 500, 800),
        )

        transition.springBack(velocityY = Float.NaN)
        transition.springBack(velocityY = -1200f)
        assertTrue(root.dragSuspended)

        var exitCalls = 0
        transition.playExit(
            backToBounds = false,
            direction = DragDismissLayout.Direction.DOWN,
            velocityY = 2600f,
            fromSwipe = true,
        ) { exitCalls++ }
        // 重复调用应被忽略
        transition.playExit(
            backToBounds = false,
            direction = DragDismissLayout.Direction.DOWN,
            velocityY = 2600f,
            fromSwipe = true,
        ) { exitCalls++ }
        assertTrue("Duplicate playExit must not synchronously double-fire", exitCalls <= 1)
    }
}
