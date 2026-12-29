package ceui.pixiv.ui.navigation

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.coordinatorlayout.widget.CoordinatorLayout
import ceui.pixiv.witstudio.widget.WitDockMotion
import com.google.android.material.behavior.HideViewOnScrollBehavior
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BottomBarAutoHideTest {

    @Test
    fun `floating mode detaches slide behavior and uses bottom-anchored dock motion`() {
        val context = RuntimeEnvironment.getApplication()
        val coordinator = CoordinatorLayout(context)
        val bar = FrameLayout(context)
        val lp = CoordinatorLayout.LayoutParams(400, 120).apply {
            behavior = HideViewOnScrollBehavior<View>()
        }
        coordinator.addView(bar, lp)
        coordinator.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        coordinator.layout(0, 0, 1080, 1920)

        val autoHide = BottomBarAutoHide(bar)
        autoHide.setFloatingMode(true)
        assertNull(
            "Floating mode must detach HideViewOnScrollBehavior to avoid nested-scroll conflicts",
            (bar.layoutParams as CoordinatorLayout.LayoutParams).behavior,
        )

        // 下滑超过 slop → 触发悬浮胶囊锚定底边缩放淡出
        autoHide.onScrollDelta(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(bar.height.toFloat(), bar.pivotY, 0.5f)
        assertTrue("Floating hide should scale toward EXIT_SCALE", bar.scaleX <= 1f)

        // 上滑或 reveal() → 触发恢复并归位
        autoHide.reveal()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, bar.visibility)

        // 关闭自动隐藏 → 完整复位变换且保持 VISIBLE
        autoHide.setEnabled(false)
        assertEquals(1f, bar.scaleX, 0.001f)
        assertEquals(1f, bar.scaleY, 0.001f)
        assertEquals(1f, bar.alpha, 0.001f)
        assertEquals(0f, bar.translationY, 0.001f)
        assertEquals(View.VISIBLE, bar.visibility)
    }

    @Test
    fun `switching back to classic mode reattaches HideViewOnScrollBehavior when enabled`() {
        val context = RuntimeEnvironment.getApplication()
        val coordinator = CoordinatorLayout(context)
        val bar = FrameLayout(context)
        val lp = CoordinatorLayout.LayoutParams(1080, 140).apply {
            behavior = HideViewOnScrollBehavior<View>()
        }
        coordinator.addView(bar, lp)
        coordinator.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        coordinator.layout(0, 0, 1080, 1920)

        val autoHide = BottomBarAutoHide(bar)
        autoHide.setFloatingMode(true)
        assertNull((bar.layoutParams as CoordinatorLayout.LayoutParams).behavior)

        autoHide.setFloatingMode(false)
        assertTrue(
            (bar.layoutParams as CoordinatorLayout.LayoutParams).behavior is HideViewOnScrollBehavior<*>,
        )
        assertEquals(1f, bar.scaleX, 0.001f)
        assertEquals(1f, bar.alpha, 0.001f)
    }

    @Test
    fun `gone rail mode bar is never forced visible by reset or reveal`() {
        val context = RuntimeEnvironment.getApplication()
        val bar = FrameLayout(context).apply {
            layout(0, 0, 400, 120)
            visibility = View.GONE
        }
        val autoHide = BottomBarAutoHide(bar)
        autoHide.setFloatingMode(true)
        autoHide.reveal()
        autoHide.setEnabled(false)
        WitDockMotion.reset(bar)
        assertEquals(View.GONE, bar.visibility)
    }

    @Test
    fun `fast continuous upward fling shows floating bar without restarting animation`() {
        val context = RuntimeEnvironment.getApplication()
        val coordinator = CoordinatorLayout(context)
        val bar = FrameLayout(context)
        coordinator.addView(bar, CoordinatorLayout.LayoutParams(400, 120))
        coordinator.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        coordinator.layout(0, 0, 1080, 1920)

        val autoHide = BottomBarAutoHide(bar)
        autoHide.setFloatingMode(true)

        // 先收起底栏并跑到终态
        autoHide.onScrollDelta(200)
        shadowOf(Looper.getMainLooper()).idleFor(WitDockMotion.HIDE_DURATION_MS + 100L, TimeUnit.MILLISECONDS)
        assertEquals(View.INVISIBLE, bar.visibility)
        assertEquals(0f, bar.alpha, 0.001f)

        // 模拟快速下滑（每帧 dy 远超 slop，连续惯性滚动 320ms > SHOW_DURATION_MS）
        autoHide.onScrollDelta(-120)
        assertEquals(View.VISIBLE, bar.visibility)
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(16L, TimeUnit.MILLISECONDS)
            autoHide.onScrollDelta(-120)
        }
        assertEquals(View.VISIBLE, bar.visibility)
        assertEquals("Fast fling must not cancel and starve show animation", 1f, bar.alpha, 0.01f)
        assertEquals(1f, bar.scaleX, 0.01f)
    }
}
