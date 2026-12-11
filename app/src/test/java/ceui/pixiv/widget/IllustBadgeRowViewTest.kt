package ceui.pixiv.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View.MeasureSpec
import androidx.appcompat.view.ContextThemeWrapper
import ceui.lisa.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "420dpi")
class IllustBadgeRowViewTest {

    private class RecordingCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val drawnRects = mutableListOf<RectF>()
        val drawnTexts = mutableListOf<Triple<String, Float, Float>>()

        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
            drawnRects += RectF(rect)
            super.drawRoundRect(rect, rx, ry, paint)
        }

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            drawnTexts += Triple(text, x, y)
            super.drawText(text, x, y, paint)
        }
    }

    @Test
    fun `two badges that fit on one line in onMeasure must not wrap and clip in onDraw`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val view = IllustBadgeRowView(context)
        view.setBadges(
            listOf(
                IllustBadgeRowView.Badge("6P"),
                IllustBadgeRowView.Badge("AI"),
            ),
        )

        val cardWidthPx = (180 * context.resources.displayMetrics.density).toInt()
        view.measure(
            MeasureSpec.makeMeasureSpec(cardWidthPx, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)

        val bitmap = Bitmap.createBitmap(
            view.width.coerceAtLeast(1),
            view.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = RecordingCanvas(bitmap)
        view.draw(canvas)

        assertTrue("Expected 2 badge rects, got ${canvas.drawnRects.size}", canvas.drawnRects.size == 2)
        val first = canvas.drawnRects[0]
        val second = canvas.drawnRects[1]

        assertTrue(
            "Second badge wrapped to next line (first=$first, second=$second, viewSize=${view.width}x${view.height})",
            second.top == first.top,
        )
        assertTrue(
            "Second badge clipped below view bottom (second.bottom=${second.bottom}, view.height=${view.height})",
            second.bottom <= view.height.toFloat(),
        )
    }

    @Test
    fun `wrapped badges on narrow card fit completely within measured bounds`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val view = IllustBadgeRowView(context)
        view.setBadges(
            listOf(
                IllustBadgeRowView.Badge("R-18"),
                IllustBadgeRowView.Badge("6P"),
                IllustBadgeRowView.Badge("GIF"),
                IllustBadgeRowView.Badge("AI"),
            ),
        )

        val narrowWidthPx = (80 * context.resources.displayMetrics.density).toInt()
        view.measure(
            MeasureSpec.makeMeasureSpec(narrowWidthPx, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)

        val bitmap = Bitmap.createBitmap(
            view.width.coerceAtLeast(1),
            view.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = RecordingCanvas(bitmap)
        view.draw(canvas)

        assertTrue("Expected 4 badge rects, got ${canvas.drawnRects.size}", canvas.drawnRects.size == 4)
        for ((index, rect) in canvas.drawnRects.withIndex()) {
            assertTrue(
                "Badge $index clipped horizontally (rect=$rect, width=${view.width})",
                rect.right <= view.width.toFloat(),
            )
            assertTrue(
                "Badge $index clipped vertically (rect=$rect, height=${view.height})",
                rect.bottom <= view.height.toFloat(),
            )
        }
    }
}
