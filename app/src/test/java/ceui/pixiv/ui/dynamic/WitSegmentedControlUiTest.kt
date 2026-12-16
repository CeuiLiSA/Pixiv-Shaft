package ceui.pixiv.ui.dynamic

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import ceui.lisa.R
import ceui.lisa.databinding.FragmentNewRightBinding
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.widget.WitSegmentedControl
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WitSegmentedControlUiTest {

    private fun themedContext(
        night: Boolean = false,
        fontScale: Float = 1.0f,
        locale: Locale = Locale.SIMPLIFIED_CHINESE,
        themeRes: Int = R.style.AppTheme_Index0,
    ): Context {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Configuration(app.resources.configuration).apply {
            densityDpi = 320
            this.fontScale = fontScale
            setLocale(locale)
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(app.createConfigurationContext(cfg), themeRes)
    }

    private fun layoutAndDraw(view: View, widthDp: Int, heightDp: Int = 800) {
        val d = view.resources.displayMetrics.density
        val wPx = (widthDp * d).toInt()
        val hPx = (heightDp * d).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(hPx, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bmp = Bitmap.createBitmap(
            view.measuredWidth.coerceAtLeast(1),
            view.measuredHeight.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        view.draw(Canvas(bmp))
        bmp.recycle()
    }

    private fun collectLabels(view: View): List<TextView> {
        val out = mutableListOf<TextView>()
        if (view is TextView && view.visibility == View.VISIBLE) out += view
        if (view is ViewGroup) {
            view.children.forEach { out += collectLabels(it) }
        }
        return out
    }

    private fun motionEvent(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float): MotionEvent =
        MotionEvent.obtain(downTime, eventTime, action, x, y, 0)

    @Test
    fun `touch tap, drag scrub, reselect, and sync re-entrant selectKey all work cleanly`() {
        val ctx = themedContext()
        val host = FrameLayout(ctx)
        val control = WitSegmentedControl(ctx)
        host.addView(control, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val selectedEvents = mutableListOf<Pair<Int, String>>()
        val reselectedEvents = mutableListOf<Pair<Int, String>>()

        control.setItems(
            listOf(
                WitSegmentedControl.Item("illust", "插画"),
                WitSegmentedControl.Item("manga", "漫画"),
                WitSegmentedControl.Item("novel", "小说"),
            ),
        )
        control.selectKey("illust", animate = false)
        control.setOnSegmentSelectedListener(
            object : WitSegmentedControl.OnSegmentSelectedListener {
                override fun onSelect(index: Int, key: String) {
                    selectedEvents += index to key
                    // Mirror real StateFlow / FragmentRight synchronous round-trip back into selectKey/selectIndex
                    control.selectKey(key, animate = true)
                    control.selectIndex(index, animate = false)
                }

                override fun onReselect(index: Int, key: String) {
                    reselectedEvents += index to key
                }
            },
        )

        layoutAndDraw(host, widthDp = 360, heightDp = 120)
        val labels = collectLabels(control)
        assertEquals(3, labels.size)
        assertTrue(labels[0].isSelected)
        assertFalse(labels[2].isSelected)

        // 1. Tap on segment 2 ("小说") via MotionEvent
        val track = control.getChildAt(0)
        val seg2CenterX = track.left + (labels[2].left + labels[2].right) * 0.5f
        val centerY = control.height * 0.5f
        val t0 = SystemClock.uptimeMillis()
        control.dispatchTouchEvent(motionEvent(t0, t0, MotionEvent.ACTION_DOWN, seg2CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t0, t0 + 30L, MotionEvent.ACTION_UP, seg2CenterX, centerY))

        assertEquals(listOf(2 to "novel"), selectedEvents)
        assertEquals(2, control.selectedSegmentIndex)
        assertEquals("novel", control.selectedKey)
        assertTrue(labels[2].isSelected)
        assertFalse(labels[0].isSelected)

        // 2. Tap same segment again -> fires onReselect, not onSelect
        val t1 = t0 + 200L
        control.dispatchTouchEvent(motionEvent(t1, t1, MotionEvent.ACTION_DOWN, seg2CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t1, t1 + 25L, MotionEvent.ACTION_UP, seg2CenterX, centerY))
        assertEquals(1, selectedEvents.size)
        assertEquals(listOf(2 to "novel"), reselectedEvents)

        // 3. Drag-scrub from segment 2 across segment 1 to segment 0
        val seg1CenterX = track.left + (labels[1].left + labels[1].right) * 0.5f
        val seg0CenterX = track.left + (labels[0].left + labels[0].right) * 0.5f
        val t2 = t1 + 200L
        control.dispatchTouchEvent(motionEvent(t2, t2, MotionEvent.ACTION_DOWN, seg2CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t2, t2 + 40L, MotionEvent.ACTION_MOVE, seg1CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t2, t2 + 80L, MotionEvent.ACTION_MOVE, seg0CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t2, t2 + 100L, MotionEvent.ACTION_UP, seg0CenterX, centerY))

        assertEquals(2, selectedEvents.size)
        assertEquals(0 to "illust", selectedEvents.last())
        assertEquals(0, control.selectedSegmentIndex)
        assertTrue(labels[0].isSelected)

        // 4. Drag away to segment 1 and back to segment 0 -> should NOT trigger onReselect
        val t3 = t2 + 250L
        control.dispatchTouchEvent(motionEvent(t3, t3, MotionEvent.ACTION_DOWN, seg0CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t3, t3 + 40L, MotionEvent.ACTION_MOVE, seg1CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t3, t3 + 80L, MotionEvent.ACTION_MOVE, seg0CenterX, centerY))
        control.dispatchTouchEvent(motionEvent(t3, t3 + 100L, MotionEvent.ACTION_UP, seg0CenterX, centerY))

        assertEquals(2, selectedEvents.size)
        assertEquals(1, reselectedEvents.size)
    }

    @Test
    fun `fragment_new_right filter bar hosts two WitSegmentedControls cleanly across narrow screens, themes, and locales`() {
        val cases = listOf(
            Triple(360, false, Locale.SIMPLIFIED_CHINESE),
            Triple(412, true, Locale.SIMPLIFIED_CHINESE),
            Triple(360, false, Locale.ENGLISH),
            Triple(360, true, Locale.Builder().setLanguage("tr").setRegion("TR").build()),
        )
        for ((widthDp, night, locale) in cases) {
            val ctx = themedContext(
                night = night,
                fontScale = if (locale.language == "tr") 1.15f else 1.0f,
                locale = locale,
                themeRes = if (night) R.style.AppTheme_Index5 else R.style.AppTheme_Index4,
            )
            val root = LayoutInflater.from(ctx).inflate(R.layout.fragment_new_right, FrameLayout(ctx), false)
            val binding = FragmentNewRightBinding.bind(root)

            binding.dynamicTypeToggle.setSegments(R.string.dynamic_type_illust_manga, R.string.string_171)
            binding.restrictToggle.setSegments(R.string.string_390, R.string.string_391, R.string.string_392)
            binding.dynamicTypeToggle.selectIndex(0, false)
            binding.restrictToggle.selectIndex(1, false)

            layoutAndDraw(binding.dynamicTitleHost, widthDp = widthDp, heightDp = 120)

            val density = ctx.resources.displayMetrics.density
            val minTouchPx = (44f * density).toInt()
            assertTrue("dynamicTypeToggle width > 0 ($locale)", binding.dynamicTypeToggle.width > 0)
            assertTrue("restrictToggle width > 0 ($locale)", binding.restrictToggle.width > 0)
            assertTrue("dynamicTypeToggle touch height >= 44dp", binding.dynamicTypeToggle.height >= minTouchPx)
            assertTrue("restrictToggle touch height >= 44dp", binding.restrictToggle.height >= minTouchPx)

            val typeLabels = collectLabels(binding.dynamicTypeToggle)
            val restrictLabels = collectLabels(binding.restrictToggle)
            assertEquals(2, typeLabels.size)
            assertEquals(3, restrictLabels.size)
            typeLabels.forEach { tv ->
                assertTrue("Type segment '${tv.text}' must remain visible on ${widthDp}dp $locale", tv.width > 0)
            }
            restrictLabels.forEach { tv ->
                assertTrue("Restrict segment '${tv.text}' must remain visible on ${widthDp}dp $locale", tv.width > 0)
            }
            assertTrue(typeLabels[0].isSelected)
            assertTrue(restrictLabels[1].isSelected)
        }
    }

    @Test
    fun `segmented control dynamically adapts to all app themes in light and dark modes with AA contrast`() {
        val themeStyles = listOf(
            R.style.AppTheme_Index0, // Indigo
            R.style.AppTheme_Index4, // Bright Yellow
            R.style.AppTheme_Index5, // Cherry Pink
            R.style.AppTheme_Index8, // Emerald Green
            R.style.AppTheme_Index10, // Snow White
        )
        for (night in listOf(false, true)) {
            val activeTextColors = mutableSetOf<Int>()
            val thumbStrokeColors = mutableSetOf<Int>()
            for (styleRes in themeStyles) {
                val ctx = themedContext(night = night, themeRes = styleRes)
                val control = WitSegmentedControl(ctx)
                control.setSegments(R.string.dynamic_type_illust_manga, R.string.string_171)
                layoutAndDraw(control, widthDp = 360, heightDp = 120)

                val activeText = control.resolvedActiveTextColor
                val thumbFill = control.resolvedThumbFillColor
                val contrast = ColorUtils.calculateContrast(
                    ColorUtils.setAlphaComponent(activeText, 255),
                    ColorUtils.setAlphaComponent(thumbFill, 255),
                )
                assertTrue(
                    "Active text contrast must be >= 4.5 on theme=$styleRes night=$night, got $contrast",
                    contrast >= 4.5,
                )
                activeTextColors += activeText
                thumbStrokeColors += control.resolvedThumbStrokeColor
            }
            assertTrue(
                "Expected distinct theme-adapted active text colors (night=$night), got $activeTextColors",
                activeTextColors.size >= 4,
            )
            assertTrue(
                "Expected distinct theme-adapted thumb stroke colors (night=$night), got $thumbStrokeColors",
                thumbStrokeColors.size >= 4,
            )
        }
    }

    @Test
    fun `applyTheme switching dark palette on light context updates track and idle text cleanly`() {
        val lightCtx = themedContext(night = false, themeRes = R.style.AppTheme_Index0)
        val control = WitSegmentedControl(lightCtx)
        control.setSegments(R.string.dynamic_type_illust_manga, R.string.string_171)
        layoutAndDraw(control, widthDp = 360, heightDp = 120)

        val darkPalette = V3Palette(primary = 0xFF6366F1.toInt(), isDark = true)
        control.applyTheme(darkPalette)
        layoutAndDraw(control, widthDp = 360, heightDp = 120)

        val labels = collectLabels(control)
        val idleColor = labels[1].currentTextColor
        val activeColor = control.resolvedActiveTextColor
        val darkThumbFill = control.resolvedThumbFillColor

        assertTrue(
            "Dark-applied idle label should be bright on dark surface",
            ColorUtils.calculateLuminance(idleColor) > 0.35,
        )
        assertTrue(
            "Dark-applied active label contrast >= 4.5 on dark thumb",
            ColorUtils.calculateContrast(
                ColorUtils.setAlphaComponent(activeColor, 255),
                ColorUtils.setAlphaComponent(darkThumbFill, 255),
            ) >= 4.5,
        )
    }
}
