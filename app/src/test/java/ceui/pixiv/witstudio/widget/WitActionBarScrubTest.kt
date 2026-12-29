package ceui.pixiv.witstudio.widget

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.view.ContextThemeWrapper
import ceui.lisa.R
import com.google.android.material.bottomnavigation.BottomNavigationView
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WitActionBarScrubTest {

    @Test
    fun `glass action bar scrubs across slots, applies nudge, and commits hovered slot on release`() {
        val context = RuntimeEnvironment.getApplication()
        val glass = WitLiquidGlassView(context)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val slot0 = FrameLayout(context)
        val slot1 = FrameLayout(context)
        var clicks0 = 0
        var clicks1 = 0
        slot0.setOnClickListener { clicks0++ }
        slot1.setOnClickListener { clicks1++ }
        row.addView(slot0, LinearLayout.LayoutParams(120, 80))
        row.addView(slot1, LinearLayout.LayoutParams(120, 80))
        glass.addView(row, FrameLayout.LayoutParams(240, 80))
        glass.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY),
        )
        glass.layout(0, 0, 240, 80)

        WitActionBarScrub.attachGlass(glass) { listOf(slot0, slot1) }

        val downTime = SystemClock.uptimeMillis()
        glass.dispatchTouchEvent(obtainEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 60f, 40f))
        glass.dispatchTouchEvent(obtainEvent(downTime, downTime + 40, MotionEvent.ACTION_MOVE, 180f, 40f))
        assertTrue("Horizontal scrub should nudge capsule toward drag direction", glass.translationX > 0f)

        glass.dispatchTouchEvent(obtainEvent(downTime, downTime + 80, MotionEvent.ACTION_UP, 180f, 40f))
        assertEquals(0, clicks0)
        assertEquals(1, clicks1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `long press fires on stationary hold and suppresses click on release`() {
        val context = RuntimeEnvironment.getApplication()
        val glass = WitLiquidGlassView(context)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val slot0 = FrameLayout(context)
        var clicks = 0
        var longClicks = 0
        slot0.setOnClickListener { clicks++ }
        slot0.setOnLongClickListener {
            longClicks++
            true
        }
        row.addView(slot0, LinearLayout.LayoutParams(120, 80))
        glass.addView(row, FrameLayout.LayoutParams(120, 80))
        glass.measure(
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY),
        )
        glass.layout(0, 0, 120, 80)

        WitActionBarScrub.attachGlass(glass) { listOf(slot0) }

        val downTime = SystemClock.uptimeMillis()
        glass.dispatchTouchEvent(obtainEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 60f, 40f))
        shadowOf(Looper.getMainLooper()).idleFor(
            ViewConfiguration.getLongPressTimeout().toLong() + 50L,
            TimeUnit.MILLISECONDS,
        )
        assertEquals(1, longClicks)

        glass.dispatchTouchEvent(obtainEvent(downTime, downTime + 600, MotionEvent.ACTION_UP, 60f, 40f))
        assertEquals("Click must be suppressed after long press", 0, clicks)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `group action bar scrubs from second slot back to first slot`() {
        val context = RuntimeEnvironment.getApplication()
        val bar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val btn0 = FrameLayout(context)
        val btn1 = FrameLayout(context)
        var clicks0 = 0
        var clicks1 = 0
        btn0.setOnClickListener { clicks0++ }
        btn1.setOnClickListener { clicks1++ }
        bar.addView(btn0, LinearLayout.LayoutParams(150, 80))
        bar.addView(btn1, LinearLayout.LayoutParams(150, 80))
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY),
        )
        bar.layout(0, 0, 300, 80)

        WitActionBarScrub.attachGroup(bar) { listOf(btn0, btn1) }

        val downTime = SystemClock.uptimeMillis()
        bar.dispatchTouchEvent(obtainEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 220f, 40f))
        bar.dispatchTouchEvent(obtainEvent(downTime, downTime + 40, MotionEvent.ACTION_MOVE, 60f, 40f))
        assertTrue("Leftward scrub should nudge bar left", bar.translationX < 0f)
        bar.dispatchTouchEvent(obtainEvent(downTime, downTime + 80, MotionEvent.ACTION_UP, 60f, 40f))
        assertEquals(1, clicks0)
        assertEquals(0, clicks1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `group action bar skips disabled slot and cancels click when dragged far vertically`() {
        val context = RuntimeEnvironment.getApplication()
        val bar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val btn0 = FrameLayout(context)
        val btn1 = FrameLayout(context)
        var clicks0 = 0
        var clicks1 = 0
        btn0.setOnClickListener { clicks0++ }
        btn1.setOnClickListener { clicks1++ }
        btn1.isEnabled = false
        bar.addView(btn0, LinearLayout.LayoutParams(150, 80))
        bar.addView(btn1, LinearLayout.LayoutParams(150, 80))
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY),
        )
        bar.layout(0, 0, 300, 80)

        WitActionBarScrub.attachGroup(bar) { listOf(btn0, btn1) }

        val downTime = SystemClock.uptimeMillis()
        // 按下 btn0 后大幅向上拖离操作栏，松手应取消点击
        bar.dispatchTouchEvent(obtainEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 60f, 40f))
        bar.dispatchTouchEvent(obtainEvent(downTime, downTime + 40, MotionEvent.ACTION_MOVE, 60f, -260f))
        bar.dispatchTouchEvent(obtainEvent(downTime, downTime + 80, MotionEvent.ACTION_UP, 60f, -260f))
        assertEquals(0, clicks0)
        assertEquals(0, clicks1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `disabled slot and far horizontal drag-off never trigger neighboring slot`() {
        val context = RuntimeEnvironment.getApplication()
        val glass = WitLiquidGlassView(context)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val slot0 = FrameLayout(context)
        val slot1 = FrameLayout(context)
        var clicks0 = 0
        var clicks1 = 0
        slot0.setOnClickListener { clicks0++ }
        slot1.setOnClickListener { clicks1++ }
        slot0.isEnabled = false
        row.addView(slot0, LinearLayout.LayoutParams(120, 80))
        row.addView(slot1, LinearLayout.LayoutParams(120, 80))
        glass.addView(row, FrameLayout.LayoutParams(240, 80))
        glass.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY),
        )
        glass.layout(0, 0, 240, 80)

        WitActionBarScrub.attachGlass(glass) { listOf(slot0, slot1) }

        val t0 = SystemClock.uptimeMillis()
        // 直接点在禁用槽位上，不应吸附触发右侧可用槽位
        glass.dispatchTouchEvent(obtainEvent(t0, t0, MotionEvent.ACTION_DOWN, 60f, 40f))
        glass.dispatchTouchEvent(obtainEvent(t0, t0 + 30, MotionEvent.ACTION_UP, 60f, 40f))
        assertEquals(0, clicks0)
        assertEquals(0, clicks1)

        // 按下可用槽位后滑到禁用槽位松手，也不应触发可用槽位
        val t1 = t0 + 100
        glass.dispatchTouchEvent(obtainEvent(t1, t1, MotionEvent.ACTION_DOWN, 180f, 40f))
        glass.dispatchTouchEvent(obtainEvent(t1, t1 + 30, MotionEvent.ACTION_MOVE, 60f, 40f))
        glass.dispatchTouchEvent(obtainEvent(t1, t1 + 60, MotionEvent.ACTION_UP, 60f, 40f))
        assertEquals(0, clicks0)
        assertEquals(0, clicks1)

        // 按下可用槽位后向右侧大幅拖离胶囊外部松手，应取消点击
        val t2 = t1 + 100
        glass.dispatchTouchEvent(obtainEvent(t2, t2, MotionEvent.ACTION_DOWN, 180f, 40f))
        glass.dispatchTouchEvent(obtainEvent(t2, t2 + 30, MotionEvent.ACTION_MOVE, 500f, 40f))
        glass.dispatchTouchEvent(obtainEvent(t2, t2 + 60, MotionEvent.ACTION_UP, 500f, 40f))
        assertEquals(0, clicks0)
        assertEquals(0, clicks1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `dock hide cancels active tab bar physics loop without reverting scale`() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val glass = WitLiquidGlassView(themed)
        val nav = BottomNavigationView(themed)
        nav.menu.add(0, 1, 0, "A").isChecked = true
        nav.menu.add(0, 2, 1, "B")
        glass.addView(nav, FrameLayout.LayoutParams(400, 120))
        glass.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
        )
        glass.layout(0, 0, 400, 120)

        val tabBar = WitLiquidGlassTabBar.attach(glass, nav)
        tabBar.isEnabled = true

        val t0 = SystemClock.uptimeMillis()
        glass.dispatchTouchEvent(obtainEvent(t0, t0, MotionEvent.ACTION_DOWN, 300f, 60f))
        glass.dispatchTouchEvent(obtainEvent(t0, t0 + 30, MotionEvent.ACTION_UP, 300f, 60f))

        WitDockMotion.hide(glass, immediate = true)
        shadowOf(Looper.getMainLooper()).idleFor(100L, TimeUnit.MILLISECONDS)

        assertEquals(View.INVISIBLE, glass.visibility)
        assertEquals(WitDockMotion.EXIT_SCALE, glass.scaleX, 0.001f)
        assertEquals(0f, glass.alpha, 0.001f)
    }

    private fun obtainEvent(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float): MotionEvent =
        MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
}
