package ceui.lisa.fragments

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.databinding.FragmentLeftBinding
import ceui.lisa.utils.Settings
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.google.android.material.appbar.AppBarLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * 回归测试：[FragmentLeft] 在关闭液态玻璃（经典实底顶栏）且设备状态栏高度超过 Toolbar（50dp）时，
 * 向上滚动列表仍能通过原生 [AppBarLayout.Behavior] 正常收起 Toolbar，并确保经典态与液态玻璃态热切换及
 * 浅色主题遮罩层级无回退。
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = HiltRobolectricTestApplication::class,
)
class FragmentLeftTopBarCollapseTest {

    private var prevSettings: Settings? = null
    private var prevContext: Context? = null
    private var activityController: ActivityController<ThemedHostActivity>? = null

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        Shaft.sSettings = Settings().apply {
            liquidGlassQuality = WitLiquidGlassQuality.NONE.ordinal
            isTopBarHideOnScroll = true
        }
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
    }

    @After
    fun tearDown() {
        activityController?.destroy()
        activityController = null
        Shaft.sSettings = prevSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    @Test
    fun classicMode_tallStatusBar_allowsAppBarCollapseAndAlignsViewPager() {
        val fragment = launchFragment(R.style.AppTheme)
        val binding = fragment.binding()

        // 模拟现代挖孔屏高状态栏（显著大于 50dp Toolbar，触发旧实现 canScrollChildren 失败）
        val tallStatusBarPx = 150
        applySimulatedStatusBarHeight(fragment, binding, tallStatusBarPx)
        layoutRoot(binding.glassHost, width = 1080, height = 2400)

        val toolbarH = binding.toolbar.height
        val tabH = binding.tabLayout.height
        assertTrue("Expected tall status bar ($tallStatusBarPx) > toolbar ($toolbarH)", tallStatusBarPx > toolbarH)
        assertEquals(tallStatusBarPx, binding.appBar.paddingTop)
        assertEquals(0, (binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).topMargin)
        assertTrue((binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).behavior is AppBarLayout.Behavior)
        assertTrue(
            (binding.viewPager.layoutParams as CoordinatorLayout.LayoutParams).behavior
                is AppBarLayout.ScrollingViewBehavior,
        )
        assertEquals(tallStatusBarPx + toolbarH + tabH, binding.viewPager.top)

        val started = binding.glassHost.onStartNestedScroll(
            binding.viewPager,
            binding.viewPager,
            ViewCompat.SCROLL_AXIS_VERTICAL,
            ViewCompat.TYPE_TOUCH,
        )
        assertTrue("AppBarLayout.Behavior must accept vertical nested scroll even when statusBar > toolbar", started)

        binding.glassHost.onNestedScrollAccepted(
            binding.viewPager,
            binding.viewPager,
            ViewCompat.SCROLL_AXIS_VERTICAL,
            ViewCompat.TYPE_TOUCH,
        )
        val consumedUp = IntArray(2)
        binding.glassHost.onNestedPreScroll(
            binding.viewPager,
            0,
            toolbarH,
            consumedUp,
            ViewCompat.TYPE_TOUCH,
        )
        assertEquals(toolbarH, consumedUp[1])
        assertEquals(-toolbarH, binding.appBar.top)
        assertEquals(tallStatusBarPx + tabH, binding.appBar.bottom)
        assertEquals(tallStatusBarPx + tabH, binding.viewPager.top)
        assertEquals(2400, binding.viewPager.bottom)

        val consumedDown = IntArray(2)
        binding.glassHost.onNestedPreScroll(
            binding.viewPager,
            0,
            -toolbarH,
            consumedDown,
            ViewCompat.TYPE_TOUCH,
        )
        assertEquals(-toolbarH, consumedDown[1])
        assertEquals(0, binding.appBar.top)
        assertEquals(tallStatusBarPx + toolbarH + tabH, binding.viewPager.top)

        binding.glassHost.onStopNestedScroll(binding.viewPager, ViewCompat.TYPE_TOUCH)
    }

    @Test
    fun classicMode_hideOnScrollDisabled_locksToolbarAndAlignsBottom() {
        Shaft.sSettings.isTopBarHideOnScroll = false
        val fragment = launchFragment(R.style.AppTheme)
        val binding = fragment.binding()

        val tallStatusBarPx = 150
        applySimulatedStatusBarHeight(fragment, binding, tallStatusBarPx)
        layoutRoot(binding.glassHost, width = 1080, height = 2400)

        val toolbarLp = binding.toolbar.layoutParams as AppBarLayout.LayoutParams
        assertEquals(0, toolbarLp.scrollFlags)
        assertEquals(2400, binding.viewPager.bottom)
        assertFalse(
            binding.glassHost.onStartNestedScroll(
                binding.viewPager,
                binding.viewPager,
                ViewCompat.SCROLL_AXIS_VERTICAL,
                ViewCompat.TYPE_TOUCH,
            ),
        )
    }

    @Test
    fun switchingBetweenClassicAndLiquidGlass_updatesSpacingWithoutDoubleCountingStatusBar() {
        val fragment = launchFragment(R.style.AppTheme)
        val binding = fragment.binding()

        val tallStatusBarPx = 150
        applySimulatedStatusBarHeight(fragment, binding, tallStatusBarPx)
        layoutRoot(binding.glassHost, width = 1080, height = 2400)

        val toolbarH = binding.toolbar.height
        val tabH = binding.tabLayout.height

        // 切入液态玻璃态（尚未重新 layout 前也不可重复累加一次 statusBarHeightPx）
        Shaft.sSettings.liquidGlassQuality = WitLiquidGlassQuality.STANDARD.ordinal
        fragment.onResume()

        assertEquals(0, binding.appBar.paddingTop)
        assertEquals(tallStatusBarPx, (binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).topMargin)
        assertNull((binding.viewPager.layoutParams as CoordinatorLayout.LayoutParams).behavior)
        val topInsetBeforeRelayout: Int = ReflectionHelpers.getField(fragment, "currentTopInsetPx")
        assertEquals(tallStatusBarPx + toolbarH + tabH, topInsetBeforeRelayout)

        layoutRoot(binding.glassHost, width = 1080, height = 2400)

        // 切回经典实底态：paddingTop / Behavior / scrollFlags 完整恢复且仍可收起 Toolbar
        Shaft.sSettings.liquidGlassQuality = WitLiquidGlassQuality.NONE.ordinal
        fragment.onResume()
        layoutRoot(binding.glassHost, width = 1080, height = 2400)

        assertEquals(tallStatusBarPx, binding.appBar.paddingTop)
        assertEquals(0, (binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).topMargin)
        assertTrue((binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).behavior is AppBarLayout.Behavior)
        assertTrue(
            (binding.viewPager.layoutParams as CoordinatorLayout.LayoutParams).behavior
                is AppBarLayout.ScrollingViewBehavior,
        )
        assertEquals(
            AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS,
            (binding.toolbar.layoutParams as AppBarLayout.LayoutParams).scrollFlags,
        )
        assertTrue(
            binding.glassHost.onStartNestedScroll(
                binding.viewPager,
                binding.viewPager,
                ViewCompat.SCROLL_AXIS_VERTICAL,
                ViewCompat.TYPE_TOUCH,
            ),
        )
    }

    @Test
    fun classicMode_lightTheme_headMatchesAppBarElevationWithoutShadowOutline() {
        val fragment = launchFragment(R.style.AppTheme_Index10)
        val binding = fragment.binding()

        applySimulatedStatusBarHeight(fragment, binding, 150)
        layoutRoot(binding.glassHost, width = 1080, height = 2400)

        assertTrue("Light theme classic AppBarLayout should carry elevation", binding.appBar.elevation > 0f)
        assertEquals(binding.appBar.elevation, binding.head.translationZ, 0.001f)
        assertNull("head mask must not cast shadow onto Toolbar", binding.head.outlineProvider)
    }

    private fun launchFragment(themeRes: Int): NonLazyFragmentLeft {
        ThemedHostActivity.nextThemeRes = themeRes
        val controller = Robolectric.buildActivity(ThemedHostActivity::class.java).create().start().resume()
        activityController = controller
        val activity = controller.get()
        val container = FrameLayout(activity).apply { id = View.generateViewId() }
        activity.setContentView(container)

        val fragment = NonLazyFragmentLeft()
        activity.supportFragmentManager.beginTransaction()
            .add(container.id, fragment, "left")
            .commitNow()
        return fragment
    }

    private fun applySimulatedStatusBarHeight(
        fragment: FragmentLeft,
        binding: FragmentLeftBinding,
        statusBarHeightPx: Int,
    ) {
        ReflectionHelpers.setField(fragment, "statusBarHeightPx", statusBarHeightPx)
        ReflectionHelpers.setField(fragment, "lastChromeStyleKey", null)
        binding.head.layoutParams = binding.head.layoutParams.apply { height = statusBarHeightPx }
        (binding.wideHeader.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.topMargin = statusBarHeightPx
            binding.wideHeader.layoutParams = lp
        }
        fragment.onResume()
    }

    private fun layoutRoot(root: View, width: Int, height: Int) {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        root.measure(widthSpec, heightSpec)
        root.layout(0, 0, width, height)
    }

    private fun FragmentLeft.binding(): FragmentLeftBinding =
        ReflectionHelpers.getField(this, "baseBind")

    class NonLazyFragmentLeft : FragmentLeft() {
        override fun isLazy(): Boolean = false
    }

    class ThemedHostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: android.os.Bundle?) {
            setTheme(nextThemeRes)
            super.onCreate(savedInstanceState)
        }

        companion object {
            var nextThemeRes: Int = R.style.AppTheme
        }
    }
}
