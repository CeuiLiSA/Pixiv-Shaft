package ceui.lisa.adapters

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.viewpager.widget.ViewPager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * 回归测试（Crashlytics 4.9.13 issue c0e2758c）：
 * [LazyFragmentStatePagerAdapter.releaseOneDeferredPage] 在宿主 FragmentManager 已销毁或
 * 目标页已 detach 后被延迟帧回调触发时，不得调用 setMaxLifecycle 抛出 IllegalArgumentException。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class LazyFragmentStatePagerAdapterTest {

    private var controller: ActivityController<FragmentActivity>? = null

    @After
    fun tearDown() {
        controller?.destroy()
        controller = null
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `releaseOneDeferredPage promotes adjacent page to STARTED while attached`() {
        val (_, adapter, pages) = mountPager(pageCount = 2)

        assertEquals(Lifecycle.State.RESUMED, pages[0].lifecycle.currentState)
        assertEquals(Lifecycle.State.CREATED, pages[1].lifecycle.currentState)

        assertTrue(adapter.releaseOneDeferredPage())
        assertEquals(Lifecycle.State.STARTED, pages[1].lifecycle.currentState)
        assertFalse(adapter.releaseOneDeferredPage())
    }

    @Test
    fun `releaseOneDeferredPage after FragmentManager destroyed does not crash`() {
        val (actController, adapter, _) = mountPager(pageCount = 2)

        actController.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        controller = null

        assertTrue(actController.get().supportFragmentManager.isDestroyed)
        assertFalse(adapter.releaseOneDeferredPage())
    }

    @Test
    fun `releaseOneDeferredPage skips externally removed fragment without crashing`() {
        val (actController, adapter, pages) = mountPager(pageCount = 2)
        val fm = actController.get().supportFragmentManager

        fm.beginTransaction().remove(pages[1]).commitNowAllowingStateLoss()
        assertFalse(pages[1].isAdded)

        assertFalse(adapter.releaseOneDeferredPage())
    }

    private fun mountPager(
        pageCount: Int,
    ): Triple<ActivityController<FragmentActivity>, LazyFragmentStatePagerAdapter, List<Fragment>> {
        val actController = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        controller = actController
        val activity = actController.get()
        val pager = ViewPager(activity).apply {
            id = View.generateViewId()
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            offscreenPageLimit = 1
        }
        val root = FrameLayout(activity).apply { addView(pager) }
        activity.setContentView(root)

        val pages = List(pageCount) { DummyPageFragment() }
        val adapter = object : LazyFragmentStatePagerAdapter(activity.supportFragmentManager) {
            override fun getItem(position: Int): Fragment = pages[position]
            override fun getCount(): Int = pages.size
        }
        pager.adapter = adapter
        val spec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        root.measure(spec, spec)
        root.layout(0, 0, 1080, 1920)
        shadowOf(Looper.getMainLooper()).idle()

        return Triple(actController, adapter, pages)
    }

    class DummyPageFragment : Fragment()
}
