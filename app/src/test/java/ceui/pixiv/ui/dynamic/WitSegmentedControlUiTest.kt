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
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import ceui.lisa.R
import ceui.lisa.databinding.FragmentEmailBackupV3Binding
import ceui.lisa.databinding.FragmentLeftBinding
import ceui.lisa.databinding.FragmentNewRightBinding
import ceui.lisa.databinding.ItemFolderDetailHeroBinding
import ceui.lisa.databinding.ItemReaderSettingSegmentedBinding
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

    @Test
    fun `fillWidth stretches track across host with equal segment widths`() {
        val ctx = themedContext(night = false, themeRes = R.style.AppTheme_Index0)
        val host = FrameLayout(ctx)
        val control = WitSegmentedControl(ctx).apply {
            setFillWidth(true)
            setItems(
                listOf(
                    WitSegmentedControl.Item("a", "短"),
                    WitSegmentedControl.Item("b", "一段相对更长的选项文案"),
                ),
            )
            selectKey("b", animate = false)
        }
        host.addView(control, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layoutAndDraw(host, widthDp = 360, heightDp = 120)

        val track = control.getChildAt(0)
        val labels = collectLabels(control)
        assertEquals(2, labels.size)
        assertEquals("Track must stretch to match parent width", host.width, track.width)
        assertTrue(
            "Equal-weight segments should split width evenly (got ${labels[0].width} vs ${labels[1].width})",
            kotlin.math.abs(labels[0].width - labels[1].width) <= 2,
        )
        assertTrue(labels[1].isSelected)
    }

    @Test
    fun `submitItems updates live badge labels in place while preserving selection`() {
        val ctx = themedContext(night = false, themeRes = R.style.AppTheme_Index0)
        val host = FrameLayout(ctx)
        val control = WitSegmentedControl(ctx)
        val selections = mutableListOf<String>()
        control.setOnSegmentSelectedListener(
            object : WitSegmentedControl.OnSegmentSelectedListener {
                override fun onSelect(index: Int, key: String) {
                    selections += key
                }
            },
        )
        control.submitItems(
            listOf(
                WitSegmentedControl.Item("all", "全部"),
                WitSegmentedControl.Item("reply", "评论"),
                WitSegmentedControl.Item("like", "点赞"),
            ),
            selectedKey = "reply",
        )
        host.addView(control, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layoutAndDraw(host, widthDp = 360, heightDp = 120)

        val initialLabels = collectLabels(control)
        assertEquals(1, control.selectedSegmentIndex)
        assertEquals("评论", initialLabels[1].text.toString())

        // Live unread count update should mutate label in place without resetting selection or firing onSelect.
        control.submitItems(
            listOf(
                WitSegmentedControl.Item("all", "全部"),
                WitSegmentedControl.Item("reply", "评论 · 12"),
                WitSegmentedControl.Item("like", "点赞 · 3"),
            ),
            selectedKey = "reply",
        )
        layoutAndDraw(host, widthDp = 360, heightDp = 120)

        val updatedLabels = collectLabels(control)
        assertTrue("Segment label view instance should be reused in place", initialLabels[1] === updatedLabels[1])
        assertEquals("评论 · 12", updatedLabels[1].text.toString())
        assertEquals("点赞 · 3", updatedLabels[2].text.toString())
        assertEquals(1, control.selectedSegmentIndex)
        assertTrue(updatedLabels[1].isSelected)
        assertTrue("Programmatic submitItems must not invoke onSelect", selections.isEmpty())
    }

    @Test
    fun `overflowing HorizontalScrollView parent stays scrollable while taps still select segments`() {
        val ctx = themedContext(night = false, themeRes = R.style.AppTheme_Index0)
        val scroller = object : HorizontalScrollView(ctx) {
            var disallowInterceptRequested = false
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                if (disallowIntercept) disallowInterceptRequested = true
                super.requestDisallowInterceptTouchEvent(disallowIntercept)
            }
        }
        val control = WitSegmentedControl(ctx).apply {
            setItems(
                listOf(
                    WitSegmentedControl.Item("0", "Category Alpha One"),
                    WitSegmentedControl.Item("1", "Category Beta Two"),
                    WitSegmentedControl.Item("2", "Category Gamma Three"),
                    WitSegmentedControl.Item("3", "Category Delta Four"),
                    WitSegmentedControl.Item("4", "Category Epsilon Five"),
                ),
            )
        }
        scroller.addView(control, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layoutAndDraw(scroller, widthDp = 120, heightDp = 100)

        assertTrue(
            "Control (${control.width}px) should overflow 120dp (${scroller.width}px) viewport",
            control.width > scroller.width,
        )
        assertTrue("Scroller must report horizontal scrollability", scroller.canScrollHorizontally(1))

        val labels = collectLabels(control)
        val track = control.getChildAt(0)
        val tapX = track.left + (labels[1].left + labels[1].right) * 0.5f
        val tapY = control.height * 0.5f
        val t0 = SystemClock.uptimeMillis()
        control.dispatchTouchEvent(motionEvent(t0, t0, MotionEvent.ACTION_DOWN, tapX, tapY))
        assertFalse(
            "Overflowing HorizontalScrollView must not be blocked from intercepting horizontal drags",
            scroller.disallowInterceptRequested,
        )
        control.dispatchTouchEvent(motionEvent(t0, t0 + 25L, MotionEvent.ACTION_UP, tapX, tapY))
        assertEquals(1, control.selectedSegmentIndex)
        assertTrue(labels[1].isSelected)
    }

    @Test
    fun `migrated layouts host WitSegmentedControl cleanly in day and night on narrow screens`() {
        for (night in listOf(false, true)) {
            val ctx = themedContext(night = night, fontScale = 1.15f, themeRes = R.style.AppTheme_Index0)

            // 1. UserV3CollectionFragment layout
            val colRoot = LayoutInflater.from(ctx).inflate(R.layout.fragment_user_v3_collection, FrameLayout(ctx), false)
            val colControl = colRoot.findViewById<WitSegmentedControl>(R.id.collection_seg_control)
            colControl.setSegments(R.string.string_164, R.string.string_192)
            layoutAndDraw(colRoot, widthDp = 360, heightDp = 160)
            assertEquals(2, collectLabels(colControl).size)
            assertTrue(colControl.width > 0)

            // 2. FragmentLeft wide header layout
            val leftBinding = FragmentLeftBinding.inflate(LayoutInflater.from(ctx))
            leftBinding.wideHeader.visibility = View.VISIBLE
            leftBinding.wideTabs.setSegments(R.string.type_illust, R.string.type_manga, R.string.type_novel)
            layoutAndDraw(leftBinding.wideHeader, widthDp = 720, heightDp = 200)
            assertEquals(3, collectLabels(leftBinding.wideTabs).size)
            assertTrue(leftBinding.wideTabs.width > 0)

            // 3. Community notifications filter layout
            val notifRoot = LayoutInflater.from(ctx).inflate(R.layout.fragment_community_notifications, FrameLayout(ctx), false)
            val notifControl = notifRoot.findViewById<WitSegmentedControl>(R.id.community_notif_filter_control)
            notifControl.setSegments(
                R.string.community_notif_filter_all,
                R.string.community_notif_filter_reply,
                R.string.community_notif_filter_like,
                R.string.community_notif_filter_artlist,
                R.string.community_notif_filter_follow,
            )
            layoutAndDraw(notifRoot, widthDp = 360, heightDp = 200)
            assertEquals(5, collectLabels(notifControl).size)

            // 4. Folder detail hero layout
            val folderBinding = ItemFolderDetailHeroBinding.inflate(LayoutInflater.from(ctx))
            folderBinding.heroFilterControl.setItems(
                listOf(
                    WitSegmentedControl.Item("all", "全部 12"),
                    WitSegmentedControl.Item("artist", "画师 5"),
                    WitSegmentedControl.Item("artlist", "画单 3"),
                    WitSegmentedControl.Item("tag", "标签 4"),
                ),
            )
            layoutAndDraw(folderBinding.root, widthDp = 360, heightDp = 500)
            assertEquals(4, collectLabels(folderBinding.heroFilterControl).size)

            // 5. Email backup V3 layout (fillWidth)
            val backupBinding = FragmentEmailBackupV3Binding.inflate(LayoutInflater.from(ctx))
            backupBinding.segmentControl.setSegments(R.string.email_backup_seg_backup, R.string.email_backup_seg_restore)
            layoutAndDraw(backupBinding.formContainer, widthDp = 360, heightDp = 300)
            assertEquals(2, collectLabels(backupBinding.segmentControl).size)

            // 6. Reader setting segmented row layout (fillWidth)
            val readerBinding = ItemReaderSettingSegmentedBinding.inflate(LayoutInflater.from(ctx))
            readerBinding.labelText.text = "翻页方式"
            readerBinding.segmentedControl.setItems(
                listOf(
                    WitSegmentedControl.Item("0", "滚动"),
                    WitSegmentedControl.Item("1", "平移"),
                    WitSegmentedControl.Item("2", "无动画"),
                ),
            )
            layoutAndDraw(readerBinding.root, widthDp = 360, heightDp = 160)
            assertEquals(3, collectLabels(readerBinding.segmentedControl).size)
        }
    }
}
